/*
 * Spektrafilm for Android — pure Lightbox date grouping & badge helpers. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Kept Android-free so grouping, reverse-chronological ordering, and RAW/JPG badge rules
 * are directly unit-testable on the plain JVM.
 */
package com.spectrafilm.app.lightbox

import com.spectrafilm.app.camera.CapturedPhotoRecord
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

internal data class LightboxDateSection(
    /** Stable key for Compose LazyGrid keys (e.g. "2026-12-27"). */
    val dayKey: String,
    /** Human-readable Chinese date heading (e.g. "今天", "昨天", "12月20日", "2025年11月8日"). */
    val title: String,
    /** Frames belonging to this day, newest first. */
    val items: List<CapturedPhotoRecord>,
)

internal object LightboxGrouping {

    /**
     * Groups [records] by local calendar day in reverse chronological order (newest day first,
     * newest photo first within each day).
     */
    fun groupByDate(
        records: List<CapturedPhotoRecord>,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<LightboxDateSection> {
        if (records.isEmpty()) return emptyList()

        val sorted = records.sortedByDescending { it.capturedAtMs }
        val today = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        val todayYear = today.get(Calendar.YEAR)
        val todayDay = today.get(Calendar.DAY_OF_YEAR)

        val yesterday = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val yestYear = yesterday.get(Calendar.YEAR)
        val yestDay = yesterday.get(Calendar.DAY_OF_YEAR)

        val buckets = LinkedHashMap<String, Pair<String, MutableList<CapturedPhotoRecord>>>()
        val cal = Calendar.getInstance(timeZone)
        for (rec in sorted) {
            cal.timeInMillis = if (rec.capturedAtMs > 0L) rec.capturedAtMs else nowMs
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
            val key = String.format(Locale.US, "%04d-%02d-%02d", year, month, day)

            val title = when {
                year == todayYear && dayOfYear == todayDay -> "今天"
                year == yestYear && dayOfYear == yestDay -> "昨天"
                year == todayYear -> "${month}月${day}日"
                else -> "${year}年${month}月${day}日"
            }
            buckets.getOrPut(key) { title to ArrayList() }.second.add(rec)
        }

        return buckets.entries.map { (key, pair) ->
            LightboxDateSection(dayKey = key, title = pair.first, items = pair.second)
        }
    }

    /** Primary grid badge text required on every Lightbox card: clearly "RAW" or "JPG". */
    fun primaryFormatBadge(record: CapturedPhotoRecord): String =
        if (record.isRaw) "RAW" else "JPG"

    /**
     * Secondary format hint for details / long-press sheets (e.g. "ARW", "CR3", "DNG", "NEF",
     * "RAF", "HEIC", "PNG") when distinct from the primary RAW/JPG badge.
     */
    fun detailFormatLabel(record: CapturedPhotoRecord): String {
        val ext = record.sourceExtension.uppercase(Locale.ROOT)
        return when {
            record.isRaw && ext.isNotEmpty() && ext != "RAW" -> "RAW · $ext"
            record.isRaw -> "RAW"
            ext.isNotEmpty() && ext != "JPG" && ext != "JPEG" -> "JPG · $ext"
            else -> "JPG"
        }
    }
}
