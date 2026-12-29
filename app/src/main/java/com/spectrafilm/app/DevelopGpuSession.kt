/*
 * Spektrafilm for Android — single-threaded GPU develop session & cache lifecycle. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pins offline develop GPU work (warm-up, metering, spectral simulation, thread-local
 * stage-timing readback, and GPU buffer release) onto one dedicated single-threaded
 * executor/dispatcher so:
 *   1. GPU driver thread-local state and C++ thread_local stage timings remain strictly
 *      thread-affine (zero cross-thread GPU context thrashing or EGL_BAD_ACCESS).
 *   2. Compiled Vulkan compute pipelines & VkPipelineCache stay warm across consecutive
 *      develops while large grow-only GPU buffers are safely released between frames and
 *      on background / low-memory trim callbacks, rebuilding lazily on demand.
 */
package com.spectrafilm.app

import android.content.ComponentCallbacks2
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

internal enum class DevelopGpuSessionState {
    IDLE,
    WARM,
    BUFFERS_TRIMMED,
    BACKGROUND_RELEASED,
}

/**
 * Reusable single-threaded GPU session coordinator (instantiable for isolated JVM tests;
 * production code uses the process-wide [DevelopGpuSession] singleton).
 */
internal class DevelopGpuSessionRunner(
    threadName: String = "vora-gpu-develop",
    private val releaseGpuBuffers: () -> Boolean = { SpektraEngineBridge.releaseGpuResources() },
) {
    private val ownerThreadId = AtomicLong(-1L)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                ownerThreadId.set(Thread.currentThread().id)
                runnable.run()
            },
            threadName,
        ).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    val dispatcher: CoroutineDispatcher = executor.asCoroutineDispatcher()

    private val sessionState = AtomicReference(DevelopGpuSessionState.IDLE)
    private val renderCount = AtomicLong(0L)
    private val trimCount = AtomicLong(0L)

    fun state(): DevelopGpuSessionState = sessionState.get()

    fun completedRenders(): Long = renderCount.get()

    fun trimInvocations(): Long = trimCount.get()

    fun isOnGpuThread(): Boolean {
        val owner = ownerThreadId.get()
        return owner > 0L && Thread.currentThread().id == owner
    }

    /**
     * Run [block] strictly on the single GPU develop thread. Marks the session [WARM]
     * on successful execution (supporting automatic on-demand re-warming after background
     * or low-memory buffer releases).
     */
    suspend fun <T> withGpuThread(block: suspend () -> T): T {
        return if (isOnGpuThread()) {
            val result = block()
            sessionState.set(DevelopGpuSessionState.WARM)
            renderCount.incrementAndGet()
            result
        } else {
            withContext(dispatcher) {
                val result = block()
                sessionState.set(DevelopGpuSessionState.WARM)
                renderCount.incrementAndGet()
                result
            }
        }
    }

    /**
     * Release large grow-only GPU buffers on the session thread after a full-res render
     * while keeping compiled Vulkan pipelines and VkPipelineCache hot for the next frame.
     */
    fun trimBuffersAfterRender(reason: String) {
        val work = Runnable {
            val released = runCatching { releaseGpuBuffers() }.getOrElse {
                Diag.w("DevelopGpuSession trim ($reason) failed: ${it.message}")
                false
            }
            if (released || sessionState.get() == DevelopGpuSessionState.WARM) {
                sessionState.set(DevelopGpuSessionState.BUFFERS_TRIMMED)
            }
            trimCount.incrementAndGet()
            if (released) {
                Diag.i("DevelopGpuSession trimmed GPU buffers after $reason (pipelines cached)")
            }
        }
        if (isOnGpuThread()) {
            work.run()
        } else {
            executor.execute(work)
        }
    }

    /**
     * Handle Android background / memory-pressure callbacks safely on the session thread.
     * Releasing grow-only buffers drops GPU memory reservations to 0 while remaining
     * output-neutral; the next [withGpuThread] call recreates buffers lazily on demand.
     */
    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        val isBackground = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        val isLowMemory = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        if (!isBackground && !isLowMemory) return
        val targetState = if (isBackground) {
            DevelopGpuSessionState.BACKGROUND_RELEASED
        } else {
            DevelopGpuSessionState.BUFFERS_TRIMMED
        }
        val work = Runnable {
            runCatching { releaseGpuBuffers() }.onFailure {
                Diag.w("DevelopGpuSession onTrimMemory($level) failed: ${it.message}")
            }
            sessionState.set(targetState)
            trimCount.incrementAndGet()
        }
        if (isOnGpuThread()) {
            work.run()
        } else {
            executor.execute(work)
        }
    }

    /** Shut down test-owned runner cleanly. Never called on the process-wide singleton. */
    internal fun shutdownForTest() {
        executor.shutdown()
    }
}

private object SpektraEngineBridge {
    fun releaseGpuResources(): Boolean = com.spectrafilm.engine.SpektraEngine.releaseGpuResources()
}

internal object DevelopGpuSession {
    private val runner = DevelopGpuSessionRunner()

    val dispatcher: CoroutineDispatcher get() = runner.dispatcher

    fun isOnGpuThread(): Boolean = runner.isOnGpuThread()

    fun state(): DevelopGpuSessionState = runner.state()

    suspend fun <T> withGpuThread(block: suspend () -> T): T = runner.withGpuThread(block)

    fun trimBuffersAfterRender(reason: String) = runner.trimBuffersAfterRender(reason)

    fun onTrimMemory(level: Int) = runner.onTrimMemory(level)
}
