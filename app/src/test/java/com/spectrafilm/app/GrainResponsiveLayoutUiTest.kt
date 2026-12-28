/*
 * Spektrafilm for Android — Multi-device responsive Compose UI layout tests. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Verifies extreme-dimension resilience across Darkroom Editor, Camera HUD, and Lightbox:
 *   - 360.dp ultra-narrow screen + 1.3f system font scale + longest preset "Tungsten" + "65:24"
 *   - Uniform 42.dp (within 40..44.dp) top-bar capsule heights and vertical alignment
 *   - Zero overlap, zero out-of-bounds, and zero visual overflow / ellipsis on "Tungsten"
 *   - BoxWithConstraints width degradation (< 400.dp folds "重冲" & Redo into More menu; >= 400.dp keeps inline)
 *   - Controlled LocalDensity font-scale clamping (1.0f..1.1f) for HUD pills while leaving body text unclamped
 *   - Multi-aspect-ratio screens (16:9 short, 20:9 standard, 21:9 tall) keeping Single Dial & Shutter on-screen
 */
package com.spectrafilm.app

import android.util.Range
import android.util.Rational
import android.util.Size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.camera.CameraBottomControlBar
import com.spectrafilm.app.camera.CameraFlashMode
import com.spectrafilm.app.camera.CameraLensInfo
import com.spectrafilm.app.camera.CameraTopBar
import com.spectrafilm.app.camera.LensCaptureFormat
import com.spectrafilm.app.camera.LensOpenStrategy
import com.spectrafilm.app.camera.PixelSize
import com.spectrafilm.app.camera.ProbedLensSpec
import com.spectrafilm.app.camera.SensorRect
import com.spectrafilm.app.editor.GrainDarkroomEditorBody
import com.spectrafilm.app.lightbox.LightboxSelectionBottomBar
import com.spectrafilm.app.lightbox.LightboxSelectionTopBar
import com.spectrafilm.app.lightbox.LightboxTopBar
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
@Config(sdk = [35], qualifiers = "w450dp-h980dp-xhdpi")
class GrainResponsiveLayoutUiTest {

    @get:Rule(order = 0)
    val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private fun tungstenXpanState(): ParamsState = GrainDefaultLook.createParamsState().apply {
        val tungsten = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_NIGHT_800T)!!
        GrainFilmLibrary.applyPresetToEditor(this, tungsten)
        aspectRatio = GrainAspectRatio.R65_24.id
    }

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

    private fun Rect.overlapsHorizontally(other: Rect, tolerancePx: Float = 0.5f): Boolean =
        this.right > other.left + tolerancePx && other.right > this.left + tolerancePx

    private fun Rect.overlaps2D(other: Rect, tolerancePx: Float = 0.5f): Boolean =
        this.left < other.right - tolerancePx &&
            this.right > other.left + tolerancePx &&
            this.top < other.bottom - tolerancePx &&
            this.bottom > other.top + tolerancePx

    private fun assertWithinContainer(bounds: Rect, container: Rect, name: String) {
        val tol = 1.0f
        assertTrue("$name left=${bounds.left} < container.left=${container.left}", bounds.left >= container.left - tol)
        assertTrue("$name right=${bounds.right} > container.right=${container.right}", bounds.right <= container.right + tol)
        assertTrue("$name top=${bounds.top} < container.top=${container.top}", bounds.top >= container.top - tol)
        assertTrue("$name bottom=${bounds.bottom} > container.bottom=${container.bottom}", bounds.bottom <= container.bottom + tol)
    }

    private fun textLayoutResultOf(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult]
        val ok = action.action?.invoke(results) == true
        assertTrue("Expected TextLayoutResult on node", ok && results.isNotEmpty())
        return results.first()
    }

    private fun sampleFilmGroups(): List<DropdownGroup> = listOf(
        DropdownGroup(
            title = "color_negative",
            options = listOf(
                DropdownOption("kodak_portra_400", "Kodak Portra 400", "ISO 400"),
                DropdownOption("kodak_gold_200", "Kodak Gold 200", "ISO 200"),
                DropdownOption("fujifilm_c200", "Fujifilm C200", "ISO 200"),
                DropdownOption("cinestill_800t", "CineStill 800T", "ISO 800"),
            ),
        ),
        DropdownGroup(
            title = "black_and_white",
            options = listOf(
                DropdownOption("kodak_tri_x_400", "Kodak Tri-X 400", "ISO 400"),
                DropdownOption("ilford_hp5_plus_400", "Ilford HP5 Plus 400", "ISO 400"),
            ),
        ),
    )

    private fun samplePrintGroups(): List<DropdownGroup> = listOf(
        DropdownGroup(
            title = "print_paper",
            options = listOf(
                DropdownOption("kodak_portra_endura", "Kodak Portra Endura", "RA-4"),
                DropdownOption("fujifilm_crystal_archive_typeii", "Fujifilm Crystal Archive Type II", "RA-4"),
            ),
        ),
        DropdownGroup(
            title = "silver_paper",
            options = listOf(
                DropdownOption(SilverPrint.MULTIGRADE, "Ilford Multigrade IV RC", "B&W"),
            ),
        ),
    )

    private fun setEditorContent(
        widthDp: Dp,
        heightDp: Dp,
        systemFontScale: Float,
        state: ParamsState = tungstenXpanState(),
        filmGroups: List<DropdownGroup> = emptyList(),
        printGroups: List<DropdownGroup> = emptyList(),
        onParamsMutated: () -> Unit = {},
    ) {
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = systemFontScale),
            ) {
                MaterialTheme {
                    Box(
                        modifier = Modifier
                            .size(width = widthDp, height = heightDp)
                            .testTag("test_viewport"),
                    ) {
                        GrainDarkroomEditorBody(
                            state = state,
                            filmGroups = filmGroups,
                            printGroups = printGroups,
                            canUndo = true,
                            canRedo = true,
                            hasPhoto = true,
                            previewBusy = false,
                            decoding = false,
                            redevelopingFullRes = false,
                            exportVisible = true,
                            exporting = false,
                            cropOpen = false,
                            onBack = {},
                            onUndo = {},
                            onRedo = {},
                            onShowHistory = {},
                            onRedevelop = {},
                            onExport = {},
                            onOpenCrop = {},
                            onResetLookDefaults = {},
                            onPhotoInfo = {},
                            onSwitchToProMode = {},
                            onParamsMutated = onParamsMutated,
                            onInteractingChange = {},
                            cropPanelContent = {},
                            previewRegion = { _, _ -> Box(Modifier.fillMaxSize()) },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun policy_clampsHudFontScaleAndDegradesAt400dpBreakpoint() {
        assertEquals(1.0f, clampHudFontScale(0.8f), 1e-4f)
        assertEquals(1.0f, clampHudFontScale(1.0f), 1e-4f)
        assertEquals(1.05f, clampHudFontScale(1.05f), 1e-4f)
        assertEquals(1.1f, clampHudFontScale(1.3f), 1e-4f)
        assertEquals(1.1f, clampHudFontScale(2.0f), 1e-4f)

        val ultraNarrow = EditorTopBarLayoutPolicy.compute(320f)
        assertEquals(EditorTopBarWidthTier.ULTRA_COMPACT, ultraNarrow.tier)
        assertFalse(ultraNarrow.showUndoInline)
        assertFalse(ultraNarrow.showRedoInline)
        assertFalse(ultraNarrow.showRedevelopInline)

        val narrow360 = EditorTopBarLayoutPolicy.compute(360f)
        assertEquals(EditorTopBarWidthTier.COMPACT, narrow360.tier)
        assertTrue(narrow360.showUndoInline)
        assertFalse(narrow360.showRedoInline)
        assertFalse(narrow360.showRedevelopInline)
        assertTrue(narrow360.foldRedevelopToMenu)

        val wide400 = EditorTopBarLayoutPolicy.compute(400f)
        assertEquals(EditorTopBarWidthTier.WIDE_STANDARD, wide400.tier)
        assertTrue(wide400.showUndoInline)
        assertTrue(wide400.showRedoInline)
        assertTrue(wide400.showRedevelopInline)

        val relaxed440 = EditorTopBarLayoutPolicy.compute(448f)
        assertEquals(EditorTopBarWidthTier.WIDE_RELAXED, relaxed440.tier)
        assertTrue(relaxed440.showRedevelopInline)
    }

    @Test
    fun hudDensityClampsInsideHudOnlyAndLeavesBodyTextScalingUnclamped() {
        var outsideScale = 0f
        var insideHudScale = 0f
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                outsideScale = LocalDensity.current.fontScale
                ProvideGrainHudDensity {
                    insideHudScale = LocalDensity.current.fontScale
                    Text("HUD")
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1.3f, outsideScale, 1e-4f)
        assertEquals(1.1f, insideHudScale, 1e-4f)
    }

    @Test
    fun editorExtremeNarrow360dp_fontScale13_tungsten_65x24_noOverlapNoClipNoTruncation() {
        setEditorContent(
            widthDp = 360.dp,
            heightDp = 640.dp, // 16:9 short + 360.dp ultra-narrow
            systemFontScale = 1.3f,
        )

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val backBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BACK_BUTTON).fetchSemanticsNode().boundsInRoot
        val presetBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).fetchSemanticsNode().boundsInRoot
        val aspectBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ASPECT_PILL).fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ACTION_CAPSULE).fetchSemanticsNode().boundsInRoot
        val undoBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_UNDO_BUTTON).fetchSemanticsNode().boundsInRoot
        val exportBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_EXPORT_BUTTON).fetchSemanticsNode().boundsInRoot
        val moreBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_MORE_BUTTON).fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val bottomDeck = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BOTTOM_DECK).fetchSemanticsNode().boundsInRoot
        val singleDial = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).fetchSemanticsNode().boundsInRoot

        // 1. All core top-bar & bottom-bar controls strictly inside 360x640 viewport.
        assertWithinContainer(backBounds, viewport, "Back")
        assertWithinContainer(presetBounds, viewport, "Preset")
        assertWithinContainer(aspectBounds, viewport, "Aspect(65:24)")
        assertWithinContainer(actionBounds, viewport, "ActionCapsule")
        assertWithinContainer(undoBounds, actionBounds, "Undo")
        assertWithinContainer(exportBounds, actionBounds, "Export")
        assertWithinContainer(moreBounds, actionBounds, "More")
        assertWithinContainer(bottomDeck, viewport, "BottomDeck")
        assertWithinContainer(singleDial, viewport, "SingleDial")

        // 2. Uniform height (strictly within 40..44.dp -> 42.dp) and centered vertical alignment.
        val densityPx = compose.density.density
        val minH = 40f * densityPx - 1f
        val maxH = 44f * densityPx + 1f
        listOf(
            "Back" to backBounds,
            "Preset" to presetBounds,
            "Aspect" to aspectBounds,
            "ActionCapsule" to actionBounds,
        ).forEach { (name, rect) ->
            assertTrue("$name height=${rect.height / densityPx}dp outside 40..44dp", rect.height in minH..maxH)
            assertTrue(
                "$name centerY=${rect.center.y} misaligned with Back centerY=${backBounds.center.y}",
                abs(rect.center.y - backBounds.center.y) <= 1.5f * densityPx,
            )
        }

        // 3. Strict non-overlapping left-to-right ordering of top-bar capsules & right-capsule buttons.
        assertFalse("Back overlaps Preset", backBounds.overlapsHorizontally(presetBounds))
        assertFalse("Preset overlaps Aspect", presetBounds.overlapsHorizontally(aspectBounds))
        assertFalse("Aspect overlaps ActionCapsule", aspectBounds.overlapsHorizontally(actionBounds))
        assertFalse("Undo overlaps Export", undoBounds.overlapsHorizontally(exportBounds))
        assertFalse("Export overlaps More", exportBounds.overlapsHorizontally(moreBounds))

        // 4. Preset pill is single-line stadium pill ("Tungsten"), NEVER truncated or squished into a circle.
        assertTrue(
            "Preset pill squished into ball: w=${presetBounds.width / densityPx}dp h=${presetBounds.height / densityPx}dp",
            presetBounds.width > presetBounds.height * 1.8f,
        )
        val presetTextNode = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_TEXT, useUnmergedTree = true)
            .fetchSemanticsNode()
        val presetLayout = textLayoutResultOf(presetTextNode)
        assertEquals("Tungsten", presetLayout.layoutInput.text.text)
        assertEquals("Preset must remain single-line", 1, presetLayout.lineCount)
        assertFalse("Preset 'Tungsten' must not ellipsize", presetLayout.isLineEllipsized(0))
        assertFalse("Preset 'Tungsten' must not overflow vertically", presetLayout.didOverflowHeight)
        assertEquals(
            "All characters of 'Tungsten' must be visible without clipping",
            "Tungsten".length,
            presetLayout.getLineEnd(0, visibleEnd = true),
        )
        assertTrue(
            "Rendered glyphs (${presetLayout.getLineRight(0)}px) must fit inside text box (${presetLayout.size.width}px)",
            presetLayout.getLineRight(0) <= presetLayout.size.width + 0.5f,
        )

        // Aspect pill displays "65:24" cleanly without clipping.
        compose.onNodeWithText("65:24", useUnmergedTree = true).assertIsDisplayed()

        // 5. On 360.dp (< 400.dp), "重冲" is folded into the ⋮ More menu rather than crowding the bar.
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_REDEVELOP_BUTTON).assertDoesNotExist()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_MORE_BUTTON).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("重冲").assertIsDisplayed()

        // 6. Preview viewport (weight(1f)) separates top bar and bottom Single Dial cleanly on 16:9 short screen.
        assertTrue("Top bar overlaps preview slot", backBounds.bottom <= previewSlot.top + 1f)
        assertTrue("Preview slot overlaps bottom deck", previewSlot.bottom <= bottomDeck.top + 1f)
        assertTrue(
            "Preview slot too small on 16:9: ${previewSlot.height / densityPx}dp",
            previewSlot.height >= 200f * densityPx,
        )
    }

    @Test
    fun editorWideBreakpoint400dp_fontScale13_keepsRedevelopInlineWithZeroCollision() {
        setEditorContent(
            widthDp = 400.dp,
            heightDp = 915.dp, // exact wide breakpoint + 20:9
            systemFontScale = 1.3f,
        )

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val backBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BACK_BUTTON).fetchSemanticsNode().boundsInRoot
        val presetBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).fetchSemanticsNode().boundsInRoot
        val aspectBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ASPECT_PILL).fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ACTION_CAPSULE).fetchSemanticsNode().boundsInRoot
        val redevBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_REDEVELOP_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(backBounds, viewport, "Back")
        assertWithinContainer(presetBounds, viewport, "Preset")
        assertWithinContainer(aspectBounds, viewport, "Aspect")
        assertWithinContainer(actionBounds, viewport, "ActionCapsule")
        assertWithinContainer(redevBounds, actionBounds, "Redevelop")

        assertFalse("Back overlaps Preset", backBounds.overlapsHorizontally(presetBounds))
        assertFalse("Preset overlaps Aspect", presetBounds.overlapsHorizontally(aspectBounds))
        assertFalse("Aspect overlaps ActionCapsule", aspectBounds.overlapsHorizontally(actionBounds))

        val presetTextNode = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_TEXT, useUnmergedTree = true)
            .fetchSemanticsNode()
        val presetLayout = textLayoutResultOf(presetTextNode)
        assertEquals("Tungsten", presetLayout.layoutInput.text.text)
        assertFalse("Preset 'Tungsten' must not ellipsize at 400.dp", presetLayout.isLineEllipsized(0))
        assertEquals("Tungsten".length, presetLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(presetLayout.getLineRight(0) <= presetLayout.size.width + 0.5f)
    }

    @Test
    fun editorWideScreen412dp_fontScale13_keepsRedevelopInlineWithZeroCollision() {
        setEditorContent(
            widthDp = 412.dp,
            heightDp = 915.dp, // 20:9 standard flagship
            systemFontScale = 1.3f,
        )

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val backBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BACK_BUTTON).fetchSemanticsNode().boundsInRoot
        val presetBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).fetchSemanticsNode().boundsInRoot
        val aspectBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ASPECT_PILL).fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ACTION_CAPSULE).fetchSemanticsNode().boundsInRoot
        val redevBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_REDEVELOP_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(backBounds, viewport, "Back")
        assertWithinContainer(presetBounds, viewport, "Preset")
        assertWithinContainer(aspectBounds, viewport, "Aspect")
        assertWithinContainer(actionBounds, viewport, "ActionCapsule")
        assertWithinContainer(redevBounds, actionBounds, "Redevelop")

        assertFalse("Back overlaps Preset", backBounds.overlapsHorizontally(presetBounds))
        assertFalse("Preset overlaps Aspect", presetBounds.overlapsHorizontally(aspectBounds))
        assertFalse("Aspect overlaps ActionCapsule", aspectBounds.overlapsHorizontally(actionBounds))

        val presetTextNode = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_TEXT, useUnmergedTree = true)
            .fetchSemanticsNode()
        val presetLayout = textLayoutResultOf(presetTextNode)
        assertEquals("Tungsten", presetLayout.layoutInput.text.text)
        assertFalse("Preset 'Tungsten' must not ellipsize on 412.dp", presetLayout.isLineEllipsized(0))
        assertEquals("Tungsten".length, presetLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(presetLayout.getLineRight(0) <= presetLayout.size.width + 0.5f)
    }

    @Test
    fun editorTallScreen21x9_keepsSingleDialAnchoredInsideBounds() {
        setEditorContent(
            widthDp = 384.dp,
            heightDp = 960.dp, // 21:9 tall phone
            systemFontScale = 1.3f,
        )
        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val singleDial = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(singleDial, viewport, "SingleDial")
        assertTrue(previewSlot.height > 400f * compose.density.density)
    }

    @Test
    fun editorInlineStockPanel_standardScreen412dp_unobstructedRapidComparisonAndAllDismissPaths() {
        val state = tungstenXpanState()
        var mutationCount = 0
        setEditorContent(
            widthDp = 412.dp,
            heightDp = 915.dp,
            systemFontScale = 1.1f,
            state = state,
            filmGroups = sampleFilmGroups(),
            printGroups = samplePrintGroups(),
            onParamsMutated = { mutationCount++ },
        )

        // Tap top preset pill -> opens inline bottom panel in-place (no ModalBottomSheet).
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).assertDoesNotExist()

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val topBar = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_TOP_BAR).fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val bottomDeck = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BOTTOM_DECK).fetchSemanticsNode().boundsInRoot
        val stockPanel = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).fetchSemanticsNode().boundsInRoot
        val quickTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_QUICK).fetchSemanticsNode().boundsInRoot
        val filmsTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_FILMS).fetchSemanticsNode().boundsInRoot
        val papersTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_PAPERS).fetchSemanticsNode().boundsInRoot
        val closeBtn = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL_CLOSE).fetchSemanticsNode().boundsInRoot

        // Bottom deck occupies ~36%–40% of screen height; preview viewport stays unobstructed above.
        val deckRatio = bottomDeck.height / viewport.height
        assertTrue("Bottom deck ratio $deckRatio outside 0.35..0.41", deckRatio in 0.35f..0.41f)
        assertWithinContainer(stockPanel, viewport, "StockPanel")
        assertTrue("Top bar overlaps preview slot", topBar.bottom <= previewSlot.top + 1f)
        assertTrue("Preview slot overlaps inline stock panel", previewSlot.bottom <= bottomDeck.top + 1f)
        assertTrue(
            "Preview viewport ratio ${previewSlot.height / viewport.height} too small",
            previewSlot.height / viewport.height >= 0.50f,
        )

        // Header tabs & close button do not overlap.
        assertFalse("Quick overlaps Films tab", quickTab.overlapsHorizontally(filmsTab))
        assertFalse("Films overlaps Papers tab", filmsTab.overlapsHorizontally(papersTab))
        assertFalse("Papers tab overlaps Close button", papersTab.overlapsHorizontally(closeBtn))

        // Rapid sequential tapping across Quick presets, Films, and Papers updates params live AND keeps panel open.
        compose.onNodeWithTag("${GrainLayoutTestTags.EDITOR_STOCK_PRESET_PREFIX}${GrainFilmLibrary.PRESET_ID_AIRY_400}")
            .performClick()
        compose.waitForIdle()
        assertEquals(GrainFilmLibrary.PRESET_ID_AIRY_400, state.grainPresetId)
        assertEquals(1, mutationCount)
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()

        compose.onNodeWithTag("${GrainLayoutTestTags.EDITOR_STOCK_PRESET_PREFIX}${GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200}")
            .performClick()
        compose.waitForIdle()
        assertEquals(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, state.grainPresetId)
        assertEquals(2, mutationCount)
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()

        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_FILMS).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Gold 200").performClick()
        compose.waitForIdle()
        assertEquals("kodak_gold_200", state.filmProfile)
        assertEquals(3, mutationCount)
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()

        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_PAPERS).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Crystal Archive II").performClick()
        compose.waitForIdle()
        assertEquals("fujifilm_crystal_archive_typeii", state.printProfile)
        assertEquals(4, mutationCount)
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()

        // Dismiss path 1: Close button (✕) returns to Single Dial.
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL_CLOSE).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertDoesNotExist()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).assertIsDisplayed()

        // Dismiss path 2: Re-tap top preset pill toggles panel closed.
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertDoesNotExist()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).assertIsDisplayed()

        // Dismiss path 3: Single tap on unobstructed preview viewport above dismisses panel.
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertIsDisplayed()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).assertDoesNotExist()
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).assertIsDisplayed()
    }

    @Test
    fun editorInlineStockPanel_narrow360dp_fontScale13_staysWithin40PercentAndUnobstructed() {
        setEditorContent(
            widthDp = 360.dp,
            heightDp = 640.dp, // 16:9 short + 360.dp ultra-narrow
            systemFontScale = 1.3f,
            filmGroups = sampleFilmGroups(),
            printGroups = samplePrintGroups(),
        )

        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val topBar = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_TOP_BAR).fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val bottomDeck = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BOTTOM_DECK).fetchSemanticsNode().boundsInRoot
        val stockPanel = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).fetchSemanticsNode().boundsInRoot
        val quickTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_QUICK).fetchSemanticsNode().boundsInRoot
        val filmsTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_FILMS).fetchSemanticsNode().boundsInRoot
        val papersTab = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_TAB_PAPERS).fetchSemanticsNode().boundsInRoot
        val closeBtn = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL_CLOSE).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(stockPanel, viewport, "StockPanel360")
        assertWithinContainer(quickTab, stockPanel, "QuickTab360")
        assertWithinContainer(filmsTab, stockPanel, "FilmsTab360")
        assertWithinContainer(papersTab, stockPanel, "PapersTab360")
        assertWithinContainer(closeBtn, stockPanel, "CloseBtn360")
        assertFalse("Quick overlaps Films on 360.dp", quickTab.overlapsHorizontally(filmsTab))
        assertFalse("Films overlaps Papers on 360.dp", filmsTab.overlapsHorizontally(papersTab))
        assertFalse("Papers overlaps Close on 360.dp", papersTab.overlapsHorizontally(closeBtn))

        val deckRatio = bottomDeck.height / viewport.height
        assertTrue("360x640 bottom deck ratio $deckRatio outside 0.35..0.41", deckRatio in 0.35f..0.41f)
        assertTrue("Top bar overlaps preview slot on 360.dp", topBar.bottom <= previewSlot.top + 1f)
        assertTrue("Preview slot overlaps bottom deck on 360.dp", previewSlot.bottom <= bottomDeck.top + 1f)
        assertTrue(
            "Preview viewport height too small on 360x640: ${previewSlot.height / compose.density.density}dp",
            previewSlot.height >= 300f * compose.density.density,
        )
    }

    @Test
    fun cameraHudAndShutterDeck_360x640_fontScale13_65x24_noOverlapNoClip() {
        val lenses = listOf(
            fakeLens("15mm", 15),
            fakeLens("23mm", 23),
            fakeLens("50mm", 50),
            fakeLens("100mm", 100),
        )
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                MaterialTheme {
                    val hazeState = rememberHazeState()
                    Column(
                        modifier = Modifier
                            .size(width = 360.dp, height = 640.dp)
                            .testTag("camera_viewport"),
                    ) {
                        BoxWithConstraints(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .testTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT),
                        ) {
                            val frameW = minOf(maxWidth, maxHeight * (3f / 4f))
                            Column(modifier = Modifier.fillMaxSize()) {
                                CameraTopBar(
                                    hazeState = hazeState,
                                    lens = lenses[1],
                                    aspectRatio = GrainAspectRatio.R65_24,
                                    lutEnabled = true,
                                    showGrid = true,
                                    flashMode = CameraFlashMode.AUTO,
                                    autoSaveGallery = true,
                                    onBack = {},
                                    onCycleAspectRatio = {},
                                    onToggleLut = {},
                                    onToggleGrid = {},
                                    onCycleFlash = {},
                                    onToggleGallerySave = {},
                                )
                                Box(Modifier.weight(1f))
                                CameraBottomControlBar(
                                    hazeState = hazeState,
                                    frameWidthDp = frameW.value,
                                    rearLenses = lenses,
                                    rearLensIndex = 1,
                                    useFront = false,
                                    effectiveLens = lenses[1],
                                    evSupported = true,
                                    evSliderOpen = false,
                                    evOffset = 0.7f,
                                    lutEnabled = true,
                                    peekingOriginal = false,
                                    onToggleEvSlider = {},
                                    onSelectRearLens = {},
                                    onPeekingChange = {},
                                    onToggleLut = {},
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(104.dp)
                                .testTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("camera_viewport").fetchSemanticsNode().boundsInRoot
        val topBar = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_TOP_BAR).fetchSemanticsNode().boundsInRoot
        val evPill = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_EV_PILL).fetchSemanticsNode().boundsInRoot
        val focalCapsule = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE).fetchSemanticsNode().boundsInRoot
        val peekPill = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_PEEK_PILL).fetchSemanticsNode().boundsInRoot
        val vfSlot = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_VIEWFINDER_SLOT).fetchSemanticsNode().boundsInRoot
        val shutterDeck = compose.onNodeWithTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(topBar, viewport, "CameraTopBar")
        assertWithinContainer(evPill, viewport, "CameraEvPill")
        assertWithinContainer(focalCapsule, viewport, "CameraFocalCapsule")
        assertWithinContainer(peekPill, viewport, "CameraPeekPill")
        assertWithinContainer(shutterDeck, viewport, "CameraShutterDeck")

        assertFalse("EV pill overlaps Focal capsule", evPill.overlaps2D(focalCapsule))
        assertFalse("Focal capsule overlaps Peek pill", focalCapsule.overlaps2D(peekPill))
        assertTrue("Viewfinder slot overlaps Shutter deck", vfSlot.bottom <= shutterDeck.top + 1f)
    }

    @Test
    fun lightboxTopBar_360dp_fontScale13_noOverlapNoClip() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                MaterialTheme {
                    val hazeState = rememberHazeState()
                    Box(
                        modifier = Modifier
                            .size(width = 360.dp, height = 160.dp)
                            .testTag("lightbox_viewport"),
                    ) {
                        LightboxTopBar(
                            hazeState = hazeState,
                            totalCount = 128,
                            pendingCount = 0,
                            activeStage = null,
                            importing = false,
                            onImport = {},
                            onOpenFolderLibrary = {},
                            onOpenSettings = {},
                            onOpenAbout = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("lightbox_viewport").fetchSemanticsNode().boundsInRoot
        val importBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_IMPORT_BUTTON).fetchSemanticsNode().boundsInRoot
        val moreBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_MORE_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(importBtn, viewport, "LightboxImport")
        assertWithinContainer(moreBtn, viewport, "LightboxMore")
        assertFalse("Import button overlaps More button", importBtn.overlapsHorizontally(moreBtn))
        assertTrue(
            "Import and More heights misaligned",
            abs(importBtn.height - moreBtn.height) <= 1.5f * compose.density.density,
        )
    }

    @Test
    fun lightboxTopBarWithSelectAndMultiSelectBars_360dp_fontScale13_noOverlapNoClip() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.3f)) {
                MaterialTheme {
                    val hazeState = rememberHazeState()
                    Column(
                        modifier = Modifier
                            .size(width = 360.dp, height = 360.dp)
                            .testTag("lightbox_multiselect_viewport"),
                    ) {
                        LightboxTopBar(
                            hazeState = hazeState,
                            totalCount = 128,
                            pendingCount = 0,
                            activeStage = null,
                            importing = false,
                            onImport = {},
                            onEnterSelectionMode = {},
                            onOpenFolderLibrary = {},
                            onOpenSettings = {},
                            onOpenAbout = {},
                        )
                        LightboxSelectionTopBar(
                            hazeState = hazeState,
                            selectedCount = 128,
                            totalCount = 128,
                            onExit = {},
                            onToggleSelectAll = {},
                        )
                        LightboxSelectionBottomBar(
                            hazeState = hazeState,
                            selectedCount = 128,
                            busy = false,
                            onEdit = {},
                            onExport = {},
                            onDelete = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("lightbox_multiselect_viewport").fetchSemanticsNode().boundsInRoot
        val selectBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECT_BUTTON).fetchSemanticsNode().boundsInRoot
        val importBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_IMPORT_BUTTON).fetchSemanticsNode().boundsInRoot
        val moreBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_MORE_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(selectBtn, viewport, "LightboxSelectBtn")
        assertWithinContainer(importBtn, viewport, "LightboxImportBtn")
        assertWithinContainer(moreBtn, viewport, "LightboxMoreBtn")
        assertFalse("Select overlaps Import on 360dp", selectBtn.overlapsHorizontally(importBtn))
        assertFalse("Import overlaps More on 360dp", importBtn.overlapsHorizontally(moreBtn))

        val exitBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EXIT_BUTTON).fetchSemanticsNode().boundsInRoot
        val countText = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_COUNT_TEXT).fetchSemanticsNode().boundsInRoot
        val allBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_ALL_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(exitBtn, viewport, "SelectionExit")
        assertWithinContainer(countText, viewport, "SelectionCount")
        assertWithinContainer(allBtn, viewport, "SelectionAll")
        assertFalse("Exit overlaps Count on 360dp", exitBtn.overlapsHorizontally(countText))
        assertFalse("Count overlaps SelectAll on 360dp", countText.overlapsHorizontally(allBtn))

        val bottomBar = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_BOTTOM_BAR).fetchSemanticsNode().boundsInRoot
        val editBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EDIT_BUTTON).fetchSemanticsNode().boundsInRoot
        val exportBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EXPORT_BUTTON).fetchSemanticsNode().boundsInRoot
        val deleteBtn = compose.onNodeWithTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_DELETE_BUTTON).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(bottomBar, viewport, "SelectionBottomBar")
        assertWithinContainer(editBtn, bottomBar, "SelectionEdit")
        assertWithinContainer(exportBtn, bottomBar, "SelectionExport")
        assertWithinContainer(deleteBtn, bottomBar, "SelectionDelete")
        assertFalse("Edit overlaps Export on 360dp", editBtn.overlapsHorizontally(exportBtn))
        assertFalse("Export overlaps Delete on 360dp", exportBtn.overlapsHorizontally(deleteBtn))
    }

    @Test
    fun landscapePolicy_capsBottomDeckAndStockPanelHeight() {
        assertEquals(122.4f, computeLandscapeBottomDeckMaxHeightDp(360f), 0.1f)
        assertEquals(129.2f, computeLandscapeBottomDeckMaxHeightDp(380f), 0.1f)
        assertEquals(136f, computeLandscapeBottomDeckMaxHeightDp(440f), 0.1f)
        assertEquals(104f, computeLandscapeBottomDeckMaxHeightDp(280f), 0.1f)

        val landscapeStock380 = computeInlineStockPanelHeightDp(380f, isLandscape = true)
        assertTrue("Landscape stock panel $landscapeStock380 should stay compact", landscapeStock380 in 132f..180f)
        val portraitStock915 = computeInlineStockPanelHeightDp(915f, isLandscape = false)
        assertTrue("Portrait stock panel $portraitStock915 unchanged", portraitStock915 > 320f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w960dp-h450dp-xhdpi")
    fun editorLandscape840x380_canvasPriority_compressedBottomDeck_andMergedFrameCounterInTopBar() {
        var stripToggleCount = 0
        var canvasCounterHidden = false
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.1f),
            ) {
                MaterialTheme {
                    Box(
                        modifier = Modifier
                            .size(width = 840.dp, height = 380.dp)
                            .testTag("test_viewport"),
                    ) {
                        GrainDarkroomEditorBody(
                            state = tungstenXpanState(),
                            filmGroups = sampleFilmGroups(),
                            printGroups = samplePrintGroups(),
                            canUndo = true,
                            canRedo = true,
                            hasPhoto = true,
                            previewBusy = false,
                            decoding = false,
                            redevelopingFullRes = false,
                            exportVisible = true,
                            exporting = false,
                            cropOpen = false,
                            onBack = {},
                            onUndo = {},
                            onRedo = {},
                            onShowHistory = {},
                            onRedevelop = {},
                            onExport = {},
                            onOpenCrop = {},
                            onResetLookDefaults = {},
                            onPhotoInfo = {},
                            onSwitchToProMode = {},
                            onParamsMutated = {},
                            onInteractingChange = {},
                            frameCounterPosition = 2,
                            frameCounterCount = 2,
                            folderStripOpen = false,
                            onToggleFolderStrip = { stripToggleCount++ },
                            cropPanelContent = {},
                            previewRegion = { _, _ ->
                                canvasCounterHidden = LocalHideCanvasFrameCounter.current
                                Box(Modifier.fillMaxSize())
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val densityPx = compose.density.density
        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val topBar = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_TOP_BAR).fetchSemanticsNode().boundsInRoot
        val aspectBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ASPECT_PILL).fetchSemanticsNode().boundsInRoot
        val counterBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_FRAME_COUNTER_PILL).fetchSemanticsNode().boundsInRoot
        val actionBounds = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_ACTION_CAPSULE).fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val bottomDeck = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_BOTTOM_DECK).fetchSemanticsNode().boundsInRoot
        val grainSlider = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_GRAIN_SLIDER).fetchSemanticsNode().boundsInRoot
        val singleDial = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL).fetchSemanticsNode().boundsInRoot

        // 1. Frame counter "2 / 2" is merged into the top bar, never orphaned on the canvas.
        assertTrue("Canvas frame counter must be hidden in landscape when merged into top bar", canvasCounterHidden)
        compose.onNodeWithText("2 / 2", useUnmergedTree = true).assertIsDisplayed()
        assertWithinContainer(counterBounds, topBar, "LandscapeFrameCounter")
        assertFalse("Aspect overlaps FrameCounter", aspectBounds.overlapsHorizontally(counterBounds))
        assertFalse("FrameCounter overlaps ActionCapsule", counterBounds.overlapsHorizontally(actionBounds))
        assertTrue(
            "FrameCounter centerY misaligned with Aspect centerY",
            abs(counterBounds.center.y - aspectBounds.center.y) <= 1.5f * densityPx,
        )
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_FRAME_COUNTER_PILL).performClick()
        compose.waitForIdle()
        assertEquals(1, stripToggleCount)

        // 2. Bottom control deck is strictly capped and both Grain slider & Single Dial are compressed.
        val maxDeckDp = computeLandscapeBottomDeckMaxHeightDp(380f)
        val deckHeightDp = bottomDeck.height / densityPx
        val grainHeightDp = grainSlider.height / densityPx
        val dialHeightDp = singleDial.height / densityPx
        assertTrue("Bottom deck height ${deckHeightDp}dp exceeds cap ${maxDeckDp}dp", deckHeightDp <= maxDeckDp + 1.5f)
        assertTrue("Grain slider height ${grainHeightDp}dp not compressed", grainHeightDp <= 34f)
        assertTrue("Single dial height ${dialHeightDp}dp not compressed", dialHeightDp <= 86f)

        // 3. Preview canvas gets generous vertical space (>= 52% of 380dp) with zero overlap.
        val previewRatio = previewSlot.height / viewport.height
        assertTrue("Landscape preview canvas ratio $previewRatio too small (< 0.52)", previewRatio >= 0.52f)
        assertWithinContainer(bottomDeck, viewport, "LandscapeBottomDeck")
        assertTrue("Top bar overlaps preview slot", topBar.bottom <= previewSlot.top + 1f)
        assertTrue("Preview slot overlaps bottom deck", previewSlot.bottom <= bottomDeck.top + 1f)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w960dp-h450dp-xhdpi")
    fun editorLandscape840x380_inlineStockPanel_keepsGenerousPreviewCanvas() {
        setEditorContent(
            widthDp = 840.dp,
            heightDp = 380.dp,
            systemFontScale = 1.1f,
            filmGroups = sampleFilmGroups(),
            printGroups = samplePrintGroups(),
        )
        compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PRESET_PILL).performClick()
        compose.waitForIdle()

        val viewport = compose.onNodeWithTag("test_viewport").fetchSemanticsNode().boundsInRoot
        val previewSlot = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT).fetchSemanticsNode().boundsInRoot
        val stockPanel = compose.onNodeWithTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL).fetchSemanticsNode().boundsInRoot

        assertWithinContainer(stockPanel, viewport, "LandscapeStockPanel")
        assertTrue(
            "Landscape preview ratio ${previewSlot.height / viewport.height} too small with stock panel open",
            previewSlot.height / viewport.height >= 0.42f,
        )
    }
}
