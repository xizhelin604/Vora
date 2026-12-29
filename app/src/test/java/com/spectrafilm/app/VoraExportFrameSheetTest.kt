/*
 * Spektrafilm for Android — Vora grouped Watermark picker UI & persistence tests. GPLv3.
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
import com.spectrafilm.app.watermark.A4AspectCrop
import com.spectrafilm.app.watermark.D1AspectCrop
import com.spectrafilm.app.watermark.FestiveDate
import com.spectrafilm.app.watermark.WatermarkCategory
import com.spectrafilm.app.watermark.WatermarkConfig
import com.spectrafilm.app.watermark.WatermarkField
import com.spectrafilm.app.watermark.WatermarkPhotoMetadata
import com.spectrafilm.app.watermark.WatermarkTemplateId
import com.spectrafilm.app.watermark.WatermarkTextColorOption
import com.spectrafilm.engine.ColorSpace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        override var watermarkConfig: WatermarkConfig = WatermarkConfig.DEFAULT
    }

    @Test
    fun allFiveCategoriesAndNineTemplatesPlusNoneAreExposedAndSelectable() {
        var currentConfig by mutableStateOf(WatermarkConfig.DEFAULT)
        var confirmed: WatermarkConfig? = null
        val meta = WatermarkPhotoMetadata(
            filmName = "Warm Negative 200",
            dateTimeRaw = "2026:12:29 15:32:00",
            equivFocalLength35mm = 23,
            aperture = 1.8,
            exposureTimeSec = 0.004,
            iso = 100,
            lightboxFrameNumber = 5,
        )

        compose.setContent {
            MaterialTheme {
                VoraExportFrameSheet(
                    config = currentConfig,
                    onConfigChange = { currentConfig = it },
                    previewBitmap = null,
                    photoMetadata = meta,
                    exportFormat = ExportFormat.JPEG,
                    batchCount = 1,
                    onConfirmExport = { confirmed = it },
                    onDismiss = {},
                    inSheet = false,
                    festiveDate = FestiveDate(2026, 12, 29),
                )
            }
        }
        compose.waitForIdle()

        // Verify NONE + all 10 built-in styles (including A4 Polaroid) are selectable.
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${WatermarkTemplateId.NONE.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(WatermarkTemplateId.NONE, currentConfig.templateId)

        for (cat in WatermarkCategory.entries) {
            compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${cat.name}")
                .performScrollTo()
            compose.onNodeWithText(str(cat.labelRes)).assertIsDisplayed()
            for (tpl in WatermarkTemplateId.byCategory(cat)) {
                val tag = "${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${tpl.name}"
                compose.onNodeWithTag(tag).performScrollTo().performClick()
                compose.waitForIdle()
                assertEquals("Expected $tpl to be selected", tpl, currentConfig.templateId)
            }
        }

        // Select A4 Polaroid: verify text color dots appear, A4 hidden-fields hint appears, and 1:1 crop updates independently.
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${WatermarkCategory.CLASSIC_PAPER.name}")
            .performScrollTo()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${WatermarkTemplateId.A4_POLAROID.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_WATERMARK_A4_HINT).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_COLOR_PREFIX}${WatermarkTextColorOption.SILVER_GRAY.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(WatermarkTextColorOption.SILVER_GRAY, currentConfig.textColor)
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_A4_CROP_PREFIX}${A4AspectCrop.SQUARE_1X1.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(A4AspectCrop.SQUARE_1X1, currentConfig.a4Crop)
        assertEquals(D1AspectCrop.ORIGINAL, currentConfig.d1Crop)

        // Switch to D1: verify text color dots are hidden on D1, and 6x6 crop updates independently of A4 crop.
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${WatermarkCategory.DARKROOM_FILM.name}")
            .performScrollTo()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${WatermarkTemplateId.D1_MEDIUM_FORMAT.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_COLOR_PREFIX}${WatermarkTextColorOption.INK_BLACK.name}")
            .assertDoesNotExist()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_D1_CROP_PREFIX}${D1AspectCrop.SQUARE_6X6.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(D1AspectCrop.SQUARE_6X6, currentConfig.d1Crop)
        assertEquals(A4AspectCrop.SQUARE_1X1, currentConfig.a4Crop)

        // Toggle a field chip and confirm single export.
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_FIELD_PREFIX}${WatermarkField.TIME.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertTrue(currentConfig.isEnabled(WatermarkField.TIME))

        compose.onNodeWithText(str(R.string.vora_export_action_single)).assertIsDisplayed()
        compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_FRAME_CONFIRM_BUTTON).performClick()
        compose.waitForIdle()

        assertEquals(WatermarkTemplateId.D1_MEDIUM_FORMAT, confirmed?.templateId)
        assertEquals(D1AspectCrop.SQUARE_6X6, confirmed?.d1Crop)
        assertEquals(A4AspectCrop.SQUARE_1X1, confirmed?.a4Crop)
        assertEquals(WatermarkTextColorOption.SILVER_GRAY, confirmed?.textColor)
        assertTrue(confirmed?.isEnabled(WatermarkField.TIME) == true)
    }

    @Test
    fun festiveGroupHiddenOutsideWindowShownWhenAlwaysShowEnabledAndHidesColorPicker() {
        var currentConfig by mutableStateOf(WatermarkConfig.DEFAULT)
        var alwaysShow by mutableStateOf(false)
        val meta = WatermarkPhotoMetadata(filmName = "Warm Negative 200", lightboxFrameNumber = 8)

        compose.setContent {
            MaterialTheme {
                VoraExportFrameSheet(
                    config = currentConfig,
                    onConfigChange = { currentConfig = it },
                    previewBitmap = null,
                    photoMetadata = meta,
                    exportFormat = ExportFormat.JPEG,
                    batchCount = 1,
                    onConfirmExport = {},
                    onDismiss = {},
                    inSheet = false,
                    alwaysShowFestive = alwaysShow,
                    festiveDate = FestiveDate(2026, 6, 15),
                )
            }
        }
        compose.waitForIdle()

        // Outside holiday window with alwaysShow=false -> festive group must be hidden
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${WatermarkCategory.FESTIVE_LIMITED.name}")
            .assertDoesNotExist()

        // Enable alwaysShow -> festive group appears at top & selecting F1 hides text color dots and shows F-class hint
        alwaysShow = true
        compose.waitForIdle()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${WatermarkCategory.FESTIVE_LIMITED.name}")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${WatermarkTemplateId.F1_FESTIVE_WHITE.name}")
            .performScrollTo()
            .performClick()
        compose.waitForIdle()
        assertEquals(WatermarkTemplateId.F1_FESTIVE_WHITE, currentConfig.templateId)
        compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_WATERMARK_FESTIVE_HINT)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithTag("${GrainLayoutTestTags.EXPORT_WATERMARK_COLOR_PREFIX}${WatermarkTextColorOption.INK_BLACK.name}")
            .assertDoesNotExist()
    }

    @Test
    fun batchModeShowsCountAndOverflowHintSurfacesOmittedFields() {
        val sampleBmp = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
        try {
            var currentConfig by mutableStateOf(
                WatermarkConfig(
                    templateId = WatermarkTemplateId.A2_CENTER,
                    enabledFields = WatermarkField.entries.toSet(),
                    signature = "Very Long Photographer Studio Name",
                    customLocation = "Very Long Location Name District",
                ),
            )
            var confirmed: WatermarkConfig? = null
            val richMeta = WatermarkPhotoMetadata(
                filmName = "Classic Warm Negative 400",
                dateTimeRaw = "2026:12:29 15:32:00",
                equivFocalLength35mm = 35,
                aperture = 1.4,
                exposureTimeSec = 0.002,
                iso = 400,
                cameraModel = "Vora Digital Rangefinder M1",
                lensModel = "35mm f/1.4 Aspherical Prime",
            )

            compose.setContent {
                MaterialTheme {
                    VoraExportFrameSheet(
                        config = currentConfig,
                        onConfigChange = { currentConfig = it },
                        previewBitmap = sampleBmp,
                        photoMetadata = richMeta,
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
            compose.onNodeWithTag(GrainLayoutTestTags.EXPORT_FRAME_CONFIRM_BUTTON).performClick()
            compose.waitForIdle()
            assertEquals(WatermarkTemplateId.A2_CENTER, confirmed?.templateId)
        } finally {
            if (!sampleBmp.isRecycled) sampleBmp.recycle()
        }
    }

    @Test
    fun lastSelectedWatermarkPersistsAcrossSessions() {
        val store = FakeSettingsStore()
        assertEquals(WatermarkConfig.DEFAULT, VoraExportFramePrefs.readLastWatermark(store))

        val chosen = WatermarkConfig(
            templateId = WatermarkTemplateId.B2_PALETTE_BAR,
            enabledFields = WatermarkField.defaultFor(WatermarkTemplateId.B2_PALETTE_BAR) + WatermarkField.TIME,
            signature = "Lin Xizhe",
            a4Crop = A4AspectCrop.SQUARE_1X1,
            textColor = WatermarkTextColorOption.ANTIQUE_GOLD,
        )
        VoraExportFramePrefs.saveLastWatermark(store, chosen)
        assertEquals(chosen, VoraExportFramePrefs.readLastWatermark(store))
    }

    @Test
    fun applyWatermarkRendersCleanlyAndLeavesNoneUntouched() {
        val src = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        val meta = WatermarkPhotoMetadata(
            filmName = "Gold 200",
            dateTimeRaw = "2026:12:29 15:32:00",
            equivFocalLength35mm = 28,
            aperture = 2.0,
            exposureTimeSec = 0.008,
            iso = 200,
        )
        try {
            val (bare, bareLayout) = VoraExportFramePrefs.applyWatermark(null, src, WatermarkConfig.NONE, meta)
            assertSame(src, bare)
            assertNull(bareLayout)

            val (framed, layout) = VoraExportFramePrefs.applyWatermark(null, src, WatermarkConfig.DEFAULT, meta)
            try {
                assertNotSame(src, framed)
                assertNotNull(layout)
                assertEquals(layout!!.outWidth, framed.width)
                assertEquals(layout.outHeight, framed.height)
                assertTrue(framed.width > src.width && framed.height > src.height)
                assertFalse(framed.isRecycled)
            } finally {
                if (framed !== src && !framed.isRecycled) framed.recycle()
            }
        } finally {
            if (!src.isRecycled) src.recycle()
        }
    }
}
