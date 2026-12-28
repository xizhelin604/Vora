/*
 * Spektrafilm for Android — Vora darkroom export frame sheet & persistence tests. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.spectrafilm.engine.ColorSpace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class VoraExportFrameSheetTest {

    @get:Rule(order = 0)
    val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private fun str(id: Int, vararg args: Any) =
        RuntimeEnvironment.getApplication().getString(id, *args)

    private class FakeSettingsStore : SettingsStore {
        override var theme: ThemeMode = ThemeMode.DARK
        override var dynamicColor: Boolean = false
        override var fullScreenEditing: Boolean = true
        override var defaultOutputColorSpace: ColorSpace = ColorSpace.SRGB
        override var previewMaxSize: Int = 640
        override var previewMaxSizeAuto: Boolean = true
        override var draftRenderMaxPx: Int = 384
        override var draftRenderAuto: Boolean = true
        override var defaultFilmProfile: String = ""
        override var defaultPrintProfile: String = ""
        override var exportFormat: ExportFormat = ExportFormat.JPEG
        override var exportQuality: Int = 95
        override var exportKeepGps: Boolean = false
        override var exportBorder: FilmBorder = FilmBorder.NONE
        override var exportFrame: FrameLook = FrameLook()
    }

    @Test
    fun allBuiltInFilmBordersAreExposedAndSelectable() {
        var currentSpec by mutableStateOf(FrameSpec.NONE)
        var confirmed: FrameSpec? = null

        compose.setContent {
            MaterialTheme {
                VoraExportFrameSheet(
                    spec = currentSpec,
                    onSpecChange = { currentSpec = it },
                    previewBitmap = null,
                    frameCaption = null,
                    captionKnown = true,
                    exportFormat = ExportFormat.JPEG,
                    batchCount = 1,
                    onConfirmExport = { confirmed = it },
                    onDismiss = {},
                    inSheet = false,
                )
            }
        }
        compose.waitForIdle()

        // Verify every single built-in FilmBorder style is wired into the sheet.
        for (border in FilmBorder.entries) {
            val tag = "${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${border.name}"
            compose.onNodeWithTag(tag).performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals("Expected $border to be selected", border, currentSpec.style)
        }

        // Switch to INSTANT, enable SHOT_INFO EXIF caption, and confirm single export.
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${FilmBorder.INSTANT.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(CaptionKind.SHOT_INFO.labelRes))
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(CaptionKind.SHOT_INFO, currentSpec.look.caption)

        compose.onNodeWithText(str(R.string.vora_export_action_single)).assertIsDisplayed()
        compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_FRAME_CONFIRM_BUTTON).performClick()
        compose.waitForIdle()

        assertEquals(FilmBorder.INSTANT, confirmed?.style)
        assertEquals(CaptionKind.SHOT_INFO, confirmed?.look?.caption)
    }

    @Test
    fun batchModeShowsCountButtonAndStripEdgeMarkingsToggle() {
        var currentSpec by mutableStateOf(FrameSpec(FilmBorder.STRIP_135))
        var confirmed: FrameSpec? = null

        compose.setContent {
            MaterialTheme {
                VoraExportFrameSheet(
                    spec = currentSpec,
                    onSpecChange = { currentSpec = it },
                    previewBitmap = null,
                    frameCaption = null,
                    captionKnown = false,
                    exportFormat = ExportFormat.PNG,
                    batchCount = 5,
                    onConfirmExport = { confirmed = it },
                    onDismiss = {},
                    inSheet = false,
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText(str(R.string.vora_export_preview_batch_badge, 5)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.vora_export_action_batch, 5)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.frame_markings_show)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(false, currentSpec.look.edgeMarkings)

        compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_FRAME_CONFIRM_BUTTON).performClick()
        compose.waitForIdle()
        assertEquals(FilmBorder.STRIP_135, confirmed?.style)
        assertEquals(false, confirmed?.look?.edgeMarkings)
    }

    @Test
    fun lastSelectedFramePersistsAcrossSessions() {
        val store = FakeSettingsStore()
        assertEquals(FrameSpec.NONE, VoraExportFramePrefs.readLastFrame(store))

        val chosen = FrameSpec(
            style = FilmBorder.GALLERY_MAT,
            look = FrameLook(
                width = 0.14f,
                color = FrameColor.CREAM,
                aspect = FrameAspect.PORTRAIT_4_5,
                caption = CaptionKind.SHOT_INFO,
                captionFont = CaptionFont.SERIF,
            ),
        )
        VoraExportFramePrefs.saveLastFrame(store, chosen)
        assertEquals(chosen, VoraExportFramePrefs.readLastFrame(store))
    }

    @Test
    fun applyFrameReusesFilmBorderGeometryAndLeavesNoneUntouched() {
        val src = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        try {
            val (bare, bareLayout) = VoraExportFramePrefs.applyFrame(src, FrameSpec.NONE, 1, null)
            assertSame(src, bare)
            assertNull(bareLayout)

            val spec = FrameSpec(FilmBorder.INSTANT, FrameLook(caption = CaptionKind.CUSTOM, captionText = "VORA"))
            val (framed, layout) = VoraExportFramePrefs.applyFrame(src, spec, 7, "VORA")
            try {
                assertNotSame(src, framed)
                assertNotNull(layout)
                assertEquals(layout!!.outWidth, framed.width)
                assertEquals(layout.outHeight, framed.height)
                assertTrue(framed.width > src.width && framed.height > src.height)
            } finally {
                if (framed !== src && !framed.isRecycled) framed.recycle()
            }
        } finally {
            if (!src.isRecycled) src.recycle()
        }
    }
}
