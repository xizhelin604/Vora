/*
 * Spektrafilm for Android — shared Grain film & print stock library + Baseline Offset v1 presets. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Single source of truth for the 4 quick film presets & full 25-film / 9-paper catalog shared across:
 *   - CameraScreen quick film switcher (4 quick presets + "更多") & full 25-film / 9-paper drawer
 *   - GrainLutCache on-demand 33^3 3D LUT baking & parameter-hashed disk caching
 *   - CameraDevelopQueue & AutoNormalizer WYSIWYG capture/import developing (`baselineVersion = 1`)
 *   - GrainDarkroomEditorBody preset switching & secondary film/paper library
 */
package com.spectrafilm.app

import android.content.Context
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.engine.ColorSpace
import java.security.MessageDigest
import java.util.Locale

internal data class GrainFilmSelection(
    /** Stable quick preset id (empty string for custom film/paper combinations). */
    val presetId: String = GrainDefaultLook.DEFAULT_PRESET_ID,
    val filmId: String = GrainDefaultLook.FILM_PROFILE_ID,
    val printId: String = GrainDefaultLook.PRINT_PROFILE_ID,
    val scanFilm: Boolean = false,
    val displayName: String = GrainDefaultLook.LOOK_DISPLAY_NAME,
    val shortLabel: String = GrainDefaultLook.LOOK_DISPLAY_NAME,
    val subtitleZh: String = "Portra 400 · 通透自然基准",
    val accentColorArgb: Long = 0xFFE9AA4EL,
    val isGrainDefault: Boolean = true,
    // 5 bidirectional single-dial absolute values (engine = presetAbsolute + uiDialValue).
    val baseExposureEv: Float = GrainDefaultLook.BASE_EXPOSURE_EV,
    val baseWbTemp: Float = GrainDefaultLook.BASE_WB_TEMP,
    val baseWbTint: Float = GrainDefaultLook.BASE_WB_TINT,
    val baseHighlights: Float = GrainDefaultLook.BASE_HIGHLIGHTS,
    val baseSkinTone: Float = GrainDefaultLook.BASE_SKIN_TONE,
    // Independent unidirectional grain slider absolute value [0..100].
    val baseGrainPercent: Float = GrainDefaultLook.BASE_GRAIN_PERCENT,
    // Enlarger preflash & Y/M filter shifts.
    val preflashExposure: Float = GrainDefaultLook.BASE_PREFLASH_EXPOSURE,
    val preflashYFilterShift: Float = GrainDefaultLook.BASE_PREFLASH_Y_SHIFT,
    val preflashMFilterShift: Float = GrainDefaultLook.BASE_PREFLASH_M_SHIFT,
    // Pointwise DIR couplers.
    val couplersActive: Boolean = true,
    val couplersAmount: Float = GrainDefaultLook.BASE_COUPLERS_AMOUNT,
    // Spatial halation (effective in final develop pipeline; not baked into 33^3 LUT).
    val halationAmount: Float = GrainDefaultLook.BASE_HALATION_AMOUNT,
    val halationSpatialScale: Float = GrainDefaultLook.BASE_HALATION_SPATIAL_SCALE,
    val halationStrengthPct: Triple<Float, Float, Float> = GrainDefaultLook.BASE_HALATION_STRENGTH_PCT,
    val filmGammaFactor: Float = GrainDefaultLook.BASE_FILM_GAMMA,
    val paperGrade: String = SilverPrint.DEFAULT_GRADE,
    /** Preset-specific recipe version (0 for legacy/film stocks; 1+ for digital look presets like Negative). */
    val presetVersion: Int = 0,
    /** Optional post-develop vignette baseline [-100..0] (0 = off; -5 = Negative baseline). */
    val baseVignette: Float = 0f,
    /** Non-null when this selection represents a user-created [CustomPreset]. */
    val customPresetId: String? = null,
    val customPreset: CustomPreset? = null,
) {
    /** True when this selection is a user-authored custom preset. */
    val isCustomPreset: Boolean
        get() = !customPresetId.isNullOrBlank() && customPreset != null
    /** Physical AgX grain particle area (µm²) corresponding to [baseGrainPercent]. */
    val baseGrainAreaUm2: Float
        get() = GrainDialModel.grainAreaForPercent(baseGrainPercent)

    /** True for monochrome silver films where WB / Tint / Skin Tone are not applicable. */
    val isMonochrome: Boolean
        get() = !isOriginal && SilverPrint.isSilverFilm(filmId)

    /** True when this selection represents ungraded/unfiltered Original capture ("原图"). */
    val isOriginal: Boolean
        get() = GrainFilmLibrary.isOriginalPresetId(presetId)

    /** True when this selection is the Ricoh GR Negative Film digital look preset ("Negative"). */
    val isRicohNegative: Boolean
        get() = GrainFilmLibrary.isNegativePresetId(presetId)

    /**
     * Stable, filesystem-safe cache key hashing preset id + all pointwise LUT colour/tone
     * parameters (film, paper, scanFilm, paperGrade, exposure, WB, tint, preflash/Y/M,
     * couplers, gamma, skinTone, baselineVersion) so any tuning change automatically
     * invalidates stale disk/memory LUTs.
     */
    val lutCacheKey: String
        get() {
            val custom = customPreset
            if (custom != null) {
                return "custom_${sanitizeId(custom.id)}_${custom.pointwiseLutHash}"
            }
            val prefix = if (presetId.isNotBlank()) {
                sanitizeId(presetId)
            } else {
                val safeFilm = sanitizeId(filmId)
                val safePrint = sanitizeId(printId)
                val mode = if (scanFilm) "slide" else "print"
                "${safeFilm}__${safePrint}__${mode}"
            }
            val sig = String.format(
                Locale.US,
                "bv=%d|p=%s|f=%s|pr=%s|sf=%b|pg=%s|ev=%.4f|wb=%.2f|ti=%.2f|sk=%.2f|pf=%.4f|py=%.2f|pm=%.2f|ca=%b|cam=%.3f|fg=%.3f|pec=0%s",
                GrainDefaultLook.BASELINE_VERSION,
                presetId,
                filmId,
                printId,
                scanFilm,
                paperGrade,
                baseExposureEv,
                baseWbTemp,
                baseWbTint,
                baseSkinTone,
                preflashExposure,
                preflashYFilterShift,
                preflashMFilterShift,
                couplersActive,
                couplersAmount,
                filmGammaFactor,
                if (presetVersion > 0) "|pv=$presetVersion|hl=${String.format(Locale.US, "%.2f", baseHighlights)}" else "",
            )
            return "${prefix}_b${GrainDefaultLook.BASELINE_VERSION}_${shortSha256(sig)}"
        }

    companion object {
        private fun sanitizeId(raw: String): String =
            raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_]+"), "_").take(40)

        private fun shortSha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(12)
            for (i in 0 until 6) {
                sb.append(String.format(Locale.US, "%02x", digest[i]))
            }
            return sb.toString()
        }
    }
}

internal object GrainFilmLibrary {

    const val PRESET_ID_AIRY_400 = GrainDefaultLook.DEFAULT_PRESET_ID
    const val PRESET_ID_CLEAR_SKY_C200 = "clear_sky_c200"
    /** Ricoh GR Negative Film digital look preset (active slot 3 in CURATED_QUICK_STOCKS). */
    const val PRESET_ID_RICOH_NEGATIVE = "ricoh_negative"
    /** Legacy CineStill 800T preset ID preserved 100% for backward compatibility with old Sidecars. */
    const val PRESET_ID_NIGHT_800T = "night_800t"
    const val PRESET_ID_BW_TRIX_400 = "bw_trix_400"
    /** Stable preset id recorded in Sidecars when captured/kept in unfiltered "原图" mode. */
    const val PRESET_ID_ORIGINAL = "original"
    const val ORIGINAL_DISPLAY_NAME = "原图"
    const val ORIGINAL_ACCENT_ARGB = 0xFFA1A1AAL
    const val NEGATIVE_DISPLAY_NAME = "Negative"
    /** Restrained low-saturation cool teal-grey / muted sage swatch for Ricoh Negative Film. */
    const val NEGATIVE_ACCENT_ARGB = 0xFF789E96L

    fun isOriginalPresetId(presetId: String?): Boolean = presetId == PRESET_ID_ORIGINAL

    fun isOriginalLook(state: ParamsState): Boolean = isOriginalPresetId(state.grainPresetId)

    fun isNegativePresetId(presetId: String?): Boolean = presetId == PRESET_ID_RICOH_NEGATIVE

    fun isNegativeLook(state: ParamsState): Boolean = isNegativePresetId(state.grainPresetId)

    fun defaultSelection(): GrainFilmSelection = CURATED_QUICK_STOCKS.first()

    /** Selection representing unfiltered Original capture ("原图", grain 0%, no film LUT). */
    fun originalSelection(): GrainFilmSelection = GrainFilmSelection(
        presetId = PRESET_ID_ORIGINAL,
        filmId = GrainDefaultLook.FILM_PROFILE_ID,
        printId = GrainDefaultLook.PRINT_PROFILE_ID,
        scanFilm = false,
        displayName = ORIGINAL_DISPLAY_NAME,
        shortLabel = ORIGINAL_DISPLAY_NAME,
        subtitleZh = "纯净原始底图 · 无滤镜无颗粒",
        accentColorArgb = ORIGINAL_ACCENT_ARGB,
        isGrainDefault = false,
        baseExposureEv = 0f,
        baseWbTemp = 0f,
        baseWbTint = 0f,
        baseHighlights = 0f,
        baseSkinTone = 0f,
        baseGrainPercent = 0f,
        preflashExposure = 0f,
        preflashYFilterShift = 0f,
        preflashMFilterShift = 0f,
        couplersActive = false,
        couplersAmount = 0f,
        halationAmount = 0f,
        halationSpatialScale = 1.0f,
        halationStrengthPct = Triple(0f, 0f, 0f),
        filmGammaFactor = 1.0f,
    )

    /**
     * 4 curated film quick presets shown in the Camera viewfinder quick switcher strip
     * (alongside the "更多 25+" full-library entry) and at the top of the Editor stock picker.
     */
    val CURATED_QUICK_STOCKS: List<GrainFilmSelection> = listOf(
        // 1. Clear（默认，Baseline Offset v1 — Portra 400 + Portra Endura 轻量化提亮基准）
        GrainFilmSelection(
            presetId = PRESET_ID_AIRY_400,
            filmId = GrainDefaultLook.FILM_PROFILE_ID, // kodak_portra_400
            printId = GrainDefaultLook.PRINT_PROFILE_ID, // kodak_portra_endura
            scanFilm = false,
            displayName = "Clear",
            shortLabel = "Clear",
            subtitleZh = "Portra 400 · Portra Endura 通透自然基准",
            accentColorArgb = 0xFFE9AA4EL,
            isGrainDefault = true,
            baseExposureEv = GrainDefaultLook.BASE_EXPOSURE_EV, // +0.30 EV
            baseWbTemp = GrainDefaultLook.BASE_WB_TEMP, // 0%
            baseWbTint = GrainDefaultLook.BASE_WB_TINT, // +4%
            baseHighlights = GrainDefaultLook.BASE_HIGHLIGHTS, // 0%
            baseSkinTone = GrainDefaultLook.BASE_SKIN_TONE, // +10%
            baseGrainPercent = GrainDefaultLook.BASE_GRAIN_PERCENT, // 15%
            preflashExposure = GrainDefaultLook.BASE_PREFLASH_EXPOSURE, // 0.02
            preflashYFilterShift = GrainDefaultLook.BASE_PREFLASH_Y_SHIFT, // +14
            preflashMFilterShift = GrainDefaultLook.BASE_PREFLASH_M_SHIFT, // +22
            couplersActive = true,
            couplersAmount = GrainDefaultLook.BASE_COUPLERS_AMOUNT, // 0.30
            halationAmount = GrainDefaultLook.BASE_HALATION_AMOUNT, // 1.0 -> profile strong (0.015 R / 0.005 G)
            halationSpatialScale = GrainDefaultLook.BASE_HALATION_SPATIAL_SCALE, // 0.7
            halationStrengthPct = GrainDefaultLook.BASE_HALATION_STRENGTH_PCT,
            filmGammaFactor = GrainDefaultLook.BASE_FILM_GAMMA,
        ),
        // 2. Alpine（Fujifilm C200 + Crystal Archive Type II）
        GrainFilmSelection(
            presetId = PRESET_ID_CLEAR_SKY_C200,
            filmId = "fujifilm_c200",
            printId = "fujifilm_crystal_archive_typeii",
            scanFilm = false,
            displayName = "Alpine",
            shortLabel = "Alpine",
            subtitleZh = "C200 · Crystal Archive Type II 清透冷高光",
            accentColorArgb = 0xFF77C9A8L,
            isGrainDefault = false,
            baseExposureEv = 0.25f,
            baseWbTemp = -4f,
            baseWbTint = 0f,
            baseHighlights = -20f,
            baseSkinTone = 0f,
            baseGrainPercent = 12f,
            preflashExposure = 0.03f,
            preflashYFilterShift = -20f,
            preflashMFilterShift = -20f,
            couplersActive = true,
            couplersAmount = 0.8f,
            // C200 profile antihalation="weak" -> engine built-in (0.08 R / 0.02 G / 0.0 B).
            halationAmount = 1.0f,
            halationSpatialScale = 1.0f,
            halationStrengthPct = Triple(8f, 2f, 0f),
            filmGammaFactor = 1.0f,
        ),
        // 3. Negative（理光负片风格 Ricoh GR Negative Film — RAW 中性显影基底 + 后置数码调色层；JPG 直通后置数码调色层）
        GrainFilmSelection(
            presetId = PRESET_ID_RICOH_NEGATIVE,
            filmId = GrainDefaultLook.FILM_PROFILE_ID, // kodak_portra_400 (RAW neutral base)
            printId = GrainDefaultLook.PRINT_PROFILE_ID, // kodak_portra_endura (RAW neutral base)
            scanFilm = false,
            displayName = NEGATIVE_DISPLAY_NAME,
            shortLabel = NEGATIVE_DISPLAY_NAME,
            subtitleZh = "理光负片风格 · 低饱和青灰柔调",
            accentColorArgb = NEGATIVE_ACCENT_ARGB,
            isGrainDefault = false,
            baseExposureEv = RicohNegativeGrade.BASE_EXPOSURE_EV, // +0.10 EV
            baseWbTemp = RicohNegativeGrade.BASE_WB_TEMP, // +6% (Ricoh A:6)
            baseWbTint = RicohNegativeGrade.BASE_WB_TINT, // 0%
            baseHighlights = RicohNegativeGrade.BASE_HIGHLIGHTS, // -15%
            baseSkinTone = RicohNegativeGrade.BASE_SKIN_TONE, // +8%
            baseGrainPercent = RicohNegativeGrade.BASE_GRAIN_PERCENT, // 11% (applied LAST)
            preflashExposure = 0.02f, // neutral develop base preflash
            preflashYFilterShift = 0f,
            preflashMFilterShift = 0f,
            couplersActive = true,
            couplersAmount = 0.30f, // neutral develop base couplers
            halationAmount = 0f, // halation OFF
            halationSpatialScale = 1.0f,
            halationStrengthPct = Triple(0f, 0f, 0f),
            filmGammaFactor = 1.0f,
            presetVersion = RicohNegativeGrade.PRESET_VERSION,
            baseVignette = RicohNegativeGrade.BASE_VIGNETTE, // -5% (editable/closable in Editor)
        ),
        // 4. Mono（Tri-X 400 + Multigrade IV RC）
        GrainFilmSelection(
            presetId = PRESET_ID_BW_TRIX_400,
            filmId = "kodak_tri_x_400",
            printId = SilverPrint.MULTIGRADE, // ilford_multigrade_iv_rc
            scanFilm = false,
            displayName = "Mono",
            shortLabel = "Mono",
            subtitleZh = "Tri-X 400 · Multigrade IV RC 粗颗粒银盐",
            accentColorArgb = 0xFFD4D4D8L,
            isGrainDefault = false,
            baseExposureEv = -0.50f,
            baseWbTemp = 0f,
            baseWbTint = 0f,
            baseHighlights = -15f,
            baseSkinTone = 0f,
            baseGrainPercent = 45f,
            preflashExposure = 0.05f,
            preflashYFilterShift = 0f,
            preflashMFilterShift = 0f,
            couplersActive = false,
            couplersAmount = 0f,
            halationAmount = 0.35f,
            halationSpatialScale = 1.0f,
            halationStrengthPct = Triple(8f, 2f, 0f),
            filmGammaFactor = 1.0f,
            paperGrade = SilverPrint.DEFAULT_GRADE,
        ),
    )

    /**
     * Retired quick presets preserved 100% in the registry so historical Sidecars (e.g. legacy
     * `night_800t` / "Tungsten" negatives) open, display, reset, re-develop, and export identically.
     */
    val LEGACY_QUICK_STOCKS: List<GrainFilmSelection> = listOf(
        // Legacy Tungsten（CineStill 800T + Portra Endura）
        GrainFilmSelection(
            presetId = PRESET_ID_NIGHT_800T,
            filmId = "cinestill_800t",
            printId = "kodak_portra_endura",
            scanFilm = false,
            displayName = "Tungsten",
            shortLabel = "Tungsten",
            subtitleZh = "CineStill 800T · Portra Endura 霓虹红晕",
            accentColorArgb = 0xFFE0665BL,
            isGrainDefault = false,
            baseExposureEv = 0.15f,
            baseWbTemp = -8f,
            baseWbTint = -5f,
            baseHighlights = -15f,
            baseSkinTone = 8f,
            baseGrainPercent = 40f,
            preflashExposure = 0.02f,
            preflashYFilterShift = 0f,
            preflashMFilterShift = 0f,
            couplersActive = true,
            couplersAmount = 1.0f,
            halationAmount = 0.20f,
            halationSpatialScale = 1.0f,
            halationStrengthPct = Triple(6f, 2f, 0.3f),
            filmGammaFactor = 1.0f,
        ),
    )

    val ALL_KNOWN_PRESETS: List<GrainFilmSelection> = CURATED_QUICK_STOCKS + LEGACY_QUICK_STOCKS

    fun findQuickPresetById(presetId: String?): GrainFilmSelection? =
        if (presetId.isNullOrBlank()) null
        else ALL_KNOWN_PRESETS.firstOrNull { it.presetId == presetId }

    /**
     * Maps persisted legacy Chinese quick-preset display names in older film-roll records
     * to the current minimalist English short names without altering any underlying presetId.
     */
    fun normalizeDisplayName(raw: String): String = when (raw.trim()) {
        "\u901a\u900f 400", "\u901a\u900f400" -> "Clear"
        "\u6674\u7a7a\u5c71\u91ce" -> "Alpine"
        "\u591c\u8272 800T", "\u591c\u8272800T" -> "Tungsten"
        "\u9ed1\u767d 400", "\u9ed1\u767d400" -> "Mono"
        else -> raw
    }

    private val GROUP_TITLES_ZH: Map<String, String> = mapOf(
        "color_negative" to "彩色负片",
        "color_reversal" to "彩色反转片 / 幻灯片",
        "black_and_white" to "黑白负片",
        "motion_picture_negative" to "电影负片",
        "print_paper" to "彩色相纸 (RA-4)",
        "print_film" to "电影印片",
        "silver_paper" to "黑白银盐相纸",
    )

    private val GROUP_TITLES_BY_EN: Map<String, String> = mapOf(
        "Color Negative (Still)" to "彩色负片",
        "Color Reversal / Slide" to "彩色反转片",
        "Black & White Negative" to "黑白负片",
        "Motion-Picture Negative" to "电影负片",
        "Motion-Picture Print Film" to "电影印片",
        "RGB Print Paper" to "彩色相纸 (RA-4)",
        "Black & White Paper" to "黑白银盐相纸",
    )

    private val STOCK_NOTES_ZH: Map<String, String> = mapOf(
        "kodak_portra_160" to "细腻低反差人像负片，肤色柔和自然",
        "kodak_portra_400" to "经典全能人像负片，温润通透宽容度极佳",
        "kodak_portra_800" to "高感彩色负片，暗光下保持自然肤色与层次",
        "kodak_portra_800_push1" to "迫冲一档 EI 1600，反差与颗粒更具张力",
        "kodak_portra_800_push2" to "迫冲两档 EI 3200，粗犷暗光胶片质感",
        "kodak_ektar_100" to "极细颗粒高饱和风光负片，红蓝鲜明",
        "kodak_gold_200" to "怀旧金黄暖调日常负片，阳光感十足",
        "kodak_ultramax_400" to "鲜明活泼的日常 400 负片，颗粒富有胶片味",
        "fujifilm_pro_400h" to "空气感柔美粉彩，淡雅青绿与通透肤色",
        "fujifilm_c200" to "清透微冷日常负片，绿色与肤色自然干净",
        "fujifilm_xtra_400" to "经典富士四层感色负片，混合光表现均衡",
        "cinestill_800t" to "去碳层钨丝灯夜景胶片，高光呈现迷人红晕",
        "kodak_tri_x_400" to "纪实黑白传奇，深邃暗部与经典硬朗颗粒",
        "ilford_hp5_plus_400" to "宽容度出众的街头黑白，灰阶细腻耐看",
        "kodak_tmax_100" to "极细平板颗粒黑白，细节锐利中间调顺滑",
        "fujifilm_neopan_acros_100_ii" to "富士极细颗粒黑白，高光干净影调通透",
        "kodak_ektachrome_100" to "现代 E-6 反转片，色彩干净微冷层次宽广",
        "fujifilm_provia_100f" to "基准级反转片，色彩精准自然颗粒极细",
        "fujifilm_velvia_100" to "高反差高饱和风光反转片，日落与山海利器",
        "kodak_kodachrome_64" to "传奇 K-14 反转片，浓郁典雅的复古暖调",
        "kodak_vision3_50d" to "最细腻的日光电影负片，影调扎实明快",
        "kodak_vision3_250d" to "全能日光电影负片，宽容度与细节兼顾",
        "kodak_vision3_200t" to "细腻钨丝灯电影负片，人造光氛围出色",
        "kodak_vision3_500t" to "经典电影暗光主力卷，宽容度高层次丰富",
        "kodak_verita_200d" to "浓郁电影感日光负片，肤色温暖富有戏剧感",
        "kodak_2383" to "好莱坞院线标准印片，暗部厚实高光克制",
        "kodak_2393" to "高对比院线印片，更深黑位与更强饱和度",
        "kodak_portra_endura" to "低反差人像相纸，肤色柔和过渡温润",
        "kodak_supra_endura" to "均衡反差相纸，兼顾准确肤色与明快色彩",
        "kodak_ultra_endura" to "高反差鲜艳相纸，黑位扎实冲击力强",
        "kodak_endura_premier" to "柯达经典末代 RA-4 相纸，灰阶细腻稳定",
        "kodak_ektacolor_edge" to "日常冲印店风格相纸，浓郁自然耐看",
        "fujifilm_crystal_archive_typeii" to "富士经典相纸，青绿润泽色彩鲜活",
        "ilford_multigrade_iv_rc" to "可变反差黑白银盐相纸，支持 00–5 级号滤镜",
    )

    fun groupTitleZh(groupIdOrEnTitle: String): String =
        GROUP_TITLES_ZH[groupIdOrEnTitle]
            ?: GROUP_TITLES_BY_EN[groupIdOrEnTitle]
            ?: groupIdOrEnTitle

    fun stockNoteZh(stockId: String, fallback: String = ""): String =
        STOCK_NOTES_ZH[stockId] ?: fallback

    /**
     * Resolve display name for an editor/photo [ParamsState], honouring live custom preset names
     * and gracefully falling back to the snapshotted name or base film stock when a custom preset
     * has been deleted.
     */
    fun displayNameForState(
        ctx: Context,
        state: ParamsState,
        customPresets: List<CustomPreset> = emptyList(),
    ): String {
        val cid = state.customPresetId
        if (cid.isNotEmpty()) {
            customPresets.firstOrNull { it.id == cid }?.let { return it.name }
            if (state.customPresetName.isNotBlank()) return state.customPresetName
            val baseName = shortDisplayName(
                ctx,
                state.filmProfile,
                state.printProfile,
                state.scanFilm,
                state.grainPresetId,
            )
            return "$baseName · 自定义"
        }
        return shortDisplayName(
            ctx,
            state.filmProfile,
            state.printProfile,
            state.scanFilm,
            state.grainPresetId,
        )
    }

    /** Short badge-friendly name for a stock/preset combination. */
    fun shortDisplayName(
        ctx: Context,
        filmId: String,
        printId: String,
        scanFilm: Boolean,
        presetId: String = "",
    ): String {
        if (isOriginalPresetId(presetId)) return ORIGINAL_DISPLAY_NAME
        findQuickPresetById(presetId)?.let { preset ->
            if (preset.filmId == filmId && preset.printId == printId && preset.scanFilm == scanFilm) {
                return preset.displayName
            }
        }
        CURATED_QUICK_STOCKS.firstOrNull {
            it.filmId == filmId && it.printId == printId && it.scanFilm == scanFilm
        }?.let { return it.displayName }

        val full = StockCatalog.displayName(ctx, filmId)
        return full
            .removePrefix("Kodak ")
            .removePrefix("Fujifilm ")
            .removePrefix("Ilford ")
            .removePrefix("CineStill ")
            .substringBefore(" (52")
    }

    /** Display name for export watermarks ("胶片说明文字" / CaptionKind.FILM_STOCK). */
    fun exportWatermarkStockName(
        ctx: Context,
        filmId: String,
        presetId: String = "",
    ): String = when {
        isOriginalPresetId(presetId) -> ORIGINAL_DISPLAY_NAME
        isNegativePresetId(presetId) -> NEGATIVE_DISPLAY_NAME
        else -> StockCatalog.displayName(ctx, filmId)
    }

    /** Optional default edge label for 35mm/120 film-strip borders when user left edgeLabel blank. */
    fun exportStripEdgeLabel(presetId: String = ""): String? =
        if (isNegativePresetId(presetId)) "${FilmBorderGeometry.EDGE_LABEL} NEGATIVE" else null

    /** Accent swatch color representing each stock's tonal character for compact chips. */
    fun accentArgbForStock(filmId: String, presetId: String = ""): Long = when {
        isOriginalPresetId(presetId) -> ORIGINAL_ACCENT_ARGB
        findQuickPresetById(presetId) != null -> findQuickPresetById(presetId)!!.accentColorArgb
        filmId == GrainDefaultLook.FILM_PROFILE_ID -> 0xFFE9AA4EL
        SilverPrint.isSilverFilm(filmId) -> 0xFFD4D4D8L
        filmId.startsWith("kodak_gold") || filmId.startsWith("kodak_kodachrome") -> 0xFFF2B63DL
        filmId.startsWith("kodak_ektar") || filmId.startsWith("fujifilm_velvia") -> 0xFFE87A3EL
        filmId.startsWith("cinestill") || filmId.endsWith("200t") || filmId.endsWith("500t") -> 0xFFE0665BL
        filmId.startsWith("fujifilm_") -> 0xFF77C9A8L
        filmId.startsWith("kodak_ektachrome") -> 0xFF8AB4F8L
        else -> 0xFFE0B472L
    }

    /**
     * Build a validated [GrainFilmSelection] for any (filmId, printId, scanFilm) combination,
     * automatically enforcing B&W silver-paper pairing so a B&W film never renders orange on
     * colour paper.
     */
    fun buildSelection(
        filmId: String,
        printId: String,
        scanFilm: Boolean = false,
        displayName: String? = null,
        availablePrints: Collection<String> = DEFAULT_AVAILABLE_PRINTS,
        previousFilmId: String = GrainDefaultLook.FILM_PROFILE_ID,
        lastColourPrint: String? = GrainDefaultLook.PRINT_PROFILE_ID,
        presetId: String? = null,
    ): GrainFilmSelection {
        findQuickPresetById(presetId)?.let { matched ->
            if (matched.filmId == filmId && matched.printId == printId && matched.scanFilm == scanFilm) {
                return matched
            }
        }
        val resolvedPrint = SilverPrint.printAfterFilmChange(
            oldFilm = previousFilmId,
            newFilm = filmId,
            print = printId,
            lastColourPrint = lastColourPrint,
            available = availablePrints,
        )
        val matchedQuick = CURATED_QUICK_STOCKS.firstOrNull {
            it.filmId == filmId && it.printId == resolvedPrint && it.scanFilm == scanFilm
        }
        if (matchedQuick != null && displayName == null) return matchedQuick

        val isBw = SilverPrint.isSilverFilm(filmId)
        val label = displayName ?: filmId.replace('_', ' ')
            .split(' ')
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase(Locale.ROOT) } }
        val customGrainPct = when {
            filmId == "kodak_tri_x_400" || filmId == "kodak_portra_800_push2" -> 45f
            filmId == "ilford_hp5_plus_400" || filmId == "kodak_portra_800_push1" -> 32f
            filmId == "kodak_ektar_100" || filmId == "kodak_vision3_50d" || filmId == "fujifilm_neopan_acros_100_ii" -> 8f
            else -> 15f
        }
        val customHalationAmt = when {
            filmId == "cinestill_800t" -> 0.20f
            isBw -> 0.35f
            else -> 0.70f
        }
        return GrainFilmSelection(
            presetId = "",
            filmId = filmId,
            printId = resolvedPrint,
            scanFilm = scanFilm,
            displayName = label,
            shortLabel = label.take(14),
            subtitleZh = stockNoteZh(filmId),
            accentColorArgb = accentArgbForStock(filmId),
            isGrainDefault = false,
            baseExposureEv = when {
                scanFilm -> 0.0f
                isBw -> 0.0f
                else -> 0.0f
            },
            baseWbTemp = 0f,
            baseWbTint = 0f,
            baseHighlights = 0f,
            baseSkinTone = if (isBw) 0f else 8f,
            baseGrainPercent = customGrainPct,
            preflashExposure = 0f,
            preflashYFilterShift = 0f,
            preflashMFilterShift = 0f,
            couplersActive = !isBw,
            couplersAmount = if (isBw) 0f else 1.0f,
            halationAmount = customHalationAmt,
            halationSpatialScale = 1.0f,
            halationStrengthPct = Triple(5f, 1.5f, 0f),
            filmGammaFactor = 1.0f,
        )
    }

    /**
     * Build a fresh unfiltered Original [ParamsState] ("原图": no film preset, grain 0%,
     * zero exposure/WB/tint/highlights/skin-tone/halation/couplers) recorded explicitly with
     * `baselineVersion = 1` and `grainPresetId = "original"` so Lightbox thumbnails,
     * background developing, and the Editor never overwrite it with "Clear".
     */
    fun createOriginalParamsState(
        aspectRatioId: String = GrainAspectRatio.DEFAULT_ID,
        aspectOrientationId: String = GrainAspectOrientation.DEFAULT_ID,
        sourceCameraMetadata: SourceCameraMetadata = SourceCameraMetadata.EMPTY,
        digitalZoomRatio: Float = 1.0f,
        rawSensorFullWidth: Int = 0,
        rawSensorFullHeight: Int = 0,
    ): ParamsState = ParamsState().apply {
        applyOriginalFields(this)
        aspectRatio = GrainAspectRatio.sanitize(aspectRatioId)
        aspectOrientation = GrainAspectOrientation.sanitize(aspectOrientationId)
        this.digitalZoomRatio = RawDigitalZoomCrop.sanitizeZoomRatio(digitalZoomRatio)
        this.rawSensorFullWidth = rawSensorFullWidth.coerceAtLeast(0)
        this.rawSensorFullHeight = rawSensorFullHeight.coerceAtLeast(0)
        if (!sourceCameraMetadata.isEmpty) {
            this.sourceCameraMetadata = sourceCameraMetadata
        }
    }

    /** Non-destructively reset [state] to unfiltered Original ("原图", grain 0%) keeping crop/meta. */
    fun applyOriginalToEditor(state: ParamsState) {
        applyOriginalFields(state)
    }

    private fun applyOriginalFields(state: ParamsState) {
        state.baselineVersion = maxOf(state.baselineVersion, GrainDefaultLook.BASELINE_VERSION)
        state.presetVersion = 0
        state.grainPresetId = PRESET_ID_ORIGINAL
        state.customPresetId = ""
        state.customPresetName = ""
        state.filmProfile = GrainDefaultLook.FILM_PROFILE_ID
        state.printProfile = GrainDefaultLook.PRINT_PROFILE_ID
        state.scanFilm = false
        state.autoExposure = false
        state.autoExposureMethod = "center_weighted"

        state.exposureCompensationEv = 0f
        state.creativeWbTemp = 0f
        state.creativeWbTint = 0f
        state.balanceToFilmStock = false
        state.skinTone = 0f
        state.contrast = 0f
        state.saturation = 0f
        state.vibrance = 0f
        state.gamutCompress = 0f
        state.vignette = 0f
        GrainDialModel.writeRawHighlights(state, 0f)

        state.baselineExposureEv = 0f
        state.baselineWbTemp = 0f
        state.baselineWbTint = 0f
        state.baselineHighlights = 0f
        state.baselineSkinTone = 0f
        state.autoNormExposureEv = 0f
        state.autoNormWbTemp = 0f
        state.autoNormWbTint = 0f

        state.preflashExposure = 0f
        state.preflashYFilterShift = 0f
        state.preflashMFilterShift = 0f
        state.printYFilterShift = 0f
        state.printMFilterShift = 0f
        state.printExposureCompensation = false
        state.paperGrade = SilverPrint.DEFAULT_GRADE
        state.filmGammaFactor = 1.0f
        state.sceneLatitudeActive = false

        // Grain strictly OFF (0%).
        GrainDialModel.writeGrainPercent(state, 0f)

        state.halationActive = false
        state.halScatterAmount = 0f
        state.halHalationAmount = 0f
        state.halHalationSpatialScale = 1.0f
        state.halHalationStrengthPct = Triple(0f, 0f, 0f)
        state.halNBounces = 2

        state.couplersActive = false
        state.couplersAmount = 0f
        state.couplersDiffusionSizeUm = 0f
        state.couplersDiffusionTailUm = 0f

        state.glareActive = false
        state.contrastMaskActive = false
        state.toneCurveActive = false
        state.toneCurveMaster = emptyList()
        state.scanUnsharpMask = 0f to 0f

        state.outputColorSpace = ColorSpace.SRGB
        state.savingCctfEncoding = true
        state.gpuEngine = true
        state.gpuExport = true
    }

    /**
     * Build a complete GPU-optimized Baseline v1 [ParamsState] for [selection] (used for both
     * 33^3 LUT baking and WYSIWYG camera capture / external import developing).
     */
    fun createParamsState(selection: GrainFilmSelection): ParamsState {
        if (selection.isOriginal) return createOriginalParamsState()
        selection.customPreset?.let { return CustomPresetRules.createParamsState(it) }
        if (selection.isGrainDefault) return GrainDefaultLook.createParamsState()
        val state = GrainDefaultLook.createParamsState()
        applySelectionFields(state, selection, preserveAutoNorm = false)
        return state
    }

    /**
     * Non-destructively apply one of the 4 quick presets (or a custom selection) onto an
     * existing editor [ParamsState]:
     *   - Updates Sidecar preset fields & absolute parameters without touching RAW/crop/masks.
     *   - Writes `baselineVersion = 1` and anchors the 5 bidirectional dial controls so all 5
     *     UI dials display 0 while the engine receives `autoNorm + presetAbsolute`.
     *   - Binds the unidirectional Grain slider directly to `preset.baseGrainPercent` (absolute)
     *     so the user can always drag it back to 0% to turn grain off.
     *   - On B&W presets, forces WB / Tint / Skin Tone to 0 (and UI disables them).
     */
    fun applyPresetToEditor(
        state: ParamsState,
        preset: GrainFilmSelection,
    ) {
        if (preset.isOriginal) {
            applyOriginalToEditor(state)
            return
        }
        applySelectionFields(state, preset, preserveAutoNorm = true)
    }

    private fun applySelectionFields(
        state: ParamsState,
        selection: GrainFilmSelection,
        preserveAutoNorm: Boolean,
    ) {
        val isBw = selection.isMonochrome
        val autoEv = if (preserveAutoNorm && state.baselineVersion >= 1) state.autoNormExposureEv else 0f
        val autoWbTemp = if (preserveAutoNorm && state.baselineVersion >= 1 && !isBw) state.autoNormWbTemp else 0f
        val autoWbTint = if (preserveAutoNorm && state.baselineVersion >= 1 && !isBw) state.autoNormWbTint else 0f
        val calibEv = if (preserveAutoNorm) state.lensCalibExposureEv else 0f
        val calibWbTemp = if (preserveAutoNorm && !isBw) state.lensCalibWbTemp else 0f
        val calibWbTint = if (preserveAutoNorm && !isBw) state.lensCalibWbTint else 0f

        state.baselineVersion = maxOf(state.baselineVersion, GrainDefaultLook.BASELINE_VERSION)
        state.presetVersion = selection.presetVersion
        state.grainPresetId = selection.presetId
        state.customPresetId = selection.customPresetId.orEmpty()
        state.customPresetName = if (selection.isCustomPreset) selection.displayName else ""
        state.filmProfile = selection.filmId
        state.printProfile = selection.printId
        state.scanFilm = selection.scanFilm
        state.paperGrade = selection.paperGrade
        state.vignette = selection.baseVignette
        if (!SilverPrint.isSilverPaper(selection.printId)) {
            state.lastColourPrint = null
        }

        // Preserve per-photo AutoNormalizer baseline across preset switches on the same negative.
        state.autoNormExposureEv = autoEv
        state.autoNormWbTemp = if (isBw) 0f else autoWbTemp
        state.autoNormWbTint = if (isBw) 0f else autoWbTint

        val anchorEv = (autoEv + selection.baseExposureEv + calibEv).coerceIn(-2.0f, 2.0f)
        val anchorWb = if (isBw) 0f else (autoWbTemp + selection.baseWbTemp + calibWbTemp).coerceIn(-100f, 100f)
        val anchorTint = if (isBw) 0f else (autoWbTint + selection.baseWbTint + calibWbTint).coerceIn(-100f, 100f)
        val anchorHighlights = selection.baseHighlights.coerceIn(-100f, 100f)
        val anchorSkin = if (isBw) 0f else selection.baseSkinTone.coerceIn(-100f, 100f)

        state.baselineExposureEv = anchorEv
        state.baselineWbTemp = anchorWb
        state.baselineWbTint = anchorTint
        state.baselineHighlights = anchorHighlights
        state.baselineSkinTone = anchorSkin

        // Engine actual params = anchor + 0 (UI single dials start at 0).
        state.exposureCompensationEv = anchorEv
        state.creativeWbTemp = anchorWb
        state.creativeWbTint = anchorTint
        state.skinTone = anchorSkin
        GrainDialModel.writeRawHighlights(state, anchorHighlights)

        // Independent unidirectional grain slider bound directly to preset's absolute percentage.
        GrainDialModel.writeGrainPercent(state, selection.baseGrainPercent)

        // Enlarger preflash & Y/M filters.
        state.preflashExposure = selection.preflashExposure
        state.preflashYFilterShift = selection.preflashYFilterShift
        state.preflashMFilterShift = selection.preflashMFilterShift
        state.printYFilterShift = 0f
        state.printMFilterShift = 0f
        state.printExposureCompensation = false

        // DIR couplers (pointwise only, diffusion = 0 for fast GPU/CPU parity).
        state.couplersActive = selection.couplersActive
        state.couplersAmount = selection.couplersAmount
        state.couplersDiffusionSizeUm = 0f
        state.couplersDiffusionTailUm = 0f

        // Spatial halation (effective in final developing pipeline; excluded from 33^3 LUT).
        state.halationActive = selection.halationAmount > 0f
        state.halScatterAmount = 0f
        state.halHalationAmount = selection.halationAmount
        state.halHalationSpatialScale = selection.halationSpatialScale
        state.halHalationStrengthPct = selection.halationStrengthPct
        state.halNBounces = 2

        state.filmGammaFactor = selection.filmGammaFactor
        state.sceneLatitudeActive = false
        state.glareActive = false
        state.scanUnsharpMask = 0f to 0f
        state.outputColorSpace = ColorSpace.SRGB
        state.savingCctfEncoding = true
        state.gpuEngine = true
        state.gpuExport = true
    }

    /**
     * Apply a standalone film switch onto an existing editor [ParamsState] without wiping the
     * user's manual exposure/highlights/grain tweaks; clears [ParamsState.grainPresetId] since
     * the stock no longer matches a curated preset, and zeroes colour controls on B&W stocks.
     */
    fun applyFilmChangeToEditor(
        ctx: Context,
        state: ParamsState,
        newFilmId: String,
        availablePrints: Collection<String>,
    ) {
        val oldFilm = state.filmProfile
        val wasOriginal = isOriginalLook(state)
        val wasNegative = isNegativeLook(state)
        if (!wasOriginal && !wasNegative && newFilmId == oldFilm) return
        val oldPrint = state.printProfile
        val newPrint = SilverPrint.printAfterFilmChange(
            oldFilm = oldFilm,
            newFilm = newFilmId,
            print = oldPrint,
            lastColourPrint = state.lastColourPrint,
            available = availablePrints,
        )
        state.lastColourPrint = SilverPrint.colourPrintToRemember(
            newFilm = newFilmId,
            oldPrint = oldPrint,
            newPrint = newPrint,
            remembered = state.lastColourPrint,
        )
        state.filmProfile = newFilmId
        if (newPrint != oldPrint) state.printProfile = newPrint
        state.scanFilm = StockCatalog.isReversalFilm(ctx, newFilmId)
        state.grainPresetId = ""
        state.customPresetId = ""
        state.customPresetName = ""
        state.presetVersion = 0
        state.vignette = 0f
        if (wasOriginal || wasNegative) {
            state.autoExposure = state.baselineVersion != CameraBaseRender.VERSION
            state.halationActive = true
            state.halHalationAmount = 0.70f
        }

        if (SilverPrint.isSilverFilm(newFilmId)) {
            state.creativeWbTemp = 0f
            state.creativeWbTint = 0f
            state.skinTone = 0f
            state.baselineWbTemp = 0f
            state.baselineWbTint = 0f
            state.baselineSkinTone = 0f
            state.couplersActive = false
        } else if (SilverPrint.isSilverFilm(oldFilm)) {
            state.couplersActive = true
            if (state.couplersAmount <= 0f) state.couplersAmount = 1.0f
        }
    }

    /** Apply a standalone print paper switch onto an existing editor [ParamsState]. */
    fun applyPrintChangeToEditor(
        state: ParamsState,
        newPrintId: String,
    ) {
        if (SilverPrint.isMismatched(state.filmProfile, newPrintId)) return
        val wasOriginal = isOriginalLook(state)
        val wasNegative = isNegativeLook(state)
        state.printProfile = newPrintId
        state.lastColourPrint = null
        state.grainPresetId = ""
        state.customPresetId = ""
        state.customPresetName = ""
        state.presetVersion = 0
        state.vignette = 0f
        if (state.scanFilm) state.scanFilm = false
        if (wasOriginal || wasNegative) {
            state.autoExposure = state.baselineVersion != CameraBaseRender.VERSION
            state.halationActive = true
            state.halHalationAmount = 0.70f
            if (!SilverPrint.isSilverFilm(state.filmProfile)) {
                state.couplersActive = true
                if (state.couplersAmount <= 0f) state.couplersAmount = 1.0f
            }
        }
    }

    private val DEFAULT_AVAILABLE_PRINTS: Set<String> = setOf(
        "kodak_portra_endura",
        "kodak_supra_endura",
        "kodak_ultra_endura",
        "kodak_endura_premier",
        "kodak_ektacolor_edge",
        "fujifilm_crystal_archive_typeii",
        "kodak_2383",
        "kodak_2393",
        SilverPrint.MULTIGRADE,
    )
}

/** Persists the camera's last selected film preset/stock across sessions. */
internal object GrainCameraFilmStore {
    private const val PREFS = "lumi_camera_film_prefs"
    private const val KEY_BASELINE_VERSION = "baseline_version"
    private const val KEY_PRESET_ID = "preset_id"
    private const val KEY_CUSTOM_PRESET_ID = "custom_preset_id"
    private const val KEY_FILM = "film_id"
    private const val KEY_PRINT = "print_id"
    private const val KEY_SCAN = "scan_film"

    fun load(
        context: Context,
        customPresets: List<CustomPreset> = context.applicationContext.appContainer.customPresets.presets.value,
    ): GrainFilmSelection {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedVersion = sp.getInt(KEY_BASELINE_VERSION, 0)
        // Migrate pre-v1 saved camera selection to the new Baseline Offset v1 default ("Clear").
        if (storedVersion < GrainDefaultLook.BASELINE_VERSION) {
            val def = GrainFilmLibrary.defaultSelection()
            save(context, def)
            return def
        }
        val customPresetId = sp.getString(KEY_CUSTOM_PRESET_ID, null)
        if (!customPresetId.isNullOrBlank()) {
            val matched = customPresets.firstOrNull { it.id == customPresetId }
            if (matched != null) {
                return CustomPresetRules.toFilmSelection(matched)
            }
            // Custom preset was deleted: safely fall back to its stored base built-in or default Clear.
            val fallbackBase = GrainFilmLibrary.findQuickPresetById(sp.getString(KEY_PRESET_ID, null))
                ?: GrainFilmLibrary.defaultSelection()
            save(context, fallbackBase)
            return fallbackBase
        }
        val presetId = sp.getString(KEY_PRESET_ID, null)
        GrainFilmLibrary.findQuickPresetById(presetId)?.let { return it }

        val filmId = sp.getString(KEY_FILM, null) ?: return GrainFilmLibrary.defaultSelection()
        val printId = sp.getString(KEY_PRINT, null) ?: GrainDefaultLook.PRINT_PROFILE_ID
        val scanFilm = sp.getBoolean(KEY_SCAN, false)
        val displayName = GrainFilmLibrary.shortDisplayName(context, filmId, printId, scanFilm)
        return GrainFilmLibrary.buildSelection(
            filmId = filmId,
            printId = printId,
            scanFilm = scanFilm,
            displayName = displayName,
        )
    }

    fun save(context: Context, selection: GrainFilmSelection) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BASELINE_VERSION, GrainDefaultLook.BASELINE_VERSION)
            .putString(KEY_PRESET_ID, selection.presetId)
            .putString(KEY_CUSTOM_PRESET_ID, selection.customPresetId.orEmpty())
            .putString(KEY_FILM, selection.filmId)
            .putString(KEY_PRINT, selection.printId)
            .putBoolean(KEY_SCAN, selection.scanFilm)
            .apply()
    }
}
