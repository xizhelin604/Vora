/*
 * Spektrafilm for Android — unified linear-motor haptic choreography. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Centralizes tactile feedback across Camera, Lightbox, and Single-Dial Editor with
 * tiered physical sensations tailored for X-axis linear resonant actuators (API 30+
 * VibrationEffect.Composition primitives with smooth fallback to EFFECT_TICK / EFFECT_CLICK
 * and bounded one-shots on older Android releases):
 *   - Dial tick scrub: ultra-crisp micro-tick (PRIMITIVE_LOW_TICK, debounced to prevent muddying)
 *   - Dial zero detent / reset: clean anchor notch (PRIMITIVE_TICK)
 *   - Focal length / aspect ratio switch: crisp mechanical detent (PRIMITIVE_TICK)
 *   - Shutter release: weighted mechanical leaf-shutter click with subtle rebound (PRIMITIVE_CLICK)
 *
 * Respects the global "Haptic feedback" toggle in [AppSettings.hapticsEnabled] (default ON).
 */
package com.spectrafilm.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicLong

internal enum class HapticTier {
    /** Single-dial tick scrubbing — micro-crisp PRIMITIVE_LOW_TICK (debounced). */
    DIAL_TICK,
    /** Single-dial zero detent or double-tap reset — slightly firmer notch. */
    DIAL_ZERO,
    /** Focal length / aspect ratio / mode switching — crisp PRIMITIVE_TICK. */
    DETENT_SWITCH,
    /** Camera shutter release — weighted mechanical PRIMITIVE_CLICK with subtle rebound. */
    SHUTTER_RELEASE,
    /** Lightbox multi-select entry & toggle — crisp light PRIMITIVE_LOW_TICK. */
    SELECTION_TICK,
    /** Lightbox drag-to-select boundary crossing — debounced PRIMITIVE_LOW_TICK. */
    DRAG_SELECT_TICK,
    /** Editor press-and-hold original comparison — light PRIMITIVE_LOW_TICK. */
    PEEK_ORIGINAL,
    /** Camera zoom ruler focal tick crossing — micro-crisp PRIMITIVE_LOW_TICK (debounced). */
    ZOOM_RULER_TICK,
    /** Pro-editor rail instrument axis-lock entry — ultra-light PRIMITIVE_LOW_TICK confirmation. */
    RAIL_ADJUST_LOCK,
}

internal object GrainHaptics {
    /** Minimum interval between rapid single-dial ticks so fast scrubs stay crisp and never blur. */
    internal const val DIAL_TICK_DEBOUNCE_MS = 28L
    /** Minimum interval between drag-to-select frame-boundary ticks to avoid muddying on fast drags. */
    internal const val DRAG_SELECT_TICK_DEBOUNCE_MS = 26L
    /** Minimum interval between zoom-ruler focal landmark ticks to preserve crisp feedback. */
    internal const val ZOOM_RULER_TICK_DEBOUNCE_MS = 22L
    /** Brief guard between discrete switch ticks to prevent accidental double-triggers. */
    private const val SWITCH_TICK_DEBOUNCE_MS = 18L

    private val lastDialTickMs = AtomicLong(0L)
    private val lastDragSelectTickMs = AtomicLong(0L)
    private val lastZoomTickMs = AtomicLong(0L)
    private val lastSwitchTickMs = AtomicLong(0L)

    @Volatile private var cachedVibrator: Vibrator? = null
    @Volatile private var vibratorResolved = false
    @Volatile private var supportsLowTick: Boolean? = null
    @Volatile private var supportsTick: Boolean? = null
    @Volatile private var supportsClick: Boolean? = null

    /** Single-dial刻度滑动：极轻脆微弱滴答感（PRIMITIVE_LOW_TICK，带防抖节流）。 */
    fun dialTick(context: Context) = perform(context, HapticTier.DIAL_TICK)

    /** 单拨盘经过 0 刻度或双击归零：清晰归位段落感。 */
    fun dialZeroDetent(context: Context) = perform(context, HapticTier.DIAL_ZERO)

    /** 焦段 / 画幅 / 预设切换：清脆短促档位段落感（PRIMITIVE_TICK）。 */
    fun detentTick(context: Context) = perform(context, HapticTier.DETENT_SWITCH)

    /** 快门释放：沉稳带回弹感的机械触发（PRIMITIVE_CLICK）。 */
    fun shutterClick(context: Context) = perform(context, HapticTier.SHUTTER_RELEASE)

    /** 观片台多选进入与勾选切换：清脆轻触觉反馈（PRIMITIVE_LOW_TICK）。 */
    fun selectionTick(context: Context) = perform(context, HapticTier.SELECTION_TICK)

    /** 观片台滑动连选跨底片刻度震动：轻短防抖 PRIMITIVE_LOW_TICK，避免快速滑动糊成一团。 */
    fun dragSelectTick(context: Context) = perform(context, HapticTier.DRAG_SELECT_TICK)

    /** 编辑页长按对比原图触发：轻触觉反馈（PRIMITIVE_LOW_TICK）。 */
    fun peekOriginalTick(context: Context) = perform(context, HapticTier.PEEK_ORIGINAL)

    /** 相机滑动变焦条经过物理焦段/经典人文焦段刻度：极轻触觉反馈（PRIMITIVE_LOW_TICK）。 */
    fun zoomTick(context: Context) = perform(context, HapticTier.ZOOM_RULER_TICK)

    /** 专业编辑页参数卡片控件通过方向角锁、正式进入调参态瞬间：极轻触觉确认（PRIMITIVE_LOW_TICK）。 */
    fun railAdjustLockTick(context: Context) = perform(context, HapticTier.RAIL_ADJUST_LOCK)

    /**
     * Pure debounce gate exposed for JVM unit testing: returns true and updates [lastTimestamp]
     * only when at least [minIntervalMs] has elapsed since the previous accepted event.
     */
    internal fun shouldAcceptDebounced(
        lastTimestamp: AtomicLong,
        nowMs: Long,
        minIntervalMs: Long,
    ): Boolean {
        while (true) {
            val prev = lastTimestamp.get()
            if (prev != 0L && nowMs - prev < minIntervalMs) return false
            if (lastTimestamp.compareAndSet(prev, nowMs)) return true
        }
    }

    fun perform(context: Context, tier: HapticTier) {
        val app = context.applicationContext
        if (!AppSettings.from(app).hapticsEnabled) return

        val now = SystemClock.elapsedRealtime()
        when (tier) {
            HapticTier.DIAL_TICK -> {
                if (!shouldAcceptDebounced(lastDialTickMs, now, DIAL_TICK_DEBOUNCE_MS)) return
            }
            HapticTier.DRAG_SELECT_TICK -> {
                if (!shouldAcceptDebounced(lastDragSelectTickMs, now, DRAG_SELECT_TICK_DEBOUNCE_MS)) return
            }
            HapticTier.ZOOM_RULER_TICK -> {
                if (!shouldAcceptDebounced(lastZoomTickMs, now, ZOOM_RULER_TICK_DEBOUNCE_MS)) return
            }
            HapticTier.DETENT_SWITCH -> {
                if (!shouldAcceptDebounced(lastSwitchTickMs, now, SWITCH_TICK_DEBOUNCE_MS)) return
            }
            HapticTier.DIAL_ZERO,
            HapticTier.SHUTTER_RELEASE,
            HapticTier.SELECTION_TICK,
            HapticTier.PEEK_ORIGINAL,
            HapticTier.RAIL_ADJUST_LOCK,
            -> Unit
        }

        val vibrator = resolveVibrator(app) ?: return
        if (!vibrator.hasVibrator()) return

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = buildEffect(vibrator, tier)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val attrs = VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH)
                        .build()
                    vibrator.vibrate(effect, attrs)
                } else {
                    vibrator.vibrate(effect)
                }
            } else {
                val legacyMs = when (tier) {
                    HapticTier.DIAL_TICK,
                    HapticTier.SELECTION_TICK,
                    HapticTier.DRAG_SELECT_TICK,
                    HapticTier.PEEK_ORIGINAL,
                    HapticTier.ZOOM_RULER_TICK,
                    HapticTier.RAIL_ADJUST_LOCK,
                    -> 7L
                    HapticTier.DIAL_ZERO -> 12L
                    HapticTier.DETENT_SWITCH -> 13L
                    HapticTier.SHUTTER_RELEASE -> 22L
                }
                @Suppress("DEPRECATION")
                vibrator.vibrate(legacyMs)
            }
        }
    }

    private fun resolveVibrator(app: Context): Vibrator? {
        if (vibratorResolved) return cachedVibrator
        synchronized(this) {
            if (vibratorResolved) return cachedVibrator
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                app.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            cachedVibrator = v
            if (v != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                supportsTick = runCatching {
                    v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)
                }.getOrDefault(false)
                supportsClick = runCatching {
                    v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
                }.getOrDefault(false)
                supportsLowTick = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching {
                        v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
                    }.getOrDefault(false)
                } else {
                    false
                }
            }
            vibratorResolved = true
            return v
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildEffect(vibrator: Vibrator, tier: HapticTier): VibrationEffect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            when (tier) {
                HapticTier.DIAL_TICK,
                HapticTier.SELECTION_TICK,
                HapticTier.DRAG_SELECT_TICK,
                HapticTier.PEEK_ORIGINAL,
                HapticTier.ZOOM_RULER_TICK,
                HapticTier.RAIL_ADJUST_LOCK,
                -> {
                    val scale = when (tier) {
                        HapticTier.SELECTION_TICK -> 0.62f
                        HapticTier.PEEK_ORIGINAL -> 0.58f
                        HapticTier.DRAG_SELECT_TICK -> 0.54f
                        HapticTier.RAIL_ADJUST_LOCK -> 0.48f
                        HapticTier.ZOOM_RULER_TICK -> 0.46f
                        else -> 0.52f
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsLowTick == true) {
                        return VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, scale)
                            .compose()
                    }
                    if (supportsTick == true) {
                        val tickScale = when (tier) {
                            HapticTier.SELECTION_TICK -> 0.42f
                            HapticTier.PEEK_ORIGINAL -> 0.38f
                            HapticTier.DRAG_SELECT_TICK -> 0.36f
                            HapticTier.RAIL_ADJUST_LOCK -> 0.32f
                            HapticTier.ZOOM_RULER_TICK -> 0.30f
                            else -> 0.34f
                        }
                        return VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, tickScale)
                            .compose()
                    }
                }
                HapticTier.DIAL_ZERO -> {
                    if (supportsTick == true) {
                        return VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.70f)
                            .compose()
                    }
                }
                HapticTier.DETENT_SWITCH -> {
                    if (supportsTick == true) {
                        return VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.78f)
                            .compose()
                    }
                }
                HapticTier.SHUTTER_RELEASE -> {
                    if (supportsClick == true) {
                        val comp = VibrationEffect.startComposition()
                            .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 1.0f)
                        // Subtle mechanical shutter rebound after the crisp leaf-shutter click.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsLowTick == true) {
                            comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.42f, 22)
                        } else if (supportsTick == true) {
                            comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f, 22)
                        }
                        return comp.compose()
                    }
                }
            }
        }

        // Smooth degradation on API 29+ (or devices whose HAL lacks primitives).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val predefined = when (tier) {
                HapticTier.DIAL_TICK,
                HapticTier.DIAL_ZERO,
                HapticTier.DETENT_SWITCH,
                HapticTier.SELECTION_TICK,
                HapticTier.DRAG_SELECT_TICK,
                HapticTier.PEEK_ORIGINAL,
                HapticTier.ZOOM_RULER_TICK,
                HapticTier.RAIL_ADJUST_LOCK,
                -> VibrationEffect.EFFECT_TICK
                HapticTier.SHUTTER_RELEASE ->
                    VibrationEffect.EFFECT_CLICK
            }
            return VibrationEffect.createPredefined(predefined)
        }

        // API 26..28 fallback with calibrated amplitude.
        val hasAmp = vibrator.hasAmplitudeControl()
        return when (tier) {
            HapticTier.DIAL_TICK,
            HapticTier.SELECTION_TICK,
            HapticTier.DRAG_SELECT_TICK,
            HapticTier.PEEK_ORIGINAL,
            HapticTier.ZOOM_RULER_TICK,
            HapticTier.RAIL_ADJUST_LOCK,
            ->
                VibrationEffect.createOneShot(8L, if (hasAmp) 65 else VibrationEffect.DEFAULT_AMPLITUDE)
            HapticTier.DIAL_ZERO ->
                VibrationEffect.createOneShot(12L, if (hasAmp) 115 else VibrationEffect.DEFAULT_AMPLITUDE)
            HapticTier.DETENT_SWITCH ->
                VibrationEffect.createOneShot(14L, if (hasAmp) 140 else VibrationEffect.DEFAULT_AMPLITUDE)
            HapticTier.SHUTTER_RELEASE ->
                VibrationEffect.createOneShot(22L, if (hasAmp) 220 else VibrationEffect.DEFAULT_AMPLITUDE)
        }
    }
}
