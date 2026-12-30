/*
 * Spektrafilm for Android — unit tests for non-destructive multi-aspect framing,
 * linear-motor haptic debounce & settings toggle, and Quick Settings Tile registration. GPLv3.
 */
package com.spectrafilm.app

import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

class GrainExperienceUpgradeTest {

    @Test
    fun aspectRatioCyclesCleanlyAcrossAllFourClassicGates() {
        assertEquals(GrainAspectRatio.R3_2, GrainAspectRatio.R4_3.next())
        assertEquals(GrainAspectRatio.R1_1, GrainAspectRatio.R3_2.next())
        assertEquals(GrainAspectRatio.R65_24, GrainAspectRatio.R1_1.next())
        assertEquals(GrainAspectRatio.R4_3, GrainAspectRatio.R65_24.next())
    }

    @Test
    fun aspectRatioCenteredCropMatchesExpectedPixelGeometryForPortraitAndLandscape() {
        val base = GrainDefaultLook.createParamsState().toParams()

        // 1. Portrait 3060x4080 (3:4 sensor):
        // 4:3 -> untouched (crop=false)
        assertFalse(GrainAspectRatio.applyToSpektraParams(base, 3060, 4080, "4:3").io.crop)

        // 3:2 -> portrait 2:3 centered inside 3060x4080 -> 2720x4080
        val p32 = GrainAspectRatio.applyToSpektraParams(base, 3060, 4080, "3:2")
        assertTrue(p32.io.crop)
        val boxP32 = engineCropBox(3060, 4080, p32.io.cropCenter, p32.io.cropSize)
        assertEquals(2720, boxP32.width)
        assertEquals(4080, boxP32.height)
        assertEquals(170, boxP32.x0)
        assertEquals(0, boxP32.y0)

        // 1:1 -> 3060x3060 centered vertically
        val p11 = GrainAspectRatio.applyToSpektraParams(base, 3060, 4080, "1:1")
        val boxP11 = engineCropBox(3060, 4080, p11.io.cropCenter, p11.io.cropSize)
        assertEquals(3060, boxP11.width)
        assertEquals(3060, boxP11.height)
        assertEquals(0, boxP11.x0)
        assertEquals(510, boxP11.y0)

        // 65:24 (XPAN) -> wide panoramic 65:24 strip centered vertically (3060x1130)
        val pXpan = GrainAspectRatio.applyToSpektraParams(base, 3060, 4080, "65:24")
        val boxPXpan = engineCropBox(3060, 4080, pXpan.io.cropCenter, pXpan.io.cropSize)
        assertEquals(3060, boxPXpan.width)
        assertEquals(65f / 24f, boxPXpan.width.toFloat() / boxPXpan.height.toFloat(), 0.01f)

        // 2. Landscape 4080x3060 (4:3 sensor):
        // 3:2 -> landscape 3:2 centered -> 4080x2720
        val l32 = GrainAspectRatio.applyToSpektraParams(base, 4080, 3060, "3:2")
        val boxL32 = engineCropBox(4080, 3060, l32.io.cropCenter, l32.io.cropSize)
        assertEquals(4080, boxL32.width)
        assertEquals(2720, boxL32.height)

        // 65:24 (XPAN) -> 4080x1506 centered vertically
        val lXpan = GrainAspectRatio.applyToSpektraParams(base, 4080, 3060, "65:24")
        val boxLXpan = engineCropBox(4080, 3060, lXpan.io.cropCenter, lXpan.io.cropSize)
        assertEquals(4080, boxLXpan.width)
        assertEquals(65f / 24f, boxLXpan.width.toFloat() / boxLXpan.height.toFloat(), 0.01f)

        // Explicit manual freeform crop is preserved when already active.
        val manualCrop = base.copy(io = base.io.copy(crop = true, cropCenter = 0.3f to 0.4f, cropSize = 0.5f to 0.5f))
        assertEquals(manualCrop, GrainAspectRatio.applyToSpektraParams(manualCrop, 4080, 3060, "65:24"))
    }

    @Test
    fun aspectRatioRoundTripsThroughSidecarAndPreservesLookIsolation() {
        val state = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R65_24.id
        }
        val json = Presets.toJsonString(state)
        assertTrue("Sidecar JSON must persist input.aspectRatio", json.contains("\"aspectRatio\": \"65:24\""))

        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(json), restored)
        assertEquals("65:24", restored.aspectRatio)
        assertFalse("Non-destructive aspectRatio must not mutate io.crop in sidecar", restored.crop)

        // Applying a look preset must leave the photo's own aspectRatio untouched.
        val otherLook = Presets.encode(
            GrainDefaultLook.createParamsState().apply {
                aspectRatio = GrainAspectRatio.R1_1.id
                exposureCompensationEv = 0.75f
            },
        )
        Presets.decodeLook(otherLook, restored)
        assertEquals("65:24", restored.aspectRatio)

        // Legacy sidecar without aspectRatio defaults cleanly to 4:3.
        val legacyJson = JSONObject(Presets.toJsonString(ParamsState())).apply {
            getJSONObject("input").remove("aspectRatio")
        }
        val legacyRestored = ParamsState().apply { aspectRatio = "65:24" }
        Presets.decode(legacyJson, legacyRestored)
        assertEquals("65:24", legacyRestored.aspectRatio) // absent key keeps current state
        val freshLegacy = ParamsState()
        Presets.decode(legacyJson, freshLegacy)
        assertEquals("4:3", freshLegacy.aspectRatio)

        // Thumb config hash invalidates when aspectRatio switches.
        val hash43 = GrainThumbConfigHash.compute(GrainDefaultLook.createParamsState(), 0)
        val hashXpan = GrainThumbConfigHash.compute(
            GrainDefaultLook.createParamsState().apply { aspectRatio = "65:24" },
            0,
        )
        assertNotEquals(hash43, hashXpan)

        // CaptureFilmRoll persists aspectRatio cleanly.
        val rec = CapturedPhotoRecord(
            id = "GRAIN_XPAN_TEST",
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/GRAIN_XPAN_TEST.dng",
            sourceName = "GRAIN_XPAN_TEST.dng",
            isRaw = true,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = 1700000030000L,
            status = DevelopStatus.READY,
            aspectRatio = "65:24",
        )
        val decoded = CaptureFilmRoll.decode(CaptureFilmRoll.encode(listOf(rec)))
        assertEquals("65:24", decoded.single().aspectRatio)
    }

    @Test
    fun deviceOrientationHysteresisStabilizesNearDiagonalBoundaries() {
        // Portrait 0° holds up to 59°, switches to 90° at 60° (45° + 15° hysteresis).
        assertEquals(0, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 45, currentSnappedDeg = 0))
        assertEquals(0, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 59, currentSnappedDeg = 0))
        assertEquals(90, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 60, currentSnappedDeg = 0))
        assertTrue(DeviceOrientationHysteresis.isLandscapeOrientation(90))

        // Landscape 90° resists bouncing back to portrait until <= 30°.
        assertEquals(90, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 45, currentSnappedDeg = 90))
        assertEquals(90, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 31, currentSnappedDeg = 90))
        assertEquals(0, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 30, currentSnappedDeg = 90))
        assertFalse(DeviceOrientationHysteresis.isLandscapeOrientation(0))

        // Landscape 270° (typical right-hand shutter hold) holds across [211°..329°].
        assertEquals(270, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 300, currentSnappedDeg = 0))
        assertEquals(270, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 329, currentSnappedDeg = 270))
        assertEquals(0, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = 330, currentSnappedDeg = 270))

        // Flat / ORIENTATION_UNKNOWN (-1) keeps current orientation stable.
        assertEquals(270, DeviceOrientationHysteresis.snapWithHysteresis(rawDegrees = -1, currentSnappedDeg = 270))

        // Direct gravity vector -> orientation degrees (verified against standard Android +X right, +Y up, +Z out)
        assertEquals(0, DeviceOrientationHysteresis.orientationDegreesFromGravity(0f, 9.8f, 0f))
        assertEquals(90, DeviceOrientationHysteresis.orientationDegreesFromGravity(-9.8f, 0f, 0f))
        assertEquals(180, DeviceOrientationHysteresis.orientationDegreesFromGravity(0f, -9.8f, 0f))
        assertEquals(270, DeviceOrientationHysteresis.orientationDegreesFromGravity(9.8f, 0f, 0f))
        // Tilted upright (real vivo X100 Pro upright gravity vector) -> portrait 0°
        val vivoUprightDeg = DeviceOrientationHysteresis.orientationDegreesFromGravity(-2.39f, 9.27f, 2.10f)
        assertFalse(DeviceOrientationHysteresis.isLandscapeOrientation(DeviceOrientationHysteresis.snapWithHysteresis(vivoUprightDeg, 0)))
        // Flat face-up -> -1 (ORIENTATION_UNKNOWN)
        assertEquals(-1, DeviceOrientationHysteresis.orientationDegreesFromGravity(0.25f, 0.21f, 9.66f))
    }

    @Test
    fun viewfinderMaskMatchesPortraitAndLandscapeHolding1To1WithDecodedExport() {
        val vfW = 300f
        val vfH = 400f // 3:4 portrait locked viewfinder

        // 1. Portrait hold (0°/180°): 65:24 is a horizontal letterbox (screen ratio 65:24, top/bottom matte)
        val pXpan = GrainAspectRatio.R65_24.viewfinderFrameRect(vfW, vfH, isDeviceLandscape = false)
        assertEquals(1f, pXpan.width, 1e-4f)
        assertEquals(65f / 24f, (pXpan.width * vfW) / (pXpan.height * vfH), 1e-3f)
        assertTrue(pXpan.top > 0.3f && pXpan.bottom < 0.7f)

        // Portrait hold 3:2 -> 2:3 portrait (left/right matte)
        val p32 = GrainAspectRatio.R3_2.viewfinderFrameRect(vfW, vfH, isDeviceLandscape = false)
        assertEquals(1f, p32.height, 1e-4f)
        assertEquals(2f / 3f, (p32.width * vfW) / (p32.height * vfH), 1e-3f)

        // Portrait hold 1:1 -> centered square
        val p11 = GrainAspectRatio.R1_1.viewfinderFrameRect(vfW, vfH, isDeviceLandscape = false)
        assertEquals(1f, (p11.width * vfW) / (p11.height * vfH), 1e-3f)

        // 2. Landscape hold (90°/270°) in portrait UI:
        // 65:24 (XPAN) expands along viewfinder long edge -> screen ratio 24:65, masking left & right
        val lXpan = GrainAspectRatio.R65_24.viewfinderFrameRect(vfW, vfH, isDeviceLandscape = true)
        assertEquals(1f, lXpan.height, 1e-4f)
        assertEquals(24f / 65f, (lXpan.width * vfW) / (lXpan.height * vfH), 1e-3f)
        assertTrue("Landscape XPAN must mask left/right in portrait UI", lXpan.left > 0.2f && lXpan.right < 0.8f)

        // Landscape hold 3:2 -> expands along long edge -> screen ratio 2:3, masking left & right
        val l32 = GrainAspectRatio.R3_2.viewfinderFrameRect(vfW, vfH, isDeviceLandscape = true)
        assertEquals(1f, l32.height, 1e-4f)
        assertEquals(2f / 3f, (l32.width * vfW) / (l32.height * vfH), 1e-3f)

        // 3. 1:1 parity between landscape viewfinder crop fraction and EXIF-uprighted decoded photo crop
        val base = GrainDefaultLook.createParamsState().toParams()
        val capturedOrientXpan = GrainAspectOrientation.forCapture(
            aspectRatio = GrainAspectRatio.R65_24,
            exifOrientation = ExifInterface.ORIENTATION_NORMAL,
            rawWidth = 4080,
            rawHeight = 3060,
        )
        assertEquals(GrainAspectOrientation.LANDSCAPE, capturedOrientXpan)
        val decodedXpan = GrainAspectRatio.applyToSpektraParams(
            base, 4080, 3060, GrainAspectRatio.R65_24.id, capturedOrientXpan.id,
        )
        val boxXpan = engineCropBox(4080, 3060, decodedXpan.io.cropCenter, decodedXpan.io.cropSize)
        // Sensor long edge (4080) = 100% (matches lXpan.height == 1.0); short edge fraction matches lXpan.width!
        assertEquals(4080, boxXpan.width)
        assertEquals(lXpan.width, boxXpan.height.toFloat() / 3060f, 0.002f)

        // 3:2 EXIF capture orientation maps portrait EXIF -> PORTRAIT, landscape EXIF -> LANDSCAPE
        assertEquals(
            GrainAspectOrientation.PORTRAIT,
            GrainAspectOrientation.forCapture(GrainAspectRatio.R3_2, ExifInterface.ORIENTATION_ROTATE_90, 4080, 3060),
        )
        assertEquals(
            GrainAspectOrientation.LANDSCAPE,
            GrainAspectOrientation.forCapture(GrainAspectRatio.R3_2, ExifInterface.ORIENTATION_NORMAL, 4080, 3060),
        )

        // Sidecar round-trips input.aspectOrientation and keeps it isolated from look presets.
        val s = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R3_2.id
            aspectOrientation = GrainAspectOrientation.LANDSCAPE.id
        }
        val json = Presets.toJsonString(s)
        assertTrue(json.contains("\"aspectOrientation\": \"landscape\""))
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(json), restored)
        assertEquals("landscape", restored.aspectOrientation)
        Presets.decodeLook(Presets.encode(GrainDefaultLook.createParamsState()), restored)
        assertEquals("landscape", restored.aspectOrientation)
    }

    @Test
    fun dialTickDebounceThrottlesRapidScrubbing() {
        val last = AtomicLong(0L)
        assertTrue(GrainHaptics.shouldAcceptDebounced(last, 1000L, 28L))
        assertFalse(GrainHaptics.shouldAcceptDebounced(last, 1010L, 28L))
        assertFalse(GrainHaptics.shouldAcceptDebounced(last, 1027L, 28L))
        assertTrue(GrainHaptics.shouldAcceptDebounced(last, 1028L, 28L))
        assertFalse(GrainHaptics.shouldAcceptDebounced(last, 1040L, 28L))
        assertTrue(GrainHaptics.shouldAcceptDebounced(last, 1060L, 28L))
    }

    @Test
    fun manifestDeclaresVibratePermissionAndQuickSettingsTile() {
        val androidNs = "http://schemas.android.com/apk/res/android"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var manifestFile: File? = null
        while (dir != null) {
            val candidate = File(dir, "app/src/main/AndroidManifest.xml")
            if (candidate.exists()) {
                manifestFile = candidate
                break
            }
            dir = dir.parentFile
        }
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(requireNotNull(manifestFile))

        val perms = doc.getElementsByTagName("uses-permission")
        val hasVibrate = (0 until perms.length).any { idx ->
            (perms.item(idx) as Element).getAttributeNS(androidNs, "name") == "android.permission.VIBRATE"
        }
        assertTrue("AndroidManifest must declare VIBRATE permission", hasVibrate)

        val services = doc.getElementsByTagName("service")
        val qsTile = (0 until services.length)
            .map { services.item(it) as Element }
            .firstOrNull { it.getAttributeNS(androidNs, "name") == ".camera.QuickCaptureTileService" }
        assertTrue("QuickCaptureTileService must be registered in AndroidManifest", qsTile != null)
        assertEquals("true", qsTile!!.getAttributeNS(androidNs, "exported"))
        assertEquals(
            "android.permission.BIND_QUICK_SETTINGS_TILE",
            qsTile.getAttributeNS(androidNs, "permission"),
        )
    }

    @Test
    fun switchingFromZoomedRawToOptical1xRawResetsDigitalZoomAndHardwareState() {
        // Photo A: digitally zoomed 1.78x RAW with lens calibration, sourceMeta & skinTone.
        val zoomedState = GrainDefaultLook.createParamsState().apply {
            digitalZoomRatio = 1.78f
            rawSensorFullWidth = 4096
            rawSensorFullHeight = 3072
            lensCalibExposureEv = 0.25f
            lensCalibWbTemp = 4f
            lensCalibWbTint = -2f
            skinTone = 18f
            sourceCameraMetadata = SourceCameraMetadata(
                make = "vivo",
                model = "V2324A",
                focalLengthMm = 8.7f,
                equivFocalLength35mm = 41,
                digitalZoomRatio = 1.78f,
            )
        }

        // Photo B: native 1.0x 3:4 portrait (or 4:3 landscape) RAW whose Sidecar omits digitalZoomRatio.
        val optical1xSidecar = Presets.encode(
            GrainDefaultLook.createParamsState().apply {
                aspectRatio = GrainAspectRatio.R4_3.id
                aspectOrientation = GrainAspectOrientation.AUTO.id
                digitalZoomRatio = 1.0f
                skinTone = 0f
                sourceCameraMetadata = SourceCameraMetadata(
                    make = "vivo",
                    model = "V2324A",
                    focalLengthMm = 8.7f,
                    equivFocalLength35mm = 23,
                    digitalZoomRatio = null,
                )
            },
        )
        assertFalse(optical1xSidecar.getJSONObject("camera").has("digitalZoomRatio"))

        // 1. Resetting via Presets.encode(ParamsState()) (the exact path of Recipes.resetToDefaults)
        // must clear digitalZoomRatio, rawSensorFullSize, lensCalibration, sourceMeta & skinTone.
        val resetTarget = ParamsState().apply {
            Presets.decode(Presets.encode(zoomedState), this)
        }
        assertEquals(1.78f, resetTarget.digitalZoomRatio, 1e-4f)
        Presets.decode(Presets.encode(ParamsState()), resetTarget)
        assertEquals(1.0f, resetTarget.digitalZoomRatio, 1e-5f)
        assertEquals(0, resetTarget.rawSensorFullWidth)
        assertEquals(0, resetTarget.rawSensorFullHeight)
        assertEquals(0f, resetTarget.lensCalibExposureEv, 1e-5f)
        assertEquals(0f, resetTarget.lensCalibWbTemp, 1e-5f)
        assertEquals(0f, resetTarget.lensCalibWbTint, 1e-5f)
        assertEquals(0f, resetTarget.skinTone, 1e-5f)
        assertTrue(resetTarget.sourceCameraMetadata.isEmpty)

        // 2. Decoding Photo B directly onto Photo A's live state must never leak Photo A's 1.78x zoom.
        Presets.decode(optical1xSidecar, zoomedState)
        assertEquals(1.0f, zoomedState.digitalZoomRatio, 1e-5f)
        assertEquals(0, zoomedState.rawSensorFullWidth)
        assertEquals(0, zoomedState.rawSensorFullHeight)
        assertEquals(0f, zoomedState.skinTone, 1e-5f)
        assertEquals(23, zoomedState.sourceCameraMetadata.equivFocalLength35mm)

        // 3. Self-healing: a v1.0.1 Sidecar contaminated with leaked camera.digitalZoomRatio=1.78
        // while sourceMeta explicitly records optical 1.0x (23mm, no digitalZoomRatio) is healed to 1.0x.
        val contaminatedSidecar = JSONObject(optical1xSidecar.toString()).apply {
            getJSONObject("camera").put("digitalZoomRatio", 1.78)
            getJSONObject("camera").put("rawSensorFullSize", org.json.JSONArray().put(4096).put(3072))
        }
        val healed = ParamsState()
        Presets.decode(contaminatedSidecar, healed)
        assertEquals(1.0f, healed.digitalZoomRatio, 1e-5f)
        assertEquals(0, healed.rawSensorFullWidth)
        assertEquals(0, healed.rawSensorFullHeight)

        // 4. Legitimate zoomed capture (sourceMeta.digitalZoomRatio present) is preserved untouched.
        val genuineZoomed = ParamsState()
        Presets.decode(
            Presets.encode(
                GrainDefaultLook.createParamsState().apply {
                    digitalZoomRatio = 1.78f
                    rawSensorFullWidth = 4096
                    rawSensorFullHeight = 3072
                    sourceCameraMetadata = SourceCameraMetadata(
                        make = "vivo",
                        model = "V2324A",
                        focalLengthMm = 8.7f,
                        equivFocalLength35mm = 41,
                        digitalZoomRatio = 1.78f,
                    )
                },
            ),
            genuineZoomed,
        )
        assertEquals(1.78f, genuineZoomed.digitalZoomRatio, 1e-4f)
        assertEquals(4096, genuineZoomed.rawSensorFullWidth)
        assertEquals(3072, genuineZoomed.rawSensorFullHeight)
    }

    @Test
    fun portraitAndLandscapeDefaultAspectZeroExtraCropAndOrientationToggleParity() {
        val base = GrainDefaultLook.createParamsState().toParams()

        // 3:4 portrait RAW (3072x4096) under 4:3 default across all orientation values -> zero extra crop.
        for (orient in GrainAspectOrientation.entries) {
            val res = GrainAspectRatio.applyToSpektraParams(base, 3072, 4096, "4:3", orient.id)
            assertFalse("3:4 portrait with 4:3 ($orient) must not crop", res.io.crop)
        }

        // 4:3 landscape RAW (4096x3072) under 4:3 default across all orientation values -> zero extra crop.
        for (orient in GrainAspectOrientation.entries) {
            val res = GrainAspectRatio.applyToSpektraParams(base, 4096, 3072, "4:3", orient.id)
            assertFalse("4:3 landscape with 4:3 ($orient) must not crop", res.io.crop)
        }

        // Explicit landscape vs portrait toggle on 3:2 for 3:4 portrait RAW (3072x4096):
        // auto/portrait -> 2:3 vertical (2731x4096), landscape -> 3:2 horizontal (3072x2048).
        val p32Auto = GrainAspectRatio.applyToSpektraParams(base, 3072, 4096, "3:2", "auto")
        val p32Portrait = GrainAspectRatio.applyToSpektraParams(base, 3072, 4096, "3:2", "portrait")
        val p32Landscape = GrainAspectRatio.applyToSpektraParams(base, 3072, 4096, "3:2", "landscape")
        val boxAuto = engineCropBox(3072, 4096, p32Auto.io.cropCenter, p32Auto.io.cropSize)
        val boxPortrait = engineCropBox(3072, 4096, p32Portrait.io.cropCenter, p32Portrait.io.cropSize)
        val boxLandscape = engineCropBox(3072, 4096, p32Landscape.io.cropCenter, p32Landscape.io.cropSize)
        assertEquals(boxAuto, boxPortrait)
        assertTrue(boxPortrait.height > boxPortrait.width)
        assertEquals(2f / 3f, boxPortrait.width.toFloat() / boxPortrait.height.toFloat(), 0.005f)
        assertTrue(boxLandscape.width > boxLandscape.height)
        assertEquals(3f / 2f, boxLandscape.width.toFloat() / boxLandscape.height.toFloat(), 0.005f)

        // Preview-scale (768x1024) and full-res export (3072x4096) produce identical normalized aspect ratios.
        val prev32 = GrainAspectRatio.applyToSpektraParams(base, 768, 1024, "3:2", "landscape")
        val boxPrev = engineCropBox(768, 1024, prev32.io.cropCenter, prev32.io.cropSize)
        assertEquals(
            boxLandscape.width.toFloat() / boxLandscape.height.toFloat(),
            boxPrev.width.toFloat() / boxPrev.height.toFloat(),
            0.005f,
        )
    }
}
