package com.spectrafilm.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Compose UI tests for the streamlined 3-card Smoked Liquid Glass About screen:
 * verifies Brand header (without duplicate How-to button or isolated Author card),
 * Thanks card with all 6 chips, and consolidated Open-source & license card with
 * GPL-3.0-only, LGPL-2.1-only, and mandatory upstream attribution notices.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class AboutScreenUiTest {
    @get:Rule(order = 0) val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1) val compose = createComposeRule()

    private fun str(id: Int) = RuntimeEnvironment.getApplication().getString(id)

    @Test
    fun rendersThreeCardsWithMandatoryLegalNoticesAndSixThanksChips() {
        compose.setContent {
            MaterialTheme {
                AboutScreen()
            }
        }
        compose.waitForIdle()

        // Card 1: Brand header (no duplicate How-to button, no standalone Author heading)
        compose.onNodeWithText(str(R.string.app_name)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_tagline)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_how_to_use_app)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.screen_about_author_heading)).assertDoesNotExist()

        // Card 2: Thanks + 6 chips
        compose.onNodeWithText(str(R.string.screen_about_thanks_heading)).performScrollTo().assertIsDisplayed()
        listOf(
            R.string.screen_link_akshay,
            R.string.screen_link_spektrafilm,
            R.string.screen_link_haze,
            R.string.screen_link_colour_science,
            R.string.screen_link_libraw,
            R.string.screen_link_pixls,
        ).forEach { chipRes ->
            compose.onNodeWithText(str(chipRes)).performScrollTo().assertIsDisplayed()
        }

        // Card 3: Consolidated Open-source & license + mandatory GPLv3/LGPL/attribution notices + source link
        compose.onNodeWithText(str(R.string.screen_about_open_source_license_heading))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_license_body)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_reuse_notice_app)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_reuse_notice_engine)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_view_source_code)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.screen_about_open_source_notices)).performScrollTo().assertIsDisplayed()
    }
}
