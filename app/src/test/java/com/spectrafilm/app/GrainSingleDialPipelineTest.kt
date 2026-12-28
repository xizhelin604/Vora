/*
 * Spektrafilm for Android — unit tests verifying single-dial parameter propagation into
 * effective native engine params & render cache keys, Baseline v1 exposure calibration,
 * and centroid / double-tap zoom math. GPLv3.
 */
package com.spectrafilm.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import com.spectrafilm.libraw.WhiteBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrainSingleDialPipelineTest {

    private fun previewKeyFor(state: ParamsState): GradeCache.Key = buildPreviewGradeCacheKey(
        state = state,
        sourceUri = "content://com.spectrafilm.app.sharedsources/captured/test_frame.dng",
        sourceKind = SourceKind.RAW,
        rotationDegrees = 0,
        fullEdge = 1080,
    )

    private fun proxyCacheKeyFor(state: ParamsState): String {
        val req = DecodedSourceCache.Request(
            uri = "content://com.spectrafilm.app.sharedsources/captured/test_frame.dng",
            kind = SourceKind.RAW.name,
            authorizationRequired = false,
            whiteBalance = state.rawWhiteBalance,
            temperature = state.rawTemperature,
            tint = state.rawTint,
            creativeTemp = state.creativeWbTemp,
            creativeTint = state.creativeWbTint,
            filmBalance = "",
            rotationDegrees = 0,
            maxEdge = 1080,
        )
        return ProxyDiskCache.cacheKey(req, "size=12345;mtime=1;sample=abc", "app=1@1")
    }

    @Test
    fun singleDialExposureMutatesNativeParamsDisablesPrintAutoCompAndBustsCacheKey() {
        val baseState = GrainDefaultLook.createParamsState()
        val baseParams = baseState.toParams()
        val baseKey = previewKeyFor(baseState)
        val baseThumbHash = GrainThumbConfigHash.compute(baseState, 0)

        // Default Clear preset must have printExposureCompensation OFF so +0.30 EV actually applies.
        assertFalse(
            "Default Clear preset must disable printExposureCompensation so EV is not cancelled",
            baseParams.enlarger.printExposureCompensation,
        )
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV, baseParams.camera.exposureCompensationEv, 1e-4f)
        assertFalse("SDR/Linear ProPhoto input must not double-decode CCTF", baseParams.io.inputCctfDecoding)

        // Increase Exposure via single dial -> native params + cache key + thumb hash must all change.
        val edited = GrainDefaultLook.createParamsState()
        GrainDialModel.writeValue(edited, GrainDialParam.EXPOSURE, 1.25f)
        val plusParams = edited.toParams()
        val plusKey = previewKeyFor(edited)
        val plusThumbHash = GrainThumbConfigHash.compute(edited, 0)

        assertFalse(plusParams.enlarger.printExposureCompensation)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV + 1.25f, plusParams.camera.exposureCompensationEv, 1e-3f)
        assertNotEquals("Engine params must differ after EV dial change", baseParams, plusParams)
        assertNotEquals("GradeCache key must change after EV dial change", baseKey, plusKey)
        assertNotEquals("Thumbnail config hash must change after EV dial change", baseThumbHash, plusThumbHash)

        // Decrease Exposure via single dial -> distinct again.
        GrainDialModel.writeValue(edited, GrainDialParam.EXPOSURE, -1.50f)
        val minusParams = edited.toParams()
        val minusKey = previewKeyFor(edited)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV - 1.50f, minusParams.camera.exposureCompensationEv, 1e-3f)
        assertNotEquals(plusParams, minusParams)
        assertNotEquals(plusKey, minusKey)

        // Double-tap reset returns exact baseline params and cache key.
        GrainDialModel.resetValue(edited, GrainDialParam.EXPOSURE)
        assertEquals(baseParams, edited.toParams())
        assertEquals(baseKey, previewKeyFor(edited))
        assertEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))
    }

    @Test
    fun singleDialExposureDisablesPrintAutoCompEvenOnLegacyState() {
        val state = ParamsState().apply {
            scanFilm = false
            printExposureCompensation = true
            exposureCompensationEv = 0f
        }
        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, 0.80f)
        val params = state.toParams()
        assertEquals(0.80f, params.camera.exposureCompensationEv, 1e-3f)
        assertFalse(
            "Single-dial exposure write must disable printExposureCompensation on print stocks",
            params.enlarger.printExposureCompensation,
        )
    }

    @Test
    fun singleDialWbAndTintMutateDecodeRequestAndCacheKeys() {
        val baseState = GrainDefaultLook.createParamsState()
        val baseKey = previewKeyFor(baseState)
        val baseProxyKey = proxyCacheKeyFor(baseState)
        val baseThumbHash = GrainThumbConfigHash.compute(baseState, 0)

        val edited = GrainDefaultLook.createParamsState()
        GrainDialModel.writeValue(edited, GrainDialParam.WB_TEMP, 45f)
        val wbKey = previewKeyFor(edited)
        val wbProxyKey = proxyCacheKeyFor(edited)
        val wbThumbHash = GrainThumbConfigHash.compute(edited, 0)

        assertEquals(GrainDefaultLook.BASE_WB_TEMP + 45f, wbKey.decode.creativeTemp, 1e-3f)
        assertNotEquals("GradeCache key must change after WB dial edit", baseKey, wbKey)
        assertNotEquals("ProxyDiskCache key must change after WB dial edit", baseProxyKey, wbProxyKey)
        assertNotEquals("Thumbnail hash must change after WB dial edit", baseThumbHash, wbThumbHash)
        assertFalse(CreativeWhiteBalance.isNeutral(edited.creativeWbTemp, edited.creativeWbTint))

        GrainDialModel.writeValue(edited, GrainDialParam.WB_TINT, -30f)
        val tintKey = previewKeyFor(edited)
        val tintProxyKey = proxyCacheKeyFor(edited)
        val tintThumbHash = GrainThumbConfigHash.compute(edited, 0)

        assertEquals(GrainDefaultLook.BASE_WB_TINT - 30f, tintKey.decode.creativeTint, 1e-3f)
        assertNotEquals("GradeCache key must change after Tint dial edit", wbKey, tintKey)
        assertNotEquals("ProxyDiskCache key must change after Tint dial edit", wbProxyKey, tintProxyKey)
        assertNotEquals("Thumbnail hash must change after Tint dial edit", wbThumbHash, tintThumbHash)

        // Reset both restores exact baseline keys.
        GrainDialModel.resetValue(edited, GrainDialParam.WB_TEMP)
        GrainDialModel.resetValue(edited, GrainDialParam.WB_TINT)
        assertEquals(baseKey, previewKeyFor(edited))
        assertEquals(baseProxyKey, proxyCacheKeyFor(edited))
        assertEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))
    }

    @Test
    fun singleDialHighlightsMutatesNativeParamsAndCacheKeyInBothDirections() {
        val baseState = GrainDefaultLook.createParamsState()
        val baseParams = baseState.toParams()
        val baseKey = previewKeyFor(baseState)
        val baseThumbHash = GrainThumbConfigHash.compute(baseState, 0)

        // Negative highlights -> darkroom contrast mask engages.
        val edited = GrainDefaultLook.createParamsState()
        GrainDialModel.writeValue(edited, GrainDialParam.HIGHLIGHTS, -65f)
        val pullParams = edited.toParams()
        val pullKey = previewKeyFor(edited)
        assertTrue(pullParams.printRender.contrastMask.active)
        assertTrue(pullParams.printRender.contrastMask.highlights > 1.2f)
        assertNotEquals(baseParams, pullParams)
        assertNotEquals(baseKey, pullKey)
        assertNotEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))

        // Positive highlights -> upper-shoulder tone curve engages.
        GrainDialModel.writeValue(edited, GrainDialParam.HIGHLIGHTS, 65f)
        val liftParams = edited.toParams()
        val liftKey = previewKeyFor(edited)
        assertFalse(liftParams.printRender.contrastMask.active)
        assertTrue(liftParams.toneCurve.active)
        assertTrue(liftParams.toneCurve.master.points[3].second > 0.78f)
        assertNotEquals(baseParams, liftParams)
        assertNotEquals(pullParams, liftParams)
        assertNotEquals(baseKey, liftKey)
        assertNotEquals(pullKey, liftKey)

        // Double-tap reset returns exact baseline params and cache key.
        GrainDialModel.resetValue(edited, GrainDialParam.HIGHLIGHTS)
        assertEquals(baseParams, edited.toParams())
        assertEquals(baseKey, previewKeyFor(edited))
        assertEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))
    }

    @Test
    fun singleDialSkinTonePropagatesToZoomSnapshotAndThumbHash() {
        val baseState = GrainDefaultLook.createParamsState()
        val baseThumbHash = GrainThumbConfigHash.compute(baseState, 0)
        val baseSnap = baseState.captureInteractiveRenderSnapshot(1)

        val edited = GrainDefaultLook.createParamsState()
        GrainDialModel.writeValue(edited, GrainDialParam.SKIN_TONE, 50f)
        val editedSnap = edited.captureInteractiveRenderSnapshot(2)

        assertEquals(GrainDefaultLook.BASE_SKIN_TONE + 50f, editedSnap.skinTone, 1e-3f)
        assertNotEquals(baseSnap.skinTone, editedSnap.skinTone)
        assertNotEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))

        GrainDialModel.resetValue(edited, GrainDialParam.SKIN_TONE)
        assertEquals(GrainDefaultLook.BASE_SKIN_TONE, edited.captureInteractiveRenderSnapshot(3).skinTone, 1e-3f)
        assertEquals(baseThumbHash, GrainThumbConfigHash.compute(edited, 0))
    }

    @Test
    fun existingV1PresetSidecarUpgradesPrintExposureCompensationWhileLegacyV0StaysUntouched() {
        // Simulate an already-persisted v1 Clear sidecar saved with printExposureCompensation=true.
        val oldV1 = GrainDefaultLook.createParamsState().apply {
            printExposureCompensation = true
        }
        val restoredV1 = ParamsState()
        Presets.decode(Presets.parseImportJson(Presets.toJsonString(oldV1)), restoredV1)
        assertFalse(
            "Existing v1 curated-preset sidecar must upgrade printExposureCompensation to false",
            restoredV1.printExposureCompensation,
        )

        // Legacy v0 sidecar (baselineVersion == 0) must keep printExposureCompensation=true untouched.
        val legacyV0 = ParamsState().apply {
            baselineVersion = 0
            printExposureCompensation = true
        }
        val restoredV0 = ParamsState()
        Presets.decode(Presets.parseImportJson(Presets.toJsonString(legacyV0)), restoredV0)
        assertTrue(
            "Legacy v0 sidecar must remain byte-for-byte untouched",
            restoredV0.printExposureCompensation,
        )
    }

    @Test
    fun centroidZoomAndDoubleTapMathAnchorCleanlyWithoutJump() {
        val view = IntSize(1000, 1800)
        val aspect = 4f / 3f
        val fitCenter = Offset(view.width / 2f, view.height / 2f)
        val clamp: (Offset, Float) -> Offset = { raw, s -> clampPanOffset(raw, view, s, aspect) }

        // Pinching from 1.0x -> 1.06x -> 2.0x around an off-center centroid stays clamped & smooth.
        val centroid = Offset(680f, 820f)
        val (s1, o1) = applyCentroidZoomTransform(1f, Offset.Zero, centroid, fitCenter, 1.06f, Offset.Zero, clamp)
        assertEquals(1.06f, s1, 1e-4f)
        val (s2, o2) = applyCentroidZoomTransform(s1, o1, centroid, fitCenter, 2.0f / s1, Offset.Zero, clamp)
        assertEquals(2.0f, s2, 1e-4f)
        assertEquals(clamp(o2, s2), o2)

        // Pathological touch-driver zoom spike is clamped per-frame (no wild scale jump).
        val (sSpike, _) = applyCentroidZoomTransform(1.05f, Offset.Zero, centroid, fitCenter, 9.5f, Offset.Zero, clamp)
        assertEquals(1.05f * 2.0f, sSpike, 1e-4f)

        // Double-tap toggles 1.0x -> 2.5x -> 1.0x cleanly with pan clamping.
        val (dtScale, dtOffset) = doubleTapZoomTransform(1f, Offset(750f, 900f), fitCenter, clamp)
        assertEquals(DOUBLE_TAP_ZOOM, dtScale, 1e-4f)
        assertEquals(clamp(dtOffset, dtScale), dtOffset)
        assertTrue("Tapping right of centre should pan image left (negative X)", dtOffset.x < 0f)

        val (resetScale, resetOffset) = doubleTapZoomTransform(dtScale, Offset(750f, 900f), fitCenter, clamp)
        assertEquals(1f, resetScale, 1e-4f)
        assertEquals(Offset.Zero, resetOffset)
    }
}
