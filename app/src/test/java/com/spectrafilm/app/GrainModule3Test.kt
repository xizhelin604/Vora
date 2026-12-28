/*
 * Spektrafilm for Android — Module 3 & Baseline Offset v1 unit tests:
 *   - Version isolation: legacy v0 sidecar (no baselineVersion) stays untouched; v1 carries baselineVersion=1
 *   - Bidirectional single-dial absolute formula: engine = presetAbsolute + uiDialValue, UI starts at 0
 *   - Independent Grain slider absolute binding (15% / 12% / 40% / 45%) & manual reset to 0%
 *   - 4 quick film presets (Clear / Alpine / Tungsten / Mono) enums, values, LUT hash keys
 *   - B&W Mono disables WB / Tint / Skin Tone and zeroes them
 *   - Non-destructive preset switching in editor back to Clear
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrainModule3Test {

    @Test
    fun singleDialFiveParamsFollowBaselineOffsetFormulaAndRoundTripSidecar() {
        val state = GrainDefaultLook.createParamsState()

        // Fresh Baseline Offset v1 preset: UI dials all start at 0 while engine holds absolute values.
        for (p in GrainDialParam.entries) {
            assertEquals("Initial UI dial for $p must be 0", 0f, GrainDialModel.readValue(state, p), 1e-3f)
            assertFalse("Initial $p should not be modified", GrainDialModel.isModified(state, p))
        }
        assertEquals(0.30f, state.exposureCompensationEv, 1e-4f)
        assertEquals(0f, state.creativeWbTemp, 1e-4f)
        assertEquals(4f, state.creativeWbTint, 1e-4f)
        assertEquals(10f, state.skinTone, 1e-4f)
        assertEquals(0f, GrainDialModel.readRawHighlights(state), 0.5f)
        assertFalse("Baseline highlights (0%) must not engage contrastMask", state.contrastMaskActive)
        assertEquals(15f, GrainDialModel.readGrainPercent(state), 0.5f)

        // Apply UI dial offsets; engine = presetAbsolute + uiDialValue.
        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, 0.85f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TEMP, -24f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TINT, 17f)
        GrainDialModel.writeValue(state, GrainDialParam.HIGHLIGHTS, -50f)
        GrainDialModel.writeValue(state, GrainDialParam.SKIN_TONE, 35f)

        assertEquals(1.15f, state.exposureCompensationEv, 1e-3f) // +0.30 + 0.85
        assertEquals(-24f, state.creativeWbTemp, 1e-2f) // 0 + (-24)
        assertEquals(21f, state.creativeWbTint, 1e-2f) // +4 + 17
        assertEquals(-50f, GrainDialModel.readRawHighlights(state), 0.5f) // 0 + (-50)
        assertEquals(45f, state.skinTone, 1e-2f) // +10 + 35

        OperationalParamLimits.validate(state)

        // Round-trip through Presets Sidecar JSON exactly as Recipes.saveJson / restore does.
        val json = Presets.toJsonString(state)
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(json), restored)

        assertEquals(1, restored.baselineVersion)
        assertEquals(GrainFilmLibrary.PRESET_ID_AIRY_400, restored.grainPresetId)
        assertEquals(0.85f, GrainDialModel.readValue(restored, GrainDialParam.EXPOSURE), 1e-3f)
        assertEquals(-24f, GrainDialModel.readValue(restored, GrainDialParam.WB_TEMP), 1e-2f)
        assertEquals(17f, GrainDialModel.readValue(restored, GrainDialParam.WB_TINT), 1e-2f)
        assertEquals(-50f, GrainDialModel.readValue(restored, GrainDialParam.HIGHLIGHTS), 0.5f)
        assertEquals(35f, GrainDialModel.readValue(restored, GrainDialParam.SKIN_TONE), 1e-2f)

        // Verify negative highlights on print engages darkroom contrast mask.
        assertTrue(restored.contrastMaskActive)
        assertTrue(restored.contrastMaskHighlights > 1.0f)

        // Positive highlights (0 + 50 = +50) switches cleanly to monotonic upper-shoulder tone curve.
        GrainDialModel.writeValue(restored, GrainDialParam.HIGHLIGHTS, 50f)
        OperationalParamLimits.validate(restored)
        assertFalse(restored.contrastMaskActive)
        assertTrue(restored.toneCurveActive)
        assertEquals(50f, GrainDialModel.readValue(restored, GrainDialParam.HIGHLIGHTS), 0.5f)
        assertEquals(50f, GrainDialModel.readRawHighlights(restored), 0.5f)

        // Double-tap zero resets every single dial back to 0 (and engine back to preset baseline).
        for (p in GrainDialParam.entries) {
            GrainDialModel.resetValue(restored, p)
            assertEquals("Reset $p should display 0", 0f, GrainDialModel.readValue(restored, p), 1e-3f)
            assertFalse("Reset $p should not be modified", GrainDialModel.isModified(restored, p))
        }
        assertEquals(0.30f, restored.exposureCompensationEv, 1e-3f)
        assertEquals(0f, restored.creativeWbTemp, 1e-2f)
        assertEquals(4f, restored.creativeWbTint, 1e-2f)
        assertEquals(0f, GrainDialModel.readRawHighlights(restored), 0.5f)
        assertEquals(10f, restored.skinTone, 1e-2f)
        assertFalse("Baseline highlights (0%) leaves contrastMask off on reset", restored.contrastMaskActive)
        assertFalse(restored.toneCurveActive)
    }

    @Test
    fun legacyV0SidecarWithoutBaselineVersionRendersUnchangedWithoutV1Offset() {
        // Construct a legacy v0 sidecar (pre-Baseline v1): no baselineVersion field.
        val legacyState = ParamsState().apply {
            filmProfile = "kodak_portra_400"
            printProfile = "kodak_portra_endura"
            exposureCompensationEv = 0.35f
            creativeWbTemp = 8f
            creativeWbTint = 2f
            skinTone = 15f
            preflashExposure = 0f
            preflashYFilterShift = 0f
            preflashMFilterShift = 0f
            couplersAmount = 1.0f
            grainActive = true
            grainParticleAreaUm2 = 0.24f
        }
        val legacyJson = Presets.toJsonString(legacyState)
        assertFalse("Legacy v0 sidecar must not emit baselineVersion", legacyJson.contains("baselineVersion"))

        // Start from a v1 editor state to verify loading a legacy v0 sidecar wipes all v1 anchors.
        val editorState = GrainDefaultLook.createParamsState()
        assertEquals(1, editorState.baselineVersion)
        Presets.decode(Presets.parseImportJson(legacyJson), editorState)

        assertEquals(0, editorState.baselineVersion)
        assertEquals("", editorState.grainPresetId)
        assertEquals("kodak_portra_400", editorState.filmProfile)
        assertEquals("kodak_portra_endura", editorState.printProfile)
        assertEquals(0.35f, editorState.exposureCompensationEv, 1e-5f)
        assertEquals(8f, editorState.creativeWbTemp, 1e-5f)
        assertEquals(2f, editorState.creativeWbTint, 1e-5f)
        assertEquals(15f, editorState.skinTone, 1e-5f)
        assertEquals(0f, editorState.preflashExposure, 1e-5f)
        assertEquals(1.0f, editorState.couplersAmount, 1e-5f)
        // Zero anchors under v0 -> dials read exact legacy values directly.
        assertEquals(0.35f, GrainDialModel.readValue(editorState, GrainDialParam.EXPOSURE), 1e-3f)
        assertEquals(8f, GrainDialModel.readValue(editorState, GrainDialParam.WB_TEMP), 1e-2f)
    }

    @Test
    fun fourQuickPresetsMatchSpecAndSwitchCleanlyInEditor() {
        val quick = GrainFilmLibrary.CURATED_QUICK_STOCKS
        assertEquals("Camera quick strip must have exactly 4 presets", 4, quick.size)
        assertTrue("First preset must be default Clear", quick[0].isGrainDefault)

        // 1. Clear
        val airy = quick[0]
        assertEquals("Clear", airy.displayName)
        assertEquals("Clear", airy.shortLabel)
        assertEquals("kodak_portra_400", airy.filmId)
        assertEquals("kodak_portra_endura", airy.printId)
        assertEquals(0.30f, airy.baseExposureEv, 1e-5f)
        assertEquals(0f, airy.baseWbTemp, 1e-5f)
        assertEquals(4f, airy.baseWbTint, 1e-5f)
        assertEquals(0f, airy.baseHighlights, 1e-5f)
        assertEquals(10f, airy.baseSkinTone, 1e-5f)
        assertEquals(15f, airy.baseGrainPercent, 1e-5f)
        assertEquals(0.02f, airy.preflashExposure, 1e-5f)
        assertEquals(14f, airy.preflashYFilterShift, 1e-5f)
        assertEquals(22f, airy.preflashMFilterShift, 1e-5f)
        assertEquals(0.30f, airy.couplersAmount, 1e-5f)
        assertEquals(0.7f, airy.halationSpatialScale, 1e-5f)

        // 2. Alpine
        val clearSky = quick[1]
        assertEquals("Alpine", clearSky.displayName)
        assertEquals("Alpine", clearSky.shortLabel)
        assertEquals("fujifilm_c200", clearSky.filmId)
        assertEquals("fujifilm_crystal_archive_typeii", clearSky.printId)
        assertEquals(0.25f, clearSky.baseExposureEv, 1e-5f)
        assertEquals(-4f, clearSky.baseWbTemp, 1e-5f)
        assertEquals(0f, clearSky.baseWbTint, 1e-5f)
        assertEquals(-20f, clearSky.baseHighlights, 1e-5f)
        assertEquals(0f, clearSky.baseSkinTone, 1e-5f)
        assertEquals(12f, clearSky.baseGrainPercent, 1e-5f)
        assertEquals(0.03f, clearSky.preflashExposure, 1e-5f)
        assertEquals(-20f, clearSky.preflashYFilterShift, 1e-5f)
        assertEquals(-20f, clearSky.preflashMFilterShift, 1e-5f)
        assertEquals(0.8f, clearSky.couplersAmount, 1e-5f)

        // 3. Negative (Ricoh GR Negative Film — replaces Tungsten in the 4 quick slots)
        val negative = quick[2]
        assertEquals("Negative", negative.displayName)
        assertEquals("Negative", negative.shortLabel)
        assertEquals(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE, negative.presetId)
        assertEquals("kodak_portra_400", negative.filmId)
        assertEquals("kodak_portra_endura", negative.printId)
        assertEquals(0.10f, negative.baseExposureEv, 1e-5f)
        assertEquals(6f, negative.baseWbTemp, 1e-5f)
        assertEquals(0f, negative.baseWbTint, 1e-5f)
        assertEquals(-15f, negative.baseHighlights, 1e-5f)
        assertEquals(8f, negative.baseSkinTone, 1e-5f)
        assertEquals(-5f, negative.baseVignette, 1e-5f)
        assertEquals(11f, negative.baseGrainPercent, 1e-5f)
        assertEquals(0.02f, negative.preflashExposure, 1e-5f)
        assertEquals(0.30f, negative.couplersAmount, 1e-5f)
        assertEquals(0f, negative.halationAmount, 1e-5f)
        assertEquals(RicohNegativeGrade.PRESET_VERSION, negative.presetVersion)

        // Legacy Tungsten remains 100% resolvable by preset ID for historical Sidecar compatibility.
        val night = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_NIGHT_800T))
        assertEquals("Tungsten", night.displayName)
        assertEquals("Tungsten", night.shortLabel)
        assertEquals("cinestill_800t", night.filmId)
        assertEquals("kodak_portra_endura", night.printId)
        assertEquals(0.15f, night.baseExposureEv, 1e-5f)
        assertEquals(-8f, night.baseWbTemp, 1e-5f)
        assertEquals(-5f, night.baseWbTint, 1e-5f)
        assertEquals(-15f, night.baseHighlights, 1e-5f)
        assertEquals(8f, night.baseSkinTone, 1e-5f)
        assertEquals(40f, night.baseGrainPercent, 1e-5f)
        assertEquals(0.02f, night.preflashExposure, 1e-5f)
        assertEquals(0.20f, night.halationAmount, 1e-5f)

        // 4. Mono
        val bw = quick[3]
        assertEquals("Mono", bw.displayName)
        assertEquals("Mono", bw.shortLabel)
        assertEquals("kodak_tri_x_400", bw.filmId)
        assertEquals("ilford_multigrade_iv_rc", bw.printId)
        assertFalse(bw.scanFilm)
        assertEquals(-0.50f, bw.baseExposureEv, 1e-5f)
        assertEquals(0f, bw.baseWbTemp, 1e-5f)
        assertEquals(0f, bw.baseWbTint, 1e-5f)
        assertEquals(-15f, bw.baseHighlights, 1e-5f)
        assertEquals(0f, bw.baseSkinTone, 1e-5f)
        assertEquals(45f, bw.baseGrainPercent, 1e-5f)
        assertEquals(0.05f, bw.preflashExposure, 1e-5f)

        // Unique parameter-hashed LUT cache keys & sensitivity to parameter changes.
        val keys = quick.map { it.lutCacheKey }.toSet()
        assertEquals("Every quick preset must have a unique LUT cache key", 4, keys.size)
        assertNotEquals(
            "Changing a preset parameter must change its LUT cache key",
            airy.lutCacheKey,
            airy.copy(preflashYFilterShift = 10f).lutCacheKey,
        )
        val previousAiryV1 = airy.copy(
            printId = GrainDefaultLook.LEGACY_V1_PRINT_PROFILE_ID,
            baseExposureEv = -0.10f,
            baseWbTemp = -4f,
            baseHighlights = -10f,
            couplersAmount = 0.5f,
        )
        assertNotEquals(
            "Updated Clear LUT cache key must invalidate legacy dark v1 LUT cache",
            previousAiryV1.lutCacheKey,
            airy.lutCacheKey,
        )

        // Acceptance check #3: switch to Tungsten -> tweak -> switch to Mono (verify disabled controls) ->
        // switch back to Clear -> 5 dials are 0, grain slider shows 15%, draggable back to 0%.
        val state = GrainFilmLibrary.createParamsState(night)
        assertEquals(40f, GrainDialModel.readGrainPercent(state), 0.5f)
        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, 0.40f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TEMP, 12f)
        GrainDialModel.writeGrainPercent(state, 70f)

        // Switch to Mono
        GrainFilmLibrary.applyPresetToEditor(state, bw)
        assertEquals(45f, GrainDialModel.readGrainPercent(state), 0.5f)
        assertEquals(setOf(GrainDialParam.WB_TEMP, GrainDialParam.WB_TINT, GrainDialParam.SKIN_TONE), GrainDialModel.disabledParams(state))
        assertEquals(0f, state.creativeWbTemp, 1e-5f)
        assertEquals(0f, state.creativeWbTint, 1e-5f)
        assertEquals(0f, state.skinTone, 1e-5f)
        // Attempting to write a disabled color dial is a no-op.
        GrainDialModel.writeValue(state, GrainDialParam.WB_TEMP, 30f)
        assertEquals(0f, state.creativeWbTemp, 1e-5f)

        // Switch back to Clear
        GrainFilmLibrary.applyPresetToEditor(state, airy)
        OperationalParamLimits.validate(state)
        assertEquals(1, state.baselineVersion)
        assertEquals(GrainFilmLibrary.PRESET_ID_AIRY_400, state.grainPresetId)
        assertTrue(GrainDialModel.disabledParams(state).isEmpty())
        for (p in GrainDialParam.entries) {
            assertEquals("After switching back to Clear, $p dial must be 0", 0f, GrainDialModel.readValue(state, p), 1e-3f)
        }
        assertEquals(15f, GrainDialModel.readGrainPercent(state), 0.5f)

        // User drags grain back to 0% -> grain turns off cleanly.
        GrainDialModel.writeGrainPercent(state, 0f)
        assertFalse(state.grainActive)
        assertEquals(0f, GrainDialModel.readGrainPercent(state), 1e-3f)
    }

    @Test
    fun highlightsDialWorksInSlideModeWithoutPrintStage() {
        val state = GrainDefaultLook.createParamsState()
        state.scanFilm = true
        state.baselineHighlights = 0f

        GrainDialModel.writeValue(state, GrainDialParam.HIGHLIGHTS, -70f)
        OperationalParamLimits.validate(state)
        assertFalse("Slide mode skips print stage so uses tone curve instead of contrastMask", state.contrastMaskActive)
        assertTrue(state.toneCurveActive)
        assertEquals(-70f, GrainDialModel.readValue(state, GrainDialParam.HIGHLIGHTS), 0.5f)
    }

    @Test
    fun independentGrainSliderMapsSmoothlyAndStaysWithinEngineLimits() {
        val state = GrainDefaultLook.createParamsState()

        // Turning off grain at 0%
        GrainDialModel.writeGrainPercent(state, 0f)
        assertFalse(state.grainActive)
        assertEquals(0f, GrainDialModel.readGrainPercent(state), 1e-3f)

        // Sweeping across preset percentages & full range 1..100 validates & round-trips accurately.
        for (pct in listOf(5f, 12f, 15f, 40f, 45f, 75f, 100f)) {
            GrainDialModel.writeGrainPercent(state, pct)
            OperationalParamLimits.validate(state)
            assertTrue(state.grainActive)
            assertEquals("Grain round-trip for $pct%", pct, GrainDialModel.readGrainPercent(state), 0.5f)
        }

        // Sidecar JSON round-trip preserves exact grain strength.
        GrainDialModel.writeGrainPercent(state, 65f)
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(Presets.toJsonString(state)), restored)
        assertTrue(restored.grainActive)
        assertEquals(65f, GrainDialModel.readGrainPercent(restored), 0.5f)
    }

    @Test
    fun filmLibraryAutoPairsSilverPaperForBwAndRestoresColourPaper() {
        val bwSelection = GrainFilmLibrary.buildSelection(
            filmId = "kodak_tri_x_400",
            printId = "kodak_supra_endura",
            previousFilmId = "kodak_portra_400",
            lastColourPrint = "kodak_supra_endura",
        )
        assertEquals(SilverPrint.MULTIGRADE, bwSelection.printId)
        assertFalse(bwSelection.isGrainDefault)
        assertEquals(GrainFilmLibrary.PRESET_ID_BW_TRIX_400, bwSelection.presetId)

        val backToColour = GrainFilmLibrary.buildSelection(
            filmId = "kodak_gold_200",
            printId = SilverPrint.MULTIGRADE,
            previousFilmId = "kodak_tri_x_400",
            lastColourPrint = "kodak_supra_endura",
        )
        assertEquals("kodak_supra_endura", backToColour.printId)
    }

    @Test
    fun creativeWhiteBalanceInverseMatrixRecoversOriginalLinearRgb() {
        val cases = listOf(-4f to 4f, -8f to -5f, -45f to 28f, 62f to -33f, 0f to 0f)
        val sample = floatArrayOf(0.52f, 0.37f, 0.24f)
        for ((temp, tint) in cases) {
            val fwd = CreativeWhiteBalance.matrix(temp, tint)
            val inv = CreativeWhiteBalance.inverseMatrix(temp, tint)
            val r1 = fwd[0] * sample[0] + fwd[1] * sample[1] + fwd[2] * sample[2]
            val g1 = fwd[3] * sample[0] + fwd[4] * sample[1] + fwd[5] * sample[2]
            val b1 = fwd[6] * sample[0] + fwd[7] * sample[1] + fwd[8] * sample[2]
            val r2 = inv[0] * r1 + inv[1] * g1 + inv[2] * b1
            val g2 = inv[3] * r1 + inv[4] * g1 + inv[5] * b1
            val b2 = inv[6] * r1 + inv[7] * g1 + inv[8] * b1
            assertEquals("R recovery ($temp,$tint)", sample[0], r2, 1e-5f)
            assertEquals("G recovery ($temp,$tint)", sample[1], g2, 1e-5f)
            assertEquals("B recovery ($temp,$tint)", sample[2], b2, 1e-5f)
        }
    }

    @Test
    fun captureFilmRollV3PreservesFilmDisplayNameAndRevision() {
        val rec = CapturedPhotoRecord(
            id = "GRAIN_M3_TEST",
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/GRAIN_M3_TEST.dng",
            sourceName = "GRAIN_M3_TEST.dng",
            isRaw = true,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = 1700000010000L,
            status = DevelopStatus.READY,
            origin = PhotoOrigin.CAMERA,
            sourceExtension = "DNG",
            filmDisplayName = "Mono",
            revision = 4L,
        )
        val decoded = CaptureFilmRoll.decode(CaptureFilmRoll.encode(listOf(rec)))
        assertEquals(1, decoded.size)
        assertEquals("Mono", decoded[0].filmDisplayName)
        assertEquals(4L, decoded[0].revision)

        // Legacy persisted Chinese preset names normalize cleanly to the minimalist English names.
        val legacyCases = listOf(
            "\u901a\u900f 400" to "Clear",
            "\u6674\u7a7a\u5c71\u91ce" to "Alpine",
            "\u591c\u8272 800T" to "Tungsten",
            "\u9ed1\u767d 400" to "Mono",
        )
        for ((legacyName, expected) in legacyCases) {
            val legacyDecoded = CaptureFilmRoll.decode(
                CaptureFilmRoll.encode(listOf(rec.copy(filmDisplayName = legacyName))),
            )
            assertEquals(expected, legacyDecoded[0].filmDisplayName)
        }
    }

    @Test
    fun recentAiry400V1SidecarRefreshesInPlacePreservingAutoNormAndDialDeltas() {
        // 1. Untouched recent v1 Clear capture (legacy Supra Endura / -0.10 EV / -4% WB / -10% HL / 0.5 couplers).
        val legacyUntouched = GrainDefaultLook.createParamsState().apply {
            printProfile = GrainDefaultLook.LEGACY_V1_PRINT_PROFILE_ID
            autoNormExposureEv = -0.15f
            autoNormWbTemp = 6f
            autoNormWbTint = -2f
            baselineExposureEv = -0.25f // -0.15 + (-0.10)
            exposureCompensationEv = -0.25f
            baselineWbTemp = 2f // 6 + (-4)
            creativeWbTemp = 2f
            baselineWbTint = 2f // -2 + 4
            creativeWbTint = 2f
            baselineHighlights = -10f
            GrainDialModel.writeRawHighlights(this, -10f)
            couplersAmount = 0.5f
        }
        val legacyUntouchedJson = Presets.toJsonString(legacyUntouched)

        val refreshed = ParamsState()
        Presets.decode(Presets.parseImportJson(legacyUntouchedJson), refreshed)
        assertEquals(1, refreshed.baselineVersion)
        assertEquals("airy_400", refreshed.grainPresetId)
        assertEquals("kodak_portra_endura", refreshed.printProfile)
        assertEquals(0.15f, refreshed.baselineExposureEv, 1e-4f) // -0.15 + 0.30
        assertEquals(0.15f, refreshed.exposureCompensationEv, 1e-4f)
        assertEquals(6f, refreshed.baselineWbTemp, 1e-4f) // 6 + 0
        assertEquals(6f, refreshed.creativeWbTemp, 1e-4f)
        assertEquals(0f, refreshed.baselineHighlights, 1e-4f)
        assertEquals(0f, GrainDialModel.readRawHighlights(refreshed), 0.5f)
        assertFalse(refreshed.contrastMaskActive)
        assertEquals(0.30f, refreshed.couplersAmount, 1e-4f)
        // Untouched fields stay verbatim.
        assertEquals(2f, refreshed.creativeWbTint, 1e-4f)
        assertEquals(0.02f, refreshed.preflashExposure, 1e-5f)
        assertEquals(14f, refreshed.preflashYFilterShift, 1e-4f)
        assertEquals(22f, refreshed.preflashMFilterShift, 1e-4f)
        assertEquals(10f, refreshed.skinTone, 1e-4f)
        assertEquals(15f, GrainDialModel.readGrainPercent(refreshed), 0.5f)
        assertEquals(0.7f, refreshed.halHalationSpatialScale, 1e-4f)
        for (p in GrainDialParam.entries) {
            assertEquals("Refreshed untouched photo keeps $p dial at 0", 0f, GrainDialModel.readValue(refreshed, p), 1e-3f)
        }

        // 2. Recent v1 Clear photo with manual user dial tweaks preserves user deltas & stays idempotent.
        val legacyEdited = GrainDefaultLook.createParamsState().apply {
            printProfile = GrainDefaultLook.LEGACY_V1_PRINT_PROFILE_ID
            autoNormExposureEv = 0f
            autoNormWbTemp = 4f
            baselineExposureEv = -0.10f
            exposureCompensationEv = 0.10f // user dial +0.20 EV
            baselineWbTemp = 0f // 4 + (-4)
            creativeWbTemp = 5f // user dial +5
            baselineHighlights = -10f
            GrainDialModel.writeRawHighlights(this, -25f) // user dial -15
            couplersAmount = 0.5f
        }
        val editedRefreshed = ParamsState()
        Presets.decode(Presets.parseImportJson(Presets.toJsonString(legacyEdited)), editedRefreshed)
        assertEquals("kodak_portra_endura", editedRefreshed.printProfile)
        assertEquals(0.30f, editedRefreshed.baselineExposureEv, 1e-4f)
        assertEquals(0.50f, editedRefreshed.exposureCompensationEv, 1e-4f) // 0.30 + 0.20
        assertEquals(0.20f, GrainDialModel.readValue(editedRefreshed, GrainDialParam.EXPOSURE), 1e-3f)
        assertEquals(4f, editedRefreshed.baselineWbTemp, 1e-4f) // 4 + 0
        assertEquals(9f, editedRefreshed.creativeWbTemp, 1e-4f) // 4 + 5
        assertEquals(5f, GrainDialModel.readValue(editedRefreshed, GrainDialParam.WB_TEMP), 1e-2f)
        assertEquals(0f, editedRefreshed.baselineHighlights, 1e-4f)
        assertEquals(-15f, GrainDialModel.readRawHighlights(editedRefreshed), 0.5f)
        assertEquals(-15f, GrainDialModel.readValue(editedRefreshed, GrainDialParam.HIGHLIGHTS), 0.5f)
        assertEquals(0.30f, editedRefreshed.couplersAmount, 1e-4f)

        // Idempotent on second decode after persisting refreshed sidecar.
        val secondPass = ParamsState()
        Presets.decode(Presets.parseImportJson(Presets.toJsonString(editedRefreshed)), secondPass)
        assertEquals(editedRefreshed.exposureCompensationEv, secondPass.exposureCompensationEv, 1e-5f)
        assertEquals(editedRefreshed.creativeWbTemp, secondPass.creativeWbTemp, 1e-5f)
        assertEquals(GrainDialModel.readRawHighlights(editedRefreshed), GrainDialModel.readRawHighlights(secondPass), 0.5f)
        assertEquals(editedRefreshed.couplersAmount, secondPass.couplersAmount, 1e-5f)
    }

    @Test
    fun thumbConfigHashTracksPresetBaselineRecipeAndRollPersistence() {
        val currentAiry = GrainDefaultLook.createParamsState()
        val currentHash = GrainThumbConfigHash.compute(currentAiry, 0)
        assertEquals(12, currentHash.length)

        // Legacy dark v1 Clear vs updated lightened v1 Clear must produce distinct hashes.
        val legacyAiry = GrainDefaultLook.createParamsState().apply {
            printProfile = GrainDefaultLook.LEGACY_V1_PRINT_PROFILE_ID
            exposureCompensationEv = -0.10f
            baselineExposureEv = -0.10f
            creativeWbTemp = -4f
            baselineWbTemp = -4f
            baselineHighlights = -10f
            GrainDialModel.writeRawHighlights(this, -10f)
            couplersAmount = 0.5f
        }
        assertNotEquals(
            "Updated baseline must invalidate legacy thumbnail config hash",
            GrainThumbConfigHash.compute(legacyAiry, 0),
            currentHash,
        )

        // User dial edits and manual rotation must also change the config hash.
        val edited = GrainDefaultLook.createParamsState().also {
            GrainDialModel.writeValue(it, GrainDialParam.EXPOSURE, 0.25f)
        }
        assertNotEquals(currentHash, GrainThumbConfigHash.compute(edited, 0))
        assertNotEquals(currentHash, GrainThumbConfigHash.compute(currentAiry, 90))

        // CaptureFilmRoll persists renderConfigHash cleanly across encode/decode.
        val rec = CapturedPhotoRecord(
            id = "GRAIN_HASH_TEST",
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/GRAIN_HASH_TEST.dng",
            sourceName = "GRAIN_HASH_TEST.dng",
            isRaw = true,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = 1700000020000L,
            status = DevelopStatus.READY,
            origin = PhotoOrigin.CAMERA,
            sourceExtension = "DNG",
            filmDisplayName = "Clear",
            revision = 2L,
            renderConfigHash = currentHash,
        )
        val decoded = CaptureFilmRoll.decode(CaptureFilmRoll.encode(listOf(rec)))
        assertEquals(1, decoded.size)
        assertEquals(currentHash, decoded[0].renderConfigHash)
    }
}
