/*
 * Vora (com.spectrafilm.app) — Robolectric Compose integration tests for Lightbox drag-to-select. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Verifies real LazyVerticalGrid layout coordinates (contentPadding start/top + GridItemSpan headers),
 * long-press drag-to-select, selection-mode horizontal drag-to-select/deselect, vertical scroll
 * non-interference, and 24.dp edge-back exclusion.
 */
package com.spectrafilm.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.lightbox.LIGHTBOX_GRID_CONTENT_TYPE_HEADER
import com.spectrafilm.app.lightbox.LIGHTBOX_GRID_CONTENT_TYPE_PHOTO
import com.spectrafilm.app.lightbox.lightboxDragToSelect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class LightboxDragSelectUiTest {

    @get:Rule(order = 0)
    val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private class Harness {
        var selectionMode by mutableStateOf(false)
        var selectedIds by mutableStateOf<List<String>>(emptyList())
        val clickedIds = mutableListOf<String>()
        lateinit var gridState: LazyGridState
    }

    private fun mountGrid(
        initialSelectionMode: Boolean = false,
        initialSelected: List<String> = emptyList(),
    ): Harness {
        val harness = Harness().apply {
            selectionMode = initialSelectionMode
            selectedIds = initialSelected
        }
        val sec1 = (0 until 6).map { "p_$it" }
        val sec2 = (6 until 24).map { "p_$it" }
        val allSelectable = sec1 + sec2

        compose.setContent {
            val state = rememberLazyGridState()
            harness.gridState = state
            LazyVerticalGrid(
                state = state,
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("drag_grid")
                    .lightboxDragToSelect(
                        gridState = state,
                        selectableIds = allSelectable,
                        selectionMode = harness.selectionMode,
                        selectedIds = harness.selectedIds,
                        contentStartPadding = 12.dp,
                        contentEndPadding = 12.dp,
                        contentTopPadding = 108.dp,
                        topHotZoneAnchor = 104.dp,
                        bottomHotZoneInset = 86.dp,
                        onEnterSelectionMode = { harness.selectionMode = true },
                        onSelectedIdsChange = { harness.selectedIds = it },
                    ),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 108.dp, bottom = 112.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(
                    key = "header_today",
                    span = { GridItemSpan(maxLineSpan) },
                    contentType = LIGHTBOX_GRID_CONTENT_TYPE_HEADER,
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(36.dp).testTag("header_today")) {
                        Text("今天")
                    }
                }
                items(
                    items = sec1,
                    key = { it },
                    contentType = { LIGHTBOX_GRID_CONTENT_TYPE_PHOTO },
                ) { id ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(3f / 4f)
                            .testTag(id)
                            .clickable { harness.clickedIds.add(id) },
                    )
                }
                item(
                    key = "header_yesterday",
                    span = { GridItemSpan(maxLineSpan) },
                    contentType = LIGHTBOX_GRID_CONTENT_TYPE_HEADER,
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(36.dp).testTag("header_yesterday")) {
                        Text("昨天")
                    }
                }
                items(
                    items = sec2,
                    key = { it },
                    contentType = { LIGHTBOX_GRID_CONTENT_TYPE_PHOTO },
                ) { id ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(3f / 4f)
                            .testTag(id)
                            .clickable { harness.clickedIds.add(id) },
                    )
                }
            }
        }
        compose.waitForIdle()
        return harness
    }

    private fun centerInGrid(tag: String): Offset {
        val gridBounds = compose.onNodeWithTag("drag_grid").getUnclippedBoundsInRoot()
        val itemBounds = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val density = compose.density
        val cx = with(density) { ((itemBounds.left + itemBounds.right) / 2f - gridBounds.left).toPx() }
        val cy = with(density) { ((itemBounds.top + itemBounds.bottom) / 2f - gridBounds.top).toPx() }
        return Offset(cx, cy)
    }

    @Test
    fun longPressAndDragAcrossHeaderSelectsRangeAndPullBackRestores() {
        val harness = mountGrid(initialSelectionMode = false)
        val p1 = centerInGrid("p_1")
        val p4 = centerInGrid("p_4")
        val p7 = centerInGrid("p_7") // across header_yesterday into section 2!

        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p1)
            advanceEventTime(650L) // exceed longPressTimeout
            moveTo(p4)
            advanceEventTime(32L)
            moveTo(p7)
            advanceEventTime(32L)
            // Pull back from p7 to p4 -> p5..p7 must smoothly revert to unselected
            moveTo(p4)
            advanceEventTime(32L)
            up()
        }
        compose.waitForIdle()

        assertTrue("Should remain in selection mode after drag release", harness.selectionMode)
        assertEquals(listOf("p_1", "p_2", "p_3", "p_4"), harness.selectedIds)
        assertTrue("Long-press drag must not also fire normal onClick", harness.clickedIds.isEmpty())
    }

    @Test
    fun selectionModeHorizontalDragDeselectsWhileVerticalSwipeScrollsGrid() {
        val harness = mountGrid(
            initialSelectionMode = true,
            initialSelected = listOf("p_0", "p_1", "p_2", "p_3", "p_4"),
        )
        val p1 = centerInGrid("p_1")
        val p2 = centerInGrid("p_2")

        // 1. Horizontal drag starting on already-selected p_1 -> p_2 batch-deselects p_1 and p_2
        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p1)
            advanceEventTime(16L)
            moveTo(Offset(p1.x + 60f, p1.y))
            advanceEventTime(16L)
            moveTo(p2)
            advanceEventTime(16L)
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf("p_0", "p_3", "p_4"), harness.selectedIds)

        // 2. Vertical drag in selection mode -> must scroll LazyVerticalGrid, NOT alter selection
        val beforeScroll = harness.gridState.firstVisibleItemIndex to harness.gridState.firstVisibleItemScrollOffset
        val p4 = centerInGrid("p_4")
        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p4)
            advanceEventTime(16L)
            moveTo(Offset(p4.x, p4.y - 360f))
            advanceEventTime(32L)
            up()
        }
        compose.waitForIdle()
        val afterScroll = harness.gridState.firstVisibleItemIndex to harness.gridState.firstVisibleItemScrollOffset
        assertTrue(
            "Vertical swipe must scroll the grid instead of being hijacked by drag-select",
            afterScroll.first > beforeScroll.first || afterScroll.second > beforeScroll.second,
        )
        assertEquals(listOf("p_0", "p_3", "p_4"), harness.selectedIds)
    }

    @Test
    fun horizontalDragFromLeftSystemBackEdgeIsIgnored() {
        val harness = mountGrid(
            initialSelectionMode = true,
            initialSelected = emptyList(),
        )
        val p0 = centerInGrid("p_0")
        val p1 = centerInGrid("p_1")
        val leftEdgeX = with(compose.density) { 14.dp.toPx() } // inside 24.dp edge-back zone

        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(Offset(leftEdgeX, p0.y))
            advanceEventTime(16L)
            moveTo(p1)
            advanceEventTime(16L)
            up()
        }
        compose.waitForIdle()

        assertTrue(
            "Horizontal drag starting inside left 24.dp edge-back zone must not hijack gesture",
            harness.selectedIds.isEmpty(),
        )
    }

    @Test
    fun normalTapStillTriggersClickOutsideSelectionMode() {
        val harness = mountGrid(initialSelectionMode = false)
        val p2 = centerInGrid("p_2")

        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p2)
            advanceEventTime(60L)
            up()
        }
        compose.waitForIdle()

        assertFalse(harness.selectionMode)
        assertEquals(listOf("p_2"), harness.clickedIds)
    }

    @Test
    fun longPressWithoutDraggingSelectsAnchorAndDoesNotFireClick() {
        val harness = mountGrid(initialSelectionMode = false)
        val p1 = centerInGrid("p_1")

        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p1)
            advanceEventTime(650L)
            up()
        }
        compose.waitForIdle()

        assertTrue(harness.selectionMode)
        assertEquals(listOf("p_1"), harness.selectedIds)
        assertTrue("Long-press lift must not fire onClick", harness.clickedIds.isEmpty())
    }

    @Test
    fun hitTestAlignsPixelAccuratelyWithCardEdgesIncludingContentPadding() {
        val harness = mountGrid(initialSelectionMode = false)
        val gridBounds = compose.onNodeWithTag("drag_grid").getUnclippedBoundsInRoot()
        val p0Bounds = compose.onNodeWithTag("p_0").getUnclippedBoundsInRoot()
        val p2Bounds = compose.onNodeWithTag("p_2").getUnclippedBoundsInRoot()
        val density = compose.density

        // Touch near the top-left inner corner of p_0 (left + 2dp, top + 2dp) and drag to
        // the bottom-right inner corner of p_2 (right - 2dp, bottom - 2dp).
        // If contentStartPadding or contentTopPadding were double-subtracted or omitted,
        // either edge would miss by 12dp / 108dp!
        val p0TopLeft = with(density) {
            Offset(
                x = (p0Bounds.left - gridBounds.left + 2.dp).toPx(),
                y = (p0Bounds.top - gridBounds.top + 2.dp).toPx(),
            )
        }
        val p2BottomRight = with(density) {
            Offset(
                x = (p2Bounds.right - gridBounds.left - 2.dp).toPx(),
                y = (p2Bounds.bottom - gridBounds.top - 2.dp).toPx(),
            )
        }

        compose.onNodeWithTag("drag_grid").performTouchInput {
            down(p0TopLeft)
            advanceEventTime(650L)
            moveTo(p2BottomRight)
            advanceEventTime(32L)
            up()
        }
        compose.waitForIdle()

        assertTrue(harness.selectionMode)
        assertEquals(listOf("p_0", "p_1", "p_2"), harness.selectedIds)
    }

    @Test
    fun edgeHotZoneAutoScrollsGridAndExtendsSelectionDuringDrag() {
        val harness = mountGrid(initialSelectionMode = true, initialSelected = emptyList())
        val gridBounds = compose.onNodeWithTag("drag_grid").getUnclippedBoundsInRoot()
        val p1 = centerInGrid("p_1")
        val p2 = centerInGrid("p_2")
        val bottomHotZoneY = with(compose.density) {
            (gridBounds.bottom - gridBounds.top - 96.dp).toPx() // inside bottom 56.dp hot zone above 86.dp bottom dock
        }
        val middleSafeY = with(compose.density) {
            ((gridBounds.bottom - gridBounds.top) * 0.5f).toPx()
        }

        val initialScrollIndex = harness.gridState.firstVisibleItemIndex
        val initialScrollOffset = harness.gridState.firstVisibleItemScrollOffset

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("drag_grid").performTouchInput {
                down(p1)
                advanceEventTime(16L)
                // Trigger horizontal drag-select first
                moveTo(p2)
                advanceEventTime(16L)
                // Move pointer into bottom hot zone
                moveTo(Offset(p2.x, bottomHotZoneY))
            }
            repeat(24) {
                compose.mainClock.advanceTimeBy(16L)
            }

            val scrolledIndex = harness.gridState.firstVisibleItemIndex
            val scrolledOffset = harness.gridState.firstVisibleItemScrollOffset
            val scrolledDown = scrolledIndex > initialScrollIndex ||
                (scrolledIndex == initialScrollIndex && scrolledOffset > initialScrollOffset)
            assertTrue("Holding finger in bottom hot zone should auto-scroll grid downward", scrolledDown)
            assertTrue(
                "Auto-scrolling during drag should extend selection beyond initial visible rows",
                harness.selectedIds.size > 6,
            )

            // Moving finger back out of the hot zone must stop scrolling immediately
            compose.onNodeWithTag("drag_grid").performTouchInput {
                moveTo(Offset(p2.x, middleSafeY))
            }
            compose.mainClock.advanceTimeBy(16L)
            val frozenIndex = harness.gridState.firstVisibleItemIndex
            val frozenOffset = harness.gridState.firstVisibleItemScrollOffset
            repeat(10) {
                compose.mainClock.advanceTimeBy(16L)
            }
            assertEquals(frozenIndex, harness.gridState.firstVisibleItemIndex)
            assertEquals(frozenOffset, harness.gridState.firstVisibleItemScrollOffset)

            // Release finger -> ends drag cleanly while staying in selection mode
            compose.onNodeWithTag("drag_grid").performTouchInput {
                up()
            }
            compose.mainClock.advanceTimeBy(32L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        assertTrue(harness.selectionMode)
    }
}
