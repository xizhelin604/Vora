/*
 * Spektrafilm for Android — deterministic 120px palette (MedianCut) & luminance analysis. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Computes both:
 *  1. Class B 5-colour palette via deterministic MedianCut sorted brightest-to-darkest by
 *     perceived luminance;
 *  2. Class E bottom 0.12S strip luminance & WCAG-guided contrast / scrim decision.
 *
 * Always operates on a single 120px long-edge sample and caches per photo key so preview and
 * full-resolution export produce 100% identical colours and never scan full-res bitmaps.
 */
package com.spectrafilm.app.watermark

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

object WatermarkColorAnalyzer {
    /** Fixed sample long edge shared by both preview and full-res export for 100% parity. */
    const val SAMPLE_LONG_EDGE_PX = 120
    const val PALETTE_COUNT = 5
    private const val MAX_CACHE_ENTRIES = 32

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, WatermarkPhotoAnalysis>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WatermarkPhotoAnalysis>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    fun getCached(key: String): WatermarkPhotoAnalysis? = synchronized(cacheLock) { cache[key] }

    fun clearCache() = synchronized(cacheLock) { cache.clear() }

    /**
     * Analyzes [bitmap] by downscaling once to [SAMPLE_LONG_EDGE_PX] (never scanning full-res),
     * caching the result under [cacheKey] when non-null.
     */
    fun analyzeBitmap(bitmap: Bitmap, cacheKey: String? = null): WatermarkPhotoAnalysis {
        if (cacheKey != null) {
            getCached(cacheKey)?.let { return it }
        }
        val result = if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            WatermarkPhotoAnalysis.FALLBACK
        } else {
            val (sw, sh) = sampleDimensions(bitmap.width, bitmap.height)
            val needsScale = sw != bitmap.width || sh != bitmap.height
            val sampled = if (needsScale) {
                Bitmap.createScaledBitmap(bitmap, sw, sh, true)
            } else {
                bitmap
            }
            try {
                // Ensure readable ARGB_8888 pixel extraction even if input is HARDWARE or F16.
                val readable = if (sampled.config == Bitmap.Config.ARGB_8888) {
                    sampled
                } else {
                    sampled.copy(Bitmap.Config.ARGB_8888, false) ?: sampled
                }
                try {
                    val pixels = IntArray(readable.width * readable.height)
                    readable.getPixels(pixels, 0, readable.width, 0, 0, readable.width, readable.height)
                    analyzePixels(pixels, readable.width, readable.height)
                } finally {
                    if (readable !== sampled && !readable.isRecycled) readable.recycle()
                }
            } finally {
                if (sampled !== bitmap && !sampled.isRecycled) sampled.recycle()
            }
        }
        if (cacheKey != null) {
            synchronized(cacheLock) { cache[cacheKey] = result }
        }
        return result
    }

    /** Pure JVM entry point for deterministic unit testing and bitmap analysis. */
    fun analyzePixels(pixels: IntArray, width: Int, height: Int): WatermarkPhotoAnalysis {
        if (pixels.isEmpty() || width <= 0 || height <= 0 || pixels.size < width * height) {
            return WatermarkPhotoAnalysis.FALLBACK
        }
        val palette = extractPaletteMedianCut(pixels, PALETTE_COUNT)
        val (avgLuma, useDark, needsScrim) = analyzeBottomStrip(pixels, width, height)
        return WatermarkPhotoAnalysis(
            palette = palette,
            bottomStripLuminance = avgLuma,
            useDarkOverlayText = useDark,
            needsOverlayScrim = needsScrim,
        )
    }

    /** Computes sample dimensions with long edge capped at [SAMPLE_LONG_EDGE_PX]. */
    fun sampleDimensions(width: Int, height: Int): Pair<Int, Int> {
        val longEdge = max(width, height)
        if (longEdge <= SAMPLE_LONG_EDGE_PX) return width to height
        val scale = SAMPLE_LONG_EDGE_PX.toDouble() / longEdge.toDouble()
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    /**
     * Deterministic MedianCut quantization producing exactly [count] sRGB colours sorted by
     * perceived luminance from brightest to darkest (descending).
     */
    fun extractPaletteMedianCut(pixels: IntArray, count: Int = PALETTE_COUNT): List<Int> {
        require(count > 0)
        // Filter opaque/near-opaque pixels and pack as 0x00RRGGBB for deterministic sorting.
        val opaque = IntArray(pixels.size)
        var n = 0
        for (argb in pixels) {
            if (((argb ushr 24) and 0xFF) >= 128) {
                opaque[n++] = argb and 0x00FFFFFF
            }
        }
        if (n == 0) return WatermarkPhotoAnalysis.FALLBACK.palette.take(count)

        data class Bucket(val start: Int, val end: Int) {
            val size: Int get() = end - start
            var minR = 255; var maxR = 0
            var minG = 255; var maxG = 0
            var minB = 255; var maxB = 0
            var longestChannel = 0 // 0=R, 1=G, 2=B
            var maxRange = 0

            init {
                for (i in start until end) {
                    val rgb = opaque[i]
                    val r = (rgb shr 16) and 0xFF
                    val g = (rgb shr 8) and 0xFF
                    val b = rgb and 0xFF
                    if (r < minR) minR = r
                    if (r > maxR) maxR = r
                    if (g < minG) minG = g
                    if (g > maxG) maxG = g
                    if (b < minB) minB = b
                    if (b > maxB) maxB = b
                }
                val dr = maxR - minR
                val dg = maxG - minG
                val db = maxB - minB
                // Deterministic channel tie-breaking: G > R > B (matches human luminance sensitivity).
                when {
                    dg >= dr && dg >= db -> { longestChannel = 1; maxRange = dg }
                    dr >= dg && dr >= db -> { longestChannel = 0; maxRange = dr }
                    else -> { longestChannel = 2; maxRange = db }
                }
            }

            fun priorityScore(): Double = maxRange.toDouble() * sqrt(size.toDouble())
        }

        val buckets = ArrayList<Bucket>(count)
        buckets.add(Bucket(0, n))

        while (buckets.size < count) {
            // Deterministically choose splittable bucket with highest priorityScore (tie-break by start index).
            var bestIdx = -1
            var bestScore = -1.0
            for (i in buckets.indices) {
                val b = buckets[i]
                if (b.size < 2 || b.maxRange == 0) continue
                val score = b.priorityScore()
                if (score > bestScore + 1e-9 ||
                    (kotlin.math.abs(score - bestScore) <= 1e-9 && bestIdx >= 0 && b.start < buckets[bestIdx].start)
                ) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break
            val target = buckets.removeAt(bestIdx)
            sortSliceByChannel(opaque, target.start, target.end, target.longestChannel)
            val mid = target.start + target.size / 2
            buckets.add(Bucket(target.start, mid))
            buckets.add(Bucket(mid, target.end))
        }

        val colors = ArrayList<Int>(count)
        for (b in buckets) {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            for (i in b.start until b.end) {
                val rgb = opaque[i]
                sumR += (rgb shr 16) and 0xFF
                sumG += (rgb shr 8) and 0xFF
                sumB += rgb and 0xFF
            }
            val sz = b.size.toDouble()
            val r = (sumR / sz).roundToInt().coerceIn(0, 255)
            val g = (sumG / sz).roundToInt().coerceIn(0, 255)
            val bl = (sumB / sz).roundToInt().coerceIn(0, 255)
            colors.add((0xFF shl 24) or (r shl 16) or (g shl 8) or bl)
        }
        // If an image is flat / has fewer than [count] distinct buckets, pad deterministically.
        while (colors.size < count) {
            colors.add(colors.last())
        }
        // Sort brightest to darkest by perceived luminance (Rec.709), deterministic tie-break by ARGB.
        return colors.sortedWith(
            compareByDescending<Int> { perceivedLuminance255(it) }
                .thenByDescending { it and 0x00FFFFFF },
        )
    }

    /**
     * Evaluates the bottom 0.12S strip on the 120px sample for Class E adaptive overlay contrast.
     * Returns `(avgPerceivedLuma, useDarkText, needsScrim)`.
     */
    fun analyzeBottomStrip(pixels: IntArray, width: Int, height: Int): Triple<Float, Boolean, Boolean> {
        val shortEdge = min(width, height)
        val stripRows = max(1, (shortEdge * 0.12f).roundToInt()).coerceAtMost(height)
        val startY = height - stripRows
        var lumaSum = 0.0
        var lumaSqSum = 0.0
        var relLumSum = 0.0
        var count = 0
        for (y in startY until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val argb = pixels[rowOffset + x]
                val l = perceivedLuminance01(argb)
                lumaSum += l
                lumaSqSum += l * l
                relLumSum += wcagRelativeLuminance(argb)
                count++
            }
        }
        if (count == 0) return Triple(0.45f, false, true)
        val avgLuma = (lumaSum / count).toFloat().coerceIn(0f, 1f)
        val variance = max(0.0, lumaSqSum / count - (lumaSum / count) * (lumaSum / count))
        val stdDev = sqrt(variance).toFloat()
        val avgRelLum = (relLumSum / count).coerceIn(0.0, 1.0)

        val whiteRelLum = 0.96 // #FAFAF8
        val darkRelLum = 0.010 // #1A1917
        val crWhite = (whiteRelLum + 0.05) / (avgRelLum + 0.05)
        val crDark = (avgRelLum + 0.05) / (darkRelLum + 0.05)

        // Bright, reasonably uniform bottom strip -> dark ink text without scrim.
        if (avgLuma >= 0.62f && crDark >= 4.5 && stdDev < 0.24f) {
            return Triple(avgLuma, true, false)
        }
        // Dark, reasonably uniform bottom strip -> white text without scrim.
        if (avgLuma <= 0.36f && crWhite >= 4.5 && stdDev < 0.24f) {
            return Triple(avgLuma, false, false)
        }
        // Mid-tone or busy high-variance background -> white text + subtle 0 -> 0.28 linear scrim.
        val useDark = avgLuma >= 0.72f && crDark >= 5.5
        val needsScrim = !useDark
        return Triple(avgLuma, useDark, needsScrim)
    }

    /** Rec.709 perceived luminance in [0, 255]. */
    fun perceivedLuminance255(argb: Int): Double {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /** Rec.709 perceived luminance in [0, 1]. */
    fun perceivedLuminance01(argb: Int): Double = perceivedLuminance255(argb) / 255.0

    /** WCAG 2.1 linearized relative luminance in [0, 1]. */
    private fun wcagRelativeLuminance(argb: Int): Double {
        fun lin(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin((argb shr 16) and 0xFF) +
            0.7152 * lin((argb shr 8) and 0xFF) +
            0.0722 * lin(argb and 0xFF)
    }

    /**
     * In-place deterministic sort of `arr[start until end]` by primary channel [channel]
     * (0=R, 1=G, 2=B) with packed 24-bit RGB as deterministic tie-breaker.
     */
    private fun sortSliceByChannel(arr: IntArray, start: Int, end: Int, channel: Int) {
        val len = end - start
        if (len <= 1) return
        val shift = when (channel) {
            0 -> 16
            1 -> 8
            else -> 0
        }
        // Pack sortable key: high 8 bits = target channel, low 24 bits = full RGB for deterministic tie-break.
        val keyed = LongArray(len) { i ->
            val rgb = arr[start + i] and 0x00FFFFFF
            val ch = (rgb ushr shift) and 0xFF
            (ch.toLong() shl 24) or rgb.toLong()
        }
        keyed.sort()
        for (i in 0 until len) {
            arr[start + i] = (keyed[i] and 0x00FFFFFFL).toInt()
        }
    }
}
