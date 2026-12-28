/*
 * Vora (Spektrafilm for Android) — unified adjustment-activation haptic feedback. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Ensures every linear-motor and rotor-motor Android device delivers a crisp, unmistakable
 * single tactile confirmation the instant a parameter control activates (160ms hold-lock on
 * horizontal/2D rail cards, discrete tap on stepped rail sliders, or vertical axis-lock entry
 * on vertical faders/knobs), while gracefully degrading without ever throwing.
 */
package com.spectrafilm.app

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Tiered haptic strategy selected for [VoraHaptics.performAdjustActivated], exposed as a pure
 * enum so JVM unit tests can verify compatibility degradation across all Android API levels.
 */
internal enum class AdjustActivatedHapticStrategy {
    /** API 30+ with hardware PRIMITIVE_CLICK support (crisp linear-actuator click at 0.80 scale). */
    PRIMITIVE_CLICK,
    /** API 29+ (or API 30+ devices lacking PRIMITIVE_CLICK): system predefined EFFECT_CLICK. */
    PREDEFINED_EFFECT_CLICK,
    /** API 26..28 with vibrator available: calibrated 18ms default-amplitude one-shot. */
    ONE_SHOT_18MS,
    /** API < 26 or restricted/vibrator-less devices: View haptic feedback fallback. */
    VIEW_FALLBACK,
}

/**
 * Pure API-level & capability resolver for [VoraHaptics.performAdjustActivated].
 */
internal fun resolveAdjustActivatedHapticStrategy(
    sdkInt: Int,
    hasVibrator: Boolean,
    supportsPrimitiveClick: Boolean,
): AdjustActivatedHapticStrategy {
    if (!hasVibrator) return AdjustActivatedHapticStrategy.VIEW_FALLBACK
    if (sdkInt >= Build.VERSION_CODES.R && supportsPrimitiveClick) {
        return AdjustActivatedHapticStrategy.PRIMITIVE_CLICK
    }
    if (sdkInt >= Build.VERSION_CODES.Q) {
        return AdjustActivatedHapticStrategy.PREDEFINED_EFFECT_CLICK
    }
    if (sdkInt >= Build.VERSION_CODES.O) {
        return AdjustActivatedHapticStrategy.ONE_SHOT_18MS
    }
    return AdjustActivatedHapticStrategy.VIEW_FALLBACK
}

internal object VoraHaptics {
    /** Crisp PRIMITIVE_CLICK intensity (within 0.75f..0.85f) — clear and snappy, never muddy. */
    internal const val ADJUST_ACTIVATED_PRIMITIVE_SCALE = 0.80f
    /** Fallback one-shot duration on API 26..28 devices without predefined effects. */
    internal const val ADJUST_ACTIVATED_ONESHOT_MS = 18L

    @Volatile private var cachedVibrator: Vibrator? = null
    @Volatile private var vibratorResolved = false
    @Volatile private var supportsPrimitiveClick = false

    /**
     * Triggers one crisp tactile confirmation that a parameter control has entered active
     * adjustment mode (or switched a discrete stepped option). Respects both
     * [AppSettings.hapticsEnabled] and the system touch-feedback setting, and never throws
     * on hardware/permission differences.
     */
    fun performAdjustActivated(context: Context, view: View? = null) {
        val app = context.applicationContext
        if (!AppSettings.from(app).hapticsEnabled) return
        if (!isSystemHapticFeedbackEnabled(app)) return

        val vibrator = resolveVibrator(app)
        val hasVibrator = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)
        val strategy = resolveAdjustActivatedHapticStrategy(
            sdkInt = Build.VERSION.SDK_INT,
            hasVibrator = hasVibrator,
            supportsPrimitiveClick = supportsPrimitiveClick,
        )

        val vibrated = runCatching {
            when (strategy) {
                AdjustActivatedHapticStrategy.PRIMITIVE_CLICK -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && vibrator != null) {
                        val effect = VibrationEffect.startComposition()
                            .addPrimitive(
                                VibrationEffect.Composition.PRIMITIVE_CLICK,
                                ADJUST_ACTIVATED_PRIMITIVE_SCALE,
                            )
                            .compose()
                        vibrateEffect(vibrator, effect)
                        true
                    } else {
                        false
                    }
                }
                AdjustActivatedHapticStrategy.PREDEFINED_EFFECT_CLICK -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && vibrator != null) {
                        vibrateEffect(vibrator, VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
                        true
                    } else {
                        false
                    }
                }
                AdjustActivatedHapticStrategy.ONE_SHOT_18MS -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && vibrator != null) {
                        vibrateEffect(
                            vibrator,
                            VibrationEffect.createOneShot(
                                ADJUST_ACTIVATED_ONESHOT_MS,
                                VibrationEffect.DEFAULT_AMPLITUDE,
                            ),
                        )
                        true
                    } else {
                        false
                    }
                }
                AdjustActivatedHapticStrategy.VIEW_FALLBACK -> false
            }
        }.getOrDefault(false)

        if (!vibrated) {
            performViewFallback(view)
        }
    }

    private fun vibrateEffect(vibrator: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_TOUCH)
                .build()
            vibrator.vibrate(effect, attrs)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(effect)
        }
    }

    private fun isSystemHapticFeedbackEnabled(app: Context): Boolean =
        runCatching {
            @Suppress("DEPRECATION")
            Settings.System.getInt(
                app.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1,
            ) != 0
        }.getOrDefault(true)

    private fun performViewFallback(view: View?) {
        if (view == null) return
        runCatching {
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                HapticFeedbackConstants.CONTEXT_CLICK
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
            if (!view.performHapticFeedback(constant)) {
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    private fun resolveVibrator(app: Context): Vibrator? {
        if (vibratorResolved) return cachedVibrator
        synchronized(this) {
            if (vibratorResolved) return cachedVibrator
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
                supportsPrimitiveClick = runCatching {
                    v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK)
                }.getOrDefault(false)
            }
            vibratorResolved = true
            return v
        }
    }
}
