/*
 * Spektrafilm for Android — preserved source camera EXIF metadata model. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Holds authentic camera & lens metadata extracted from external mirrorless/DSLR RAW files
 * (.ARW, .RAF, .CR2/.CR3, .NEF, .ORF, .RW2, .DNG) via LibRaw and/or ExifInterface, as well as
 * exact optical metadata from multi-lens phone captures. Persisted in Sidecar JSON so photo
 * info sheets and final exports always retain original camera make/model/lens/exposure without
 * ever overwriting them with the host Android phone's Build.MODEL.
 */
package com.spectrafilm.app

import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class SourceCameraMetadata(
    val make: String? = null,
    val model: String? = null,
    val lensMake: String? = null,
    val lensModel: String? = null,
    val focalLengthMm: Float? = null,
    val equivFocalLength35mm: Int? = null,
    val aperture: Float? = null,
    val exposureTimeSec: Double? = null,
    val iso: Int? = null,
    val dateTimeOriginal: String? = null,
    val orientation: Int? = null,
    val digitalZoomRatio: Float? = null,
    val cameraBase: CameraBaseMetadata? = null,
) {
    val isEmpty: Boolean
        get() = cameraBase == null && make.isNullOrBlank() &&
            model.isNullOrBlank() &&
            lensMake.isNullOrBlank() &&
            lensModel.isNullOrBlank() &&
            (focalLengthMm == null || focalLengthMm <= 0f) &&
            (equivFocalLength35mm == null || equivFocalLength35mm <= 0) &&
            (aperture == null || aperture <= 0f) &&
            (exposureTimeSec == null || exposureTimeSec <= 0.0) &&
            (iso == null || iso <= 0) &&
            dateTimeOriginal.isNullOrBlank() &&
            (orientation == null || orientation <= 0)

    fun toJson(): JSONObject = JSONObject().apply {
        cameraBase?.let { put("cameraBase", it.json()) }
        make?.trim()?.takeIf { it.isNotEmpty() }?.let { put("make", it) }
        model?.trim()?.takeIf { it.isNotEmpty() }?.let { put("model", it) }
        lensMake?.trim()?.takeIf { it.isNotEmpty() }?.let { put("lensMake", it) }
        lensModel?.trim()?.takeIf { it.isNotEmpty() }?.let { put("lensModel", it) }
        focalLengthMm?.takeIf { it.isFinite() && it > 0f }?.let { put("focalLengthMm", it.toDouble()) }
        equivFocalLength35mm?.takeIf { it > 0 }?.let { put("equivFocalLength35mm", it) }
        aperture?.takeIf { it.isFinite() && it > 0f }?.let { put("aperture", it.toDouble()) }
        exposureTimeSec?.takeIf { it.isFinite() && it > 0.0 }?.let { put("exposureTimeSec", it) }
        iso?.takeIf { it > 0 }?.let { put("iso", it) }
        dateTimeOriginal?.trim()?.takeIf { it.isNotEmpty() }?.let { put("dateTimeOriginal", it) }
        orientation?.takeIf { it in 1..8 }?.let { put("orientation", it) }
        digitalZoomRatio?.takeIf { it.isFinite() && it > 1.01f }?.let { put("digitalZoomRatio", it.toDouble()) }
    }

    /** Converts non-empty metadata fields into standard [ExifInterface] tag strings. */
    fun toExifTags(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        make?.trim()?.takeIf { it.isNotEmpty() }?.let { out[ExifInterface.TAG_MAKE] = it }
        model?.trim()?.takeIf { it.isNotEmpty() }?.let { out[ExifInterface.TAG_MODEL] = it }
        lensMake?.trim()?.takeIf { it.isNotEmpty() }?.let { out[ExifInterface.TAG_LENS_MAKE] = it }
        lensModel?.trim()?.takeIf { it.isNotEmpty() }?.let { out[ExifInterface.TAG_LENS_MODEL] = it }
        focalLengthMm?.takeIf { it.isFinite() && it > 0f }?.let { fl ->
            val num = (fl * 100f).roundToLong().coerceAtLeast(1L)
            out[ExifInterface.TAG_FOCAL_LENGTH] = "$num/100"
        }
        equivFocalLength35mm?.takeIf { it > 0 }?.let { eq ->
            out[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM] = eq.toString()
        }
        aperture?.takeIf { it.isFinite() && it > 0f }?.let { fn ->
            val num = (fn * 100f).roundToLong().coerceAtLeast(1L)
            out[ExifInterface.TAG_F_NUMBER] = "$num/100"
        }
        exposureTimeSec?.takeIf { it.isFinite() && it > 0.0 }?.let { sec ->
            out[ExifInterface.TAG_EXPOSURE_TIME] = String.format(Locale.US, "%.6f", sec)
        }
        iso?.takeIf { it > 0 }?.let { isoVal ->
            val s = isoVal.toString()
            out[ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY] = s
            out[ExifInterface.TAG_ISO_SPEED_RATINGS] = s
        }
        dateTimeOriginal?.trim()?.takeIf { it.isNotEmpty() }?.let { dt ->
            out[ExifInterface.TAG_DATETIME_ORIGINAL] = dt
            out[ExifInterface.TAG_DATETIME] = dt
        }
        digitalZoomRatio?.takeIf { it.isFinite() && it > 1.01f }?.let { z ->
            val num = (z * 100f).roundToLong().coerceAtLeast(101L)
            out[ExifInterface.TAG_DIGITAL_ZOOM_RATIO] = "$num/100"
        }
        return out
    }

    /** Merges non-empty fields from [fallback] where this instance is blank/null. */
    fun mergeWithFallback(fallback: SourceCameraMetadata?): SourceCameraMetadata {
        if (fallback == null || fallback.isEmpty) return this
        return SourceCameraMetadata(
            cameraBase = cameraBase ?: fallback.cameraBase,
            make = make?.takeIf { it.isNotBlank() } ?: fallback.make,
            model = model?.takeIf { it.isNotBlank() } ?: fallback.model,
            lensMake = lensMake?.takeIf { it.isNotBlank() } ?: fallback.lensMake,
            lensModel = lensModel?.takeIf { it.isNotBlank() } ?: fallback.lensModel,
            focalLengthMm = focalLengthMm?.takeIf { it > 0f } ?: fallback.focalLengthMm,
            equivFocalLength35mm = equivFocalLength35mm?.takeIf { it > 0 } ?: fallback.equivFocalLength35mm,
            aperture = aperture?.takeIf { it > 0f } ?: fallback.aperture,
            exposureTimeSec = exposureTimeSec?.takeIf { it > 0.0 } ?: fallback.exposureTimeSec,
            iso = iso?.takeIf { it > 0 } ?: fallback.iso,
            dateTimeOriginal = dateTimeOriginal?.takeIf { it.isNotBlank() } ?: fallback.dateTimeOriginal,
            orientation = orientation?.takeIf { it in 1..8 } ?: fallback.orientation,
            digitalZoomRatio = digitalZoomRatio?.takeIf { it > 1.01f } ?: fallback.digitalZoomRatio,
        )
    }

    companion object {
        val EMPTY = SourceCameraMetadata()

        fun fromJson(obj: JSONObject?): SourceCameraMetadata {
            if (obj == null) return EMPTY
            return SourceCameraMetadata(
                cameraBase = obj.optJSONObject("cameraBase")?.let(CameraBaseMetadata::read),
                make = obj.optString("make").trim().takeIf { it.isNotEmpty() },
                model = obj.optString("model").trim().takeIf { it.isNotEmpty() },
                lensMake = obj.optString("lensMake").trim().takeIf { it.isNotEmpty() },
                lensModel = obj.optString("lensModel").trim().takeIf { it.isNotEmpty() },
                focalLengthMm = if (obj.has("focalLengthMm")) {
                    obj.optDouble("focalLengthMm", 0.0).toFloat().takeIf { it.isFinite() && it > 0f }
                } else null,
                equivFocalLength35mm = if (obj.has("equivFocalLength35mm")) {
                    obj.optInt("equivFocalLength35mm", 0).takeIf { it > 0 }
                } else null,
                aperture = if (obj.has("aperture")) {
                    obj.optDouble("aperture", 0.0).toFloat().takeIf { it.isFinite() && it > 0f }
                } else null,
                exposureTimeSec = if (obj.has("exposureTimeSec")) {
                    obj.optDouble("exposureTimeSec", 0.0).takeIf { it.isFinite() && it > 0.0 }
                } else null,
                iso = if (obj.has("iso")) {
                    obj.optInt("iso", 0).takeIf { it > 0 }
                } else null,
                dateTimeOriginal = obj.optString("dateTimeOriginal").trim().takeIf { it.isNotEmpty() },
                orientation = if (obj.has("orientation")) {
                    obj.optInt("orientation", 0).takeIf { it in 1..8 }
                } else null,
                digitalZoomRatio = if (obj.has("digitalZoomRatio")) {
                    obj.optDouble("digitalZoomRatio", 0.0).toFloat().takeIf { it.isFinite() && it > 1.01f }
                } else null,
            )
        }

        /** Maps LibRaw's `sizes.flip` (0/3/5/6) to standard EXIF Orientation (1/3/8/6). */
        fun exifOrientationFromLibRawFlip(flip: Int): Int = when (flip) {
            3 -> ExifInterface.ORIENTATION_ROTATE_180
            5 -> ExifInterface.ORIENTATION_ROTATE_270
            6 -> ExifInterface.ORIENTATION_ROTATE_90
            else -> ExifInterface.ORIENTATION_NORMAL
        }

        /** Formats a Unix epoch timestamp (seconds) into EXIF `yyyy:MM:dd HH:mm:ss`. */
        fun formatExifTimestampSeconds(epochSeconds: Long): String? {
            if (epochSeconds <= 0L) return null
            return SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(epochSeconds * 1000L))
        }

        /**
         * Merges EXIF tags read from [ExifInterface] with fallback [SourceCameraMetadata] (from
         * LibRaw / Sidecar). Existing non-blank source tags win unless [overrideOpticalTags] is
         * true (used for in-app multi-lens captures where exact resolved sensor optical tags
         * supersede ambiguous HAL defaults). Never injects host phone Make/Model.
         */
        fun mergeIntoExifTags(
            baseTags: Map<String, String>,
            metadata: SourceCameraMetadata?,
            overrideOpticalTags: Boolean = false,
        ): Map<String, String> {
            if (metadata == null || metadata.isEmpty) return baseTags
            val merged = LinkedHashMap(baseTags)
            val metaTags = metadata.toExifTags()
            val opticalOverrideKeys = setOf(
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
            )
            for ((k, v) in metaTags) {
                val existing = merged[k]
                if (existing.isNullOrBlank() || (overrideOpticalTags && k in opticalOverrideKeys)) {
                    merged[k] = v
                }
            }
            return merged
        }

        /** Builds a [SourceCameraMetadata] from an [ExifInterface] tag lookup. */
        fun fromExifLookup(tag: (String) -> String?): SourceCameraMetadata {
            val isoRaw = tag(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
                ?: tag(ExifInterface.TAG_ISO_SPEED_RATINGS)
                ?: tag(ExifInterface.TAG_ISO_SPEED)
            val isoVal = isoRaw?.trim()?.split(',')?.firstOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            return SourceCameraMetadata(
                make = tag(ExifInterface.TAG_MAKE)?.trim()?.takeIf { it.isNotEmpty() },
                model = tag(ExifInterface.TAG_MODEL)?.trim()?.takeIf { it.isNotEmpty() },
                lensMake = tag(ExifInterface.TAG_LENS_MAKE)?.trim()?.takeIf { it.isNotEmpty() },
                lensModel = tag(ExifInterface.TAG_LENS_MODEL)?.trim()?.takeIf { it.isNotEmpty() },
                focalLengthMm = PhotoInfoFormat.rational(tag(ExifInterface.TAG_FOCAL_LENGTH))?.toFloat(),
                equivFocalLength35mm = tag(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)
                    ?.trim()?.toDoubleOrNull()?.roundToInt()?.takeIf { it > 0 },
                aperture = PhotoInfoFormat.rational(tag(ExifInterface.TAG_F_NUMBER))?.toFloat(),
                exposureTimeSec = PhotoInfoFormat.rational(tag(ExifInterface.TAG_EXPOSURE_TIME)),
                iso = isoVal,
                dateTimeOriginal = (tag(ExifInterface.TAG_DATETIME_ORIGINAL) ?: tag(ExifInterface.TAG_DATETIME))
                    ?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("0000") },
                orientation = tag(ExifInterface.TAG_ORIENTATION)?.toIntOrNull()?.takeIf { it in 1..8 },
                digitalZoomRatio = PhotoInfoFormat.rational(tag(ExifInterface.TAG_DIGITAL_ZOOM_RATIO))
                    ?.toFloat()?.takeIf { it > 1.01f },
            )
        }
    }
}
