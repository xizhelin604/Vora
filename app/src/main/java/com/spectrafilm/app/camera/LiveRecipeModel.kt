/*
 * Vora (Spektrafilm for Android) — Live Recipe Editor domain model, 2D mood pad math,
 * generation-gated debounced 33^3 LUT baker, and all-Android safe haptics. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app.camera

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import com.spectrafilm.app.AppSettings
import com.spectrafilm.app.CubeLut
import com.spectrafilm.app.CustomPreset
import com.spectrafilm.app.CustomPresetLookParams
import com.spectrafilm.app.CustomPresetRules
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.SilverPrint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** The 6 real parameters exposed in the Live Recipe Editor. */
internal enum class LiveRecipeParam(
    val labelZh: String,
    val minValue: Float,
    val maxValue: Float,
    val step: Float,
    val isColorOnly: Boolean = false,
) {
    TEMP("色温", -100f, 100f, 1f, isColorOnly = true),
    CONTRAST("对比度", -100f, 100f, 1f),
    HIGHLIGHTS("高光", -100f, 100f, 1f),
    SHADOWS("阴影", -100f, 100f, 1f),
    SATURATION("饱和度", -100f, 100f, 1f, isColorOnly = true),
    GRAIN("颗粒", 0f, 100f, 1f);

    fun clamp(value: Float): Float = value.coerceIn(minValue, maxValue)

    fun snap(value: Float): Float {
        val clamped = clamp(value)
        val snapped = (clamped / step).roundToInt() * step
        return if (minValue < 0f && abs(snapped) < step * 0.5f) 0f else snapped.coerceIn(minValue, maxValue)
    }

    fun format(value: Float): String {
        val iv = value.roundToInt()
        return when {
            this == GRAIN -> "$iv%"
            iv == 0 -> "0"
            else -> String.format(Locale.US, "%+d", iv)
        }
    }
}

internal enum class LiveRecipeEditorMode {
    MOOD_PAD,
    FINE_TUNE,
}

/**
 * Lightweight pointwise shader uniforms applied directly over the active 33^3 LUT during live
 * dragging at 60 fps (zero per-frame heap allocations, zero CPU LUT baking while dragging).
 */
internal data class LiveRecipeUniforms(
    val active: Boolean = false,
    /** Normalized [-1, +1] warm/cool shift (mapped from tempDelta / 100). */
    val temp: Float = 0f,
    /** Normalized [-1, +1] S-curve contrast (mapped from contrastDelta / 100). */
    val contrast: Float = 0f,
    /** Normalized [-1, +1] upper-shoulder highlight shift (mapped from highlightsDelta / 100). */
    val highlights: Float = 0f,
    /** Normalized [-1, +1] lower-midtone shadow shift (mapped from shadowsDelta / 100). */
    val shadows: Float = 0f,
    /** Normalized [-1, +1] saturation scale (mapped from saturationDelta / 100). */
    val saturation: Float = 0f,
    /** True when the selected base film is monochrome (bypasses temp & saturation in shader). */
    val isMono: Boolean = false,
) {
    companion object {
        val NEUTRAL = LiveRecipeUniforms(active = false)
    }
}

/**
 * Pure, immutable state for an active Live Recipe Editor session.
 *
 * All 5 colour/tone values ([temp], [contrast], [highlights], [shadows], [saturation]) are stored
 * as real deltas relative to the selected base film preset, while [grain] is absolute [0..100].
 * Both the 2D Mood Pad and the 6-chip Fine Tune view read and write these exact same fields.
 */
internal data class LiveRecipeDraft(
    val baseFilmId: String,
    val temp: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val grain: Float = GrainFilmLibrary.defaultSelection().baseGrainPercent,
    val accentColorArgb: Long = GrainFilmLibrary.defaultSelection().accentColorArgb,
    /** Non-null when editing an existing user [CustomPreset] (enables Overwrite vs Save As). */
    val editingPresetId: String? = null,
    val editingPresetName: String? = null,
    /** Non-live fields preserved when editing an existing custom preset without changing base. */
    val preservedLook: CustomPresetLookParams? = null,
) {
    val baseSelection: GrainFilmSelection
        get() = GrainFilmLibrary.findQuickPresetById(baseFilmId) ?: GrainFilmLibrary.defaultSelection()

    val isMonoBase: Boolean
        get() = baseSelection.isMonochrome

    val isEditingExistingCustom: Boolean
        get() = !editingPresetId.isNullOrBlank()

    fun readParam(param: LiveRecipeParam): Float = when (param) {
        LiveRecipeParam.TEMP -> temp
        LiveRecipeParam.CONTRAST -> contrast
        LiveRecipeParam.HIGHLIGHTS -> highlights
        LiveRecipeParam.SHADOWS -> shadows
        LiveRecipeParam.SATURATION -> saturation
        LiveRecipeParam.GRAIN -> grain
    }

    fun withParam(param: LiveRecipeParam, rawValue: Float): LiveRecipeDraft {
        val snapped = param.snap(rawValue)
        return when (param) {
            LiveRecipeParam.TEMP -> copy(temp = snapped)
            LiveRecipeParam.CONTRAST -> copy(contrast = snapped)
            LiveRecipeParam.HIGHLIGHTS -> copy(highlights = snapped)
            LiveRecipeParam.SHADOWS -> copy(shadows = snapped)
            LiveRecipeParam.SATURATION -> copy(saturation = snapped)
            LiveRecipeParam.GRAIN -> copy(grain = snapped)
        }
    }

    fun isModified(param: LiveRecipeParam): Boolean = when (param) {
        LiveRecipeParam.GRAIN -> abs(grain - baseSelection.baseGrainPercent) >= 0.5f
        else -> abs(readParam(param)) >= 0.5f
    }

    fun resetToBase(): LiveRecipeDraft {
        val base = baseSelection
        return copy(
            temp = 0f,
            contrast = 0f,
            highlights = 0f,
            shadows = 0f,
            saturation = 0f,
            grain = base.baseGrainPercent,
        )
    }

    /**
     * Switch base film stock (`Clear / Alpine / Negative / Mono`) while keeping the recipe's
     * parameter structure intact (gracefully preserving values even when switching to Mono).
     */
    fun switchBaseFilm(newBaseFilmId: String): LiveRecipeDraft {
        val safeBaseId = CustomPresetRules.sanitizeBaseFilmId(newBaseFilmId)
        if (safeBaseId == baseFilmId) return this
        val oldBase = baseSelection
        val newBase = GrainFilmLibrary.findQuickPresetById(safeBaseId) ?: GrainFilmLibrary.defaultSelection()
        // If grain was still at the old base's default, follow the new base's default grain.
        val nextGrain = if (abs(grain - oldBase.baseGrainPercent) < 0.5f) {
            newBase.baseGrainPercent
        } else {
            grain
        }
        val nextAccent = if (accentColorArgb == oldBase.accentColorArgb) {
            newBase.accentColorArgb
        } else {
            accentColorArgb
        }
        return copy(
            baseFilmId = safeBaseId,
            grain = nextGrain,
            accentColorArgb = nextAccent,
            preservedLook = null,
        )
    }

    fun hasChangesRelativeTo(initial: LiveRecipeDraft): Boolean {
        return baseFilmId != initial.baseFilmId ||
            accentColorArgb != initial.accentColorArgb ||
            abs(temp - initial.temp) >= 0.5f ||
            abs(contrast - initial.contrast) >= 0.5f ||
            abs(highlights - initial.highlights) >= 0.5f ||
            abs(shadows - initial.shadows) >= 0.5f ||
            abs(saturation - initial.saturation) >= 0.5f ||
            abs(grain - initial.grain) >= 0.5f
    }

    fun hasAnyPointwiseDelta(): Boolean {
        val effectiveTemp = if (isMonoBase) 0f else temp
        val effectiveSat = if (isMonoBase) 0f else saturation
        return abs(effectiveTemp) >= 0.5f ||
            abs(contrast) >= 0.5f ||
            abs(highlights) >= 0.5f ||
            abs(shadows) >= 0.5f ||
            abs(effectiveSat) >= 0.5f
    }

    /** Build real-time GLES Fragment Shader uniforms relative to the base film's 33^3 LUT. */
    fun toShaderUniforms(peekingBase: Boolean = false): LiveRecipeUniforms {
        if (peekingBase || !hasAnyPointwiseDelta()) return LiveRecipeUniforms.NEUTRAL
        val mono = isMonoBase
        return LiveRecipeUniforms(
            active = true,
            temp = if (mono) 0f else (temp / 100f).coerceIn(-1f, 1f),
            contrast = (contrast / 100f).coerceIn(-1f, 1f),
            highlights = (highlights / 100f).coerceIn(-1f, 1f),
            shadows = (shadows / 100f).coerceIn(-1f, 1f),
            saturation = if (mono) 0f else (saturation / 100f).coerceIn(-1f, 1f),
            isMono = mono,
        )
    }

    /**
     * Materialize this draft into a portable [CustomPresetLookParams] ready for both 33^3 LUT
     * baking and atomic persistence via [CustomPresetRepository].
     */
    fun toLookParams(
        includeWbOffset: Boolean = true,
        includeExposureOffset: Boolean = false,
        cameraEvOffset: Float = 0f,
    ): CustomPresetLookParams {
        val base = baseSelection
        val isMono = base.isMonochrome
        val seed = preservedLook?.takeIf {
            it.filmProfile == base.filmId && it.printProfile == base.printId
        } ?: CustomPresetLookParams.fromParamsState(GrainFilmLibrary.createParamsState(base))

        val finalEv = if (includeExposureOffset) {
            (seed.exposureCompensationEv + cameraEvOffset).coerceIn(-3.0f, 3.0f)
        } else {
            seed.exposureCompensationEv
        }
        val finalWbTemp = when {
            isMono -> 0f
            includeWbOffset -> (base.baseWbTemp + temp).coerceIn(-100f, 100f)
            else -> base.baseWbTemp.coerceIn(-100f, 100f)
        }
        val finalWbTint = when {
            isMono -> 0f
            includeWbOffset -> seed.creativeWbTint.coerceIn(-100f, 100f)
            else -> base.baseWbTint.coerceIn(-100f, 100f)
        }
        val finalContrast = contrast.coerceIn(-100f, 100f)
        val finalHighlights = (base.baseHighlights + highlights).coerceIn(-100f, 100f)
        val finalShadows = shadows.coerceIn(-100f, 100f)
        val finalSat = if (isMono) 0f else saturation.coerceIn(-100f, 100f)
        val finalGrain = grain.coerceIn(0f, 100f)

        return seed.copy(
            filmProfile = base.filmId,
            printProfile = base.printId,
            scanFilm = base.scanFilm,
            paperGrade = base.paperGrade,
            presetVersion = base.presetVersion,
            exposureCompensationEv = finalEv,
            contrast = finalContrast,
            highlights = finalHighlights,
            shadows = finalShadows,
            creativeWbTemp = finalWbTemp,
            creativeWbTint = finalWbTint,
            saturation = finalSat,
            grainActive = finalGrain >= 0.5f,
            grainPercent = finalGrain,
        )
    }

    companion object {
        fun fromBuiltIn(selection: GrainFilmSelection): LiveRecipeDraft {
            val safeBaseId = CustomPresetRules.sanitizeBaseFilmId(
                when {
                    selection.presetId in CustomPresetRules.ALLOWED_BASE_FILM_IDS -> selection.presetId
                    SilverPrint.isSilverFilm(selection.filmId) -> GrainFilmLibrary.PRESET_ID_BW_TRIX_400
                    selection.filmId == "fujifilm_c200" -> GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200
                    else -> GrainFilmLibrary.PRESET_ID_AIRY_400
                },
            )
            val base = GrainFilmLibrary.findQuickPresetById(safeBaseId) ?: GrainFilmLibrary.defaultSelection()
            return LiveRecipeDraft(
                baseFilmId = safeBaseId,
                grain = base.baseGrainPercent,
                accentColorArgb = base.accentColorArgb,
            )
        }

        fun fromCustomPreset(preset: CustomPreset): LiveRecipeDraft {
            val safeBaseId = CustomPresetRules.sanitizeBaseFilmId(preset.baseFilmId)
            val base = GrainFilmLibrary.findQuickPresetById(safeBaseId) ?: GrainFilmLibrary.defaultSelection()
            val isMono = base.isMonochrome
            val look = preset.look
            return LiveRecipeDraft(
                baseFilmId = safeBaseId,
                temp = if (isMono) 0f else (look.creativeWbTemp - base.baseWbTemp).coerceIn(-100f, 100f),
                contrast = look.contrast.coerceIn(-100f, 100f),
                highlights = (look.highlights - base.baseHighlights).coerceIn(-100f, 100f),
                shadows = look.shadows.coerceIn(-100f, 100f),
                saturation = if (isMono) 0f else look.saturation.coerceIn(-100f, 100f),
                grain = look.grainPercent.coerceIn(0f, 100f),
                accentColorArgb = preset.accentColorArgb,
                editingPresetId = preset.id,
                editingPresetName = preset.name,
                preservedLook = look,
            )
        }
    }
}

/**
 * Pure, deterministic bidirectional math for the 2D Mood Pad (`氛围盘`).
 *
 * Coordinate convention:
 *   - `x ∈ [-1, +1]`: left = 冷 (-1), right = 暖 (+1) -> maps directly to `temp = x * TEMP_SCALE`.
 *   - `y ∈ [-1, +1]`: bottom = 厚重 (-1), top = 通透 (+1) -> deterministically couples:
 *       `contrast = -y * CONTRAST_SCALE` (up softens contrast, down boosts contrast)
 *       `shadows  = +y * SHADOWS_SCALE`  (up lifts shadows, down deepens shadows)
 *
 * Non-jumping bidirectional guarantee:
 *   - [projectToPad] computes the orthogonal least-squares projection `(x, y)` from any arbitrary
 *     `(temp, contrast, shadows)` WITHOUT altering a single underlying parameter.
 *   - [applyRelativeDrag] adds `(dx, dy)` deltas on top of the current `(temp, contrast, shadows)`
 *     so touching or dragging after manually decoupling Contrast & Shadows in Fine Tune NEVER
 *     causes a sudden brightness/contrast jump, and NEVER touches Highlights / Saturation / Grain.
 */
internal object LiveMoodPadMath {
    const val TEMP_SCALE = 100f
    const val CONTRAST_SCALE = 45f
    const val SHADOWS_SCALE = 65f
    private const val Y_NORM_SQ = CONTRAST_SCALE * CONTRAST_SCALE + SHADOWS_SCALE * SHADOWS_SCALE

    /** Center snap threshold in normalized pad coordinates for tactile zero-detent feedback. */
    const val ZERO_DETENT_RADIUS = 0.045f

    data class PadPoint(val x: Float, val y: Float)

    /** Forward mapping from normalized `(x, y)` onto `(temp, contrast, shadows)`. */
    fun mapPointToDraft(draft: LiveRecipeDraft, rawX: Float, rawY: Float): LiveRecipeDraft {
        val x = rawX.coerceIn(-1f, 1f)
        val y = rawY.coerceIn(-1f, 1f)
        val nextTemp = if (draft.isMonoBase) draft.temp else LiveRecipeParam.TEMP.snap(x * TEMP_SCALE)
        val nextContrast = LiveRecipeParam.CONTRAST.snap(-y * CONTRAST_SCALE)
        val nextShadows = LiveRecipeParam.SHADOWS.snap(y * SHADOWS_SCALE)
        return draft.copy(
            temp = nextTemp,
            contrast = nextContrast,
            shadows = nextShadows,
        )
    }

    /**
     * Exact inverse projection of the current real parameters onto normalized `(x, y)` in `[-1, 1]`.
     * Read-only: NEVER mutates any parameter in [draft].
     */
    fun projectToPad(draft: LiveRecipeDraft): PadPoint {
        val x = if (draft.isMonoBase) 0f else (draft.temp / TEMP_SCALE).coerceIn(-1f, 1f)
        val y = ((-CONTRAST_SCALE * draft.contrast + SHADOWS_SCALE * draft.shadows) / Y_NORM_SQ)
            .coerceIn(-1f, 1f)
        return PadPoint(x = x, y = y)
    }

    /**
     * Non-jumping relative drag takeover: shifts `(temp, contrast, shadows)` smoothly from
     * [anchorDraft] by normalized displacement `(dx, dy)` while leaving `highlights`, `saturation`,
     * and `grain` 100% untouched.
     */
    fun applyRelativeDrag(
        anchorDraft: LiveRecipeDraft,
        dx: Float,
        dy: Float,
    ): LiveRecipeDraft {
        if (abs(dx) < 1e-5f && abs(dy) < 1e-5f) return anchorDraft
        val nextTemp = if (anchorDraft.isMonoBase) {
            anchorDraft.temp
        } else {
            LiveRecipeParam.TEMP.snap(anchorDraft.temp + dx * TEMP_SCALE)
        }
        val nextContrast = LiveRecipeParam.CONTRAST.snap(anchorDraft.contrast - dy * CONTRAST_SCALE)
        val nextShadows = LiveRecipeParam.SHADOWS.snap(anchorDraft.shadows + dy * SHADOWS_SCALE)
        return anchorDraft.copy(
            temp = nextTemp,
            contrast = nextContrast,
            shadows = nextShadows,
        )
    }

    /** Returns true if a drag crossed the X=0 or Y=0 axis (triggers subtle zero-detent haptic). */
    fun crossedCenterAxis(prev: PadPoint, next: PadPoint): Boolean {
        val crossedX = (prev.x < 0f && next.x >= 0f) || (prev.x > 0f && next.x <= 0f) ||
            (abs(prev.x) >= ZERO_DETENT_RADIUS && abs(next.x) < ZERO_DETENT_RADIUS)
        val crossedY = (prev.y < 0f && next.y >= 0f) || (prev.y > 0f && next.y <= 0f) ||
            (abs(prev.y) >= ZERO_DETENT_RADIUS && abs(next.y) < ZERO_DETENT_RADIUS)
        return crossedX || crossedY
    }
}

/** Layout policy for the 6 Fine-Tune chips to prevent truncation/wrapping on narrow/large-font devices. */
internal object LiveRecipeChipLayoutPolicy {
    const val NARROW_SCREEN_DP = 360f
    const val LARGE_FONT_SCALE = 1.15f

    fun shouldScrollHorizontally(screenWidthDp: Float, fontScale: Float): Boolean =
        screenWidthDp <= NARROW_SCREEN_DP || fontScale >= LARGE_FONT_SCALE
}

/**
 * Tiered haptic strategy for Live Recipe Editor ticks (center zero crossing, mode/base switch).
 */
internal enum class LiveRecipeTickStrategy {
    /** API 30+ with hardware PRIMITIVE_LOW_TICK support. */
    PRIMITIVE_LOW_TICK,
    /** API 29+ (or API 30+ lacking PRIMITIVE_LOW_TICK): VibrationEffect.EFFECT_TICK. */
    PREDEFINED_EFFECT_TICK,
    /** Older Android / rotor motors / vibrator-less fallback: View CLOCK_TICK. */
    VIEW_CLOCK_TICK,
}

internal fun resolveLiveRecipeTickStrategy(
    sdkInt: Int,
    hasVibrator: Boolean,
    supportsLowTick: Boolean,
): LiveRecipeTickStrategy {
    if (sdkInt >= Build.VERSION_CODES.R && hasVibrator && supportsLowTick) {
        return LiveRecipeTickStrategy.PRIMITIVE_LOW_TICK
    }
    if (sdkInt >= Build.VERSION_CODES.Q && hasVibrator) {
        return LiveRecipeTickStrategy.PREDEFINED_EFFECT_TICK
    }
    return LiveRecipeTickStrategy.VIEW_CLOCK_TICK
}

/**
 * All-Android safe haptic helper for Live Recipe Editor:
 *   - Checks `Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(PRIMITIVE_LOW_TICK)`
 *   - Gracefully degrades to `EFFECT_TICK` / `HapticFeedbackConstants.CLOCK_TICK` on older devices
 *     or rotor-motor devices without ever throwing or silently failing.
 */
internal object LiveRecipeHaptics {
    private const val LOW_TICK_SCALE = 0.55f

    @Volatile private var cachedVibrator: Vibrator? = null
    @Volatile private var resolved = false
    @Volatile private var supportsLowTick = false

    fun tick(context: Context, view: View? = null) {
        val app = context.applicationContext
        if (!AppSettings.from(app).hapticsEnabled) return
        if (!isSystemHapticsOn(app)) return

        val vibrator = resolveVibrator(app)
        val hasVibrator = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)
        val strategy = resolveLiveRecipeTickStrategy(
            sdkInt = Build.VERSION.SDK_INT,
            hasVibrator = hasVibrator,
            supportsLowTick = supportsLowTick,
        )

        val ok = runCatching {
            when (strategy) {
                LiveRecipeTickStrategy.PRIMITIVE_LOW_TICK -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && vibrator != null) {
                        val effect = VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, LOW_TICK_SCALE)
                            .compose()
                        vibrate(vibrator, effect)
                        true
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && vibrator != null) {
                        vibrate(vibrator, VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                        true
                    } else {
                        false
                    }
                }
                LiveRecipeTickStrategy.PREDEFINED_EFFECT_TICK -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && vibrator != null) {
                        vibrate(vibrator, VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                        true
                    } else {
                        false
                    }
                }
                LiveRecipeTickStrategy.VIEW_CLOCK_TICK -> false
            }
        }.getOrDefault(false)

        if (!ok) {
            runCatching {
                val handled = view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) == true
                if (!handled && hasVibrator && vibrator != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrate(
                            vibrator,
                            VibrationEffect.createOneShot(8L, VibrationEffect.DEFAULT_AMPLITUDE),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(8L)
                    }
                }
            }
        }
    }

    private fun vibrate(vibrator: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_TOUCH)
                .build()
            vibrator.vibrate(effect, attrs)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(effect)
        }
    }

    private fun isSystemHapticsOn(app: Context): Boolean = runCatching {
        @Suppress("DEPRECATION")
        Settings.System.getInt(app.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
    }.getOrDefault(true)

    private fun resolveVibrator(app: Context): Vibrator? {
        if (resolved) return cachedVibrator
        synchronized(this) {
            if (resolved) return cachedVibrator
            val v = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    app.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            }.getOrNull()
            cachedVibrator = v
            if (v != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                supportsLowTick = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
                    } else {
                        false
                    }
                }.getOrDefault(false)
            }
            resolved = true
            return v
        }
    }
}

/**
 * Pure generation-gated handoff check shared by [CameraLutGlRenderer] and unit tests:
 * temporary Shader Uniforms may ONLY be zeroed in the exact frame where the GL thread's
 * currently uploaded 33^3 LUT generation is `>=` the active Uniform generation.
 */
internal fun shouldZeroLiveUniforms(
    activeLutGeneration: Long,
    activeUniformGeneration: Long,
): Boolean = activeLutGeneration >= activeUniformGeneration

/**
 * Snapshot emitted by [LiveRecipeBakeCoordinator] for the viewfinder renderer.
 */
internal data class LiveRecipeBakeState(
    val latestUniformGeneration: Long = 0L,
    val bakedGeneration: Long = 0L,
    val bakedLut: CubeLut? = null,
    val bakedBaseFilmId: String? = null,
    val isBaking: Boolean = false,
)

/**
 * Debounced (`180ms`) asynchronous 33^3 LUT baking coordinator for the Live Recipe Editor.
 *
 * Uses `StateFlow` + `debounce(180ms)` + `collectLatest` so:
 *   - Continuous dragging NEVER starts a CPU 33^3 bake;
 *   - Starting a new drag or switching base film immediately cancels any in-flight stale bake;
 *   - Exiting the editor or backgrounding (`onPause`) cancels everything cleanly;
 *   - Clicking "Save" can reuse the already-baked 33^3 LUT if `bakedGeneration == latestUniformGeneration`
 *     or perform/await the exact final bake once.
 */
@OptIn(FlowPreview::class)
internal class LiveRecipeBakeCoordinator(
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val baker: suspend (draft: LiveRecipeDraft) -> CubeLut?,
) {
    private data class BakeRequest(
        val generation: Long,
        val draft: LiveRecipeDraft,
    )

    private val requests = MutableStateFlow<BakeRequest?>(null)
    private val _state = MutableStateFlow(LiveRecipeBakeState())
    val state: StateFlow<LiveRecipeBakeState> = _state.asStateFlow()

    private var collectorJob: Job? = null
    private var nextGeneration: Long = 0L

    fun start() {
        if (collectorJob?.isActive == true) return
        collectorJob = scope.launch {
            requests
                .filterNotNull()
                .debounce(debounceMs)
                .collectLatest { req ->
                    _state.value = _state.value.copy(isBaking = true)
                    val baked = try {
                        baker(req.draft)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (_: Throwable) {
                        null
                    }
                    if (baked != null && req.generation >= _state.value.bakedGeneration) {
                        _state.value = _state.value.copy(
                            bakedGeneration = req.generation,
                            bakedLut = baked,
                            bakedBaseFilmId = req.draft.baseFilmId,
                            isBaking = false,
                        )
                    } else {
                        _state.value = _state.value.copy(isBaking = false)
                    }
                }
        }
    }

    /**
     * Record a new live edit. Increments `latestUniformGeneration` immediately so the GL shader
     * applies real-time uniforms at 60 fps while resetting the 180ms settle debounce timer.
     */
    fun notifyEdit(draft: LiveRecipeDraft, immediateBake: Boolean = false): Long {
        start()
        val gen = ++nextGeneration
        _state.value = _state.value.copy(latestUniformGeneration = gen)
        requests.value = BakeRequest(generation = gen, draft = draft)
        if (immediateBake) {
            // Trigger an immediate bake without waiting for debounce (e.g. initial open / reset).
            scope.launch {
                val baked = runCatching { baker(draft) }.getOrNull()
                if (baked != null && gen >= _state.value.bakedGeneration && gen == nextGeneration) {
                    _state.value = _state.value.copy(
                        bakedGeneration = gen,
                        bakedLut = baked,
                        bakedBaseFilmId = draft.baseFilmId,
                        isBaking = false,
                    )
                }
            }
        }
        return gen
    }

    /**
     * Reuse the latest already-baked 33^3 LUT if it matches the current generation; otherwise
     * bake it once synchronously-in-coroutine so Save persists an exact 33^3 LUT atomically.
     */
    suspend fun getOrBakeForSave(draft: LiveRecipeDraft): CubeLut? {
        val snap = _state.value
        if (snap.bakedLut != null &&
            snap.bakedGeneration == snap.latestUniformGeneration &&
            snap.bakedBaseFilmId == draft.baseFilmId
        ) {
            return snap.bakedLut
        }
        val baked = try {
            baker(draft)
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            null
        }
        if (baked != null) {
            val gen = _state.value.latestUniformGeneration
            _state.value = _state.value.copy(
                bakedGeneration = gen,
                bakedLut = baked,
                bakedBaseFilmId = draft.baseFilmId,
                isBaking = false,
            )
        }
        return baked
    }

    /** Immediately cancel all pending / in-flight baking (on exit or `onPause`). */
    fun cancelAndReset() {
        collectorJob?.cancel()
        collectorJob = null
        requests.value = null
        nextGeneration = 0L
        _state.value = LiveRecipeBakeState()
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 180L
    }
}
