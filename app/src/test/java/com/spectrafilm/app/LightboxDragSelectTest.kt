/*
 * Vora (com.spectrafilm.app) — Pure JVM unit tests for Lightbox drag-to-select engine. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import com.spectrafilm.app.lightbox.LIGHTBOX_GRID_CONTENT_TYPE_HEADER
import com.spectrafilm.app.lightbox.LIGHTBOX_GRID_CONTENT_TYPE_PHOTO
import com.spectrafilm.app.lightbox.LightboxDragSelectLogic
import com.spectrafilm.app.lightbox.VisibleGridItemBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class LightboxDragSelectTest {

    private val photos = (0 until 12).map { "photo_$it" }

    // -----------------------------------------------------------------------
    // 1. Forward & cross-row downward range selection from unselected anchor
    // -----------------------------------------------------------------------

    @Test
    fun dragFromUnselectedAnchorRightAndDownAcrossRowsSelectsContiguousRange() {
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 1,
                preDragSelection = emptyList(),
            ),
        )
        assertTrue(session.isSelecting)
        assertEquals(1, session.anchorIndex)

        // Same-row rightward drag: photo_1 -> photo_2
        val rightSel = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 2)
        assertEquals(listOf("photo_1", "photo_2"), rightSel)

        // Cross-row downward drag on a 3-column grid: photo_1 (row 0 col 1) -> photo_7 (row 2 col 1)
        val crossRowSel = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 7)
        assertEquals(
            listOf("photo_1", "photo_2", "photo_3", "photo_4", "photo_5", "photo_6", "photo_7"),
            crossRowSel,
        )
    }

    @Test
    fun dragFromUnselectedAnchorUpwardAndLeftSelectsRangeAndPreservesPreDragOrder() {
        val preDrag = listOf("photo_10", "photo_0")
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 5,
                preDragSelection = preDrag,
            ),
        )
        assertTrue(session.isSelecting)

        // Drag upward-left from index 5 to index 2
        val selected = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 2)
        assertEquals(setOf("photo_10", "photo_0", "photo_5", "photo_4", "photo_3", "photo_2"), selected.toSet())
        // Pre-drag order preserved at head (first selected photo remains photo_10 for recipe sync)
        assertEquals(listOf("photo_10", "photo_0"), selected.take(2))
    }

    // -----------------------------------------------------------------------
    // 2. Batch deselection starting from an already-selected anchor
    // -----------------------------------------------------------------------

    @Test
    fun dragFromAlreadySelectedAnchorDeselectsRangeAndKeepsOutsideItems() {
        val preDrag = listOf("photo_0", "photo_2", "photo_3", "photo_4", "photo_5", "photo_8")
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 2,
                preDragSelection = preDrag,
            ),
        )
        assertFalse(session.isSelecting)

        // Drag from index 2 to index 5 -> deselects 2..5, keeps 0 and 8 in original order
        val afterDeselect = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 5)
        assertEquals(listOf("photo_0", "photo_8"), afterDeselect)
    }

    @Test
    fun dragDeselectReverseDirectionFromHigherIndexToLowerIndex() {
        val preDrag = listOf("photo_1", "photo_2", "photo_3", "photo_4", "photo_5")
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 4,
                preDragSelection = preDrag,
            ),
        )
        assertFalse(session.isSelecting)

        val afterDeselect = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 2)
        assertEquals(listOf("photo_1", "photo_5"), afterDeselect)
    }

    // -----------------------------------------------------------------------
    // 3. Overshoot and pull-back smoothly restores preDragSelection
    // -----------------------------------------------------------------------

    @Test
    fun overshootAndPullBackRestoresPreDragSelectionWhileSelecting() {
        // photo_0 and photo_5 were already selected before the drag began
        val preDrag = listOf("photo_0", "photo_5")
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 2,
                preDragSelection = preDrag,
            ),
        )
        assertTrue(session.isSelecting)

        // Overshoot down to index 7: selects 2..7 on top of preDrag
        val overshot = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 7)
        assertEquals(
            setOf("photo_0", "photo_2", "photo_3", "photo_4", "photo_5", "photo_6", "photo_7"),
            overshot.toSet(),
        )

        // Pull back to index 4: photo_6 and photo_7 revert to unselected,
        // while photo_5 (originally in preDrag) MUST stay selected!
        val pulledBack = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 4)
        assertEquals(
            setOf("photo_0", "photo_2", "photo_3", "photo_4", "photo_5"),
            pulledBack.toSet(),
        )

        // Pull further back past anchor to index 1: 3 and 4 revert to unselected, 1..2 become selected
        val crossedAnchor = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 1)
        assertEquals(
            setOf("photo_0", "photo_1", "photo_2", "photo_5"),
            crossedAnchor.toSet(),
        )
    }

    @Test
    fun overshootAndPullBackRestoresPreDragSelectionWhileDeselecting() {
        val preDrag = listOf("photo_1", "photo_2", "photo_3", "photo_4", "photo_5", "photo_6")
        val session = requireNotNull(
            LightboxDragSelectLogic.startSession(
                selectableIds = photos,
                anchorIndex = 2,
                preDragSelection = preDrag,
            ),
        )
        assertFalse(session.isSelecting)

        // Overshoot deselect down to index 6 -> only photo_1 left
        val overshot = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 6)
        assertEquals(listOf("photo_1"), overshot)

        // Pull back to index 3 -> photo_4, photo_5, photo_6 smoothly restore to selected!
        val pulledBack = LightboxDragSelectLogic.computeSelection(photos, session, currentIndex = 3)
        assertEquals(listOf("photo_1", "photo_4", "photo_5", "photo_6"), pulledBack)
    }

    // -----------------------------------------------------------------------
    // 4. Exact hit mapping: contentPadding offset & skipping headers / non-photo items
    // -----------------------------------------------------------------------

    @Test
    fun hitTestSubtractsContentPaddingAndStrictlySkipsDateHeadersAndPlaceholders() {
        // Simulate a 3-column grid with two date sections and an extra unknown placeholder item:
        // Content padding: start = 36px (12dp @ 3x), top = 300px (100dp @ 3x)
        // Row layout in content-space:
        //   header_today:   (0,   0) size 900x90
        //   photo_0:        (0, 100) size 290x380   -> selectable index 0
        //   photo_1:      (305, 100) size 290x380   -> selectable index 1
        //   placeholder:  (610, 100) size 290x380   -> non-photo placeholder (must be skipped!)
        //   header_yest:    (0, 500) size 900x90
        //   photo_2:        (0, 600) size 290x380   -> selectable index 2 (continuous, NOT 4!)
        //   photo_3:      (305, 600) size 290x380   -> selectable index 3
        val visibleItems = listOf(
            VisibleGridItemBounds("header_2026-12-27", LIGHTBOX_GRID_CONTENT_TYPE_HEADER, 0, 0, 900, 90),
            VisibleGridItemBounds("photo_0", LIGHTBOX_GRID_CONTENT_TYPE_PHOTO, 0, 100, 290, 380),
            VisibleGridItemBounds("photo_1", LIGHTBOX_GRID_CONTENT_TYPE_PHOTO, 305, 100, 290, 380),
            VisibleGridItemBounds("promo_slot", "placeholder_banner", 610, 100, 290, 380),
            VisibleGridItemBounds("header_2026-12-26", LIGHTBOX_GRID_CONTENT_TYPE_HEADER, 0, 500, 900, 90),
            VisibleGridItemBounds("photo_2", LIGHTBOX_GRID_CONTENT_TYPE_PHOTO, 0, 600, 290, 380),
            VisibleGridItemBounds("photo_3", LIGHTBOX_GRID_CONTENT_TYPE_PHOTO, 305, 600, 290, 380),
        )
        val selectableIds = listOf("photo_0", "photo_1", "photo_2", "photo_3")
        val indexById = selectableIds.withIndex().associate { it.value to it.index }
        val startPad = 36f
        val topPad = 300f

        // Pointer inside "header_2026-12-27" -> must return null
        assertNull(
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 120f,
                pointerY = topPad + 45f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // Pointer inside "photo_0" -> index 0
        assertEquals(
            0,
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 100f,
                pointerY = topPad + 200f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // Pointer inside unknown placeholder item -> must be skipped (null)
        assertNull(
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 700f,
                pointerY = topPad + 200f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // Pointer inside "header_2026-12-26" -> must return null
        assertNull(
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 200f,
                pointerY = topPad + 540f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // Pointer inside "photo_2" (below second header) -> continuous index 2, NOT grid item index 5
        assertEquals(
            2,
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 50f,
                pointerY = topPad + 650f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // Pointer inside 15px gap between photo_0 (right=290) and photo_1 (left=305) -> null
        assertNull(
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = startPad + 298f,
                pointerY = topPad + 200f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
            ),
        )

        // During active drag with clampHorizontalToContent=true, slight drift into left padding hits col 0
        assertEquals(
            0,
            LightboxDragSelectLogic.hitTestPhotoIndex(
                visibleItems, indexById,
                pointerX = 4f, // inside startPad=36f
                pointerY = topPad + 200f,
                contentStartPaddingPx = startPad,
                contentTopPaddingPx = topPad,
                clampHorizontalToContent = true,
                contentWidthPx = 900f,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // 5. Horizontal trigger conflict-prevention & system back edge exclusion
    // -----------------------------------------------------------------------

    @Test
    fun horizontalDragTriggerRespectsTouchSlopAxisDominanceAndBackGestureEdges() {
        val width = 1080f
        val edge = 72f // 24dp @ 3x
        val slop = 24f

        // Clear horizontal movement inside safe interior -> triggers
        assertTrue(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = 40f, dy = 10f, touchSlopPx = slop,
                startX = 300f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )

        // Vertical dominant movement -> must NOT trigger (leaves scroll/fling to LazyVerticalGrid)
        assertFalse(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = 15f, dy = 40f, touchSlopPx = slop,
                startX = 300f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )

        // Diagonal 45° movement (|dx| == |dy|) -> must NOT trigger
        assertFalse(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = 30f, dy = 30f, touchSlopPx = slop,
                startX = 300f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )

        // Sub-slop micro jitter -> must NOT trigger
        assertFalse(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = 18f, dy = 2f, touchSlopPx = slop,
                startX = 300f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )

        // Left system back gesture edge -> must NOT trigger
        assertFalse(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = 60f, dy = 4f, touchSlopPx = slop,
                startX = 20f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )

        // Right system back gesture edge -> must NOT trigger
        assertFalse(
            LightboxDragSelectLogic.shouldStartHorizontalDragSelect(
                dx = -60f, dy = 4f, touchSlopPx = slop,
                startX = width - 18f, viewportWidthPx = width, edgeExclusionPx = edge,
            ),
        )
    }

    // -----------------------------------------------------------------------
    // 6. Edge auto-scroll velocity curve & haptic debounce gate
    // -----------------------------------------------------------------------

    @Test
    fun edgeAutoScrollVelocityIsZeroInMiddleAndScalesMonotonicallyNearEdges() {
        val hotZone = 168f // 56dp @ 3x
        val topHotZoneBottom = 300f + hotZone // 468
        val bottomHotZoneTop = 2100f - hotZone // 1932
        val minSpd = 450f
        val maxSpd = 3840f

        // Center dead-zone -> strictly 0
        assertEquals(
            0f,
            LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
                pointerY = 1200f,
                topHotZoneBottomPx = topHotZoneBottom,
                bottomHotZoneTopPx = bottomHotZoneTop,
                hotZoneDepthPx = hotZone,
                minSpeedPxPerSec = minSpd,
                maxSpeedPxPerSec = maxSpd,
            ),
            1e-4f,
        )

        // Top hot zone: shallow vs deep -> negative velocity, deeper is faster
        val topShallow = LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
            pointerY = topHotZoneBottom - 20f,
            topHotZoneBottomPx = topHotZoneBottom,
            bottomHotZoneTopPx = bottomHotZoneTop,
            hotZoneDepthPx = hotZone,
            minSpeedPxPerSec = minSpd,
            maxSpeedPxPerSec = maxSpd,
        )
        val topDeep = LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
            pointerY = topHotZoneBottom - hotZone,
            topHotZoneBottomPx = topHotZoneBottom,
            bottomHotZoneTopPx = bottomHotZoneTop,
            hotZoneDepthPx = hotZone,
            minSpeedPxPerSec = minSpd,
            maxSpeedPxPerSec = maxSpd,
        )
        assertTrue("Top hot zone should scroll upward (< 0)", topShallow < 0f)
        assertTrue("Deeper top edge should scroll faster than shallow edge", topDeep < topShallow)
        assertEquals(-maxSpd, topDeep, 1e-2f)

        // Bottom hot zone: shallow vs deep -> positive velocity, deeper is faster
        val bottomShallow = LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
            pointerY = bottomHotZoneTop + 20f,
            topHotZoneBottomPx = topHotZoneBottom,
            bottomHotZoneTopPx = bottomHotZoneTop,
            hotZoneDepthPx = hotZone,
            minSpeedPxPerSec = minSpd,
            maxSpeedPxPerSec = maxSpd,
        )
        val bottomDeep = LightboxDragSelectLogic.computeEdgeAutoScrollSpeedPxPerSec(
            pointerY = bottomHotZoneTop + hotZone,
            topHotZoneBottomPx = topHotZoneBottom,
            bottomHotZoneTopPx = bottomHotZoneTop,
            hotZoneDepthPx = hotZone,
            minSpeedPxPerSec = minSpd,
            maxSpeedPxPerSec = maxSpd,
        )
        assertTrue("Bottom hot zone should scroll downward (> 0)", bottomShallow > 0f)
        assertTrue("Deeper bottom edge should scroll faster than shallow edge", bottomDeep > bottomShallow)
        assertEquals(maxSpd, bottomDeep, 1e-2f)
    }

    @Test
    fun dragSelectHapticDebouncePreventsBlurringRapidCrossings() {
        val lastMs = AtomicLong(0L)
        assertTrue(GrainHaptics.shouldAcceptDebounced(lastMs, 1000L, GrainHaptics.DRAG_SELECT_TICK_DEBOUNCE_MS))
        assertFalse(GrainHaptics.shouldAcceptDebounced(lastMs, 1010L, GrainHaptics.DRAG_SELECT_TICK_DEBOUNCE_MS))
        assertTrue(GrainHaptics.shouldAcceptDebounced(lastMs, 1030L, GrainHaptics.DRAG_SELECT_TICK_DEBOUNCE_MS))
        assertNotNull(LightboxDragSelectLogic.startSession(photos, 0, emptyList()))
        assertNull(LightboxDragSelectLogic.startSession(photos, -1, emptyList()))
        assertNull(LightboxDragSelectLogic.startSession(photos, photos.size, emptyList()))
    }
}
