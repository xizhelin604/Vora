package com.spectrafilm.app

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [HoldToDragStateMachine] (160ms hold-to-drag arbitration for horizontal
 * & 2D ToolRail cards, zero-jump anchor, multi-touch isolation, scroll-stop protection,
 * double-tap reset, discrete tap, and secondary-page direct drag) and [VoraHaptics] degradation.
 */
class HoldToDragStateMachineTest {
    private val touchSlop = 24f

    @Test
    fun dragBefore160msYieldsToOuterRailWithoutLockOrHaptic() {
        var lockCount = 0
        val coordinator = RailGestureCoordinator(
            isScrollInProgressProvider = { false },
            onControlLockCountChanged = { lockCount = it },
        )
        val sm = HoldToDragStateMachine(requireHoldToDrag = true, touchSlopPx = touchSlop)

        val down = sm.onDown(pointerId = 1L, x = 100f, y = 50f, nowMs = 1000L, isParentScrolling = false)
        assertEquals(HoldToDragAction.StartHoldTimer(RAIL_HOLD_TO_DRAG_MS), down)
        assertEquals(HoldToDragPhase.HOLDING, sm.phase)
        assertFalse(sm.isAdjustLocked)
        assertFalse(sm.activationHapticFired)

        // Sub-slop micro-jitter at 80ms: stays HOLDING, does not yield or lock.
        val jitter = sm.onMove(pointerId = 1L, x = 110f, y = 52f, nowMs = 1080L)
        assertEquals(HoldToDragAction.None, jitter)
        assertEquals(HoldToDragPhase.HOLDING, sm.phase)

        // Exceeds touchSlop at 120ms (< 160ms): immediately yields to outer horizontal LazyRow.
        val yieldAction = sm.onMove(pointerId = 1L, x = 135f, y = 52f, nowMs = 1120L)
        assertEquals(HoldToDragAction.YieldToOuterScroll, yieldAction)
        assertEquals(HoldToDragPhase.YIELDED, sm.phase)
        assertFalse(sm.isAdjustLocked)
        assertFalse(sm.activationHapticFired)
        assertEquals(0, lockCount)

        // Late timer callback after yielding must be a no-op.
        assertEquals(HoldToDragAction.None, sm.onHoldTimeout(nowMs = 1200L))
        assertFalse(sm.isAdjustLocked)
        assertFalse(sm.activationHapticFired)

        // Release resets cleanly without unlocking anything.
        assertEquals(
            HoldToDragAction.Release(wasLocked = false, cancelled = false),
            sm.onUp(pointerId = 1L, x = 200f, y = 52f, nowMs = 1250L),
        )
        assertEquals(HoldToDragPhase.IDLE, sm.phase)
        assertEquals(0, lockCount)
    }

    @Test
    fun stationaryHoldFor160msLocksOuterScrollFiresSingleHapticAndZeroJumpDrags() {
        var lockCount = 0
        val coordinator = RailGestureCoordinator(
            isScrollInProgressProvider = { false },
            onControlLockCountChanged = { lockCount = it },
        )
        val sm = HoldToDragStateMachine(requireHoldToDrag = true, touchSlopPx = touchSlop)

        assertEquals(
            HoldToDragAction.StartHoldTimer(160L),
            sm.onDown(pointerId = 10L, x = 120f, y = 60f, nowMs = 2000L, isParentScrolling = false),
        )
        // Slight sub-slop finger settle before 160ms.
        assertEquals(HoldToDragAction.None, sm.onMove(pointerId = 10L, x = 126f, y = 63f, nowMs = 2090L))

        // 160ms elapsed with no further movement -> locks immediately at current (126, 63) anchor!
        val lock = sm.onHoldTimeout(nowMs = 2160L)
        assertTrue(lock is HoldToDragAction.LockActivated)
        val activated = lock as HoldToDragAction.LockActivated
        assertEquals(126f, activated.anchorX, 1e-6f)
        assertEquals(63f, activated.anchorY, 1e-6f)
        assertTrue(activated.triggerActivationHaptic)
        assertTrue(sm.isAdjustLocked)
        assertTrue(sm.activationHapticFired)
        coordinator.beginControlDrag()
        assertEquals(1, lockCount)

        // Tiny 2px post-lock move is consumed immediately (no second touchSlop required),
        // strictly relative to the lock anchor (zero jump from initial 120 -> 126), and never
        // emits another LockActivated / activation haptic.
        val d1 = sm.onMove(pointerId = 10L, x = 128f, y = 61f, nowMs = 2180L)
        assertEquals(HoldToDragAction.AdjustDelta(stepDx = 2f, stepDy = -2f), d1)

        val d2 = sm.onMove(pointerId = 10L, x = 148f, y = 51f, nowMs = 2200L)
        assertEquals(HoldToDragAction.AdjustDelta(stepDx = 20f, stepDy = -10f), d2)

        // Extra timeout call while already locked never re-fires haptic.
        assertEquals(HoldToDragAction.None, sm.onHoldTimeout(nowMs = 2400L))

        // Lifting primary finger releases lock and restores outer scroll.
        val release = sm.onUp(pointerId = 10L, x = 148f, y = 51f, nowMs = 2250L)
        assertEquals(HoldToDragAction.Release(wasLocked = true, cancelled = false), release)
        coordinator.endControlDrag()
        assertEquals(0, lockCount)
        assertFalse(sm.isAdjustLocked)
        assertEquals(HoldToDragPhase.IDLE, sm.phase)
    }

    @Test
    fun concurrentMultiTouchPointersAreIgnoredWithoutJumpingValues() {
        val sm = HoldToDragStateMachine(requireHoldToDrag = true, touchSlopPx = touchSlop)

        sm.onDown(pointerId = 1L, x = 100f, y = 100f, nowMs = 3000L, isParentScrolling = false)
        // Second finger lands far away and moves aggressively while primary finger holds still.
        assertEquals(
            HoldToDragAction.None,
            sm.onDown(pointerId = 2L, x = 500f, y = 300f, nowMs = 3050L, isParentScrolling = false),
        )
        assertEquals(
            HoldToDragAction.None,
            sm.onMove(pointerId = 2L, x = 900f, y = 10f, nowMs = 3080L),
        )
        assertEquals(HoldToDragPhase.HOLDING, sm.phase)

        // Primary finger completes 160ms hold -> anchor stays at primary finger (100, 100).
        val lock = sm.onHoldTimeout(nowMs = 3160L) as HoldToDragAction.LockActivated
        assertEquals(100f, lock.anchorX, 1e-6f)
        assertEquals(100f, lock.anchorY, 1e-6f)

        // Secondary finger moves and lifts -> completely ignored, zero delta emitted.
        assertEquals(HoldToDragAction.None, sm.onMove(pointerId = 2L, x = 10f, y = 10f, nowMs = 3180L))
        assertEquals(HoldToDragAction.None, sm.onUp(pointerId = 2L, x = 10f, y = 10f, nowMs = 3200L))
        assertTrue(sm.isAdjustLocked)

        // Primary finger moves 15px right -> clean relative delta +15px with zero jump.
        assertEquals(
            HoldToDragAction.AdjustDelta(stepDx = 15f, stepDy = 0f),
            sm.onMove(pointerId = 1L, x = 115f, y = 100f, nowMs = 3220L),
        )
    }

    @Test
    fun touchStartedDuringOuterScrollIsCompletelyBlocked() {
        val sm = HoldToDragStateMachine(
            requireHoldToDrag = true,
            touchSlopPx = touchSlop,
            discreteTapEnabled = true,
        )

        // Finger lands to brake a flinging LazyRow.
        val down = sm.onDown(pointerId = 7L, x = 100f, y = 50f, nowMs = 4000L, isParentScrolling = true)
        assertEquals(HoldToDragAction.None, down)
        assertEquals(HoldToDragPhase.BLOCKED_BY_SCROLL, sm.phase)

        // Holding for 200ms still never locks or fires haptics.
        assertEquals(HoldToDragAction.None, sm.onHoldTimeout(nowMs = 4200L))
        assertFalse(sm.isAdjustLocked)
        assertFalse(sm.activationHapticFired)

        // Moving and lifting never emits AdjustDelta or DiscreteTap.
        assertEquals(HoldToDragAction.None, sm.onMove(pointerId = 7L, x = 102f, y = 50f, nowMs = 4210L))
        assertEquals(
            HoldToDragAction.Release(wasLocked = false, cancelled = false),
            sm.onUp(pointerId = 7L, x = 102f, y = 50f, nowMs = 4220L, isTapAllowed = false),
        )
        assertEquals(HoldToDragPhase.IDLE, sm.phase)
    }

    @Test
    fun continuousControlPreservesDoubleTapResetWithoutConflictingWithHoldTimer() {
        val sm = HoldToDragStateMachine(
            requireHoldToDrag = true,
            touchSlopPx = touchSlop,
            discreteTapEnabled = false,
            doubleTapTimeoutMs = 300L,
        )

        // First clean short tap (< 160ms, <= touchSlop).
        sm.onDown(pointerId = 1L, x = 80f, y = 40f, nowMs = 5000L, isParentScrolling = false)
        val firstUp = sm.onUp(pointerId = 1L, x = 84f, y = 42f, nowMs = 5060L)
        assertEquals(HoldToDragAction.Release(wasLocked = false, cancelled = false), firstUp)
        assertFalse(sm.activationHapticFired)

        // Second clean short tap within 300ms -> triggers DoubleTapReset.
        sm.onDown(pointerId = 2L, x = 85f, y = 41f, nowMs = 5180L, isParentScrolling = false)
        val secondUp = sm.onUp(pointerId = 2L, x = 86f, y = 41f, nowMs = 5230L)
        assertEquals(HoldToDragAction.DoubleTapReset, secondUp)

        // Third tap right away does NOT re-trigger DoubleTapReset (previous pair was consumed).
        sm.onDown(pointerId = 3L, x = 85f, y = 41f, nowMs = 5300L, isParentScrolling = false)
        val thirdUp = sm.onUp(pointerId = 3L, x = 85f, y = 41f, nowMs = 5340L)
        assertEquals(HoldToDragAction.Release(wasLocked = false, cancelled = false), thirdUp)
    }

    @Test
    fun discreteSteppedControlFiresImmediateTapWithoutDoubleTapDelay() {
        val sm = HoldToDragStateMachine(
            requireHoldToDrag = true,
            touchSlopPx = touchSlop,
            discreteTapEnabled = true,
        )

        sm.onDown(pointerId = 5L, x = 160f, y = 20f, nowMs = 6000L, isParentScrolling = false)
        // Clean tap lifts at 70ms (< 160ms) -> immediately emits DiscreteTap with haptic.
        val up = sm.onUp(pointerId = 5L, x = 163f, y = 21f, nowMs = 6070L)
        assertEquals(HoldToDragAction.DiscreteTap(x = 163f, y = 21f, triggerHaptic = true), up)
        assertTrue(sm.activationHapticFired)
        assertFalse(sm.isAdjustLocked)
    }

    @Test
    fun secondaryPageDirectDragModeActivatesImmediatelyPastSlopWithoutHoldDelay() {
        val sm = HoldToDragStateMachine(requireHoldToDrag = false, touchSlopPx = touchSlop)

        // Down does NOT request a 160ms hold timer.
        val down = sm.onDown(pointerId = 9L, x = 50f, y = 30f, nowMs = 7000L, isParentScrolling = false)
        assertEquals(HoldToDragAction.None, down)
        assertEquals(HoldToDragPhase.DIRECT_PENDING, sm.phase)

        // Sub-slop move stays pending.
        assertEquals(HoldToDragAction.None, sm.onMove(pointerId = 9L, x = 60f, y = 30f, nowMs = 7010L))

        // Crossing touchSlop at just 20ms locks immediately with single activation haptic!
        val lock = sm.onMove(pointerId = 9L, x = 80f, y = 30f, nowMs = 7020L)
        assertTrue(lock is HoldToDragAction.LockActivated)
        val activated = lock as HoldToDragAction.LockActivated
        assertEquals(80f, activated.anchorX, 1e-6f)
        assertTrue(activated.triggerActivationHaptic)
        assertTrue(sm.isAdjustLocked)

        // Subsequent move emits smooth relative delta without re-firing activation haptic.
        assertEquals(
            HoldToDragAction.AdjustDelta(stepDx = 12f, stepDy = 0f),
            sm.onMove(pointerId = 9L, x = 92f, y = 30f, nowMs = 7035L),
        )

        assertEquals(
            HoldToDragAction.Release(wasLocked = true, cancelled = false),
            sm.onUp(pointerId = 9L, x = 92f, y = 30f, nowMs = 7060L),
        )
        assertFalse(sm.isAdjustLocked)
    }

    @Test
    fun voraHapticsDegradesCleanlyAcrossAllAndroidApiLevels() {
        // Primitive scale stays within calibrated crisp range [0.75f, 0.85f].
        assertTrue(VoraHaptics.ADJUST_ACTIVATED_PRIMITIVE_SCALE in 0.75f..0.85f)

        // API 30+ with PRIMITIVE_CLICK hardware support.
        assertEquals(
            AdjustActivatedHapticStrategy.PRIMITIVE_CLICK,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.R,
                hasVibrator = true,
                supportsPrimitiveClick = true,
            ),
        )
        // API 30+ without PRIMITIVE_CLICK support -> degrades to EFFECT_CLICK.
        assertEquals(
            AdjustActivatedHapticStrategy.PREDEFINED_EFFECT_CLICK,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.R,
                hasVibrator = true,
                supportsPrimitiveClick = false,
            ),
        )
        // API 29 -> predefined EFFECT_CLICK.
        assertEquals(
            AdjustActivatedHapticStrategy.PREDEFINED_EFFECT_CLICK,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.Q,
                hasVibrator = true,
                supportsPrimitiveClick = false,
            ),
        )
        // API 26..28 -> 18ms one-shot.
        assertEquals(
            AdjustActivatedHapticStrategy.ONE_SHOT_18MS,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.O,
                hasVibrator = true,
                supportsPrimitiveClick = false,
            ),
        )
        // No vibrator or API < 26 -> permissionless View fallback.
        assertEquals(
            AdjustActivatedHapticStrategy.VIEW_FALLBACK,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.TIRAMISU,
                hasVibrator = false,
                supportsPrimitiveClick = true,
            ),
        )
        assertEquals(
            AdjustActivatedHapticStrategy.VIEW_FALLBACK,
            resolveAdjustActivatedHapticStrategy(
                sdkInt = Build.VERSION_CODES.N_MR1,
                hasVibrator = true,
                supportsPrimitiveClick = false,
            ),
        )
    }
}
