/*
 * Spektrafilm for Android — per-lens exposure & white-balance calibration profiles. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Allows independent micro-calibration per physical camera lens / 35mm-equivalent focal length
 * (e.g. 15mm ultrawide, 23mm main, 100mm telephoto) to correct subtle cross-lens WB/exposure
 * drift or non-standard sensor color casts (e.g. RYYB). All offsets default strictly to 0 so
 * calibrated factory main-lens rendering is never altered out of the box.
 */
package com.spectrafilm.app

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class LensCalibrationOffset(
    val exposureOffsetEv: Float = 0f,
    val tempOffset: Float = 0f,
    val tintOffset: Float = 0f,
) {
    val isNeutral: Boolean
        get() = abs(exposureOffsetEv) < 0.005f &&
            abs(tempOffset) < 0.25f &&
            abs(tintOffset) < 0.25f

    fun clamped(): LensCalibrationOffset = LensCalibrationOffset(
        exposureOffsetEv = snapExposure(exposureOffsetEv),
        tempOffset = snapWb(tempOffset),
        tintOffset = snapWb(tintOffset),
    )

    companion object {
        val ZERO = LensCalibrationOffset(0f, 0f, 0f)
        val EXPOSURE_RANGE = -1.0f..1.0f
        val TEMP_RANGE = -30f..30f
        val TINT_RANGE = -30f..30f

        fun snapExposure(ev: Float): Float {
            if (!ev.isFinite()) return 0f
            val clamped = ev.coerceIn(EXPOSURE_RANGE)
            val snapped = (clamped / 0.05f).roundToInt() * 0.05f
            return if (abs(snapped) < 0.01f) 0f else snapped.coerceIn(EXPOSURE_RANGE)
        }

        fun snapWb(value: Float): Float {
            if (!value.isFinite()) return 0f
            val snapped = value.coerceIn(TEMP_RANGE).roundToInt().toFloat()
            return if (abs(snapped) < 0.5f) 0f else snapped
        }
    }
}

data class LensCalibrationProfileSet(
    val entries: Map<String, LensCalibrationOffset> = emptyMap(),
) {
    val nonZeroCount: Int get() = entries.values.count { !it.isNeutral }

    /**
     * Looks up the calibration offset for a lens identified by ([isFront], [cameraId], [equivFocalMm]):
     *  1. Exact canonical key (`rear_23mm_0`).
     *  2. Facing + exact focal key (`rear_23mm`).
     *  3. Facing + closest focal length within 10% relative tolerance (handles logical-zoom fallback).
     *  4. Otherwise [LensCalibrationOffset.ZERO].
     */
    fun resolve(
        isFront: Boolean,
        cameraId: String? = null,
        equivFocalMm: Int = 0,
    ): LensCalibrationOffset {
        if (entries.isEmpty()) return LensCalibrationOffset.ZERO
        val facing = facingPrefix(isFront)
        if (!cameraId.isNullOrBlank() && equivFocalMm > 0) {
            entries[canonicalKey(isFront, cameraId, equivFocalMm)]?.let { return it.clamped() }
        }
        if (equivFocalMm > 0) {
            entries[focalKey(isFront, equivFocalMm)]?.let { return it.clamped() }
            var bestMatch: Pair<Float, LensCalibrationOffset>? = null
            for ((key, offset) in entries) {
                val parsed = parseKey(key) ?: continue
                if (parsed.facing != facing || parsed.equivFocalMm <= 0) continue
                val denom = max(parsed.equivFocalMm, equivFocalMm).toFloat()
                val relDiff = abs(parsed.equivFocalMm - equivFocalMm) / denom
                if (relDiff <= 0.10f) {
                    if (bestMatch == null || relDiff < bestMatch.first) {
                        bestMatch = relDiff to offset
                    }
                }
            }
            bestMatch?.let { return it.second.clamped() }
        }
        return LensCalibrationOffset.ZERO
    }

    fun withOffset(
        isFront: Boolean,
        cameraId: String?,
        equivFocalMm: Int,
        offset: LensCalibrationOffset,
    ): LensCalibrationProfileSet {
        val clean = offset.clamped()
        val key = if (!cameraId.isNullOrBlank() && equivFocalMm > 0) {
            canonicalKey(isFront, cameraId, equivFocalMm)
        } else {
            focalKey(isFront, equivFocalMm)
        }
        val next = LinkedHashMap(entries)
        // Remove any legacy focal-only key for the exact same focal length so UI and lookup agree.
        if (equivFocalMm > 0) {
            next.remove(focalKey(isFront, equivFocalMm))
        }
        if (clean.isNeutral) {
            next.remove(key)
        } else {
            next[key] = clean
        }
        return LensCalibrationProfileSet(next)
    }

    fun resetLens(
        isFront: Boolean,
        cameraId: String?,
        equivFocalMm: Int,
    ): LensCalibrationProfileSet = withOffset(isFront, cameraId, equivFocalMm, LensCalibrationOffset.ZERO)

    fun resetAll(): LensCalibrationProfileSet = EMPTY

    fun encodeJson(): String {
        val root = JSONObject()
        val map = JSONObject()
        for ((key, value) in entries) {
            val clean = value.clamped()
            if (clean.isNeutral) continue
            map.put(
                key,
                JSONObject()
                    .put("exposureOffsetEv", clean.exposureOffsetEv.toDouble())
                    .put("tempOffset", clean.tempOffset.toDouble())
                    .put("tintOffset", clean.tintOffset.toDouble()),
            )
        }
        root.put("version", 1)
        root.put("lenses", map)
        return root.toString()
    }

    private data class ParsedKey(val facing: String, val equivFocalMm: Int, val cameraId: String?)

    companion object {
        val EMPTY = LensCalibrationProfileSet(emptyMap())

        private fun facingPrefix(isFront: Boolean): String = if (isFront) "front" else "rear"

        fun focalKey(isFront: Boolean, equivFocalMm: Int): String =
            "${facingPrefix(isFront)}_${equivFocalMm.coerceAtLeast(1)}mm"

        fun canonicalKey(isFront: Boolean, cameraId: String, equivFocalMm: Int): String {
            val safeId = cameraId.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
            return "${focalKey(isFront, equivFocalMm)}_$safeId"
        }

        private fun parseKey(key: String): ParsedKey? {
            val match = Regex("""^(rear|front)_(\d+)mm(?:_(.+))?$""").matchEntire(key) ?: return null
            val focal = match.groupValues[2].toIntOrNull() ?: return null
            val camId = match.groupValues[3].takeIf { it.isNotEmpty() }
            return ParsedKey(match.groupValues[1], focal, camId)
        }

        fun decodeJson(raw: String?): LensCalibrationProfileSet {
            if (raw.isNullOrBlank()) return EMPTY
            return runCatching {
                val root = JSONObject(raw)
                val map = root.optJSONObject("lenses") ?: return@runCatching EMPTY
                val out = LinkedHashMap<String, LensCalibrationOffset>()
                val keys = map.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val obj = map.optJSONObject(key) ?: continue
                    val offset = LensCalibrationOffset(
                        exposureOffsetEv = obj.optDouble("exposureOffsetEv", 0.0).toFloat(),
                        tempOffset = obj.optDouble("tempOffset", 0.0).toFloat(),
                        tintOffset = obj.optDouble("tintOffset", 0.0).toFloat(),
                    ).clamped()
                    if (!offset.isNeutral) out[key] = offset
                }
                LensCalibrationProfileSet(out)
            }.getOrDefault(EMPTY)
        }
    }
}
