package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for horizontal-first ToolRail gesture axis disambiguation,
 * tap-to-seek prohibition, relative-delta adjustment, and scroll/fling-stop protection.
 */
class RailGestureArbitrationTest {
    private val touchSlop = 24f

    @Test
    fun pressAndSubSlopJitterNeverMutateOrLock() {
        // Initial PointerEventType.Press (dx = 0, dy = 0)
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(0f, 0f, touchSlop))
        // Micro-jitter strictly below touchSlop in any direction
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(0f, -12f, touchSlop))
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(18f, 0f, touchSlop))
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(10f, -15f, touchSlop))
        // Exactly on the touchSlop boundary (not yet exceeded)
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(0f, -touchSlop, touchSlop))
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(touchSlop, 0f, touchSlop))
    }

    @Test
    fun horizontalAndDiagonalSwipesYieldToCardPaging() {
        // Pure horizontal swipes (left & right)
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(30f, 0f, touchSlop))
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(-30f, 0f, touchSlop))

        // 45-degree diagonal swipes in all 4 quadrants -> yield to horizontal card rail
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(20f, 20f, touchSlop))
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(-20f, 20f, touchSlop))
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(20f, -20f, touchSlop))
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(-20f, -20f, touchSlop))

        // Exact horizontal-yield boundary: abs(dx) == abs(dy) * 0.8f -> YIELD_HORIZONTAL
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(20f, 25f, touchSlop))
        assertEquals(RailAxisDecision.YIELD_HORIZONTAL, arbitrateRailGestureAxis(-20f, -25f, touchSlop))
    }

    @Test
    fun narrowAmbiguousDiagonalBandStaysUndecidedWithoutPrematureLock() {
        // abs(dx) < abs(dy) * 0.8f (18 < 20) AND abs(dy) <= abs(dx) * 1.5f (25 <= 27)
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(18f, 25f, touchSlop))
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(-18f, -25f, touchSlop))

        // Exact vertical-lock boundary: abs(dy) == abs(dx) * 1.5f (30 == 20 * 1.5) -> not strictly greater
        assertEquals(RailAxisDecision.UNDECIDED, arbitrateRailGestureAxis(20f, 30f, touchSlop))
    }

    @Test
    fun clearVerticalDragsLockIntoParameterAdjustMode() {
        // Pure vertical up & down past touchSlop
        assertEquals(RailAxisDecision.LOCK_VERTICAL, arbitrateRailGestureAxis(0f, -25f, touchSlop))
        assertEquals(RailAxisDecision.LOCK_VERTICAL, arbitrateRailGestureAxis(0f, 25f, touchSlop))

        // Steep vertical drag just beyond abs(dy) > abs(dx) * 1.5f (31 > 20 * 1.5 = 30)
        assertEquals(RailAxisDecision.LOCK_VERTICAL, arbitrateRailGestureAxis(20f, -31f, touchSlop))
        assertEquals(RailAxisDecision.LOCK_VERTICAL, arbitrateRailGestureAxis(-15f, 26f, touchSlop))
    }

    @Test
    fun sessionForbidsTapToSeekAndUsesRelativeDeltaOnlyAfterVerticalLock() {
        val session = RailGestureSession(touchSlopPx = touchSlop, startedWhileScrolling = false)
        assertEquals(RailGestureSession.Phase.UNDECIDED, session.phase)

        // Sub-slop vertical movement: must neither lock nor emit a delta (value stays untouched)
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 0f, stepDy = -12f))
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 1f, stepDy = -10f))
        assertFalse(session.isLocked)

        // Crossing touchSlop vertically locks the session WITHOUT jumping the value on the lock frame
        assertEquals(RailGestureMoveOutcome.LockedAdjust, session.onMove(stepDx = 0f, stepDy = -8f))
        assertTrue(session.isLocked)

        // Subsequent vertical movement emits smooth relative deltas (up = positive, down = negative)
        val upOutcome = session.onMove(stepDx = 2f, stepDy = -15f)
        assertTrue(upOutcome is RailGestureMoveOutcome.AdjustDelta)
        assertEquals(15f, (upOutcome as RailGestureMoveOutcome.AdjustDelta).deltaUpPx, 1e-6f)

        val downOutcome = session.onMove(stepDx = -1f, stepDy = 10f)
        assertTrue(downOutcome is RailGestureMoveOutcome.AdjustDelta)
        assertEquals(-10f, (downOutcome as RailGestureMoveOutcome.AdjustDelta).deltaUpPx, 1e-6f)

        // Verify relative value integration from initial value without any initial jump
        val range = 0f..8f
        val start = 2f
        val afterUp = instrumentDragValue(start, upOutcome.deltaUpPx, travelPx = 180f, range = range, fine = false)
        val afterDown = instrumentDragValue(afterUp, downOutcome.deltaUpPx, travelPx = 180f, range = range, fine = false)
        assertTrue(afterUp > start)
        assertTrue(afterDown < afterUp)
    }

    @Test
    fun sessionYieldsPermanentlyOnceHorizontalIntentIsDetected() {
        val session = RailGestureSession(touchSlopPx = touchSlop, startedWhileScrolling = false)

        // Diagonal swipe favouring horizontal paging
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 10f, stepDy = -8f))
        assertEquals(RailGestureMoveOutcome.YieldedToScroll, session.onMove(stepDx = 14f, stepDy = -10f))
        assertTrue(session.isAborted)
        assertFalse(session.isLocked)

        // Even if the finger later pulls straight up during the same touch, it must remain yielded
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 0f, stepDy = -80f))
        assertFalse(session.isLocked)
    }

    @Test
    fun sessionStartedDuringScrollFlingIsCompletelyBlockedUntilRelease() {
        val session = RailGestureSession(touchSlopPx = touchSlop, startedWhileScrolling = true)
        assertEquals(RailGestureSession.Phase.BLOCKED_BY_SCROLL, session.phase)
        assertTrue(session.isAborted)

        // Even a large clean vertical drag on a fling-stop touch must be ignored completely
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 0f, stepDy = -60f))
        assertEquals(RailGestureMoveOutcome.Ignore, session.onMove(stepDx = 0f, stepDy = -60f))
        assertFalse(session.isLocked)
    }

    @Test
    fun sessionYieldsIfParentBeginsScrollingOrConsumesEventBeforeLock() {
        val s1 = RailGestureSession(touchSlopPx = touchSlop, startedWhileScrolling = false)
        assertEquals(RailGestureMoveOutcome.YieldedToScroll, s1.onMove(0f, -5f, parentScrolling = true))
        assertTrue(s1.isAborted)

        val s2 = RailGestureSession(touchSlopPx = touchSlop, startedWhileScrolling = false)
        assertEquals(RailGestureMoveOutcome.YieldedToScroll, s2.onMove(0f, -5f, eventConsumed = true))
        assertTrue(s2.isAborted)
    }

    @Test
    fun coordinatorGuardsFlingStopTouchesAndLocksOuterScrollDuringAdjust() {
        var scrolling = true
        var lockCount = 0
        var nowMs = 1000L
        val coordinator = RailGestureCoordinator(
            isScrollInProgressProvider = { scrolling },
            onControlLockCountChanged = { lockCount = it },
            clockMs = { nowMs },
        )

        // Touch starts while rail is flinging -> blocks drag, tap, and double-tap
        coordinator.onTouchSequenceStart(scrollingAtDown = true)
        // Even after LazyRow cancels the fling mid-touch, this touch remains blocked until lift
        scrolling = false
        assertTrue(coordinator.isTouchBlockedByScroll())
        assertFalse(coordinator.isTapAllowed())
        assertFalse(coordinator.isDoubleTapAllowed())

        // After lifting the fling-stop finger, double-tap still respects cooldown
        coordinator.onTouchSequenceEnd()
        assertFalse(coordinator.isTouchBlockedByScroll())
        assertFalse(coordinator.isTapAllowed())

        // Fresh touch after rail is completely still
        nowMs += 100L
        coordinator.onTouchSequenceStart(scrollingAtDown = false)
        assertFalse(coordinator.isTouchBlockedByScroll())
        assertTrue(coordinator.isTapAllowed())
        // Within cooldown of the fling-stop, double-tap reset is still shielded
        assertFalse(coordinator.isDoubleTapAllowed())

        // After cooldown elapses, normal double-tap reset is allowed
        nowMs += RAIL_SCROLL_STOP_DOUBLE_TAP_COOLDOWN_MS
        assertTrue(coordinator.isDoubleTapAllowed())

        // Entering & leaving vertical adjust mode locks and unlocks outer horizontal scroll
        coordinator.beginControlDrag()
        assertEquals(1, lockCount)
        coordinator.endControlDrag()
        assertEquals(0, lockCount)
        // Extra endControlDrag never underflows
        coordinator.endControlDrag()
        assertEquals(0, lockCount)
    }
}
