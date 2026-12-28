/*
 * Spektrafilm for Android — unit tests for Camera "原图" (Original) Sidecar persistence
 * and Editor unified gesture priority / HorizontalPager scroll gating. GPLv3.
 */
package com.spectrafilm.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OriginalCaptureAndGestureTest {

    @Test
    fun cameraOriginalModeSidecarRoundTripsWithoutOverwritingToClearAndKeepsZeroGrain() {
        val ctx = RuntimeEnvironment.getApplication()
        val originalSel = GrainFilmLibrary.originalSelection()
        assertTrue(originalSel.isOriginal)
        assertEquals(GrainFilmLibrary.PRESET_ID_ORIGINAL, originalSel.presetId)
        assertEquals(GrainFilmLibrary.ORIGINAL_DISPLAY_NAME, originalSel.displayName)
        assertEquals(0f, originalSel.baseGrainPercent, 1e-4f)

        // Build Sidecar state exactly as CameraDevelopQueue does for Camera "原图" capture.
        val originalState = GrainFilmLibrary.createOriginalParamsState(
            aspectRatioId = GrainAspectRatio.R3_2.id,
            aspectOrientationId = GrainAspectOrientation.PORTRAIT.id,
        )
        assertTrue(GrainFilmLibrary.isOriginalLook(originalState))
        assertNotEquals(GrainDefaultLook.DEFAULT_PRESET_ID, originalState.grainPresetId)
        assertFalse("Original mode must disable grain (0%)", originalState.grainActive)
        assertEquals(0f, GrainDialModel.readGrainPercent(originalState), 1e-4f)
        assertFalse("Original mode must disable halation", originalState.halationActive)
        assertFalse("Original mode must disable DIR couplers", originalState.couplersActive)
        assertFalse("Original mode must disable auto-exposure film metering", originalState.autoExposure)
        for (param in GrainDialParam.entries) {
            assertEquals("Dial $param must start at 0", 0f, GrainDialModel.readValue(originalState, param), 1e-4f)
        }

        // Persist through Presets JSON & decode into a fresh ParamsState (simulating Lightbox/Editor open).
        val json = Presets.toJsonString(originalState)
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(json), restored)

        assertTrue("Restored Sidecar must remain Original", GrainFilmLibrary.isOriginalLook(restored))
        assertEquals(GrainFilmLibrary.PRESET_ID_ORIGINAL, restored.grainPresetId)
        assertNotEquals("Must never default back to Clear", GrainDefaultLook.DEFAULT_PRESET_ID, restored.grainPresetId)
        assertFalse("Restored Original grain must stay OFF", restored.grainActive)
        assertEquals("Restored Original grain must stay 0%", 0f, GrainDialModel.readGrainPercent(restored), 1e-4f)
        assertEquals(GrainAspectRatio.R3_2.id, restored.aspectRatio)
        assertEquals(GrainAspectOrientation.PORTRAIT.id, restored.aspectOrientation)

        // Top bar preset capsule & Lightbox label must display "原图" (never "Clear").
        val capsuleTitle = GrainFilmLibrary.shortDisplayName(
            ctx = ctx,
            filmId = restored.filmProfile,
            printId = restored.printProfile,
            scanFilm = restored.scanFilm,
            presetId = restored.grainPresetId,
        )
        assertEquals(GrainFilmLibrary.ORIGINAL_DISPLAY_NAME, capsuleTitle)

        // Render cache key & interactive zoom snapshot must flag originalMode = true.
        val originalKey = buildPreviewGradeCacheKey(
            state = restored,
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/orig_1.dng",
            sourceKind = SourceKind.RAW,
            rotationDegrees = 0,
            fullEdge = 1080,
        )
        assertTrue(originalKey.originalMode)
        assertTrue(restored.captureInteractiveRenderSnapshot(1).isOriginalLook)

        // Manually selecting a curated film preset in the Editor exits Original mode cleanly.
        val clearPreset = GrainFilmLibrary.defaultSelection()
        val originalHash = GrainThumbConfigHash.compute(restored, 0)
        GrainFilmLibrary.applyPresetToEditor(restored, clearPreset)
        assertFalse(GrainFilmLibrary.isOriginalLook(restored))
        assertEquals(GrainDefaultLook.DEFAULT_PRESET_ID, restored.grainPresetId)
        assertTrue(restored.grainActive)
        assertEquals(GrainDefaultLook.BASE_GRAIN_PERCENT, GrainDialModel.readGrainPercent(restored), 1e-3f)
        assertEquals(
            "Clear",
            GrainFilmLibrary.shortDisplayName(
                ctx = ctx,
                filmId = restored.filmProfile,
                printId = restored.printProfile,
                scanFilm = restored.scanFilm,
                presetId = restored.grainPresetId,
            ),
        )
        val clearKey = buildPreviewGradeCacheKey(
            state = restored,
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/orig_1.dng",
            sourceKind = SourceKind.RAW,
            rotationDegrees = 0,
            fullEdge = 1080,
        )
        assertFalse(clearKey.originalMode)
        assertNotEquals(originalKey, clearKey)
        assertNotEquals(originalHash, GrainThumbConfigHash.compute(restored, 0))
    }

    @Test
    fun captureFilmRollPreservesOriginalDisplayNameAcrossPersistence() {
        val record = CapturedPhotoRecord(
            id = "orig_001",
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/orig_001.dng",
            sourceName = "orig_001.dng",
            isRaw = true,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = 1_700_000_000_000L,
            status = DevelopStatus.READY,
            filmDisplayName = GrainFilmLibrary.ORIGINAL_DISPLAY_NAME,
        )
        val decoded = CaptureFilmRoll.decode(CaptureFilmRoll.encode(listOf(record)))
        assertEquals(1, decoded.size)
        assertEquals(GrainFilmLibrary.ORIGINAL_DISPLAY_NAME, decoded.first().filmDisplayName)
    }

    @Test
    fun unifiedGesturePriorityGatesHorizontalPagerScrollCorrectly() {
        // 1.0x fit, single finger, not peeking -> HorizontalPager swipe enabled.
        assertTrue(shouldAllowHorizontalPagerScroll(scale = 1.0f, multiTouchActive = false, peekingOriginal = false))
        assertTrue(shouldAllowHorizontalPagerScroll(scale = 1.01f, multiTouchActive = false, peekingOriginal = false))

        // Priority 1: Multi-touch pinch immediately locks HorizontalPager even at 1.0x.
        assertFalse(shouldAllowHorizontalPagerScroll(scale = 1.0f, multiTouchActive = true, peekingOriginal = false))

        // Zoomed > 1.01x keeps HorizontalPager locked so single-finger pan browses image freely.
        assertFalse(shouldAllowHorizontalPagerScroll(scale = 1.02f, multiTouchActive = false, peekingOriginal = false))
        assertFalse(shouldAllowHorizontalPagerScroll(scale = 2.5f, multiTouchActive = false, peekingOriginal = false))

        // Priority 3: Press-and-hold original comparison locks HorizontalPager against jitter.
        assertFalse(shouldAllowHorizontalPagerScroll(scale = 1.0f, multiTouchActive = false, peekingOriginal = true))

        // Double-tap 1.0x <-> 2.5x transform remains exact and clamped.
        val view = IntSize(1080, 2400)
        val fitCenter = Offset(540f, 1200f)
        val clamp: (Offset, Float) -> Offset = { raw, s -> clampPanOffset(raw, view, s, 3f / 4f) }
        val (zoomedScale, zoomedOffset) = doubleTapZoomTransform(1.0f, Offset(700f, 1000f), fitCenter, clamp)
        assertEquals(DOUBLE_TAP_ZOOM, zoomedScale, 1e-4f)
        assertEquals(clamp(zoomedOffset, zoomedScale), zoomedOffset)

        val (fitScale, fitOffset) = doubleTapZoomTransform(zoomedScale, Offset(700f, 1000f), fitCenter, clamp)
        assertEquals(1.0f, fitScale, 1e-4f)
        assertEquals(Offset.Zero, fitOffset)
    }
}
