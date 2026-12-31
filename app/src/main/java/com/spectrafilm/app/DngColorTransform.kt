package com.spectrafilm.app

import com.spectrafilm.app.DngGainMapApplier.invert3x3
import com.spectrafilm.app.DngGainMapApplier.mul3x3
import kotlin.math.abs

/** DNG chapter 6. Both sides of delta operate on white-balanced, linear camera data. */
internal object DngColorTransform {
    private val xyzRgb = floatArrayOf(
        .4124564f, .3575761f, .1804375f, .2126729f, .7151522f, .0721750f, .0193339f, .1191920f, .9503041f,
    )
    // LibRaw 0.22.2 colorconst.cpp, then raw_decoder.cpp kAcesToProPhoto (CAT02, ACES -> D50).
    // ForwardMatrix already targets D50. An additional Bradford here would adapt the white twice.
    private val rgbToPro = mul3x3(
        floatArrayOf(1.23938034f, -.16396782f, -.07523338f, .00361136f, 1.08961365f, -.09326579f,
            -.00205968f, -.00225159f, 1.00458558f),
        floatArrayOf(.43968015f, .38295299f, .17736686f, .08978964f, .81343316f, .09677734f,
            .01754827f, .11156156f, .87089017f),
    )
    private val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private fun kelvin(id: Int) = when (id) {
        17, 3 -> 2856f
        18 -> 4874f
        19 -> 6774f
        20, 1, 4 -> 5503f
        21 -> 6504f
        22 -> 7504f
        23 -> 5003f
        24 -> 3200f
        else -> 0f
    }

    internal fun weight(t: Float, a: Float, b: Float) =
        ((1f / t - 1f / a) / (1f / b - 1f / a)).coerceIn(0f, 1f)

    private fun normalize(m: FloatArray): FloatArray? {
        for (i in 0..6 step 3) {
            val sum = m[i] + m[i + 1] + m[i + 2]
            if (!sum.isFinite() || sum < 1e-5f) return null
            for (j in i..i + 2) m[j] /= sum
        }
        return m
    }

    private fun times(m: FloatArray, v: FloatArray) = FloatArray(3) { i ->
        m[i * 3] * v[0] + m[i * 3 + 1] * v[1] + m[i * 3 + 2] * v[2]
    }

    data class Transform(val cameraToPro: FloatArray, val delta: FloatArray, val cct: Float)

    fun build(
        cm1: FloatArray?, cm2: FloatArray?, fm1: FloatArray?, fm2: FloatArray?,
        ill1: Int, ill2: Int, neutral: FloatArray?, xyzD50ToPro: FloatArray,
        cc1: FloatArray?, cc2: FloatArray?, analog: FloatArray?,
    ): Transform? {
        if (cm1 == null || cm2 == null || fm1 == null || fm2 == null || neutral == null) return null
        val a = kelvin(ill1)
        val b = kelvin(ill2)
        if (a == b || a == 0f || b == 0f || (ill1 != 21 && ill2 != 21)) return null
        fun mix(x: FloatArray, y: FloatArray, w: Float) = FloatArray(9) { x[it] + w * (y[it] - x[it]) }
        fun calibration(w: Float): FloatArray {
            val cc = mix(cc1 ?: identity, cc2 ?: identity, w)
            if (analog != null) for (i in cc.indices) cc[i] *= analog[i / 3]
            return cc
        }

        // Solve neutral -> xy -> CCT iteratively, interpolating in reciprocal Kelvin.
        var t = 5003f
        for (iteration in 0 until 20) {
            val w = weight(t, a, b)
            val xyz = times(invert3x3(mul3x3(calibration(w), mix(cm1, cm2, w))) ?: return null, neutral)
            val sum = xyz.sum()
            if (xyz.any { !it.isFinite() || it <= 0f }) return null
            val n = (xyz[0] / sum - .3320f) / (xyz[1] / sum - .1858f)
            // McCamy xy approximation covers the calibration range of the A/D65 pair.
            val next = (((-449f * n + 3525f) * n - 6823.3f) * n + 5520.33f).coerceIn(2000f, 10000f)
            if (!next.isFinite()) return null
            val change = abs(next - t)
            t = (t + next) * .5f
            if (change < .5f) break
        }
        val w = weight(t, a, b)
        val inverseCalibration = invert3x3(calibration(w)) ?: return null
        val refWhite = times(inverseCalibration, neutral)
        if (refWhite.any { it <= 1e-5f }) return null
        // LibRaw has applied inverse AsShotNeutral already. Undo it before camera calibration.
        val toRef = FloatArray(9) { inverseCalibration[it] * neutral[it % 3] / refWhite[it / 3] }
        val forward = normalize(mul3x3(xyzD50ToPro, mul3x3(mix(fm1, fm2, w), toRef))) ?: return null
        val daylight = if (ill1 == 21) mul3x3(calibration(0f), cm1) else mul3x3(calibration(1f), cm2)
        // cam_xyz_coeff normalizes each camera row before inversion.
        val camRgb = normalize(mul3x3(daylight, xyzRgb)) ?: return null
        val libRaw = mul3x3(rgbToPro, invert3x3(camRgb) ?: return null)
        val delta = normalize(mul3x3(forward, invert3x3(libRaw) ?: return null)) ?: return null
        if (delta.any { !it.isFinite() || abs(it) > 3f } || invert3x3(forward) == null) return null
        return Transform(forward, delta, t)
    }
}
