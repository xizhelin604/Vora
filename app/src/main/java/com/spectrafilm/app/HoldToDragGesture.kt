/*
 * Vora (Spektrafilm for Android) — Compose pointerInput bridge for HoldToDragStateMachine. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Keeps pointerInput keys strictly stable (never keyed on live parameter values) and reads all
 * callbacks via rememberUpdatedState so recompositions during drag never drop a touch sequence.
 */
package com.spectrafilm.app

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun Modifier.holdToDragGesture(
    requireHoldToDrag: Boolean,
    discreteTapEnabled: Boolean,
    railCoordinator: RailGestureCoordinator?,
    isParentScrolling: () -> Boolean,
    onLockActivated: (triggerHaptic: Boolean) -> Unit,
    onDelta: (stepDx: Float, stepDy: Float, fine: Boolean) -> Unit,
    onRelease: (cancelled: Boolean) -> Unit,
    onDiscreteTap: (x: Float, y: Float, widthPx: Float, triggerHaptic: Boolean) -> Unit = { _, _, _, _ -> },
    onDoubleTapReset: () -> Unit = {},
): Modifier {
    val viewConfig = LocalViewConfiguration.current
    val latestParentScrolling by rememberUpdatedState(isParentScrolling)
    val latestOnLockActivated by rememberUpdatedState(onLockActivated)
    val latestOnDelta by rememberUpdatedState(onDelta)
    val latestOnRelease by rememberUpdatedState(onRelease)
    val latestOnDiscreteTap by rememberUpdatedState(onDiscreteTap)
    val latestOnDoubleTapReset by rememberUpdatedState(onDoubleTapReset)

    // Retained across gestures so consecutive clean short taps can trigger double-tap reset
    // without needing a competing detectTapGestures modifier.
    val machine = remember(
        requireHoldToDrag,
        discreteTapEnabled,
        viewConfig.touchSlop,
        viewConfig.doubleTapTimeoutMillis,
    ) {
        HoldToDragStateMachine(
            requireHoldToDrag = requireHoldToDrag,
            touchSlopPx = viewConfig.touchSlop,
            holdTimeoutMs = RAIL_HOLD_TO_DRAG_MS,
            discreteTapEnabled = discreteTapEnabled,
            doubleTapTimeoutMs = viewConfig.doubleTapTimeoutMillis,
        )
    }

    // Stable keys ONLY — never include live parameter values or lambdas here.
    return this.pointerInput(machine, railCoordinator) {
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val primaryId = down.id
                val primaryIdValue = primaryId.value
                val blockedAtDown = (railCoordinator?.isTouchBlockedByScroll() == true) ||
                    latestParentScrolling()

                var timerJob: Job? = null
                var lockNotified = false

                fun handleLock(action: HoldToDragAction.LockActivated) {
                    if (!lockNotified) {
                        lockNotified = true
                        railCoordinator?.beginControlDrag()
                        latestOnLockActivated(action.triggerActivationHaptic)
                    }
                }

                try {
                    val downAction = machine.onDown(
                        pointerId = primaryIdValue,
                        x = down.position.x,
                        y = down.position.y,
                        nowMs = SystemClock.uptimeMillis(),
                        isParentScrolling = blockedAtDown,
                    )
                    if (downAction is HoldToDragAction.StartHoldTimer) {
                        timerJob = launch {
                            delay(downAction.delayMs)
                            val scrollingNow = (railCoordinator?.isAnyScrollInProgress() == true) ||
                                latestParentScrolling()
                            when (
                                val timeoutAction = machine.onHoldTimeout(
                                    nowMs = SystemClock.uptimeMillis(),
                                    isParentScrolling = scrollingNow,
                                )
                            ) {
                                is HoldToDragAction.LockActivated -> handleLock(timeoutAction)
                                HoldToDragAction.YieldToOuterScroll -> Unit
                                else -> Unit
                            }
                        }
                    }

                    if (blockedAtDown) {
                        // Drain until primary pointer lifts so machine returns to IDLE cleanly.
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == primaryId } ?: break
                            if (!change.pressed) {
                                machine.onUp(
                                    pointerId = primaryIdValue,
                                    x = change.position.x,
                                    y = change.position.y,
                                    nowMs = SystemClock.uptimeMillis(),
                                    isTapAllowed = false,
                                    isDoubleTapAllowed = false,
                                )
                                break
                            }
                        }
                        return@awaitEachGesture
                    }

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == primaryId }
                        if (change == null) {
                            timerJob?.cancel()
                            val cancelAction = machine.onCancel(primaryIdValue)
                            if (cancelAction is HoldToDragAction.Release && cancelAction.wasLocked && lockNotified) {
                                lockNotified = false
                                railCoordinator?.endControlDrag()
                                latestOnRelease(true)
                            }
                            break
                        }

                        if (!change.pressed) {
                            timerJob?.cancel()
                            val scrollingNow = (railCoordinator?.isAnyScrollInProgress() == true) ||
                                latestParentScrolling()
                            val tapAllowed = (railCoordinator?.isTapAllowed() ?: true) && !scrollingNow
                            val doubleTapAllowed = (railCoordinator?.isDoubleTapAllowed() ?: true) && !scrollingNow
                            when (
                                val upAction = machine.onUp(
                                    pointerId = primaryIdValue,
                                    x = change.position.x,
                                    y = change.position.y,
                                    nowMs = SystemClock.uptimeMillis(),
                                    isTapAllowed = tapAllowed,
                                    isDoubleTapAllowed = doubleTapAllowed,
                                )
                            ) {
                                is HoldToDragAction.DiscreteTap -> {
                                    change.consume()
                                    latestOnDiscreteTap(
                                        upAction.x,
                                        upAction.y,
                                        size.width.toFloat(),
                                        upAction.triggerHaptic,
                                    )
                                }
                                HoldToDragAction.DoubleTapReset -> {
                                    change.consume()
                                    latestOnDoubleTapReset()
                                }
                                is HoldToDragAction.Release -> {
                                    if (upAction.wasLocked && lockNotified) {
                                        change.consume()
                                        lockNotified = false
                                        railCoordinator?.endControlDrag()
                                        latestOnRelease(false)
                                    }
                                }
                                else -> Unit
                            }
                            break
                        }

                        val scrollingNow = (railCoordinator?.isAnyScrollInProgress() == true) ||
                            latestParentScrolling()
                        when (
                            val moveAction = machine.onMove(
                                pointerId = primaryIdValue,
                                x = change.position.x,
                                y = change.position.y,
                                nowMs = SystemClock.uptimeMillis(),
                                isParentScrolling = scrollingNow,
                                eventConsumed = change.isConsumed,
                            )
                        ) {
                            HoldToDragAction.None -> Unit
                            HoldToDragAction.YieldToOuterScroll -> {
                                timerJob?.cancel()
                                // Yield immediately without consuming so LazyRow scrolls smoothly.
                                break
                            }
                            is HoldToDragAction.LockActivated -> {
                                timerJob?.cancel()
                                change.consume()
                                handleLock(moveAction)
                            }
                            is HoldToDragAction.AdjustDelta -> {
                                change.consume()
                                val fine = event.changes.count { it.pressed } >= 2
                                latestOnDelta(moveAction.stepDx, moveAction.stepDy, fine)
                            }
                            else -> Unit
                        }
                    }
                } finally {
                    timerJob?.cancel()
                    val wasLocked = machine.isAdjustLocked
                    if (machine.activePointerId == primaryIdValue) {
                        machine.onCancel(primaryIdValue)
                    }
                    if (lockNotified || wasLocked) {
                        lockNotified = false
                        railCoordinator?.endControlDrag()
                        latestOnRelease(true)
                    }
                }
            }
        }
    }
}
