/* Vora — contact sheet interaction tests. GPLv3. */
package com.spectrafilm.app.contactsheet

import android.graphics.Bitmap
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.net.toUri
import com.spectrafilm.app.ComposeHostActivityRule
import com.spectrafilm.app.R
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.lightbox.LightboxSelectionBottomBar
import dev.chrisbanes.haze.rememberHazeState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContactSheetUiTest {
    @get:Rule(order = 0) val host = ComposeHostActivityRule()
    @get:Rule(order = 1) val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun dockOnlyOffersPrintableCounts() {
        val count = mutableIntStateOf(1)
        var clicks = 0
        compose.setContent {
            LightboxSelectionBottomBar(rememberHazeState(), count.intValue, false,
                onEdit = {}, onExport = {}, onDelete = {}, onSheet = { clicks++ })
        }
        val action = compose.onNodeWithText(app.getString(R.string.cs_action))
        action.assertDoesNotExist()
        for (n in listOf(2, 12)) {
            compose.runOnIdle { count.intValue = n }
            action.assertIsDisplayed().performClick()
        }
        compose.runOnIdle { count.intValue = 13 }
        action.assertDoesNotExist()
        assertEquals(2, clicks)
    }

    private fun frame(i: Int) = app.getString(R.string.cs_toggle, i)

    private fun loadSheet() {
        val file = File(app.cacheDir, "sheet-fixture.png")
        val bmp = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        CaptureFilmRoll.resetInMemoryForTest()
        val ids = (1..6).map { "sheet-$it" }
        ids.forEach { id ->
            CaptureFilmRoll.upsert(app, CapturedPhotoRecord(
                id, file.toUri().toString(), file.name, false, "", 0, 0, DevelopStatus.READY,
            ))
        }
        compose.setContent { ContactSheetScreen(ids, false) {} }
        compose.waitUntil(10000) {
            compose.onAllNodesWithContentDescription(frame(1)).fetchSemanticsNodes().isNotEmpty()
        }
        file.delete()
    }

    @Test fun movePinchTwistAndReorderWithoutMarking() {
        loadSheet()
        fun action(id: Int) = compose.onNodeWithText(app.getString(id))
        fun button(id: Int) = compose.onNodeWithContentDescription(app.getString(id))
        action(R.string.cs_free).performClick()
        val second = compose.onNodeWithContentDescription(app.getString(R.string.cs_select, 2))
        fun bounds() = second.fetchSemanticsNode().boundsInRoot
        val original = bounds()
        second.performTouchInput {
            down(center)
            moveBy(Offset(-50f, 70f))
            moveBy(Offset(-12f, 15f))
            up()
        }
        second.assertIsOn()
        val moved = bounds()
        check(moved.center.x < original.center.x && moved.center.y > original.center.y)
        button(R.string.cs_undo).performClick()
        assertEquals(original, bounds())
        button(R.string.cs_redo).performClick()
        assertEquals(moved, bounds())
        second.performTouchInput {
            down(0, center - Offset(30f, 0f))
            down(1, center + Offset(30f, 0f))
            updatePointerTo(0, center - Offset(45f, 12f))
            updatePointerTo(1, center + Offset(45f, 12f))
            move()
            up(1)
            up(0)
        }
        check(bounds().width > moved.width * 1.15f)
        action(R.string.cs_straighten).performClick().assertIsNotEnabled()
        action(R.string.cs_back).performClick().assertIsNotEnabled()
        compose.onNodeWithText(app.getString(R.string.cs_number, 1)).performClick()
        compose.onNodeWithText(app.getString(R.string.cs_number, 2)).performClick()
        action(R.string.cs_front).performClick().assertIsNotEnabled()
        val custom = bounds()
        action(R.string.cs_reset).performClick()
        assertEquals(original, bounds())
        button(R.string.cs_undo).performClick()
        assertEquals(custom, bounds())
        action(R.string.cs_done).performClick()
        action(R.string.cs_hint).assertExists()
        compose.onNodeWithContentDescription(frame(2)).assertIsOff().performClick().assertIsOn()
        action(R.string.cs_grid).performClick()
        action(R.string.cs_free).performClick()
        assertEquals(custom, bounds())
        CaptureFilmRoll.resetInMemoryForTest()
    }

    @Test fun multipleMarksSurviveStyleAndNoteUpdatesWithoutReopeningSources() {
        loadSheet()
        val first = compose.onNodeWithContentDescription(frame(1))
        val last = compose.onNodeWithContentDescription(frame(6))
        first.assertIsDisplayed().performClick()
        last.assertIsDisplayed().performClick()
        for (option in listOf(R.string.cs_warm, R.string.cs_sprockets, R.string.cs_ratio)) {
            compose.onNodeWithText(app.getString(option)).performClick()
        }
        compose.onNodeWithText(app.getString(R.string.cs_scatter)).performClick()
        compose.onNodeWithText(app.getString(R.string.cs_rearrange)).assertIsDisplayed().performClick()
        first.assertIsOn()
        last.assertIsOn()
        compose.onNodeWithText(app.getString(R.string.cs_grid)).performClick()
        compose.onNodeWithText(app.getString(R.string.cs_rearrange)).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("Roll 01")
        first.assertIsOn().performClick().assertIsOff()
        last.assertIsOn()
        compose.onNodeWithText(app.getString(R.string.cs_clear)).performClick()
        last.assertIsOff()
        compose.onNodeWithText(app.getString(R.string.cs_hint)).assertIsDisplayed()
        CaptureFilmRoll.resetInMemoryForTest()
    }
}
