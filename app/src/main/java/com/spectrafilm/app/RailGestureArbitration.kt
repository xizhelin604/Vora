/*
 * Spektrafilm for Android — Edit tool-rail gesture axis disambiguation & scroll-stop guard. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure gesture arbitration rules shared by every draggable instrument inside the horizontal
 * ToolRail card strip (vertical faders, arc gauges, rotary knobs, pills, 2D pads, wave/bar/grid
 * meters, and stepped sliders):
 *  1. Tap-to-seek is strictly forbidden: PointerEventType.Press never mutates a parameter value.
 *  2. Horizontal card paging takes absolute priority: once cumulative travel exceeds touchSlop,
 *     if abs(dx) >= abs(dy) * 0.8f the control immediately yields until pointer release without
 *     consuming any events.
 *  3. Vertical adjustment locks only on a clear vertical intent: abs(dy) > abs(dx) * 1.5f, after
 *     which the control consumes events, locks outer horizontal scrolling, fires a subtle haptic
 *     tick, and applies smooth relative vertical deltas (up = increase, down = decrease).
 *  4. Scroll-stop guard: a touch that begins while the outer card strip or sheet is scrolling /
 *     flinging is solely for stopping motion and cannot adjust parameters or trigger card taps.
 */
package com.spectrafilm.app

import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Horizontal-yield ratio: once travel exceeds touchSlop and `abs(dx) >= abs(dy) * 0.8f`,
 * horizontal intent is clear enough that the control must immediately yield to the outer
 * horizontal card rail.
 */
internal const val RAIL_HORIZONTAL_YIELD_RATIO = 0.8f

/**
 * Vertical-lock ratio: once travel exceeds touchSlop and `abs(dy) > abs(dx) * 1.5f`,
 * vertical adjustment intent is unambiguous and the control locks into adjust mode.
 */
internal const val RAIL_VERTICAL_LOCK_RATIO = 1.5f

/** Cooldown after a fling-stop touch during which a follow-up tap cannot complete a double-tap reset. */
internal const val RAIL_SCROLL_STOP_DOUBLE_TAP_COOLDOWN_MS = 400L

/** Result of evaluating cumulative gesture displacement `(dx, dy)` against [touchSlopPx]. */
internal enum class RailAxisDecision {
    /** Under touchSlop or inside the narrow ambiguous diagonal band — do not consume or mutate. */
    UNDECIDED,
    /** Horizontal trend detected — yield the entire gesture to the outer horizontal rail. */
    YIELD_HORIZONTAL,
    /** Clear vertical drag detected — consume and lock into vertical parameter adjustment. */
    LOCK_VERTICAL,
}

/**
 * Pure directional axis-lock classifier for horizontal tool-rail controls.
 *
 * - Returns [RailAxisDecision.UNDECIDED] when Euclidean travel `hypot(dx, dy) <= touchSlopPx`
 *   (including `(0, 0)` on initial finger press) or when the angle sits in the narrow diagonal
 *   deadband between [RAIL_VERTICAL_LOCK_RATIO] and [RAIL_HORIZONTAL_YIELD_RATIO].
 * - Returns [RailAxisDecision.YIELD_HORIZONTAL] whenever `abs(dx) >= abs(dy) * 0.8f`.
 * - Returns [RailAxisDecision.LOCK_VERTICAL] whenever `abs(dy) > abs(dx) * 1.5f`.
 */
internal fun arbitrateRailGestureAxis(
    dx: Float,
    dy: Float,
    touchSlopPx: Float,
): RailAxisDecision {
    val slop = touchSlopPx.coerceAtLeast(0f)
    val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (distance <= slop) return RailAxisDecision.UNDECIDED

    val absDx = abs(dx)
    val absDy = abs(dy)
    if (absDx >= absDy * RAIL_HORIZONTAL_YIELD_RATIO) {
        return RailAxisDecision.YIELD_HORIZONTAL
    }
    if (absDy > absDx * RAIL_VERTICAL_LOCK_RATIO) {
        return RailAxisDecision.LOCK_VERTICAL
    }
    return RailAxisDecision.UNDECIDED
}

/** Outcome emitted by [RailGestureSession] on each pointer move event. */
internal sealed interface RailGestureMoveOutcome {
    /** Still undecided, already yielded, or blocked by scroll-stop protection — do not consume. */
    data object Ignore : RailGestureMoveOutcome
    /** Control just yielded to the outer horizontal rail — do not consume; ignore until release. */
    data object YieldedToScroll : RailGestureMoveOutcome
    /**
     * Control just passed the axis lock and entered adjust mode. Caller should consume the event,
     * lock outer horizontal scrolling, and trigger the subtle entry haptic — WITHOUT jumping the
     * parameter value on the lock transition itself.
     */
    data object LockedAdjust : RailGestureMoveOutcome
    /**
     * Control is already locked in adjust mode; caller should consume the event and apply the
     * relative pointer delta (`deltaUpPx = -stepDy`, positive = drag up = increase value).
     */
    data class AdjustDelta(val stepDx: Float, val stepDy: Float) : RailGestureMoveOutcome {
        val deltaUpPx: Float get() = -stepDy
    }
}

/**
 * Pure stateful single-gesture arbiter for a rail instrument control.
 *
 * Guarantees:
 * - Zero value mutations on press (`startedWhileScrolling` immediately blocks the gesture).
 * - Zero event consumption before [RailGestureMoveOutcome.LockedAdjust].
 * - Irreversible yield once horizontal intent is detected or the parent starts scrolling /
 *   consumes the pointer event.
 * - Relative deltas only after lock is acquired (no jump from the pre-slop travel).
 */
internal class RailGestureSession(
    private val touchSlopPx: Float,
    startedWhileScrolling: Boolean,
) {
    enum class Phase { UNDECIDED, LOCKED, YIELDED, BLOCKED_BY_SCROLL }

    var phase: Phase = if (startedWhileScrolling) Phase.BLOCKED_BY_SCROLL else Phase.UNDECIDED
        private set

    var cumulativeDx: Float = 0f
        private set

    var cumulativeDy: Float = 0f
        private set

    val isLocked: Boolean
        get() = phase == Phase.LOCKED

    val isAborted: Boolean
        get() = phase == Phase.YIELDED || phase == Phase.BLOCKED_BY_SCROLL

    fun onMove(
        stepDx: Float,
        stepDy: Float,
        parentScrolling: Boolean = false,
        eventConsumed: Boolean = false,
    ): RailGestureMoveOutcome {
        when (phase) {
            Phase.BLOCKED_BY_SCROLL, Phase.YIELDED -> return RailGestureMoveOutcome.Ignore
            Phase.LOCKED -> return RailGestureMoveOutcome.AdjustDelta(stepDx, stepDy)
            Phase.UNDECIDED -> {
                if (parentScrolling || eventConsumed) {
                    phase = Phase.YIELDED
                    return RailGestureMoveOutcome.YieldedToScroll
                }
                cumulativeDx += stepDx
                cumulativeDy += stepDy
                return when (arbitrateRailGestureAxis(cumulativeDx, cumulativeDy, touchSlopPx)) {
                    RailAxisDecision.UNDECIDED -> RailGestureMoveOutcome.Ignore
                    RailAxisDecision.YIELD_HORIZONTAL -> {
                        phase = Phase.YIELDED
                        RailGestureMoveOutcome.YieldedToScroll
                    }
                    RailAxisDecision.LOCK_VERTICAL -> {
                        phase = Phase.LOCKED
                        RailGestureMoveOutcome.LockedAdjust
                    }
                }
            }
        }
    }
}

/**
 * Coordinates outer horizontal rail scrolling, outer sheet scrolling, scroll-stop protection,
 * and temporary scroll-locking while an inner instrument is locked in vertical adjust mode.
 */
internal class RailGestureCoordinator(
    private val isScrollInProgressProvider: () -> Boolean,
    private val onControlLockCountChanged: (Int) -> Unit,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var activeControlLocks: Int = 0
    private var touchStartedWhileScrolling: Boolean = false
    private var lastTouchWasScrollStop: Boolean = false
    private var lastScrollStopAtMs: Long = Long.MIN_VALUE

    /** True while either the horizontal ToolRail or its enclosing drawer is actively scrolling. */
    fun isAnyScrollInProgress(): Boolean = isScrollInProgressProvider()

    /**
     * Called from the rail container's Initial pointer pass when a fresh touch sequence begins
     * (0 -> >=1 pressed pointers), BEFORE LazyRow cancels any active fling.
     */
    fun onTouchSequenceStart(scrollingAtDown: Boolean) {
        touchStartedWhileScrolling = scrollingAtDown
        lastTouchWasScrollStop = scrollingAtDown
        if (scrollingAtDown) {
            lastScrollStopAtMs = clockMs()
        }
    }

    /**
     * Called from the rail container's Final pointer pass once all pointers have lifted,
     * after child clickable / gesture handlers have finished processing the release frame.
     */
    fun onTouchSequenceEnd() {
        touchStartedWhileScrolling = false
    }

    /**
     * True if the current touch is a fling-stop touch or the rail/drawer is actively scrolling.
     * Controls must neither adjust parameters nor fire tap/reset actions while this is true.
     */
    fun isTouchBlockedByScroll(): Boolean = touchStartedWhileScrolling || isAnyScrollInProgress()

    /**
     * True when discrete tap actions (card header open, toggle) are safe to execute.
     */
    fun isTapAllowed(): Boolean = !touchStartedWhileScrolling && !lastTouchWasScrollStop && !isAnyScrollInProgress()

    /**
     * True when a double-tap reset is safe to execute (never triggered by a fling-stop touch
     * paired with an immediate follow-up tap within [RAIL_SCROLL_STOP_DOUBLE_TAP_COOLDOWN_MS]).
     */
    fun isDoubleTapAllowed(): Boolean {
        if (!isTapAllowed()) return false
        val stoppedAt = lastScrollStopAtMs
        if (stoppedAt != Long.MIN_VALUE && clockMs() - stoppedAt < RAIL_SCROLL_STOP_DOUBLE_TAP_COOLDOWN_MS) {
            return false
        }
        return true
    }

    fun beginControlDrag() {
        activeControlLocks += 1
        onControlLockCountChanged(activeControlLocks)
    }

    fun endControlDrag() {
        if (activeControlLocks > 0) {
            activeControlLocks -= 1
            onControlLockCountChanged(activeControlLocks)
        }
    }
}

/**
 * Provides whether an enclosing scrollable drawer (e.g. AdjustmentPanel / SidePanel vertical
 * ScrollState) is currently scrolling or flinging.
 */
internal val LocalParentScrollInProgress = staticCompositionLocalOf<() -> Boolean> { { false } }

/**
 * Non-null inside [ToolRail]; signals that child instruments sit inside the horizontal parameter
 * card strip and must enforce horizontal-first axis disambiguation, scroll-stop protection, and
 * temporary rail scroll-locking during vertical adjustment.
 */
internal val LocalRailGestureCoordinator = staticCompositionLocalOf<RailGestureCoordinator?> { null }
