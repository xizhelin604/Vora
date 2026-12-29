/*
 * Spektrafilm for Android — Ricoh GR Negative Film post-develop Digital Grade Stage. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure Kotlin, JVM-testable post-develop digital look engine executing in the strict fixed order:
 *   1. Exposure & White Balance (+0.10 EV, WB +6% warm / Tint 0% base + user deltas)
 *   2. 7-point sRGB PCHIP Tone Curve + non-overlapping Highlights (-15%) / Shadows (+8%)
 *   3. Split Toning (Shadows 196° @ 2%, Highlights 44° @ 3%)
 *   4. Global Saturation (+3%) / Vibrance (+2%) + smooth Per-Hue HSL + Oklab Skin Tone (+8%)
 *   5. Vignette (-5% default, editable/closable to 0% in editor)
 *   6. Fine Post-Grade Grain (11% default, applied strictly LAST after all curves & color)
 *
 * Stages 1–4 are strictly pointwise and share one single evaluation kernel for:
 *   - 33^3 Camera2 GLES live viewfinder LUT baking (excluding Vignette, Grain & Halation)
 *   - JPG direct digital grading (skipping neutral film develop to prevent double-develop washout)
 *   - RAW post-neutral-develop digital grading (after neutral Portra 400 + Endura develop)
 */
package com.spectrafilm.app

import com.spectrafilm.engine.ColorSpace
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Exact 7-knot Fritsch-Carlson PCHIP (Monotone Piecewise Cubic Hermite) tone curve in sRGB domain.
 * Guarantees exact knot interpolation (0% error), C^1 smoothness, strict monotonicity on [0, 1],
 * zero negative outputs, and zero overshoot/ringing.
 */
internal object RicohNegativeToneCurve {

    val KNOT_X: FloatArray = floatArrayOf(
        0.00f, 0.10f, 0.25f, 0.50f, 0.75f, 0.90f, 1.00f,
    )
    val KNOT_Y: FloatArray = floatArrayOf(
        0.018f, 0.085f, 0.260f, 0.500f, 0.720f, 0.865f, 0.980f,
    )

    private val tangents: FloatArray = computeFritschCarlsonTangents(KNOT_X, KNOT_Y)

    private fun computeFritschCarlsonTangents(x: FloatArray, y: FloatArray): FloatArray {
        val n = x.size
        require(n >= 2 && y.size == n)
        val h = DoubleArray(n - 1) { i -> (x[i + 1] - x[i]).toDouble() }
        val delta = DoubleArray(n - 1) { i -> (y[i + 1] - y[i]).toDouble() / h[i] }
        val m = DoubleArray(n)

        // Interior knots: Brodlie weighted harmonic mean (SciPy PchipInterpolator formula).
        for (k in 1 until n - 1) {
            val dPrev = delta[k - 1]
            val dNext = delta[k]
            if (dPrev * dNext <= 0.0) {
                m[k] = 0.0
            } else {
                val w1 = 2.0 * h[k] + h[k - 1]
                val w2 = h[k] + 2.0 * h[k - 1]
                m[k] = (w1 + w2) / (w1 / dPrev + w2 / dNext)
            }
        }

        // Endpoint tangents: non-centered 3-point formula clamped to [0, 3*delta] for monotonicity.
        m[0] = endpointSlope(h[0], h[1], delta[0], delta[1])
        m[n - 1] = endpointSlope(h[n - 2], h[n - 3], delta[n - 2], delta[n - 3])

        // Fritsch-Carlson circle guard: alpha^2 + beta^2 <= 9 guarantees strict monotonicity.
        for (k in 0 until n - 1) {
            val d = delta[k]
            if (abs(d) < 1e-12) {
                m[k] = 0.0
                m[k + 1] = 0.0
            } else {
                val a = m[k] / d
                val b = m[k + 1] / d
                val norm2 = a * a + b * b
                if (norm2 > 9.0) {
                    val tau = 3.0 / sqrt(norm2)
                    m[k] = tau * a * d
                    m[k + 1] = tau * b * d
                }
            }
        }
        return FloatArray(n) { i -> m[i].toFloat() }
    }

    private fun endpointSlope(h0: Double, h1: Double, d0: Double, d1: Double): Double {
        var slope = ((2.0 * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
        if (slope * d0 <= 0.0) {
            slope = 0.0
        } else if (d0 * d1 <= 0.0 && abs(slope) > abs(3.0 * d0)) {
            slope = 3.0 * d0
        } else if (abs(slope) > abs(3.0 * d0)) {
            slope = 3.0 * d0
        }
        return slope
    }

    /** Evaluate the 7-point PCHIP curve in sRGB perceptual domain for [xIn] in [0, 1]. */
    fun evaluate(xIn: Float): Float {
        if (xIn <= KNOT_X[0]) return KNOT_Y[0]
        val last = KNOT_X.size - 1
        if (xIn >= KNOT_X[last]) return KNOT_Y[last]
        // Linear scan over 6 intervals (branch-predictor friendly, faster than binary search).
        var k = 0
        while (k < last - 1 && xIn > KNOT_X[k + 1]) k++
        val x0 = KNOT_X[k]
        val hk = KNOT_X[k + 1] - x0
        val t = (xIn - x0) / hk
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return (h00 * KNOT_Y[k] + h10 * hk * tangents[k] + h01 * KNOT_Y[k + 1] + h11 * hk * tangents[k + 1])
            .coerceIn(0f, 1f)
    }
}

/**
 * Full configuration for one execution of [RicohNegativeGrade].
 * All baseline values are carried explicitly so the grade is pure, deterministic, and versionable.
 */
internal data class RicohNegativeGradeConfig(
    /** Preset recipe version (v1 = Ricoh GR Negative Film baseline). */
    val presetVersion: Int = RicohNegativeGrade.PRESET_VERSION,
    /** Stage 1: Exposure EV (base +0.10 + user delta). */
    val exposureEv: Float = RicohNegativeGrade.BASE_EXPOSURE_EV,
    /** Stage 1: White balance temp % (base +6% warm + user delta). */
    val wbTemp: Float = RicohNegativeGrade.BASE_WB_TEMP,
    /** Stage 1: White balance tint % (base 0% + user delta). */
    val wbTint: Float = RicohNegativeGrade.BASE_WB_TINT,
    /** Stage 2: Contrast % [-100..+100] (0 = identity). */
    val contrast: Float = 0f,
    /** Stage 2: Highlights % (base -15% + user delta). */
    val highlights: Float = RicohNegativeGrade.BASE_HIGHLIGHTS,
    /** Stage 2: Shadows % (base +8%, focused on 20%–35% lower-midtones). */
    val shadows: Float = RicohNegativeGrade.BASE_SHADOWS,
    /** Stage 4: Global saturation % (base +3% + user saturation). */
    val saturation: Float = RicohNegativeGrade.BASE_SATURATION,
    /** Stage 4: Global vibrance % (base +2% + user vibrance). */
    val vibrance: Float = RicohNegativeGrade.BASE_VIBRANCE,
    /** Stage 4: Oklab skin-tone protection/warmth % (base +8% + user skin delta). */
    val skinTone: Float = RicohNegativeGrade.BASE_SKIN_TONE,
    /** Optional user gamut compression [0..100]. */
    val gamutCompress: Float = 0f,
    /** Stage 5: Vignette % [-100..0] (base -5%; 0 = off). */
    val vignette: Float = RicohNegativeGrade.BASE_VIGNETTE,
    /** Stage 6: Fine post-grade grain slider % [0..100] (base 11%; 0 = off, applied LAST). */
    val grainPercent: Float = RicohNegativeGrade.BASE_GRAIN_PERCENT,
    /** Optional ROI sub-region in normalized full-frame coordinates [x0, y0, x1, y1] for spatial vignette/grain. */
    val regionX0: Float = 0f,
    val regionY0: Float = 0f,
    val regionX1: Float = 1f,
    val regionY1: Float = 1f,
    /** Full-frame short edge in pixels (for resolution-normalized post-grade grain size). */
    val referenceShortEdgePx: Int = 0,
) {
    /** Cache key covering all pointwise Stages 1–4 parameters (for 33^3 LUT reuse). */
    fun pointwiseCacheKey(cs: ColorSpace, cctfEncoded: Boolean): String =
        "v=$presetVersion|cs=${cs.name}|cctf=$cctfEncoded|" +
            "ev=${exposureEv.toRawBits()}|wb=${wbTemp.toRawBits()}|ti=${wbTint.toRawBits()}|" +
            "co=${contrast.toRawBits()}|hl=${highlights.toRawBits()}|sh=${shadows.toRawBits()}|" +
            "sat=${saturation.toRawBits()}|vib=${vibrance.toRawBits()}|" +
            "sk=${skinTone.toRawBits()}|gc=${gamutCompress.toRawBits()}"

    /** Full cache key covering both pointwise + spatial parameters (for ExportCacheKey). */
    fun fullCacheKey(): String =
        "neg_v$presetVersion|ev=${exposureEv.toRawBits()}|wb=${wbTemp.toRawBits()}|" +
            "ti=${wbTint.toRawBits()}|co=${contrast.toRawBits()}|hl=${highlights.toRawBits()}|sh=${shadows.toRawBits()}|" +
            "sat=${saturation.toRawBits()}|vib=${vibrance.toRawBits()}|" +
            "sk=${skinTone.toRawBits()}|gc=${gamutCompress.toRawBits()}|" +
            "vig=${vignette.toRawBits()}|grn=${grainPercent.toRawBits()}"
}

internal object RicohNegativeGrade {
    const val PRESET_VERSION = 1

    // Exact Ricoh GR Negative Film baseline parameters (absolute percentages of full slider range).
    const val BASE_EXPOSURE_EV = 0.10f
    const val BASE_WB_TEMP = 6.0f
    const val BASE_WB_TINT = 0.0f
    const val BASE_HIGHLIGHTS = -15.0f
    const val BASE_SHADOWS = 8.0f
    const val BASE_SATURATION = 3.0f
    const val BASE_VIBRANCE = 2.0f
    const val BASE_SKIN_TONE = 8.0f
    const val BASE_VIGNETTE = -5.0f
    const val BASE_GRAIN_PERCENT = 11.0f

    // Split toning baseline constants: Shadows 196° @ 2%, Highlights 44° @ 3%.
    private const val SPLIT_SHADOW_HUE_DEG = 196f
    private const val SPLIT_SHADOW_STRENGTH = 0.02f
    private const val SPLIT_HIGHLIGHT_HUE_DEG = 44f
    private const val SPLIT_HIGHLIGHT_STRENGTH = 0.03f
    private const val SPLIT_CHROMA_SCALE = 0.14f

    // Per-hue HSL baseline constants.
    private const val RED_CENTER_DEG = 0f
    private const val RED_SIGMA_DEG = 22f
    private const val RED_SAT_DELTA = -0.05f
    private const val RED_HUE_DELTA_DEG = 2.0f

    private const val ORANGE_CENTER_DEG = 30f
    private const val ORANGE_SIGMA_DEG = 18f
    private const val ORANGE_LUM_DELTA = 0.02f

    private const val GREEN_CENTER_DEG = 120f
    private const val GREEN_SIGMA_DEG = 32f
    private const val GREEN_SAT_DELTA = -0.08f
    private const val GREEN_HUE_DELTA_DEG = 3.0f // strictly +3° toward cyan (180°), never olive/yellow!

    private const val BLUE_CENTER_DEG = 225f
    private const val BLUE_SIGMA_DEG = 35f
    private const val BLUE_SAT_DELTA = -0.05f

    private const val LUT_SIZE = 33
    private const val LUT_MAX = LUT_SIZE - 1
    private const val LUT_THRESHOLD_PIXELS = 65_536

    // Precomputed unit Oklab (a, b) tint directions for HSL 196° (cyan-blue) & 44° (warm amber).
    private val SHADOW_OKLAB_DIR: Pair<Float, Float> = hslHueToOklabUnitDir(SPLIT_SHADOW_HUE_DEG)
    private val HIGHLIGHT_OKLAB_DIR: Pair<Float, Float> = hslHueToOklabUnitDir(SPLIT_HIGHLIGHT_HUE_DEG)

    // Linear sRGB (D65) <-> Linear ProPhoto (D50) matrices matching ImagePipeline.kt & CameraLutViewfinder.kt.
    private val SRGB_TO_PROPHOTO = doubleArrayOf(
        0.5290825, 0.3303437, 0.1405738,
        0.0982640, 0.8734031, 0.0283329,
        0.0167029, 0.1176946, 0.8656026,
    )
    private val PROPHOTO_TO_SRGB = doubleArrayOf(
        2.0340429, -0.7275221, -0.3065211,
        -0.2289921, 1.2317125, -0.0027205,
        -0.0085287, -0.1532223, 1.1617509,
    )

    // Shader matrix from CameraLutViewfinder.kt (exact inverse for 33^3 preview LUT baking).
    private val VIEWFINDER_SRGB_TO_PROPHOTO = doubleArrayOf(
        0.529317, 0.330092, 0.140588,
        0.098368, 0.873465, 0.028169,
        0.016879, 0.117663, 0.865457,
    )
    private val VIEWFINDER_PROPHOTO_TO_SRGB: FloatArray =
        CreativeWhiteBalance.invert3x3(FloatArray(9) { VIEWFINDER_SRGB_TO_PROPHOTO[it].toFloat() })

    private const val MAX_LUT_CACHE_ENTRIES = 16
    private val lutCacheLock = Any()
    private val lutCache = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean =
            size > MAX_LUT_CACHE_ENTRIES
    }

    /**
     * Build the linear-sRGB 3x3 WB matrix corresponding to [wbTemp]/[wbTint] (Bradford CAT conjugated
     * from ProPhoto working space so warm/tint shifts stay consistent with [CreativeWhiteBalance]).
     */
    internal fun linearSrgbWbMatrix(wbTemp: Float, wbTint: Float): FloatArray {
        if (CreativeWhiteBalance.isNeutral(wbTemp, wbTint)) {
            return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        val mPro = CreativeWhiteBalance.matrix(wbTemp, wbTint)
        val mProD = DoubleArray(9) { mPro[it].toDouble() }
        val tmp = CreativeWhiteBalance.mul3(mProD, SRGB_TO_PROPHOTO)
        val res = CreativeWhiteBalance.mul3(PROPHOTO_TO_SRGB, tmp)
        return FloatArray(9) { res[it].toFloat() }
    }

    /**
     * Evaluate pointwise Stages 1–4 on one display-referred pixel ([rIn], [gIn], [bIn]) encoded in
     * [cs] per [cctfEncoded], writing the result into [out] (length >= 3).
     *
     * Strict order:
     *   1. Exposure & White Balance
     *   2. 7-point sRGB PCHIP Tone Curve + Highlights / Shadows
     *   3. Split Toning (Shadows 196° @ 2%, Highlights 44° @ 3%)
     *   4. Per-Hue HSL + Global Saturation/Vibrance + Oklab Skin Tone (+ optional GamutCompress)
     */
    fun evalPointwisePixel(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        config: RicohNegativeGradeConfig,
        wbMatrix: FloatArray,
        evGain: Float,
        cs: ColorSpace = ColorSpace.SRGB,
        cctfEncoded: Boolean = true,
        out: FloatArray,
    ) {
        // Decode to linear display RGB.
        var rl = OutputCctf.decode(cs, rIn, cctfEncoded)
        var gl = OutputCctf.decode(cs, gIn, cctfEncoded)
        var bl = OutputCctf.decode(cs, bIn, cctfEncoded)

        // --- Stage 1: Exposure & White Balance (linear domain) ---
        val wr = (wbMatrix[0] * rl + wbMatrix[1] * gl + wbMatrix[2] * bl) * evGain
        val wg = (wbMatrix[3] * rl + wbMatrix[4] * gl + wbMatrix[5] * bl) * evGain
        val wb = (wbMatrix[6] * rl + wbMatrix[7] * gl + wbMatrix[8] * bl) * evGain

        // Soft-compress linear headroom above 0.92 before sRGB curve so +0.10 EV never hard-clips bright highlights.
        rl = softCompressLinearHighlight(wr)
        gl = softCompressLinearHighlight(wg)
        bl = softCompressLinearHighlight(wb)

        // Encode into perceptual sRGB [0, 1] for Stage 2 Tone Curve & Highlights/Shadows.
        var sr = linearToSrgbExact(rl.coerceIn(0f, 1f))
        var sg = linearToSrgbExact(gl.coerceIn(0f, 1f))
        var sb = linearToSrgbExact(bl.coerceIn(0f, 1f))

        // --- Stage 2: 7-point sRGB PCHIP Tone Curve & Non-Overlapping Highlights/Shadows ---
        sr = RicohNegativeToneCurve.evaluate(sr)
        sg = RicohNegativeToneCurve.evaluate(sg)
        sb = RicohNegativeToneCurve.evaluate(sb)

        if (abs(config.contrast) >= 0.5f) {
            sr = ContrastCurve.curveAt(sr, config.contrast)
            sg = ContrastCurve.curveAt(sg, config.contrast)
            sb = ContrastCurve.curveAt(sb, config.contrast)
        }

        // Apply localized Shadows (+8% in 20%–35% lower-midtones, strictly 0 at black toe / 10% deep grey)
        // and non-overlapping Highlights (-15% base + user dial delta).
        val y = (0.2126f * sr + 0.7152f * sg + 0.0722f * sb).coerceIn(0f, 1f)
        val deltaY = computeHighlightsShadowsDelta(y, config.highlights, config.shadows)
        if (abs(deltaY) > 1e-6f && y > 1e-5f) {
            val targetY = (y + deltaY).coerceIn(0.015f, 0.995f)
            val ratio = targetY / y
            // Preserve subtle chromatic balance while scaling luminance smoothly.
            val blend = 0.72f
            sr = (sr * ratio * blend + (sr + deltaY) * (1f - blend)).coerceIn(0f, 1f)
            sg = (sg * ratio * blend + (sg + deltaY) * (1f - blend)).coerceIn(0f, 1f)
            sb = (sb * ratio * blend + (sb + deltaY) * (1f - blend)).coerceIn(0f, 1f)
        }

        // --- Stage 3: Split Toning (Oklab luminance-preserving chroma tint) ---
        rl = srgbToLinearExact(sr)
        gl = srgbToLinearExact(sg)
        bl = srgbToLinearExact(sb)
        applySplitToningLinear(rl, gl, bl, out)
        sr = linearToSrgbExact(out[0].coerceIn(0f, 1f))
        sg = linearToSrgbExact(out[1].coerceIn(0f, 1f))
        sb = linearToSrgbExact(out[2].coerceIn(0f, 1f))

        // --- Stage 4: Per-Hue HSL + Global Saturation/Vibrance + Oklab Skin Tone ---
        applyPerHueHslSrgb(sr, sg, sb, out)
        rl = srgbToLinearExact(out[0].coerceIn(0f, 1f))
        gl = srgbToLinearExact(out[1].coerceIn(0f, 1f))
        bl = srgbToLinearExact(out[2].coerceIn(0f, 1f))

        if (GamutCompress.isActive(config.gamutCompress)) {
            out[0] = rl; out[1] = gl; out[2] = bl
            GamutCompress.apply(out, config.gamutCompress)
            rl = out[0]; gl = out[1]; bl = out[2]
        }

        if (ColorGrade.isActive(config.saturation, config.vibrance)) {
            out[0] = rl; out[1] = gl; out[2] = bl
            Oklab.scaleChromaLinear(out, config.saturation / 100f, config.vibrance / 100f)
            rl = out[0]; gl = out[1]; bl = out[2]
        }

        if (SkinToneGrade.isActive(config.skinTone)) {
            out[0] = rl; out[1] = gl; out[2] = bl
            SkinToneGrade.applyLinearRgb(out, config.skinTone)
            rl = out[0]; gl = out[1]; bl = out[2]
        }

        // Re-encode into output space.
        out[0] = OutputCctf.encode(cs, rl.coerceIn(0f, 1f), cctfEncoded)
        out[1] = OutputCctf.encode(cs, gl.coerceIn(0f, 1f), cctfEncoded)
        out[2] = OutputCctf.encode(cs, bl.coerceIn(0f, 1f), cctfEncoded)
    }

    /**
     * Apply the complete Ricoh GR Negative Film Digital Grade Stage (Stages 1–6) in place to
     * interleaved float32 RGB buffer [data] of dimensions [width] x [height]:
     *   - Stages 1–4: Pointwise grade (33^3 LUT accelerated for full images, exact per-pixel for small buffers)
     *   - Stage 5: Natural radial Vignette (when [config.vignette] != 0)
     *   - Stage 6: Resolution-normalized fine Post-Grade Grain (when [config.grainPercent] > 0, strictly LAST)
     */
    fun applyInPlace(
        data: ByteBuffer,
        width: Int,
        height: Int,
        cs: ColorSpace,
        cctfEncoded: Boolean,
        config: RicohNegativeGradeConfig,
        skipSpatialGrain: Boolean = false,
    ) {
        val n = width * height
        if (n <= 0) return
        val baseSlice = data.duplicate().order(ByteOrder.nativeOrder())
        val hasVignette = FastSpatialFilmFx.isVignetteActive(config.vignette)
        val hasGrain = !skipSpatialGrain && config.grainPercent >= 0.5f

        if (n < LUT_THRESHOLD_PIXELS) {
            // Exact per-pixel evaluation for tiny buffers / unit tests.
            val wbMat = linearSrgbWbMatrix(config.wbTemp, config.wbTint)
            val evGain = 2.0.pow(config.exposureEv.toDouble()).toFloat()
            val f = baseSlice.asFloatBuffer()
            val rgb = FloatArray(3)
            var i = 0
            while (i < n) {
                val k = i * 3
                evalPointwisePixel(f.get(k), f.get(k + 1), f.get(k + 2), config, wbMat, evGain, cs, cctfEncoded, rgb)
                f.put(k, rgb[0])
                f.put(k + 1, rgb[1])
                f.put(k + 2, rgb[2])
                i++
            }
            if (hasVignette || hasGrain) {
                applySpatialVignetteAndGrainInPlace(
                    baseSlice = baseSlice,
                    width = width,
                    height = height,
                    cctfEncoded = cctfEncoded,
                    vignette = if (hasVignette) config.vignette else 0f,
                    grainPercent = if (hasGrain) config.grainPercent else 0f,
                    regionX0 = config.regionX0,
                    regionY0 = config.regionY0,
                    regionX1 = config.regionX1,
                    regionY1 = config.regionY1,
                    referenceShortEdgePx = config.referenceShortEdgePx,
                )
            }
            return
        }

        val lut = getOrBuildPointwiseLut(cs, cctfEncoded, config)
        if (!hasVignette && !hasGrain) {
            val nativeOk = try {
                com.spectrafilm.engine.SpektraEngine.applyLut3dInPlace(
                    baseSlice, baseSlice.position(), n, lut, LUT_SIZE,
                )
            } catch (_: LinkageError) {
                false
            }
            if (!nativeOk) {
                applyFusedLutVignetteGrainInPlace(
                    baseSlice = baseSlice,
                    width = width,
                    height = height,
                    lut = lut,
                    cctfEncoded = cctfEncoded,
                    vignette = 0f,
                    grainPercent = 0f,
                    regionX0 = config.regionX0,
                    regionY0 = config.regionY0,
                    regionX1 = config.regionX1,
                    regionY1 = config.regionY1,
                    referenceShortEdgePx = config.referenceShortEdgePx,
                )
            }
            return
        }

        // Single-pass row-tiled parallel fusion on Dispatchers.Default:
        // 33^3 trilinear LUT lookup + r^2 vignette (zero sqrt) + pre-baked tiled grain.
        applyFusedLutVignetteGrainInPlace(
            baseSlice = baseSlice,
            width = width,
            height = height,
            lut = lut,
            cctfEncoded = cctfEncoded,
            vignette = if (hasVignette) config.vignette else 0f,
            grainPercent = if (hasGrain) config.grainPercent else 0f,
            regionX0 = config.regionX0,
            regionY0 = config.regionY0,
            regionX1 = config.regionX1,
            regionY1 = config.regionY1,
            referenceShortEdgePx = config.referenceShortEdgePx,
        )
    }

    /**
     * Bake the 33^3 live Camera2 GLES viewfinder LUT for Ricoh GR Negative Film.
     *
     * Camera2's preview stream is ALREADY ISP-developed display sRGB, which [CameraLutViewfinder]'s
     * fragment shader maps as:
     *   `camSrgb -> srgbToLinear -> VIEWFINDER_SRGB_TO_PROPHOTO -> shaperEncode -> LUT(B,G,R)`.
     *
     * Therefore, each 33^3 lattice coordinate `(ir, ig, ib)/32` in shaped ProPhoto space is
     * inverted back to its exact `camSrgb` pixel (`shaperDecode -> VIEWFINDER_PROPHOTO_TO_SRGB ->
     * linearToSrgb`) and passed through the EXACT pointwise Stages 1–4 of [evalPointwisePixel]
     * (strictly excluding neutral film develop, Vignette, Grain, and Halation).
     *
     * Result: 60 fps viewfinder matches developed JPG & RAW negatives with zero double-develop washout.
     */
    fun bakeViewfinderCubeLut(
        config: RicohNegativeGradeConfig = RicohNegativeGradeConfig(),
        size: Int = LUT_SIZE,
    ): CubeLut {
        val n = size.coerceAtLeast(2)
        val inv = 1f / (n - 1).toFloat()
        val rgb = FloatArray(n * n * n * 3)
        val wbMat = linearSrgbWbMatrix(config.wbTemp, config.wbTint)
        val evGain = 2.0.pow(config.exposureEv.toDouble()).toFloat()
        val mInv = VIEWFINDER_PROPHOTO_TO_SRGB
        val tmp = FloatArray(3)

        // CubeLut ordering: Blue fastest, Green middle, Red slowest (matches bakeCubeLut & GL_TEXTURE_3D).
        var idx = 0
        for (ir in 0 until n) {
            val pr = srgbToLinearExact(ir * inv)
            for (ig in 0 until n) {
                val pg = srgbToLinearExact(ig * inv)
                for (ib in 0 until n) {
                    val pb = srgbToLinearExact(ib * inv)
                    // Recover exact linear sRGB corresponding to this ProPhoto lattice point.
                    val lr = (mInv[0] * pr + mInv[1] * pg + mInv[2] * pb).coerceIn(0f, 1f)
                    val lg = (mInv[3] * pr + mInv[4] * pg + mInv[5] * pb).coerceIn(0f, 1f)
                    val lb = (mInv[6] * pr + mInv[7] * pg + mInv[8] * pb).coerceIn(0f, 1f)
                    val sr = linearToSrgbExact(lr)
                    val sg = linearToSrgbExact(lg)
                    val sb = linearToSrgbExact(lb)

                    evalPointwisePixel(
                        rIn = sr,
                        gIn = sg,
                        bIn = sb,
                        config = config,
                        wbMatrix = wbMat,
                        evGain = evGain,
                        cs = ColorSpace.SRGB,
                        cctfEncoded = true,
                        out = tmp,
                    )
                    rgb[idx] = tmp[0]
                    rgb[idx + 1] = tmp[1]
                    rgb[idx + 2] = tmp[2]
                    idx += 3
                }
            }
        }
        return CubeLut(size = n, rgb = rgb)
    }

    /** Pre-bake and cache the 33^3 pointwise grade LUT off-thread for zero-latency first frame. */
    fun prewarmPointwiseLut(
        cs: ColorSpace = ColorSpace.SRGB,
        cctfEncoded: Boolean = true,
        config: RicohNegativeGradeConfig = RicohNegativeGradeConfig(),
    ) {
        getOrBuildPointwiseLut(cs, cctfEncoded, config)
    }

    internal fun getOrBuildPointwiseLut(
        cs: ColorSpace,
        cctfEncoded: Boolean,
        config: RicohNegativeGradeConfig,
    ): FloatArray {
        val key = config.pointwiseCacheKey(cs, cctfEncoded)
        synchronized(lutCacheLock) {
            lutCache[key]?.let { return it }
        }
        val table = buildPointwiseLut(cs, cctfEncoded, config)
        synchronized(lutCacheLock) {
            lutCache[key] = table
        }
        return table
    }

    internal fun computePostGradeGrainAmp(grainPercent: Float): Float {
        if (grainPercent < 0.5f) return 0f
        val grainNorm = (grainPercent / 100f).coerceIn(0f, 1f)
        return (0.0085f + 0.056f * grainNorm.pow(1.25f)) *
            (0.45f + 0.55f * (grainNorm / 0.11f).coerceAtMost(1f))
    }

    private fun buildPointwiseLut(
        cs: ColorSpace,
        cctfEncoded: Boolean,
        config: RicohNegativeGradeConfig,
    ): FloatArray {
        val n = LUT_SIZE
        val inv = 1f / LUT_MAX.toFloat()
        val table = FloatArray(n * n * n * 3)
        val wbMat = linearSrgbWbMatrix(config.wbTemp, config.wbTint)
        val evGain = 2.0.pow(config.exposureEv.toDouble()).toFloat()
        val tmp = FloatArray(3)
        var idx = 0
        for (ir in 0 until n) {
            val rf = ir * inv
            for (ig in 0 until n) {
                val gf = ig * inv
                for (ib in 0 until n) {
                    val bf = ib * inv
                    evalPointwisePixel(rf, gf, bf, config, wbMat, evGain, cs, cctfEncoded, tmp)
                    table[idx] = tmp[0]
                    table[idx + 1] = tmp[1]
                    table[idx + 2] = tmp[2]
                    idx += 3
                }
            }
        }
        return table
    }

    /**
     * Single-pass fused worker: 33^3 trilinear LUT lookup + r^2 vignette (zero sqrt) + pre-baked
     * seamless organic grain on [Dispatchers.Default] row chunks with zero inner-loop allocations.
     */
    private fun applyFusedLutVignetteGrainInPlace(
        baseSlice: ByteBuffer,
        width: Int,
        height: Int,
        lut: FloatArray,
        cctfEncoded: Boolean,
        vignette: Float,
        grainPercent: Float,
        regionX0: Float,
        regionY0: Float,
        regionX1: Float,
        regionY1: Float,
        referenceShortEdgePx: Int,
    ) {
        val hasVignette = FastSpatialFilmFx.isVignetteActive(vignette)
        val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette) else null
        val hasGrain = grainPercent >= 0.5f
        val grainAmp = computePostGradeGrainAmp(grainPercent)
        val tiles = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES else null
        val tileLuma = tiles?.get(0)
        val tileR = tiles?.get(1)
        val tileG = tiles?.get(2)
        val tileB = tiles?.get(3)

        val fullShortEdge = if (referenceShortEdgePx > 0) {
            referenceShortEdgePx.toFloat()
        } else {
            val rxSpanTmp = (regionX1 - regionX0).coerceAtLeast(0.01f)
            val rySpanTmp = (regionY1 - regionY0).coerceAtLeast(0.01f)
            min(width / rxSpanTmp, height / rySpanTmp)
        }
        val grainGridFreq = (1920f / fullShortEdge.coerceAtLeast(1f)).coerceIn(0.18f, 2.2f)
        val grainScaleCoord = fullShortEdge * grainGridFreq
        val invW = if (width > 1) 1f / (width - 1).toFloat() else 0f
        val invH = if (height > 1) 1f / (height - 1).toFloat() else 0f
        val rxSpan = regionX1 - regionX0
        val rySpan = regionY1 - regionY0

        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()

        val n = LUT_SIZE
        val maxF = LUT_MAX.toFloat()
        val maxIdx = LUT_MAX - 1
        val strideR = n * n * 3
        val strideG = n * 3

        FastSpatialFilmFx.parallelRowsSync(height = height, pixelCount = width * height) { startRow, endRow ->
            val fb = baseSlice.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowBuf = FloatArray(width * 3)
            var y = startRow
            while (y < endRow) {
                val off = y * width * 3
                fb.position(off)
                fb.get(rowBuf, 0, width * 3)

                val ny = regionY0 + y * invH * rySpan
                val dy = (ny - 0.5f) * 2f
                val dy2 = dy * dy
                val gyRaw = (ny * grainScaleCoord).toInt()
                val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK

                var x = 0
                var k = 0
                while (x < width) {
                    // Stages 1–4: 33^3 trilinear LUT lookup
                    val ri = rowBuf[k].coerceIn(0f, 1f) * maxF
                    val gi = rowBuf[k + 1].coerceIn(0f, 1f) * maxF
                    val bi = rowBuf[k + 2].coerceIn(0f, 1f) * maxF

                    val r0 = ri.toInt().coerceAtMost(maxIdx)
                    val g0 = gi.toInt().coerceAtMost(maxIdx)
                    val b0 = bi.toInt().coerceAtMost(maxIdx)
                    val fr = ri - r0
                    val fg = gi - g0
                    val fbFrac = bi - b0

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

                    // Stage 5: r^2 vignette (zero sqrt, zero exp)
                    if (vigLut != null) {
                        val nx = regionX0 + x * invW * rxSpan
                        val dx = (nx - 0.5f) * 2f
                        val r2 = (dx * dx + dy2) * 0.5f
                        if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                            val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                            if (gain < 0.9999f) {
                                if (cctfEncoded) {
                                    val lr = srgbToLin[(r.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    val lg = srgbToLin[(g.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    val lb = srgbToLin[(b.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    r = if (lr <= 0.0031308f) lr * 12.92f else linToSrgb[(lr.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    g = if (lg <= 0.0031308f) lg * 12.92f else linToSrgb[(lg.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    b = if (lb <= 0.0031308f) lb * 12.92f else linToSrgb[(lb.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                } else {
                                    r = (r * gain).coerceIn(0f, 1f)
                                    g = (g * gain).coerceIn(0f, 1f)
                                    b = (b * gain).coerceIn(0f, 1f)
                                }
                            }
                        }
                    }

                    // Stage 6: Fine post-grade grain from pre-baked seamless 256x256 organic tiles
                    if (tileLuma != null) {
                        val nx = regionX0 + x * invW * rxSpan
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

                    rowBuf[k] = r
                    rowBuf[k + 1] = g
                    rowBuf[k + 2] = b
                    x++
                    k += 3
                }
                fb.position(off)
                fb.put(rowBuf, 0, width * 3)
                y++
            }
        }
    }

    // --- Stage 1 helper: soft linear highlight shoulder ---

    private fun softCompressLinearHighlight(v: Float): Float {
        if (v <= 0f) return 0f
        if (v <= 0.90f) return v
        val d = v - 0.90f
        val room = 0.10f
        return 0.90f + (d * room) / sqrt(room * room + d * d)
    }

    // --- Stage 2 helper: non-overlapping Highlights & 20%–35% Shadows ---

    /**
     * Localized highlights & shadows luminance adjustment in sRGB domain:
     *   - Shadows (+8% base): bell window strictly inside sRGB [0.14..0.46], peaking at 27.5%
     *     (20%–35% lower-midtones). Strictly 0 at 0% black toe and 10% deep grey so the 7-point
     *     PCHIP curve's dark anchor shape is never lifted or washed out.
     *   - Highlights (-15% base + user delta): the baseline -15% applies a gentle upper-shoulder
     *     roll-off concentrated above 78% (max ~-0.008 sRGB) so it never double-attenuates the
     *     7-point curve's 75%->72% / 90%->86.5% roll-off into muddy grey; user Highlights dial
     *     deltas (-100..+100) smoothly modulate the upper highlight shoulder [55%..100%].
     */
    internal fun computeHighlightsShadowsDelta(y: Float, highlightsPct: Float, shadowsPct: Float): Float {
        var delta = 0f

        // Shadows: raised-bell strictly inside lower-midtones (20%–35% target band), 0 at <=13% and >=47%.
        if (abs(shadowsPct) > 0.1f && y > 0.13f && y < 0.47f) {
            val shWeight = smoothstep(0.13f, 0.24f, y) * smoothstep(0.47f, 0.34f, y)
            // +8% -> ~+0.011 sRGB peak lift in 20%–35% band: breathable shadow detail without greying blacks.
            delta += (shadowsPct / 100f) * 0.14f * shWeight
        }

        // Highlights: separate gentle baseline recovery (-15%) from user dial delta so baseline
        // never double-crushes 75%->72% / 90%->86.5%, while user dial edits remain responsive.
        val baseHl = BASE_HIGHLIGHTS
        val userHlDelta = highlightsPct - baseHl
        if (abs(baseHl) > 0.1f && y > 0.78f) {
            // Very soft top-highlight shoulder roll-off above 78%, tapering cleanly near 98%.
            val topWeight = smoothstep(0.78f, 0.94f, y) * (1f - 0.35f * smoothstep(0.95f, 1.0f, y))
            delta += (baseHl / 100f) * 0.045f * topWeight
        }
        if (abs(userHlDelta) > 0.1f && y > 0.52f) {
            val userWeight = smoothstep(0.52f, 0.88f, y) * smoothstep(1.02f, 0.96f, y)
            delta += (userHlDelta / 100f) * 0.12f * userWeight
        }
        return delta
    }

    // --- Stage 3 helper: Oklab luminance-preserving Split Toning ---

    private fun applySplitToningLinear(rl: Float, gl: Float, bl: Float, out: FloatArray) {
        val l = 0.4122214708f * rl + 0.5363325363f * gl + 0.0514459929f * bl
        val m = 0.2119034982f * rl + 0.6806995451f * gl + 0.1073969566f * bl
        val s = 0.0883024619f * rl + 0.2817188376f * gl + 0.6299787005f * bl
        val l_ = cbrt(l); val m_ = cbrt(m); val s_ = cbrt(s)
        val okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
        var okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        var okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_

        // Smooth luminance weights: shadow tint tapers softly near pure black; highlight tint tapers near pure white.
        val wShadow = (1f - smoothstep(0.14f, 0.52f, okL)) * smoothstep(0.03f, 0.14f, okL)
        val wHighlight = smoothstep(0.54f, 0.88f, okL) * (1f - 0.55f * smoothstep(0.92f, 1.0f, okL))

        val cShadow = SPLIT_SHADOW_STRENGTH * SPLIT_CHROMA_SCALE * wShadow
        val cHighlight = SPLIT_HIGHLIGHT_STRENGTH * SPLIT_CHROMA_SCALE * wHighlight

        okA += cShadow * SHADOW_OKLAB_DIR.first + cHighlight * HIGHLIGHT_OKLAB_DIR.first
        okB += cShadow * SHADOW_OKLAB_DIR.second + cHighlight * HIGHLIGHT_OKLAB_DIR.second

        val l2 = okL + 0.3963377774f * okA + 0.2158037573f * okB
        val m2 = okL - 0.1055613458f * okA - 0.0638541728f * okB
        val s2 = okL - 0.0894841775f * okA - 1.2914855480f * okB
        val lc = l2 * l2 * l2; val mc = m2 * m2 * m2; val sc = s2 * s2 * s2
        out[0] = 4.0767416621f * lc - 3.3077115913f * mc + 0.2309699292f * sc
        out[1] = -1.2684380046f * lc + 2.6097574011f * mc - 0.3413193965f * sc
        out[2] = -0.0041960863f * lc - 0.7034186147f * mc + 1.7076147010f * sc
    }

    // --- Stage 4 helper: Smooth-weighted Per-Hue HSL ---

    internal fun applyPerHueHslSrgb(r: Float, g: Float, b: Float, out: FloatArray) {
        val cMax = max(r, max(g, b))
        val cMin = min(r, min(g, b))
        val delta = cMax - cMin
        val l = 0.5f * (cMax + cMin)
        if (delta < 1e-5f) {
            out[0] = r; out[1] = g; out[2] = b
            return
        }
        val s = delta / (1f - abs(2f * l - 1f)).coerceAtLeast(1e-5f)
        val satGuard = smoothstep(0.02f, 0.12f, s)
        if (satGuard < 1e-4f) {
            out[0] = r; out[1] = g; out[2] = b
            return
        }
        var h = when (cMax) {
            r -> 60f * (((g - b) / delta) % 6f)
            g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }
        if (h < 0f) h += 360f

        val wRed = hueGaussian(h, RED_CENTER_DEG, RED_SIGMA_DEG) * satGuard
        val wOrange = hueGaussian(h, ORANGE_CENTER_DEG, ORANGE_SIGMA_DEG) * satGuard
        val wGreen = hueGaussian(h, GREEN_CENTER_DEG, GREEN_SIGMA_DEG) * satGuard
        val wBlue = hueGaussian(h, BLUE_CENTER_DEG, BLUE_SIGMA_DEG) * satGuard

        // Red: sat -5%, hue +2° (toward orange); Green: sat -8%, hue +3° (toward cyan);
        // Blue: sat -5%; Orange/Skin: sat 0%, lum +2%.
        var h2 = h + wRed * RED_HUE_DELTA_DEG + wGreen * GREEN_HUE_DELTA_DEG
        if (h2 < 0f) h2 += 360f
        if (h2 >= 360f) h2 -= 360f

        val satMul = (1f + wRed * RED_SAT_DELTA + wGreen * GREEN_SAT_DELTA + wBlue * BLUE_SAT_DELTA)
            .coerceIn(0f, 1.5f)
        val s2 = (s * satMul).coerceIn(0f, 1f)
        // Smooth luminance taper near black/white prevents highlight clipping on orange/skin.
        val lumTaper = (1f - abs(2f * l - 1f)).coerceIn(0f, 1f)
        val l2 = (l + wOrange * ORANGE_LUM_DELTA * lumTaper).coerceIn(0f, 1f)

        hslToSrgb(h2, s2, l2, out)
    }

    // --- Stages 5 & 6: Spatial Radial Vignette -> Post-Grade Fine Grain (strictly LAST) ---

    private fun applySpatialVignetteAndGrainInPlace(
        baseSlice: ByteBuffer,
        width: Int,
        height: Int,
        cctfEncoded: Boolean,
        vignette: Float,
        grainPercent: Float,
        regionX0: Float,
        regionY0: Float,
        regionX1: Float,
        regionY1: Float,
        referenceShortEdgePx: Int,
    ) {
        val hasVignette = FastSpatialFilmFx.isVignetteActive(vignette)
        val vigLut = if (hasVignette) FastSpatialFilmFx.buildVignetteGainByR2Lut(vignette) else null
        val hasGrain = grainPercent >= 0.5f
        val grainAmp = computePostGradeGrainAmp(grainPercent)
        val tiles = if (hasGrain) FastSpatialFilmFx.GRAIN_TILES else null
        val tileLuma = tiles?.get(0)
        val tileR = tiles?.get(1)
        val tileG = tiles?.get(2)
        val tileB = tiles?.get(3)

        val fullShortEdge = if (referenceShortEdgePx > 0) {
            referenceShortEdgePx.toFloat()
        } else {
            val rxSpan = (regionX1 - regionX0).coerceAtLeast(0.01f)
            val rySpan = (regionY1 - regionY0).coerceAtLeast(0.01f)
            min(width / rxSpan, height / rySpan)
        }
        val grainGridFreq = (1920f / fullShortEdge.coerceAtLeast(1f)).coerceIn(0.18f, 2.2f)
        val grainScaleCoord = fullShortEdge * grainGridFreq
        val invW = if (width > 1) 1f / (width - 1).toFloat() else 0f
        val invH = if (height > 1) 1f / (height - 1).toFloat() else 0f
        val rxSpan = regionX1 - regionX0
        val rySpan = regionY1 - regionY0
        val srgbToLin = FastSpatialFilmFx.SRGB_TO_LIN_4096
        val linToSrgb = FastSpatialFilmFx.LIN_TO_SRGB_4096
        val tfMax = FastSpatialFilmFx.TF_LUT_MAX
        val tfMaxF = tfMax.toFloat()

        FastSpatialFilmFx.parallelRowsSync(height = height, pixelCount = width * height) { startRow, endRow ->
            val fb = baseSlice.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowBuf = FloatArray(width * 3)
            var y = startRow
            while (y < endRow) {
                val off = y * width * 3
                fb.position(off)
                fb.get(rowBuf, 0, width * 3)

                val ny = regionY0 + y * invH * rySpan
                val dy = (ny - 0.5f) * 2f
                val dy2 = dy * dy
                val gyRaw = (ny * grainScaleCoord).toInt()
                val tileY = gyRaw ushr FastSpatialFilmFx.NOISE_TILE_SHIFT
                val gyInTile = gyRaw and FastSpatialFilmFx.NOISE_TILE_MASK

                var x = 0
                var k = 0
                while (x < width) {
                    var r = rowBuf[k]
                    var g = rowBuf[k + 1]
                    var b = rowBuf[k + 2]

                    if (vigLut != null) {
                        val nx = regionX0 + x * invW * rxSpan
                        val dx = (nx - 0.5f) * 2f
                        val r2 = (dx * dx + dy2) * 0.5f
                        if (r2 > FastSpatialFilmFx.VIGNETTE_INNER_R2) {
                            val gain = FastSpatialFilmFx.lookupVignetteGain(vigLut, r2)
                            if (gain < 0.9999f) {
                                if (cctfEncoded) {
                                    val lr = srgbToLin[(r.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    val lg = srgbToLin[(g.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    val lb = srgbToLin[(b.coerceIn(0f, 1f) * tfMaxF).toInt().coerceAtMost(tfMax)] * gain
                                    r = if (lr <= 0.0031308f) lr * 12.92f else linToSrgb[(lr.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    g = if (lg <= 0.0031308f) lg * 12.92f else linToSrgb[(lg.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                    b = if (lb <= 0.0031308f) lb * 12.92f else linToSrgb[(lb.coerceAtMost(1f) * tfMaxF).toInt().coerceAtMost(tfMax)]
                                } else {
                                    r = (r * gain).coerceIn(0f, 1f)
                                    g = (g * gain).coerceIn(0f, 1f)
                                    b = (b * gain).coerceIn(0f, 1f)
                                }
                            }
                        }
                    }

                    if (tileLuma != null) {
                        val nx = regionX0 + x * invW * rxSpan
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

                    rowBuf[k] = r
                    rowBuf[k + 1] = g
                    rowBuf[k + 2] = b
                    x++
                    k += 3
                }
                fb.position(off)
                fb.put(rowBuf, 0, width * 3)
                y++
            }
        }
    }

    // --- Color-space & math utilities ---

    private fun hslHueToOklabUnitDir(hueDeg: Float): Pair<Float, Float> {
        val rgb = FloatArray(3)
        hslToSrgb(hueDeg, 1f, 0.5f, rgb)
        val rl = srgbToLinearExact(rgb[0])
        val gl = srgbToLinearExact(rgb[1])
        val bl = srgbToLinearExact(rgb[2])
        val l = 0.4122214708f * rl + 0.5363325363f * gl + 0.0514459929f * bl
        val m = 0.2119034982f * rl + 0.6806995451f * gl + 0.1073969566f * bl
        val s = 0.0883024619f * rl + 0.2817188376f * gl + 0.6299787005f * bl
        val l_ = cbrt(l); val m_ = cbrt(m); val s_ = cbrt(s)
        val okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        val okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_
        val c = hypot(okA, okB).coerceAtLeast(1e-5f)
        return (okA / c) to (okB / c)
    }

    private fun hueGaussian(hueDeg: Float, centerDeg: Float, sigmaDeg: Float): Float {
        var d = hueDeg - centerDeg
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        val t = d / sigmaDeg
        return exp(-0.5f * t * t)
    }

    private fun hslToSrgb(h: Float, s: Float, l: Float, out: FloatArray) {
        val c = (1f - abs(2f * l - 1f)) * s
        val hp = h / 60f
        val x = c * (1f - abs((hp % 2f) - 1f))
        val m = l - 0.5f * c
        val r1: Float
        val g1: Float
        val b1: Float
        when {
            hp < 1f -> { r1 = c; g1 = x; b1 = 0f }
            hp < 2f -> { r1 = x; g1 = c; b1 = 0f }
            hp < 3f -> { r1 = 0f; g1 = c; b1 = x }
            hp < 4f -> { r1 = 0f; g1 = x; b1 = c }
            hp < 5f -> { r1 = x; g1 = 0f; b1 = c }
            else -> { r1 = c; g1 = 0f; b1 = x }
        }
        out[0] = (r1 + m).coerceIn(0f, 1f)
        out[1] = (g1 + m).coerceIn(0f, 1f)
        out[2] = (b1 + m).coerceIn(0f, 1f)
    }

    private fun srgbToLinearExact(c: Float): Float = FastSpatialFilmFx.srgbToLinearExact(c)

    private fun linearToSrgbExact(c: Float): Float = FastSpatialFilmFx.linearToSrgbExact(c)

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun cbrt(x: Float): Float = Math.cbrt(x.toDouble()).toFloat()
}
