/*
 * Spektrafilm for Android — Ricoh GR Negative Film RAW/JPG routing & neutral develop bridge. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Single source of truth for:
 *   - Detecting whether a [ParamsState] uses the Ricoh Negative Film preset (`ricoh_negative`)
 *   - Splitting RAW (neutral Portra 400 + Endura develop -> Digital Grade Stage) vs
 *     JPG (skip neutral develop strictly -> direct sRGB -> Digital Grade Stage)
 *   - Deriving pre-engine WB (neutral autoNorm + lensCalib only, never double-applying +6% look WB)
 *   - Building neutral develop [SpektraParams] for RAW (couplers=0.30, preflash=0.02, all other offsets 0,
 *     halation=OFF, grain=OFF so grain runs strictly LAST after curves & vignette)
 *   - Rendering direct JPG / display sRGB buffers into [RicohNegativeGrade] + [MaskCompositor]
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.masks.LocalAdjustment
import com.spectrafilm.app.masks.MaskCompositor
import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.ContrastMaskParams
import com.spectrafilm.engine.GrainParams
import com.spectrafilm.engine.HalationParams
import com.spectrafilm.engine.LinearImage
import com.spectrafilm.engine.NativeBufferOwner
import com.spectrafilm.engine.RenderCancellation
import com.spectrafilm.engine.SimResult
import com.spectrafilm.engine.SpektraParams
import com.spectrafilm.engine.ToneCurveParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Explicit execution route selected for a photo under Ricoh GR Negative Film. */
internal enum class NegativeRenderRoute {
    /** Not a Negative preset — standard SpektraEngine film/paper pipeline. */
    STANDARD_FILM,
    /** RAW (DNG) under Negative: neutral Portra 400 + Endura develop -> Digital Grade Stage -> Vignette -> Grain. */
    NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL,
    /** JPG/ISP or v2 camera-base RAW under Negative: strictly skip neutral develop -> Digital Grade Stage -> Vignette -> Grain. */
    NEGATIVE_JPG_DIGITAL_ONLY,
}

internal object RicohNegativePipeline {

    // ProPhoto (D50) linear -> sRGB (D65) linear 3x3 (matches ImagePipeline.PROPHOTO_TO_SRGB).
    private val PROPHOTO_TO_SRGB = floatArrayOf(
        2.0340429f, -0.7275221f, -0.3065211f,
        -0.2289921f, 1.2317125f, -0.0027205f,
        -0.0085287f, -0.1532223f, 1.1617509f,
    )

    /** True when [state] is on the Ricoh GR Negative Film preset. */
    fun isNegativeLook(state: ParamsState): Boolean =
        GrainFilmLibrary.isNegativePresetId(state.grainPresetId)

    /** Determine the exact execution route for [state] given whether the source is RAW. */
    fun routeFor(state: ParamsState, isRaw: Boolean): NegativeRenderRoute = when {
        !isNegativeLook(state) -> NegativeRenderRoute.STANDARD_FILM
        isRaw && state.baselineVersion != CameraBaseRender.VERSION -> NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL
        else -> NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY
    }

    /** Determine the exact execution route for [state] given [SourceKind]. */
    fun routeFor(state: ParamsState, kind: SourceKind): NegativeRenderRoute =
        routeFor(state, isRaw = kind == SourceKind.RAW)

    /**
     * Pre-engine linear-ProPhoto WB (temp, tint) to apply during decode for [state].
     *
     * For non-Negative presets: returns `(state.creativeWbTemp, state.creativeWbTint)` verbatim.
     * For Negative:
     *   - RAW: applies ONLY per-photo scene/lens neutralization (`autoNormWb + lensCalibWb`) so
     *     the RAW enters neutral Portra 400 + Endura develop cleanly without double-applying the
     *     `+6%` look WB or user WB dial (both execute inside Stage 1 of [RicohNegativeGrade]).
     *   - JPG: applies ONLY `lensCalibWb` (0 for standard JPGs; ISP already performed AWB).
     */
    fun preEngineCreativeWb(state: ParamsState, isRaw: Boolean): Pair<Float, Float> {
        if (!isNegativeLook(state)) return state.creativeWbTemp to state.creativeWbTint
        return if (isRaw) {
            val t = (state.autoNormWbTemp + state.lensCalibWbTemp).coerceIn(-100f, 100f)
            val ti = (state.autoNormWbTint + state.lensCalibWbTint).coerceIn(-100f, 100f)
            t to ti
        } else {
            state.lensCalibWbTemp.coerceIn(-100f, 100f) to state.lensCalibWbTint.coerceIn(-100f, 100f)
        }
    }

    /**
     * Build the exact neutral-develop [SpektraParams] for a `Negative` RAW photo:
     *   - `kodak_portra_400` + `kodak_portra_endura` (print mode, `scanFilm = false`)
     *   - `couplers.active = true`, `couplers.amount = 0.30f`, diffusion = 0
     *   - `preflashExposure = 0.02f`, `preflashYFilterShift = 0f`, `preflashMFilterShift = 0f`
     *   - All other develop offsets zeroed (`printY/M = 0`, `filmGamma = 1.0`, `printGamma = 1.0`)
     *   - Camera exposure carries ONLY neutral per-photo `autoNormExposureEv + lensCalibExposureEv`
     *     (preset `+0.10 EV` and user Exposure dial execute in Stage 1 of [RicohNegativeGrade])
     *   - `halation.active = false`, `grain.active = false`, `contrastMask.active = false`,
     *     `toneCurve.active = false`, `glare.active = false` so Spatial Grain runs strictly LAST
     *     after curves & vignette inside [RicohNegativeGrade].
     */
    fun neutralDevelopParams(
        state: ParamsState,
        baseParams: SpektraParams = state.toParams(),
    ): SpektraParams {
        val neutralEv = (state.autoNormExposureEv + state.lensCalibExposureEv).coerceIn(-2.0f, 2.0f)
        return baseParams.copy(
            filmProfile = GrainDefaultLook.FILM_PROFILE_ID,
            printProfile = GrainDefaultLook.PRINT_PROFILE_ID,
            camera = baseParams.camera.copy(
                exposureCompensationEv = neutralEv,
            ),
            enlarger = baseParams.enlarger.copy(
                printExposureCompensation = false,
                yFilterShift = 0f,
                mFilterShift = 0f,
                preflashExposure = 0.02f,
                preflashYFilterShift = 0f,
                preflashMFilterShift = 0f,
            ),
            io = baseParams.io.copy(
                scanFilm = false,
            ),
            filmRender = baseParams.filmRender.copy(
                densityCurveGamma = 1.0f,
                grain = GrainParams(active = false),
                halation = HalationParams(
                    active = false,
                    scatterAmount = 0f,
                    halationAmount = 0f,
                ),
                dirCouplers = baseParams.filmRender.dirCouplers.copy(
                    active = true,
                    amount = 0.30f,
                    diffusionSizeUm = 0f,
                    diffusionTailUm = 0f,
                ),
                glare = baseParams.filmRender.glare.copy(active = false),
            ),
            printRender = baseParams.printRender.copy(
                densityCurveGamma = 1.0f,
                contrastMask = ContrastMaskParams(active = false),
                glare = baseParams.printRender.glare.copy(active = false),
            ),
            toneCurve = ToneCurveParams(active = false),
        )
    }

    /**
     * Build the exact [RicohNegativeGradeConfig] from [state], combining `Negative`'s internal
     * fixed baseline with any user single-dial deltas, Vignette override, and Grain slider setting.
     */
    fun buildGradeConfig(
        state: ParamsState,
        regionX0: Float = 0f,
        regionY0: Float = 0f,
        regionX1: Float = 1f,
        regionY1: Float = 1f,
        referenceShortEdgePx: Int = 0,
    ): RicohNegativeGradeConfig {
        val hasV1 = state.baselineVersion >= 1
        val userEvDelta = if (hasV1) state.exposureCompensationEv - state.baselineExposureEv else state.exposureCompensationEv
        val userWbDelta = if (hasV1) state.creativeWbTemp - state.baselineWbTemp else state.creativeWbTemp
        val userTintDelta = if (hasV1) state.creativeWbTint - state.baselineWbTint else state.creativeWbTint
        val rawHl = GrainDialModel.readRawHighlights(state)
        val userHlDelta = if (hasV1) rawHl - state.baselineHighlights else rawHl
        val userSkinDelta = if (hasV1) state.skinTone - state.baselineSkinTone else state.skinTone

        val presetVer = if (state.presetVersion > 0) state.presetVersion else RicohNegativeGrade.PRESET_VERSION
        return RicohNegativeGradeConfig(
            presetVersion = presetVer,
            exposureEv = (RicohNegativeGrade.BASE_EXPOSURE_EV + userEvDelta).coerceIn(-2.5f, 2.5f),
            wbTemp = (RicohNegativeGrade.BASE_WB_TEMP + userWbDelta).coerceIn(-100f, 100f),
            wbTint = (RicohNegativeGrade.BASE_WB_TINT + userTintDelta).coerceIn(-100f, 100f),
            highlights = (RicohNegativeGrade.BASE_HIGHLIGHTS + userHlDelta).coerceIn(-100f, 100f),
            shadows = RicohNegativeGrade.BASE_SHADOWS,
            saturation = (RicohNegativeGrade.BASE_SATURATION + state.saturation).coerceIn(-100f, 100f),
            vibrance = (RicohNegativeGrade.BASE_VIBRANCE + state.vibrance).coerceIn(-100f, 100f),
            skinTone = (RicohNegativeGrade.BASE_SKIN_TONE + userSkinDelta).coerceIn(-100f, 100f),
            gamutCompress = state.gamutCompress,
            vignette = state.vignette.coerceIn(-100f, 0f),
            grainPercent = GrainDialModel.readGrainPercent(state),
            regionX0 = regionX0,
            regionY0 = regionY0,
            regionX1 = regionX1,
            regionY1 = regionY1,
            referenceShortEdgePx = referenceShortEdgePx,
        )
    }

    /**
     * Grade a post-neutral-develop RAW [SimResult] buffer in place with [RicohNegativeGrade] +
     * optional local masks, and pack into a display [Bitmap].
     */
    fun gradeSimResultToBitmap(
        res: SimResult,
        cctfEncoded: Boolean,
        config: RicohNegativeGradeConfig,
        localAdjustments: List<LocalAdjustment> = emptyList(),
        cancellation: RenderCancellation? = null,
        skipSpatialGrain: Boolean = false,
    ): Bitmap = res.acquireDataLease().use { lease ->
        gradeBufferToBitmap(
            data = lease.data,
            width = res.width,
            height = res.height,
            colorSpace = res.colorSpace,
            cctfEncoded = cctfEncoded,
            config = config,
            localAdjustments = localAdjustments,
            cancellation = cancellation,
            skipSpatialGrain = skipSpatialGrain,
        )
    }

    /**
     * Buffer-level grading for both RAW (post-neutral-develop) and JPG (direct sRGB) buffers.
     * Mutates [data] in place with Stages 1–6 of [RicohNegativeGrade] followed by [MaskCompositor].
     */
    fun gradeBufferToBitmap(
        data: ByteBuffer,
        width: Int,
        height: Int,
        colorSpace: ColorSpace,
        cctfEncoded: Boolean,
        config: RicohNegativeGradeConfig,
        localAdjustments: List<LocalAdjustment> = emptyList(),
        cancellation: RenderCancellation? = null,
        skipSpatialGrain: Boolean = false,
    ): Bitmap {
        RicohNegativeGrade.applyInPlace(
            data = data,
            width = width,
            height = height,
            cs = colorSpace,
            cctfEncoded = cctfEncoded,
            config = config,
            skipSpatialGrain = skipSpatialGrain,
        )
        if (localAdjustments.isNotEmpty()) {
            if (cancellation == null) {
                MaskCompositor.applyInPlace(data, width, height, colorSpace, cctfEncoded, localAdjustments)
            } else {
                MaskCompositor.applyInPlace(data, width, height, colorSpace, cctfEncoded, localAdjustments, cancellation)
            }
        }
        return simResultToBitmap(data, width, height, colorSpace)
    }

    /**
     * JPG / ISP-developed input branch for `Negative`:
     *   1. STRICTLY skips neutral film develop (`SpektraEngine.simulate` is NEVER called).
     *   2. Applies non-destructive crop (`params.io.crop`).
     *   3. Fast path (camera develop / batch export / mask-free export where [onPristineBuffer] is
     *      null and [localAdjustments] is empty): fuses `ProPhoto->sRGB (4096 LUT) -> 33^3 LUT ->
     *      r^2 Vignette -> Tiled Grain -> ARGB_8888 Bitmap` in a single multi-threaded row-tiled
     *      pass on [Dispatchers.Default] with ZERO 144MB intermediate float buffer allocation.
     *   4. GradeCache / masked path: parallel 4096-LUT `linearProPhotoToSrgbBuffer` ->
     *      [onPristineBuffer] -> fused [RicohNegativeGrade] + [MaskCompositor] -> [Bitmap].
     */
    suspend fun renderJpgDirectToBitmap(
        src: LinearImage,
        params: SpektraParams,
        config: RicohNegativeGradeConfig,
        localAdjustments: List<LocalAdjustment> = emptyList(),
        cancellation: RenderCancellation? = null,
        skipSpatialGrain: Boolean = false,
        onPristineBuffer: ((ByteBuffer, Int, Int, ColorSpace) -> Unit)? = null,
    ): Bitmap {
        val io = params.io
        val cropped = if (io.crop) {
            val box = engineCropBox(src.width, src.height, io.cropCenter, io.cropSize)
            if (box.width >= 1 && box.height >= 1) cropLinearImageBox(src, box) else null
        } else null
        val active = cropped ?: src
        try {
            val w = active.width
            val h = active.height
            if (onPristineBuffer == null && localAdjustments.isEmpty() && w * h >= 65_536) {
                return renderJpgFusedDirectToBitmap(active, config, skipSpatialGrain)
            }
            val byteCount = checkedRgbFloatByteCount(w, h, "negative jpg direct render")
            val nativeOwner = if (w * h > 4 * 1024 * 1024) {
                NativeBufferOwner.allocate(byteCount.toLong())
            } else null
            val lease = nativeOwner?.acquireDataLease()
            val buf = (lease?.data ?: ByteBuffer.allocateDirect(byteCount)).order(ByteOrder.nativeOrder())
            try {
                linearProPhotoToSrgbBuffer(active, buf)
                buf.clear()
                onPristineBuffer?.invoke(buf, w, h, ColorSpace.SRGB)
                buf.clear()
                return gradeBufferToBitmap(
                    data = buf,
                    width = w,
                    height = h,
                    colorSpace = ColorSpace.SRGB,
                    cctfEncoded = true,
                    config = config,
                    localAdjustments = localAdjustments,
                    cancellation = cancellation,
                    skipSpatialGrain = skipSpatialGrain,
                )
            } finally {
                lease?.close()
                nativeOwner?.close()
            }
        } finally {
            cropped?.close()
        }
    }

    /**
     * Zero-intermediate-buffer single-pass fused JPG Negative render directly into ARGB_8888 [Bitmap]:
     * `ProPhoto linear -> sRGB (4096 LUT) -> 33^3 Negative LUT -> r^2 Vignette -> Tiled Grain -> ARGB`.
     */
    private suspend fun renderJpgFusedDirectToBitmap(
        src: LinearImage,
        config: RicohNegativeGradeConfig,
        skipSpatialGrain: Boolean,
    ): Bitmap {
        val w = src.width
        val h = src.height
        val lut = RicohNegativeGrade.getOrBuildPointwiseLut(ColorSpace.SRGB, cctfEncoded = true, config = config)
        val hasVignette = FastSpatialFilmFx.isVignetteActive(config.vignette)
        val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(config.vignette) else null
        val hasGrain = !skipSpatialGrain && config.grainPercent >= 0.5f
        val grainAmp = if (hasGrain) RicohNegativeGrade.computePostGradeGrainAmp(config.grainPercent) else 0f
        val tiles = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES else null
        val tileLuma = tiles?.get(0)
        val tileR = tiles?.get(1)
        val tileG = tiles?.get(2)
        val tileB = tiles?.get(3)

        val rxSpan = (config.regionX1 - config.regionX0).coerceAtLeast(0.01f)
        val rySpan = (config.regionY1 - config.regionY0).coerceAtLeast(0.01f)
        val fullShortEdge = if (config.referenceShortEdgePx > 0) {
            config.referenceShortEdgePx.toFloat()
        } else {
            kotlin.math.min(w / rxSpan, h / rySpan)
        }
        val grainGridFreq = (1920f / fullShortEdge.coerceAtLeast(1f)).coerceIn(0.18f, 2.2f)
        val grainScaleCoord = fullShortEdge * grainGridFreq
        val invW = if (w > 1) 1f / (w - 1).toFloat() else 0f
        val invH = if (h > 1) 1f / (h - 1).toFloat() else 0f

        val m = PROPHOTO_TO_SRGB
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()
        val strideR = 33 * 33 * 3
        val strideG = 33 * 3

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bandRows = (2 * 1024 * 1024 / w.coerceAtLeast(1)).coerceIn(64, h)
        val strip = IntArray(w * bandRows)
        return disposeOnFailure(
            owned = bmp,
            dispose = { b -> if (!b.isRecycled) b.recycle() },
        ) { ownedBmp ->
            src.acquireDataLease().use { srcLease ->
                val srcData = srcLease.data
                var bandY = 0
                while (bandY < h) {
                    val rows = minOf(bandRows, h - bandY)
                    FastSpatialFilmFx.parallelRows(height = rows, pixelCount = w * rows) { rStart, rEnd ->
                        val sf = srcData.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                        val inRow = FloatArray(w * 3)
                        var localY = rStart
                        while (localY < rEnd) {
                            val globalY = bandY + localY
                            sf.position(globalY * w * 3)
                            sf.get(inRow, 0, w * 3)

                            val ny = config.regionY0 + globalY * invH * rySpan
                            val dy = (ny - 0.5f) * 2f
                            val dy2 = dy * dy
                            val gyRaw = (ny * grainScaleCoord).toInt()
                            val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                            val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK

                            var dstIdx = localY * w
                            var k = 0
                            var x = 0
                            while (x < w) {
                                // 1. ProPhoto linear -> sRGB (zero Math.pow)
                                val pr = inRow[k]; val pg = inRow[k + 1]; val pb = inRow[k + 2]
                                val rl = (m0 * pr + m1 * pg + m2 * pb).coerceIn(0f, 1f)
                                val gl = (m3 * pr + m4 * pg + m5 * pb).coerceIn(0f, 1f)
                                val bl = (m6 * pr + m7 * pg + m8 * pb).coerceIn(0f, 1f)
                                val sr = if (rl <= 0.0031308f) rl * 12.92f else linToSrgb[(rl * tfMaxF).toInt().coerceAtMost(tfMax)]
                                val sg = if (gl <= 0.0031308f) gl * 12.92f else linToSrgb[(gl * tfMaxF).toInt().coerceAtMost(tfMax)]
                                val sb = if (bl <= 0.0031308f) bl * 12.92f else linToSrgb[(bl * tfMaxF).toInt().coerceAtMost(tfMax)]

                                // 2. Stages 1–4: 33^3 trilinear LUT lookup
                                val ri = sr * 32f; val gi = sg * 32f; val bi = sb * 32f
                                val r0 = ri.toInt().coerceAtMost(31)
                                val g0 = gi.toInt().coerceAtMost(31)
                                val b0 = bi.toInt().coerceAtMost(31)
                                val fr = ri - r0; val fg = gi - g0; val fbFrac = bi - b0

                                val c000 = r0 * strideR + g0 * strideG + b0 * 3
                                val c001 = c000 + 3
                                val c010 = c000 + strideG
                                val c011 = c010 + 3
                                val c100 = c000 + strideR
                                val c101 = c100 + 3
                                val c110 = c100 + strideG
                                val c111 = c110 + 3

                                val r00 = lut[c000] + (lut[c001] - lut[c000]) * fbFrac
                                val r01 = lut[c010] + (lut[c011] - lut[c010]) * fbFrac
                                val r10 = lut[c100] + (lut[c101] - lut[c100]) * fbFrac
                                val r11 = lut[c110] + (lut[c111] - lut[c110]) * fbFrac
                                var r = (r00 + (r01 - r00) * fg) + ((r10 + (r11 - r10) * fg) - (r00 + (r01 - r00) * fg)) * fr

                                val g00 = lut[c000 + 1] + (lut[c001 + 1] - lut[c000 + 1]) * fbFrac
                                val g01 = lut[c010 + 1] + (lut[c011 + 1] - lut[c010 + 1]) * fbFrac
                                val g10 = lut[c100 + 1] + (lut[c101 + 1] - lut[c100 + 1]) * fbFrac
                                val g11 = lut[c110 + 1] + (lut[c111 + 1] - lut[c110 + 1]) * fbFrac
                                var g = (g00 + (g01 - g00) * fg) + ((g10 + (g11 - g10) * fg) - (g00 + (g01 - g00) * fg)) * fr

                                val b00 = lut[c000 + 2] + (lut[c001 + 2] - lut[c000 + 2]) * fbFrac
                                val b01 = lut[c010 + 2] + (lut[c011 + 2] - lut[c010 + 2]) * fbFrac
                                val b10 = lut[c100 + 2] + (lut[c101 + 2] - lut[c100 + 2]) * fbFrac
                                val b11 = lut[c110 + 2] + (lut[c111 + 2] - lut[c110 + 2]) * fbFrac
                                var b = (b00 + (b01 - b00) * fg) + ((b10 + (b11 - b10) * fg) - (b00 + (b01 - b00) * fg)) * fr

                                // 3. Stage 5: r^2 vignette (zero sqrt, zero exp)
                                if (vigLut != null) {
                                    val nx = config.regionX0 + x * invW * rxSpan
                                    val dx = (nx - 0.5f) * 2f
                                    val r2 = (dx * dx + dy2) * 0.5f
                                    if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                                        val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                                        if (gain < 0.9999f) {
                                            val vr = srgbToLin[(r.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                            val vg = srgbToLin[(g.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                            val vb = srgbToLin[(b.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                            r = if (vr <= 0.0031308f) vr * 12.92f else linToSrgb[(vr.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                            g = if (vg <= 0.0031308f) vg * 12.92f else linToSrgb[(vg.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                            b = if (vb <= 0.0031308f) vb * 12.92f else linToSrgb[(vb.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                        }
                                    }
                                }

                                // 4. Stage 6: Fine post-grade grain from pre-baked seamless tiles
                                if (tileLuma != null) {
                                    val nx = config.regionX0 + x * invW * rxSpan
                                    val gxRaw = (nx * grainScaleCoord).toInt()
                                    val tileX = gxRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                                    val tx = ((gxRaw and FastSpatialFilmFx.NOISE_TILE_MASK) + FastSpatialFilmFx.tileHashX(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                    val ty = (gyInTile + FastSpatialFilmFx.tileHashY(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                    val tIdx = (ty shl FastSpatialFilmFx.NOISE_TILE_SHIFT) or tx
                                    val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)
                                    val eLo = ((luma - 0.015f) / 0.205f).coerceIn(0f, 1f)
                                    val eHi = ((1.0f - luma) / 0.22f).coerceIn(0f, 1f)
                                    val env = (eLo * eLo * (3f - 2f * eLo)) * (eHi * eHi * (3f - 2f * eHi))
                                    val scale = grainAmp * (0.22f + 0.78f * env)
                                    val nLuma = tileLuma[tIdx]
                                    r = (r + (nLuma * 0.90f + tileR!![tIdx] * 0.10f) * scale).coerceIn(0f, 1f)
                                    g = (g + (nLuma * 0.92f + tileG!![tIdx] * 0.08f) * scale).coerceIn(0f, 1f)
                                    b = (b + (nLuma * 0.88f + tileB!![tIdx] * 0.12f) * scale).coerceIn(0f, 1f)
                                }

                                // 5. Pack directly to ARGB_8888
                                val rb = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                val gb = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                val bb = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                strip[dstIdx++] = (0xFF shl 24) or (rb shl 16) or (gb shl 8) or bb
                                x++
                                k += 3
                            }
                            localY++
                        }
                    }
                    ownedBmp.setPixels(strip, 0, w, 0, bandY, w, rows)
                    bandY += rows
                }
            }
            ownedBmp
        }
    }

    /**
     * Convert a scene-linear ProPhoto [LinearImage] (as decoded by `decodeToLinearProPhoto`) back
     * into a display-referred sRGB float32 RGB buffer [dst] (multi-threaded + 4096-entry LUT,
     * eliminating ~36M Math.pow calls on 12MP frames).
     */
    internal fun linearProPhotoToSrgbBuffer(src: LinearImage, dst: ByteBuffer) {
        val w = src.width
        val h = src.height
        val m = PROPHOTO_TO_SRGB
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()

        src.acquireDataLease().use { srcLease ->
            val srcData = srcLease.data
            FastSpatialFilmFx.parallelRowsSync(height = h, pixelCount = w * h) { startRow, endRow ->
                val sf = srcData.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                val df = dst.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                val inRow = FloatArray(w * 3)
                val outRow = FloatArray(w * 3)
                var y = startRow
                while (y < endRow) {
                    val off = y * w * 3
                    sf.position(off)
                    sf.get(inRow, 0, w * 3)
                    var i = 0
                    while (i < w * 3) {
                        val pr = inRow[i]
                        val pg = inRow[i + 1]
                        val pb = inRow[i + 2]
                        val rl = (m0 * pr + m1 * pg + m2 * pb).coerceIn(0f, 1f)
                        val gl = (m3 * pr + m4 * pg + m5 * pb).coerceIn(0f, 1f)
                        val bl = (m6 * pr + m7 * pg + m8 * pb).coerceIn(0f, 1f)
                        outRow[i] = if (rl <= 0.0031308f) rl * 12.92f else linToSrgb[(rl * tfMaxF).toInt().coerceAtMost(tfMax)]
                        outRow[i + 1] = if (gl <= 0.0031308f) gl * 12.92f else linToSrgb[(gl * tfMaxF).toInt().coerceAtMost(tfMax)]
                        outRow[i + 2] = if (bl <= 0.0031308f) bl * 12.92f else linToSrgb[(bl * tfMaxF).toInt().coerceAtMost(tfMax)]
                        i += 3
                    }
                    df.position(off)
                    df.put(outRow, 0, w * 3)
                    y++
                }
            }
        }
    }

    /**
     * Grade a non-Negative buffer if user applied manual Vignette (strict no-op when vignette == 0).
     */
    fun applyStandaloneVignetteIfNeeded(
        data: ByteBuffer,
        width: Int,
        height: Int,
        cctfEncoded: Boolean,
        vignette: Float,
    ) {
        if (!FastSpatialFilmFx.isVignetteActive(vignette)) return
        applyVignetteOnly(data, width, height, cctfEncoded, vignette)
    }

    private fun applyVignetteOnly(
        data: ByteBuffer,
        width: Int,
        height: Int,
        cctfEncoded: Boolean,
        vignette: Float,
    ) {
        val baseSlice = data.duplicate().order(ByteOrder.nativeOrder())
        val vigLut = FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette)
        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()
        val invW = if (width > 1) 1f / (width - 1).toFloat() else 0f
        val invH = if (height > 1) 1f / (height - 1).toFloat() else 0f

        FastSpatialFilmFx.parallelRowsSync(height = height, pixelCount = width * height) { startRow, endRow ->
            val fb = baseSlice.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowBuf = FloatArray(width * 3)
            var y = startRow
            while (y < endRow) {
                val off = y * width * 3
                fb.position(off)
                fb.get(rowBuf, 0, width * 3)
                val dy = (y * invH - 0.5f) * 2f
                val dy2 = dy * dy
                var k = 0
                var x = 0
                while (x < width) {
                    val dx = (x * invW - 0.5f) * 2f
                    val r2 = (dx * dx + dy2) * 0.5f
                    if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                        val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                        if (gain < 0.9999f) {
                            if (cctfEncoded) {
                                val lr = srgbToLin[(rowBuf[k].coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                val lg = srgbToLin[(rowBuf[k + 1].coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                val lb = srgbToLin[(rowBuf[k + 2].coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                rowBuf[k] = if (lr <= 0.0031308f) lr * 12.92f else linToSrgb[(lr.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                rowBuf[k + 1] = if (lg <= 0.0031308f) lg * 12.92f else linToSrgb[(lg.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                rowBuf[k + 2] = if (lb <= 0.0031308f) lb * 12.92f else linToSrgb[(lb.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                            } else {
                                rowBuf[k] = (rowBuf[k] * gain).coerceIn(0f, 1f)
                                rowBuf[k + 1] = (rowBuf[k + 1] * gain).coerceIn(0f, 1f)
                                rowBuf[k + 2] = (rowBuf[k + 2] * gain).coerceIn(0f, 1f)
                            }
                        }
                    }
                    x++
                    k += 3
                }
                fb.position(off)
                fb.put(rowBuf, 0, width * 3)
                y++
            }
        }
    }
}
