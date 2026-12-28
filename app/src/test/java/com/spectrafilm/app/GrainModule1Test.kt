/*
 * Spektrafilm for Android — Module 1 unit tests (skin tone, normalizer, Grain default look, lens labels). GPLv3.
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.CameraLensCatalog
import com.spectrafilm.app.camera.PreviewTransformMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GrainModule1Test {

    @Test
    fun skinToneZeroIsStrictNoOp() {
        val rgb = floatArrayOf(0.65f, 0.44f, 0.34f)
        val before = rgb.copyOf()
        SkinToneGrade.applyLinearRgb(rgb, 0f)
        assertEquals(before[0], rgb[0], 0f)
        assertEquals(before[1], rgb[1], 0f)
        assertEquals(before[2], rgb[2], 0f)
    }

    @Test
    fun skinTonePreservesNeutralGreysAndShiftsSkin() {
        // Pure neutral grey must stay neutral (weight = 0).
        val grey = floatArrayOf(0.42f, 0.42f, 0.42f)
        SkinToneGrade.applyLinearRgb(grey, 60f)
        assertEquals(0.42f, grey[0], 1e-4f)
        assertEquals(0.42f, grey[1], 1e-4f)
        assertEquals(0.42f, grey[2], 1e-4f)

        // Warm human skin tone should brighten subtly under positive skinTone.
        val skin = floatArrayOf(0.55f, 0.32f, 0.22f)
        val beforeLuma = 0.2126f * skin[0] + 0.7152f * skin[1] + 0.0722f * skin[2]
        SkinToneGrade.applyLinearRgb(skin, 40f)
        val afterLuma = 0.2126f * skin[0] + 0.7152f * skin[1] + 0.0722f * skin[2]
        assertTrue("Positive skinTone should subtly lift skin luminance ($beforeLuma -> $afterLuma)", afterLuma > beforeLuma)
    }

    @Test
    fun highlightGuardNeverInjectsHiddenNegativeEvOnBrightSkies() {
        // Both normal scenes and bright overcast sky scenes must return strictly 0 EV backoff.
        assertEquals(0f, AutoNormalizer.computeHighlightGuardEv(0.8f, 0.35f), 1e-6f)
        assertEquals(0f, AutoNormalizer.computeHighlightGuardEv(2.4f, 0.5f), 1e-6f)
        assertEquals(0f, AutoNormalizer.computeHighlightGuardEv(6.0f, 1.0f), 1e-6f)
    }

    @Test
    fun grainDefaultLookRoundTripsThroughPresetsJson() {
        val state = GrainDefaultLook.createParamsState()
        OperationalParamLimits.validate(state)
        val json = Presets.toJsonString(state)
        assertTrue("Sidecar JSON must carry baselineVersion=1", json.contains("\"baselineVersion\": 1"))
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(json), restored)

        assertEquals(GrainDefaultLook.BASELINE_VERSION, restored.baselineVersion)
        assertEquals(GrainDefaultLook.DEFAULT_PRESET_ID, restored.grainPresetId)
        assertEquals(GrainDefaultLook.FILM_PROFILE_ID, restored.filmProfile)
        assertEquals(GrainDefaultLook.PRINT_PROFILE_ID, restored.printProfile)
        assertEquals(GrainDefaultLook.BASE_SKIN_TONE, restored.skinTone, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV, restored.exposureCompensationEv, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_WB_TEMP, restored.creativeWbTemp, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_WB_TINT, restored.creativeWbTint, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_PREFLASH_EXPOSURE, restored.preflashExposure, 1e-5f)
        assertEquals(GrainDefaultLook.BASE_PREFLASH_Y_SHIFT, restored.preflashYFilterShift, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_PREFLASH_M_SHIFT, restored.preflashMFilterShift, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_COUPLERS_AMOUNT, restored.couplersAmount, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_HALATION_SPATIAL_SCALE, restored.halHalationSpatialScale, 1e-4f)
        assertFalse(restored.sceneLatitudeActive)
        // Verify fast-path GPU scan & coupler settings preserve chemistry while avoiding slow CPU fallbacks.
        assertFalse(restored.glareActive)
        assertEquals(0f, restored.scanUnsharpMask.first, 1e-6f)
        assertEquals(0f, restored.scanUnsharpMask.second, 1e-6f)
        assertTrue(restored.couplersActive)
        assertEquals(0f, restored.couplersDiffusionSizeUm, 1e-6f)
        assertTrue(restored.grainActive)
        assertTrue(restored.halationActive)

        val fallbackParams = state.toParams(useSpectralLutFallback = true)
        assertTrue(fallbackParams.settings.useEnlargerLut)
        assertTrue(fallbackParams.settings.useScannerLut)
        val defaultParams = state.toParams()
        assertFalse(defaultParams.settings.useEnlargerLut)
        assertFalse(defaultParams.settings.useScannerLut)
    }

    @Test
    fun colorGradeFast33LutMatchesExactMath() {
        // Verify the >=65536-pixel parallel 33^3 LUT path matches direct per-pixel math closely.
        val w = 320
        val h = 240 // 76,800 pixels -> hits parallel 33^3 LUT path
        val big = java.nio.ByteBuffer.allocateDirect(w * h * 3 * 4).order(java.nio.ByteOrder.nativeOrder())
        val fb = big.asFloatBuffer()
        val samples = arrayOf(
            floatArrayOf(0.50f, 0.50f, 0.50f), // neutral grey
            floatArrayOf(0.76f, 0.55f, 0.44f), // fair skin
            floatArrayOf(0.45f, 0.28f, 0.20f), // deep skin
            floatArrayOf(0.20f, 0.48f, 0.82f), // sky blue
        )
        for (i in 0 until w * h) {
            val s = samples[i % samples.size]
            fb.put(s[0]); fb.put(s[1]); fb.put(s[2])
        }
        ColorGrade.applyInPlace(
            big, w, h, com.spectrafilm.engine.ColorSpace.SRGB, true,
            saturation = 0f, vibrance = 0f, gamutCompress = 0f, skinTone = 25f,
        )
        val outFb = big.order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        for (idx in samples.indices) {
            val exactBuf = java.nio.ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.nativeOrder())
            exactBuf.asFloatBuffer().put(samples[idx])
            ColorGrade.applyInPlace(
                exactBuf, 1, 1, com.spectrafilm.engine.ColorSpace.SRGB, true,
                saturation = 0f, vibrance = 0f, gamutCompress = 0f, skinTone = 25f,
            )
            val ex = exactBuf.asFloatBuffer()
            assertEquals("sample $idx R", ex.get(0), outFb.get(idx * 3), 2e-3f)
            assertEquals("sample $idx G", ex.get(1), outFb.get(idx * 3 + 1), 2e-3f)
            assertEquals("sample $idx B", ex.get(2), outFb.get(idx * 3 + 2), 2e-3f)
        }
    }

    @Test
    fun dynamicZoomLabelsFormatAccuratelyAcrossFocalRanges() {
        assertEquals("0.5x", CameraLensCatalog.formatZoomLabel(12.0f, 24.0f))
        assertEquals("0.6x", CameraLensCatalog.formatZoomLabel(14.0f, 24.0f))
        assertEquals("0.7x", CameraLensCatalog.formatZoomLabel(15.4f, 22.9f))
        assertEquals("1x", CameraLensCatalog.formatZoomLabel(22.9f, 22.9f))
        assertEquals("2x", CameraLensCatalog.formatZoomLabel(48.0f, 24.0f))
        assertEquals("4.4x", CameraLensCatalog.formatZoomLabel(99.7f, 22.9f))
    }

    @Test
    fun previewTransformHandlesStandardCamera2StMatrixWithoutDoubleRotation() {
        // Standard AOSP Camera2 SurfaceTexture matrix for rear SENSOR_ORIENTATION=90
        // (mtxFlipV * mtxRot90): already rotated into upright portrait, det = -1 (not mirrored).
        val stRearRot90 = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f,
        )
        // Portrait (display=0): must apply 0° extra rotation, swap 1440x1080 -> 1080x1440, 1:1 crop in 3:4 view.
        val portrait = PreviewTransformMath.compute(
            stMatrix = stRearRot90,
            sensorOrientation = 90,
            isFrontCamera = false,
            displayDegrees = 0,
            bufferWidth = 1440,
            bufferHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1440,
        )
        assertEquals(0, portrait.extraCwDegrees)
        assertFalse(portrait.extraMirrorX)
        assertEquals(1080, portrait.orientedWidth)
        assertEquals(1440, portrait.orientedHeight)
        assertEquals(1f, portrait.cropScaleX, 1e-4f)
        assertEquals(1f, portrait.cropScaleY, 1e-4f)

        // Landscape CCW (display=90): compensates with 270° CW, swaps back to 1440x1080, center-crops in 16:9 view.
        val landscape = PreviewTransformMath.compute(
            stMatrix = stRearRot90,
            sensorOrientation = 90,
            isFrontCamera = false,
            displayDegrees = 90,
            bufferWidth = 1440,
            bufferHeight = 1080,
            viewWidth = 1920,
            viewHeight = 1080,
        )
        assertEquals(270, landscape.extraCwDegrees)
        assertFalse(landscape.extraMirrorX)
        assertEquals(1440, landscape.orientedWidth)
        assertEquals(1080, landscape.orientedHeight)
        assertEquals(1f, landscape.cropScaleX, 1e-4f)
        assertEquals(0.75f, landscape.cropScaleY, 1e-4f)
    }

    @Test
    fun previewTransformHandlesFrontCameraAutoMirrorAndLegacyUnrotatedStMatrix() {
        // Standard AOSP Camera2 SurfaceTexture matrix for front SENSOR_ORIENTATION=270 + FLIP_H:
        // off-diagonal with det = +1 (already rotated & mirrored).
        val stFrontMirrored = floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
        val front = PreviewTransformMath.compute(
            stMatrix = stFrontMirrored,
            sensorOrientation = 270,
            isFrontCamera = true,
            displayDegrees = 0,
            bufferWidth = 1440,
            bufferHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1440,
        )
        assertEquals(0, front.extraCwDegrees)
        assertFalse("Must not double-mirror when stMatrix already has FLIP_H", front.extraMirrorX)
        assertEquals(1080, front.orientedWidth)
        assertEquals(1440, front.orientedHeight)

        // Legacy HAL where stMatrix is pure vertical flip (no sensor rotation, no mirror).
        val stFlipVOnly = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
        val legacyRear = PreviewTransformMath.compute(
            stMatrix = stFlipVOnly,
            sensorOrientation = 90,
            isFrontCamera = false,
            displayDegrees = 0,
            bufferWidth = 1440,
            bufferHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1440,
        )
        assertEquals(90, legacyRear.extraCwDegrees)
        assertFalse(legacyRear.extraMirrorX)
        assertEquals(1080, legacyRear.orientedWidth)
        assertEquals(1440, legacyRear.orientedHeight)

        val legacyFront = PreviewTransformMath.compute(
            stMatrix = stFlipVOnly,
            sensorOrientation = 270,
            isFrontCamera = true,
            displayDegrees = 0,
            bufferWidth = 1440,
            bufferHeight = 1080,
            viewWidth = 1080,
            viewHeight = 1440,
        )
        assertEquals(270, legacyFront.extraCwDegrees)
        assertTrue("Must mirror front camera when stMatrix did not include FLIP_H", legacyFront.extraMirrorX)
    }
}
