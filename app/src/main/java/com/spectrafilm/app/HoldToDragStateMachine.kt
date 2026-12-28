/*
 * Vora (Spektrafilm for Android) — 160ms hold-to-drag gesture state machine. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure Kotlin (zero Android/Compose dependencies) so both Compose UI controls and plain JVM
 * unit tests execute the exact same arbitration state machine:
 *  - Tracks only the primary down pointerId (concurrent multi-touch never jumps values).
 *  - Scroll-stop guard: touches initiated while the outer horizontal rail / drawer is scrolling
 *    are ignored completely until release.
 *  - When requireHoldToDrag == true (horizontal / 2D / wave / stepped controls in ToolRail):
 *      * Moving beyond touchSlop before RAIL_HOLD_TO_DRAG_MS (160ms) immediately cancels hold
 *        and yields to the outer horizontal card strip without haptic or scroll-lock.
 *      * Holding still for RAIL_HOLD_TO_DRAG_MS (160ms) locks immediately (even before finger
 *        movement), records the current pointer coordinate as a zero-jump anchor, fires the
 *        activation haptic exactly once per gesture, and locks outer horizontal scrolling until
 *        pointer up/cancel.
 *      * Clean short taps (< 160ms and travel <= touchSlop) either fire an immediate discrete
 *        step tap (for stepped controls like IconSlider, with zero double-tap delay) or feed
 *        the double-tap reset detector (for continuous controls) without gesture conflict.
 *  - When requireHoldToDrag == false (secondary "All Settings" detail pages):
 *      * Direct drag past touchSlop activates immediately with zero hold wait, firing the
 *        activation haptic once and emitting relative deltas from the lock anchor.
 */
package com.spectrafilm.app

import kotlin.math.hypot

/** Hold duration required before horizontal / 2D rail card controls lock into drag mode. */
internal const val RAIL_HOLD_TO_DRAG_MS = 160L

/** Default maximum interval between two clean taps to trigger a double-tap reset. */
internal const val DEFAULT_DOUBLE_TAP_TIMEOUT_MS = 300L

/** Default maximum distance (in px) between two clean taps to count as a double-tap reset. */
internal const val DEFAULT_DOUBLE_TAP_SLOP_PX = 100f

internal enum class HoldToDragPhase {
    IDLE,
    /** Waiting for 160ms hold timer; moving past touchSlop yields to outer horizontal rail. */
    HOLDING,
    /** Direct-drag mode (requireHoldToDrag == false); waiting for touchSlop before locking. */
    DIRECT_PENDING,
    /** Actively locked in parameter adjustment until primary pointer up / cancel. */
    LOCKED,
    /** Yielded to outer horizontal scroll (moved past slop before 160ms, or parent scrolled). */
    YIELDED,
    /** Touch started while outer rail/drawer was scrolling; completely ignored until release. */
    BLOCKED_BY_SCROLL,
}

internal sealed interface HoldToDragAction {
    /** Nothing to emit for this event (do not consume). */
    data object None : HoldToDragAction

    /** Start the 160ms hold timer on the UI side. */
    data class StartHoldTimer(val delayMs: Long) : HoldToDragAction

    /** Cancel any pending 160ms hold timer and yield to outer horizontal scroll (do not consume). */
    data object YieldToOuterScroll : HoldToDragAction

    /**
     * Control has entered locked adjustment mode.
     * - Caller must consume pointer events, lock outer horizontal scroll (if in rail),
     *   show in-place active visual feedback, and fire [VoraHaptics.performAdjustActivated]
     *   if [triggerActivationHaptic] is true.
     * - Zero-jump guarantee: no parameter delta is applied on the lock transition itself;
     *   subsequent moves are relative to `(anchorX, anchorY)`.
     */
    data class LockActivated(
        val anchorX: Float,
        val anchorY: Float,
        val triggerActivationHaptic: Boolean,
    ) : HoldToDragAction

    /**
     * Control is locked; caller must consume the event and apply the relative step delta
     * `(stepDx, stepDy)` without triggering activation haptic again.
     */
    data class AdjustDelta(
        val stepDx: Float,
        val stepDy: Float,
    ) : HoldToDragAction

    /**
     * Clean short tap (< 160ms and within touchSlop) on a discrete stepped control (e.g. IconSlider).
     * Fires immediately without double-tap delay; caller switches to the tapped stop and fires
     * activation haptic if [triggerHaptic] is true.
     */
    data class DiscreteTap(
        val x: Float,
        val y: Float,
        val triggerHaptic: Boolean,
    ) : HoldToDragAction

    /**
     * Second clean tap within double-tap timeout/slop on a continuous control.
     * Caller resets parameter to default without conflicting with the 160ms hold timer.
     */
    data object DoubleTapReset : HoldToDragAction

    /**
     * Primary pointer lifted or cancelled. If [wasLocked] is true, caller must unlock outer
     * horizontal scroll, restore idle visual state, and finish the edit history step.
     */
    data class Release(
        val wasLocked: Boolean,
        val cancelled: Boolean,
    ) : HoldToDragAction
}

/**
 * Pure Kotlin gesture state machine for horizontal / 2D / wave / stepped controls.
 *
 * Designed to be retained across pointer gestures within a single composable instance so it can
 * cleanly coordinate double-tap reset across consecutive taps without requiring a competing
 * `detectTapGestures` modifier.
 */
internal class HoldToDragStateMachine(
    private val requireHoldToDrag: Boolean,
    private val touchSlopPx: Float,
    private val holdTimeoutMs: Long = RAIL_HOLD_TO_DRAG_MS,
    private val discreteTapEnabled: Boolean = false,
    private val doubleTapTimeoutMs: Long = DEFAULT_DOUBLE_TAP_TIMEOUT_MS,
    private val doubleTapSlopPx: Float = DEFAULT_DOUBLE_TAP_SLOP_PX,
) {
    var phase: HoldToDragPhase = HoldToDragPhase.IDLE
        private set

    /** The sole pointer tracked for the active gesture; secondary fingers are ignored. */
    var activePointerId: Long? = null
        private set

    /** True while outer horizontal scrolling must be disabled (`userScrollEnabled = !isAdjustLocked`). */
    val isAdjustLocked: Boolean
        get() = phase == HoldToDragPhase.LOCKED

    /** True if the activation haptic has already been fired during the current down..up gesture. */
    var activationHapticFired: Boolean = false
        private set

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downTimeMs: Long = 0L

    // Double-tap tracking across consecutive clean short taps (continuous controls only).
    private var lastCleanTapTimeMs: Long = Long.MIN_VALUE
    private var lastCleanTapX: Float = 0f
    private var lastCleanTapY: Float = 0f

    /**
     * Handles a pointer-down event. Only the first finger (when [activePointerId] is null)
     * starts a gesture; concurrent secondary fingers are ignored to prevent value jumps.
     */
    fun onDown(
        pointerId: Long,
        x: Float,
        y: Float,
        nowMs: Long,
        isParentScrolling: Boolean,
    ): HoldToDragAction {
        if (activePointerId != null) {
            // Concurrent secondary finger: ignore completely.
            return HoldToDragAction.None
        }
        activePointerId = pointerId
        downX = x
        downY = y
        lastX = x
        lastY = y
        downTimeMs = nowMs
        activationHapticFired = false

        if (isParentScrolling) {
            phase = HoldToDragPhase.BLOCKED_BY_SCROLL
            clearPendingTap()
            return HoldToDragAction.None
        }

        return if (requireHoldToDrag) {
            phase = HoldToDragPhase.HOLDING
            HoldToDragAction.StartHoldTimer(holdTimeoutMs)
        } else {
            phase = HoldToDragPhase.DIRECT_PENDING
            HoldToDragAction.None
        }
    }

    /**
     * Called when the [holdTimeoutMs] timer elapses while the primary finger is still down.
     * Immediately locks adjustment even if the finger has not moved, using the current pointer
     * coordinate as the zero-jump anchor, and fires activation haptic exactly once.
     */
    fun onHoldTimeout(
        nowMs: Long,
        isParentScrolling: Boolean = false,
    ): HoldToDragAction {
        if (phase != HoldToDragPhase.HOLDING || activePointerId == null) {
            return HoldToDragAction.None
        }
        if (isParentScrolling) {
            phase = HoldToDragPhase.YIELDED
            clearPendingTap()
            return HoldToDragAction.YieldToOuterScroll
        }
        if (nowMs - downTimeMs < holdTimeoutMs) {
            return HoldToDragAction.None
        }
        return enterLockedState()
    }

    /**
     * Handles a pointer-move event. Secondary pointers (`pointerId != activePointerId`) are
     * strictly ignored.
     */
    fun onMove(
        pointerId: Long,
        x: Float,
        y: Float,
        nowMs: Long,
        isParentScrolling: Boolean = false,
        eventConsumed: Boolean = false,
    ): HoldToDragAction {
        if (pointerId != activePointerId) {
            return HoldToDragAction.None
        }

        return when (phase) {
            HoldToDragPhase.IDLE,
            HoldToDragPhase.YIELDED,
            HoldToDragPhase.BLOCKED_BY_SCROLL -> {
                lastX = x
                lastY = y
                HoldToDragAction.None
            }

            HoldToDragPhase.HOLDING -> {
                if (isParentScrolling || eventConsumed) {
                    phase = HoldToDragPhase.YIELDED
                    clearPendingTap()
                    lastX = x
                    lastY = y
                    return HoldToDragAction.YieldToOuterScroll
                }
                val travel = distance(x - downX, y - downY)
                if (travel > touchSlopPx) {
                    // Moved past touchSlop before 160ms elapsed: yield to outer horizontal rail.
                    phase = HoldToDragPhase.YIELDED
                    clearPendingTap()
                    lastX = x
                    lastY = y
                    return HoldToDragAction.YieldToOuterScroll
                }
                lastX = x
                lastY = y
                // Fallback lock if move arrives at/after holdTimeoutMs before timer callback fired.
                if (nowMs - downTimeMs >= holdTimeoutMs) {
                    enterLockedState()
                } else {
                    HoldToDragAction.None
                }
            }

            HoldToDragPhase.DIRECT_PENDING -> {
                if (isParentScrolling || eventConsumed) {
                    phase = HoldToDragPhase.YIELDED
                    clearPendingTap()
                    lastX = x
                    lastY = y
                    return HoldToDragAction.YieldToOuterScroll
                }
                val travel = distance(x - downX, y - downY)
                lastX = x
                lastY = y
                if (travel > touchSlopPx) {
                    enterLockedState()
                } else {
                    HoldToDragAction.None
                }
            }

            HoldToDragPhase.LOCKED -> {
                val stepDx = x - lastX
                val stepDy = y - lastY
                lastX = x
                lastY = y
                if (stepDx == 0f && stepDy == 0f) {
                    HoldToDragAction.None
                } else {
                    HoldToDragAction.AdjustDelta(stepDx = stepDx, stepDy = stepDy)
                }
            }
        }
    }

    /**
     * Handles primary pointer release. Secondary pointers are ignored.
     *
     * @param isTapAllowed False when a scroll/fling-stop guard forbids tap actions.
     * @param isDoubleTapAllowed False during scroll-stop double-tap cooldown.
     */
    fun onUp(
        pointerId: Long,
        x: Float,
        y: Float,
        nowMs: Long,
        isTapAllowed: Boolean = true,
        isDoubleTapAllowed: Boolean = true,
    ): HoldToDragAction {
        if (pointerId != activePointerId) {
            return HoldToDragAction.None
        }

        val prevPhase = phase
        val elapsedMs = nowMs - downTimeMs
        val totalTravel = distance(x - downX, y - downY)

        activePointerId = null
        phase = HoldToDragPhase.IDLE

        if (prevPhase == HoldToDragPhase.LOCKED) {
            clearPendingTap()
            return HoldToDragAction.Release(wasLocked = true, cancelled = false)
        }

        val isCleanShortTap = (prevPhase == HoldToDragPhase.HOLDING || prevPhase == HoldToDragPhase.DIRECT_PENDING) &&
            isTapAllowed &&
            totalTravel <= touchSlopPx &&
            (!requireHoldToDrag || elapsedMs < holdTimeoutMs)

        if (isCleanShortTap) {
            if (discreteTapEnabled) {
                clearPendingTap()
                val fireHaptic = !activationHapticFired
                activationHapticFired = true
                return HoldToDragAction.DiscreteTap(x = x, y = y, triggerHaptic = fireHaptic)
            }

            val prevTapTime = lastCleanTapTimeMs
            val isSecondTap = isDoubleTapAllowed &&
                prevTapTime != Long.MIN_VALUE &&
                (nowMs - prevTapTime) in 0L..doubleTapTimeoutMs &&
                distance(x - lastCleanTapX, y - lastCleanTapY) <= doubleTapSlopPx

            if (isSecondTap) {
                clearPendingTap()
                return HoldToDragAction.DoubleTapReset
            } else {
                lastCleanTapTimeMs = nowMs
                lastCleanTapX = x
                lastCleanTapY = y
            }
        } else if (prevPhase == HoldToDragPhase.YIELDED || prevPhase == HoldToDragPhase.BLOCKED_BY_SCROLL) {
            clearPendingTap()
        }

        return HoldToDragAction.Release(wasLocked = false, cancelled = false)
    }

    /**
     * Handles gesture cancellation (e.g. system interruption, composable disposal).
     * Always unlocks outer scrolling if previously locked.
     */
    fun onCancel(pointerId: Long? = activePointerId): HoldToDragAction {
        if (pointerId != null && pointerId != activePointerId) {
            return HoldToDragAction.None
        }
        val wasLocked = phase == HoldToDragPhase.LOCKED
        activePointerId = null
        phase = HoldToDragPhase.IDLE
        clearPendingTap()
        return HoldToDragAction.Release(wasLocked = wasLocked, cancelled = true)
    }

    private fun enterLockedState(): HoldToDragAction.LockActivated {
        phase = HoldToDragPhase.LOCKED
        clearPendingTap()
        val fireHaptic = !activationHapticFired
        activationHapticFired = true
        // Zero-jump anchor: current (lastX, lastY) becomes the origin for relative deltas.
        return HoldToDragAction.LockActivated(
            anchorX = lastX,
            anchorY = lastY,
            triggerActivationHaptic = fireHaptic,
        )
    }

    private fun clearPendingTap() {
        lastCleanTapTimeMs = Long.MIN_VALUE
    }

    private fun distance(dx: Float, dy: Float): Float = hypot(dx.toDouble(), dy.toDouble()).toFloat()
}
