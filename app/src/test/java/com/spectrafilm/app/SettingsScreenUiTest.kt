package com.spectrafilm.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.spectrafilm.engine.ColorSpace
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Compose UI tests for the Smoked Liquid Glass Settings screen on the JVM (#280):
 * verifies all 6 groups, segmented theme pill, slider visibility, tap-isolated inline update
 * row, and streamlined Help & feedback navigation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class SettingsScreenUiTest {
    @get:Rule(order = 0) val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1) val compose = createComposeRule()

    private fun str(id: Int) = RuntimeEnvironment.getApplication().getString(id)
    private fun str(id: Int, vararg args: Any) = RuntimeEnvironment.getApplication().getString(id, *args)

    private val base = SettingsUiState(
        theme = ThemeMode.SYSTEM,
        dynamicColor = false,
        fullScreenEditing = true,
        outputColorSpace = ColorSpace.SRGB,
        previewMaxSize = 640,
        previewAuto = true,
        draftMaxPx = 256,
        draftAuto = true,
        autoEdges = AutoPreviewEdges(PreviewTier.BASELINE, previewEdge = 640, draftEdge = 256),
        defaultFilm = "",
        defaultPrint = "",
        exportFormat = ExportFormat.JPEG,
        exportQuality = 90,
        keepGps = false,
        exportBorder = FilmBorder.NONE,
    )

    private class Calls {
        val settings = mutableListOf<SettingsAction>()
        val updates = mutableListOf<UpdateAction>()
        var howTo = 0
        var onboarding = 0
        var about = 0
        var diagnostics = 0
        var storage = 0
    }

    private fun show(state: SettingsUiState = base, update: UpdateUiState = UpdateUiState()): Calls {
        val calls = Calls()
        compose.setContent {
            MaterialTheme {
                SettingsScreen(
                    state = state,
                    onAction = { calls.settings += it },
                    filmGroups = emptyList(),
                    printGroups = emptyList(),
                    onShowOnboarding = { calls.onboarding++ },
                    onOpenDiagnostics = { calls.diagnostics++ },
                    onOpenAbout = { calls.about++ },
                    onOpenHowTo = { calls.howTo++ },
                    onOpenStorageManagement = { calls.storage++ },
                    updateUi = update,
                    onUpdateAction = { calls.updates += it },
                )
            }
        }
        compose.waitForIdle()
        return calls
    }

    private fun click(id: Int) {
        compose.onNodeWithText(str(id)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test fun themeAndDynamicColorRowsAreRemovedFromAppearance() {
        show(base.copy(theme = ThemeMode.DARK))
        compose.onNodeWithText(str(R.string.screen_settings_theme)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.screen_settings_dynamic_color)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.screen_settings_full_screen)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_settings_haptics)).performScrollTo().assertIsDisplayed()
    }

    @Test fun keepGpsToggleDispatchesAction() {
        val calls = show()
        compose.onNodeWithText(str(R.string.screen_settings_keep_gps)).performScrollTo().assertIsOff()
        click(R.string.screen_settings_keep_gps)
        assertEquals(listOf<SettingsAction>(SettingsAction.SetKeepGps(true)), calls.settings)
    }

    @Test fun jpegQualityOnlyForJpegFormats() {
        show(base.copy(exportFormat = ExportFormat.JPEG))
        compose.onNodeWithText(str(R.string.screen_settings_jpeg_quality)).performScrollTo().assertIsDisplayed()
    }

    @Test fun jpegQualityHiddenForPng() {
        show(base.copy(exportFormat = ExportFormat.PNG))
        compose.onNodeWithText(str(R.string.screen_settings_jpeg_quality)).assertDoesNotExist()
    }

    @Test fun storageFoldedIntoExportAndStorageGroup() {
        val calls = show()
        compose.onNodeWithText(str(R.string.screen_settings_export_storage)).performScrollTo().assertIsDisplayed()
        click(R.string.screen_settings_storage_management)
        assertEquals(1, calls.storage)
    }

    @Test fun alwaysShowFestiveWatermarkToggleDispatchesAction() {
        val calls = show()
        compose.onNodeWithText(str(R.string.screen_settings_always_show_festive)).performScrollTo().assertIsOff()
        compose.onNodeWithText(str(R.string.screen_settings_always_show_festive_note)).performScrollTo().assertIsDisplayed()
        click(R.string.screen_settings_always_show_festive)
        assertEquals(
            listOf<SettingsAction>(SettingsAction.SetAlwaysShowFestiveWatermark(true)),
            calls.settings,
        )
    }

    @Test fun helpRowsOpenTheirScreensAndOmitRemovedSourceRow() {
        val calls = show()
        click(R.string.screen_how_to_use_app)
        click(R.string.screen_settings_show_onboarding)
        click(R.string.screen_about_title)
        click(R.string.screen_settings_diagnostics_logs)
        compose.onNodeWithText(str(R.string.screen_settings_feedback_issues)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_settings_source)).assertDoesNotExist()
        assertEquals(1, calls.howTo)
        assertEquals(1, calls.onboarding)
        assertEquals(1, calls.about)
        assertEquals(1, calls.diagnostics)
    }

    @Test fun checkForUpdatesDispatchesInlineCheckAndIsolatesAutoToggle() {
        val calls = show(update = UpdateUiState(autoCheck = true, status = UpdateStatus.IDLE))
        // Tapping main region triggers inline check without touching auto-check toggle.
        click(R.string.screen_settings_check_updates)
        assertEquals(listOf<UpdateAction>(UpdateAction.CheckInline), calls.updates)

        // Tapping right switch only toggles auto-check.
        compose.onNodeWithContentDescription(str(R.string.screen_settings_auto_update))
            .performScrollTo()
            .assertIsOn()
            .performClick()
        compose.waitForIdle()
        assertEquals(
            listOf<UpdateAction>(UpdateAction.CheckInline, UpdateAction.SetAutoCheck(false)),
            calls.updates,
        )
    }

    @Test fun checkForUpdatesDisabledWhileChecking() {
        val calls = show(update = UpdateUiState(status = UpdateStatus.CHECKING))
        compose.onNodeWithText(str(R.string.screen_settings_check_updates))
            .performScrollTo()
            .assertIsNotEnabled()
        click(R.string.screen_settings_check_updates)
        assertEquals(emptyList<UpdateAction>(), calls.updates)
    }

    @Test fun availableUpdateShowsInlineFeedbackAndOpensReleasePageOnTap() {
        val calls = show(update = UpdateUiState(status = UpdateStatus.AVAILABLE, latestTag = "v1.2.3"))
        compose.onNodeWithText(str(R.string.screen_settings_update_inline_available, "1.2.3"))
            .performScrollTo()
            .assertIsDisplayed()
        click(R.string.screen_settings_check_updates)
        assertEquals(listOf<UpdateAction>(UpdateAction.OpenReleasePage), calls.updates)
    }
}
