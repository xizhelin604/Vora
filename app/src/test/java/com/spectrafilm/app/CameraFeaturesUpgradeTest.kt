/*
 * Spektrafilm for Android — comprehensive unit tests for Vora camera upgrades:
 *  1. Multi-cam continuous zoom mapping across Architecture A / B / C, boundaries & ±5% hysteresis + 180ms debounce
 *  2. Android 10 (API <= 29) SCALER_CROP_REGION centered calculation & clamping + API 30+ CONTROL_ZOOM_RATIO
 *  3. Per-lens RAW/JPG capability detection, automatic sub-lens JPG downgrade & RAW highlight protection gating
 *  4. Hardware volume-key shutter interception policy (active, repeat suppression, overlays, background)
 *  5. RAW digitalZoomRatio Sidecar serialization, legacy compatibility, anti-double-crop check & pixel center-crop
 */
package com.spectrafilm.app

import android.view.KeyEvent
import com.spectrafilm.app.camera.CameraCapabilityProber
import com.spectrafilm.app.camera.CameraCaptureFormatPolicy
import com.spectrafilm.app.camera.CameraOpticalMetadataResolver
import com.spectrafilm.app.camera.CameraRequestPolicy
import com.spectrafilm.app.camera.CameraVolumeShutterPolicy
import com.spectrafilm.app.camera.CameraZoomControl
import com.spectrafilm.app.camera.CameraZoomEngine
import com.spectrafilm.app.camera.CrossLensSwitchDebouncer
import com.spectrafilm.app.camera.LensCaptureFormat
import com.spectrafilm.app.camera.LensOpenStrategy
import com.spectrafilm.app.camera.MultiCamZoomArchitecture
import com.spectrafilm.app.camera.PixelSize
import com.spectrafilm.app.camera.ProbedCameraDescriptor
import com.spectrafilm.app.camera.ProbedLensFacing
import com.spectrafilm.app.camera.SensorRect
import com.spectrafilm.app.camera.VolumeKeyShutterAction
import com.spectrafilm.app.camera.ZoomLensDescriptor
import com.spectrafilm.app.camera.ZoomRulerCoordinateSystem
import com.spectrafilm.app.camera.ZoomRulerDetentMapper
import com.spectrafilm.engine.LinearImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CameraFeaturesUpgradeTest {

    // --- 1. Multi-cam continuous zoom mapping, architecture adaptation, hysteresis & debounce ---

    @Test
    fun architectureA_logicalSingleStream_neverTriggersCameraSwitchAcrossFullRange() {
        val logicalLenses = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "0", sessionKey = "0:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
                equiv35mmMm = 14.4f, logicalZoomRatio = 0.6f, zoomRatioMin = 0.6f, zoomRatioMax = 10f, maxDigitalZoom = 8f,
            ),
            ZoomLensDescriptor(
                index = 1, cameraId = "0", sessionKey = "0:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
                equiv35mmMm = 24.0f, logicalZoomRatio = 1.0f, zoomRatioMin = 0.6f, zoomRatioMax = 10f, maxDigitalZoom = 8f,
            ),
            ZoomLensDescriptor(
                index = 2, cameraId = "0", sessionKey = "0:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
                equiv35mmMm = 48.0f, logicalZoomRatio = 2.0f, zoomRatioMin = 0.6f, zoomRatioMax = 10f, maxDigitalZoom = 8f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(logicalLenses, sdkInt = 34)
        assertEquals(MultiCamZoomArchitecture.LOGICAL_SINGLE_STREAM, plan.architecture)
        assertEquals(14.4f, plan.minEquiv35mm, 0.1f)
        assertTrue(plan.maxEquiv35mm >= 96f)

        // Seamless ultrawide (< 1.0x) -> standard -> tele on the exact same session
        val uw = CameraZoomEngine.mapTargetFocal(plan, 14.4f, currentLensIndex = 1, sdkInt = 34)
        assertFalse(uw.requiresCameraSwitch)
        assertEquals(0.6f, uw.hardwareZoomRatio, 0.02f)

        val street35 = CameraZoomEngine.mapTargetFocal(plan, 35.0f, currentLensIndex = 1, sdkInt = 34)
        assertFalse(street35.requiresCameraSwitch)
        assertEquals(35.0f / 24.0f, street35.hardwareZoomRatio, 0.02f)
        assertEquals(35, street35.resolvedEquiv35mmInt)

        val tele85 = CameraZoomEngine.mapTargetFocal(plan, 85.0f, currentLensIndex = 1, sdkInt = 34)
        assertFalse(tele85.requiresCameraSwitch)
        assertEquals(85.0f / 24.0f, tele85.hardwareZoomRatio, 0.02f)
    }

    @Test
    fun architectureB_physicalMultiCam_mapsRangesClampsCeilingAndAppliesHysteresis() {
        // Triple physical rear array: 15mm ultrawide, 23mm main, 100mm periscope tele
        val physicalLenses = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "4", sessionKey = "4:none:RAW_DNG:4080x3060",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 15f, zoomRatioMin = 1f, zoomRatioMax = 6f, maxDigitalZoom = 6f,
            ),
            ZoomLensDescriptor(
                index = 1, cameraId = "2", sessionKey = "2:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 23f, zoomRatioMin = 1f, zoomRatioMax = 10f, maxDigitalZoom = 10f,
            ),
            ZoomLensDescriptor(
                index = 2, cameraId = "3", sessionKey = "3:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 100f, zoomRatioMin = 1f, zoomRatioMax = 20f, maxDigitalZoom = 20f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(physicalLenses, sdkInt = 35)
        assertEquals(MultiCamZoomArchitecture.PHYSICAL_MULTI_CAMERA, plan.architecture)
        assertEquals(15f, plan.minEquiv35mm, 0.01f)
        // Top lens clamped to quality ceiling min(hwMax=20x, 4.0x) = 400mm
        assertEquals(400f, plan.maxEquiv35mm, 0.1f)

        // Landmarks contain physical optical focals (15, 23, 100) + classic street focals (28, 35, 50, 85, 135)
        val landmarkMm = plan.landmarks.map { it.equiv35mmMm.toInt() }
        assertTrue(15 in landmarkMm && 23 in landmarkMm && 100 in landmarkMm)
        assertTrue(28 in landmarkMm && 35 in landmarkMm && 50 in landmarkMm && 85 in landmarkMm && 135 in landmarkMm)

        // In-lens digital zoom on main 23mm -> 35mm (~1.52x) stays on main lens with zero reopen
        val at35 = CameraZoomEngine.mapTargetFocal(plan, 35f, currentLensIndex = 1, applyHysteresis = true, sdkInt = 35)
        assertEquals(1, at35.targetLensIndex)
        assertFalse(at35.requiresCameraSwitch)
        assertEquals(35f / 23f, at35.hardwareZoomRatio, 0.01f)
        assertEquals(35f / 23f, at35.digitalCropRatio, 0.01f)

        // Upward ±5% hysteresis around 100mm boundary:
        //  - At 102mm (< 105mm), stays on 23mm main (~4.43x <= 5.0x bridge cap) without thrashing
        val at102FromMain = CameraZoomEngine.mapTargetFocal(plan, 102f, currentLensIndex = 1, applyHysteresis = true, sdkInt = 35)
        assertEquals(1, at102FromMain.targetLensIndex)
        assertFalse(at102FromMain.requiresCameraSwitch)

        //  - At 105.5mm (>= 100 * 1.05), transitions to 100mm periscope tele
        val at106FromMain = CameraZoomEngine.mapTargetFocal(plan, 105.5f, currentLensIndex = 1, applyHysteresis = true, sdkInt = 35)
        assertEquals(2, at106FromMain.targetLensIndex)
        assertTrue(at106FromMain.requiresCameraSwitch)
        assertEquals(1.055f, at106FromMain.hardwareZoomRatio, 0.01f)

        // Tight downward hysteresis (~98.5% native focal) from 100mm tele so 1.0x floor never traps scrubbing:
        //  - At 99.0mm (> 100 * 0.985 = 98.5mm), stays on 100mm tele
        val at99FromTele = CameraZoomEngine.mapTargetFocal(plan, 99.0f, currentLensIndex = 2, applyHysteresis = true, sdkInt = 35)
        assertEquals(2, at99FromTele.targetLensIndex)
        assertFalse(at99FromTele.requiresCameraSwitch)
        assertEquals(1.0f, at99FromTele.hardwareZoomRatio, 1e-4f)

        //  - At 98.0mm (<= 98.5mm), steps cleanly back down to 23mm main (~4.26x)
        val at98FromTele = CameraZoomEngine.mapTargetFocal(plan, 98.0f, currentLensIndex = 2, applyHysteresis = true, sdkInt = 35)
        assertEquals(1, at98FromTele.targetLensIndex)
        assertTrue(at98FromTele.requiresCameraSwitch)
        assertEquals(98.0f / 23f, at98FromTele.hardwareZoomRatio, 0.02f)

        // Extreme request beyond 400mm clamps cleanly to 4.0x on 100mm tele
        val at999 = CameraZoomEngine.mapTargetFocal(plan, 999f, currentLensIndex = 2, applyHysteresis = true, sdkInt = 35)
        assertEquals(2, at999.targetLensIndex)
        assertEquals(4.0f, at999.hardwareZoomRatio, 1e-4f)
        assertEquals(400, at999.resolvedEquiv35mmInt)

        // Direct tap snap bypasses hysteresis and resets digital zoom to 1.0x
        val directSnap = CameraZoomEngine.snapToLens(plan, lensIndex = 2, currentLensIndex = 1, sdkInt = 35)
        assertEquals(2, directSnap.targetLensIndex)
        assertEquals(1.0f, directSnap.hardwareZoomRatio, 1e-4f)
        assertEquals(1.0f, directSnap.digitalCropRatio, 1e-4f)
        assertTrue(directSnap.requiresCameraSwitch)
    }

    @Test
    fun architectureB_crossLensDebouncer_suppressesRapidBackAndForthThrashing() {
        val debouncer = CrossLensSwitchDebouncer(debounceMs = 180L)

        // Oscillating across boundary within <180ms must never trigger a camera switch
        assertNull(debouncer.update(activeLensIndex = 1, desiredLensIndex = 2, nowMs = 1000L))
        assertNull(debouncer.update(activeLensIndex = 1, desiredLensIndex = 2, nowMs = 1120L))
        // User scrubs back into lens 1 before 180ms -> cancels pending switch
        assertNull(debouncer.update(activeLensIndex = 1, desiredLensIndex = 1, nowMs = 1150L))
        assertNull(debouncer.pendingTarget())

        // Deliberate move into lens 2 held for >= 180ms commits cleanly once
        assertNull(debouncer.update(activeLensIndex = 1, desiredLensIndex = 2, nowMs = 2000L))
        assertNull(debouncer.update(activeLensIndex = 1, desiredLensIndex = 2, nowMs = 2179L))
        assertEquals(2, debouncer.update(activeLensIndex = 1, desiredLensIndex = 2, nowMs = 2180L))
        assertNull(debouncer.pendingTarget())

        // Finger release flushes a pending target immediately without waiting the full 180ms
        assertNull(debouncer.update(activeLensIndex = 2, desiredLensIndex = 1, nowMs = 3000L))
        assertEquals(1, debouncer.flushOnRelease(activeLensIndex = 2))
        assertNull(debouncer.flushOnRelease(activeLensIndex = 2))
    }

    @Test
    fun architectureC_singleRearCamera_degradesGracefullyWithDigitalZoomAndClassicTicks() {
        val singleLens = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "0", sessionKey = "0:none:RAW_DNG:4000x3000",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 24f, zoomRatioMin = 1f, zoomRatioMax = 8f, maxDigitalZoom = 8f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(singleLens, sdkInt = 29)
        assertEquals(MultiCamZoomArchitecture.SINGLE_LENS_DIGITAL, plan.architecture)
        assertTrue(plan.supportsContinuousZoom)
        assertEquals(24f, plan.minEquiv35mm, 0.01f)
        assertEquals(96f, plan.maxEquiv35mm, 0.1f) // 24mm * 4.0x cap

        val landmarks = plan.landmarks.map { it.equiv35mmMm.toInt() }
        assertTrue("Single lens keeps classic 28/35/50/85mm ticks", 28 in landmarks && 35 in landmarks && 50 in landmarks && 85 in landmarks)

        val at50 = CameraZoomEngine.mapTargetFocal(plan, 50f, currentLensIndex = 0, sdkInt = 29)
        assertEquals(0, at50.targetLensIndex)
        assertFalse(at50.requiresCameraSwitch)
        assertEquals(50f / 24f, at50.hardwareZoomRatio, 0.01f)
    }

    // --- 2. Android 10 (API <= 29) SCALER_CROP_REGION & API 30+ CONTROL_ZOOM_RATIO ---

    @Test
    fun api29ScalerCropRegion_centersAccuratelyAndClampsBoundsAcrossEdgeCases() {
        val active = SensorRect(left = 100, top = 50, right = 4100, bottom = 3050) // 4000x3000 with non-zero origin

        // 1.0x or <1.0x returns exact full activeArray
        val z1 = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedZoomRatio = 0.5f,
            zoomRatioMin = 1f,
            zoomRatioMax = 4f,
            maxDigitalZoom = 4f,
            activeArray = active,
            sdkInt = 29,
        )
        assertEquals(CameraZoomControl.CropRegion(active), z1)

        // 2.0x -> centered 2000x1500 inside [100..4100, 50..3050] => [1100, 800, 3100, 2300]
        val z2 = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedZoomRatio = 2.0f,
            zoomRatioMin = 1f,
            zoomRatioMax = 4f,
            maxDigitalZoom = 4f,
            activeArray = active,
            sdkInt = 29,
        )
        assertEquals(CameraZoomControl.CropRegion(SensorRect(1100, 800, 3100, 2300)), z2)

        // Request exceeding maxDigitalZoom (99x > max 4x) clamps to 4.0x (1000x750) strictly inside activeArray
        val zOver = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedZoomRatio = 99.0f,
            zoomRatioMin = 1f,
            zoomRatioMax = 4f,
            maxDigitalZoom = 4f,
            activeArray = active,
            sdkInt = 29,
        )
        val rectOver = (zOver as CameraZoomControl.CropRegion).rect
        assertEquals(1000, rectOver.width)
        assertEquals(750, rectOver.height)
        assertTrue(rectOver.left >= active.left && rectOver.right <= active.right)
        assertTrue(rectOver.top >= active.top && rectOver.bottom <= active.bottom)
        // Strictly centered
        assertEquals((active.left + active.right) / 2, (rectOver.left + rectOver.right) / 2)
        assertEquals((active.top + active.bottom) / 2, (rectOver.top + rectOver.bottom) / 2)

        // API 30+ physical lens clamps <1.0f up to 1.0f while logical zoom allows 0.6f
        val api30Phys = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedZoomRatio = 0.6f,
            zoomRatioMin = 0.6f,
            zoomRatioMax = 6f,
            maxDigitalZoom = 6f,
            activeArray = active,
            sdkInt = 30,
        )
        assertEquals(CameraZoomControl.ZoomRatio(1.0f), api30Phys)

        val api30Logical = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            requestedZoomRatio = 0.6f,
            zoomRatioMin = 0.6f,
            zoomRatioMax = 6f,
            maxDigitalZoom = 6f,
            activeArray = active,
            sdkInt = 30,
        )
        assertEquals(CameraZoomControl.ZoomRatio(0.6f), api30Logical)
    }

    // --- 3. Per-lens RAW/JPG downgrade ---

    @Test
    fun perLensRawPreference_autoDowngradesUnsupportedSubLensToJpeg() {
        val descriptors = listOf(
            // Main 24mm supports both RAW (4096x3072) and JPEG (4000x3000)
            ProbedCameraDescriptor(
                cameraId = "2", facing = ProbedLensFacing.BACK, isInCameraIdList = true,
                isLogicalMultiCamera = false, focalLengthsMm = listOf(6.8f), apertures = listOf(1.8f),
                sensorPhysicalWidthMm = 9.8f, sensorPhysicalHeightMm = 7.35f,
                hasRawCapability = true,
                rawOutputSizes = listOf(PixelSize(4096, 3072)),
                jpegOutputSizes = listOf(PixelSize(4000, 3000)),
                previewOutputSizes = listOf(PixelSize(1440, 1080)),
            ),
            // Ultrawide 14mm does NOT support RAW_SENSOR (JPEG only)
            ProbedCameraDescriptor(
                cameraId = "4", facing = ProbedLensFacing.BACK, isInCameraIdList = true,
                isLogicalMultiCamera = false, focalLengthsMm = listOf(2.0f), apertures = listOf(2.2f),
                sensorPhysicalWidthMm = 5.2f, sensorPhysicalHeightMm = 3.9f,
                hasRawCapability = false,
                rawOutputSizes = emptyList(),
                jpegOutputSizes = listOf(PixelSize(4000, 3000)),
                previewOutputSizes = listOf(PixelSize(1440, 1080)),
            ),
        )
        val catalog = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 34)
        val ultrawide = catalog.rearLenses[0]
        val main = catalog.rearLenses[1]

        // User prefers RAW:
        //  1) Main lens -> RAW_DNG with binned RAW size
        val mainRaw = CameraCaptureFormatPolicy.resolve(
            lens = main,
            preferredFormat = CameraCaptureFormat.RAW,
        )
        assertEquals(LensCaptureFormat.RAW_DNG, mainRaw.effectiveFormat)
        assertTrue(mainRaw.isRaw)
        assertFalse(mainRaw.autoDowngradedToJpeg)
        assertEquals(PixelSize(4096, 3072), mainRaw.captureSize)

        //  2) Non-RAW ultrawide -> automatically downgrades to JPEG_FALLBACK, never requests RAW
        val uwAutoJpg = CameraCaptureFormatPolicy.resolve(
            lens = ultrawide,
            preferredFormat = CameraCaptureFormat.RAW,
        )
        assertEquals(LensCaptureFormat.JPEG_FALLBACK, uwAutoJpg.effectiveFormat)
        assertFalse(uwAutoJpg.isRaw)
        assertTrue(uwAutoJpg.autoDowngradedToJpeg)
        assertEquals(PixelSize(4000, 3000), uwAutoJpg.captureSize)

        //  3) Switching back to main while preference is still RAW automatically restores RAW_DNG
        val mainRestored = CameraCaptureFormatPolicy.resolve(
            lens = main,
            preferredFormat = CameraCaptureFormat.RAW,
        )
        assertTrue(mainRestored.isRaw)
        assertFalse(mainRestored.autoDowngradedToJpeg)

        //  4) User explicitly toggles to JPEG -> main lens switches to its validated JPEG size
        val mainJpg = CameraCaptureFormatPolicy.resolve(
            lens = main,
            preferredFormat = CameraCaptureFormat.JPEG,
        )
        assertEquals(LensCaptureFormat.JPEG_FALLBACK, mainJpg.effectiveFormat)
        assertFalse(mainJpg.isRaw)
        assertFalse(mainJpg.autoDowngradedToJpeg)
        assertEquals(PixelSize(4000, 3000), mainJpg.captureSize)
    }

    // --- 4. Hardware volume-key shutter policy ---

    @Test
    fun volumeKeyShutterPolicy_triggersOnlyInActiveUnobstructedCameraAndIgnoresLongPressRepeat() {
        // Active viewfinder, enabled, unobstructed, first ACTION_DOWN -> TRIGGER_SHUTTER
        assertEquals(
            VolumeKeyShutterAction.TRIGGER_SHUTTER,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = true, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, action = KeyEvent.ACTION_DOWN, repeatCount = 0,
            ),
        )
        assertEquals(
            VolumeKeyShutterAction.TRIGGER_SHUTTER,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = true, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_UP, action = KeyEvent.ACTION_DOWN, repeatCount = 0,
            ),
        )

        // Long-press repeatCount > 0 -> consume to block system volume HUD without burst-firing
        assertEquals(
            VolumeKeyShutterAction.CONSUME_ONLY,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = true, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, action = KeyEvent.ACTION_DOWN, repeatCount = 3,
            ),
        )

        // ACTION_UP -> PASS_THROUGH
        assertEquals(
            VolumeKeyShutterAction.PASS_THROUGH,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = true, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, action = KeyEvent.ACTION_UP, repeatCount = 0,
            ),
        )

        // Left camera / backgrounded / sheet open / setting disabled -> immediately PASS_THROUGH
        assertEquals(
            VolumeKeyShutterAction.PASS_THROUGH,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = false, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, action = KeyEvent.ACTION_DOWN, repeatCount = 0,
            ),
        )
        assertEquals(
            VolumeKeyShutterAction.PASS_THROUGH,
            CameraVolumeShutterPolicy.evaluate(
                enabled = true, isCameraForegroundActive = true, hasBlockingOverlay = true,
                keyCode = KeyEvent.KEYCODE_VOLUME_UP, action = KeyEvent.ACTION_DOWN, repeatCount = 0,
            ),
        )
        assertEquals(
            VolumeKeyShutterAction.PASS_THROUGH,
            CameraVolumeShutterPolicy.evaluate(
                enabled = false, isCameraForegroundActive = true, hasBlockingOverlay = false,
                keyCode = KeyEvent.KEYCODE_VOLUME_DOWN, action = KeyEvent.ACTION_DOWN, repeatCount = 0,
            ),
        )
    }

    // --- 5. RAW digitalZoomRatio Sidecar round-trip, legacy compatibility & anti-double-crop ---

    @Test
    fun rawDigitalZoomSidecar_roundTripsPreservesLegacyDefaultsAndGuardsAgainstDoubleCrop() {
        // Legacy sidecar without digitalZoomRatio defaults strictly to 1.0f and omits JSON key
        val legacy = GrainDefaultLook.createParamsState()
        val legacyJson = Presets.toJsonString(legacy)
        assertFalse(legacyJson.contains("digitalZoomRatio"))
        val decodedLegacy = ParamsState()
        Presets.decode(Presets.parseImportJson(legacyJson), decodedLegacy)
        assertEquals(1.0f, decodedLegacy.digitalZoomRatio, 1e-5f)
        assertEquals(0, decodedLegacy.rawSensorFullWidth)
        assertEquals(0, decodedLegacy.rawSensorFullHeight)

        // Zoomed RAW sidecar persists digitalZoomRatio + rawSensorFullSize + optical equiv35mm
        val zoomed = GrainDefaultLook.createParamsState().apply {
            digitalZoomRatio = 2.0f
            rawSensorFullWidth = 4096
            rawSensorFullHeight = 3072
            sourceCameraMetadata = SourceCameraMetadata(
                make = "vivo",
                model = "V2324A",
                focalLengthMm = 8.67f,
                equivFocalLength35mm = 46,
                aperture = 1.75f,
                digitalZoomRatio = 2.0f,
            )
        }
        val zoomedJson = Presets.toJsonString(zoomed)
        assertTrue(zoomedJson.contains("digitalZoomRatio"))
        assertTrue(zoomedJson.contains("rawSensorFullSize"))

        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(zoomedJson), restored)
        assertEquals(2.0f, restored.digitalZoomRatio, 1e-4f)
        assertEquals(4096, restored.rawSensorFullWidth)
        assertEquals(3072, restored.rawSensorFullHeight)
        assertEquals(46, restored.sourceCameraMetadata.equivFocalLength35mm)

        // Applying another look via decodeLook must NEVER overwrite the target photo's digitalZoomRatio
        val target = GrainDefaultLook.createParamsState().apply {
            digitalZoomRatio = 1.52f
            rawSensorFullWidth = 4096
            rawSensorFullHeight = 3072
        }
        Presets.decodeLook(Presets.parseImportJson(zoomedJson), target)
        assertEquals(1.52f, target.digitalZoomRatio, 1e-4f)

        // Anti-double-crop decision:
        //  1) Full uncropped DNG (4096x3072 or rotated 3072x4096) -> MUST crop
        assertTrue(
            RawDigitalZoomCrop.shouldApplyZoomCrop(
                isRaw = true, digitalZoomRatio = 2.0f,
                dngActualWidth = 4096, dngActualHeight = 3072,
                sensorFullWidth = 4096, sensorFullHeight = 3072,
            ),
        )
        assertTrue(
            RawDigitalZoomCrop.shouldApplyZoomCrop(
                isRaw = true, digitalZoomRatio = 2.0f,
                dngActualWidth = 3072, dngActualHeight = 4096,
                sensorFullWidth = 4096, sensorFullHeight = 3072,
            ),
        )
        //  2) HAL pre-cropped DNG (2048x1536 vs sensor 4096x3072) -> MUST NOT double-crop
        assertFalse(
            RawDigitalZoomCrop.shouldApplyZoomCrop(
                isRaw = true, digitalZoomRatio = 2.0f,
                dngActualWidth = 2048, dngActualHeight = 1536,
                sensorFullWidth = 4096, sensorFullHeight = 3072,
            ),
        )
        //  3) JPEG capture -> never software-cropped (ISP already baked hardware zoom)
        assertFalse(
            RawDigitalZoomCrop.shouldApplyZoomCrop(
                isRaw = false, digitalZoomRatio = 2.0f,
                dngActualWidth = 4000, dngActualHeight = 3000,
                sensorFullWidth = 4000, sensorFullHeight = 3000,
            ),
        )

        // Pixel-level LinearImage.centerCroppedForDigitalZoom verification (8x6 -> 2.0x -> centered 4x3)
        val w = 8
        val h = 6
        val buf = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        for (y in 0 until h) {
            for (x in 0 until w) {
                fb.put(x.toFloat())
                fb.put(y.toFloat())
                fb.put(1f)
            }
        }
        buf.rewind()
        val full = LinearImage(buf, w, h, "ProPhoto RGB")
        val cropped = full.centerCroppedForDigitalZoom(2.0f)
        cropped.use { img ->
            assertEquals(4, img.width)
            assertEquals(3, img.height)
            img.acquireDataLease().use { lease ->
                val outFb = lease.data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
                // Center box of 8x6 at 2x starts at x0=2, y0=1 -> top-left pixel must be (2, 1, 1)
                assertEquals(2f, outFb.get(0), 1e-5f)
                assertEquals(1f, outFb.get(1), 1e-5f)
                assertEquals(1f, outFb.get(2), 1e-5f)
            }
        }

        // Optical metadata resolver computes exact 35mm-equivalent focal length for physical digital zoom
        val resolvedPhysicalZoom = CameraOpticalMetadataResolver.resolve(
            resultFocalLengthMm = 8.67f,
            characteristicsFocalLengthMm = 8.67f,
            resultAperture = 1.75f,
            characteristicsAperture = 1.75f,
            sensorWidthMm = 13.1072f,
            sensorHeightMm = 9.8304f,
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedLogicalZoomRatio = 35f / 23f,
        )
        assertEquals(35, resolvedPhysicalZoom.equivFocalLength35mm)
        assertEquals(35f / 23f, resolvedPhysicalZoom.digitalZoomRatio, 0.01f)
        assertNotNull(resolvedPhysicalZoom)
    }

    // --- 6. Unified Zoom Ruler Coordinate System (ticks, labels & center needle 1:1 alignment) ---

    @Test
    fun zoomRulerCoordinateSystem_alignsLabelsTicksAndCenterNeedle1To1() {
        val physicalLenses = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "4", sessionKey = "4:none:RAW_DNG:4080x3060",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 15f, zoomRatioMin = 1f, zoomRatioMax = 6f, maxDigitalZoom = 6f,
            ),
            ZoomLensDescriptor(
                index = 1, cameraId = "2", sessionKey = "2:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 23f, zoomRatioMin = 1f, zoomRatioMax = 10f, maxDigitalZoom = 10f,
            ),
            ZoomLensDescriptor(
                index = 2, cameraId = "3", sessionKey = "3:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 100f, zoomRatioMin = 1f, zoomRatioMax = 20f, maxDigitalZoom = 20f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(physicalLenses, sdkInt = 35)
        val viewportW = 1020f
        val density = 3f
        val centerX = viewportW * 0.5f
        val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(viewportW, density)

        val expectedLandmarks = listOf(15f, 23f, 28f, 35f, 50f, 85f, 100f, 135f)
        for (focal in expectedLandmarks) {
            val xAtSelf = ZoomRulerCoordinateSystem.focalToX(
                plan = plan,
                focalMm = focal,
                currentEquiv35mm = focal,
                viewportWidthPx = viewportW,
                scaleSpanPx = spanPx,
            )
            assertEquals("Focal ${focal}mm must sit at exact centerX", centerX, xAtSelf, 1e-3f)
        }

        // At 15mm, 23/28/35/50mm sit strictly to the right of centerX in monotonic order
        val x15 = ZoomRulerCoordinateSystem.focalToX(plan, 15f, 15f, viewportW, spanPx)
        val x23 = ZoomRulerCoordinateSystem.focalToX(plan, 23f, 15f, viewportW, spanPx)
        val x28 = ZoomRulerCoordinateSystem.focalToX(plan, 28f, 15f, viewportW, spanPx)
        val x35 = ZoomRulerCoordinateSystem.focalToX(plan, 35f, 15f, viewportW, spanPx)
        assertEquals(centerX, x15, 1e-3f)
        assertTrue(x23 > x15 && x28 > x23 && x35 > x28)

        // 1:1 drag coupling: dragging left by (x35 - centerX) moves current focal from 15mm -> exact 35mm
        val draggedTo35 = ZoomRulerCoordinateSystem.applyDragDelta(
            plan = plan,
            currentEquiv35mm = 15f,
            dragDeltaPx = -(x35 - centerX),
            scaleSpanPx = spanPx,
        )
        assertEquals(35f, draggedTo35, 0.05f)

        // Tap hit testing resolves the exact visible landmark at its rendered X coordinate
        val hit35 = ZoomRulerCoordinateSystem.findLandmarkAtX(
            plan = plan,
            tapX = x35,
            currentEquiv35mm = 15f,
            viewportWidthPx = viewportW,
            scaleSpanPx = spanPx,
            hitRadiusPx = 22f * density,
        )
        assertNotNull(hit35)
        assertEquals(35, hit35!!.equiv35mmMm.toInt())
    }

    // --- 7. Dual-track mechanical detent & 100mm single-swipe downward release ---

    @Test
    fun dualTrackDetent_locksInsideOpticalWindowAndReleasesSmoothlyOnSingleSwipe() {
        val physicalLenses = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "4", sessionKey = "4:none:RAW_DNG:4080x3060",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 15f, zoomRatioMin = 1f, zoomRatioMax = 6f, maxDigitalZoom = 6f,
            ),
            ZoomLensDescriptor(
                index = 1, cameraId = "2", sessionKey = "2:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 23f, zoomRatioMin = 1f, zoomRatioMax = 10f, maxDigitalZoom = 10f,
            ),
            ZoomLensDescriptor(
                index = 2, cameraId = "3", sessionKey = "3:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 100f, zoomRatioMin = 1f, zoomRatioMax = 20f, maxDigitalZoom = 20f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(physicalLenses, sdkInt = 35)
        val density = 3.5f // vivo X100 Pro density
        val viewportW = 1200f
        val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(viewportW, density)

        // Start at 23mm optical landmark; rawProgress moves continuously in small 2dp increments
        // (simulating real 60/120Hz touch frames) and must never be reset or swallowed.
        val p23 = plan.focalToProgress(23f)
        var rawP = p23

        // Move 6dp toward telephoto (inside ±9dp optical detent): locks cleanly at 23mm
        rawP = (rawP + (6f * density) / spanPx).coerceIn(0f, 1f)
        val insideDetent = ZoomRulerDetentMapper.evaluate(plan, rawP, spanPx, density)
        assertTrue("Should lock inside ±9dp optical detent", insideDetent.isSnapped)
        assertEquals(23f, insideDetent.snappedFocalMm, 1e-3f)
        assertEquals("rawProgress must remain untouched", rawP, insideDetent.rawProgress, 1e-6f)

        // Continue another 6dp (total 12dp > 9dp optical detent) in the same single swipe:
        // must break free cleanly with monotonically increasing focal length and no snap-back.
        var prevFocal = insideDetent.snappedFocalMm
        repeat(6) {
            rawP = (rawP + (1f * density) / spanPx).coerceIn(0f, 1f)
            val res = ZoomRulerDetentMapper.evaluate(plan, rawP, spanPx, density)
            assertTrue("Focal must never bounce backward during continuous swipe", res.snappedFocalMm >= prevFocal - 1e-4f)
            prevFocal = res.snappedFocalMm
        }
        val released = ZoomRulerDetentMapper.evaluate(plan, rawP, spanPx, density)
        assertFalse("12dp single swipe must exit 23mm detent cleanly", released.isSnapped)
        assertTrue("Released focal (${released.snappedFocalMm}mm) must advance clearly past 23mm", released.snappedFocalMm > 24.0f)

        // Past the release ramp (15dp total), snappedProgress catches up 1:1 with rawProgress
        rawP = (rawP + (3f * density) / spanPx).coerceIn(0f, 1f)
        val fullTrack = ZoomRulerDetentMapper.evaluate(plan, rawP, spanPx, density)
        assertFalse(fullTrack.isSnapped)
        assertEquals(rawP, fullTrack.snappedProgress, 1e-5f)
    }

    @Test
    fun singleLightSwipeLeftFrom100mm_stepsDownContinuouslyAndTriggersSwitchToMainLens() {
        val physicalLenses = listOf(
            ZoomLensDescriptor(
                index = 0, cameraId = "4", sessionKey = "4:none:RAW_DNG:4080x3060",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 15f, zoomRatioMin = 1f, zoomRatioMax = 6f, maxDigitalZoom = 6f,
            ),
            ZoomLensDescriptor(
                index = 1, cameraId = "2", sessionKey = "2:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 23f, zoomRatioMin = 1f, zoomRatioMax = 10f, maxDigitalZoom = 10f,
            ),
            ZoomLensDescriptor(
                index = 2, cameraId = "3", sessionKey = "3:none:RAW_DNG:4096x3072",
                openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
                equiv35mmMm = 100f, zoomRatioMin = 1f, zoomRatioMax = 20f, maxDigitalZoom = 20f,
            ),
        )
        val plan = CameraZoomEngine.buildPlan(physicalLenses, sdkInt = 35)
        val density = 3.5f
        val viewportW = 1200f
        val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(viewportW, density)
        val debouncer = CrossLensSwitchDebouncer(plan.crossLensDebounceMs)

        // Start parked on 100mm periscope tele (lensIndex = 2).
        // Simulate a single continuous 15dp swipe toward wide-angle in tiny 1dp touch frames.
        var rawP = plan.focalToProgress(100f)
        var lastFocal = 100f
        var sawSwitchRequestToMain = false
        var switchTriggeredAtMs: Long? = null
        var nowMs = 1000L

        repeat(15) {
            nowMs += 16L // ~60fps touch frame
            rawP = (rawP - (1f * density) / spanPx).coerceIn(0f, 1f)
            val detent = ZoomRulerDetentMapper.evaluate(plan, rawP, spanPx, density)
            assertTrue(
                "Target focal must decrease monotonically without 1.0x bounce-back",
                detent.snappedFocalMm <= lastFocal + 1e-4f,
            )
            lastFocal = detent.snappedFocalMm

            val mapped = CameraZoomEngine.mapTargetFocal(
                plan = plan,
                targetEquiv35mm = detent.snappedFocalMm,
                currentLensIndex = 2,
                applyHysteresis = true,
                sdkInt = 35,
            )
            if (mapped.requiresCameraSwitch && mapped.targetLensIndex == 1) {
                sawSwitchRequestToMain = true
                if (switchTriggeredAtMs == null) switchTriggeredAtMs = nowMs
                debouncer.update(activeLensIndex = 2, desiredLensIndex = mapped.targetLensIndex, nowMs = nowMs)
            }
        }

        assertTrue("15dp swipe from 100mm must break out below 98.5mm (was $lastFocal)", lastFocal < 95f)
        assertTrue("Must request switch back to 23mm main lens", sawSwitchRequestToMain)

        // After short debounce (~135ms), debouncer commits switch cleanly to lens 1 (23mm main)
        val committedIdx = debouncer.update(
            activeLensIndex = 2,
            desiredLensIndex = 1,
            nowMs = switchTriggeredAtMs!! + plan.crossLensDebounceMs,
        )
        assertEquals(1, committedIdx)
    }
}
