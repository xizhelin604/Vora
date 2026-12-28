/*
 * Spektrafilm for Android — Saturation / Vibrance (Oklab post-engine grade). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * A creative chroma grade applied to the engine's OUTPUT buffer (display-referred RGB), in place,
 * once, right after simulate — so it shows live in preview and on export identically. Forum pain #3
 * ("too punchy; I want less saturation") needs a plain Saturation/Vibrance control; the couplers'
 * 3×3 inter-layer matrix is the wrong UI for it. This is a Tier-2 post-op: no engine/spektra-core/cpp
 * is touched, so the 26-test parity suite is unaffected, and default (0,0) is a strict no-op.
 *
 * Method (per the design in docs/USER_DRIVEN_SOLUTIONS.md §3.2): decode the output CCTF → linear →
 * Oklab (Ottosson); scale chroma C while preserving lightness L and hue; back to linear → re-encode.
 *   • Saturation: uniform   C' = C·(1+sat)         (sat ∈ [-1,1]; -1 = grayscale, +1 = 2×).
 *   • Vibrance:   low-chroma-weighted  C' = C·(1+vib·exp(-C/C0)), C0≈0.12 (boosts muted colors, keeps
 *     already-saturated ones from clipping). The two compose: f = (1+sat)·(1+vib·exp(-C/C0)).
 *
 * Correctness across output spaces: Ottosson's linear-RGB→LMS matrix rows each sum to 1, so a neutral
 * (v,v,v) maps to a=b=0 in Oklab for ANY RGB primaries — grays stay neutral without per-space color
 * matrices. The chroma axis is perceptually exact only for the sRGB family (the default + dominant
 * output); for wide spaces it's a faithful, hue-preserving creative control (not colorimetrically
 * exact — which the design accepts). [cctfEncoded] mirrors io.outputCctfEncoding: when false the
 * engine emitted linear already, so the CCTF round-trip is skipped.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.ColorSpace
import java.nio.ByteBuffer
import java.nio.ByteOrder

object ColorGrade {

    /** True when [saturation] or [vibrance] (each [-100,100]) would change the image. */
    fun isActive(saturation: Float, vibrance: Float): Boolean = saturation != 0f || vibrance != 0f

    /**
     * Apply gamut compression + Saturation/Vibrance + Oklab skin-tone refinement in place to the
     * engine output [data] (interleaved float32 RGB, the SimResult buffer), encoded in [cs] per
     * [cctfEncoded]. All share one CCTF round-trip. Strict no-op (zero per-pixel cost) when all
     * controls are 0.
     */
    fun applyInPlace(
        data: ByteBuffer,
        w: Int,
        h: Int,
        cs: ColorSpace,
        cctfEncoded: Boolean,
        saturation: Float,
        vibrance: Float,
        gamutCompress: Float = 0f,
        skinTone: Float = 0f,
    ) {
        val chroma = isActive(saturation, vibrance)
        val gamut = GamutCompress.isActive(gamutCompress)
        val skin = SkinToneGrade.isActive(skinTone)
        if (!chroma && !gamut && !skin) return
        val sat = saturation / 100f
        val vib = vibrance / 100f
        val n = w * h
        val baseSlice = data.duplicate().order(ByteOrder.nativeOrder())

        if (n < LUT_THRESHOLD_PIXELS) {
            val f = baseSlice.asFloatBuffer()
            val rgb = FloatArray(3)
            var i = 0
            while (i < n) {
                val k = i * 3
                evalPixel(f.get(k), f.get(k + 1), f.get(k + 2), cs, cctfEncoded, gamut, gamutCompress, chroma, sat, vib, skin, skinTone, rgb)
                f.put(k, rgb[0])
                f.put(k + 1, rgb[1])
                f.put(k + 2, rgb[2])
                i++
            }
            return
        }

        // For full images (preview & 12MP export), pre-bake (or reuse cached) 33^3 trilinear
        // LUT (~431 KB fits in L2 cache) and apply across CPU cores natively.
        val lut = getOrBuildGradeLut(cs, cctfEncoded, gamut, gamutCompress, chroma, sat, vib, skin, skinTone)
        val nativeOk = try {
            com.spectrafilm.engine.SpektraEngine.applyLut3dInPlace(
                baseSlice, baseSlice.position(), n, lut, LUT_SIZE,
            )
        } catch (_: LinkageError) {
            false
        }
        if (nativeOk) return
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val threads = ArrayList<Thread>(workers)
        val perWorker = (n + workers - 1) / workers
        for (idx in 0 until workers) {
            val start = idx * perWorker
            val end = minOf(n, start + perWorker)
            if (start >= end) break
            val t = Thread({
                applyLutRange(baseSlice, lut, start, end)
            }, "grade-$idx")
            t.start()
            threads.add(t)
        }
        for (t in threads) t.join()
    }

    private data class LutCacheKey(
        val cs: ColorSpace,
        val cctfEncoded: Boolean,
        val gamut: Boolean,
        val gamutCompressBits: Int,
        val chroma: Boolean,
        val satBits: Int,
        val vibBits: Int,
        val skin: Boolean,
        val skinToneBits: Int,
    )

    private class CachedLut(val key: LutCacheKey, val table: FloatArray)

    @Volatile private var cachedLut: CachedLut? = null

    /** Pre-bake and cache the 33^3 grade LUT off-thread so the first capture has 0ms LUT build cost. */
    fun prewarmLut(
        cs: ColorSpace,
        cctfEncoded: Boolean,
        saturation: Float = 0f,
        vibrance: Float = 0f,
        gamutCompress: Float = 0f,
        skinTone: Float = 0f,
    ) {
        val chroma = isActive(saturation, vibrance)
        val gamut = GamutCompress.isActive(gamutCompress)
        val skin = SkinToneGrade.isActive(skinTone)
        if (!chroma && !gamut && !skin) return
        getOrBuildGradeLut(cs, cctfEncoded, gamut, gamutCompress, chroma, saturation / 100f, vibrance / 100f, skin, skinTone)
    }

    private fun getOrBuildGradeLut(
        cs: ColorSpace,
        cctfEncoded: Boolean,
        gamut: Boolean,
        gamutCompress: Float,
        chroma: Boolean,
        sat: Float,
        vib: Float,
        skin: Boolean,
        skinTone: Float,
    ): FloatArray {
        val key = LutCacheKey(
            cs = cs,
            cctfEncoded = cctfEncoded,
            gamut = gamut,
            gamutCompressBits = if (gamut) gamutCompress.toRawBits() else 0,
            chroma = chroma,
            satBits = if (chroma) sat.toRawBits() else 0,
            vibBits = if (chroma) vib.toRawBits() else 0,
            skin = skin,
            skinToneBits = if (skin) skinTone.toRawBits() else 0,
        )
        cachedLut?.let { if (it.key == key) return it.table }
        val table = buildGradeLut(cs, cctfEncoded, gamut, gamutCompress, chroma, sat, vib, skin, skinTone)
        cachedLut = CachedLut(key, table)
        return table
    }

    private const val LUT_SIZE = 33
    private const val LUT_MAX = LUT_SIZE - 1
    private const val LUT_THRESHOLD_PIXELS = 65_536

    private fun evalPixel(
        rIn: Float,
        gIn: Float,
        bIn: Float,
        cs: ColorSpace,
        cctfEncoded: Boolean,
        gamut: Boolean,
        gamutCompress: Float,
        chroma: Boolean,
        sat: Float,
        vib: Float,
        skin: Boolean,
        skinTone: Float,
        out: FloatArray,
    ) {
        var rl = OutputCctf.decode(cs, rIn, cctfEncoded)
        var gl = OutputCctf.decode(cs, gIn, cctfEncoded)
        var bl = OutputCctf.decode(cs, bIn, cctfEncoded)

        if (gamut) {
            out[0] = rl; out[1] = gl; out[2] = bl
            GamutCompress.apply(out, gamutCompress)
            rl = out[0]; gl = out[1]; bl = out[2]
        }

        var r2 = rl; var g2 = gl; var b2 = bl
        if (chroma) {
            out[0] = rl; out[1] = gl; out[2] = bl
            Oklab.scaleChromaLinear(out, sat, vib)
            r2 = out[0]; g2 = out[1]; b2 = out[2]
        }

        if (skin) {
            out[0] = r2; out[1] = g2; out[2] = b2
            SkinToneGrade.applyLinearRgb(out, skinTone)
            r2 = out[0]; g2 = out[1]; b2 = out[2]
        }

        out[0] = OutputCctf.encode(cs, r2, cctfEncoded)
        out[1] = OutputCctf.encode(cs, g2, cctfEncoded)
        out[2] = OutputCctf.encode(cs, b2, cctfEncoded)
    }

    private fun buildGradeLut(
        cs: ColorSpace,
        cctfEncoded: Boolean,
        gamut: Boolean,
        gamutCompress: Float,
        chroma: Boolean,
        sat: Float,
        vib: Float,
        skin: Boolean,
        skinTone: Float,
    ): FloatArray {
        val n = LUT_SIZE
        val inv = 1f / LUT_MAX
        val table = FloatArray(n * n * n * 3)
        val tmp = FloatArray(3)
        var idx = 0
        for (ir in 0 until n) {
            val rf = ir * inv
            for (ig in 0 until n) {
                val gf = ig * inv
                for (ib in 0 until n) {
                    val bf = ib * inv
                    evalPixel(rf, gf, bf, cs, cctfEncoded, gamut, gamutCompress, chroma, sat, vib, skin, skinTone, tmp)
                    table[idx] = tmp[0]
                    table[idx + 1] = tmp[1]
                    table[idx + 2] = tmp[2]
                    idx += 3
                }
            }
        }
        return table
    }

    private fun applyLutRange(baseSlice: ByteBuffer, lut: FloatArray, startPixel: Int, endPixel: Int) {
        val fb = baseSlice.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val chunkPixels = 16_384
        val buf = FloatArray(chunkPixels * 3)
        val n = LUT_SIZE
        val maxF = LUT_MAX.toFloat()
        val strideR = n * n * 3
        val strideG = n * 3

        var p = startPixel
        while (p < endPixel) {
            val count = minOf(chunkPixels, endPixel - p)
            val floats = count * 3
            val off = p * 3
            fb.position(off)
            fb.get(buf, 0, floats)
            var i = 0
            while (i < floats) {
                val r = buf[i].coerceIn(0f, 1f) * maxF
                val g = buf[i + 1].coerceIn(0f, 1f) * maxF
                val b = buf[i + 2].coerceIn(0f, 1f) * maxF

                val r0 = r.toInt().coerceAtMost(LUT_MAX - 1)
                val g0 = g.toInt().coerceAtMost(LUT_MAX - 1)
                val b0 = b.toInt().coerceAtMost(LUT_MAX - 1)
                val fr = r - r0
                val fg = g - g0
                val fbFrac = b - b0

                val c000 = r0 * strideR + g0 * strideG + b0 * 3
                val c001 = c000 + 3
                val c010 = c000 + strideG
                val c011 = c010 + 3
                val c100 = c000 + strideR
                val c101 = c100 + 3
                val c110 = c100 + strideG
                val c111 = c110 + 3

                // Trilinear interpolation for R, G, B
                val r00 = lut[c000] + (lut[c001] - lut[c000]) * fbFrac
                val r01 = lut[c010] + (lut[c011] - lut[c010]) * fbFrac
                val r10 = lut[c100] + (lut[c101] - lut[c100]) * fbFrac
                val r11 = lut[c110] + (lut[c111] - lut[c110]) * fbFrac
                val r0v = r00 + (r01 - r00) * fg
                val r1v = r10 + (r11 - r10) * fg
                buf[i] = r0v + (r1v - r0v) * fr

                val g00 = lut[c000 + 1] + (lut[c001 + 1] - lut[c000 + 1]) * fbFrac
                val g01 = lut[c010 + 1] + (lut[c011 + 1] - lut[c010 + 1]) * fbFrac
                val g10 = lut[c100 + 1] + (lut[c101 + 1] - lut[c100 + 1]) * fbFrac
                val g11 = lut[c110 + 1] + (lut[c111 + 1] - lut[c110 + 1]) * fbFrac
                val g0v = g00 + (g01 - g00) * fg
                val g1v = g10 + (g11 - g10) * fg
                buf[i + 1] = g0v + (g1v - g0v) * fr

                val b00 = lut[c000 + 2] + (lut[c001 + 2] - lut[c000 + 2]) * fbFrac
                val b01 = lut[c010 + 2] + (lut[c011 + 2] - lut[c010 + 2]) * fbFrac
                val b10 = lut[c100 + 2] + (lut[c101 + 2] - lut[c100 + 2]) * fbFrac
                val b11 = lut[c110 + 2] + (lut[c111 + 2] - lut[c110 + 2]) * fbFrac
                val b0v = b00 + (b01 - b00) * fg
                val b1v = b10 + (b11 - b10) * fg
                buf[i + 2] = b0v + (b1v - b0v) * fr

                i += 3
            }
            fb.position(off)
            fb.put(buf, 0, floats)
            p += count
        }
    }
}
