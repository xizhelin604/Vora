/*
 * Spektrafilm for Android — Vora watermark & paper-frame data model. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure, JVM-testable, JSON-serializable model for Phase 1's 5-category / 9-template system
 * with an extensible [WatermarkTemplateSpec] schema ready for Phase 2 custom user templates.
 */
package com.spectrafilm.app.watermark

import androidx.annotation.StringRes
import com.spectrafilm.app.R
import org.json.JSONArray
import org.json.JSONObject

/** Five curated watermark & paper-frame categories shown as grouped sections in the picker. */
enum class WatermarkCategory(@StringRes val labelRes: Int) {
    CLASSIC_PAPER(R.string.watermark_cat_classic_paper),
    ACCENT_FRAME(R.string.watermark_cat_accent_frame),
    MASTER_MARK(R.string.watermark_cat_master_mark),
    DARKROOM_FILM(R.string.watermark_cat_darkroom_film),
    TEXT_OVERLAY(R.string.watermark_cat_text_overlay),
}

/**
 * Built-in watermark templates (Phase 1: 9 styles across 5 categories) plus [NONE].
 * Persisted by [id]; never rename existing IDs.
 */
enum class WatermarkTemplateId(
    val id: String,
    val category: WatermarkCategory?,
    @StringRes val labelRes: Int,
) {
    NONE("none", null, R.string.watermark_style_none),

    // Class A: Classic Paper
    A1_SPLIT("a1_split", WatermarkCategory.CLASSIC_PAPER, R.string.watermark_style_a1_split),
    A2_CENTER("a2_center", WatermarkCategory.CLASSIC_PAPER, R.string.watermark_style_a2_center),
    A3_TOP_WORDMARK("a3_top_wordmark", WatermarkCategory.CLASSIC_PAPER, R.string.watermark_style_a3_top_wordmark),

    // Class B: Accent Palette Frame
    B1_PALETTE_DOTS("b1_palette_dots", WatermarkCategory.ACCENT_FRAME, R.string.watermark_style_b1_palette_dots),
    B2_PALETTE_BAR("b2_palette_bar", WatermarkCategory.ACCENT_FRAME, R.string.watermark_style_b2_palette_bar),

    // Class C: Master Mark
    C1_SIGNATURE_CENTER("c1_signature_center", WatermarkCategory.MASTER_MARK, R.string.watermark_style_c1_signature_center),

    // Class D: Darkroom Film
    D1_MEDIUM_FORMAT("d1_medium_format", WatermarkCategory.DARKROOM_FILM, R.string.watermark_style_d1_medium_format),

    // Class E: Text Overlay (frameless)
    E1_OVERLAY_LEFT("e1_overlay_left", WatermarkCategory.TEXT_OVERLAY, R.string.watermark_style_e1_overlay_left),
    E2_OVERLAY_CENTER("e2_overlay_center", WatermarkCategory.TEXT_OVERLAY, R.string.watermark_style_e2_overlay_center),
    ;

    val isNone: Boolean get() = this == NONE
    val usesPalette: Boolean get() = category == WatermarkCategory.ACCENT_FRAME
    val isDarkroomFilm: Boolean get() = category == WatermarkCategory.DARKROOM_FILM
    val isOverlay: Boolean get() = category == WatermarkCategory.TEXT_OVERLAY

    companion object {
        val BUILT_IN_STYLES: List<WatermarkTemplateId> = entries.filter { it != NONE }

        fun byCategory(category: WatermarkCategory): List<WatermarkTemplateId> =
            BUILT_IN_STYLES.filter { it.category == category }

        fun fromId(raw: String?): WatermarkTemplateId =
            entries.firstOrNull { it.id == raw || it.name == raw } ?: A1_SPLIT
    }
}

/** Fourteen user-toggleable watermark data fields. */
enum class WatermarkField(val id: String, @StringRes val labelRes: Int) {
    FILM_NAME("film_name", R.string.watermark_field_film_name),
    DATE("date", R.string.watermark_field_date),
    TIME("time", R.string.watermark_field_time),
    FOCAL_LENGTH("focal_length", R.string.watermark_field_focal_length),
    APERTURE("aperture", R.string.watermark_field_aperture),
    SHUTTER("shutter", R.string.watermark_field_shutter),
    ISO("iso", R.string.watermark_field_iso),
    CAMERA_MODEL("camera_model", R.string.watermark_field_camera_model),
    LENS_MODEL("lens_model", R.string.watermark_field_lens_model),
    LOCATION("location", R.string.watermark_field_location),
    SIGNATURE("signature", R.string.watermark_field_signature),
    FRAME_NUMBER("frame_number", R.string.watermark_field_frame_number),
    PALETTE("palette", R.string.watermark_field_palette),
    WORDMARK("wordmark", R.string.watermark_field_wordmark),
    ;

    companion object {
        /** Default 7 enabled fields on A1 (the default template). */
        val CORE_DEFAULT_SET: Set<WatermarkField> = linkedSetOf(
            FILM_NAME,
            DATE,
            FOCAL_LENGTH,
            APERTURE,
            SHUTTER,
            ISO,
            WORDMARK,
        )

        fun defaultFor(templateId: WatermarkTemplateId): Set<WatermarkField> = when {
            templateId.usesPalette -> CORE_DEFAULT_SET + PALETTE
            templateId.isDarkroomFilm -> CORE_DEFAULT_SET + FRAME_NUMBER
            else -> CORE_DEFAULT_SET
        }

        fun fromId(raw: String?): WatermarkField? =
            entries.firstOrNull { it.id == raw || it.name == raw }
    }
}

/** Optional explicit export-time center crop for D1 medium-format frame. Never applied silently. */
enum class D1AspectCrop(val id: String, @StringRes val labelRes: Int) {
    ORIGINAL("original", R.string.watermark_d1_crop_original),
    SQUARE_6X6("6x6", R.string.watermark_d1_crop_6x6),
    RECT_6X7("6x7", R.string.watermark_d1_crop_6x7),
    ;

    companion object {
        fun fromId(raw: String?): D1AspectCrop =
            entries.firstOrNull { it.id == raw || it.name == raw } ?: ORIGINAL
    }
}

/** Font roles mapped to static subsetted OFL TTF assets in `assets/fonts/`. */
enum class WatermarkFontRole(val assetPath: String, val isBoldFallback: Boolean) {
    MANROPE_REGULAR("fonts/Manrope-Regular.ttf", false),
    MANROPE_SEMIBOLD("fonts/Manrope-SemiBold.ttf", true),
    SOURCE_SERIF_ITALIC("fonts/SourceSerif4-MediumItalic.ttf", false),
    IBM_PLEX_MONO_REGULAR("fonts/IBMPlexMono-Regular.ttf", false),
    IBM_PLEX_MONO_SEMIBOLD("fonts/IBMPlexMono-SemiBold.ttf", true),
    CAVEAT_MEDIUM("fonts/Caveat-Medium.ttf", false),
}

/**
 * Extensible Phase-2 serializable template descriptor (schema v1).
 * Phase 1 built-in templates expose their canonical spec through [WatermarkBuiltInSpecs];
 * Phase 2 custom templates can serialize/deserialize directly to JSON using the same schema.
 */
data class WatermarkFrameGeometrySpec(
    val backgroundArgb: Int,
    val leftRatio: Float,
    val rightRatio: Float,
    val topRatio: Float,
    val bottomRatio: Float,
    val photoCornerRadiusRatio: Float,
    val hasLeftDoubleVNotch: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("backgroundArgb", backgroundArgb)
        put("leftRatio", leftRatio.toDouble())
        put("rightRatio", rightRatio.toDouble())
        put("topRatio", topRatio.toDouble())
        put("bottomRatio", bottomRatio.toDouble())
        put("photoCornerRadiusRatio", photoCornerRadiusRatio.toDouble())
        put("hasLeftDoubleVNotch", hasLeftDoubleVNotch)
    }

    companion object {
        fun fromJson(obj: JSONObject): WatermarkFrameGeometrySpec = WatermarkFrameGeometrySpec(
            backgroundArgb = obj.optInt("backgroundArgb", WatermarkPaletteTokens.PAPER_WHITE),
            leftRatio = obj.optDouble("leftRatio", 0.022).toFloat(),
            rightRatio = obj.optDouble("rightRatio", 0.022).toFloat(),
            topRatio = obj.optDouble("topRatio", 0.022).toFloat(),
            bottomRatio = obj.optDouble("bottomRatio", 0.110).toFloat(),
            photoCornerRadiusRatio = obj.optDouble("photoCornerRadiusRatio", 0.012).toFloat(),
            hasLeftDoubleVNotch = obj.optBoolean("hasLeftDoubleVNotch", false),
        )
    }
}

data class WatermarkSlotSpec(
    val slotId: String,
    val fontRole: WatermarkFontRole,
    val textSizeRatio: Float,
    val letterSpacingEm: Float = 0f,
    val colorArgb: Int,
    val tabularNums: Boolean = false,
    val fields: List<WatermarkField> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("slotId", slotId)
        put("fontRole", fontRole.name)
        put("textSizeRatio", textSizeRatio.toDouble())
        put("letterSpacingEm", letterSpacingEm.toDouble())
        put("colorArgb", colorArgb)
        put("tabularNums", tabularNums)
        put("fields", JSONArray(fields.map { it.id }))
    }

    companion object {
        fun fromJson(obj: JSONObject): WatermarkSlotSpec {
            val fieldsArr = obj.optJSONArray("fields")
            val parsedFields = buildList {
                if (fieldsArr != null) {
                    for (i in 0 until fieldsArr.length()) {
                        WatermarkField.fromId(fieldsArr.optString(i))?.let(::add)
                    }
                }
            }
            val role = runCatching { WatermarkFontRole.valueOf(obj.optString("fontRole")) }
                .getOrDefault(WatermarkFontRole.MANROPE_REGULAR)
            return WatermarkSlotSpec(
                slotId = obj.optString("slotId"),
                fontRole = role,
                textSizeRatio = obj.optDouble("textSizeRatio", 0.018).toFloat(),
                letterSpacingEm = obj.optDouble("letterSpacingEm", 0.0).toFloat(),
                colorArgb = obj.optInt("colorArgb", WatermarkPaletteTokens.INK_PRIMARY),
                tabularNums = obj.optBoolean("tabularNums", false),
                fields = parsedFields,
            )
        }
    }
}

data class WatermarkTemplateSpec(
    val id: String,
    val schemaVersion: Int = SCHEMA_VERSION,
    val category: WatermarkCategory,
    val builtIn: Boolean = true,
    val geometry: WatermarkFrameGeometrySpec,
    val slots: List<WatermarkSlotSpec> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("schemaVersion", schemaVersion)
        put("category", category.name)
        put("builtIn", builtIn)
        put("geometry", geometry.toJson())
        put("slots", JSONArray().apply { slots.forEach { put(it.toJson()) } })
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromJson(obj: JSONObject): WatermarkTemplateSpec {
            val category = runCatching { WatermarkCategory.valueOf(obj.optString("category")) }
                .getOrDefault(WatermarkCategory.CLASSIC_PAPER)
            val slotsArr = obj.optJSONArray("slots")
            val slots = buildList {
                if (slotsArr != null) {
                    for (i in 0 until slotsArr.length()) {
                        slotsArr.optJSONObject(i)?.let { add(WatermarkSlotSpec.fromJson(it)) }
                    }
                }
            }
            return WatermarkTemplateSpec(
                id = obj.optString("id", "custom"),
                schemaVersion = obj.optInt("schemaVersion", SCHEMA_VERSION),
                category = category,
                builtIn = obj.optBoolean("builtIn", false),
                geometry = obj.optJSONObject("geometry")
                    ?.let(WatermarkFrameGeometrySpec::fromJson)
                    ?: WatermarkBuiltInSpecs.CLASSIC_PAPER_GEOMETRY,
                slots = slots,
            )
        }
    }
}

/** Shared colour constants across all 5 categories. */
object WatermarkPaletteTokens {
    const val PAPER_WHITE: Int = 0xFFFAFAF8.toInt()
    const val INK_PRIMARY: Int = 0xFF1A1917.toInt()
    const val INK_SECONDARY: Int = 0xFF8A857C.toInt()
    const val AMBER_DOT: Int = 0xFFC98A3D.toInt()
    const val HAIRLINE_DIVIDER: Int = 0x261A1917

    const val DARKROOM_BLACK: Int = 0xFF0C0C0B.toInt()
    const val DARKROOM_AMBER: Int = 0xFFD8903A.toInt()
    const val DARKROOM_WARM_WHITE: Int = 0xFFEEE8DC.toInt()
    const val DARKROOM_MUTED_GRAY: Int = 0xFF968F86.toInt()

    const val OVERLAY_LIGHT_PRIMARY: Int = 0xFFFAFAF8.toInt()
    const val OVERLAY_LIGHT_SECONDARY: Int = 0xD1FAFAF8.toInt()
    const val OVERLAY_DARK_PRIMARY: Int = 0xFF1A1917.toInt()
    const val OVERLAY_DARK_SECONDARY: Int = 0xC71A1917.toInt()
    const val OVERLAY_SHADOW_DARK: Int = 0x66000000
    const val OVERLAY_SHADOW_LIGHT: Int = 0x40FFFFFF
    const val OVERLAY_SCRIM_BOTTOM_ALPHA: Int = 0x47 // ~0.28 * 255 = 71.4 -> 0x47
}

/** Canonical built-in template specs (extensible base for Phase 2 custom templates). */
object WatermarkBuiltInSpecs {
    val CLASSIC_PAPER_GEOMETRY = WatermarkFrameGeometrySpec(
        backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
        leftRatio = 0.022f,
        rightRatio = 0.022f,
        topRatio = 0.022f,
        bottomRatio = 0.110f,
        photoCornerRadiusRatio = 0.012f,
    )

    fun specFor(templateId: WatermarkTemplateId): WatermarkTemplateSpec? = when (templateId) {
        WatermarkTemplateId.NONE -> null
        WatermarkTemplateId.A1_SPLIT -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.CLASSIC_PAPER,
            geometry = CLASSIC_PAPER_GEOMETRY,
        )
        WatermarkTemplateId.A2_CENTER -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.CLASSIC_PAPER,
            geometry = CLASSIC_PAPER_GEOMETRY.copy(bottomRatio = 0.130f),
        )
        WatermarkTemplateId.A3_TOP_WORDMARK -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.CLASSIC_PAPER,
            geometry = CLASSIC_PAPER_GEOMETRY.copy(topRatio = 0.070f),
        )
        WatermarkTemplateId.B1_PALETTE_DOTS -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.ACCENT_FRAME,
            geometry = CLASSIC_PAPER_GEOMETRY,
        )
        WatermarkTemplateId.B2_PALETTE_BAR -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.ACCENT_FRAME,
            geometry = CLASSIC_PAPER_GEOMETRY,
        )
        WatermarkTemplateId.C1_SIGNATURE_CENTER -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.MASTER_MARK,
            geometry = CLASSIC_PAPER_GEOMETRY.copy(bottomRatio = 0.150f),
        )
        WatermarkTemplateId.D1_MEDIUM_FORMAT -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.DARKROOM_FILM,
            geometry = WatermarkFrameGeometrySpec(
                backgroundArgb = WatermarkPaletteTokens.DARKROOM_BLACK,
                leftRatio = 0.048f,
                rightRatio = 0.048f,
                topRatio = 0.062f,
                bottomRatio = 0.078f,
                photoCornerRadiusRatio = 0.008f,
                hasLeftDoubleVNotch = true,
            ),
        )
        WatermarkTemplateId.E1_OVERLAY_LEFT -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.TEXT_OVERLAY,
            geometry = WatermarkFrameGeometrySpec(0, 0f, 0f, 0f, 0f, 0f),
        )
        WatermarkTemplateId.E2_OVERLAY_CENTER -> WatermarkTemplateSpec(
            id = templateId.id,
            category = WatermarkCategory.TEXT_OVERLAY,
            geometry = WatermarkFrameGeometrySpec(0, 0f, 0f, 0f, 0f, 0f),
        )
    }
}

/**
 * User's persisted watermark selection & field configuration.
 * Serializable to JSON for DataStore persistence and export cache keying.
 */
data class WatermarkConfig(
    val templateId: WatermarkTemplateId = WatermarkTemplateId.A1_SPLIT,
    val enabledFields: Set<WatermarkField> = WatermarkField.defaultFor(templateId),
    val signature: String = "",
    val customLocation: String = "",
    val d1Crop: D1AspectCrop = D1AspectCrop.ORIGINAL,
    /** Tracks whether the user explicitly disabled B-series palette or D1 frame number. */
    val userDisabledPalette: Boolean = false,
    val userDisabledFrameNumber: Boolean = false,
    /** Reserved for Phase 2 user custom template JSON persistence. */
    val customTemplateSpec: WatermarkTemplateSpec? = null,
) {
    val isNone: Boolean get() = templateId == WatermarkTemplateId.NONE

    fun isEnabled(field: WatermarkField): Boolean = field in enabledFields

    /** Switches template while preserving user field preferences and auto-enabling B/D intrinsic fields unless user turned them off. */
    fun withTemplate(next: WatermarkTemplateId): WatermarkConfig {
        val nextFields = LinkedHashSet(enabledFields)
        if (next.usesPalette && !userDisabledPalette) {
            nextFields.add(WatermarkField.PALETTE)
        }
        if (next.isDarkroomFilm && !userDisabledFrameNumber) {
            nextFields.add(WatermarkField.FRAME_NUMBER)
        }
        return copy(templateId = next, enabledFields = nextFields)
    }

    /** Toggles [field] on/off and tracks explicit user opt-outs for B-palette and D1 frame number. */
    fun toggleField(field: WatermarkField): WatermarkConfig {
        val nextFields = LinkedHashSet(enabledFields)
        val nowEnabled = if (field in nextFields) {
            nextFields.remove(field)
            false
        } else {
            nextFields.add(field)
            true
        }
        return copy(
            enabledFields = nextFields,
            userDisabledPalette = if (field == WatermarkField.PALETTE) !nowEnabled else userDisabledPalette,
            userDisabledFrameNumber = if (field == WatermarkField.FRAME_NUMBER) !nowEnabled else userDisabledFrameNumber,
        )
    }

    /** Effective config used for rendering a preview card of [previewTemplate] in the grouped picker. */
    fun forPreviewCard(previewTemplate: WatermarkTemplateId): WatermarkConfig =
        withTemplate(previewTemplate)

    /** Deterministic cache key covering every setting that affects exported pixels. */
    fun cacheKey(): String {
        if (isNone) return "none"
        val sortedFields = enabledFields.map { it.id }.sorted().joinToString(",")
        return buildString {
            append("wm:v1|tpl=").append(templateId.id)
            append("|f=").append(sortedFields)
            if (signature.isNotBlank()) append("|sig=").append(signature.trim())
            if (customLocation.isNotBlank()) append("|loc=").append(customLocation.trim())
            if (templateId == WatermarkTemplateId.D1_MEDIUM_FORMAT && d1Crop != D1AspectCrop.ORIGINAL) {
                append("|crop=").append(d1Crop.id)
            }
            customTemplateSpec?.let { append("|ctpl=").append(it.id) }
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("templateId", templateId.id)
        put("enabledFields", JSONArray(enabledFields.map { it.id }))
        if (signature.isNotEmpty()) put("signature", signature)
        if (customLocation.isNotEmpty()) put("customLocation", customLocation)
        if (d1Crop != D1AspectCrop.ORIGINAL) put("d1Crop", d1Crop.id)
        if (userDisabledPalette) put("userDisabledPalette", true)
        if (userDisabledFrameNumber) put("userDisabledFrameNumber", true)
        customTemplateSpec?.let { put("customTemplateSpec", it.toJson()) }
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val SIGNATURE_MAX_CHARS = 48
        const val LOCATION_MAX_CHARS = 48

        val DEFAULT = WatermarkConfig(
            templateId = WatermarkTemplateId.A1_SPLIT,
            enabledFields = WatermarkField.CORE_DEFAULT_SET,
        )

        val NONE = WatermarkConfig(
            templateId = WatermarkTemplateId.NONE,
            enabledFields = WatermarkField.CORE_DEFAULT_SET,
        )

        fun cleanText(raw: String, maxChars: Int): String =
            raw.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(maxChars)

        fun fromJson(obj: JSONObject?): WatermarkConfig {
            if (obj == null) return DEFAULT
            val tpl = WatermarkTemplateId.fromId(obj.optString("templateId"))
            val fieldsArr = obj.optJSONArray("enabledFields")
            val fields = if (fieldsArr != null) {
                val parsed = LinkedHashSet<WatermarkField>()
                for (i in 0 until fieldsArr.length()) {
                    WatermarkField.fromId(fieldsArr.optString(i))?.let(parsed::add)
                }
                parsed
            } else {
                WatermarkField.defaultFor(tpl)
            }
            return WatermarkConfig(
                templateId = tpl,
                enabledFields = fields,
                signature = cleanText(obj.optString("signature", ""), SIGNATURE_MAX_CHARS),
                customLocation = cleanText(obj.optString("customLocation", ""), LOCATION_MAX_CHARS),
                d1Crop = D1AspectCrop.fromId(obj.optString("d1Crop", D1AspectCrop.ORIGINAL.id)),
                userDisabledPalette = obj.optBoolean("userDisabledPalette", false),
                userDisabledFrameNumber = obj.optBoolean("userDisabledFrameNumber", false),
                customTemplateSpec = obj.optJSONObject("customTemplateSpec")
                    ?.let(WatermarkTemplateSpec::fromJson),
            )
        }
    }
}

/** Raw per-photo metadata fed into [WatermarkMetadataFormatter] & [WatermarkLayoutEngine]. */
data class WatermarkPhotoMetadata(
    val filmName: String? = null,
    val dateTimeRaw: String? = null,
    val focalLengthMm: Double? = null,
    val equivFocalLength35mm: Int? = null,
    val aperture: Double? = null,
    val exposureTimeSec: Double? = null,
    val iso: Int? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val lensMake: String? = null,
    val lensModel: String? = null,
    /** Existing readable EXIF location text only; never populated via GPS permission or network lookup. */
    val exifLocationText: String? = null,
    /** 1-based sequence number from Lightbox film roll; null when unavailable (never fabricated). */
    val lightboxFrameNumber: Int? = null,
) {
    fun cacheKey(): String = listOf(
        filmName.orEmpty(),
        dateTimeRaw.orEmpty(),
        focalLengthMm?.toString().orEmpty(),
        equivFocalLength35mm?.toString().orEmpty(),
        aperture?.toString().orEmpty(),
        exposureTimeSec?.toString().orEmpty(),
        iso?.toString().orEmpty(),
        cameraMake.orEmpty(),
        cameraModel.orEmpty(),
        lensMake.orEmpty(),
        lensModel.orEmpty(),
        exifLocationText.orEmpty(),
        lightboxFrameNumber?.toString().orEmpty(),
    ).joinToString("|")
}

/** Cached visual analysis computed once on a 120px long-edge thumbnail. */
data class WatermarkPhotoAnalysis(
    /** Five deterministic MedianCut sRGB colours sorted brightest to darkest by perceived luminance. */
    val palette: List<Int>,
    /** Average perceived luminance [0, 1] of the bottom 0.12S strip. */
    val bottomStripLuminance: Float,
    /** True when deep ink text reads better than light text on the bottom strip. */
    val useDarkOverlayText: Boolean,
    /** True only when contrast on the bottom strip is insufficient and a 0->0.28 gradient scrim is needed. */
    val needsOverlayScrim: Boolean,
) {
    companion object {
        val FALLBACK = WatermarkPhotoAnalysis(
            palette = listOf(
                0xFFDCD6CC.toInt(),
                0xFFB5A999.toInt(),
                0xFF8C7E6D.toInt(),
                0xFF5D5348.toInt(),
                0xFF2E2A25.toInt(),
            ),
            bottomStripLuminance = 0.45f,
            useDarkOverlayText = false,
            needsOverlayScrim = true,
        )
    }
}
