package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Internal capture data only. Never copied into exported EXIF or a creative look. */
data class CameraBaseMetadata(
    val curves: List<List<Float>> = emptyList(),
    val black: List<Float> = emptyList(),
    val aeEv: Float = 0f,
    val manual: Boolean = false,
) {
    fun json() = JSONObject().apply {
        put("curves", JSONArray(curves))
        put("black", JSONArray(black))
        put("aeEv", aeEv.toDouble())
        put("manual", manual)
    }
    companion object {
        fun read(o: JSONObject): CameraBaseMetadata {
            fun values(a: JSONArray?, limit: Int): List<Float> {
                if (a == null || a.length() > limit) return emptyList()
                return List(a.length()) { a.optDouble(it).toFloat() }.filter { it.isFinite() }
            }
            val curves = o.optJSONArray("curves")
            return CameraBaseMetadata(
                if (curves?.length() == 3) List(3) { values(curves.optJSONArray(it), 2048) } else emptyList(),
                values(o.optJSONArray("black"), 4),
                o.optDouble("aeEv", 0.0).toFloat().coerceIn(-6f, 6f),
                o.optBoolean("manual", false),
            )
        }
    }
}

internal object CameraBaseRender {
    const val VERSION = 2
    data class Stats(val gain: Float, val hardware: Boolean, val p50: Float, val p95: Float)

    // Smooth rational toe/shoulder fitted to the linearized viewfinder vs RAW Original pair.
    fun filmic(x: Float, backlight: Float = 0f): Float {
        // The ordinary scene fit uses a firmer toe. Interpolate coefficients (not EV) to
        // retain the measured dusk response as the upper-to-median luminance ratio increases.
        val toe = .15f + backlight * (.25823f - .15f)
        val mid = 10.15f + backlight * (8.59276f - 10.15f)
        val shoulder = 3.8f + backlight * (4.04206f - 3.8f)
        return x * (toe + mid * x) / (1f + x * (shoulder + mid * x))
    }

    /** Reject identity, power-law gamma and standard sRGB curves, including sparse vendor tables. */
    fun usable(points: List<Float>): Boolean {
        if (points.size !in 10..2048 || points.size % 2 != 0 ||
            points[0] != 0f || points[1] > .03f || points[points.size - 2] != 1f || points.last() < .95f ||
            points.any { it !in 0f..1f }) return false
        var xx = 0f
        var xy = 0f
        for (i in 2 until points.size step 2) {
            val x = points[i]
            val y = points[i + 1]
            if (x <= points[i - 2] || y < points[i - 1]) return false
            if (x in .015f.. .98f && y > .001f) {
                xx += ln(x) * ln(x)
                xy += ln(x) * ln(y)
            }
        }
        if (xx < .01f) return false
        var gammaError = 0f
        var srgbError = 0f
        for (i in 2 until points.size step 2) {
            val x = points[i]
            val y = points[i + 1]
            gammaError = max(gammaError, abs(x.pow(xy / xx) - y))
            srgbError = max(srgbError, abs(FastSpatialFilmFx.linearToSrgbExact(x) - y))
        }
        return min(gammaError, srgbError) > .025f
    }

    private fun hardwareLut(meta: CameraBaseMetadata?): FloatArray? {
        val channels = meta?.curves ?: return null
        if (channels.size != 3 || !channels.all(::usable)) return null
        val lut = FloatArray(4097)
        for (channel in channels) {
            var i = 2
            for (j in lut.indices) {
                val x = j / 4096f
                while (channel[i] < x) i += 2
                val f = (x - channel[i - 2]) / (channel[i] - channel[i - 2])
                val y = channel[i - 1] + f * (channel[i + 1] - channel[i - 1])
                // Camera2 returns display-encoded output. Use one luminance curve to preserve neutral WB.
                lut[j] += (if (y <= .04045f) y / 12.92f else ((y + .055f) / 1.055f).pow(2.4f)) / 3f
            }
        }
        return lut.takeIf { it[737] in .075f.. .45f && it[2048] < .98f }
    }

    fun apply(image: LinearImage, meta: CameraBaseMetadata?, cancelled: () -> Boolean = { false }): Stats {
        val w = image.width
        val h = image.height
        val step = max(1, max(w, h) / 220)
        val samples = FloatArray((w / step + 1) * (h / step + 1))
        val lut = hardwareLut(meta)
        image.acquireDataLease().use { lease ->
            val fb = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
            var n = 0
            for (y in 0 until h step step) {
                for (x in 0 until w step step) {
                    val i = (y * w + x) * 3
                    val l = .28804f * fb[i] + .71187f * fb[i + 1] + .00009f * fb[i + 2]
                    if (l.isFinite()) samples[n++] = max(0f, l)
                }
            }
            if (n == 0) return Stats(1f, false, 0f, 0f)
            samples.sort(0, n)
            val p50 = samples[n / 2]
            val p95 = samples[(n - 1) * 95 / 100]
            val cap = samples[(n - 1) * 98 / 100]
            var mean = 0f
            for (i in 0 until n) mean += min(cap, samples[i]) / n
            // Whole-frame winsorized mean + upper percentile, independent of subject position.
            // Retain user AE offsets. Do not normalize away manual exposure.
            val anchor = .55f * mean + .45f * p95 * .31f
            val ev = meta?.aeEv ?: 0f
            val gain = if (meta?.manual == true) 8f else
                (.32f * 2f.pow(ev) / max(.0001f, anchor)).coerceIn(.25f, 32f)
            // Preserve a little more shadow detail only in deeply backlit scenes.
            val fill = ((p95 / max(.0001f, p50) - 9f) / 16f).coerceIn(0f, 1f)
            DngGainMapApplier.runRowsInParallel(h, DngGainMapApplier.workerCountFor(w * h), cancelled) { start, end ->
                val data = fb.duplicate()
                val row = FloatArray(w * 3)
                val rgb = FloatArray(3)
                for (y in start until end) {
                    if (cancelled()) throw CancellationException("Camera base cancelled")
                    data.position(y * row.size)
                    data.get(row)
                    for (i in row.indices step 3) {
                        val r = row[i]
                        val g = row[i + 1]
                        val b = row[i + 2]
                        val l = max(1e-7f, .28804f * r + .71187f * g + .00009f * b)
                        val x = (l * gain).coerceIn(0f, 1024f)
                        val out = if (lut == null) {
                            filmic(x * (1f + fill * .7f / (1f + 12f * x)), fill)
                        } else {
                            val u = x.coerceAtMost(1f) * 4096f
                            val k = u.toInt().coerceAtMost(4095)
                            lut[k] + (u - k) * (lut[k + 1] - lut[k])
                        }
                        val scale = out / l
                        // Oklab requires linear sRGB, never camera/ProPhoto primaries.
                        rgb[0] = (2.0340429f * r - .7275221f * g - .3065211f * b) * scale
                        rgb[1] = (-.2289921f * r + 1.2317125f * g - .0027205f * b) * scale
                        rgb[2] = (-.0085287f * r - .1532223f * g + 1.1617509f * b) * scale
                        val protect = ((.98f - out) / .25f).coerceIn(0f, 1f)
                        Oklab.scaleChromaLinear(rgb, 0f, .20f * protect)
                        // Approach the display boundary along a constant hue, without clipping a
                        // single warm channel in sunset skies or turning bright whites pink.
                        val peak = max(rgb[0], max(rgb[1], rgb[2]))
                        val room = max(1e-6f, 1f - out)
                        val ratio = (peak - out) * protect / room
                        val compression = if (ratio <= .8f) 1f else {
                            val excess = ratio - .8f
                            (.8f + .17f * excess / (.17f + excess)) / ratio
                        }
                        val chromaGain = protect * compression
                        for (j in 0..2) rgb[j] = (out + (rgb[j] - out) * chromaGain).coerceIn(0f, 1f)
                        row[i] = .5290825f * rgb[0] + .3303437f * rgb[1] + .1405738f * rgb[2]
                        row[i + 1] = .0982640f * rgb[0] + .8734031f * rgb[1] + .0283329f * rgb[2]
                        row[i + 2] = .0167029f * rgb[0] + .1176946f * rgb[1] + .8656026f * rgb[2]
                    }
                    data.position(y * row.size)
                    data.put(row)
                }
            }
            return Stats(gain, lut != null, p50, p95)
        }
    }
}
