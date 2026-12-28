/*
 * Spektrafilm for Android — Grain darkroom single-dial parameter model. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure JVM-testable mapping between the 5 restrained Grain Single Dial controls
 * (Exposure, White Balance, Tint, Highlights, Skin Tone) + independent Grain slider
 * and the underlying non-destructive [ParamsState] / Sidecar recipe fields.
 *
 * Baseline Offset v1 contract:
 *   - For sidecars with `baselineVersion >= 1`, each of the 5 bidirectional dial parameters
 *     obeys `engineValue = baselineAnchor + uiDialValue`, so newly captured/imported photos
 *     and freshly switched presets display `0` on all 5 dials while applying absolute preset
 *     values in the engine.
 *   - Legacy v0 sidecars (`baselineVersion == 0`, field absent) have zero anchors so existing
 *     photos render byte-identically without any new offset.
 *   - Independent Grain slider is unidirectional [0%, 100%] absolute (never relative-stacked):
 *     applying or switching a preset binds the slider directly to that preset's absolute grain
 *     percentage so the user can always drag it back to 0% to disable grain.
 *   - On monochrome/B&W silver stocks, WB / Tint / Skin Tone are not applicable: locked at 0
 *     and disabled (greyed out) in the UI.
 */
package com.spectrafilm.app.editor

import com.spectrafilm.app.OperationalParamLimits
import com.spectrafilm.app.ParamsState
import com.spectrafilm.app.R
import com.spectrafilm.app.SilverPrint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class GrainDialParam(
    val labelRes: Int,
    val minValue: Float,
    val maxValue: Float,
    val step: Float,
    val defaultZero: Float = 0f,
    /** Number of full-range steps per major tick mark on the physical dial. */
    val majorTickEverySteps: Int = 5,
    /** Pixels of drag per discrete step on a standard ~400dp screen (scaled by density). */
    val dpPerStep: Float = 5.5f,
) {
    EXPOSURE(
        labelRes = R.string.grain_dial_exposure,
        minValue = -2.0f,
        maxValue = 2.0f,
        step = 0.05f,
        defaultZero = 0f,
        majorTickEverySteps = 4, // every 0.20 EV
        dpPerStep = 6.5f,
    ),
    WB_TEMP(
        labelRes = R.string.grain_dial_wb,
        minValue = -100f,
        maxValue = 100f,
        step = 1f,
        defaultZero = 0f,
        majorTickEverySteps = 5,
        dpPerStep = 4.2f,
    ),
    WB_TINT(
        labelRes = R.string.grain_dial_tint,
        minValue = -100f,
        maxValue = 100f,
        step = 1f,
        defaultZero = 0f,
        majorTickEverySteps = 5,
        dpPerStep = 4.2f,
    ),
    HIGHLIGHTS(
        labelRes = R.string.grain_dial_highlights,
        minValue = -100f,
        maxValue = 100f,
        step = 1f,
        defaultZero = 0f,
        majorTickEverySteps = 5,
        dpPerStep = 4.2f,
    ),
    SKIN_TONE(
        labelRes = R.string.grain_dial_skin,
        minValue = -100f,
        maxValue = 100f,
        step = 1f,
        defaultZero = 0f,
        majorTickEverySteps = 5,
        dpPerStep = 4.2f,
    ),
}

internal object GrainDialModel {
    private const val MAX_CONTRAST_MASK_HIGHLIGHTS = 2.4f
    private const val MAX_HIGHLIGHT_CURVE_SHIFT = 0.09f
    private const val GRAIN_MIN_AREA = 0.20f
    private const val GRAIN_SPAN_AREA = 1.60f

    /** Color-only parameters that are not applicable to monochrome silver films. */
    val COLOR_ONLY_PARAMS: Set<GrainDialParam> = setOf(
        GrainDialParam.WB_TEMP,
        GrainDialParam.WB_TINT,
        GrainDialParam.SKIN_TONE,
    )

    /** True when [param] is applicable to the currently selected film stock. */
    fun isParamEnabled(state: ParamsState, param: GrainDialParam): Boolean =
        !(SilverPrint.isSilverFilm(state.filmProfile) && param in COLOR_ONLY_PARAMS)

    /** Set of dial parameters that must be disabled & greyed out in the UI. */
    fun disabledParams(state: ParamsState): Set<GrainDialParam> =
        if (SilverPrint.isSilverFilm(state.filmProfile)) COLOR_ONLY_PARAMS else emptySet()

    /**
     * Baseline anchor for [param] under the sidecar's [ParamsState.baselineVersion].
     * Always 0 for legacy v0 sidecars so old renders remain untouched.
     */
    fun baselineAnchor(state: ParamsState, param: GrainDialParam): Float {
        if (state.baselineVersion <= 0) return 0f
        if (!isParamEnabled(state, param)) return 0f
        return when (param) {
            GrainDialParam.EXPOSURE -> state.baselineExposureEv
            GrainDialParam.WB_TEMP -> state.baselineWbTemp
            GrainDialParam.WB_TINT -> state.baselineWbTint
            GrainDialParam.HIGHLIGHTS -> state.baselineHighlights
            GrainDialParam.SKIN_TONE -> state.baselineSkinTone
        }
    }

    /** Read the UI single-dial user value (`engineValue - baselineAnchor`, 0 at preset default). */
    fun readValue(state: ParamsState, param: GrainDialParam): Float {
        if (!isParamEnabled(state, param)) return 0f
        val raw = readEngineValue(state, param) - baselineAnchor(state, param)
        val clamped = raw.coerceIn(param.minValue, param.maxValue)
        return if (abs(clamped) < param.step * 0.25f) 0f else clamped
    }

    /** Write the UI single-dial user value (`engineValue = baselineAnchor + snappedUiValue`). */
    fun writeValue(state: ParamsState, param: GrainDialParam, rawValue: Float) {
        if (!isParamEnabled(state, param)) return
        val snapped = snapValue(param, rawValue)
        val engineValue = baselineAnchor(state, param) + snapped
        writeEngineValue(state, param, engineValue)
    }

    fun resetValue(state: ParamsState, param: GrainDialParam) {
        writeValue(state, param, param.defaultZero)
    }

    fun isModified(state: ParamsState, param: GrainDialParam): Boolean {
        if (!isParamEnabled(state, param)) return false
        val v = readValue(state, param)
        val eps = if (param == GrainDialParam.EXPOSURE) 0.01f else 0.5f
        return abs(v - param.defaultZero) >= eps
    }

    fun snapValue(param: GrainDialParam, rawValue: Float): Float {
        val clamped = rawValue.coerceIn(param.minValue, param.maxValue)
        val steps = (clamped / param.step).roundToInt()
        val snapped = (steps * param.step).coerceIn(param.minValue, param.maxValue)
        return if (abs(snapped) < param.step * 0.25f) 0f else snapped
    }

    fun stepIndex(param: GrainDialParam, value: Float): Int =
        (value / param.step).roundToInt()

    fun formatValue(param: GrainDialParam, value: Float): String = when (param) {
        GrainDialParam.EXPOSURE -> {
            val v = if (abs(value) < 0.005f) 0f else value
            if (v == 0f) "0.00 EV" else String.format(Locale.US, "%+.2f EV", v)
        }
        else -> {
            val iv = value.roundToInt()
            if (iv == 0) "0" else String.format(Locale.US, "%+d", iv)
        }
    }

    // --- Direct engine absolute value read/write (shared by preset seeding & dial math) ---

    internal fun readEngineValue(state: ParamsState, param: GrainDialParam): Float = when (param) {
        GrainDialParam.EXPOSURE -> state.exposureCompensationEv
        GrainDialParam.WB_TEMP -> state.creativeWbTemp
        GrainDialParam.WB_TINT -> state.creativeWbTint
        GrainDialParam.HIGHLIGHTS -> readRawHighlights(state)
        GrainDialParam.SKIN_TONE -> state.skinTone
    }

    internal fun writeEngineValue(state: ParamsState, param: GrainDialParam, engineValue: Float) {
        when (param) {
            GrainDialParam.EXPOSURE -> {
                state.exposureCompensationEv = engineValue.coerceIn(-3.0f, 3.0f)
                // On print stocks, enlarger printExposureCompensation=true cancels camera EV
                // back to fixed mid-grey inside compute_midgray_exposure_factor. Disable it when
                // the user drives Exposure from the single dial so -2..+2 EV moves print brightness
                // directly and consistently across preview, thumbnail, and export.
                if (!state.scanFilm) {
                    state.printExposureCompensation = false
                }
            }
            GrainDialParam.WB_TEMP -> state.creativeWbTemp = engineValue.coerceIn(-100f, 100f)
            GrainDialParam.WB_TINT -> state.creativeWbTint = engineValue.coerceIn(-100f, 100f)
            GrainDialParam.HIGHLIGHTS -> writeRawHighlights(state, engineValue)
            GrainDialParam.SKIN_TONE -> state.skinTone = engineValue.coerceIn(-100f, 100f)
        }
    }

    // --- Highlights <-> ContrastMask (negative pull on print) / ToneCurve (lift or slide pull) ---

    internal fun readRawHighlights(state: ParamsState): Float {
        if (state.contrastMaskActive && state.contrastMaskHighlights > 0.005f) {
            return -((state.contrastMaskHighlights / MAX_CONTRAST_MASK_HIGHLIGHTS) * 100f)
                .coerceIn(0f, 100f)
        }
        if (state.toneCurveActive && isGrainHighlightCurve(state.toneCurveMaster)) {
            val shift = state.toneCurveMaster[3].second - 0.75f
            return ((shift / MAX_HIGHLIGHT_CURVE_SHIFT) * 100f).coerceIn(-100f, 100f)
        }
        return 0f
    }

    internal fun writeRawHighlights(state: ParamsState, value: Float) {
        val v = value.coerceIn(-100f, 100f)
        when {
            abs(v) < 0.5f -> {
                state.contrastMaskActive = false
                state.contrastMaskHighlights = 0f
                state.contrastMaskShadows = 0f
                if (isGrainHighlightCurve(state.toneCurveMaster)) {
                    state.toneCurveActive = false
                    state.toneCurveMaster = emptyList()
                }
            }
            v < 0f && !state.scanFilm -> {
                // Darkroom virtual contrast mask (Vulkan GPU-accelerated): smoothly recovers bright
                // print highlights without halos while keeping midtones and shadows untouched.
                val amount = ((-v) / 100f * MAX_CONTRAST_MASK_HIGHLIGHTS)
                    .coerceIn(OperationalParamLimits.CONTRAST_MASK_AMOUNT)
                state.contrastMaskActive = true
                state.contrastMaskHighlights = amount
                state.contrastMaskShadows = 0f
                state.contrastMaskCore = 0.25f
                state.contrastMaskScale = 0.03f
                if (isGrainHighlightCurve(state.toneCurveMaster)) {
                    state.toneCurveActive = false
                    state.toneCurveMaster = emptyList()
                }
            }
            else -> {
                // Smooth upper-shoulder highlight lift (or slide-mode highlight pull), keeping
                // shadows and midtones locked at 1:1.
                state.contrastMaskActive = false
                state.contrastMaskHighlights = 0f
                state.contrastMaskShadows = 0f
                val shift = (v / 100f) * MAX_HIGHLIGHT_CURVE_SHIFT
                val y75 = (0.75f + shift).coerceIn(0.62f, 0.88f)
                state.toneCurveActive = true
                state.toneCurveMaster = listOf(
                    0.0f to 0.0f,
                    0.25f to 0.25f,
                    0.50f to 0.50f,
                    0.75f to y75,
                    1.0f to 1.0f,
                )
            }
        }
    }

    private fun isGrainHighlightCurve(pts: List<Pair<Float, Float>>): Boolean {
        if (pts.size != 5) return false
        return abs(pts[0].first - 0.0f) < 1e-3f && abs(pts[0].second - 0.0f) < 1e-3f &&
            abs(pts[1].first - 0.25f) < 1e-3f && abs(pts[1].second - 0.25f) < 1e-3f &&
            abs(pts[2].first - 0.50f) < 1e-3f && abs(pts[2].second - 0.50f) < 1e-3f &&
            abs(pts[3].first - 0.75f) < 1e-3f &&
            abs(pts[4].first - 1.0f) < 1e-3f && abs(pts[4].second - 1.0f) < 1e-3f
    }

    // --- Independent Grain Strength [0, 100] <-> grainActive + grainParticleAreaUm2 (absolute) ---

    fun grainAreaForPercent(percent: Float): Float {
        val clamped = percent.coerceIn(0f, 100f).roundToInt().toFloat()
        val t = clamped / 100f
        return (GRAIN_MIN_AREA + GRAIN_SPAN_AREA * t * t)
            .coerceIn(OperationalParamLimits.GRAIN_PARTICLE_AREA_UM2)
    }

    fun readGrainPercent(state: ParamsState): Float {
        if (!state.grainActive) return 0f
        val norm = ((state.grainParticleAreaUm2 - GRAIN_MIN_AREA) / GRAIN_SPAN_AREA).coerceIn(0f, 1f)
        return (sqrt(norm) * 100f).coerceIn(1f, 100f)
    }

    fun writeGrainPercent(state: ParamsState, percent: Float) {
        val clamped = percent.coerceIn(0f, 100f).roundToInt().toFloat()
        if (clamped < 0.5f) {
            state.grainActive = false
        } else {
            state.grainActive = true
            state.grainParticleAreaUm2 = grainAreaForPercent(clamped)
        }
    }
}
