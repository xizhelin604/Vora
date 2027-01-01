/* Vora — contact sheet invariants. GPLv3. */
package com.spectrafilm.app.contactsheet

import org.junit.Assert.*
import org.junit.Test

class ContactSheetLayoutTest {
    @Test fun freePlacementKeepsRotatedPaperInsideTheTable() {
        for (count in 2..12) for (holes in listOf(true, false)) {
            val style = SheetStyle(true, holes, true, true)
            val base = ScatteredPrints(List(count) { if (it % 2 == 0) .52f else 2.4f }, style, 2)
            for (i in 0 until count) for (angle in listOf(-180f, -92f, 0f, 45f, 180f)) {
                for (x in listOf(-2f, 3f)) {
                    val print = base.place(i, PrintPose(x, 1f - x, 10f, angle))
                    assertTrue(print.cx - print.halfWidth >= 31.99f)
                    assertTrue(print.cx + print.halfWidth <= PRINT_WIDTH - 31.99f)
                    assertTrue(print.cy - print.halfHeight >= 219.99f)
                    assertTrue(print.cy + print.halfHeight <= base.bottom + 36.01f)
                }
            }
        }
    }

    @Test fun pinchUsesFingerPivotAndLayerOrderDrivesHitTesting() {
        val base = ScatteredPrints(List(6) { 1.5f }, SheetStyle(scattered = true), 0)
        val middle = PrintPose(.5f, .5f, .6f, 0f)
        val frame = base.place(0, middle)
        val pose = base.adjust(0, frame, 40f, 20f, 1.5f, 90f, pivotX = frame.cx - 100f)
        val result = base.place(0, pose)
        assertEquals(frame.cx - 60f, result.cx, .01f)
        assertEquals(frame.cy + 170f, result.cy, .01f)
        assertEquals(90f, result.angle, .01f)
        assertEquals(180f, base.adjust(0, result, turn = 90f).angle, .01f)
        val overlapped = PrintArrangement(poses = (0..5).associateWith { middle })
        val front = overlapped.layer(base.drawOrder, 1, true)
        val back = front.layer(front.layers!!, 1, false)
        fun hit(a: PrintArrangement) = SheetLayout(6, false, "", base, a).hit(frame.cx, frame.cy)
        assertEquals(1, hit(front))
        assertNotEquals(1, hit(back))
        assertEquals((0..5).toList(), SheetLayout(6, false, "", arrangement = front).drawOrder)
    }

    @Test fun historyGroupsContinuousChangesAndCanRecoverFromResetAndShuffle() {
        val editor = PrintEditor()
        repeat(40) { editor.preview(1, PrintPose(.4f, .5f, .6f, it.toFloat())) }
        editor.commit()
        val moved = editor.current
        assertEquals(1, editor.history.past.size)
        editor.commit(moved.reset())
        editor.undo()
        assertEquals(moved, editor.current)
        editor.commit(moved.reshuffle())
        assertTrue(editor.history.future.isEmpty())
        editor.undo()
        assertEquals(moved, editor.current)
        editor.redo()
        assertEquals(1, editor.current.variant)
        repeat(60) { editor.commit(editor.current.reshuffle()) }
        assertEquals(32, editor.history.past.size)
    }

    @Test fun scatterKeepsEveryFrameAndItsCodeReachable() {
        for (n in 2..12) for (seed in 0..15) for (fit in listOf(false, true)) for (holes in listOf(false, true)) {
            val style = SheetStyle(sprockets = holes, originalRatio = fit, scattered = true)
            val ratios = List(n) { listOf(.55f, 1.5f, 1f, 2.4f)[(it + seed) % 4] }
            val stack = ScatteredPrints(ratios, style, seed)
            val sheet = SheetLayout(n, holes, "手记", stack)
            assertEquals((0 until n).toList(), sheet.drawOrder.sorted())
            stack.prints.forEachIndexed { i, print ->
                assertTrue(print.cx - print.halfWidth >= 87f)
                assertTrue(print.cx + print.halfWidth <= PRINT_WIDTH - 87f)
                assertTrue(print.cy - print.halfHeight >= 255f)
                assertTrue(print.cy + print.halfHeight <= sheet.printHeight - 219)
                assertEquals(i, sheet.hit(print.cx, print.cy))
                val image = print.image
                fun visible(x: Float, y: Float) {
                    val a = Math.toRadians(print.angle.toDouble())
                    val dx = x - print.cx
                    val dy = y - print.cy
                    val px = print.cx + dx * kotlin.math.cos(a) - dy * kotlin.math.sin(a)
                    val py = print.cy + dy * kotlin.math.cos(a) + dx * kotlin.math.sin(a)
                    assertEquals("n=$n seed=$seed fit=$fit holes=$holes", i, sheet.hit(px.toFloat(), py.toFloat()))
                }
                for (x in listOf(image.x, image.x + .48f * image.w)) {
                    visible(x, image.bottom + .02f * image.w)
                    visible(x, image.bottom + .06f * image.w)
                }
                if (fit) for (x in listOf(image.x, image.right)) {
                    visible(x, image.y)
                    visible(x, image.bottom)
                }
            }
        }
    }

    @Test fun scatterOnlyReshufflesOnRequest() {
        val ratios = List(6) { 1.5f }
        val style = SheetStyle(scattered = true)
        val first = ScatteredPrints(ratios, style, 0)
        assertEquals(first.prints, ScatteredPrints(ratios, style.copy(warm = true), 0).prints)
        assertNotEquals(first.prints, ScatteredPrints(ratios, style, 1).prints)
        assertTrue(first.prints.any { it.angle < 0 } && first.prints.any { it.angle > 0 })
    }

    @Test fun allCountsUseAlignedThreeByTwoSlots() {
        val grids = listOf(1 to 2, 2 to 2, 2 to 2, 2 to 3, 2 to 3, 3 to 3, 3 to 3, 3 to 3, 3 to 4, 3 to 4, 3 to 4)
        grids.forEachIndexed { index, grid ->
            val sheet = SheetLayout(index + 2, false, "")
            assertEquals(grid, sheet.columns to sheet.rows)
            assertEquals(index + 2, sheet.slots.size)
            assertTrue(sheet.holes.isEmpty())
            sheet.slots.forEachIndexed { i, slot ->
                assertEquals(1.5f, slot.w / slot.h, .0001f)
                assertEquals(sheet.slots[i % sheet.columns].x, slot.x)
                assertEquals(sheet.slots[i - i % sheet.columns].y, slot.y)
                assertTrue(slot.right <= PRINT_WIDTH && slot.bottom + EDGE_HEIGHT < sheet.printHeight)
                assertEquals(i, sheet.hit(slot.x + slot.w / 2, slot.y + slot.h / 2))
                assertEquals(-1, sheet.hit(slot.x, slot.bottom + 5))
            }
        }
        for (n in listOf(0, 1, 13)) assertThrows(IllegalArgumentException::class.java) { SheetLayout(n, false, "") }
    }

    @Test fun fitNeverCropsAndFillAlwaysCovers() {
        for (n in 2..12) for (slot in SheetLayout(n, true, "").slots) {
            for ((w, h) in listOf(1 to 1, 3 to 2, 9 to 16, 16 to 9, 1 to 100, 100 to 1)) {
                val dst = slot.image(w, h, true)
                assertTrue(dst.x >= slot.x - .001f && dst.y >= slot.y - .001f)
                assertTrue(dst.right <= slot.right + .001f && dst.bottom <= slot.bottom + .001f)
                assertEquals(w.toFloat() / h, dst.w / dst.h, .001f)
                assertEquals(slot.x + slot.right, dst.x + dst.right, .001f)
                assertEquals(slot.y + slot.bottom, dst.y + dst.bottom, .001f)
                val crop = slot.image(w, h, false)
                assertTrue(crop.w >= slot.w - .001f && crop.h >= slot.h - .001f)
            }
        }
    }

    @Test fun perforationsClearPhotoAndEntireEdgeCodeBand() {
        for (n in 2..12) {
            val layout = SheetLayout(n, true, "")
            assertEquals(layout.columns * layout.rows * 16, layout.holes.size)
            for (hole in layout.holes) {
                assertTrue(hole.x >= MARGIN && hole.right <= PRINT_WIDTH - MARGIN)
                assertTrue(hole.y > 200 && hole.bottom < layout.printHeight - 12)
                for (slot in layout.slots) {
                    assertTrue(hole.bottom <= slot.y - 10 || hole.y >= slot.bottom + EDGE_HEIGHT + 10)
                }
            }
        }
    }

    @Test fun waxIsStableButDistinctAndPressureVaries() {
        val strokes = (0..11).map(::waxStroke)
        assertEquals(12, strokes.distinct().size)
        strokes.forEachIndexed { i, line ->
            assertEquals(line, waxStroke(i))
            assertTrue(line.maxOf { it.pressure } > line.first().pressure * 2)
            assertTrue(line.all { it.x in -.03f..1.03f && it.y in -.03f..1.03f })
        }
    }

    @Test fun cjkAndEmptyNotesUsePaperRules() {
        val chinese = SheetLayout(6, false, "  旅途 Roll 01  ")
        assertTrue(chinese.note.systemFont)
        assertEquals(96f, chinese.note.size)
        assertEquals(0f, chinese.note.spacing)
        val latin = SheetLayout(6, false, "Roll 01")
        assertFalse(latin.note.systemFont)
        assertEquals(100f, latin.note.size)
        assertTrue(SheetLayout(6, false, "   ").printHeight < chinese.printHeight)
        assertEquals(chinese.printHeight, latin.printHeight)
    }
}
