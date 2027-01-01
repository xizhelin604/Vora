/*
 * Vora (Spektrafilm for Android) — Custom Preset domain model, whitelist snapshot & validation. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Strictly whitelists ONLY look & texture parameters (colour, exposure/tone curve, WB/tint,
 * saturation/vibrance/skin tone, preflash/enlarger filters, couplers, grain, vignette, halation)
 * while excluding single-photo framing/crop/rotation, masks, optical/camera metadata, preview
 * resolution, and export color-space settings.
 */
package com.spectrafilm.app

import com.spectrafilm.app.editor.GrainDialModel
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal const val CUSTOM_PRESET_SCHEMA_VERSION = 1
internal const val CUSTOM_PRESET_NAME_MIN_LEN = 1
internal const val CUSTOM_PRESET_NAME_MAX_LEN = 20

/**
 * Pure look & texture parameter snapshot stored inside a [CustomPreset].
 *
 * Explicitly EXCLUDES:
 *   - Framing / geometry: crop, cropCenter, cropSize, straightenDegrees, aspectRatio,
 *     aspectOrientation, digitalZoomRatio, rawSensorFullWidth/Height, manualRotationDeg
 *   - Per-photo masks & metadata: localAdjustments, sourceCameraMetadata, autoNorm*, lensCalib*,
 *     rawWhiteBalance/rawTemperature/rawTint/rawHotPixels/rawChromaNoise, dateStamp*
 *   - Device / export settings: previewMaxSize, gpuEngine, gpuExport, outputColorSpace,
 *     savingCctfEncoding, outputGamutCompress, inputGamutCompress
 */
internal data class CustomPresetLookParams(
    val filmProfile: String = GrainDefaultLook.FILM_PROFILE_ID,
    val printProfile: String = GrainDefaultLook.PRINT_PROFILE_ID,
    val scanFilm: Boolean = false,
    val paperGrade: String = SilverPrint.DEFAULT_GRADE,
    val presetVersion: Int = 0,
    // Exposure & tone curve
    val exposureCompensationEv: Float = GrainDefaultLook.BASE_EXPOSURE_EV,
    val contrast: Float = 0f,
    val highlights: Float = GrainDefaultLook.BASE_HIGHLIGHTS,
    val shadows: Float = 0f,
    val filmGammaFactor: Float = GrainDefaultLook.BASE_FILM_GAMMA,
    val printGammaFactor: Float = 1f,
    val toneCurveActive: Boolean = false,
    val toneCurveMaster: List<Pair<Float, Float>> = emptyList(),
    val toneCurveRed: List<Pair<Float, Float>> = emptyList(),
    val toneCurveGreen: List<Pair<Float, Float>> = emptyList(),
    val toneCurveBlue: List<Pair<Float, Float>> = emptyList(),
    val contrastMaskActive: Boolean = false,
    val contrastMaskHighlights: Float = 1.0f,
    val contrastMaskShadows: Float = 0.5f,
    val contrastMaskCore: Float = 0.25f,
    val contrastMaskScale: Float = 0.03f,
    // White balance & tint
    val creativeWbTemp: Float = GrainDefaultLook.BASE_WB_TEMP,
    val creativeWbTint: Float = GrainDefaultLook.BASE_WB_TINT,
    val balanceToFilmStock: Boolean = false,
    // Colour / skin tone / enlarger / preflash / couplers
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val skinTone: Float = GrainDefaultLook.BASE_SKIN_TONE,
    val gamutCompress: Float = 0f,
    val preflashExposure: Float = GrainDefaultLook.BASE_PREFLASH_EXPOSURE,
    val preflashYFilterShift: Float = GrainDefaultLook.BASE_PREFLASH_Y_SHIFT,
    val preflashMFilterShift: Float = GrainDefaultLook.BASE_PREFLASH_M_SHIFT,
    val printYFilterShift: Float = 0f,
    val printMFilterShift: Float = 0f,
    val printExposureCompensation: Boolean = false,
    val couplersActive: Boolean = true,
    val couplersAmount: Float = GrainDefaultLook.BASE_COUPLERS_AMOUNT,
    // Spatial texture effects (kept in preset params; NOT baked into 33^3 LUT)
    val grainActive: Boolean = true,
    val grainPercent: Float = GrainDefaultLook.BASE_GRAIN_PERCENT,
    val grainSublayersActive: Boolean = true,
    val grainBlur: Float = 0.65f,
    val vignette: Float = 0f,
    val halationActive: Boolean = true,
    val halHalationAmount: Float = GrainDefaultLook.BASE_HALATION_AMOUNT,
    val halHalationSpatialScale: Float = GrainDefaultLook.BASE_HALATION_SPATIAL_SCALE,
    val halHalationStrengthPct: Triple<Float, Float, Float> = GrainDefaultLook.BASE_HALATION_STRENGTH_PCT,
    val halScatterAmount: Float = 0f,
    val halNBounces: Int = 2,
) {
    /**
     * Deterministic SHA-256 short hash over ONLY pointwise colour & tone fields that affect the
     * 33^3 3D LUT. Spatial fields (grain, vignette, halation) are intentionally excluded so
     * tweaking spatial-only parameters does not needlessly invalidate the LUT.
     */
    fun pointwiseLutHash(baseFilmId: String): String {
        val sb = StringBuilder(256)
        sb.append("v1|base=").append(baseFilmId)
            .append("|f=").append(filmProfile)
            .append("|p=").append(printProfile)
            .append("|sf=").append(scanFilm)
            .append("|pg=").append(paperGrade)
            .append("|pv=").append(presetVersion)
            .append("|ev=").append(fmt4(exposureCompensationEv))
            .append("|co=").append(fmt3(contrast))
            .append("|hl=").append(fmt3(highlights))
            .append("|sh=").append(fmt3(shadows))
            .append("|fg=").append(fmt3(filmGammaFactor))
            .append("|prg=").append(fmt3(printGammaFactor))
            .append("|wb=").append(fmt3(creativeWbTemp))
            .append("|ti=").append(fmt3(creativeWbTint))
            .append("|bfs=").append(balanceToFilmStock)
            .append("|sat=").append(fmt3(saturation))
            .append("|vib=").append(fmt3(vibrance))
            .append("|sk=").append(fmt3(skinTone))
            .append("|gc=").append(fmt3(gamutCompress))
            .append("|pfe=").append(fmt4(preflashExposure))
            .append("|pfy=").append(fmt3(preflashYFilterShift))
            .append("|pfm=").append(fmt3(preflashMFilterShift))
            .append("|py=").append(fmt3(printYFilterShift))
            .append("|pm=").append(fmt3(printMFilterShift))
            .append("|pec=").append(printExposureCompensation)
            .append("|ca=").append(couplersActive)
            .append("|cam=").append(fmt3(couplersAmount))
            .append("|cma=").append(contrastMaskActive)
            .append("|cmh=").append(fmt3(contrastMaskHighlights))
            .append("|cms=").append(fmt3(contrastMaskShadows))
            .append("|cmc=").append(fmt3(contrastMaskCore))
            .append("|cmsc=").append(fmt4(contrastMaskScale))
            .append("|tca=").append(toneCurveActive)
        if (toneCurveActive) {
            appendCurve(sb, "m", toneCurveMaster)
            appendCurve(sb, "r", toneCurveRed)
            appendCurve(sb, "g", toneCurveGreen)
            appendCurve(sb, "b", toneCurveBlue)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sb.toString().toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(16)
        for (i in 0 until 8) {
            hex.append(String.format(Locale.US, "%02x", digest[i]))
        }
        return hex.toString()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("filmProfile", filmProfile)
        put("printProfile", printProfile)
        put("scanFilm", scanFilm)
        put("paperGrade", paperGrade)
        put("presetVersion", presetVersion)
        put("exposureCompensationEv", exposureCompensationEv.toDouble())
        put("contrast", contrast.toDouble())
        put("highlights", highlights.toDouble())
        put("shadows", shadows.toDouble())
        put("filmGammaFactor", filmGammaFactor.toDouble())
        put("printGammaFactor", printGammaFactor.toDouble())
        put("toneCurveActive", toneCurveActive)
        put("toneCurveMaster", pointsToJson(toneCurveMaster))
        put("toneCurveRed", pointsToJson(toneCurveRed))
        put("toneCurveGreen", pointsToJson(toneCurveGreen))
        put("toneCurveBlue", pointsToJson(toneCurveBlue))
        put("contrastMaskActive", contrastMaskActive)
        put("contrastMaskHighlights", contrastMaskHighlights.toDouble())
        put("contrastMaskShadows", contrastMaskShadows.toDouble())
        put("contrastMaskCore", contrastMaskCore.toDouble())
        put("contrastMaskScale", contrastMaskScale.toDouble())
        put("creativeWbTemp", creativeWbTemp.toDouble())
        put("creativeWbTint", creativeWbTint.toDouble())
        put("balanceToFilmStock", balanceToFilmStock)
        put("saturation", saturation.toDouble())
        put("vibrance", vibrance.toDouble())
        put("skinTone", skinTone.toDouble())
        put("gamutCompress", gamutCompress.toDouble())
        put("preflashExposure", preflashExposure.toDouble())
        put("preflashYFilterShift", preflashYFilterShift.toDouble())
        put("preflashMFilterShift", preflashMFilterShift.toDouble())
        put("printYFilterShift", printYFilterShift.toDouble())
        put("printMFilterShift", printMFilterShift.toDouble())
        put("printExposureCompensation", printExposureCompensation)
        put("couplersActive", couplersActive)
        put("couplersAmount", couplersAmount.toDouble())
        put("grainActive", grainActive)
        put("grainPercent", grainPercent.toDouble())
        put("grainSublayersActive", grainSublayersActive)
        put("grainBlur", grainBlur.toDouble())
        put("vignette", vignette.toDouble())
        put("halationActive", halationActive)
        put("halHalationAmount", halHalationAmount.toDouble())
        put("halHalationSpatialScale", halHalationSpatialScale.toDouble())
        put(
            "halHalationStrengthPct",
            JSONArray()
                .put(halHalationStrengthPct.first.toDouble())
                .put(halHalationStrengthPct.second.toDouble())
                .put(halHalationStrengthPct.third.toDouble()),
        )
        put("halScatterAmount", halScatterAmount.toDouble())
        put("halNBounces", halNBounces)
    }

    companion object {
        /**
         * Extract ONLY whitelisted look & texture parameters from a live editor [ParamsState].
         * Per-photo AutoNormalizer and lens-calibration offsets are stripped from exposure & WB
         * so the saved preset captures the portable creative look rather than one photo's meter.
         */
        fun fromParamsState(state: ParamsState): CustomPresetLookParams {
            val isBw = SilverPrint.isSilverFilm(state.filmProfile)
            val portableEv = (state.exposureCompensationEv - state.autoNormExposureEv - state.lensCalibExposureEv)
                .coerceIn(-3.0f, 3.0f)
            val portableWbTemp = if (isBw) 0f else {
                (state.creativeWbTemp - state.autoNormWbTemp - state.lensCalibWbTemp).coerceIn(-100f, 100f)
            }
            val portableWbTint = if (isBw) 0f else {
                (state.creativeWbTint - state.autoNormWbTint - state.lensCalibWbTint).coerceIn(-100f, 100f)
            }
            return CustomPresetLookParams(
                filmProfile = state.filmProfile,
                printProfile = state.printProfile,
                scanFilm = state.scanFilm,
                paperGrade = state.paperGrade,
                presetVersion = state.presetVersion,
                exposureCompensationEv = portableEv,
                contrast = state.contrast.coerceIn(-100f, 100f),
                highlights = GrainDialModel.readRawHighlights(state).coerceIn(-100f, 100f),
                filmGammaFactor = state.filmGammaFactor,
                printGammaFactor = state.printGammaFactor,
                toneCurveActive = state.toneCurveActive,
                toneCurveMaster = state.toneCurveMaster.toList(),
                toneCurveRed = state.toneCurveRed.toList(),
                toneCurveGreen = state.toneCurveGreen.toList(),
                toneCurveBlue = state.toneCurveBlue.toList(),
                contrastMaskActive = state.contrastMaskActive,
                contrastMaskHighlights = state.contrastMaskHighlights,
                contrastMaskShadows = state.contrastMaskShadows,
                contrastMaskCore = state.contrastMaskCore,
                contrastMaskScale = state.contrastMaskScale,
                creativeWbTemp = portableWbTemp,
                creativeWbTint = portableWbTint,
                balanceToFilmStock = state.balanceToFilmStock,
                saturation = state.saturation.coerceIn(-100f, 100f),
                vibrance = state.vibrance.coerceIn(-100f, 100f),
                skinTone = if (isBw) 0f else state.skinTone.coerceIn(-100f, 100f),
                gamutCompress = state.gamutCompress.coerceIn(0f, 100f),
                preflashExposure = state.preflashExposure,
                preflashYFilterShift = state.preflashYFilterShift,
                preflashMFilterShift = state.preflashMFilterShift,
                printYFilterShift = state.printYFilterShift,
                printMFilterShift = state.printMFilterShift,
                printExposureCompensation = state.printExposureCompensation,
                couplersActive = state.couplersActive,
                couplersAmount = state.couplersAmount,
                grainActive = state.grainActive,
                grainPercent = GrainDialModel.readGrainPercent(state).coerceIn(0f, 100f),
                grainSublayersActive = state.grainSublayersActive,
                grainBlur = state.grainBlur,
                vignette = state.vignette.coerceIn(-100f, 100f),
                halationActive = state.halationActive,
                halHalationAmount = state.halHalationAmount,
                halHalationSpatialScale = state.halHalationSpatialScale,
                halHalationStrengthPct = state.halHalationStrengthPct,
                halScatterAmount = state.halScatterAmount,
                halNBounces = state.halNBounces,
            )
        }

        /** Ignore unknown keys for forward compatibility. */
        fun fromJson(o: JSONObject): CustomPresetLookParams {
            val def = CustomPresetLookParams()
            val halArr = o.optJSONArray("halHalationStrengthPct")
            val halTriple = if (halArr != null && halArr.length() == 3) {
                Triple(
                    halArr.optDouble(0, def.halHalationStrengthPct.first.toDouble()).toFloat(),
                    halArr.optDouble(1, def.halHalationStrengthPct.second.toDouble()).toFloat(),
                    halArr.optDouble(2, def.halHalationStrengthPct.third.toDouble()).toFloat(),
                )
            } else {
                def.halHalationStrengthPct
            }
            return CustomPresetLookParams(
                filmProfile = o.optString("filmProfile", def.filmProfile).ifBlank { def.filmProfile },
                printProfile = o.optString("printProfile", def.printProfile).ifBlank { def.printProfile },
                scanFilm = o.optBoolean("scanFilm", def.scanFilm),
                paperGrade = o.optString("paperGrade", def.paperGrade).ifBlank { def.paperGrade },
                presetVersion = o.optInt("presetVersion", def.presetVersion),
                exposureCompensationEv = o.safeFloat("exposureCompensationEv", def.exposureCompensationEv),
                contrast = o.safeFloat("contrast", def.contrast),
                highlights = o.safeFloat("highlights", def.highlights),
                shadows = o.safeFloat("shadows", def.shadows).coerceIn(-100f, 100f),
                filmGammaFactor = o.safeFloat("filmGammaFactor", def.filmGammaFactor),
                printGammaFactor = o.safeFloat("printGammaFactor", def.printGammaFactor),
                toneCurveActive = o.optBoolean("toneCurveActive", def.toneCurveActive),
                toneCurveMaster = pointsFromJson(o.optJSONArray("toneCurveMaster")),
                toneCurveRed = pointsFromJson(o.optJSONArray("toneCurveRed")),
                toneCurveGreen = pointsFromJson(o.optJSONArray("toneCurveGreen")),
                toneCurveBlue = pointsFromJson(o.optJSONArray("toneCurveBlue")),
                contrastMaskActive = o.optBoolean("contrastMaskActive", def.contrastMaskActive),
                contrastMaskHighlights = o.safeFloat("contrastMaskHighlights", def.contrastMaskHighlights),
                contrastMaskShadows = o.safeFloat("contrastMaskShadows", def.contrastMaskShadows),
                contrastMaskCore = o.safeFloat("contrastMaskCore", def.contrastMaskCore),
                contrastMaskScale = o.safeFloat("contrastMaskScale", def.contrastMaskScale),
                creativeWbTemp = o.safeFloat("creativeWbTemp", def.creativeWbTemp),
                creativeWbTint = o.safeFloat("creativeWbTint", def.creativeWbTint),
                balanceToFilmStock = o.optBoolean("balanceToFilmStock", def.balanceToFilmStock),
                saturation = o.safeFloat("saturation", def.saturation),
                vibrance = o.safeFloat("vibrance", def.vibrance),
                skinTone = o.safeFloat("skinTone", def.skinTone),
                gamutCompress = o.safeFloat("gamutCompress", def.gamutCompress),
                preflashExposure = o.safeFloat("preflashExposure", def.preflashExposure),
                preflashYFilterShift = o.safeFloat("preflashYFilterShift", def.preflashYFilterShift),
                preflashMFilterShift = o.safeFloat("preflashMFilterShift", def.preflashMFilterShift),
                printYFilterShift = o.safeFloat("printYFilterShift", def.printYFilterShift),
                printMFilterShift = o.safeFloat("printMFilterShift", def.printMFilterShift),
                printExposureCompensation = o.optBoolean("printExposureCompensation", def.printExposureCompensation),
                couplersActive = o.optBoolean("couplersActive", def.couplersActive),
                couplersAmount = o.safeFloat("couplersAmount", def.couplersAmount),
                grainActive = o.optBoolean("grainActive", def.grainActive),
                grainPercent = o.safeFloat("grainPercent", def.grainPercent).coerceIn(0f, 100f),
                grainSublayersActive = o.optBoolean("grainSublayersActive", def.grainSublayersActive),
                grainBlur = o.safeFloat("grainBlur", def.grainBlur),
                vignette = o.safeFloat("vignette", def.vignette).coerceIn(-100f, 100f),
                halationActive = o.optBoolean("halationActive", def.halationActive),
                halHalationAmount = o.safeFloat("halHalationAmount", def.halHalationAmount),
                halHalationSpatialScale = o.safeFloat("halHalationSpatialScale", def.halHalationSpatialScale),
                halHalationStrengthPct = halTriple,
                halScatterAmount = o.safeFloat("halScatterAmount", def.halScatterAmount),
                halNBounces = o.optInt("halNBounces", def.halNBounces).coerceIn(1, 5),
            )
        }

        private fun JSONObject.safeFloat(key: String, fallback: Float): Float {
            if (!has(key)) return fallback
            val v = optDouble(key, fallback.toDouble()).toFloat()
            return if (v.isFinite()) v else fallback
        }

        private fun pointsToJson(pts: List<Pair<Float, Float>>): JSONArray = JSONArray().apply {
            for ((x, y) in pts) put(JSONArray().put(x.toDouble()).put(y.toDouble()))
        }

        private fun pointsFromJson(arr: JSONArray?): List<Pair<Float, Float>> {
            if (arr == null) return emptyList()
            val out = ArrayList<Pair<Float, Float>>(arr.length())
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                if (pair.length() < 2) continue
                val x = pair.optDouble(0, Double.NaN).toFloat()
                val y = pair.optDouble(1, Double.NaN).toFloat()
                if (x.isFinite() && y.isFinite()) out.add(x to y)
            }
            return out
        }

        private fun fmt3(v: Float): String = String.format(Locale.US, "%.3f", v)
        private fun fmt4(v: Float): String = String.format(Locale.US, "%.4f", v)

        private fun appendCurve(sb: StringBuilder, tag: String, pts: List<Pair<Float, Float>>) {
            sb.append('|').append(tag).append('=')
            for ((x, y) in pts) {
                sb.append(fmt3(x)).append(',').append(fmt3(y)).append(';')
            }
        }
    }
}

/** One user-authored custom film preset backed by one of the 4 built-in bases. */
internal data class CustomPreset(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val baseFilmId: String,
    val schemaVersion: Int = CUSTOM_PRESET_SCHEMA_VERSION,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val look: CustomPresetLookParams,
    /** Optional user-picked accent dot colour; null falls back to base stock colour. */
    val customAccentColorArgb: Long? = null,
    val recipeAuthor: String = "",
) {
    /** Stable pointwise LUT hash used for disk cache validation & self-healing. */
    val pointwiseLutHash: String
        get() = look.pointwiseLutHash(baseFilmId)

    /** Accent color derived from user swatch choice or the preset's base film stock. */
    val accentColorArgb: Long
        get() = customAccentColorArgb ?: GrainFilmLibrary.accentArgbForStock(look.filmProfile, baseFilmId)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("baseFilmId", baseFilmId)
        put("schemaVersion", schemaVersion)
        put("createdAt", createdAt)
        put("updatedAt", updatedAt)
        put("look", look.toJson())
        if (recipeAuthor.isNotBlank()) put("recipeAuthor", recipeAuthor)
        if (customAccentColorArgb != null) {
            put("accentColorArgb", customAccentColorArgb)
        }
    }

    companion object {
        fun fromJson(o: JSONObject): CustomPreset? {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) return null
            val rawBase = o.optString("baseFilmId").trim()
            val baseFilmId = CustomPresetRules.sanitizeBaseFilmId(rawBase)
            val lookObj = o.optJSONObject("look") ?: return null
            val schemaVersion = o.optInt("schemaVersion", CUSTOM_PRESET_SCHEMA_VERSION).coerceAtLeast(1)
            val createdAt = o.optLong("createdAt", 0L).coerceAtLeast(0L)
            val updatedAt = o.optLong("updatedAt", createdAt).coerceAtLeast(createdAt)
            val customAccent = if (o.has("accentColorArgb") && !o.isNull("accentColorArgb")) {
                o.optLong("accentColorArgb", 0L).takeIf { it != 0L }
            } else {
                null
            }
            return CustomPreset(
                id = id,
                name = name.take(CUSTOM_PRESET_NAME_MAX_LEN),
                baseFilmId = baseFilmId,
                schemaVersion = schemaVersion,
                createdAt = createdAt,
                updatedAt = updatedAt,
                look = CustomPresetLookParams.fromJson(lookObj),
                customAccentColorArgb = customAccent,
                recipeAuthor = o.optString("recipeAuthor", "").take(RecipeCodec.MAX_AUTHOR),
            )
        }
    }
}

internal sealed interface CustomPresetNameValidation {
    data class Valid(val trimmedName: String) : CustomPresetNameValidation
    data object Empty : CustomPresetNameValidation
    data object TooLong : CustomPresetNameValidation
    data object ReservedBuiltIn : CustomPresetNameValidation
}

internal object CustomPresetRules {
    /** The 4 canonical built-in base preset IDs allowed for custom presets. */
    val ALLOWED_BASE_FILM_IDS: Set<String> = setOf(
        GrainFilmLibrary.PRESET_ID_AIRY_400,
        GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200,
        GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE,
        GrainFilmLibrary.PRESET_ID_BW_TRIX_400,
    )

    /** Reserved built-in names (case-insensitive) that user presets can never shadow or overwrite. */
    private val RESERVED_BUILT_IN_NAMES_LOWER: Set<String> = buildSet {
        GrainFilmLibrary.CURATED_QUICK_STOCKS.forEach { preset ->
            add(preset.displayName.lowercase(Locale.ROOT))
            add(preset.shortLabel.lowercase(Locale.ROOT))
        }
        add(GrainFilmLibrary.ORIGINAL_DISPLAY_NAME.lowercase(Locale.ROOT))
        add("original")
    }

    fun isReservedBuiltInName(rawName: String): Boolean {
        val norm = rawName.trim().lowercase(Locale.ROOT)
        return norm in RESERVED_BUILT_IN_NAMES_LOWER
    }

    fun validateName(rawName: String): CustomPresetNameValidation {
        val trimmed = rawName.trim()
        if (trimmed.length < CUSTOM_PRESET_NAME_MIN_LEN) return CustomPresetNameValidation.Empty
        if (trimmed.length > CUSTOM_PRESET_NAME_MAX_LEN) return CustomPresetNameValidation.TooLong
        if (isReservedBuiltInName(trimmed)) return CustomPresetNameValidation.ReservedBuiltIn
        return CustomPresetNameValidation.Valid(trimmed)
    }

    /** Resolve the canonical 4-base preset ID from a live editor [ParamsState]. */
    fun inferBaseFilmId(state: ParamsState): String {
        val direct = state.grainPresetId
        if (direct in ALLOWED_BASE_FILM_IDS) return direct
        if (SilverPrint.isSilverFilm(state.filmProfile)) return GrainFilmLibrary.PRESET_ID_BW_TRIX_400
        if (state.filmProfile == "fujifilm_c200") return GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200
        return GrainFilmLibrary.PRESET_ID_AIRY_400
    }

    fun sanitizeBaseFilmId(raw: String?): String =
        if (raw != null && raw in ALLOWED_BASE_FILM_IDS) raw else GrainFilmLibrary.PRESET_ID_AIRY_400

    /**
     * Apply [preset] non-destructively onto an editor [ParamsState].
     * Preserves per-photo framing/crop/aspect/rotation, masks, optical metadata, AutoNormalizer
     * offsets, previewMaxSize, and outputColorSpace.
     */
    fun applyToEditor(state: ParamsState, preset: CustomPreset) {
        val look = preset.look
        val isBw = SilverPrint.isSilverFilm(look.filmProfile)
        val autoEv = if (state.baselineVersion >= 1) state.autoNormExposureEv else 0f
        val autoWbTemp = if (state.baselineVersion >= 1 && !isBw) state.autoNormWbTemp else 0f
        val autoWbTint = if (state.baselineVersion >= 1 && !isBw) state.autoNormWbTint else 0f
        val calibEv = state.lensCalibExposureEv
        val calibWbTemp = if (!isBw) state.lensCalibWbTemp else 0f
        val calibWbTint = if (!isBw) state.lensCalibWbTint else 0f

        state.baselineVersion = maxOf(state.baselineVersion, GrainDefaultLook.BASELINE_VERSION)
        state.presetVersion = look.presetVersion
        // Base film ID is stored directly so deleting the custom preset never breaks rendering.
        state.grainPresetId = preset.baseFilmId
        state.customPresetId = preset.id
        state.customPresetName = preset.name

        state.filmProfile = look.filmProfile
        state.printProfile = look.printProfile
        state.scanFilm = look.scanFilm
        state.paperGrade = look.paperGrade
        if (!SilverPrint.isSilverPaper(look.printProfile)) {
            state.lastColourPrint = null
        }

        state.autoNormExposureEv = autoEv
        state.autoNormWbTemp = if (isBw) 0f else autoWbTemp
        state.autoNormWbTint = if (isBw) 0f else autoWbTint

        val anchorEv = (autoEv + look.exposureCompensationEv + calibEv).coerceIn(-3.0f, 3.0f)
        val anchorWb = if (isBw) 0f else (autoWbTemp + look.creativeWbTemp + calibWbTemp).coerceIn(-100f, 100f)
        val anchorTint = if (isBw) 0f else (autoWbTint + look.creativeWbTint + calibWbTint).coerceIn(-100f, 100f)
        val anchorHighlights = look.highlights.coerceIn(-100f, 100f)
        val anchorSkin = if (isBw) 0f else look.skinTone.coerceIn(-100f, 100f)

        state.baselineExposureEv = anchorEv
        state.baselineWbTemp = anchorWb
        state.baselineWbTint = anchorTint
        state.baselineHighlights = anchorHighlights
        state.baselineSkinTone = anchorSkin

        state.exposureCompensationEv = anchorEv
        state.creativeWbTemp = anchorWb
        state.creativeWbTint = anchorTint
        state.balanceToFilmStock = look.balanceToFilmStock
        state.contrast = look.contrast
        state.saturation = look.saturation
        state.vibrance = look.vibrance
        state.skinTone = anchorSkin
        state.gamutCompress = look.gamutCompress
        state.vignette = look.vignette

        state.filmGammaFactor = look.filmGammaFactor
        state.printGammaFactor = look.printGammaFactor
        state.toneCurveActive = look.toneCurveActive
        state.toneCurveMaster = look.toneCurveMaster
        state.toneCurveRed = look.toneCurveRed
        state.toneCurveGreen = look.toneCurveGreen
        state.toneCurveBlue = look.toneCurveBlue

        state.contrastMaskActive = look.contrastMaskActive
        state.contrastMaskHighlights = look.contrastMaskHighlights
        state.contrastMaskShadows = look.contrastMaskShadows
        state.contrastMaskCore = look.contrastMaskCore
        state.contrastMaskScale = look.contrastMaskScale
        GrainDialModel.writeRawHighlights(state, anchorHighlights)

        // Compose portable Shadows (-100..+100) into toneCurveMaster when non-zero, and ensure
        // toneCurveActive is enabled whenever contrast or shadows is active so SpektraEngine
        // evaluates both ContrastCurve.composeMaster and the shadow lift/deepen curve.
        val hasShadows = kotlin.math.abs(look.shadows) >= 0.5f
        val hasContrast = kotlin.math.abs(look.contrast) >= 0.5f
        if (hasShadows && !GrainFilmLibrary.isNegativePresetId(preset.baseFilmId)) {
            val shadowShift = (look.shadows.coerceIn(-100f, 100f) / 100f) * 0.11f
            val baseMaster = state.toneCurveMaster
            val y25Base = if (baseMaster.size == 5 && kotlin.math.abs(baseMaster[1].first - 0.25f) < 1e-3f) {
                baseMaster[1].second
            } else {
                0.25f
            }
            val y75Base = if (baseMaster.size == 5 && kotlin.math.abs(baseMaster[3].first - 0.75f) < 1e-3f) {
                baseMaster[3].second
            } else {
                0.75f
            }
            state.toneCurveMaster = listOf(
                0.0f to 0.0f,
                0.25f to (y25Base + shadowShift).coerceIn(0.10f, 0.42f),
                0.50f to 0.50f,
                0.75f to y75Base,
                1.0f to 1.0f,
            )
            state.toneCurveActive = true
        } else if (hasContrast) {
            state.toneCurveActive = true
        }

        state.preflashExposure = look.preflashExposure
        state.preflashYFilterShift = look.preflashYFilterShift
        state.preflashMFilterShift = look.preflashMFilterShift
        state.printYFilterShift = look.printYFilterShift
        state.printMFilterShift = look.printMFilterShift
        state.printExposureCompensation = look.printExposureCompensation

        state.couplersActive = look.couplersActive
        state.couplersAmount = look.couplersAmount
        state.couplersDiffusionSizeUm = 0f
        state.couplersDiffusionTailUm = 0f

        state.grainActive = look.grainActive
        GrainDialModel.writeGrainPercent(state, look.grainPercent)
        state.grainSublayersActive = look.grainSublayersActive
        state.grainBlur = look.grainBlur

        state.halationActive = look.halationActive
        state.halHalationAmount = look.halHalationAmount
        state.halHalationSpatialScale = look.halHalationSpatialScale
        state.halHalationStrengthPct = look.halHalationStrengthPct
        state.halScatterAmount = look.halScatterAmount
        state.halNBounces = look.halNBounces
    }

    /** Build a standalone [ParamsState] for [preset] (used for LUT baking and camera capture). */
    fun createParamsState(preset: CustomPreset): ParamsState {
        val base = GrainFilmLibrary.findQuickPresetById(preset.baseFilmId)
            ?: GrainFilmLibrary.defaultSelection()
        return GrainFilmLibrary.createParamsState(base).also { state ->
            applyToEditor(state, preset)
        }
    }

    /** Build a [GrainFilmSelection] representing [preset] for camera selection, viewfinder, and developing. */
    fun toFilmSelection(preset: CustomPreset): GrainFilmSelection {
        val base = GrainFilmLibrary.findQuickPresetById(preset.baseFilmId)
            ?: GrainFilmLibrary.defaultSelection()
        val look = preset.look
        return GrainFilmSelection(
            presetId = preset.baseFilmId,
            filmId = look.filmProfile,
            printId = look.printProfile,
            scanFilm = look.scanFilm,
            displayName = preset.name,
            shortLabel = preset.name,
            subtitleZh = "自定义 · 基于 ${base.displayName}",
            accentColorArgb = preset.accentColorArgb,
            isGrainDefault = false,
            baseExposureEv = look.exposureCompensationEv,
            baseWbTemp = look.creativeWbTemp,
            baseWbTint = look.creativeWbTint,
            baseHighlights = look.highlights,
            baseSkinTone = look.skinTone,
            baseGrainPercent = look.grainPercent,
            preflashExposure = look.preflashExposure,
            preflashYFilterShift = look.preflashYFilterShift,
            preflashMFilterShift = look.preflashMFilterShift,
            couplersActive = look.couplersActive,
            couplersAmount = look.couplersAmount,
            halationAmount = if (look.halationActive) look.halHalationAmount else 0f,
            halationSpatialScale = look.halHalationSpatialScale,
            halationStrengthPct = look.halHalationStrengthPct,
            filmGammaFactor = look.filmGammaFactor,
            paperGrade = look.paperGrade,
            presetVersion = look.presetVersion,
            baseVignette = look.vignette,
            customPresetId = preset.id,
            customPreset = preset,
        )
    }
}
