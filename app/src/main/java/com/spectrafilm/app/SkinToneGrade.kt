/*
 * Spektrafilm for Android — offline Oklab skin-tone refinement grade. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Lightweight, zero-model skin-tone refinement operating in Ottosson's Oklab space during the
 * same post-engine CCTF round-trip as [ColorGrade]. Targets the stable human skin-tone hue wedge
 * with smooth Gaussian falloff in hue, chroma and lightness so transitions never band or speckle.
 *
 * `skinTone` is in [-100, +100]; 0 is a strict no-op (zero per-pixel cost, parity untouched).
 *   +values: subtly luminous, clean warm-apricot skin (Portra 400 portrait feel, taming excess
 *            magenta/olive casts without reddening skin).
 *   -values: cooler, slightly restrained skin chroma for crisp editorial portraits.
 */
package com.spectrafilm.app

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin

object SkinToneGrade {

    private const val EPS = 1e-3f
    private const val RAD_TO_DEG = (180.0 / PI).toFloat()
    private const val DEG_TO_RAD = (PI / 180.0).toFloat()

    // Human skin tones cluster tightly around Oklab hue ~44° (covering fair through deep skin).
    private const val SKIN_HUE_CENTER_DEG = 44f
    private const val SKIN_HUE_SIGMA_DEG = 18f
    private const val TARGET_WARM_HUE_DEG = 48f
    private const val TARGET_COOL_HUE_DEG = 36f

    /** True when [skinTone] (in [-100, 100]) would modify the image. */
    fun isActive(skinTone: Float): Boolean = kotlin.math.abs(skinTone) >= EPS

    /**
     * Refine a single LINEAR display-space RGB triple [rgb] in place.
     * Neutral greys (a=b=0) produce chroma=0 -> weight=0 -> strictly untouched.
     */
    fun applyLinearRgb(rgb: FloatArray, skinTone: Float) {
        if (!isActive(skinTone)) return
        val s = (skinTone / 100f).coerceIn(-1f, 1f)

        val rl = rgb[0]
        val gl = rgb[1]
        val bl = rgb[2]
        val l = 0.4122214708f * rl + 0.5363325363f * gl + 0.0514459929f * bl
        val m = 0.2119034982f * rl + 0.6806995451f * gl + 0.1073969566f * bl
        val sc = 0.0883024619f * rl + 0.2817188376f * gl + 0.6299787005f * bl

        val l_ = cbrt(l)
        val m_ = cbrt(m)
        val s_ = cbrt(sc)

        val okL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
        val okA = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
        val okB = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_

        val chroma = hypot(okA, okB)
        if (chroma < 0.015f) return

        val hueDeg = atan2(okB, okA) * RAD_TO_DEG
        val dh = wrapDeg(hueDeg - SKIN_HUE_CENTER_DEG)
        val hueWeight = exp(-0.5f * (dh / SKIN_HUE_SIGMA_DEG) * (dh / SKIN_HUE_SIGMA_DEG))
        if (hueWeight < 1e-3f) return

        val chromaWeight = smoothstep(0.018f, 0.050f, chroma) * smoothstep(0.240f, 0.155f, chroma)
        val lumaWeight = smoothstep(0.18f, 0.30f, okL) * smoothstep(0.96f, 0.84f, okL)
        val w = hueWeight * chromaWeight * lumaWeight
        if (w < 1e-3f) return

        val newL: Float
        val newHueDeg: Float
        val newChroma: Float
        if (s > 0f) {
            // Positive: subtly brighter, cleaner warm-apricot skin with gentle magenta/olive taming.
            newL = (okL + 0.024f * s * w).coerceIn(0f, 1f)
            val pull = wrapDeg(TARGET_WARM_HUE_DEG - hueDeg) * (0.28f * s * w)
            newHueDeg = hueDeg + pull
            newChroma = chroma * (1f - 0.06f * s * w)
        } else {
            // Negative: restrained, cooler editorial skin tones.
            val neg = -s
            newL = (okL - 0.010f * neg * w).coerceIn(0f, 1f)
            val pull = wrapDeg(TARGET_COOL_HUE_DEG - hueDeg) * (0.22f * neg * w)
            newHueDeg = hueDeg + pull
            newChroma = chroma * (1f - 0.14f * neg * w)
        }

        val rad = newHueDeg * DEG_TO_RAD
        val a2 = newChroma * cos(rad)
        val b2 = newChroma * sin(rad)

        val l2 = newL + 0.3963377774f * a2 + 0.2158037573f * b2
        val m2 = newL - 0.1055613458f * a2 - 0.0638541728f * b2
        val s2 = newL - 0.0894841775f * a2 - 1.2914855480f * b2

        val lc = l2 * l2 * l2
        val mc = m2 * m2 * m2
        val sc2 = s2 * s2 * s2

        rgb[0] = 4.0767416621f * lc - 3.3077115913f * mc + 0.2309699292f * sc2
        rgb[1] = -1.2684380046f * lc + 2.6097574011f * mc - 0.3413193965f * sc2
        rgb[2] = -0.0041960863f * lc - 0.7034186147f * mc + 1.7076147010f * sc2
    }

    private fun wrapDeg(d: Float): Float {
        var v = d
        while (v > 180f) v -= 360f
        while (v < -180f) v += 360f
        return v
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun cbrt(x: Float): Float = Math.cbrt(x.toDouble()).toFloat()
}
