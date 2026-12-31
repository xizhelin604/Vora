/*
 * Spektrafilm for Android — Baseline Offset v1 default film look & 3D LUT cache. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Defines the Baseline Offset v1 factory working point ("Clear", Kodak Portra 400 +
 * Kodak Portra Endura, lightened airy-natural baseline) and maintains a disk-cached
 * 33^3 sRGB-shaped 3D LUT baked directly from SpektraEngine (with film/paper/preflash/Y/M/
 * couplers/exposure + matching Oklab skin-tone pass folded into each lattice point) so the
 * Camera2 GLES viewfinder matches final developed prints at 60 fps.
 */
package com.spectrafilm.app

import android.content.Context
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.SpektraEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal object GrainDefaultLook {
    /** Version written to every newly captured/imported photo's Sidecar (`params.baselineVersion`). */
    const val BASELINE_VERSION = 1
    const val DEFAULT_PRESET_ID = "airy_400"
    const val LOOK_DISPLAY_NAME = "Clear"
    const val FILM_PROFILE_ID = "kodak_portra_400"
    const val PRINT_PROFILE_ID = "kodak_portra_endura"
    /** Legacy v1 print paper replaced by Portra Endura in the lightened "Clear" refresh. */
    const val LEGACY_V1_PRINT_PROFILE_ID = "kodak_supra_endura"

    // Baseline Offset v1 absolute preset values (5 bidirectional single-dial controls):
    const val BASE_EXPOSURE_EV = 0.30f
    const val BASE_WB_TEMP = 0f
    const val BASE_WB_TINT = 4f
    const val BASE_HIGHLIGHTS = 0f
    const val BASE_SKIN_TONE = 10f

    // Independent unidirectional grain slider absolute value (15% -> fine grain, ~0.236 um^2).
    const val BASE_GRAIN_PERCENT = 15f
    val BASE_GRAIN_AREA_UM2: Float = GrainDialModel.grainAreaForPercent(BASE_GRAIN_PERCENT)

    // Enlarger preflash & warm cream highlight roll-off filters.
    const val BASE_PREFLASH_EXPOSURE = 0.02f
    const val BASE_PREFLASH_Y_SHIFT = 14f
    const val BASE_PREFLASH_M_SHIFT = 22f

    // Halation: Portra 400 profile carries antihalation="strong" -> engine built-in
    // (0.015 R, 0.005 G, 0.0 B); halationAmount=1.0 + spatialScale=0.7 matches target directly.
    const val BASE_HALATION_AMOUNT = 1.0f
    const val BASE_HALATION_SPATIAL_SCALE = 0.7f
    val BASE_HALATION_STRENGTH_PCT: Triple<Float, Float, Float> = Triple(1.5f, 0.5f, 0f)

    // DIR couplers pointwise amount.
    const val BASE_COUPLERS_AMOUNT = 0.30f
    const val BASE_FILM_GAMMA = 1.0f

    /** Build a fresh [ParamsState] seeded with Baseline Offset v1 ("Clear"). */
    fun createParamsState(): ParamsState = ParamsState().apply {
        applyDefaults(this)
    }

    /** Apply Baseline Offset v1 defaults onto [state] (preserving GPU acceleration enabled). */
    fun applyDefaults(state: ParamsState) {
        state.baselineVersion = BASELINE_VERSION
        state.presetVersion = 0
        state.grainPresetId = DEFAULT_PRESET_ID
        state.vignette = 0f
        state.filmProfile = FILM_PROFILE_ID
        state.printProfile = PRINT_PROFILE_ID
        state.scanFilm = false
        state.autoExposure = true
        state.autoExposureMethod = "center_weighted"

        state.exposureCompensationEv = BASE_EXPOSURE_EV
        state.creativeWbTemp = BASE_WB_TEMP
        state.creativeWbTint = BASE_WB_TINT
        state.skinTone = BASE_SKIN_TONE
        GrainDialModel.writeRawHighlights(state, BASE_HIGHLIGHTS)

        // Anchor the 5 bidirectional dial controls at the preset's absolute values so UI shows 0.
        state.baselineExposureEv = BASE_EXPOSURE_EV
        state.baselineWbTemp = BASE_WB_TEMP
        state.baselineWbTint = BASE_WB_TINT
        state.baselineHighlights = BASE_HIGHLIGHTS
        state.baselineSkinTone = BASE_SKIN_TONE
        state.autoNormExposureEv = 0f
        state.autoNormWbTemp = 0f
        state.autoNormWbTint = 0f

        // Enlarger preflash + warm cream highlight roll-off filters.
        state.preflashExposure = BASE_PREFLASH_EXPOSURE
        state.preflashYFilterShift = BASE_PREFLASH_Y_SHIFT
        state.preflashMFilterShift = BASE_PREFLASH_M_SHIFT
        state.printYFilterShift = 0f
        state.printMFilterShift = 0f
        state.printExposureCompensation = false
        state.paperGrade = SilverPrint.DEFAULT_GRADE

        state.filmGammaFactor = BASE_FILM_GAMMA

        // Keep sceneLatitudeActive OFF by default so filming::expose stays 100% on the Vulkan GPU.
        state.sceneLatitudeActive = false

        // Independent unidirectional grain slider bound directly to 15% absolute value.
        GrainDialModel.writeGrainPercent(state, BASE_GRAIN_PERCENT)

        // Weak, restrained halation: spatial scale 0.7; skip 4 micro-scatter blurs and use 2
        // normalized bounces for ~3.5x faster Vulkan halation.
        state.halationActive = true
        state.halScatterAmount = 0f
        state.halHalationAmount = BASE_HALATION_AMOUNT
        state.halHalationSpatialScale = BASE_HALATION_SPATIAL_SCALE
        state.halHalationStrengthPct = BASE_HALATION_STRENGTH_PCT
        state.halNBounces = 2

        // Pointwise 3x3 DIR dye-coupler chemistry at couplersAmount = 0.30 (skip expensive 2D blur).
        state.couplersActive = true
        state.couplersAmount = BASE_COUPLERS_AMOUNT
        state.couplersDiffusionSizeUm = 0f
        state.couplersDiffusionTailUm = 0f

        // Keep scan() on the single-pass fused Vulkan GPU scan_spectral kernel.
        state.glareActive = false
        state.scanUnsharpMask = 0f to 0f

        state.outputColorSpace = ColorSpace.SRGB
        state.savingCctfEncoding = true
        state.gpuEngine = true
        state.gpuExport = true
    }

    /**
     * In-place refresh for recent v1 Sidecars captured with the initial "Clear" working
     * point (`baselineVersion == 1`, `grainPresetId == "airy_400"`, legacy paper
     * `kodak_supra_endura`). Updates only the 5 tuned parameters (paper, exposure target,
     * WB temp, highlights, couplers amount) while preserving per-photo AutoNormalizer offsets,
     * any user single-dial deltas, and all other fields untouched.
     *
     * Legacy v0 sidecars (`baselineVersion == 0`), the other 3 quick presets, custom film/paper
     * pairings, and already-refreshed v1 "Clear" sidecars are strictly untouched.
     */
    fun upgradeLegacyAiry400V1IfNeeded(state: ParamsState): Boolean {
        if (state.baselineVersion != BASELINE_VERSION) return false
        if (state.grainPresetId != DEFAULT_PRESET_ID) return false
        if (state.filmProfile != FILM_PROFILE_ID) return false
        if (state.printProfile != LEGACY_V1_PRINT_PROFILE_ID) return false

        val uiEvDelta = state.exposureCompensationEv - state.baselineExposureEv
        val uiWbDelta = state.creativeWbTemp - state.baselineWbTemp
        val uiHighlightsDelta = GrainDialModel.readRawHighlights(state) - state.baselineHighlights

        val newBaseEv = (state.autoNormExposureEv + BASE_EXPOSURE_EV).coerceIn(-2.0f, 2.0f)
        val newBaseWb = (state.autoNormWbTemp + BASE_WB_TEMP).coerceIn(-100f, 100f)
        val newBaseHl = BASE_HIGHLIGHTS.coerceIn(-100f, 100f)

        state.printProfile = PRINT_PROFILE_ID
        state.printExposureCompensation = false
        state.baselineExposureEv = newBaseEv
        state.exposureCompensationEv = (newBaseEv + uiEvDelta).coerceIn(-3.0f, 3.0f)
        state.baselineWbTemp = newBaseWb
        state.creativeWbTemp = (newBaseWb + uiWbDelta).coerceIn(-100f, 100f)
        state.baselineHighlights = newBaseHl
        GrainDialModel.writeRawHighlights(state, (newBaseHl + uiHighlightsDelta).coerceIn(-100f, 100f))
        state.couplersAmount = BASE_COUPLERS_AMOUNT
        return true
    }

    /**
     * Ensures Baseline Offset v1 curated-preset sidecars have enlarger auto-compensation disabled
     * so `BASE_EXPOSURE_EV` (+0.30 EV on Clear) and the single-dial Exposure control (-2..+2 EV)
     * actually brighten/darken the print instead of being cancelled back to mid-grey by
     * `compute_midgray_exposure_factor`. Legacy v0 sidecars and custom Pro-mode recipes
     * (`grainPresetId == ""`) remain strictly untouched.
     */
    fun upgradeV1PrintCompensationIfNeeded(state: ParamsState): Boolean {
        if (state.baselineVersion < BASELINE_VERSION) return false
        if (state.grainPresetId.isBlank() || GrainFilmLibrary.isOriginalPresetId(state.grainPresetId) || state.scanFilm) return false
        if (!state.printExposureCompensation) return false
        state.printExposureCompensation = false
        return true
    }
}

/**
 * Process-scoped cache for the camera viewfinder's 33^3 sRGB-shaped 3D LUTs across all
 * film + print stock & preset combinations.
 *
 * Cache keys hash the preset ID + every pointwise colour/tone parameter (film, paper,
 * scanFilm, paperGrade, exposure, WB, tint, preflash + Y/M filters, couplers, gamma,
 * skinTone, baselineVersion). Spatial effects (grain, halation, contrastMask) are excluded
 * by design and run in the final developing pipeline.
 *
 * First access for any preset bakes asynchronously via [SpektraEngine.bakeCubeLut] (~150 ms
 * on Dimensity 9300) and persists to `filesDir/luts/<cacheKey>_33.cube`; subsequent switches
 * hit an in-memory LRU cache (<1 ms hot swap) or disk cache (<10 ms) with zero flicker.
 */
internal object GrainLutCache {
    private const val LUT_SIZE = 33
    private const val MAX_MEMORY_ENTRIES = 16

    private val mutex = Mutex()
    private val memoryLock = Any()
    private val memoryCache = object : LinkedHashMap<String, CubeLut>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CubeLut>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }

    /** Instant non-blocking memory lookup for millisecond-level hot switching in CameraScreen. */
    fun peekCachedLut(selection: GrainFilmSelection): CubeLut? {
        selection.customPreset?.let {
            return CustomPresetLutCache.peekMemoryLut(it, CustomPresetLutDomain.VIEWFINDER_SRGB)
        }
        return synchronized(memoryLock) {
            memoryCache[selection.lutCacheKey]
        }
    }

    suspend fun getOrBakeDefaultLut(context: Context): CubeLut? =
        getOrBakeLut(context, GrainFilmLibrary.defaultSelection())

    /** Pre-bake all 4 quick presets in the background so camera preset switches are instant. */
    suspend fun prewarmQuickPresets(context: Context) {
        for (preset in GrainFilmLibrary.CURATED_QUICK_STOCKS) {
            getOrBakeLut(context, preset)
        }
    }

    suspend fun getOrBakeLut(
        context: Context,
        selection: GrainFilmSelection,
    ): CubeLut? {
        selection.customPreset?.let { custom ->
            return CustomPresetLutCache.getOrBakeViewfinderLut(context, custom)
        }
        return withContext(Dispatchers.IO) {
        val key = selection.lutCacheKey
        synchronized(memoryLock) { memoryCache[key] }?.let { return@withContext it }

        mutex.withLock {
            synchronized(memoryLock) { memoryCache[key] }?.let { return@withLock it }
            val app = context.applicationContext
            val file = File(File(app.filesDir, "luts"), "${key}_${LUT_SIZE}_vf2.cube")

            // 1. Try disk cache first (<10 ms).
            if (file.isFile) {
                val parsed = runCatching { CubeLut.parse(file.readText(Charsets.UTF_8)) }.getOrNull()
                if (parsed != null && parsed.size == LUT_SIZE) {
                    synchronized(memoryLock) { memoryCache[key] = parsed }
                    Diag.i("GrainLutCache hit disk ${file.name}")
                    return@withLock parsed
                }
            }

            // 2. Bake fresh:
            //    - Ricoh Negative Film: Camera2 preview is already ISP-developed sRGB, so bake ONLY
            //      the pointwise Digital Grade Stage (Stages 1–4, inverted from shader's ProPhoto
            //      shaper domain) and strictly skip neutral film develop + Vignette + Grain + Halation.
            //    - All film/paper presets: bake via SpektraEngine + Oklab skin tone as before.
            val t0 = System.nanoTime()
            val baked = runCatching {
                val lut = if (selection.isRicohNegative) {
                    RicohNegativeGrade.bakeViewfinderCubeLut(
                        config = RicohNegativeGradeConfig(
                            presetVersion = selection.presetVersion.coerceAtLeast(RicohNegativeGrade.PRESET_VERSION),
                            exposureEv = selection.baseExposureEv,
                            wbTemp = selection.baseWbTemp,
                            wbTint = selection.baseWbTint,
                            highlights = selection.baseHighlights,
                            shadows = RicohNegativeGrade.BASE_SHADOWS,
                            saturation = RicohNegativeGrade.BASE_SATURATION,
                            vibrance = RicohNegativeGrade.BASE_VIBRANCE,
                            skinTone = selection.baseSkinTone,
                            vignette = 0f,
                            grainPercent = 0f,
                        ),
                        size = LUT_SIZE,
                    )
                } else {
                    val engine = EngineHolder.get(app)
                    val state = GrainFilmLibrary.createParamsState(selection)
                    val result = engine.bakeCubeLut(
                        params = state.toParams(skipGrainHalation = true),
                        size = LUT_SIZE,
                        shaper = SpektraEngine.SHAPER_SRGB,
                    )
                    val parsedLut = CubeLut.parse(result.text) ?: error("failed to parse baked LUT")
                    foldHighlightShoulder(parsedLut, selection.baseHighlights)
                    bakeSkinToneIntoLut(parsedLut, state.skinTone)
                    parsedLut
                }
                persistCube(file, lut, selection.displayName)
                lut
            }.onFailure {
                Diag.w("GrainLutCache bake failed ($key): ${it.message}")
            }.getOrNull()

            if (baked != null) {
                synchronized(memoryLock) { memoryCache[key] = baked }
                Diag.i("GrainLutCache baked $key ${LUT_SIZE}^3 in ${(System.nanoTime() - t0) / 1_000_000L}ms")
            }
            baked
        }
    }
    }

    // Film/paper only. Negative already includes its shoulder in the digital grade.
    internal fun foldHighlightShoulder(lut: CubeLut, highlights: Float) {
        if (highlights >= 0f) return
        val rgb = lut.rgb
        for (i in rgb.indices step 3) {
            val y = 0.2126f * rgb[i] + 0.7152f * rgb[i + 1] + 0.0722f * rgb[i + 2]
            if (y <= 0.55f) continue
            val gain = MonoPointwiseGrade.applyMonochromeHighlightShoulder(y, highlights) / y
            for (j in i..i + 2) rgb[j] *= gain
        }
    }

    private fun bakeSkinToneIntoLut(lut: CubeLut, skinTone: Float) {
        if (!SkinToneGrade.isActive(skinTone)) return
        val rgb = FloatArray(3)
        val arr = lut.rgb
        var i = 0
        while (i < arr.size) {
            rgb[0] = OutputCctf.decode(ColorSpace.SRGB, arr[i], true)
            rgb[1] = OutputCctf.decode(ColorSpace.SRGB, arr[i + 1], true)
            rgb[2] = OutputCctf.decode(ColorSpace.SRGB, arr[i + 2], true)
            SkinToneGrade.applyLinearRgb(rgb, skinTone)
            arr[i] = OutputCctf.encode(ColorSpace.SRGB, rgb[0], true)
            arr[i + 1] = OutputCctf.encode(ColorSpace.SRGB, rgb[1], true)
            arr[i + 2] = OutputCctf.encode(ColorSpace.SRGB, rgb[2], true)
            i += 3
        }
    }

    private fun persistCube(file: File, lut: CubeLut, title: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val sb = StringBuilder(lut.rgb.size * 10 + 128)
            sb.append("# ").append(title).append(" sRGB-shaped 3D LUT (baked by SpektraEngine)\n")
            sb.append("LUT_3D_SIZE ").append(lut.size).append('\n')
            val arr = lut.rgb
            var i = 0
            while (i < arr.size) {
                sb.append(arr[i]).append(' ')
                    .append(arr[i + 1]).append(' ')
                    .append(arr[i + 2]).append('\n')
                i += 3
            }
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

/**
 * Deterministic render-configuration hash binding Lightbox thumbnails to the active
 * preset parameters, `baselineVersion`, non-destructive Sidecar recipe, and manual rotation.
 * Any preset baseline update or per-photo edit yields a new hash so stale thumbnails
 * invalidate and re-render automatically.
 */
internal object GrainThumbConfigHash {
    fun compute(state: ParamsState, rotationDegrees: Int = 0): String {
        val normRot = ((rotationDegrees % 360) + 360) % 360
        val payload = "bv=${GrainDefaultLook.BASELINE_VERSION}|rot=$normRot|${Presets.encode(state)}"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            sb.append(String.format(java.util.Locale.US, "%02x", digest[i]))
        }
        return sb.toString()
    }
}
