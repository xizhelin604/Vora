/*
 * Spektrafilm for Android — serialized Camera2 lifecycle state machine & backoff recovery coordinator. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Enforces strict serialization across the entire process:
 *   stopRepeating (safe) -> close CaptureSession -> close CameraDevice -> await onClosed (<= 1500ms) -> openCamera
 * Prevents overlapping openCamera calls (ERROR_MAX_CAMERAS_IN_USE / error=2) across lens switches,
 * foreground/background transitions, and rapid Camera <-> Lightbox/Editor navigation round-trips.
 */
package com.spectrafilm.app.camera

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class CameraLifecycleState {
    CLOSED,
    OPENING,
    OPEN,
    CLOSING,
    RECOVERING,
    ERROR,
    RELEASED,
}

internal data class CameraLifecycleSnapshot(
    val state: CameraLifecycleState = CameraLifecycleState.CLOSED,
    val cameraId: String? = null,
    val retryAttempt: Int = 0,
    val maxRetries: Int = 0,
    val lastErrorCode: Int? = null,
    val lastErrorMessage: String? = null,
) {
    val isReadyForRequests: Boolean get() = state == CameraLifecycleState.OPEN
    val isRecovering: Boolean get() = state == CameraLifecycleState.RECOVERING
    val isError: Boolean get() = state == CameraLifecycleState.ERROR
    val isTransitioning: Boolean
        get() = state == CameraLifecycleState.OPENING ||
            state == CameraLifecycleState.CLOSING ||
            state == CameraLifecycleState.RECOVERING
}

/**
 * Typed exception carrying the exact [android.hardware.camera2.CameraDevice.StateCallback] error code
 * so retry/fallback logic never relies on brittle string parsing.
 */
internal class CameraHardwareErrorException(
    val cameraId: String,
    val errorCode: Int,
    cause: Throwable? = null,
) : IllegalStateException("Camera $cameraId error=$errorCode", cause)

/**
 * Pure-JVM retry & timeout policy for Camera2 device errors.
 */
internal object CameraRetryPolicy {
    // Matches CameraDevice.StateCallback.ERROR_* constants (kept as plain ints for pure-JVM tests).
    const val ERROR_CAMERA_IN_USE = 1
    const val ERROR_MAX_CAMERAS_IN_USE = 2
    const val ERROR_CAMERA_DISABLED = 3
    const val ERROR_CAMERA_DEVICE = 4
    const val ERROR_CAMERA_SERVICE = 5

    const val DEFAULT_CLOSE_TIMEOUT_MS = 1500L
    val DEFAULT_RETRY_BACKOFF_MS: List<Long> = listOf(300L, 600L, 1000L)

    fun isRetryableErrorCode(errorCode: Int): Boolean =
        errorCode == ERROR_CAMERA_IN_USE ||
            errorCode == ERROR_MAX_CAMERAS_IN_USE ||
            errorCode == ERROR_CAMERA_DEVICE

    fun extractErrorCode(throwable: Throwable?): Int? {
        var cur = throwable
        while (cur != null) {
            if (cur is CameraHardwareErrorException) return cur.errorCode
            cur = cur.cause
        }
        return null
    }

    fun isRetryableFailure(throwable: Throwable?): Boolean {
        val code = extractErrorCode(throwable)
        return code != null && isRetryableErrorCode(code)
    }
}

/**
 * Abstraction over a live or in-flight Camera2 device + session handle so the strict
 * "stopRepeating -> closeSession -> closeDevice -> await onClosed" sequence is shared verbatim
 * between Android runtime and deterministic JVM unit tests.
 */
internal interface ManagedCameraHandle {
    val ownerId: Long
    val cameraId: String
    /** Completed when CameraDevice.StateCallback.onClosed() arrives (or immediately if never opened). */
    val closedDeferred: CompletableDeferred<Unit>

    /** Step 1: stop repeating preview requests inside a safe try/catch. */
    fun stopRepeatingSafe()

    /** Step 2: close CameraCaptureSession inside a safe try/catch. */
    fun closeSessionSafe()

    /** Step 3: close CameraDevice inside a safe try/catch. Returns true if a device close was initiated. */
    fun closeDeviceSafe(): Boolean

    /** Step 4: close auxiliary outputs (e.g. ImageReader) inside a safe try/catch. */
    fun closeAuxSafe()
}

/**
 * Process-wide (or test-isolated) serialized Camera2 lifecycle coordinator.
 *
 * Guarantees:
 *  1. At most one open/close transition executes at any instant ([transitionMutex]).
 *  2. Every open waits for all active or previously initiated closes to finish their `onClosed`
 *     callback (with [closeTimeoutMs] fallback to prevent HAL deadlocks).
 *  3. [closeImmediatelySync] can be called from main-thread `onPause`/`onStop`/`onDispose` to
 *     dispatch `stopRepeating -> closeSession -> closeDevice` immediately without blocking the UI
 *     thread, while registering the closing handle so any subsequent `open` still awaits `onClosed`.
 *  4. [openWithBackoff] automatically retries `error=2 / error=1 / error=4` with configurable
 *     backoff delays (`300ms -> 600ms -> 1000ms`) while foreground-active.
 */
internal class CameraLifecycleCoordinator(
    private val closeTimeoutMs: Long = CameraRetryPolicy.DEFAULT_CLOSE_TIMEOUT_MS,
    private val retryBackoffMs: List<Long> = CameraRetryPolicy.DEFAULT_RETRY_BACKOFF_MS,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val onWarn: (String) -> Unit = {},
) {
    private val transitionMutex = Mutex()
    private val handleLock = Any()

    private var activeHandle: ManagedCameraHandle? = null
    private val pendingCloseHandles = ArrayDeque<ManagedCameraHandle>()

    /**
     * Synchronously initiates teardown of the active handle (if owned by [ownerId], or any handle
     * when [ownerId] is null) without blocking the caller thread. The handle is queued into
     * [pendingCloseHandles] so the next serialized open will still await its `onClosed` callback.
     */
    fun closeImmediatelySync(ownerId: Long? = null): Boolean {
        val handle = synchronized(handleLock) {
            val cur = activeHandle ?: return false
            if (ownerId != null && cur.ownerId != ownerId) return false
            activeHandle = null
            pendingCloseHandles.addLast(cur)
            cur
        }
        dispatchOrderedCloseSteps(handle)
        return true
    }

    /**
     * Registers a closing or abandoned handle (e.g. from an interrupted `openCamera` or runtime
     * `onError`) so the next open is forced to wait until its `onClosed` callback completes.
     */
    fun trackPendingClose(handle: ManagedCameraHandle) {
        synchronized(handleLock) {
            if (activeHandle === handle) {
                activeHandle = null
            }
            if (!handle.closedDeferred.isCompleted && pendingCloseHandles.none { it === handle }) {
                pendingCloseHandles.addLast(handle)
            }
        }
    }

    /**
     * Strictly serialized close: acquires [transitionMutex], closes the active handle (if owned by
     * [ownerId] or any when null) in exact order, and suspends until `onClosed` arrives (bounded
     * by [closeTimeoutMs]).
     */
    suspend fun closeExclusive(ownerId: Long? = null) {
        transitionMutex.withLock {
            withContext(NonCancellable) {
                closeAndAwaitPendingLocked(ownerId = ownerId, drainAllPending = true)
            }
        }
    }

    /**
     * Strictly serialized open:
     *  1. Acquires [transitionMutex] (no concurrent `openCamera` is ever possible).
     *  2. Closes any currently active handle and awaits `onClosed` on it plus every previously
     *     initiated closing handle (bounded by [closeTimeoutMs]).
     *  3. Invokes [openBlock] to open and configure the new camera handle.
     *  4. If [openBlock] fails or is cancelled, cleans up any partially opened handle and awaits
     *     its `onClosed` under [NonCancellable] before releasing the mutex.
     */
    suspend fun <T : ManagedCameraHandle> openExclusive(
        registerInFlight: ((ManagedCameraHandle) -> Unit) -> Unit = {},
        openBlock: suspend (registerHandle: (ManagedCameraHandle) -> Unit) -> T,
    ): T = transitionMutex.withLock {
        withContext(NonCancellable) {
            closeAndAwaitPendingLocked(ownerId = null, drainAllPending = true)
        }
        var createdHandle: ManagedCameraHandle? = null
        val register: (ManagedCameraHandle) -> Unit = { handle ->
            createdHandle = handle
            synchronized(handleLock) {
                activeHandle = handle
            }
        }
        registerInFlight(register)
        try {
            val opened = openBlock(register)
            synchronized(handleLock) {
                activeHandle = opened
            }
            opened
        } catch (t: Throwable) {
            val toClose = createdHandle
            withContext(NonCancellable) {
                if (toClose != null) {
                    closeSingleHandleAndAwait(toClose)
                }
                closeAndAwaitPendingLocked(ownerId = null, drainAllPending = true)
            }
            throw t
        }
    }

    /**
     * Executes a serialized open with automatic exponential-like backoff retries for transient
     * camera hardware errors (`ERROR_MAX_CAMERAS_IN_USE (2)`, `ERROR_CAMERA_IN_USE (1)`,
     * `ERROR_CAMERA_DEVICE (4)`).
     *
     * Cancellation is always propagated (never swallowed). If [isForegroundActive] turns false
     * between retries, retries abort cleanly without surfacing a spurious error.
     */
    suspend fun <T : ManagedCameraHandle> openWithBackoff(
        cameraId: String,
        isForegroundActive: () -> Boolean,
        onStateChange: (CameraLifecycleSnapshot) -> Unit,
        openBlock: suspend (registerHandle: (ManagedCameraHandle) -> Unit) -> T,
    ): Result<T> {
        val maxRetries = retryBackoffMs.size
        var lastError: Throwable? = null

        for (attempt in 0..maxRetries) {
            if (!isForegroundActive()) {
                onStateChange(CameraLifecycleSnapshot(state = CameraLifecycleState.CLOSED))
                return Result.failure(CancellationException("Camera foreground inactive before open"))
            }

            if (attempt == 0) {
                onStateChange(
                    CameraLifecycleSnapshot(
                        state = CameraLifecycleState.OPENING,
                        cameraId = cameraId,
                        retryAttempt = 0,
                        maxRetries = maxRetries,
                    ),
                )
            } else {
                val backoffMs = retryBackoffMs[attempt - 1]
                val code = CameraRetryPolicy.extractErrorCode(lastError)
                onStateChange(
                    CameraLifecycleSnapshot(
                        state = CameraLifecycleState.RECOVERING,
                        cameraId = cameraId,
                        retryAttempt = attempt,
                        maxRetries = maxRetries,
                        lastErrorCode = code,
                        lastErrorMessage = lastError?.message,
                    ),
                )
                delayFn(backoffMs)
                if (!isForegroundActive()) {
                    onStateChange(CameraLifecycleSnapshot(state = CameraLifecycleState.CLOSED))
                    return Result.failure(CancellationException("Camera foreground inactive during retry backoff"))
                }
                onStateChange(
                    CameraLifecycleSnapshot(
                        state = CameraLifecycleState.RECOVERING,
                        cameraId = cameraId,
                        retryAttempt = attempt,
                        maxRetries = maxRetries,
                        lastErrorCode = code,
                        lastErrorMessage = lastError?.message,
                    ),
                )
            }

            try {
                val handle = openExclusive(openBlock = openBlock)
                onStateChange(
                    CameraLifecycleSnapshot(
                        state = CameraLifecycleState.OPEN,
                        cameraId = handle.cameraId,
                        retryAttempt = 0,
                        maxRetries = maxRetries,
                    ),
                )
                return Result.success(handle)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                lastError = err
                val retryable = CameraRetryPolicy.isRetryableFailure(err)
                val hasMoreRetries = attempt < maxRetries
                if (!retryable || !hasMoreRetries || !isForegroundActive()) {
                    val code = CameraRetryPolicy.extractErrorCode(err)
                    if (isForegroundActive()) {
                        onStateChange(
                            CameraLifecycleSnapshot(
                                state = CameraLifecycleState.ERROR,
                                cameraId = cameraId,
                                retryAttempt = attempt,
                                maxRetries = maxRetries,
                                lastErrorCode = code,
                                lastErrorMessage = err.message ?: err.javaClass.simpleName,
                            ),
                        )
                    } else {
                        onStateChange(CameraLifecycleSnapshot(state = CameraLifecycleState.CLOSED))
                    }
                    return Result.failure(err)
                }
                onWarn(
                    "VoraCamera transient error on camera=$cameraId " +
                        "(code=${CameraRetryPolicy.extractErrorCode(err)}), " +
                        "scheduling retry ${attempt + 1}/$maxRetries in ${retryBackoffMs[attempt]}ms",
                )
            }
        }

        val finalErr = lastError ?: IllegalStateException("Camera $cameraId open failed")
        onStateChange(
            CameraLifecycleSnapshot(
                state = CameraLifecycleState.ERROR,
                cameraId = cameraId,
                retryAttempt = maxRetries,
                maxRetries = maxRetries,
                lastErrorCode = CameraRetryPolicy.extractErrorCode(finalErr),
                lastErrorMessage = finalErr.message,
            ),
        )
        return Result.failure(finalErr)
    }

    private suspend fun closeAndAwaitPendingLocked(ownerId: Long?, drainAllPending: Boolean) {
        val activeToClose = synchronized(handleLock) {
            val cur = activeHandle
            if (cur != null && (ownerId == null || cur.ownerId == ownerId)) {
                activeHandle = null
                cur
            } else {
                null
            }
        }
        if (activeToClose != null) {
            closeSingleHandleAndAwait(activeToClose)
        }

        if (!drainAllPending) return
        while (true) {
            val nextPending = synchronized(handleLock) {
                if (pendingCloseHandles.isEmpty()) null else pendingCloseHandles.removeFirst()
            } ?: break
            awaitHandleClosed(nextPending)
        }
    }

    private suspend fun closeSingleHandleAndAwait(handle: ManagedCameraHandle) {
        synchronized(handleLock) {
            if (activeHandle === handle) {
                activeHandle = null
            }
        }
        dispatchOrderedCloseSteps(handle)
        awaitHandleClosed(handle)
    }

    private fun dispatchOrderedCloseSteps(handle: ManagedCameraHandle) {
        // Strict ordered release:
        // 1. stopRepeating() (safe try/catch)
        // 2. close CameraCaptureSession
        // 3. close CameraDevice (triggers StateCallback.onClosed)
        // Auxiliary outputs (e.g. ImageReader) are closed after onClosed completes or times out.
        handle.stopRepeatingSafe()
        handle.closeSessionSafe()
        val deviceClosing = handle.closeDeviceSafe()
        if (!deviceClosing) {
            handle.closeAuxSafe()
            if (!handle.closedDeferred.isCompleted) {
                handle.closedDeferred.complete(Unit)
            }
        }
    }

    private suspend fun awaitHandleClosed(handle: ManagedCameraHandle) {
        if (!handle.closedDeferred.isCompleted) {
            val completed = withTimeoutOrNull(closeTimeoutMs) {
                handle.closedDeferred.await()
                true
            } ?: false
            if (!completed) {
                onWarn(
                    "VoraCamera onClosed timeout after ${closeTimeoutMs}ms for camera=${handle.cameraId}; " +
                        "proceeding safely to avoid deadlock",
                )
                // Complete so subsequent waiters don't stall on the same dead handle.
                handle.closedDeferred.complete(Unit)
            }
        }
        handle.closeAuxSafe()
    }

    companion object {
        /**
         * Shared process-wide coordinator so even rapid Camera -> Lightbox -> Camera round-trips
         * that instantiate a fresh [GrainCameraController] still strictly await the previous
         * controller's `onClosed` callback before calling `openCamera`.
         */
        val shared: CameraLifecycleCoordinator = CameraLifecycleCoordinator(
            onWarn = { msg -> runCatching { com.spectrafilm.app.Diag.w(msg) } },
        )
    }
}
