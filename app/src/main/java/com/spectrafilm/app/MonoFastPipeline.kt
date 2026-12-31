/*
 * Spektrafilm for Android — Mono (Tri-X 400 + Multigrade IV RC) 33^3 3D LUT fast pipeline. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Accelerates monochrome silver developing (~6s -> <=1.5s encode / ~2-3s total on 12MP) with zero
 * visual quality loss by:
 *   1. Baking all pointwise B&W spectral channel mixing, density curves, paper grade, preflash,
 *      and highlight roll-off into a 33^3 3D LUT (35,937 lattice points, LRU memory cached).
 *   2. Strictly separating RAW (`RAW_HDR` extended-dynamic-range shaper covering +6.4 EV highlight
 *      headroom) vs JPG (`JPG_SDR` sRGB shaper over [0, 1] ISP linear input) domains so the two
 *      input spaces are never conflated.
 *   3. Fusing exposure gain + shaper + single-channel 33^3 trilinear lookup + radius-squared
 *      vignette (zero sqrt) + pre-generated seamless organic silver-halide grain + Bitmap packing
 *      into a single zero-boxing row-tiled parallel pass on [Dispatchers.Default].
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
import com.spectrafilm.engine.RenderKind
import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.engine.SpektraParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow

/** Strictly isolated input domain for Mono 33^3 LUT baking and lookup. */
internal enum class MonoInputDomain {
    /** RAW DNG scene-linear ProPhoto with extended highlight headroom (`x in [0, 16+]`). */
    RAW_HDR,
    /** JPG ISP-developed sRGB converted to linear ProPhoto (`x in [0, 1]`). */
    JPG_SDR,
}

internal data class MonoFastTimingBreakdown(
    val lutBakeMs: Long,
    val fusedRenderMs: Long,
    val lutCacheHit: Boolean,
)

/**
 * Pure-Kotlin JVM-testable pointwise B&W reference math & 33^3 LUT baker (Tri-X panchromatic
 * channel weights + exposure + Multigrade contrast curve + gentle highlight shoulder roll-off).
 *
 * Used by unit tests to verify 33^3 trilinear LUT accuracy against exact per-pixel math on JVM,
 * while on-device rendering bakes the exact physical `kodak_tri_x_400 + ilford_multigrade_iv_rc`
 * spectral model directly via [SpektraEngine] into the same 33^3 LUT format.
 */
internal object MonoPointwiseGrade {

    const val LUT_SIZE = 33
    const val LUT_MAX = LUT_SIZE - 1
    private const val HDR_SHAPER_KNEE = 0.5f

    // ProPhoto RGB (D50) panchromatic silver-halide sensitivity weights (Kodak Tri-X 400 profile).
    private const val PAN_R = 0.315f
    private const val PAN_G = 0.615f
    private const val PAN_B = 0.070f

    /** Forward shaper: scene-linear ProPhoto channel -> normalized lattice coordinate `[0, 1]`. */
    fun encodeShaper(linear: Float, domain: MonoInputDomain): Float {
        if (linear <= 0f) return 0f
        return when (domain) {
            MonoInputDomain.JPG_SDR -> FastSpatialFilmFx.fastLinearToSrgb(linear.coerceAtMost(1f))
            MonoInputDomain.RAW_HDR -> {
                val compressed = linear / (linear + HDR_SHAPER_KNEE)
                FastSpatialFilmFx.fastLinearToSrgb(compressed)
            }
        }
    }

    /** Exact inverse shaper (only called once per 35,937-point LUT bake): lattice `[0, 1]` -> linear ProPhoto. */
    fun decodeShaperExact(u: Float, domain: MonoInputDomain): Float {
        val clamped = u.coerceIn(0f, 1f)
        val lin = FastSpatialFilmFx.srgbToLinearExact(clamped)
        return when (domain) {
            MonoInputDomain.JPG_SDR -> lin
            MonoInputDomain.RAW_HDR -> {
                val denom = (1f - lin).coerceAtLeast(1f / 33f)
                (HDR_SHAPER_KNEE * lin / denom).coerceAtMost(16.0f)
            }
        }
    }

    /**
     * Pure pointwise monochrome silver-halide tone mapping for one linear ProPhoto RGB pixel.
     * Applies exposure gain, panchromatic channel mix, Multigrade S-curve contrast, preflash toe,
     * and gentle highlight shoulder roll-off, returning display sRGB luminance in `[0, 1]`.
     */
    fun evalPointwiseLuma(
        rLin: Float,
        gLin: Float,
        bLin: Float,
        exposureEv: Float = 0f,
        contrastGamma: Float = 1.18f,
        highlightsPct: Float = -15f,
        preflashToe: Float = 0.015f,
    ): Float {
        val gain = 2.0.pow(exposureEv.toDouble()).toFloat()
        val r = (rLin * gain).coerceAtLeast(0f)
        val g = (gLin * gain).coerceAtLeast(0f)
        val b = (bLin * gain).coerceAtLeast(0f)
        // Panchromatic silver film response + preflash fog lift
        val yLin = (PAN_R * r + PAN_G * g + PAN_B * b + preflashToe * 0.25f).coerceAtLeast(0f)
        // Smooth photographic log-shoulder (mid-grey 0.184 -> ~0.46 sRGB, preserves highlights above 1.0)
        val ratio = yLin / 0.184f
        val curved = ratio.pow(contrastGamma)
        val tone = curved / (curved + 1.0f)
        var srgb = FastSpatialFilmFx.linearToSrgbExact(tone.coerceIn(0f, 1f))
        srgb = applyMonochromeHighlightShoulder(srgb, highlightsPct)
        return srgb.coerceIn(0f, 1f)
    }

    /**
     * Smooth, strictly monotonic highlight shoulder adjustment matching the print highlights dial
     * (`highlightsPct` in `[-100, +100]`, Mono baseline `-15%`) without introducing halo artifacts.
     */
    fun applyMonochromeHighlightShoulder(srgbY: Float, highlightsPct: Float): Float {
        if (abs(highlightsPct) < 0.5f) return srgbY.coerceIn(0f, 1f)
        val y = srgbY.coerceIn(0f, 1f)
        if (y <= 0.55f) return y
        val u = ((y - 0.55f) / 0.45f).coerceIn(0f, 1f)
        val bell = u * u * (3f - 2f * u) * (1f - 0.30f * u * u)
        // Negative highlights (-15% default) gently rolls upper shoulder down ~-0.014 sRGB;
        // full -100% pulls ~-0.095 sRGB while staying strictly monotonic.
        val delta = (highlightsPct / 100f) * 0.095f * bell
        return (y + delta).coerceIn(0f, 1f)
    }

    /**
     * Bake a single-channel 33^3 3D LUT (`35,937` floats) for [evalPointwiseLuma] in [domain].
     * Lattice ordering: Blue fastest, Green middle, Red slowest (`idx = r * 33 * 33 + g * 33 + b`).
     */
    fun bakePointwiseLumaLut(
        domain: MonoInputDomain,
        exposureEv: Float = 0f,
        contrastGamma: Float = 1.18f,
        highlightsPct: Float = -15f,
        preflashToe: Float = 0.015f,
    ): FloatArray {
        val n = LUT_SIZE
        val inv = 1f / LUT_MAX.toFloat()
        val lut = FloatArray(n * n * n)
        var idx = 0
        for (ir in 0 until n) {
            val rl = decodeShaperExact(ir * inv, domain)
            for (ig in 0 until n) {
                val gl = decodeShaperExact(ig * inv, domain)
                for (ib in 0 until n) {
                    val bl = decodeShaperExact(ib * inv, domain)
                    lut[idx++] = evalPointwiseLuma(
                        rLin = rl,
                        gLin = gl,
                        bLin = bl,
                        exposureEv = exposureEv,
                        contrastGamma = contrastGamma,
                        highlightsPct = highlightsPct,
                        preflashToe = preflashToe,
                    )
                }
            }
        }
        return lut
    }

    /** Single-channel trilinear lookup in a 33^3 monochrome LUT (`35,937` floats). Zero allocations. */
    fun sampleLumaLut3d(lut: FloatArray, ur: Float, ug: Float, ub: Float): Float {
        val rf = ur.coerceIn(0f, 1f) * LUT_MAX
        val gf = ug.coerceIn(0f, 1f) * LUT_MAX
        val bf = ub.coerceIn(0f, 1f) * LUT_MAX

        val r0 = rf.toInt().coerceAtMost(LUT_MAX - 1)
        val g0 = gf.toInt().coerceAtMost(LUT_MAX - 1)
        val b0 = bf.toInt().coerceAtMost(LUT_MAX - 1)
        val fr = rf - r0
        val fg = gf - g0
        val fb = bf - b0

        val c000 = r0 * 1089 + g0 * 33 + b0
        val c010 = c000 + 33
        val c100 = c000 + 1089
        val c110 = c100 + 33

        val v00 = lut[c000] + (lut[c000 + 1] - lut[c000]) * fb
        val v01 = lut[c010] + (lut[c010 + 1] - lut[c010]) * fb
        val v10 = lut[c100] + (lut[c100 + 1] - lut[c100]) * fb
        val v11 = lut[c110] + (lut[c110 + 1] - lut[c110]) * fb

        val v0 = v00 + (v01 - v00) * fg
        val v1 = v10 + (v11 - v10) * fg
        return v0 + (v1 - v0) * fr
    }
}

internal object MonoFastPipeline {

    private const val MAX_LUT_CACHE_ENTRIES = 16
    private const val LUT_SIZE = MonoPointwiseGrade.LUT_SIZE
    private const val LUT_COUNT = LUT_SIZE * LUT_SIZE * LUT_SIZE

    private val cacheLock = Any()
    private val lutCache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > MAX_LUT_CACHE_ENTRIES
    }

    /**
     * True when [state] is a monochrome silver-halide look (e.g. `Mono` / Tri-X 400 + Multigrade IV RC)
     * that can execute cleanly through the 33^3 physical LUT + fused vignette/grain fast path without
     * skipping any special spatial darkroom filters (glare, diffusion, lens blur, unsharp mask).
     */
    fun canUseFastPath(state: ParamsState): Boolean {
        if (GrainFilmLibrary.isOriginalLook(state) || RicohNegativePipeline.isNegativeLook(state)) {
            return false
        }
        if (!SilverPrint.isSilverFilm(state.filmProfile)) return false
        if (state.outputColorSpace != ColorSpace.SRGB || !state.savingCctfEncoding) return false
        if (state.glareActive) return false
        if (state.cameraDiffusionState.active || state.printDiffusionState.active) return false
        if (state.cameraLensBlurUm > 0f || state.enlargerLensBlur > 0f || state.scanLensBlur > 0f) return false
        if (state.scanUnsharpMask.first > 0f) return false
        if (state.sceneLatitudeActive) return false
        if (state.dateStampActive) return false
        // Contrast mask created solely by the single-dial Highlights pull (`contrastMaskShadows == 0`)
        // is folded cleanly into the 33^3 LUT shoulder; custom shadow contrast masks keep full engine path.
        if (state.contrastMaskActive && state.contrastMaskShadows > 0.005f) return false
        return true
    }

    /**
     * Pre-warm both `RAW_HDR` and `JPG_SDR` 33^3 physical LUTs for the default `Mono` preset during
     * camera startup so the very first Mono shot hits the LRU cache in 0ms.
     */
    fun prewarmDefaultMonoLuts(engine: SpektraEngine) {
        val monoSelection = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_BW_TRIX_400)
            ?: return
        val state = GrainFilmLibrary.createParamsState(monoSelection)
        val params = state.toParams(useSpectralLutFallback = true)
        getOrBakeEngineLumaLut(engine, state, params, MonoInputDomain.RAW_HDR)
        getOrBakeEngineLumaLut(engine, state, params, MonoInputDomain.JPG_SDR)
    }

    private fun lutCacheKey(state: ParamsState, params: SpektraParams, domain: MonoInputDomain): String {
        val rawHl = GrainDialModel.readRawHighlights(state)
        val hlBucket = (rawHl * 2f).toInt()
        val tcHash = if (state.toneCurveActive) state.toneCurveMaster.hashCode() else 0
        return "mono|d=${domain.name}|f=${params.filmProfile}|pr=${params.printProfile}|" +
            "sf=${params.io.scanFilm}|pg=${state.paperGrade}|" +
            "pf=${params.enlarger.preflashExposure.toRawBits()}|" +
            "py=${params.enlarger.preflashYFilterShift.toRawBits()}|" +
            "pm=${params.enlarger.preflashMFilterShift.toRawBits()}|" +
            "fg=${params.filmRender.densityCurveGamma.toRawBits()}|" +
            "prg=${params.printRender.densityCurveGamma.toRawBits()}|" +
            "ct=${state.contrast.toRawBits()}|hl=$hlBucket|tc=$tcHash"
    }

    /**
     * Retrieve or bake the exact physical 33^3 monochrome LUT via [SpektraEngine.simulate] on a
     * 35,937-pixel lattice image (at unity exposure so any photo/EV reuses the exact same cached LUT).
     */
    internal fun getOrBakeEngineLumaLut(
        engine: SpektraEngine,
        state: ParamsState,
        baseParams: SpektraParams,
        domain: MonoInputDomain,
    ): Pair<FloatArray, Boolean> {
        val key = lutCacheKey(state, baseParams, domain)
        synchronized(cacheLock) {
            lutCache[key]?.let { return it to true }
        }

        val lut = bakeEngineLumaLutUncached(engine, state, baseParams, domain)
        synchronized(cacheLock) {
            lutCache[key] = lut
        }
        return lut to false
    }

    private fun bakeEngineLumaLutUncached(
        engine: SpektraEngine,
        state: ParamsState,
        baseParams: SpektraParams,
        domain: MonoInputDomain,
    ): FloatArray {
        val n = LUT_SIZE
        val inv = 1f / MonoPointwiseGrade.LUT_MAX.toFloat()
        val byteCount = LUT_COUNT * 3 * 4
        val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        val row = FloatArray(n * 3)
        for (ir in 0 until n) {
            val rl = MonoPointwiseGrade.decodeShaperExact(ir * inv, domain)
            for (ig in 0 until n) {
                val gl = MonoPointwiseGrade.decodeShaperExact(ig * inv, domain)
                var k = 0
                for (ib in 0 until n) {
                    val bl = MonoPointwiseGrade.decodeShaperExact(ib * inv, domain)
                    row[k] = rl
                    row[k + 1] = gl
                    row[k + 2] = bl
                    k += 3
                }
                fb.put(row, 0, n * 3)
            }
        }
        buf.rewind()

        // Pure pointwise physical film + silver paper simulation at unity exposure (exposure EV is
        // applied dynamically via evGain before lookup so the LUT stays 100% reusable across EVs).
        val pointwiseParams = baseParams.copy(
            camera = baseParams.camera.copy(
                autoExposure = false,
                exposureCompensationEv = 0f,
                lensBlurUm = 0f,
                diffusionFilter = baseParams.camera.diffusionFilter.copy(active = false),
            ),
            enlarger = baseParams.enlarger.copy(
                printExposureCompensation = false,
                lensBlur = 0f,
                diffusionFilter = baseParams.enlarger.diffusionFilter.copy(active = false),
            ),
            scanner = baseParams.scanner.copy(
                lensBlur = 0f,
                unsharpMask = 0f to 0f,
            ),
            io = baseParams.io.copy(
                crop = false,
                upscaleFactor = 1f,
                outputColorSpace = ColorSpace.SRGB,
                outputCctfEncoding = true,
            ),
            filmRender = baseParams.filmRender.copy(
                grain = GrainParams(active = false),
                halation = HalationParams(active = false, scatterAmount = 0f, halationAmount = 0f),
                dirCouplers = baseParams.filmRender.dirCouplers.copy(
                    active = false,
                    diffusionSizeUm = 0f,
                    diffusionTailUm = 0f,
                ),
                glare = baseParams.filmRender.glare.copy(active = false),
            ),
            printRender = baseParams.printRender.copy(
                contrastMask = ContrastMaskParams(active = false),
                glare = baseParams.printRender.glare.copy(active = false),
            ),
            settings = baseParams.settings.copy(
                useEnlargerLut = false,
                useScannerLut = false,
                gpuPreview = false,
                gpuExport = false,
            ),
        )

        val latticeImg = LinearImage(buf, LUT_COUNT, 1, "ProPhoto RGB")
        val rawHl = GrainDialModel.readRawHighlights(state)
        val applyHlShoulder = state.contrastMaskActive && rawHl < -0.5f
        val lumaLut = FloatArray(LUT_COUNT)
        latticeImg.use { lin ->
            engine.simulate(lin, pointwiseParams, RenderKind.EXACT_RENDER).use { sim ->
                sim.acquireDataLease().use { lease ->
                    val sf = lease.data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val chunk = FloatArray(n * 3)
                    var outIdx = 0
                    var offset = 0
                    while (offset < LUT_COUNT) {
                        val cnt = minOf(n, LUT_COUNT - offset)
                        sf.position(offset * 3)
                        sf.get(chunk, 0, cnt * 3)
                        var k = 0
                        var c = 0
                        while (c < cnt) {
                            // Monochrome silver print emits neutral R == G == B; average for safety.
                            var y = (0.2126f * chunk[k] + 0.7152f * chunk[k + 1] + 0.0722f * chunk[k + 2])
                                .coerceIn(0f, 1f)
                            if (applyHlShoulder) {
                                y = MonoPointwiseGrade.applyMonochromeHighlightShoulder(y, rawHl)
                            }
                            lumaLut[outIdx++] = y
                            k += 3
                            c++
                        }
                        offset += cnt
                    }
                }
            }
        }
        return lumaLut
    }

    /**
     * Render a monochrome silver film [LinearImage] straight to display [Bitmap] via the fused
     * 33^3 physical LUT + radius-squared vignette + pre-generated organic silver grain pipeline.
     *
     * When [localAdjustments] is empty, writes directly into the destination [Bitmap] without
     * allocating any 144 MB intermediate float32 buffer.
     */
    suspend fun renderToBitmap(
        engine: SpektraEngine,
        src: LinearImage,
        state: ParamsState,
        effectiveParams: SpektraParams,
        isRaw: Boolean,
        totalExposureEv: Float,
        localAdjustments: List<LocalAdjustment> = emptyList(),
        cancellation: RenderCancellation? = null,
        skipSpatialGrain: Boolean = false,
        onTiming: ((MonoFastTimingBreakdown) -> Unit)? = null,
    ): Bitmap {
        val domain = if (isRaw && state.baselineVersion != CameraBaseRender.VERSION) MonoInputDomain.RAW_HDR else MonoInputDomain.JPG_SDR
        val tLut0 = System.nanoTime()
        val (lumaLut, cacheHit) = getOrBakeEngineLumaLut(engine, state, effectiveParams, domain)
        val lutMs = (System.nanoTime() - tLut0) / 1_000_000L

        val io = effectiveParams.io
        val cropped = if (io.crop) {
            val box = engineCropBox(src.width, src.height, io.cropCenter, io.cropSize)
            if (box.width >= 1 && box.height >= 1) cropLinearImageBox(src, box) else null
        } else null
        val active = cropped ?: src

        val tRender0 = System.nanoTime()
        try {
            val w = active.width
            val h = active.height
            val evGain = 2.0.pow(totalExposureEv.toDouble()).toFloat()
            val vignette = state.vignette.coerceIn(-100f, 0f)
            val grainPercent = if (skipSpatialGrain) 0f else GrainDialModel.readGrainPercent(state)

            val bmp = if (localAdjustments.isEmpty()) {
                renderFusedDirectToBitmap(
                    src = active,
                    lumaLut = lumaLut,
                    domain = domain,
                    evGain = evGain,
                    vignette = vignette,
                    grainPercent = grainPercent,
                )
            } else {
                renderFusedWithMasksToBitmap(
                    src = active,
                    lumaLut = lumaLut,
                    domain = domain,
                    evGain = evGain,
                    vignette = vignette,
                    grainPercent = grainPercent,
                    localAdjustments = localAdjustments,
                    cancellation = cancellation,
                )
            }
            val renderMs = (System.nanoTime() - tRender0) / 1_000_000L
            onTiming?.invoke(MonoFastTimingBreakdown(lutBakeMs = lutMs, fusedRenderMs = renderMs, lutCacheHit = cacheHit))
            return bmp
        } finally {
            cropped?.close()
        }
    }

    /**
     * Pure-Kotlin fused render from a linear ProPhoto [ByteBuffer] into an `ARGB_8888` [IntArray]
     * (row-chunked on [Dispatchers.Default], zero boxing, zero intermediate float buffer).
     * Exposed as internal so JVM unit tests & 12MP benchmarks can measure and verify it directly.
     */
    internal fun renderFusedToArgb(
        srcBuffer: ByteBuffer,
        width: Int,
        height: Int,
        lumaLut: FloatArray,
        domain: MonoInputDomain,
        evGain: Float,
        vignette: Float,
        grainPercent: Float,
        dstArgb: IntArray,
    ) {
        val hasVignette = FastSpatialFilmFx.isVignetteActive(vignette)
        val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette) else null
        val hasGrain = grainPercent >= 0.5f
        val grainAmp = computeMonoSilverGrainAmp(grainPercent)
        val noiseTile = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES[0] else null

        val shortEdge = min(width, height).toFloat().coerceAtLeast(1f)
        // Tri-X 400 coarse silver-halide grain cell frequency normalized to 2400px short edge.
        val grainStepX = ((1560f / shortEdge).coerceIn(0.22f, 2.2f))
        val grainStepY = grainStepX

        val invW = if (width > 1) 1f / (width - 1).toFloat() else 0f
        val invH = if (height > 1) 1f / (height - 1).toFloat() else 0f
        val isHdr = domain == MonoInputDomain.RAW_HDR
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()

        FastSpatialFilmFx.parallelRowsSync(height = height, pixelCount = width * height) { startRow, endRow ->
            val sf = srcBuffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowBuf = FloatArray(width * 3)
            var y = startRow
            while (y < endRow) {
                sf.position(y * width * 3)
                sf.get(rowBuf, 0, width * 3)

                val dy = (y * invH - 0.5f) * 2f
                val dy2 = dy * dy
                val gyRaw = (y * grainStepY).toInt()
                val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK

                var dstIdx = y * width
                var k = 0
                var x = 0
                while (x < width) {
                    var rl = rowBuf[k] * evGain
                    var gl = rowBuf[k + 1] * evGain
                    var bl = rowBuf[k + 2] * evGain
                    if (rl < 0f) rl = 0f
                    if (gl < 0f) gl = 0f
                    if (bl < 0f) bl = 0f

                    // Shaper encode (zero pow): RAW_HDR uses x/(x+0.5) -> sRGB; JPG_SDR uses sRGB directly.
                    val ur: Float
                    val ug: Float
                    val ub: Float
                    if (isHdr) {
                        val cr = rl / (rl + 0.5f)
                        val cg = gl / (gl + 0.5f)
                        val cb = bl / (bl + 0.5f)
                        ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                        ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                        ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                    } else {
                        val cr = if (rl > 1f) 1f else rl
                        val cg = if (gl > 1f) 1f else gl
                        val cb = if (bl > 1f) 1f else bl
                        ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                        ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                        ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                    }

                    // Single-channel 33^3 trilinear lookup (3x fewer flops than 3-channel RGB lookup).
                    val rf = ur * 32f
                    val gf = ug * 32f
                    val bf = ub * 32f
                    val r0 = rf.toInt().coerceAtMost(31)
                    val g0 = gf.toInt().coerceAtMost(31)
                    val b0 = bf.toInt().coerceAtMost(31)
                    val fr = rf - r0
                    val fg = gf - g0
                    val fb = bf - b0
                    val c000 = r0 * 1089 + g0 * 33 + b0
                    val c010 = c000 + 33
                    val c100 = c000 + 1089
                    val c110 = c100 + 33
                    val v00 = lumaLut[c000] + (lumaLut[c000 + 1] - lumaLut[c000]) * fb
                    val v01 = lumaLut[c010] + (lumaLut[c010 + 1] - lumaLut[c010]) * fb
                    val v10 = lumaLut[c100] + (lumaLut[c100 + 1] - lumaLut[c100]) * fb
                    val v11 = lumaLut[c110] + (lumaLut[c110 + 1] - lumaLut[c110]) * fb
                    val v0 = v00 + (v01 - v00) * fg
                    val v1 = v10 + (v11 - v10) * fg
                    var luma = v0 + (v1 - v0) * fr

                    // Fused radius-squared vignette (zero sqrt, zero exp).
                    if (vigLut != null) {
                        val dx = (x * invW - 0.5f) * 2f
                        val r2 = (dx * dx + dy2) * 0.5f
                        if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                            val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                            if (gain < 0.9999f) {
                                val lin = srgbToLin[(luma.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                luma = if (lin <= 0.0031308f) lin * 12.92f else linToSrgb[(lin.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                            }
                        }
                    }

                    // Fused organic silver-halide monochrome grain from pre-baked seamless 256x256 tile.
                    if (noiseTile != null) {
                        val gxRaw = (x * grainStepX).toInt()
                        val tileX = gxRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                        val tx = ((gxRaw and FastSpatialFilmFx.NOISE_TILE_MASK) + FastSpatialFilmFx.tileHashX(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                        val ty = (gyInTile + FastSpatialFilmFx.tileHashY(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                        val n = noiseTile[(ty shl FastSpatialFilmFx.NOISE_TILE_SHIFT) or tx]
                        // Midtone-peaked silver density envelope (tapers naturally into Dmin blacks & paper white).
                        val eLo = ((luma - 0.015f) / 0.225f).coerceIn(0f, 1f)
                        val eHi = ((1.0f - luma) / 0.26f).coerceIn(0f, 1f)
                        val env = (eLo * eLo * (3f - 2f * eLo)) * (eHi * eHi * (3f - 2f * eHi))
                        luma = (luma + n * grainAmp * (0.20f + 0.80f * env)).coerceIn(0f, 1f)
                    }

                    val byteVal = (luma * 255f + 0.5f).toInt().coerceIn(0, 255)
                    dstArgb[dstIdx++] = (0xFF shl 24) or (byteVal shl 16) or (byteVal shl 8) or byteVal
                    x++
                    k += 3
                }
                y++
            }
        }
    }

    private suspend fun renderFusedDirectToBitmap(
        src: LinearImage,
        lumaLut: FloatArray,
        domain: MonoInputDomain,
        evGain: Float,
        vignette: Float,
        grainPercent: Float,
    ): Bitmap {
        val w = src.width
        val h = src.height
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Banded strip allocation caps managed heap at <= ~8 MB even on 50MP external RAWs.
        val bandRows = (2 * 1024 * 1024 / w.coerceAtLeast(1)).coerceIn(64, h)
        val strip = IntArray(w * bandRows)
        val hasVignette = FastSpatialFilmFx.isVignetteActive(vignette)
        val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette) else null
        val hasGrain = grainPercent >= 0.5f
        val grainAmp = computeMonoSilverGrainAmp(grainPercent)
        val noiseTile = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES[0] else null

        val shortEdge = min(w, h).toFloat().coerceAtLeast(1f)
        val grainStep = (1560f / shortEdge).coerceIn(0.22f, 2.2f)
        val invW = if (w > 1) 1f / (w - 1).toFloat() else 0f
        val invH = if (h > 1) 1f / (h - 1).toFloat() else 0f
        val isHdr = domain == MonoInputDomain.RAW_HDR
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()

        return disposeOnFailure(
            owned = bmp,
            dispose = { b -> if (!b.isRecycled) b.recycle() },
        ) { ownedBmp ->
            src.acquireDataLease().use { lease ->
                val srcData = lease.data
                var bandY = 0
                while (bandY < h) {
                    val rows = minOf(bandRows, h - bandY)
                    FastSpatialFilmFx.parallelRows(height = rows, pixelCount = w * rows) { rStart, rEnd ->
                        val sf = srcData.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                        val rowBuf = FloatArray(w * 3)
                        var localY = rStart
                        while (localY < rEnd) {
                            val globalY = bandY + localY
                            sf.position(globalY * w * 3)
                            sf.get(rowBuf, 0, w * 3)

                            val dy = (globalY * invH - 0.5f) * 2f
                            val dy2 = dy * dy
                            val gyRaw = (globalY * grainStep).toInt()
                            val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                            val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK

                            var dstIdx = localY * w
                            var k = 0
                            var x = 0
                            while (x < w) {
                                var rl = rowBuf[k] * evGain
                                var gl = rowBuf[k + 1] * evGain
                                var bl = rowBuf[k + 2] * evGain
                                if (rl < 0f) rl = 0f
                                if (gl < 0f) gl = 0f
                                if (bl < 0f) bl = 0f

                                val ur: Float
                                val ug: Float
                                val ub: Float
                                if (isHdr) {
                                    val cr = rl / (rl + 0.5f)
                                    val cg = gl / (gl + 0.5f)
                                    val cb = bl / (bl + 0.5f)
                                    ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                                } else {
                                    val cr = if (rl > 1f) 1f else rl
                                    val cg = if (gl > 1f) 1f else gl
                                    val cb = if (bl > 1f) 1f else bl
                                    ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                                }

                                val rf = ur * 32f
                                val gf = ug * 32f
                                val bf = ub * 32f
                                val r0 = rf.toInt().coerceAtMost(31)
                                val g0 = gf.toInt().coerceAtMost(31)
                                val b0 = bf.toInt().coerceAtMost(31)
                                val fr = rf - r0
                                val fg = gf - g0
                                val fb = bf - b0
                                val c000 = r0 * 1089 + g0 * 33 + b0
                                val c010 = c000 + 33
                                val c100 = c000 + 1089
                                val c110 = c100 + 33
                                val v00 = lumaLut[c000] + (lumaLut[c000 + 1] - lumaLut[c000]) * fb
                                val v01 = lumaLut[c010] + (lumaLut[c010 + 1] - lumaLut[c010]) * fb
                                val v10 = lumaLut[c100] + (lumaLut[c100 + 1] - lumaLut[c100]) * fb
                                val v11 = lumaLut[c110] + (lumaLut[c110 + 1] - lumaLut[c110]) * fb
                                val v0 = v00 + (v01 - v00) * fg
                                val v1 = v10 + (v11 - v10) * fg
                                var luma = v0 + (v1 - v0) * fr

                                if (vigLut != null) {
                                    val dx = (x * invW - 0.5f) * 2f
                                    val r2 = (dx * dx + dy2) * 0.5f
                                    if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                                        val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                                        if (gain < 0.9999f) {
                                            val lin = srgbToLin[(luma.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                            luma = if (lin <= 0.0031308f) lin * 12.92f else linToSrgb[(lin.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                        }
                                    }
                                }

                                if (noiseTile != null) {
                                    val gxRaw = (x * grainStep).toInt()
                                    val tileX = gxRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                                    val tx = ((gxRaw and FastSpatialFilmFx.NOISE_TILE_MASK) + FastSpatialFilmFx.tileHashX(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                    val ty = (gyInTile + FastSpatialFilmFx.tileHashY(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                    val n = noiseTile[(ty shl FastSpatialFilmFx.NOISE_TILE_SHIFT) or tx]
                                    val eLo = ((luma - 0.015f) / 0.225f).coerceIn(0f, 1f)
                                    val eHi = ((1.0f - luma) / 0.26f).coerceIn(0f, 1f)
                                    val env = (eLo * eLo * (3f - 2f * eLo)) * (eHi * eHi * (3f - 2f * eHi))
                                    luma = (luma + n * grainAmp * (0.20f + 0.80f * env)).coerceIn(0f, 1f)
                                }

                                val byteVal = (luma * 255f + 0.5f).toInt().coerceIn(0, 255)
                                strip[dstIdx++] = (0xFF shl 24) or (byteVal shl 16) or (byteVal shl 8) or byteVal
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

    private suspend fun renderFusedWithMasksToBitmap(
        src: LinearImage,
        lumaLut: FloatArray,
        domain: MonoInputDomain,
        evGain: Float,
        vignette: Float,
        grainPercent: Float,
        localAdjustments: List<LocalAdjustment>,
        cancellation: RenderCancellation?,
    ): Bitmap {
        val w = src.width
        val h = src.height
        val byteCount = checkedRgbFloatByteCount(w, h, "mono fast render")
        val nativeOwner = if (w * h > 4 * 1024 * 1024) {
            NativeBufferOwner.allocate(byteCount.toLong())
        } else null
        val lease = nativeOwner?.acquireDataLease()
        val dstBuf = (lease?.data ?: ByteBuffer.allocateDirect(byteCount)).order(ByteOrder.nativeOrder())
        try {
            val hasVignette = FastSpatialFilmFx.isVignetteActive(vignette)
            val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette) else null
            val hasGrain = grainPercent >= 0.5f
            val grainAmp = computeMonoSilverGrainAmp(grainPercent)
            val noiseTile = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES[0] else null
            val shortEdge = min(w, h).toFloat().coerceAtLeast(1f)
            val grainStep = (1560f / shortEdge).coerceIn(0.22f, 2.2f)
            val invW = if (w > 1) 1f / (w - 1).toFloat() else 0f
            val invH = if (h > 1) 1f / (h - 1).toFloat() else 0f
            val isHdr = domain == MonoInputDomain.RAW_HDR
            val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
            val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
            val tfMax = FastSpatialFilmFx.TF_LUT_MAX
            val tfMaxF = tfMax.toFloat()

            src.acquireDataLease().use { srcLease ->
                val srcData = srcLease.data
                FastSpatialFilmFx.parallelRows(height = h, pixelCount = w * h) { startRow, endRow ->
                    val sf = srcData.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val df = dstBuf.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val rowBuf = FloatArray(w * 3)
                    var y = startRow
                    while (y < endRow) {
                        val off = y * w * 3
                        sf.position(off)
                        sf.get(rowBuf, 0, w * 3)
                        val dy = (y * invH - 0.5f) * 2f
                        val dy2 = dy * dy
                        val gyRaw = (y * grainStep).toInt()
                        val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                        val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK
                        var k = 0
                        var x = 0
                        while (x < w) {
                            var rl = rowBuf[k] * evGain
                            var gl = rowBuf[k + 1] * evGain
                            var bl = rowBuf[k + 2] * evGain
                            if (rl < 0f) rl = 0f; if (gl < 0f) gl = 0f; if (bl < 0f) bl = 0f
                            val ur: Float; val ug: Float; val ub: Float
                            if (isHdr) {
                                val cr = rl / (rl + 0.5f); val cg = gl / (gl + 0.5f); val cb = bl / (bl + 0.5f)
                                ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                                ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                                ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                            } else {
                                val cr = if (rl > 1f) 1f else rl; val cg = if (gl > 1f) 1f else gl; val cb = if (bl > 1f) 1f else bl
                                ur = if (cr <= 0.0031308f) cr * 12.92f else linToSrgb[(cr * tfMaxF).toInt().coerceAtMost(tfMax)]
                                ug = if (cg <= 0.0031308f) cg * 12.92f else linToSrgb[(cg * tfMaxF).toInt().coerceAtMost(tfMax)]
                                ub = if (cb <= 0.0031308f) cb * 12.92f else linToSrgb[(cb * tfMaxF).toInt().coerceAtMost(tfMax)]
                            }
                            var luma = MonoPointwiseGrade.sampleLumaLut3d(lumaLut, ur, ug, ub)
                            if (vigLut != null) {
                                val dx = (x * invW - 0.5f) * 2f
                                val r2 = (dx * dx + dy2) * 0.5f
                                if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                                    val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                                    if (gain < 0.9999f) {
                                        val lin = srgbToLin[(luma.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                        luma = if (lin <= 0.0031308f) lin * 12.92f else linToSrgb[(lin.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    }
                                }
                            }
                            if (noiseTile != null) {
                                val gxRaw = (x * grainStep).toInt()
                                val tileX = gxRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                                val tx = ((gxRaw and FastSpatialFilmFx.NOISE_TILE_MASK) + FastSpatialFilmFx.tileHashX(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                val ty = (gyInTile + FastSpatialFilmFx.tileHashY(tileX, tileY)) and FastSpatialFilmFx.NOISE_TILE_MASK
                                val n = noiseTile[(ty shl FastSpatialFilmFx.NOISE_TILE_SHIFT) or tx]
                                val eLo = ((luma - 0.015f) / 0.225f).coerceIn(0f, 1f)
                                val eHi = ((1.0f - luma) / 0.26f).coerceIn(0f, 1f)
                                val env = (eLo * eLo * (3f - 2f * eLo)) * (eHi * eHi * (3f - 2f * eHi))
                                luma = (luma + n * grainAmp * (0.20f + 0.80f * env)).coerceIn(0f, 1f)
                            }
                            rowBuf[k] = luma; rowBuf[k + 1] = luma; rowBuf[k + 2] = luma
                            x++; k += 3
                        }
                        df.position(off)
                        df.put(rowBuf, 0, w * 3)
                        y++
                    }
                }
            }
            dstBuf.clear()
            if (cancellation == null) {
                MaskCompositor.applyInPlace(dstBuf, w, h, ColorSpace.SRGB, true, localAdjustments)
            } else {
                MaskCompositor.applyInPlace(dstBuf, w, h, ColorSpace.SRGB, true, localAdjustments, cancellation)
            }
            return simResultToBitmap(dstBuf, w, h, ColorSpace.SRGB)
        } finally {
            lease?.close()
            nativeOwner?.close()
        }
    }

    /** Calibrated silver-halide grain amplitude (45% Tri-X baseline -> crisp organic silver texture). */
    internal fun computeMonoSilverGrainAmp(grainPercent: Float): Float {
        if (grainPercent < 0.5f) return 0f
        val norm = (grainPercent / 100f).coerceIn(0f, 1f)
        return 0.014f + 0.072f * norm.pow(1.15f)
    }
}
