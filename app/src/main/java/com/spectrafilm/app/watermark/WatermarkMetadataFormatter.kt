/*
 * Spektrafilm for Android — EXIF validation, formatting & CJK script detection for watermarks. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Enforces strict photographic sanity bounds (including explicit ISO 65535 overflow interception),
 * clean typography rules (no "f/2.0", no "equiv", no "--" placeholders), and CJK fallback checks.
 */
package com.spectrafilm.app.watermark

import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.PhotoInfoFormat
import kotlin.math.abs
import kotlin.math.roundToInt

/** Validated, formatted text values for every field of one photo. Null means missing / invalid. */
data class FormattedWatermarkFields(
    val filmName: String?,
    val date: String?,
    val time: String?,
    val focal: String?,
    val focalNumber: String?,
    val aperture: String?,
    val apertureNumber: String?,
    val shutter: String?,
    val shutterNumber: String?,
    val iso: String?,
    val isoNumber: String?,
    val cameraModel: String?,
    val lensModel: String?,
    val location: String?,
    val signature: String?,
    val frameNumber: String?,
) {
    fun valueOf(field: WatermarkField): String? = when (field) {
        WatermarkField.FILM_NAME -> filmName
        WatermarkField.DATE -> date
        WatermarkField.TIME -> time
        WatermarkField.FOCAL_LENGTH -> focal
        WatermarkField.APERTURE -> aperture
        WatermarkField.SHUTTER -> shutter
        WatermarkField.ISO -> iso
        WatermarkField.CAMERA_MODEL -> cameraModel
        WatermarkField.LENS_MODEL -> lensModel
        WatermarkField.LOCATION -> location
        WatermarkField.SIGNATURE -> signature
        WatermarkField.FRAME_NUMBER -> frameNumber
        WatermarkField.PALETTE -> null
        WatermarkField.WORDMARK -> WatermarkMetadataFormatter.WORDMARK_TEXT
    }
}

object WatermarkMetadataFormatter {
    const val WORDMARK_TEXT = "VORA"
    const val PARAM_SEPARATOR = "  "
    const val SLOT_SEPARATOR = " · "

    // Valid photographic parameter ranges.
    const val ISO_MIN = 25
    const val ISO_MAX = 102_400
    const val ISO_OVERFLOW_SENTINEL = 65_535

    const val APERTURE_MIN = 0.7
    const val APERTURE_MAX = 64.0

    const val FOCAL_MIN_MM = 8
    const val FOCAL_MAX_MM = 1_200

    const val SHUTTER_MIN_SEC = 1.0 / 16_000.0
    const val SHUTTER_MAX_SEC = 60.0

    private val STANDARD_SHUTTER_DENOMS = intArrayOf(
        2, 3, 4, 5, 6, 8, 10, 13, 15, 20, 25, 30, 40, 50, 60, 80, 100, 125, 160, 200,
        250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000,
        6400, 8000, 10000, 12800, 16000,
    )

    private val EXIF_DATE_TIME_REGEX =
        Regex("""^(\d{4})[:\-/.](\d{2})[:\-/.](\d{2})(?:[ T](\d{2}):(\d{2}))?""")

    /**
     * Builds [WatermarkPhotoMetadata] from an EXIF tag map + film stock display name + optional
     * Lightbox sequence number. Reads existing text-only location tags if present without
     * requesting location permissions or performing any network reverse geocoding.
     */
    fun fromExifTags(
        tags: Map<String, String>,
        filmName: String?,
        lightboxFrameNumber: Int? = null,
    ): WatermarkPhotoMetadata {
        val isoRaw = tags[ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY]
            ?: tags[ExifInterface.TAG_ISO_SPEED_RATINGS]
            ?: tags[ExifInterface.TAG_ISO_SPEED]
        val isoParsed = isoRaw?.trim()?.split(',')?.firstOrNull()?.trim()?.toIntOrNull()
        val equiv35 = tags[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM]
            ?.trim()?.toDoubleOrNull()?.roundToInt()
        val focalMm = PhotoInfoFormat.rational(tags[ExifInterface.TAG_FOCAL_LENGTH])
        val aperture = PhotoInfoFormat.rational(tags[ExifInterface.TAG_F_NUMBER])
        val shutter = PhotoInfoFormat.rational(tags[ExifInterface.TAG_EXPOSURE_TIME])
        val dt = tags[ExifInterface.TAG_DATETIME_ORIGINAL] ?: tags[ExifInterface.TAG_DATETIME]
        val rawArea = tags[ExifInterface.TAG_GPS_AREA_INFORMATION]
            ?.trim()
            ?.takeIf { isReadableLocationText(it) }
        return WatermarkPhotoMetadata(
            filmName = filmName?.trim()?.takeIf { it.isNotEmpty() },
            dateTimeRaw = dt?.trim()?.takeIf { it.isNotEmpty() },
            focalLengthMm = focalMm,
            equivFocalLength35mm = equiv35,
            aperture = aperture,
            exposureTimeSec = shutter,
            iso = isoParsed,
            cameraMake = tags[ExifInterface.TAG_MAKE]?.trim()?.takeIf { it.isNotEmpty() },
            cameraModel = tags[ExifInterface.TAG_MODEL]?.trim()?.takeIf { it.isNotEmpty() },
            lensMake = tags[ExifInterface.TAG_LENS_MAKE]?.trim()?.takeIf { it.isNotEmpty() },
            lensModel = tags[ExifInterface.TAG_LENS_MODEL]?.trim()?.takeIf { it.isNotEmpty() },
            exifLocationText = rawArea,
            lightboxFrameNumber = lightboxFrameNumber?.takeIf { it > 0 },
        )
    }

    /** Formats and sanitizes all fields of [metadata] combined with user [config] text inputs. */
    fun format(metadata: WatermarkPhotoMetadata, config: WatermarkConfig): FormattedWatermarkFields {
        val focalInt = validFocalMm(metadata.equivFocalLength35mm, metadata.focalLengthMm)
        val apertureNum = formatApertureNumber(metadata.aperture)
        val shutterNum = formatShutterNumber(metadata.exposureTimeSec)
        val isoInt = validIso(metadata.iso)
        val (dateStr, timeStr) = parseDateAndTime(metadata.dateTimeRaw)
        val camera = PhotoInfoFormat.camera(metadata.cameraMake, metadata.cameraModel)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val lens = PhotoInfoFormat.lens(metadata.lensMake, metadata.lensModel)
            ?.trim()?.takeIf { it.isNotEmpty() }
        val location = WatermarkConfig.cleanText(
            config.customLocation.ifBlank { metadata.exifLocationText.orEmpty() },
            WatermarkConfig.LOCATION_MAX_CHARS,
        ).takeIf { it.isNotEmpty() }
        val signature = WatermarkConfig.cleanText(
            config.signature,
            WatermarkConfig.SIGNATURE_MAX_CHARS,
        ).takeIf { it.isNotEmpty() }
        val frameNum = metadata.lightboxFrameNumber
            ?.takeIf { it > 0 }
            ?.let { it.toString().padStart(2, '0') }

        return FormattedWatermarkFields(
            filmName = metadata.filmName?.trim()?.takeIf { it.isNotEmpty() },
            date = dateStr,
            time = timeStr,
            focal = focalInt?.let { "${it}mm" },
            focalNumber = focalInt?.toString(),
            aperture = apertureNum?.let { "f/$it" },
            apertureNumber = apertureNum,
            shutter = shutterNum?.let { "${it}s" },
            shutterNumber = shutterNum,
            iso = isoInt?.let { "ISO $it" },
            isoNumber = isoInt?.toString(),
            cameraModel = camera,
            lensModel = lens,
            location = location,
            signature = signature,
            frameNumber = frameNum,
        )
    }

    /** Validates ISO against [ISO_MIN]..[ISO_MAX] and explicitly intercepts 65535 overflow sentinel. */
    fun validIso(iso: Int?): Int? {
        if (iso == null) return null
        if (iso == ISO_OVERFLOW_SENTINEL) return null
        return iso.takeIf { it in ISO_MIN..ISO_MAX }
    }

    /** Prefers 35mm equivalent focal length integer; falls back to actual focal length integer. */
    fun validFocalMm(equiv35mm: Int?, actualMm: Double?): Int? {
        val eq = equiv35mm?.takeIf { it in FOCAL_MIN_MM..FOCAL_MAX_MM }
        if (eq != null) return eq
        val actual = actualMm?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt()
        return actual?.takeIf { it in FOCAL_MIN_MM..FOCAL_MAX_MM }
    }

    /** Formats aperture number: one decimal place, integer drops ".0" (e.g. "2", "1.8", "11"). */
    fun formatApertureNumber(f: Double?): String? {
        if (f == null || !f.isFinite()) return null
        if (f < APERTURE_MIN - 1e-6 || f > APERTURE_MAX + 1e-6) return null
        val tenths = (f * 10.0).roundToInt()
        if (tenths <= 0) return null
        return if (tenths % 10 == 0) {
            (tenths / 10).toString()
        } else {
            "${tenths / 10}.${tenths % 10}"
        }
    }

    /**
     * Formats shutter value without trailing "s":
     * - Out of [1/16000s, 60s] -> null.
     * - < 1s -> standard fraction stop (e.g. "1/250", "1/2") or clean decimal ("0.8") for 0.6..0.99s.
     * - >= 1s -> "2" or "2.5".
     */
    fun formatShutterNumber(seconds: Double?): String? {
        if (seconds == null || !seconds.isFinite()) return null
        if (seconds < SHUTTER_MIN_SEC * 0.95 || seconds > SHUTTER_MAX_SEC + 1e-6) return null
        if (seconds >= 1.0) {
            val tenths = (seconds * 10.0).roundToInt()
            return if (tenths % 10 == 0) {
                (tenths / 10).toString()
            } else {
                "${tenths / 10}.${tenths % 10}"
            }
        }
        if (seconds > 0.56) {
            val tenths = (seconds * 10.0).roundToInt().coerceIn(6, 9)
            return "0.$tenths"
        }
        val inv = 1.0 / seconds
        var bestStd = STANDARD_SHUTTER_DENOMS[0]
        var bestRelErr = Double.MAX_VALUE
        for (d in STANDARD_SHUTTER_DENOMS) {
            val relErr = abs(inv - d) / d.toDouble()
            if (relErr < bestRelErr) {
                bestRelErr = relErr
                bestStd = d
            }
        }
        val denom = if (bestRelErr <= 0.065) {
            bestStd
        } else {
            inv.roundToInt().coerceIn(2, 16_000)
        }
        return "1/$denom"
    }

    /** Parses EXIF date/time into ("2026.12.29", "15:32"). Rejects zeroed "0000:..." dates. */
    fun parseDateAndTime(raw: String?): Pair<String?, String?> {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("0000") } ?: return null to null
        val m = EXIF_DATE_TIME_REGEX.find(s) ?: return null to null
        val y = m.groupValues[1].toIntOrNull() ?: return null to null
        val mo = m.groupValues[2].toIntOrNull() ?: return null to null
        val d = m.groupValues[3].toIntOrNull() ?: return null to null
        if (y !in 1970..2199 || mo !in 1..12 || d !in 1..31) return null to null
        val dateStr = "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}"
        val hStr = m.groupValues[4]
        val miStr = m.groupValues[5]
        val timeStr = if (hStr.isNotEmpty() && miStr.isNotEmpty()) {
            val h = hStr.toIntOrNull()
            val mi = miStr.toIntOrNull()
            if (h != null && mi != null && h in 0..23 && mi in 0..59) "$hStr:$miStr" else null
        } else {
            null
        }
        return dateStr to timeStr
    }

    /**
     * Returns true when [text] contains CJK/East-Asian ideographs or full-width punctuation
     * requiring system font fallback (letterSpacing=0, size*0.96, no uppercase conversion).
     */
    fun containsCjk(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isCjkCodePoint(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    private fun isCjkCodePoint(cp: Int): Boolean =
        cp in 0x2E80..0x2EFF || // CJK Radicals Supplement
            cp in 0x3000..0x303F || // CJK Symbols and Punctuation
            cp in 0x3040..0x30FF || // Hiragana & Katakana
            cp in 0x3400..0x4DBF || // CJK Unified Ideographs Extension A
            cp in 0x4E00..0x9FFF || // CJK Unified Ideographs
            cp in 0xAC00..0xD7AF || // Hangul Syllables
            cp in 0xF900..0xFAFF || // CJK Compatibility Ideographs
            cp in 0xFE30..0xFE4F || // CJK Compatibility Forms
            cp in 0xFF00..0xFFEF || // Halfwidth and Fullwidth Forms
            cp in 0x20000..0x2FA1F  // CJK Extensions B..F

    private fun isReadableLocationText(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 96) return false
        // Reject raw binary/control garbage or pure ASCII-coded GPS prefixes.
        if (raw.startsWith("ASCII\u0000") || raw.any { it.code < 0x20 }) return false
        return raw.any { it.isLetter() }
    }
}
