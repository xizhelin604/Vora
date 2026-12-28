/*
 * Vora (com.spectrafilm.app) — Lightbox drag-to-select engine & gesture modifier. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Implements iOS Photos / Google Photos style drag-to-select on the Lightbox LazyVerticalGrid:
 * - Pure range calculation (start session + computeDragSelection) with smooth rollback when
 *   reversing over overshot items, preserving pre-drag selection order (for first-photo recipe sync)
 * - Exact visible-item hit mapping accounting for contentPadding and skipping non-photo headers
 * - Dual triggers without breaking vertical LazyVerticalGrid scroll/fling or system back edge:
 *     1. Long-press on any photo (in or out of selection mode) + immediate drag without lifting
 *     2. Direct horizontal drag (|dx| > |dy| beyond touchSlop, outside 24.dp edge-back zone)
 *        while already in selection mode
 * - Smooth frame-synced (withFrameNanos) edge auto-scroll inside ~56.dp top/bottom hot zones
 * - Crisp debounced linear-motor ticks (PRIMITIVE_LOW_TICK) whenever currentIndex crosses a frame
 */
package com.spectrafilm.app.lightbox

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.GrainHaptics
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

internal const val LIGHTBOX_GRID_CONTENT_TYPE_HEADER = "lightbox_date_header"
internal const val LIGHTBOX_GRID_CONTENT_TYPE_PHOTO = "lightbox_photo_frame"

internal val DRAG_SELECT_EDGE_BACK_EXCLUSION_DP: Dp = 24.dp
internal val DRAG_SELECT_AUTO_SCROLL_HOT_ZONE_DP: Dp = 56.dp
private val DRAG_SELECT_MIN_SCROLL_SPEED_DP_PER_SEC: Dp = 150.dp
private val DRAG_SELECT_MAX_SCROLL_SPEED_DP_PER_SEC: Dp = 1280.dp

/**
 * Immutable snapshot captured at the instant a drag-to-select gesture begins.
 *
 * @property anchorIndex Index of the initial photo inside the ordered selectable photo list.
 * @property isSelecting True when the anchor was unselected (batch-select), false when it was
 *   already selected (batch-deselect).
 * @property preDragSelection Snapshot of selected photo IDs right before this drag started,
 *   preserving selection order (first element drives recipe sync).
 */
internal data class DragSelectSession(
    val anchorIndex: Int,
    val isSelecting: Boolean,
    val preDragSelection: List<String>,
)

/**
 * Pure bounding box representation of a visible item in [LazyGridState.layoutInfo.visibleItemsInfo],
 * decoupled from Compose runtime types for direct JVM unit testing.
 *
 * Coordinates [leftPx] and [topPx] are in the grid's content area coordinate system
 * (matching [LazyGridItemInfo.offset]).
 */
internal data class VisibleGridItemBounds(
    val key: Any,
    val contentType: Any?,
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int,
) {
    val rightPx: Int get() = leftPx + widthPx
    val bottomPx: Int get() = topPx + heightPx
}

internal object LightboxDragSelectLogic {

    /**
     * Creates a [DragSelectSession] from the touched [anchorIndex] and [preDragSelection].
     * Returns null when [anchorIndex] is out of range.
     */
    fun startSession(
        selectableIds: List<String>,
        anchorIndex: Int,
        preDragSelection: List<String>,
    ): DragSelectSession? {
        if (anchorIndex !in selectableIds.indices) return null
        val snapshot = preDragSelection.distinct()
        val anchorId = selectableIds[anchorIndex]
        return DragSelectSession(
            anchorIndex = anchorIndex,
            isSelecting = anchorId !in snapshot,
            preDragSelection = snapshot,
        )
    }

    /**
     * Pure range selection calculation:
     * Starts from [session.preDragSelection] and sets every photo in
     * `min(anchorIndex, currentIndex)..max(anchorIndex, currentIndex)` uniformly to
     * [session.isSelecting].
     *
     * Reversing the finger back over previously visited items automatically restores items
     * outside the active range to their exact pre-drag state in [session.preDragSelection].
     */
    fun computeSelection(
        selectableIds: List<String>,
        session: DragSelectSession,
        currentIndex: Int,
    ): List<String> = computeSelection(
        selectableIds = selectableIds,
        anchorIndex = session.anchorIndex,
        currentIndex = currentIndex,
        isSelecting = session.isSelecting,
        preDragSelection = session.preDragSelection,
    )

    /**
     * Overload accepting explicit parameters for concise callers and unit tests.
     */
    fun computeSelection(
        selectableIds: List<String>,
        anchorIndex: Int,
        currentIndex: Int,
        isSelecting: Boolean,
        preDragSelection: List<String>,
    ): List<String> {
        if (selectableIds.isEmpty() ||
            anchorIndex !in selectableIds.indices ||
            currentIndex !in selectableIds.indices
        ) {
            return preDragSelection.distinct()
        }

        val start = min(anchorIndex, currentIndex)
        val end = max(anchorIndex, currentIndex)

        if (isSelecting) {
            val result = ArrayList<String>(preDragSelection.size + (end - start + 1))
            val seen = HashSet<String>(preDragSelection.size + (end - start + 1))
            for (id in preDragSelection) {
                if (seen.add(id)) result.add(id)
            }
            // Traverse from anchor toward current so when starting from empty selection,
            // the anchor photo stays first (preserving intuitive recipe-sync source).
            if (anchorIndex <= currentIndex) {
                for (i in anchorIndex..currentIndex) {
                    val id = selectableIds[i]
                    if (seen.add(id)) result.add(id)
                }
            } else {
                for (i in anchorIndex downTo currentIndex) {
                    val id = selectableIds[i]
                    if (seen.add(id)) result.add(id)
                }
            }
            return result
        } else {
            val rangeIds = HashSet<String>(end - start + 1)
            for (i in start..end) {
                rangeIds.add(selectableIds[i])
            }
            return preDragSelection.filter { it !in rangeIds }
        }
    }

    /**
     * Maps a pointer coordinate (in the LazyVerticalGrid's own local coordinate space) to the
     * continuous index inside the selectable photo list.
     *
     * Properly subtracts [contentStartPaddingPx] and [contentTopPaddingPx] to enter the
     * LazyGrid item-offset space, and strictly skips any non-photo entries (such as date headers
     * or placeholders whose [VisibleGridItemBounds.contentType] != [LIGHTBOX_GRID_CONTENT_TYPE_PHOTO]
     * or whose key is not present in [selectableIndexById]).
     *
     * When [clampHorizontalToContent] is true (during an active drag), pointers drifting slightly
     * into the horizontal content padding still hit the first/last column smoothly.
     */
    fun hitTestPhotoIndex(
        visibleItems: List<VisibleGridItemBounds>,
        selectableIndexById: Map<String, Int>,
        pointerX: Float,
        pointerY: Float,
        contentStartPaddingPx: Float,
        contentTopPaddingPx: Float,
        clampHorizontalToContent: Boolean = false,
        contentWidthPx: Float = 0f,
    ): Int? {
        if (visibleItems.isEmpty() || selectableIndexById.isEmpty()) return null

        val rawContentX = pointerX - contentStartPaddingPx
        val contentX = if (clampHorizontalToContent && contentWidthPx > 1f) {
            rawContentX.coerceIn(0f, contentWidthPx - 1f)
        } else {
            rawContentX
        }
        val contentY = pointerY - contentTopPaddingPx

        for (item in visibleItems) {
            if (item.contentType != LIGHTBOX_GRID_CONTENT_TYPE_PHOTO) continue
            val photoId = item.key as? String ?: continue
            val photoIndex = selectableIndexById[photoId] ?: continue
            if (contentX >= item.leftPx &&
                contentX < item.rightPx &&
                contentY >= item.topPx &&
                contentY < item.bottomPx
            ) {
                return photoIndex
            }
        }
        return null
    }

    /**
     * Returns true when a gesture start X falls inside the system edge-back gesture exclusion band
     * on either side of the viewport.
     */
    fun isInSystemBackEdge(
        startX: Float,
        viewportWidthPx: Float,
        edgeExclusionPx: Float,
    ): Boolean {
        if (viewportWidthPx <= 0f || edgeExclusionPx <= 0f) return false
        return startX < edgeExclusionPx || startX > viewportWidthPx - edgeExclusionPx
    }

    /**
     * Decides whether pointer movement while already in selection mode should trigger direct
     * horizontal drag-to-select (rather than vertical scrolling or system edge-back).
     */
    fun shouldStartHorizontalDragSelect(
        dx: Float,
        dy: Float,
        touchSlopPx: Float,
        startX: Float,
        viewportWidthPx: Float,
        edgeExclusionPx: Float,
    ): Boolean {
        if (isInSystemBackEdge(startX, viewportWidthPx, edgeExclusionPx)) return false
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (distance <= touchSlopPx) return false
        return abs(dx) > abs(dy)
    }

    /**
     * Computes adaptive vertical auto-scroll velocity (px/sec) when the finger dwells inside the
     * top or bottom edge hot zone during an active drag-to-select gesture.
     *
     * Negative velocity scrolls toward earlier (upper) items; positive velocity scrolls toward
     * later (lower) items; zero means the finger is outside both hot zones.
     */
    fun computeEdgeAutoScrollSpeedPxPerSec(
        pointerY: Float,
        topHotZoneBottomPx: Float,
        bottomHotZoneTopPx: Float,
        hotZoneDepthPx: Float,
        minSpeedPxPerSec: Float,
        maxSpeedPxPerSec: Float,
    ): Float {
        if (hotZoneDepthPx <= 0f || maxSpeedPxPerSec <= 0f) return 0f
        val effectiveTopBottom: Float
        val effectiveBottomTop: Float
        if (topHotZoneBottomPx >= bottomHotZoneTopPx) {
            val mid = (topHotZoneBottomPx + bottomHotZoneTopPx) * 0.5f
            effectiveTopBottom = mid
            effectiveBottomTop = mid
        } else {
            effectiveTopBottom = topHotZoneBottomPx
            effectiveBottomTop = bottomHotZoneTopPx
        }

        return when {
            pointerY < effectiveTopBottom -> {
                val depth = (effectiveTopBottom - pointerY).coerceIn(0f, hotZoneDepthPx)
                val fraction = depth / hotZoneDepthPx
                val eased = 0.25f * fraction + 0.75f * fraction * fraction
                -(minSpeedPxPerSec + (maxSpeedPxPerSec - minSpeedPxPerSec) * eased)
            }
            pointerY > effectiveBottomTop -> {
                val depth = (pointerY - effectiveBottomTop).coerceIn(0f, hotZoneDepthPx)
                val fraction = depth / hotZoneDepthPx
                val eased = 0.25f * fraction + 0.75f * fraction * fraction
                minSpeedPxPerSec + (maxSpeedPxPerSec - minSpeedPxPerSec) * eased
            }
            else -> 0f
        }
    }
}

private sealed interface DragWaitOutcome {
    data object Cancelled : DragWaitOutcome
    data object LongPress : DragWaitOutcome
    data class HorizontalDrag(val triggerChange: PointerInputChange) : DragWaitOutcome
}

private fun LazyGridItemInfo.toBounds(): VisibleGridItemBounds = VisibleGridItemBounds(
    key = key,
    contentType = contentType,
    leftPx = offset.x,
    topPx = offset.y,
    widthPx = size.width,
    heightPx = size.height,
)

/**
 * Attaches Lightbox drag-to-select gesture detection and frame-synced edge auto-scroll to a
 * [androidx.compose.foundation.lazy.grid.LazyVerticalGrid].
 */
internal fun Modifier.lightboxDragToSelect(
    gridState: LazyGridState,
    selectableIds: List<String>,
    selectionMode: Boolean,
    selectedIds: List<String>,
    contentStartPadding: Dp,
    contentEndPadding: Dp,
    contentTopPadding: Dp,
    topHotZoneAnchor: Dp,
    bottomHotZoneInset: Dp,
    onEnterSelectionMode: () -> Unit,
    onSelectedIdsChange: (List<String>) -> Unit,
): Modifier = composed {
    val context = LocalContext.current
    val density = LocalDensity.current

    val currentSelectableIds by rememberUpdatedState(selectableIds)
    val currentSelectionMode by rememberUpdatedState(selectionMode)
    val currentSelectedIds by rememberUpdatedState(selectedIds)
    val currentOnEnterSelectionMode by rememberUpdatedState(onEnterSelectionMode)
    val currentOnSelectedIdsChange by rememberUpdatedState(onSelectedIdsChange)

    val selectableIndexById = remember(selectableIds) {
        HashMap<String, Int>(selectableIds.size * 2).apply {
            selectableIds.forEachIndexed { index, id -> put(id, index) }
        }
    }
    val currentIndexById by rememberUpdatedState(selectableIndexById)

    val startPaddingPx = with(density) { contentStartPadding.toPx() }
    val endPaddingPx = with(density) { contentEndPadding.toPx() }
    val topPaddingPx = with(density) { contentTopPadding.toPx() }
    val topAnchorPx = with(density) { topHotZoneAnchor.toPx() }
    val bottomInsetPx = with(density) { bottomHotZoneInset.toPx() }
    val edgeExclusionPx = with(density) { DRAG_SELECT_EDGE_BACK_EXCLUSION_DP.toPx() }
    val hotZonePx = with(density) { DRAG_SELECT_AUTO_SCROLL_HOT_ZONE_DP.toPx() }
    val minScrollSpeedPx = with(density) { DRAG_SELECT_MIN_SCROLL_SPEED_DP_PER_SEC.toPx() }
    val maxScrollSpeedPx = with(density) { DRAG_SELECT_MAX_SCROLL_SPEED_DP_PER_SEC.toPx() }

    val currentStartPaddingPx by rememberUpdatedState(startPaddingPx)
    val currentEndPaddingPx by rememberUpdatedState(endPaddingPx)
    val currentTopPaddingPx by rememberUpdatedState(topPaddingPx)
    val currentTopAnchorPx by rememberUpdatedState(topAnchorPx)
    val currentBottomInsetPx by rememberUpdatedState(bottomInsetPx)

    var gridSize by remember { mutableStateOf(IntSize.Zero) }
    var activeSession by remember { mutableStateOf<DragSelectSession?>(null) }
    var activePointerPos by remember { mutableStateOf<Offset?>(null) }
    var activeLastIndex by remember { mutableStateOf(-1) }
    var autoScrollArmed by remember { mutableStateOf(false) }

    fun hitTest(pos: Offset, clampHorizontal: Boolean): Int? {
        val layoutInfo = gridState.layoutInfo
        val visibleBounds = layoutInfo.visibleItemsInfo.map { it.toBounds() }
        // Use layoutInfo.beforeContentPadding when non-zero; fall back to measured topPaddingPx.
        val effectiveTopPadding = if (layoutInfo.beforeContentPadding > 0) {
            layoutInfo.beforeContentPadding.toFloat()
        } else {
            currentTopPaddingPx
        }
        val contentWidth = (gridSize.width - currentStartPaddingPx - currentEndPaddingPx).coerceAtLeast(0f)
        return LightboxDragSelectLogic.hitTestPhotoIndex(
            visibleItems = visibleBounds,
            selectableIndexById = currentIndexById,
            pointerX = pos.x,
            pointerY = pos.y,
            contentStartPaddingPx = currentStartPaddingPx,
            contentTopPaddingPx = effectiveTopPadding,
            clampHorizontalToContent = clampHorizontal,
            contentWidthPx = contentWidth,
        )
    }

    fun applyTargetAt(pos: Offset) {
        val session = activeSession ?: return
        val ids = currentSelectableIds
        val hitIndex = hitTest(pos, clampHorizontal = true) ?: return
        if (hitIndex != activeLastIndex) {
            activeLastIndex = hitIndex
            GrainHaptics.dragSelectTick(context)
            currentOnSelectedIdsChange(
                LightboxDragSelectLogic.computeSelection(
                    selectableIds = ids,
                    session = session,
                    currentIndex = hitIndex,
                ),
            )
        }
    }

    // Frame-synced edge auto-scroll while dragging inside the top or bottom ~56.dp hot zones.
    LaunchedEffect(activeSession != null && autoScrollArmed) {
        if (activeSession == null || !autoScrollArmed) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (isActive) {
            val nowNanos = withFrameNanos { it }
            val dtSec = ((nowNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastFrameNanos = nowNanos

            val pos = activePointerPos ?: break
            val heightPx = gridSize.height.toFloat()
            if (heightPx <= 0f) continue

            val topHotZoneBottomPx = currentTopAnchorPx + hotZonePx
            val bottomHotZoneTopPx = (heightPx - currentBottomInsetPx - hotZonePx).coerceAtLeast(0f)
            val speedPxPerSec = LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
                pointerY = pos.y,
                topHotZoneBottomPx = topHotZoneBottomPx,
                bottomHotZoneTopPx = bottomHotZoneTopPx,
                hotZoneDepthPx = hotZonePx,
                minSpeedPxPerSec = minScrollSpeedPx,
                maxSpeedPxPerSec = maxScrollSpeedPx,
            )

            if (speedPxPerSec != 0f && dtSec > 0f) {
                val consumed = gridState.scrollBy(speedPxPerSec * dtSec)
                if (consumed != 0f) {
                    applyTargetAt(pos)
                }
            }
        }
    }

    this
        .onSizeChanged { gridSize = it }
        .pointerInput(gridState) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                val anchorIndex = hitTest(down.position, clampHorizontal = false)
                    ?: return@awaitEachGesture

                val startedInSelection = currentSelectionMode
                val downPos = down.position
                val touchSlop = viewConfiguration.touchSlop
                val longPressTimeout = viewConfiguration.longPressTimeoutMillis
                val viewportWidthPx = size.width.toFloat()

                // Phase 1: Wait without consuming any events so taps, vertical scrolls/flings,
                // and system edge-back gestures remain 100% untouched unless drag-select triggers.
                val outcome: DragWaitOutcome = withTimeoutOrNull(longPressTimeout) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressedCount = event.changes.count { it.pressed }
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed || pressedCount > 1) {
                            return@withTimeoutOrNull DragWaitOutcome.Cancelled
                        }
                        val dx = change.position.x - downPos.x
                        val dy = change.position.y - downPos.y
                        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (dist > touchSlop) {
                            return@withTimeoutOrNull if (startedInSelection &&
                                LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                                    dx = dx,
                                    dy = dy,
                                    touchSlopPx = touchSlop,
                                    startX = downPos.x,
                                    viewportWidthPx = viewportWidthPx,
                                    edgeExclusionPx = edgeExclusionPx,
                                )
                            ) {
                                DragWaitOutcome.HorizontalDrag(change)
                            } else {
                                DragWaitOutcome.Cancelled
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    DragWaitOutcome.Cancelled
                } ?: DragWaitOutcome.LongPress

                // Cancelled early (tap, multi-touch, vertical scroll, or edge-back swipe).
                if (outcome is DragWaitOutcome.Cancelled) return@awaitEachGesture

                val ids = currentSelectableIds
                val preDrag = if (currentSelectionMode) currentSelectedIds else emptyList()
                val session = LightboxDragSelectLogic.startSession(
                    selectableIds = ids,
                    anchorIndex = anchorIndex,
                    preDragSelection = preDrag,
                ) ?: return@awaitEachGesture

                if (!currentSelectionMode) {
                    currentOnEnterSelectionMode()
                }

                // Immediately apply anchor toggle and fire one crisp entry haptic.
                activeSession = session
                activeLastIndex = anchorIndex
                GrainHaptics.selectionTick(context)
                currentOnSelectedIdsChange(
                    LightboxDragSelectLogic.computeSelection(
                        selectableIds = ids,
                        session = session,
                        currentIndex = anchorIndex,
                    ),
                )

                // For long-press, wait for a tiny real finger displacement before arming range
                // expansion & auto-scroll so subtle top-bar height settling never mis-selects.
                var dragMoved = outcome is DragWaitOutcome.HorizontalDrag
                val longPressMoveThresholdPx = touchSlop * 0.5f

                if (outcome is DragWaitOutcome.HorizontalDrag) {
                    outcome.triggerChange.consume()
                    activePointerPos = outcome.triggerChange.position
                    autoScrollArmed = true
                    applyTargetAt(outcome.triggerChange.position)
                } else {
                    activePointerPos = downPos
                    autoScrollArmed = false
                }

                // Phase 2: Own the gesture exclusively until finger lift or cancellation.
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) break

                        val pos = change.position
                        activePointerPos = pos

                        if (!dragMoved) {
                            val moveDist = (pos - downPos).getDistance()
                            if (moveDist > longPressMoveThresholdPx) {
                                dragMoved = true
                                autoScrollArmed = true
                            } else {
                                continue
                            }
                        }
                        applyTargetAt(pos)
                    }
                } finally {
                    activePointerPos = null
                    activeSession = null
                    activeLastIndex = -1
                    autoScrollArmed = false
                }
            }
        }
}
