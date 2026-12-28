/*
 * Spektrafilm for Android — unit tests for serialized Camera2 lifecycle lock,
 * onClosed await + timeout fallback, and error=2/1/4 automatic backoff retry state machine. GPLv3.
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.CameraHardwareErrorException
import com.spectrafilm.app.camera.CameraLifecycleCoordinator
import com.spectrafilm.app.camera.CameraLifecycleSnapshot
import com.spectrafilm.app.camera.CameraLifecycleState
import com.spectrafilm.app.camera.CameraRetryPolicy
import com.spectrafilm.app.camera.ManagedCameraHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CameraSessionLifecycleTest {

    private class FakeCameraHandle(
        override val ownerId: Long,
        override val cameraId: String,
        private val events: MutableList<String>,
        private val autoCompleteOnClose: Boolean = false,
        private val hasOpenDevice: Boolean = true,
    ) : ManagedCameraHandle {
        override val closedDeferred = CompletableDeferred<Unit>()
        private val closedOnce = AtomicBoolean(false)
        private val auxClosedOnce = AtomicBoolean(false)

        override fun stopRepeatingSafe() {
            events.add("stopRepeating:$cameraId")
        }

        override fun closeSessionSafe() {
            events.add("closeSession:$cameraId")
        }

        override fun closeDeviceSafe(): Boolean {
            if (!hasOpenDevice) return false
            if (closedOnce.compareAndSet(false, true)) {
                events.add("closeDevice:$cameraId")
                if (autoCompleteOnClose) {
                    completeOnClosed()
                }
            }
            return true
        }

        override fun closeAuxSafe() {
            if (auxClosedOnce.compareAndSet(false, true)) {
                events.add("closeAux:$cameraId")
            }
        }

        fun completeOnClosed() {
            events.add("onClosed:$cameraId")
            closedDeferred.complete(Unit)
        }
    }

    @Test
    fun lensSwitchStrictlyWaitsForOrderedCloseAndOnClosedBeforeNextOpen() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val coordinator = CameraLifecycleCoordinator(closeTimeoutMs = 1500L)

        // Open initial 23mm lens (camera "2")
        val handle23 = FakeCameraHandle(ownerId = 1L, cameraId = "2", events = events, autoCompleteOnClose = false)
        coordinator.openExclusive { register ->
            events.add("openCamera:2")
            register(handle23)
            handle23
        }

        // Start switching to 15mm lens (camera "4") on another coroutine
        val switchStarted = CompletableDeferred<Unit>()
        val switchJob = async(Dispatchers.Default) {
            switchStarted.complete(Unit)
            coordinator.openExclusive { register ->
                events.add("openCamera:4")
                val handle15 = FakeCameraHandle(ownerId = 1L, cameraId = "4", events = events, autoCompleteOnClose = true)
                register(handle15)
                handle15
            }
        }
        switchStarted.await()

        // Give the switcher time to initiate closeDevice:2 and suspend awaiting onClosed:2
        var waited = 0
        while (!events.contains("closeDevice:2") && waited < 50) {
            delay(10L)
            waited++
        }
        assertTrue("closeDevice:2 must have been invoked", events.contains("closeDevice:2"))
        // Crucially, openCamera:4 MUST NOT have been called before onClosed:2 arrives
        delay(60L)
        assertFalse("openCamera:4 must wait for onClosed:2", events.contains("openCamera:4"))

        // Now deliver StateCallback.onClosed() for camera "2"
        handle23.completeOnClosed()
        switchJob.await()

        // Verify strict ordering: open:2 -> stopRepeating:2 -> closeSession:2 -> closeDevice:2 -> onClosed:2 -> closeAux:2 -> open:4
        assertEquals(
            listOf(
                "openCamera:2",
                "stopRepeating:2",
                "closeSession:2",
                "closeDevice:2",
                "onClosed:2",
                "closeAux:2",
                "openCamera:4",
            ),
            events.toList(),
        )
    }

    @Test
    fun concurrentOpenCallsAreStrictlySerializedWithZeroOverlap() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val activeOpens = AtomicInteger(0)
        val maxConcurrentOpens = AtomicInteger(0)
        val coordinator = CameraLifecycleCoordinator(closeTimeoutMs = 1500L)

        val jobs = (1..6).map { idx ->
            async(Dispatchers.Default) {
                coordinator.openExclusive { register ->
                    val cur = activeOpens.incrementAndGet()
                    maxConcurrentOpens.accumulateAndGet(cur, Math::max)
                    try {
                        delay(20L)
                        val handle = FakeCameraHandle(
                            ownerId = 1L,
                            cameraId = "cam_$idx",
                            events = events,
                            autoCompleteOnClose = true,
                        )
                        register(handle)
                        handle
                    } finally {
                        activeOpens.decrementAndGet()
                    }
                }
            }
        }
        jobs.awaitAll()

        assertEquals("Never allow more than 1 concurrent openCamera", 1, maxConcurrentOpens.get())
    }

    @Test
    fun missingOnClosedCallbackFallsBackAfterTimeoutWithoutDeadlock() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val warnings = Collections.synchronizedList(mutableListOf<String>())
        val coordinator = CameraLifecycleCoordinator(
            closeTimeoutMs = 120L,
            onWarn = { warnings.add(it) },
        )

        // Open a buggy HAL handle that NEVER invokes onClosed()
        val stuckHandle = FakeCameraHandle(ownerId = 1L, cameraId = "0", events = events, autoCompleteOnClose = false)
        coordinator.openExclusive { register ->
            events.add("openCamera:0")
            register(stuckHandle)
            stuckHandle
        }

        val t0 = System.nanoTime()
        val nextHandle = coordinator.openExclusive { register ->
            events.add("openCamera:1")
            val h = FakeCameraHandle(ownerId = 1L, cameraId = "1", events = events, autoCompleteOnClose = true)
            register(h)
            h
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals("1", nextHandle.cameraId)
        assertTrue("Should wait roughly closeTimeoutMs before fallback (was ${elapsedMs}ms)", elapsedMs >= 90L)
        assertTrue("Timeout warning should be logged", warnings.any { it.contains("onClosed timeout") })
        assertTrue("Auxiliary resources must still close after timeout", events.contains("closeAux:0"))
        assertTrue("Next camera must open after timeout fallback", events.last() == "openCamera:1")
    }

    @Test
    fun syncPauseCloseDispatchesImmediatelyAndBlocksNextControllerUntilOnClosed() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val coordinator = CameraLifecycleCoordinator(closeTimeoutMs = 1500L)

        // Controller 1 opens camera 0
        val handleFromController1 = FakeCameraHandle(ownerId = 10L, cameraId = "0", events = events, autoCompleteOnClose = false)
        coordinator.openExclusive { register ->
            events.add("openCamera:owner10")
            register(handleFromController1)
            handleFromController1
        }

        // User leaves to Lightbox or hits Home -> ON_PAUSE triggers non-blocking closeImmediatelySync
        assertTrue(coordinator.closeImmediatelySync(ownerId = 10L))
        assertEquals(
            listOf("openCamera:owner10", "stopRepeating:0", "closeSession:0", "closeDevice:0"),
            events.toList(),
        )

        // User immediately re-enters CameraScreen -> fresh Controller 2 (ownerId = 20L) tries to open
        val reopenJob = async(Dispatchers.Default) {
            coordinator.openExclusive { register ->
                events.add("openCamera:owner20")
                val h2 = FakeCameraHandle(ownerId = 20L, cameraId = "0", events = events, autoCompleteOnClose = true)
                register(h2)
                h2
            }
        }
        delay(60L)
        assertFalse(
            "New controller must wait for previous controller's onClosed before calling openCamera",
            events.contains("openCamera:owner20"),
        )

        // Old handle finishes closing
        handleFromController1.completeOnClosed()
        reopenJob.await()

        assertEquals(
            listOf(
                "openCamera:owner10",
                "stopRepeating:0",
                "closeSession:0",
                "closeDevice:0",
                "onClosed:0",
                "closeAux:0",
                "openCamera:owner20",
            ),
            events.toList(),
        )
    }

    @Test
    fun error2TriggersAutomaticBackoffRetryAndRecoversWithoutSurfacingError() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val recordedDelays = mutableListOf<Long>()
        val states = mutableListOf<CameraLifecycleSnapshot>()
        val coordinator = CameraLifecycleCoordinator(
            closeTimeoutMs = 500L,
            retryBackoffMs = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS,
            delayFn = { ms -> recordedDelays.add(ms) },
        )

        var attemptCount = 0
        val result = coordinator.openWithBackoff(
            cameraId = "0",
            isForegroundActive = { true },
            onStateChange = { states.add(it) },
        ) { register ->
            attemptCount++
            val h = FakeCameraHandle(ownerId = 1L, cameraId = "0", events = events, autoCompleteOnClose = true)
            register(h)
            if (attemptCount <= 2) {
                throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE)
            }
            h
        }

        assertTrue("Should succeed on 3rd attempt (retry 2/3)", result.isSuccess)
        assertEquals(3, attemptCount)
        assertEquals(listOf(300L, 600L), recordedDelays)
        assertEquals(CameraLifecycleState.OPEN, states.last().state)
        assertTrue(
            "Must enter RECOVERING instead of ERROR during transient error=2 retries",
            states.none { it.state == CameraLifecycleState.ERROR },
        )
        assertTrue(
            "Should report retry progress (1/3 and 2/3)",
            states.any { it.state == CameraLifecycleState.RECOVERING && it.retryAttempt == 1 && it.maxRetries == 3 } &&
                states.any { it.state == CameraLifecycleState.RECOVERING && it.retryAttempt == 2 && it.maxRetries == 3 },
        )
    }

    @Test
    fun persistentError2ExhaustsAllThreeBackoffsThenTransitionsToError() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val recordedDelays = mutableListOf<Long>()
        val states = mutableListOf<CameraLifecycleSnapshot>()
        val coordinator = CameraLifecycleCoordinator(
            closeTimeoutMs = 500L,
            retryBackoffMs = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS,
            delayFn = { ms -> recordedDelays.add(ms) },
        )

        var attemptCount = 0
        val result = coordinator.openWithBackoff(
            cameraId = "0",
            isForegroundActive = { true },
            onStateChange = { states.add(it) },
        ) { register ->
            attemptCount++
            val h = FakeCameraHandle(ownerId = 1L, cameraId = "0", events = events, autoCompleteOnClose = true)
            register(h)
            throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE)
        }

        assertTrue(result.isFailure)
        assertEquals("Initial open + 3 retries = 4 total attempts", 4, attemptCount)
        assertEquals(listOf(300L, 600L, 1000L), recordedDelays)
        assertEquals(CameraLifecycleState.ERROR, states.last().state)
        assertEquals(CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE, states.last().lastErrorCode)
    }

    @Test
    fun error1AndError4RetryWhileNonRetryableError3FailsImmediately() = runBlocking {
        assertTrue(CameraRetryPolicy.isRetryableErrorCode(CameraRetryPolicy.ERROR_CAMERA_IN_USE))
        assertTrue(CameraRetryPolicy.isRetryableErrorCode(CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE))
        assertTrue(CameraRetryPolicy.isRetryableErrorCode(CameraRetryPolicy.ERROR_CAMERA_DEVICE))
        assertFalse(CameraRetryPolicy.isRetryableErrorCode(CameraRetryPolicy.ERROR_CAMERA_DISABLED))
        assertFalse(CameraRetryPolicy.isRetryableErrorCode(CameraRetryPolicy.ERROR_CAMERA_SERVICE))

        val events = Collections.synchronizedList(mutableListOf<String>())
        val delays1 = mutableListOf<Long>()
        val coord1 = CameraLifecycleCoordinator(delayFn = { delays1.add(it) })
        var tries1 = 0
        val res1 = coord1.openWithBackoff(
            cameraId = "0",
            isForegroundActive = { true },
            onStateChange = {},
        ) { register ->
            tries1++
            val h = FakeCameraHandle(1L, "0", events, autoCompleteOnClose = true)
            register(h)
            if (tries1 == 1) throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_CAMERA_IN_USE)
            if (tries1 == 2) throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_CAMERA_DEVICE)
            h
        }
        assertTrue("error=1 then error=4 should recover on retry 2", res1.isSuccess)
        assertEquals(listOf(300L, 600L), delays1)

        // Non-retryable ERROR_CAMERA_DISABLED (3) should not waste backoff time
        val delays3 = mutableListOf<Long>()
        val coord3 = CameraLifecycleCoordinator(delayFn = { delays3.add(it) })
        var tries3 = 0
        val res3 = coord3.openWithBackoff(
            cameraId = "0",
            isForegroundActive = { true },
            onStateChange = {},
        ) { register ->
            tries3++
            val h = FakeCameraHandle(1L, "0", events, autoCompleteOnClose = true)
            register(h)
            throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_CAMERA_DISABLED)
        }
        assertTrue(res3.isFailure)
        assertEquals(1, tries3)
        assertTrue("Non-retryable error must not delay", delays3.isEmpty())
    }

    @Test
    fun backgroundingDuringRetryBackoffAbortsCleanlyWithoutErrorState() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val states = mutableListOf<CameraLifecycleSnapshot>()
        var foreground = true
        val coordinator = CameraLifecycleCoordinator(
            delayFn = {
                // Simulate user pressing Home during the 300ms backoff sleep
                foreground = false
            },
        )

        var attempts = 0
        val res = coordinator.openWithBackoff(
            cameraId = "0",
            isForegroundActive = { foreground },
            onStateChange = { states.add(it) },
        ) { register ->
            attempts++
            val h = FakeCameraHandle(1L, "0", events, autoCompleteOnClose = true)
            register(h)
            throw CameraHardwareErrorException("0", CameraRetryPolicy.ERROR_MAX_CAMERAS_IN_USE)
        }

        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is CancellationException)
        assertEquals("Should not retry after backgrounding", 1, attempts)
        assertEquals(CameraLifecycleState.CLOSED, states.last().state)
    }

    @Test
    fun cancelledOpenCleansUpPartialHandleAndPropagatesCancellation() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val coordinator = CameraLifecycleCoordinator(closeTimeoutMs = 500L)
        val insideOpen = CompletableDeferred<Unit>()
        val partialHandle = FakeCameraHandle(1L, "2", events, autoCompleteOnClose = true)

        var caughtCancellation = false
        val job = launch(Dispatchers.Default) {
            try {
                coordinator.openExclusive { register ->
                    register(partialHandle)
                    insideOpen.complete(Unit)
                    delay(5000L)
                    partialHandle
                }
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        insideOpen.await()
        job.cancel()
        job.join()

        assertTrue("CancellationException must propagate", caughtCancellation)
        assertTrue("Partially opened handle must be closed on cancellation", events.contains("closeDevice:2"))
        assertTrue("onClosed must be awaited on cancellation cleanup", events.contains("onClosed:2"))
    }

    @Test
    fun lifecycleSnapshotOnlyAllowsHardwareRequestsWhenOpen() {
        for (state in CameraLifecycleState.entries) {
            val snap = CameraLifecycleSnapshot(state = state)
            assertEquals(
                "Only OPEN state may issue hardware requests ($state)",
                state == CameraLifecycleState.OPEN,
                snap.isReadyForRequests,
            )
        }
    }
}
