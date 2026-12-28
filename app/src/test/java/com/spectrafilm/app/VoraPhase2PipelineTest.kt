package com.spectrafilm.app

import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.camera.CameraOpticalMetadataResolver
import com.spectrafilm.app.camera.LensOpenStrategy
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Unit test suite for Vora Phase 2:
 *  1. External Camera RAW Pro Pipeline (authentic EXIF retention without host phone overwrite,
 *     controlled high-MP preview cap, short-edge grain scaling parity across 1600px..60MP & 65:24).
 *  2. Per-Lens Micro-Calibration & Optical EXIF Precision (focal lookup, zero defaults, preset
 *     switch preservation, physical vs logical-zoom optical metadata resolution).
 */
class VoraPhase2PipelineTest {

    // --- 1. External Camera RAW Pro Pipeline & Grain Scaling ---

    @Test
    fun externalRawMetadata_preservesOriginalCameraInSidecarPhotoInfoAndExportExif() {
        val sonyMeta = SourceCameraMetadata(
            make = "SONY",
            model = "ILCE-7M4",
            lensMake = "SONY",
            lensModel = "FE 35mm F1.4 GM",
            focalLengthMm = 35f,
            equivFocalLength35mm = 35,
            aperture = 1.4f,
            exposureTimeSec = 1.0 / 500.0,
            iso = 200,
            dateTimeOriginal = "2026:10:12 16:45:00",
            orientation = ExifInterface.ORIENTATION_NORMAL,
        )
        assertTrue(GrainScaleNormalizer.isExternalCameraSource(sonyMeta, hostMake = "vivo", hostModel = "V2324A"))
        assertFalse(
            GrainScaleNormalizer.isExternalCameraSource(
                SourceCameraMetadata(make = "vivo", model = "V2324A"),
                hostMake = "vivo",
                hostModel = "V2324A",
            ),
        )

        // Sidecar persistence round-trip
        val state = GrainDefaultLook.createParamsState().apply { sourceCameraMetadata = sonyMeta }
        val encoded = Presets.toJsonString(state)
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(encoded), restored)
        assertEquals("SONY", restored.sourceCameraMetadata.make)
        assertEquals("ILCE-7M4", restored.sourceCameraMetadata.model)
        assertEquals("FE 35mm F1.4 GM", restored.sourceCameraMetadata.lensModel)
        assertEquals(200, restored.sourceCameraMetadata.iso)
        assertEquals(35, restored.sourceCameraMetadata.equivFocalLength35mm)

        // Export EXIF merge preserves original mirrorless camera identity even when ExifInterface missed CR3/ARW tags
        val merged = SourceCameraMetadata.mergeIntoExifTags(
            baseTags = emptyMap(),
            metadata = restored.sourceCameraMetadata,
            overrideOpticalTags = false,
        )
        assertEquals("SONY", merged[ExifInterface.TAG_MAKE])
        assertEquals("ILCE-7M4", merged[ExifInterface.TAG_MODEL])
        assertEquals("FE 35mm F1.4 GM", merged[ExifInterface.TAG_LENS_MODEL])
        assertEquals("200", merged[ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY])
        assertEquals("35", merged[ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM])
        assertNotEquals("V2324A", merged[ExifInterface.TAG_MODEL])

        // PhotoInfo formatting renders real camera & lens cleanly
        val info = PhotoInfoFormat.build(
            tag = { merged[it] },
            fileName = "DSC04218.ARW",
            sizeBytes = 42_000_000L,
            width = 7008,
            height = 4672,
            hasLocation = false,
        )
        assertEquals("SONY ILCE-7M4", info.values[PhotoInfoField.CAMERA])
        assertEquals("SONY FE 35mm F1.4 GM", info.values[PhotoInfoField.LENS])
        assertEquals("35 mm", info.values[PhotoInfoField.FOCAL_LENGTH])
        assertEquals("f/1.4", info.values[PhotoInfoField.APERTURE])
        assertEquals("1/500 s", info.values[PhotoInfoField.SHUTTER])
        assertEquals("ISO 200", info.values[PhotoInfoField.ISO])
    }

    @Test
    fun externalRawPreviewCapAndGrainNormalization_matchesAcrossResolutionsAndAspects() {
        // Controlled preview decode cap for high-MP external RAWs stays in 1600..2048px
        assertEquals(1600, GrainScaleNormalizer.previewDecodeCapForRaw(1024, isExternalHighResRaw = true))
        assertEquals(1800, GrainScaleNormalizer.previewDecodeCapForRaw(1800, isExternalHighResRaw = true))
        assertEquals(2048, GrainScaleNormalizer.previewDecodeCapForRaw(4096, isExternalHighResRaw = true))
        assertEquals(1024, GrainScaleNormalizer.previewDecodeCapForRaw(1024, isExternalHighResRaw = false))

        // Standard 12MP 4:3 (3200x2400) keeps exact factory grain blur (0.65) and filmFormatMm (35.0)
        val base12Mp = GrainScaleNormalizer.computeGeometry(
            imageWidth = 3200,
            imageHeight = 2400,
            baseGrainBlurPx = 0.65f,
            baseFilmFormatMm = 35f,
        )
        assertEquals(0.65f, base12Mp.normalizedGrainBlurPx, 1e-4f)
        assertEquals(35f, base12Mp.normalizedFilmFormatMm, 1e-4f)

        // Compare 1800x1200 preview vs 6000x4000 (24MP) vs 9000x6000 (54MP) exports:
        // Normalized blur scales proportionally to short edge so angular clump size matches!
        val preview32 = GrainScaleNormalizer.computeGeometry(1800, 1200, 0.65f, 35f)
        val export24Mp = GrainScaleNormalizer.computeGeometry(6000, 4000, 0.65f, 35f)
        val export54Mp = GrainScaleNormalizer.computeGeometry(9000, 6000, 0.65f, 35f)
        assertTrue(preview32.normalizedGrainBlurPx < export24Mp.normalizedGrainBlurPx)
        assertTrue(export24Mp.normalizedGrainBlurPx < export54Mp.normalizedGrainBlurPx)
        val rel24 = export24Mp.normalizedGrainBlurPx / 4000f
        val rel54 = export54Mp.normalizedGrainBlurPx / 6000f
        assertEquals(rel24, rel54, 1e-5f)

        // Panoramic 65:24 crop keeps pixel_size_um anchored to short edge instead of shrinking grain
        val pano = GrainScaleNormalizer.computeGeometry(6500, 2400, 0.65f, 35f)
        val pxSizeStandard = base12Mp.normalizedFilmFormatMm * 1000f / 3200f
        val pxSizePano = pano.normalizedFilmFormatMm * 1000f / 6500f
        assertEquals(pxSizeStandard, pxSizePano, 0.15f)
    }

    // --- 3. Per-Lens Calibration & Optical Metadata Precision ---

    @Test
    fun lensCalibration_defaultsToZero_resolvesPerFocalAndPreservesAcrossPresetSwitch() {
        val empty = LensCalibrationProfileSet.EMPTY
        assertEquals(LensCalibrationOffset.ZERO, empty.resolve(false, "0", 23))
        assertEquals(LensCalibrationOffset.ZERO, empty.resolve(false, "2", 100))
        assertEquals(0, empty.nonZeroCount)

        // Configure per-lens offsets for 15mm ultrawide & 100mm telephoto while leaving 23mm untouched
        val configured = empty
            .withOffset(false, "1", 15, LensCalibrationOffset(exposureOffsetEv = -0.25f, tempOffset = 6f, tintOffset = -4f))
            .withOffset(false, "2", 100, LensCalibrationOffset(exposureOffsetEv = 0.35f, tempOffset = -8f, tintOffset = 5f))

        // Main 23mm stays strictly zero
        assertEquals(LensCalibrationOffset.ZERO, configured.resolve(false, "0", 23))
        // Exact match on 15mm and 100mm
        val uw = configured.resolve(false, "1", 15)
        assertEquals(-0.25f, uw.exposureOffsetEv, 1e-4f)
        assertEquals(6f, uw.tempOffset, 1e-4f)
        assertEquals(-4f, uw.tintOffset, 1e-4f)
        // Logical-zoom fallback with different cameraId still matches 100mm within 10% tolerance (e.g. 98mm)
        val teleFallback = configured.resolve(false, "logical_0", 98)
        assertEquals(0.35f, teleFallback.exposureOffsetEv, 1e-4f)
        assertEquals(-8f, teleFallback.tempOffset, 1e-4f)
        assertEquals(5f, teleFallback.tintOffset, 1e-4f)

        // JSON persistence round-trip & reset
        val decoded = LensCalibrationProfileSet.decodeJson(configured.encodeJson())
        assertEquals(2, decoded.nonZeroCount)
        assertEquals(uw, decoded.resolve(false, "1", 15))
        assertEquals(0, decoded.resetAll().nonZeroCount)

        // Switching presets in Editor keeps per-lens calibration active and UI dials centered at 0
        val state = GrainDefaultLook.createParamsState().apply {
            lensCalibExposureEv = 0.35f
            lensCalibWbTemp = -8f
            lensCalibWbTint = 5f
        }
        val alpine = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200)!!
        GrainFilmLibrary.applyPresetToEditor(state, alpine)
        assertEquals(alpine.baseExposureEv + 0.35f, state.exposureCompensationEv, 1e-4f)
        assertEquals(alpine.baseWbTemp - 8f, state.creativeWbTemp, 1e-4f)
        assertEquals(alpine.baseWbTint + 5f, state.creativeWbTint, 1e-4f)
        assertEquals(0f, GrainDialModel.readValue(state, GrainDialParam.EXPOSURE), 1e-4f)
        assertEquals(0f, GrainDialModel.readValue(state, GrainDialParam.WB_TEMP), 1e-4f)
        assertEquals(0f, GrainDialModel.readValue(state, GrainDialParam.WB_TINT), 1e-4f)
    }

    @Test
    fun opticalMetadataResolver_matchesActualCapturingSensorAcrossPhysicalAndLogicalZoom() {
        // 1. Direct physical telephoto capture (e.g. vivo X100 Pro 100mm periscope: f=19.8mm on ~1/2" sensor, f/2.5)
        val physicalTele = CameraOpticalMetadataResolver.resolve(
            resultFocalLengthMm = 19.8f,
            characteristicsFocalLengthMm = 19.8f,
            resultAperture = 2.5f,
            characteristicsAperture = 2.5f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            openStrategy = LensOpenStrategy.DIRECT_PHYSICAL,
            requestedLogicalZoomRatio = 1f,
            switchedToDistinctPhysicalSensor = false,
        )
        assertEquals(19.8f, physicalTele.physicalFocalLengthMm, 1e-3f)
        assertEquals(107, physicalTele.equivFocalLength35mm)
        assertEquals(2.5f, physicalTele.aperture, 1e-3f)
        assertEquals(1f, physicalTele.digitalZoomRatio, 1e-3f)

        // 2. Logical-zoom session where HAL actually switched to physical telephoto sub-sensor:
        // must NOT multiply zoom ratio twice on top of the telephoto sensor's native focal length.
        val logicalSwitched = CameraOpticalMetadataResolver.resolve(
            resultFocalLengthMm = 19.8f,
            characteristicsFocalLengthMm = 19.8f,
            resultAperture = 2.5f,
            characteristicsAperture = 2.5f,
            sensorWidthMm = 6.4f,
            sensorHeightMm = 4.8f,
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            requestedLogicalZoomRatio = 4.3f,
            switchedToDistinctPhysicalSensor = true,
        )
        assertEquals(107, logicalSwitched.equivFocalLength35mm)
        assertEquals(1f, logicalSwitched.digitalZoomRatio, 1e-3f)

        // 3. Logical-zoom crop fallback on main sensor (no physical switch):
        // physical focal length stays 6.9mm (main), 35mm equiv reflects 2.0x crop (23mm -> 46mm).
        val logicalCrop = CameraOpticalMetadataResolver.resolve(
            resultFocalLengthMm = 6.9f,
            characteristicsFocalLengthMm = 6.9f,
            resultAperture = 1.75f,
            characteristicsAperture = 1.75f,
            sensorWidthMm = 10.4f,
            sensorHeightMm = 7.8f,
            openStrategy = LensOpenStrategy.LOGICAL_ZOOM,
            requestedLogicalZoomRatio = 2.0f,
            switchedToDistinctPhysicalSensor = false,
        )
        assertEquals(6.9f, logicalCrop.physicalFocalLengthMm, 1e-3f)
        assertTrue(abs(logicalCrop.equivFocalLength35mm - 46) <= 1)
        assertEquals(1.75f, logicalCrop.aperture, 1e-3f)
        assertEquals(2.0f, logicalCrop.digitalZoomRatio, 1e-3f)
    }
}
