/*
 * Spektrafilm for Android — universal CameraCapabilityProber, CameraRequestPolicy &
 * FocalBarLayoutPolicy unit tests. GPLv3.
 */
package com.spectrafilm.app

import android.hardware.camera2.CaptureRequest
import com.spectrafilm.app.camera.CameraCapabilityProber
import com.spectrafilm.app.camera.CameraFlashMode
import com.spectrafilm.app.camera.CameraRequestPolicy
import com.spectrafilm.app.camera.CameraZoomControl
import com.spectrafilm.app.camera.FocalBarLayoutPolicy
import com.spectrafilm.app.camera.FocalBarMode
import com.spectrafilm.app.camera.LensCaptureFormat
import com.spectrafilm.app.camera.LensOpenStrategy
import com.spectrafilm.app.camera.PixelSize
import com.spectrafilm.app.camera.ProbedCameraDescriptor
import com.spectrafilm.app.camera.ProbedLensFacing
import com.spectrafilm.app.camera.SensorRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilityProberTest {

    private val defaultPreviewSizes = listOf(
        PixelSize(1920, 1440),
        PixelSize(1440, 1080),
        PixelSize(1280, 960),
    )

    private fun descriptor(
        id: String,
        facing: ProbedLensFacing = ProbedLensFacing.BACK,
        inList: Boolean = true,
        logical: Boolean = false,
        physicalIds: List<String> = emptyList(),
        focalMm: Float = 6.0f,
        aperture: Float = 1.8f,
        sensorW: Float? = 8.0f,
        sensorH: Float? = 6.0f,
        hasRaw: Boolean = true,
        rawSizes: List<PixelSize> = listOf(PixelSize(4096, 3072)),
        jpegSizes: List<PixelSize> = listOf(PixelSize(4096, 3072)),
        zoomMin: Float = 1f,
        zoomMax: Float = 10f,
        maxDigitalZoom: Float = 8f,
        supportsLsc: Boolean = true,
        openable: Boolean = true,
        physicalStreamSupported: Boolean = true,
    ) = ProbedCameraDescriptor(
        cameraId = id,
        facing = facing,
        isInCameraIdList = inList,
        isLogicalMultiCamera = logical,
        physicalCameraIds = physicalIds,
        focalLengthsMm = if (focalMm >= 0f) listOf(focalMm) else emptyList(),
        apertures = if (aperture >= 0f) listOf(aperture) else emptyList(),
        sensorPhysicalWidthMm = sensorW,
        sensorPhysicalHeightMm = sensorH,
        hasRawCapability = hasRaw,
        rawOutputSizes = rawSizes,
        jpegOutputSizes = jpegSizes,
        previewOutputSizes = defaultPreviewSizes,
        sensorOrientation = if (facing == ProbedLensFacing.FRONT) 270 else 90,
        activeArraySize = SensorRect(0, 0, 4096, 3072),
        aeCompensationMin = -40,
        aeCompensationMax = 40,
        aeCompensationStep = 0.1f,
        isoMin = 50,
        isoMax = 6400,
        exposureTimeMinNs = 100_000L,
        exposureTimeMaxNs = 400_000_000L,
        supportsLensShadingMapOn = supportsLsc,
        availableAfModes = setOf(
            CaptureRequest.CONTROL_AF_MODE_OFF,
            CaptureRequest.CONTROL_AF_MODE_AUTO,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
        ),
        availableAeModes = setOf(
            CaptureRequest.CONTROL_AE_MODE_OFF,
            CaptureRequest.CONTROL_AE_MODE_ON,
            CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH,
            CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH,
        ),
        availableAwbModes = setOf(CaptureRequest.CONTROL_AWB_MODE_AUTO),
        maxAfRegions = 1,
        maxAeRegions = 1,
        flashAvailable = facing == ProbedLensFacing.BACK,
        zoomRatioMin = zoomMin,
        zoomRatioMax = zoomMax,
        maxDigitalZoom = maxDigitalZoom,
        openable = openable,
        physicalStreamSupported = physicalStreamSupported,
    )

    @Test
    fun multiCamPhysicalRawProbesExactTripleFocalLengthsWithoutRegression() {
        // Real hardware metadata profile matching a triple-RAW physical multi-cam phone:
        // ID=0 logical (2,3,4), ID=1 front JPEG, ID=2 main 23mm, ID=3 tele 100mm, ID=4 uw 15mm, ID=5 hidden 0mm.
        val descriptors = listOf(
            descriptor(
                id = "0", logical = true, physicalIds = listOf("2", "3", "4"),
                focalMm = 8.67f, aperture = 1.75f, sensorW = 13.20f, sensorH = 9.93f,
                rawSizes = listOf(PixelSize(4096, 3072)), zoomMin = 0.6f, zoomMax = 100f,
            ),
            descriptor(
                id = "1", facing = ProbedLensFacing.FRONT,
                focalMm = 3.09f, aperture = 2.0f, sensorW = 5.22f, sensorH = 3.91f,
                hasRaw = false, rawSizes = emptyList(), jpegSizes = listOf(PixelSize(3264, 2448)),
                supportsLsc = false,
            ),
            descriptor(
                id = "2", inList = false, focalMm = 8.67f, aperture = 1.75f, sensorW = 13.1072f, sensorH = 9.8304f,
                rawSizes = listOf(PixelSize(4096, 3072)),
            ),
            descriptor(
                id = "3", inList = false, focalMm = 16.57f, aperture = 2.50f, sensorW = 5.75f, sensorH = 4.313f,
                rawSizes = listOf(PixelSize(4096, 3072)),
            ),
            descriptor(
                id = "4", inList = false, focalMm = 2.32f, aperture = 2.00f, sensorW = 5.222f, sensorH = 3.932f,
                rawSizes = listOf(PixelSize(4080, 3060)),
            ),
            descriptor(
                id = "5", focalMm = 0f, aperture = 0f, sensorW = 5.25f, sensorH = 3.94f,
                hasRaw = false, rawSizes = emptyList(),
            ),
        )

        val result = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 35)
        assertEquals(3, result.rearLenses.size)
        assertEquals(listOf("4", "2", "3"), result.rearLenses.map { it.cameraId })
        assertEquals(listOf("15mm", "23mm", "100mm"), result.rearLenses.map { it.focalLabel })
        assertEquals(1, result.defaultRearIndex) // 23mm main lens

        for (lens in result.rearLenses) {
            assertEquals(LensOpenStrategy.DIRECT_PHYSICAL, lens.openStrategy)
            assertEquals(LensCaptureFormat.RAW_DNG, lens.captureFormat)
            assertEquals("0", lens.parentLogicalId)
            assertNotNull("Physical lens ${lens.cameraId} should pre-compute logical fallback", lens.logicalFallback)
            assertEquals(LensOpenStrategy.LOGICAL_ZOOM, lens.logicalFallback!!.openStrategy)
        }

        val front = result.frontLens
        assertNotNull(front)
        assertEquals("1", front!!.cameraId)
        assertEquals(LensCaptureFormat.JPEG_FALLBACK, front.captureFormat)
        assertEquals("20mm", front.focalLabel)
        assertFalse(front.supportsLensShadingMapOn)
    }

    @Test
    fun blockedPhysicalSubCamerasFallbackToLogicalZoom() {
        // OEM exposes logical ID=0 and lists physical IDs 2/3/4, but blocks opening & streaming physical IDs.
        val descriptors = listOf(
            descriptor(
                id = "0", logical = true, physicalIds = listOf("2", "3", "4"),
                focalMm = 6.9f, aperture = 1.7f, sensorW = 9.8f, sensorH = 7.35f, // ~24.4mm
                zoomMin = 0.5f, zoomMax = 10f,
            ),
            descriptor(
                id = "2", inList = false, openable = false, physicalStreamSupported = false,
                focalMm = 6.9f, aperture = 1.7f, sensorW = 9.8f, sensorH = 7.35f, // ~24.4mm
            ),
            descriptor(
                id = "3", inList = false, openable = false, physicalStreamSupported = false,
                focalMm = 14.0f, aperture = 2.4f, sensorW = 6.4f, sensorH = 4.8f, // ~75.7mm (~3.1x)
            ),
            descriptor(
                id = "4", inList = false, openable = false, physicalStreamSupported = false,
                focalMm = 2.1f, aperture = 2.2f, sensorW = 5.2f, sensorH = 3.9f, // ~14.0mm (~0.57x)
            ),
        )

        val result = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 34)
        assertEquals(3, result.rearLenses.size)
        // Ultrawide and telephoto synthesized via LOGICAL_ZOOM on logical ID=0.
        assertEquals("0", result.rearLenses[0].cameraId)
        assertEquals(LensOpenStrategy.LOGICAL_ZOOM, result.rearLenses[0].openStrategy)
        assertTrue(result.rearLenses[0].logicalZoomRatio in 0.50f..0.65f)
        assertEquals(14, result.rearLenses[0].equiv35mmInt)

        assertEquals("0", result.rearLenses[1].cameraId)
        assertEquals(24, result.rearLenses[1].equiv35mmInt)

        assertEquals("0", result.rearLenses[2].cameraId)
        assertEquals(LensOpenStrategy.LOGICAL_ZOOM, result.rearLenses[2].openStrategy)
        assertTrue(result.rearLenses[2].logicalZoomRatio in 2.8f..3.4f)
        assertEquals(76, result.rearLenses[2].equiv35mmInt)
    }

    @Test
    fun logicalOnlyMultiCamWithNoExposedPhysicalIdsSynthesizesZoomPresets() {
        val descriptors = listOf(
            descriptor(
                id = "0", logical = true, physicalIds = emptyList(),
                focalMm = 6.8f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f, // ~24mm
                zoomMin = 0.6f, zoomMax = 10f,
            ),
        )

        val api33 = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 33)
        assertEquals(3, api33.rearLenses.size)
        assertTrue(api33.rearLenses.all { it.openStrategy == LensOpenStrategy.LOGICAL_ZOOM })
        assertEquals(0.6f, api33.rearLenses[0].logicalZoomRatio, 0.01f)
        assertEquals(1.0f, api33.rearLenses[1].logicalZoomRatio, 0.01f)
        assertEquals(2.0f, api33.rearLenses[2].logicalZoomRatio, 0.01f)

        // Single non-logical camera must NOT fabricate multi-lens buttons.
        val singleCam = CameraCapabilityProber.probeDescriptors(
            listOf(
                descriptor(
                    id = "0", logical = false, physicalIds = emptyList(),
                    focalMm = 6.8f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f,
                    zoomMin = 1.0f, zoomMax = 8.0f,
                ),
            ),
            sdkInt = 33,
        )
        assertEquals(1, singleCam.rearLenses.size)
        assertEquals(LensOpenStrategy.DIRECT_PHYSICAL, singleCam.rearLenses[0].openStrategy)
    }

    @Test
    fun nonRawLensesGracefullyDegradeTo4x3Jpeg() {
        val descriptors = listOf(
            descriptor(
                id = "2", focalMm = 6.8f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f,
                hasRaw = true, rawSizes = listOf(PixelSize(4000, 3000)),
            ),
            descriptor(
                id = "3", focalMm = 2.0f, aperture = 2.2f, sensorW = 5.2f, sensorH = 3.9f,
                hasRaw = false, rawSizes = emptyList(),
                jpegSizes = listOf(PixelSize(4000, 2250), PixelSize(4000, 3000), PixelSize(3264, 2448)),
            ),
            descriptor(
                id = "1", facing = ProbedLensFacing.FRONT,
                focalMm = 3.0f, aperture = 2.0f, sensorW = 5.0f, sensorH = 3.75f,
                hasRaw = false, rawSizes = emptyList(),
                jpegSizes = listOf(PixelSize(3840, 2160), PixelSize(3264, 2448)),
            ),
        )

        val result = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 34)
        assertEquals(2, result.rearLenses.size)
        val uw = result.rearLenses[0]
        val main = result.rearLenses[1]

        assertEquals(LensCaptureFormat.JPEG_FALLBACK, uw.captureFormat)
        assertFalse(uw.isRaw)
        assertEquals(PixelSize(4000, 3000), uw.captureSize) // Prefers 4:3 highest-quality JPEG

        assertEquals(LensCaptureFormat.RAW_DNG, main.captureFormat)
        assertTrue(main.isRaw)

        val front = result.frontLens!!
        assertEquals(LensCaptureFormat.JPEG_FALLBACK, front.captureFormat)
        assertEquals(PixelSize(3264, 2448), front.captureSize) // Prefers 4:3 over 16:9
    }

    @Test
    fun filtersHiddenAndInvalidAuxiliaryLenses() {
        val descriptors = listOf(
            // Valid main camera
            descriptor(id = "0", focalMm = 6.8f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f),
            // Hidden zero focal/aperture camera
            descriptor(id = "5", focalMm = 0f, aperture = 0f, sensorW = 5.2f, sensorH = 3.9f),
            // Missing sensor physical size
            descriptor(id = "6", focalMm = 4.0f, aperture = 2.0f, sensorW = null, sensorH = null),
            // 2MP depth/macro filler lens (< 4MP)
            descriptor(
                id = "7", focalMm = 1.8f, aperture = 2.4f, sensorW = 3.2f, sensorH = 2.4f,
                hasRaw = false, rawSizes = emptyList(), jpegSizes = listOf(PixelSize(1600, 1200)),
            ),
            // Standalone unopenable lens
            descriptor(
                id = "8", focalMm = 14.0f, aperture = 2.5f, sensorW = 6.0f, sensorH = 4.5f,
                openable = false,
            ),
        )

        val result = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 34)
        assertEquals(1, result.rearLenses.size)
        assertEquals("0", result.rearLenses[0].cameraId)
    }

    @Test
    fun deduplicatesLensesWithin10PercentRelativeFocalLength() {
        val descriptors = listOf(
            // Two ~24mm lenses (logical JPEG vs physical RAW) -> physical RAW wins
            descriptor(
                id = "0", logical = true, physicalIds = listOf("2", "3", "4"),
                focalMm = 6.8f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f, // 24.0mm
                hasRaw = false, rawSizes = emptyList(),
            ),
            descriptor(
                id = "2", focalMm = 7.0f, aperture = 1.8f, sensorW = 9.8f, sensorH = 7.35f, // 24.7mm (2.8% diff)
                hasRaw = true,
            ),
            // Two telephoto lenses within 10%: 98mm JPEG vs 104mm RAW (5.8% diff) -> RAW wins
            descriptor(
                id = "3", focalMm = 16.3f, aperture = 2.4f, sensorW = 5.75f, sensorH = 4.313f, // 98.1mm
                hasRaw = false, rawSizes = emptyList(),
            ),
            descriptor(
                id = "4", focalMm = 17.3f, aperture = 2.5f, sensorW = 5.75f, sensorH = 4.313f, // 104.1mm
                hasRaw = true,
            ),
        )

        val result = CameraCapabilityProber.probeDescriptors(descriptors, sdkInt = 34)
        assertEquals(2, result.rearLenses.size)
        assertEquals(listOf("2", "4"), result.rearLenses.map { it.cameraId })
        assertTrue(result.rearLenses.all { it.isRaw })
    }

    @Test
    fun highMegapixelRawSelectionPrefers12To16MpBinnedToPreventOom() {
        // 200MP + 50MP + 12.5MP + 12MP -> picks 12.5MP binned 4:3
        val selected200 = CameraCapabilityProber.selectPreferredRawSize(
            listOf(
                PixelSize(16320, 12240), // 200MP
                PixelSize(8160, 6120),   // 50MP
                PixelSize(4080, 3060),   // 12.5MP
                PixelSize(4000, 3000),   // 12.0MP
            ),
        )
        assertEquals(PixelSize(4080, 3060), selected200)

        // No 12-16MP size -> picks closest >= 8MP (10MP beats 50MP)
        val selectedClosest = CameraCapabilityProber.selectPreferredRawSize(
            listOf(
                PixelSize(8160, 6120),   // 50MP
                PixelSize(3648, 2736),   // 10.0MP
                PixelSize(2560, 1920),   // 4.9MP
            ),
        )
        assertEquals(PixelSize(3648, 2736), selectedClosest)
    }

    @Test
    fun defensiveCaptureRequestPolicyGatesShadingMapAndClampsRanges() {
        assertTrue(CameraRequestPolicy.shouldEnableLensShadingMap(isRaw = true, supportsLensShadingMapOn = true))
        assertFalse(CameraRequestPolicy.shouldEnableLensShadingMap(isRaw = true, supportsLensShadingMapOn = false))
        assertFalse(CameraRequestPolicy.shouldEnableLensShadingMap(isRaw = false, supportsLensShadingMapOn = true))

        // ISO & exposure clamping
        assertEquals(50, CameraRequestPolicy.clampIso(10, 50..6400))
        assertEquals(6400, CameraRequestPolicy.clampIso(25600, 50..6400))
        assertNull(CameraRequestPolicy.clampIso(400, null))

        assertEquals(100_000L, CameraRequestPolicy.clampExposureTimeNs(10_000L, 100_000L..1_000_000_000L))
        assertEquals(1_000_000_000L, CameraRequestPolicy.clampExposureTimeNs(5_000_000_000L, 100_000L..1_000_000_000L))

        // EV compensation clamping & unsupported range
        assertEquals(-12, CameraRequestPolicy.clampEvCompensationSteps(-3.0f, -12, 12, 0.1667f))
        assertNull(CameraRequestPolicy.clampEvCompensationSteps(1.0f, 0, 0, 0.1f))
        assertNull(CameraRequestPolicy.computeEvSliderRange(0, 0, 0.1f))
        assertEquals(-1.5f..1.5f, CameraRequestPolicy.computeEvSliderRange(-15, 15, 0.1f))

        // Zoom control: API 30+ ZoomRatio vs API 29 SCALER_CROP_REGION
        val active = SensorRect(0, 0, 4000, 3000)
        val zoomApi30 = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            requestedZoomRatio = 5.0f,
            zoomRatioMin = 0.6f,
            zoomRatioMax = 4.0f,
            maxDigitalZoom = 4.0f,
            activeArray = active,
            sdkInt = 30,
        )
        assertEquals(CameraZoomControl.ZoomRatio(4.0f), zoomApi30)

        val zoomApi29 = CameraRequestPolicy.computeZoomControl(
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            requestedZoomRatio = 2.0f,
            zoomRatioMin = 0.6f,
            zoomRatioMax = 4.0f,
            maxDigitalZoom = 4.0f,
            activeArray = active,
            sdkInt = 29,
        )
        assertEquals(CameraZoomControl.CropRegion(SensorRect(1000, 750, 3000, 2250)), zoomApi29)

        // Flash AE fallback when device lacks ON_AUTO_FLASH
        val flashCfg = CameraRequestPolicy.selectFlashAndAe(
            flashAvailable = true,
            availableAeModes = setOf(CaptureRequest.CONTROL_AE_MODE_ON),
            flashMode = CameraFlashMode.AUTO,
            isStillCapture = true,
        )
        assertEquals(CaptureRequest.CONTROL_AE_MODE_ON, flashCfg.aeMode)
    }

    @Test
    fun focalBarLayoutPolicyAdaptsToSingleLensMultiLensAndNarrowScreens() {
        // Single rear lens -> keep compact capsule for Architecture C smooth digital zoom
        val single = FocalBarLayoutPolicy.compute(rearLensCount = 1, rowWidthDp = 412f)
        assertEquals(FocalBarMode.SINGLE_LENS_DIGITAL, single.mode)
        assertTrue(single.itemWidthDp > 0)
        assertFalse(single.scrollable)
        // Standard 3 lenses on 412dp screen -> 56dp equal-width pills, non-scrollable
        val std = FocalBarLayoutPolicy.compute(rearLensCount = 3, rowWidthDp = 412f)
        assertEquals(FocalBarMode.STANDARD, std.mode)
        assertEquals(56, std.itemWidthDp)
        assertFalse(std.scrollable)

        // 4 lenses on 412dp screen (e.g., Ultra quad-cam) -> compact pills
        val quad = FocalBarLayoutPolicy.compute(rearLensCount = 4, rowWidthDp = 412f)
        assertEquals(FocalBarMode.COMPACT_SCROLLABLE, quad.mode)
        assertEquals(48, quad.itemWidthDp)

        // 5 lenses on 360dp narrow screen -> compact + horizontally scrollable so EV & 原图 never squish
        val narrow5 = FocalBarLayoutPolicy.compute(rearLensCount = 5, rowWidthDp = 360f)
        assertEquals(FocalBarMode.COMPACT_SCROLLABLE, narrow5.mode)
        assertEquals(46, narrow5.itemWidthDp)
        assertTrue(narrow5.scrollable)
    }
}
