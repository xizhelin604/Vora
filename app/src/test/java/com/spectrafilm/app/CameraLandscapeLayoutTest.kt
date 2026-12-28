/*
 * Vora (Spektrafilm for Android) — Landscape 3-column darkroom & live-recipe fallback tests. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.camera.CameraFlashMode
import com.spectrafilm.app.camera.CameraLandscapeFilmPill
import com.spectrafilm.app.camera.CameraLandscapeLayoutPolicy
import com.spectrafilm.app.camera.CameraLandscapeLeftRail
import com.spectrafilm.app.camera.CameraLandscapeLiveRecipeShutterRail
import com.spectrafilm.app.camera.CameraLandscapeRightRail
import com.spectrafilm.app.camera.CameraLensInfo
import com.spectrafilm.app.camera.LensCaptureFormat
import com.spectrafilm.app.camera.LensOpenStrategy
import com.spectrafilm.app.camera.LiveRecipeDraft
import com.spectrafilm.app.camera.LiveRecipeEditorMode
import com.spectrafilm.app.camera.LiveRecipeEditorPanel
import com.spectrafilm.app.camera.LiveRecipeParam
import com.spectrafilm.app.camera.PixelSize
import com.spectrafilm.app.camera.ProbedLensSpec
import com.spectrafilm.app.camera.SensorRect
import dev.chrisbanes.haze.rememberHazeState
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w960dp-h450dp-xhdpi")
class CameraLandscapeLayoutTest {

    @get:Rule(order = 0)
    val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private fun fakeLens(label: String, focalMm: Int): CameraLensInfo = ProbedLensSpec(
        cameraId = "0",
        parentLogicalId = "0",
        openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
        logicalZoomRatio = 1f,
        logicalFallback = null,
        isFront = false,
        focalLengthMm = 6.7f,
        equiv35mmMm = focalMm.toFloat(),
        equiv35mmInt = focalMm,
        aperture = 1.8f,
        zoomLabel = "1x",
        focalLabel = label,
        captureFormat = LensCaptureFormat.RAW_DNG,
        captureSize = PixelSize(4080, 3060),
        previewSize = PixelSize(1440, 1080),
        sensorOrientation = 90,
        activeArraySize = SensorRect(0, 0, 4080, 3060),
        aeCompensationMin = -12,
        aeCompensationMax = 12,
        aeCompensationStep = 1f / 3f,
        isoRange = 50..3200,
        exposureTimeRangeNs = 100_000L..1_000_000_000L,
        supportsLensShadingMapOn = true,
        availableAfModes = setOf(1, 4),
        availableAeModes = setOf(1, 2),
        availableAwbModes = setOf(1),
        maxAfRegions = 1,
        maxAeRegions = 1,
        flashAvailable = true,
        zoomRatioMin = 0.6f,
        zoomRatioMax = 10f,
        maxDigitalZoom = 10f,
    ).toCameraLensInfo()

    private fun Rect.overlaps2D(other: Rect, tolerancePx: Float = 0.5f): Boolean =
        this.left < other.right - tolerancePx &&
            this.right > other.left + tolerancePx &&
            this.top < other.bottom - tolerancePx &&
            this.bottom > other.top + tolerancePx

    private fun assertWithinContainer(bounds: Rect, container: Rect, name: String) {
        val tol = 1.5f
        assertTrue("$name left=${bounds.left} < ${container.left}", bounds.left >= container.left - tol)
        assertTrue("$name right=${bounds.right} > ${container.right}", bounds.right <= container.right + tol)
        assertTrue("$name top=${bounds.top} < ${container.top}", bounds.top >= container.top - tol)
        assertTrue("$name bottom=${bounds.bottom} > ${container.bottom}", bounds.bottom <= container.bottom + tol)
    }

    @Test
    fun orientationDetection_preservesPortraitAndDetectsLandscapeAndSplitScreen() {
        // Portrait & square windows must stay on the untouched portrait path.
        assertFalse(CameraLandscapeLayoutPolicy.isLandscape(360f, 640f))
        assertFalse(CameraLandscapeLayoutPolicy.isLandscape(412f, 915f))
        assertFalse(CameraLandscapeLayoutPolicy.isLandscape(500f, 500f))

        // Landscape phones, split-screen horizontal panes, and unfolded foldables switch to 3-col.
        assertTrue(CameraLandscapeLayoutPolicy.isLandscape(915f, 412f))
        assertTrue(CameraLandscapeLayoutPolicy.isLandscape(800f, 360f))
        assertTrue(CameraLandscapeLayoutPolicy.isLandscape(560f, 340f))
        assertTrue(CameraLandscapeLayoutPolicy.isLandscape(840f, 670f))
    }

    @Test
    fun policy_heightFirstViewfinderFixesNarrowBoxAcrossPhoneSplitAndFoldable() {
        val flagship = CameraLandscapeLayoutPolicy.compute(915f, 412f)
        // Height-first 4:3 viewfinder fills nearly full 412dp height (392dp x 522.7dp) with balanced 10dp vertical margin.
        assertEquals(10f, flagship.outerVerticalPaddingDp, 0.01f)
        assertTrue("Flagship vfH=${flagship.viewfinderHeightDp} should be >= 388dp", flagship.viewfinderHeightDp >= 388f)
        assertEquals(4f / 3f, flagship.viewfinderWidthDp / flagship.viewfinderHeightDp, 0.02f)
        val flagshipTotalW = flagship.outerHorizontalPaddingDp * 2f +
            flagship.leftRailWidthDp +
            flagship.viewfinderWidthDp +
            flagship.rightRailTotalWidthDp +
            flagship.railGapDp * 2f
        assertTrue("Flagship totalW=$flagshipTotalW exceeds 915dp", flagshipTotalW <= 915.5f)

        val compactPhone = CameraLandscapeLayoutPolicy.compute(800f, 360f)
        assertTrue("Compact vfH=${compactPhone.viewfinderHeightDp} should be >= 340dp", compactPhone.viewfinderHeightDp >= 340f)
        assertEquals(4f / 3f, compactPhone.viewfinderWidthDp / compactPhone.viewfinderHeightDp, 0.02f)

        val splitPane = CameraLandscapeLayoutPolicy.compute(560f, 340f)
        assertTrue(splitPane.compactRail)
        assertTrue("Split pane vfW=${splitPane.viewfinderWidthDp} must fit center", splitPane.viewfinderWidthDp <= splitPane.centerAvailableWidthDp + 0.5f)
        assertTrue("Split pane vfH=${splitPane.viewfinderHeightDp} must fit height", splitPane.viewfinderHeightDp <= splitPane.centerAvailableHeightDp + 0.5f)

        val foldable = CameraLandscapeLayoutPolicy.compute(840f, 670f)
        assertTrue(foldable.viewfinderWidthDp <= foldable.centerAvailableWidthDp + 0.5f)
        assertTrue(foldable.viewfinderHeightDp <= foldable.centerAvailableHeightDp + 0.5f)
        assertEquals(4f / 3f, foldable.viewfinderWidthDp / foldable.viewfinderHeightDp, 0.02f)
    }

    @Test
    fun liveRecipeLandscapePolicy_keepsViewfinderUnobstructedAndShutterReachable() {
        listOf(915f to 412f, 800f to 360f, 600f to 340f).forEach { (w, h) ->
            val spec = CameraLandscapeLayoutPolicy.computeLiveRecipe(w, h)
            val totalW = spec.outerPaddingDp * 2f + spec.viewfinderAreaWidthDp +
                spec.panelWidthDp + spec.shutterRailWidthDp + spec.railGapDp * 2f
            assertTrue("Total width $totalW exceeds $w", totalW <= w + 1f)
            assertTrue("Viewfinder area ${spec.viewfinderAreaWidthDp} too narrow for ${w}x$h", spec.viewfinderAreaWidthDp >= 180f)
            assertTrue("Panel width ${spec.panelWidthDp} too narrow for ${w}x$h", spec.panelWidthDp >= 220f)
            assertTrue("Shutter size ${spec.shutterButtonSizeDp} too small", spec.shutterButtonSizeDp >= 56f)
        }
    }

    @Test
    fun landscapeThreeColumnHud_800x360_fontScale13_allTagsInBoundsAndNonOverlapping() {
        val lenses = listOf(
            fakeLens("15mm", 15),
            fakeLens("23mm", 23),
            fakeLens("100mm", 100),
        )
        val spec = CameraLandscapeLayoutPolicy.compute(800f, 360f)
        var filmOpen by mutableStateOf(false)
        var shutterClicks = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                MaterialTheme {
                    val hazeState = rememberHazeState()
                    Row(
                        modifier = Modifier
                            .size(width = 800.dp, height = 360.dp)
                            .padding(
                                horizontal = spec.outerHorizontalPaddingDp.dp,
                                vertical = spec.outerVerticalPaddingDp.dp,
                            )
                            .testTag("landscape_viewport"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spec.railGapDp.dp),
                    ) {
                        CameraLandscapeLeftRail(
                            spec = spec,
                            lens = lenses[1],
                            aspectRatio = GrainAspectRatio.R65_24,
                            lutEnabled = true,
                            showGrid = true,
                            flashMode = CameraFlashMode.AUTO,
                            autoSaveGallery = true,
                            isAutoDowngradedToJpeg = false,
                            onBack = {},
                            onToggleCaptureFormat = {},
                            onCycleAspectRatio = {},
                            onToggleLut = {},
                            onToggleGrid = {},
                            onCycleFlash = {},
                            onToggleGallerySave = {},
                        )

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier.size(
                                    width = spec.viewfinderWidthDp.dp,
                                    height = spec.viewfinderHeightDp.dp,
                                ),
                            ) {
                                CameraLandscapeFilmPill(
                                    hazeState = hazeState,
                                    selectedLook = GrainFilmLibrary.defaultSelection(),
                                    lutEnabled = true,
                                    peekingOriginal = false,
                                    filmStripOpen = filmOpen,
                                    onClick = { filmOpen = !filmOpen },
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 8.dp)
                                        .testTag("landscape_film_pill"),
                                )
                            }
                        }

                        CameraLandscapeRightRail(
                            spec = spec,
                            hazeState = hazeState,
                            rearLenses = lenses,
                            rearLensIndex = 1,
                            useFront = false,
                            canSwitchCamera = true,
                            effectiveLens = lenses[1],
                            currentEquiv35mm = 23f,
                            zoomPlan = null,
                            evSupported = true,
                            evSliderOpen = false,
                            evOffset = 0.3f,
                            lutEnabled = true,
                            peekingOriginal = false,
                            capturing = false,
                            latestRecord = null,
                            totalRollCount = 7,
                            onToggleEvSlider = {},
                            onSelectRearLens = {},
                            onStartZoomBarDrag = {},
                            onZoomBarDragFocal = {},
                            onEndZoomBarDrag = {},
                            onPeekingChange = {},
                            onToggleLut = {},
                            onSwitchCamera = {},
                            onFireShutter = { shutterClicks++ },
                            onOpenGalleryOrReview = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("landscape_viewport").fetchSemanticsNode().boundsInRoot
        val leftRail = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_TOP_BAR).fetchSemanticsNode().boundsInRoot
        val formatBadge = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_FORMAT_BADGE).fetchSemanticsNode().boundsInRoot
        val vfSlot = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT).fetchSemanticsNode().boundsInRoot
        val rightRail = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK).fetchSemanticsNode().boundsInRoot
        val evPill = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_EV_PILL).fetchSemanticsNode().boundsInRoot
        val focalCapsule = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE).fetchSemanticsNode().boundsInRoot
        val peekPill = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_PEEK_PILL).fetchSemanticsNode().boundsInRoot
        val shutterBtn = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_SHUTTER_BUTTON).fetchSemanticsNode().boundsInRoot
        val filmPill = compose.onNodeWithTag("landscape_film_pill").fetchSemanticsNode().boundsInRoot

        assertWithinContainer(leftRail, viewport, "LeftRail")
        assertWithinContainer(formatBadge, leftRail, "FormatBadge")
        assertWithinContainer(vfSlot, viewport, "ViewfinderSlot")
        assertWithinContainer(rightRail, viewport, "RightRail")
        assertWithinContainer(evPill, rightRail, "EvPill")
        assertWithinContainer(focalCapsule, rightRail, "FocalCapsule")
        assertWithinContainer(peekPill, rightRail, "PeekPill")
        assertWithinContainer(shutterBtn, rightRail, "ShutterButton")
        assertWithinContainer(filmPill, vfSlot, "FilmPill")

        // Strict left-to-right 3-column separation with zero overlap.
        assertTrue("LeftRail overlaps Viewfinder", leftRail.right <= vfSlot.left + 1f)
        assertTrue("Viewfinder overlaps RightRail", vfSlot.right <= rightRail.left + 1f)
        assertFalse("EV overlaps Focal", evPill.overlaps2D(focalCapsule))
        assertFalse("Focal overlaps Peek", focalCapsule.overlaps2D(peekPill))
        assertFalse("Focal overlaps Shutter", focalCapsule.overlaps2D(shutterBtn))

        // Gallery count badge visible & film pill toggles cleanly.
        compose.onNodeWithText("7").assertIsDisplayed()
        compose.onNodeWithTag("landscape_film_pill").performClick()
        compose.waitForIdle()
        assertTrue(filmOpen)
    }

    @Test
    fun landscapeLiveRecipeFallback_800x360_drawerAndShutterStayUsableAndUnobstructed() {
        val liveSpec = CameraLandscapeLayoutPolicy.computeLiveRecipe(800f, 360f)
        var mode by mutableStateOf(LiveRecipeEditorMode.MOOD_PAD)
        val draft = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())

        compose.setContent {
            MaterialTheme {
                val hazeState = rememberHazeState()
                Row(
                    modifier = Modifier
                        .size(width = 800.dp, height = 360.dp)
                        .padding(liveSpec.outerPaddingDp.dp)
                        .testTag("live_landscape_viewport"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(liveSpec.railGapDp.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                    )
                    LiveRecipeEditorPanel(
                        draft = draft,
                        mode = mode,
                        selectedParam = LiveRecipeParam.TEMP,
                        isBakingLut = false,
                        onModeChange = { mode = it },
                        onSelectParam = {},
                        onDraftChange = {},
                        onSwitchBaseFilm = {},
                        onReset = {},
                        onCancel = {},
                        onRequestSave = {},
                        onPanelInteractingChange = {},
                        isLandscape = true,
                        compactLandscape = liveSpec.compactPanel,
                        modifier = Modifier
                            .width(liveSpec.panelWidthDp.dp)
                            .fillMaxHeight()
                            .testTag("live_recipe_drawer"),
                    )
                    CameraLandscapeLiveRecipeShutterRail(
                        spec = liveSpec,
                        hazeState = hazeState,
                        capturing = false,
                        onFireShutter = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("live_landscape_viewport").fetchSemanticsNode().boundsInRoot
        val vfSlot = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT).fetchSemanticsNode().boundsInRoot
        val drawer = compose.onNodeWithTag("live_recipe_drawer").fetchSemanticsNode().boundsInRoot
        val shutterBtn = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_SHUTTER_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(vfSlot, viewport, "LiveViewfinder")
        assertWithinContainer(drawer, viewport, "LiveDrawer")
        assertWithinContainer(shutterBtn, viewport, "LiveShutter")
        assertTrue("Viewfinder overlaps LiveDrawer", vfSlot.right <= drawer.left + 1f)
        assertTrue("LiveDrawer overlaps Shutter", drawer.right <= shutterBtn.left + 1f)

        // Switching between 氛围盘 and 微调 stays completely functional inside landscape drawer.
        compose.onNodeWithText("微调").performClick()
        compose.waitForIdle()
        assertEquals(LiveRecipeEditorMode.FINE_TUNE, mode)
        compose.onAllNodesWithText("色温")[0].assertIsDisplayed()
        compose.onAllNodesWithText("色温")[1].assertIsDisplayed()
        assertTrue(abs(vfSlot.width) > 180f)
    }
}
