/*
 * Spektrafilm for Android — atomic editor preview presentation lock. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Coordinates photo switching, Sidecar restoration, intermediate placeholder gating, and final
 * frame publication across concurrent editor coroutines:
 *   - Every active photo is bound to a `(photoId, generation)` pair; switching or retiring a
 *     source advances `generation` immediately so stale decodes, Sidecar restores, placeholder
 *     renders, and draft/settle callbacks are strictly discarded.
 *   - While a photo's Sidecar is still restoring (`sidecarReady == false`), no preview render or
 *     placeholder look may start with reset default parameters (preventing wrong-preset /
 *     wrong-baselineVersion flashes).
 *   - When the target photo already has a saved developed render cache (`hasSavedFinishedCache`),
 *     intermediate thumbnails and draft frames are barred from overwriting the canvas until the
 *     target `(photoId, generation)` final settled frame arrives for a single atomic swap.
 */
package com.spectrafilm.app

internal data class EditorPreviewLockState(
    val photoId: String? = null,
    val generation: Long = 0L,
    val sidecarReady: Boolean = true,
    val hasSavedFinishedCache: Boolean = false,
    val finalFrameReady: Boolean = false,
    val bound: Boolean = false,
)

internal class EditorPreviewLock(
    private val onStateChanged: (EditorPreviewLockState) -> Unit = {},
) {
    private val lock = Any()
    @Volatile
    private var state = EditorPreviewLockState()

    val current: EditorPreviewLockState
        get() = state

    /**
     * Bind the lock to [photoId]. Re-binding the exact same active [photoId] only refreshes
     * [hasSavedFinishedCache] without bumping [EditorPreviewLockState.generation] or clearing
     * [EditorPreviewLockState.finalFrameReady]. Switching to a different photo (or binding after
     * [invalidate]) advances `generation` and locks the canvas until Sidecar & final render land.
     */
    fun bindSource(
        photoId: String?,
        requiresSidecar: Boolean,
        hasSavedFinishedCache: Boolean,
    ): EditorPreviewLockState {
        val next = synchronized(lock) {
            val cur = state
            if (cur.bound && cur.photoId == photoId) {
                if (cur.hasSavedFinishedCache == hasSavedFinishedCache) return cur
                cur.copy(hasSavedFinishedCache = hasSavedFinishedCache).also { state = it }
            } else {
                EditorPreviewLockState(
                    photoId = photoId,
                    generation = cur.generation + 1L,
                    sidecarReady = !requiresSidecar,
                    hasSavedFinishedCache = hasSavedFinishedCache,
                    finalFrameReady = false,
                    bound = true,
                ).also { state = it }
            }
        }
        onStateChanged(next)
        return next
    }

    /**
     * Immediately invalidate every in-flight coroutine for the departing photo before committing
     * a new source identity or revoking access.
     */
    fun invalidate(): EditorPreviewLockState {
        val next = synchronized(lock) {
            val cur = state
            EditorPreviewLockState(
                photoId = null,
                generation = cur.generation + 1L,
                sidecarReady = false,
                hasSavedFinishedCache = false,
                finalFrameReady = false,
                bound = false,
            ).also { state = it }
        }
        onStateChanged(next)
        return next
    }

    fun isCurrent(photoId: String?, generation: Long): Boolean = synchronized(lock) {
        val cur = state
        cur.bound && cur.photoId == photoId && cur.generation == generation
    }

    /** Mark Sidecar parameters restored for `(photoId, generation)`. Stale callers are ignored. */
    fun markSidecarReady(photoId: String?, generation: Long): Boolean {
        val updated = synchronized(lock) {
            val cur = state
            if (!cur.bound || cur.photoId != photoId || cur.generation != generation) return false
            if (cur.sidecarReady) return true
            cur.copy(sidecarReady = true).also { state = it }
        }
        onStateChanged(updated)
        return true
    }

    /** True only when `(photoId, generation)` is active and its Sidecar has finished loading. */
    fun canStartRender(photoId: String?, generation: Long): Boolean = synchronized(lock) {
        val cur = state
        cur.bound && cur.photoId == photoId && cur.generation == generation && cur.sidecarReady
    }

    /**
     * True when an uncached photo may display a raw/graded open placeholder while awaiting its
     * first final render. Always false when a saved finished cache already backs the canvas.
     */
    fun canPublishIntermediatePlaceholder(photoId: String?, generation: Long): Boolean =
        synchronized(lock) {
            val cur = state
            cur.bound &&
                cur.photoId == photoId &&
                cur.generation == generation &&
                !cur.hasSavedFinishedCache &&
                !cur.finalFrameReady
        }

    /** PlaceholderLook requires both placeholder eligibility and restored Sidecar parameters. */
    fun canRunPlaceholderLook(photoId: String?, generation: Long): Boolean = synchronized(lock) {
        val cur = state
        cur.bound &&
            cur.photoId == photoId &&
            cur.generation == generation &&
            cur.sidecarReady &&
            !cur.hasSavedFinishedCache &&
            !cur.finalFrameReady
    }

    /**
     * Draft passes are only allowed after the photo's initial final frame has landed (so slider
     * drags stay responsive without ever overwriting a locked saved finished photo on open/swipe).
     */
    fun canPublishDraft(photoId: String?, generation: Long): Boolean = synchronized(lock) {
        val cur = state
        cur.bound &&
            cur.photoId == photoId &&
            cur.generation == generation &&
            cur.sidecarReady &&
            cur.finalFrameReady
    }

    /**
     * Atomically authorize publication of the settled final frame for `(photoId, generation)`.
     * Returns false for any stale photo or superseded generation.
     */
    fun tryAcceptFinalFrame(photoId: String?, generation: Long): Boolean {
        val updated = synchronized(lock) {
            val cur = state
            if (!cur.bound || cur.photoId != photoId || cur.generation != generation || !cur.sidecarReady) {
                return false
            }
            if (cur.finalFrameReady) return true
            cur.copy(finalFrameReady = true).also { state = it }
        }
        onStateChanged(updated)
        return true
    }
}
