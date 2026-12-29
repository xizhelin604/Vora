/*
 * Spektrafilm for Android — offline festive watermark window & year resolver. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure JVM, zero-network, zero-permission calendar resolver for F-class festive frames:
 *  - New Year's Day: Jan 1 every year (window: -7..+3 days, target year is the matched holiday's year,
 *    so Dec 25..31 yields year + 1, e.g. 2026-12-29 -> 2027 / 二零二七).
 *  - Lunar Spring Festival (hardcoded 2026-2028): 2026-02-17, 2027-02-06, 2028-01-26
 *    (window: -7..+3 days, target year is that Spring Festival's Gregorian year).
 *  - Outside all holiday windows, picker hides F-class unless the "Always show festive frames"
 *    setting is enabled, in which case it defaults to New Year styling with the current year.
 */
package com.spectrafilm.app.watermark

import java.util.Calendar

/** Supported seasonal occasions for F-class festive watermarks. */
enum class FestiveOccasion {
    NEW_YEAR,
    SPRING_FESTIVAL,
}

/** Lightweight minSdk-24-safe Gregorian calendar date without java.time desugaring dependency. */
data class FestiveDate(
    val year: Int,
    val month: Int,
    val day: Int,
) {
    /** Civil date to days since 1970-01-01 (Howard Hinnant's exact proleptic Gregorian algorithm). */
    fun toEpochDay(): Long {
        val y = year.toLong() - if (month <= 2) 1L else 0L
        val era = (if (y >= 0L) y else y - 399L) / 400L
        val yoe = y - era * 400L
        val m = month.toLong()
        val doy = (153L * (m + if (m > 2L) -3L else 9L) + 2L) / 5L + day.toLong() - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }

    companion object {
        fun today(): FestiveDate {
            val cal = Calendar.getInstance()
            return FestiveDate(
                year = cal.get(Calendar.YEAR),
                month = cal.get(Calendar.MONTH) + 1,
                day = cal.get(Calendar.DAY_OF_MONTH),
            )
        }
    }
}

/** Resolved festive styling & target year for both picker visibility and frame rendering. */
data class FestiveContext(
    val occasion: FestiveOccasion,
    val targetYear: Int,
    val inWindow: Boolean,
) {
    val yearDigits: String get() = targetYear.toString()
    val chineseYear: String get() = FestiveWatermarkCalendar.toChineseYear(targetYear)
    val isSpringFestival: Boolean get() = occasion == FestiveOccasion.SPRING_FESTIVAL

    fun cacheKey(): String = "festive:${occasion.name}:$targetYear"
}

object FestiveWatermarkCalendar {
    const val WINDOW_DAYS_BEFORE: Long = 7L
    const val WINDOW_DAYS_AFTER: Long = 3L

    /** Hardcoded Lunar New Year (Spring Festival) dates for 2026–2028 (offline, no permissions). */
    val SPRING_FESTIVAL_DATES: List<FestiveDate> = listOf(
        FestiveDate(2026, 2, 17),
        FestiveDate(2027, 2, 6),
        FestiveDate(2028, 1, 26),
    )

    private val CHINESE_DIGITS = charArrayOf('零', '一', '二', '三', '四', '五', '六', '七', '八', '九')

    /** Converts a 4-digit year (e.g. 2027) to Chinese numerals ("二零二七"). */
    fun toChineseYear(year: Int): String {
        val raw = year.coerceAtLeast(0).toString().padStart(4, '0')
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            val d = ch - '0'
            out.append(if (d in 0..9) CHINESE_DIGITS[d] else ch)
        }
        return out.toString()
    }

    /**
     * Checks whether [date] falls within [-7, +3] days of New Year's Day (Jan 1) or a supported
     * Spring Festival date. Returns null outside all holiday windows.
     */
    fun matchHolidayWindow(date: FestiveDate): FestiveContext? {
        val epoch = date.toEpochDay()

        // Check New Year's Day for previous, current, and next year to handle cross-year Dec 25..31 cleanly.
        val newYearCandidates = intArrayOf(date.year, date.year + 1, date.year - 1)
        for (candidateYear in newYearCandidates) {
            val holidayEpoch = FestiveDate(candidateYear, 1, 1).toEpochDay()
            val offset = epoch - holidayEpoch
            if (offset in -WINDOW_DAYS_BEFORE..WINDOW_DAYS_AFTER) {
                return FestiveContext(
                    occasion = FestiveOccasion.NEW_YEAR,
                    targetYear = candidateYear,
                    inWindow = true,
                )
            }
        }

        // Check hardcoded 2026–2028 Lunar Spring Festival dates.
        for (sf in SPRING_FESTIVAL_DATES) {
            val offset = epoch - sf.toEpochDay()
            if (offset in -WINDOW_DAYS_BEFORE..WINDOW_DAYS_AFTER) {
                return FestiveContext(
                    occasion = FestiveOccasion.SPRING_FESTIVAL,
                    targetYear = sf.year,
                    inWindow = true,
                )
            }
        }

        return null
    }

    /**
     * Resolves festive picker visibility & active styling for [date]:
     * - Inside a holiday window -> always visible with the matched holiday & target year.
     * - Outside all windows & [alwaysShowFestive] == true -> visible, defaulting to New Year + current year.
     * - Outside all windows & [alwaysShowFestive] == false -> null (hidden in picker).
     */
    fun resolveForPicker(
        date: FestiveDate = FestiveDate.today(),
        alwaysShowFestive: Boolean = false,
    ): FestiveContext? {
        matchHolidayWindow(date)?.let { return it }
        return if (alwaysShowFestive) {
            FestiveContext(
                occasion = FestiveOccasion.NEW_YEAR,
                targetYear = date.year,
                inWindow = false,
            )
        } else {
            null
        }
    }

    /**
     * Always returns a concrete [FestiveContext] for rendering F-class frames:
     * uses the matched holiday & target year inside a window, or defaults to New Year + current year outside.
     */
    fun resolveForRendering(date: FestiveDate = FestiveDate.today()): FestiveContext =
        matchHolidayWindow(date) ?: FestiveContext(
            occasion = FestiveOccasion.NEW_YEAR,
            targetYear = date.year,
            inWindow = false,
        )
}
