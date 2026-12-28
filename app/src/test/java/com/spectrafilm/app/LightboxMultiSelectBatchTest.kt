/*
 * Spektrafilm for Android — Lightbox multi-select batch edit, serial export & permanent delete tests. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import android.app.Application
import android.net.Uri
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.GrainCameraController
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import com.spectrafilm.app.lightbox.LightboxBatchDeleter
import com.spectrafilm.app.lightbox.LightboxBatchEditAction
import com.spectrafilm.app.lightbox.LightboxBatchExportProgress
import com.spectrafilm.app.lightbox.LightboxBatchSidecarEditor
import com.spectrafilm.app.lightbox.executeSerialBatchExport
import com.spectrafilm.libraw.WhiteBalance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LightboxMultiSelectBatchTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        CaptureFilmRoll.resetInMemoryForTest()
        File(app.filesDir, "lumi_film_roll.json").delete()
        File(app.filesDir, "recipes").deleteRecursively()
        File(app.filesDir, GrainCameraController.CAPTURED_DIR).deleteRecursively()
        File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).deleteRecursively()
        File(app.filesDir, "captured_renders").deleteRecursively()
        File(app.filesDir, "captured_thumbs").deleteRecursively()
    }

    private fun saveSidecarFor(
        record: CapturedPhotoRecord,
        state: ParamsState,
        rotationDeg: Int = 0,
    ) {
        val key = requireNotNull(Recipes.keyFor(Uri.parse(record.sourceUri)))
        val ok = Recipes.saveJson(
            ctx = app,
            key = key,
            paramsJson = Presets.toJsonString(state),
            sourceName = record.sourceName,
            rotationDegrees = rotationDeg,
        )
        assertTrue("Expected Sidecar save to succeed for ${record.id}", ok)
    }

    private fun readSidecarFor(record: CapturedPhotoRecord): Pair<ParamsState, Int> {
        val key = requireNotNull(Recipes.keyFor(Uri.parse(record.sourceUri)))
        val doc = requireNotNull(Recipes.peek(app, key)) { "Expected Sidecar for ${record.id}" }
        val state = ParamsState()
        Presets.decode(doc.params, state)
        return state to doc.manualRotationDeg
    }

    private fun makeRecord(
        id: String,
        fileName: String,
        dirSegment: String = GrainCameraController.CAPTURED_DIR,
        capturedAtMs: Long = 1_750_000_000_000L,
        isRaw: Boolean = true,
        aspectRatio: String = GrainAspectRatio.DEFAULT_ID,
        origin: PhotoOrigin = PhotoOrigin.CAMERA,
    ): CapturedPhotoRecord {
        val uri = "content://${SharedSourceCopies.authority(app)}/$dirSegment/$fileName"
        return CapturedPhotoRecord(
            id = id,
            sourceUri = uri,
            sourceName = fileName,
            isRaw = isRaw,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = capturedAtMs,
            status = DevelopStatus.READY,
            origin = origin,
            sourceExtension = fileName.substringAfterLast('.', "DNG").uppercase(),
            progress = 1f,
            aspectRatio = aspectRatio,
        )
    }

    // -----------------------------------------------------------------------
    // 1. Batch Edit Sidecar: creative fields update, hardware metadata preserved
    // -----------------------------------------------------------------------

    @Test
    fun batchApplyPresetUpdatesCreativeFieldsWhilePreservingPerPhotoHardwareMetadata() = runBlocking {
        val sonyMeta = SourceCameraMetadata(
            make = "SONY",
            model = "ILCE-7M4",
            lensMake = "SONY",
            lensModel = "FE 35mm F1.4 GM",
            focalLengthMm = 35.0f,
            equivFocalLength35mm = 35,
            aperture = 1.4f,
            iso = 800,
            exposureTimeSec = 1.0 / 250.0,
            dateTimeOriginal = "2026:12:27 10:15:30",
            orientation = 6,
        )
        val vivoMeta = SourceCameraMetadata(
            make = "vivo",
            model = "V2324A",
            lensMake = "ZEISS",
            lensModel = "Vario-Tessar 100mm APO",
            focalLengthMm = 22.4f,
            equivFocalLength35mm = 100,
            aperture = 2.5f,
            iso = 100,
            exposureTimeSec = 1.0 / 1000.0,
            dateTimeOriginal = "2026:12:27 11:20:45",
            orientation = 1,
        )

        val recA = makeRecord(
            id = "REC_A",
            fileName = "DSC00001.ARW",
            dirSegment = ExternalPhotoImporter.IMPORTED_DIR,
            capturedAtMs = 1_750_000_001_000L,
            aspectRatio = GrainAspectRatio.R3_2.id,
            origin = PhotoOrigin.IMPORTED,
        )
        val recB = makeRecord(
            id = "REC_B",
            fileName = "VORA_20261227_002.dng",
            capturedAtMs = 1_750_000_002_000L,
            aspectRatio = GrainAspectRatio.R65_24.id,
            origin = PhotoOrigin.CAMERA,
        )
        CaptureFilmRoll.upsert(app, recA)
        CaptureFilmRoll.upsert(app, recB)

        val stateA = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R3_2.id
            aspectOrientation = GrainAspectOrientation.LANDSCAPE.id
            lensCalibExposureEv = 0.20f
            lensCalibWbTemp = 6f
            lensCalibWbTint = -3f
            autoNormExposureEv = 0.15f
            autoNormWbTemp = -4f
            autoNormWbTint = 2f
            rawWhiteBalance = WhiteBalance.CUSTOM
            rawTemperature = 6100f
            rawTint = 1.08f
            sourceCameraMetadata = sonyMeta
        }
        val stateB = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R65_24.id
            aspectOrientation = GrainAspectOrientation.LANDSCAPE.id
            lensCalibExposureEv = -0.10f
            lensCalibWbTemp = -3f
            lensCalibWbTint = 4f
            autoNormExposureEv = -0.10f
            autoNormWbTemp = 8f
            autoNormWbTint = -5f
            sourceCameraMetadata = vivoMeta
        }
        saveSidecarFor(recA, stateA, rotationDeg = 90)
        saveSidecarFor(recB, stateB, rotationDeg = 0)

        val tungsten = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_NIGHT_800T))
        val updated = LightboxBatchSidecarEditor.applyToRecords(
            context = app,
            records = listOf(recA, recB),
            action = LightboxBatchEditAction.ApplySelection(
                selection = tungsten,
                aspectOverride = null, // Keep original aspect ratio!
            ),
        )
        assertEquals(2, updated)

        // Verify Photo A
        val (outA, rotA) = readSidecarFor(recA)
        assertEquals("cinestill_800t", outA.filmProfile)
        assertEquals("kodak_portra_endura", outA.printProfile)
        assertEquals(GrainFilmLibrary.PRESET_ID_NIGHT_800T, outA.grainPresetId)
        assertEquals(40f, GrainDialModel.readGrainPercent(outA), 1.0f)
        // Strict hardware & framing preservation for A
        assertEquals(0.20f, outA.lensCalibExposureEv, 1e-4f)
        assertEquals(6f, outA.lensCalibWbTemp, 1e-4f)
        assertEquals(-3f, outA.lensCalibWbTint, 1e-4f)
        assertEquals(sonyMeta, outA.sourceCameraMetadata)
        assertEquals(WhiteBalance.CUSTOM, outA.rawWhiteBalance)
        assertEquals(6100f, outA.rawTemperature, 1e-3f)
        assertEquals(GrainAspectRatio.R3_2.id, outA.aspectRatio)
        assertEquals(GrainAspectOrientation.LANDSCAPE.id, outA.aspectOrientation)
        assertEquals(90, rotA)

        // Verify Photo B
        val (outB, rotB) = readSidecarFor(recB)
        assertEquals("cinestill_800t", outB.filmProfile)
        assertEquals("kodak_portra_endura", outB.printProfile)
        assertEquals(GrainFilmLibrary.PRESET_ID_NIGHT_800T, outB.grainPresetId)
        assertEquals(40f, GrainDialModel.readGrainPercent(outB), 1.0f)
        // Strict hardware & framing preservation for B
        assertEquals(-0.10f, outB.lensCalibExposureEv, 1e-4f)
        assertEquals(-3f, outB.lensCalibWbTemp, 1e-4f)
        assertEquals(4f, outB.lensCalibWbTint, 1e-4f)
        assertEquals(vivoMeta, outB.sourceCameraMetadata)
        assertEquals(GrainAspectRatio.R65_24.id, outB.aspectRatio)
        assertEquals(0, rotB)

        // Verify CaptureFilmRoll preserved capture timestamps
        val rollA = CaptureFilmRoll.records.value.first { it.id == recA.id }
        val rollB = CaptureFilmRoll.records.value.first { it.id == recB.id }
        assertEquals(recA.capturedAtMs, rollA.capturedAtMs)
        assertEquals(recA.sourceUri, rollA.sourceUri)
        assertEquals("Tungsten", rollA.filmDisplayName)
        assertEquals(GrainAspectRatio.R3_2.id, rollA.aspectRatio)
        assertEquals(recB.capturedAtMs, rollB.capturedAtMs)
        assertEquals("Tungsten", rollB.filmDisplayName)
    }

    @Test
    fun batchSyncFromFirstCopiesCreativeRecipeAndPreservesTargetHardwareMetadata() = runBlocking {
        val firstMeta = SourceCameraMetadata(make = "SONY", model = "ILCE-7M4", lensModel = "FE 50mm F1.2 GM")
        val secondMeta = SourceCameraMetadata(make = "vivo", model = "V2324A", lensModel = "ZEISS 85mm APO")

        val rec1 = makeRecord("SYNC_1", "first.dng", capturedAtMs = 1_750_000_010_000L)
        val rec2 = makeRecord(
            "SYNC_2",
            "second.dng",
            capturedAtMs = 1_750_000_011_000L,
            aspectRatio = GrainAspectRatio.R1_1.id,
        )
        CaptureFilmRoll.upsert(app, rec1)
        CaptureFilmRoll.upsert(app, rec2)

        // Photo 1: Alpine + custom dials (EV +0.45, WB +18, Tint -9, Highlights -25, Skin +15, Grain 42%)
        val alpine = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200))
        val state1 = GrainDefaultLook.createParamsState().apply {
            lensCalibExposureEv = 0.10f
            lensCalibWbTemp = 4f
            lensCalibWbTint = -2f
            autoNormExposureEv = 0.05f
            sourceCameraMetadata = firstMeta
        }
        GrainFilmLibrary.applyPresetToEditor(state1, alpine)
        GrainDialModel.writeValue(state1, GrainDialParam.EXPOSURE, 0.45f)
        GrainDialModel.writeValue(state1, GrainDialParam.WB_TEMP, 18f)
        GrainDialModel.writeValue(state1, GrainDialParam.WB_TINT, -9f)
        GrainDialModel.writeValue(state1, GrainDialParam.HIGHLIGHTS, -25f)
        GrainDialModel.writeValue(state1, GrainDialParam.SKIN_TONE, 15f)
        GrainDialModel.writeGrainPercent(state1, 42f)
        saveSidecarFor(rec1, state1, rotationDeg = 0)

        // Photo 2: Clear + completely distinct hardware metadata & calibration & rotation
        val state2 = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R1_1.id
            lensCalibExposureEv = -0.20f
            lensCalibWbTemp = -6f
            lensCalibWbTint = 5f
            autoNormExposureEv = 0.20f
            autoNormWbTemp = 10f
            autoNormWbTint = -4f
            sourceCameraMetadata = secondMeta
        }
        saveSidecarFor(rec2, state2, rotationDeg = 270)

        val updated = LightboxBatchSidecarEditor.applyToRecords(
            context = app,
            records = listOf(rec1, rec2),
            action = LightboxBatchEditAction.SyncFromFirst(aspectOverride = null),
        )
        assertEquals(1, updated) // Sync applies to the remaining photo(s)

        val (synced2, rot2) = readSidecarFor(rec2)
        // Creative recipe matches Photo 1
        assertEquals("fujifilm_c200", synced2.filmProfile)
        assertEquals("fujifilm_crystal_archive_typeii", synced2.printProfile)
        assertEquals(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, synced2.grainPresetId)
        assertEquals(0.45f, GrainDialModel.readValue(synced2, GrainDialParam.EXPOSURE), 0.02f)
        assertEquals(18f, GrainDialModel.readValue(synced2, GrainDialParam.WB_TEMP), 0.5f)
        assertEquals(-9f, GrainDialModel.readValue(synced2, GrainDialParam.WB_TINT), 0.5f)
        assertEquals(-25f, GrainDialModel.readValue(synced2, GrainDialParam.HIGHLIGHTS), 1.0f)
        assertEquals(15f, GrainDialModel.readValue(synced2, GrainDialParam.SKIN_TONE), 0.5f)
        assertEquals(42f, GrainDialModel.readGrainPercent(synced2), 1.0f)

        // Photo 2's OWN hardware metadata, lens calibration, autoNorm, framing & rotation stay untouched!
        assertEquals(-0.20f, synced2.lensCalibExposureEv, 1e-4f)
        assertEquals(-6f, synced2.lensCalibWbTemp, 1e-4f)
        assertEquals(5f, synced2.lensCalibWbTint, 1e-4f)
        assertEquals(0.20f, synced2.autoNormExposureEv, 1e-4f)
        assertEquals(10f, synced2.autoNormWbTemp, 1e-4f)
        assertEquals(-4f, synced2.autoNormWbTint, 1e-4f)
        assertEquals(secondMeta, synced2.sourceCameraMetadata)
        assertEquals(GrainAspectRatio.R1_1.id, synced2.aspectRatio)
        assertEquals(270, rot2)
    }

    @Test
    fun batchResetAndExplicitAspectOverridePreserveHardwareMetadata() = runBlocking {
        val leicaMeta = SourceCameraMetadata(make = "Leica Camera AG", model = "LEICA Q3", focalLengthMm = 28.0f, orientation = 8)
        val rec = makeRecord("RST_1", "L100001.DNG", aspectRatio = GrainAspectRatio.R3_2.id)
        CaptureFilmRoll.upsert(app, rec)

        val mono = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_BW_TRIX_400))
        val state = GrainDefaultLook.createParamsState().apply {
            aspectRatio = GrainAspectRatio.R3_2.id
            lensCalibExposureEv = 0.10f
            lensCalibWbTemp = 3f
            lensCalibWbTint = -2f
            autoNormExposureEv = -0.12f
            autoNormWbTemp = 7f
            autoNormWbTint = 3f
            sourceCameraMetadata = leicaMeta
            contrast = 35f
            saturation = -40f
        }
        GrainFilmLibrary.applyPresetToEditor(state, mono)
        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, -1.20f)
        GrainDialModel.writeGrainPercent(state, 80f)
        // Restore autoNorm since applyPresetToEditor zeroes autoNormWb on B&W
        state.autoNormWbTemp = 7f
        state.autoNormWbTint = 3f
        saveSidecarFor(rec, state, rotationDeg = 180)

        // 1. Batch reset -> restores Vora Clear default grading while preserving hardware metadata & aspect
        LightboxBatchSidecarEditor.applyToRecords(
            context = app,
            records = listOf(rec),
            action = LightboxBatchEditAction.ResetToDefault,
        )
        val (resetState, resetRot) = readSidecarFor(rec)
        assertEquals(GrainDefaultLook.FILM_PROFILE_ID, resetState.filmProfile)
        assertEquals(GrainDefaultLook.PRINT_PROFILE_ID, resetState.printProfile)
        assertEquals(GrainDefaultLook.DEFAULT_PRESET_ID, resetState.grainPresetId)
        assertEquals(0f, GrainDialModel.readValue(resetState, GrainDialParam.EXPOSURE), 0.01f)
        assertEquals(0f, GrainDialModel.readValue(resetState, GrainDialParam.WB_TEMP), 0.5f)
        assertEquals(0f, GrainDialModel.readValue(resetState, GrainDialParam.HIGHLIGHTS), 0.5f)
        assertEquals(GrainDefaultLook.BASE_GRAIN_PERCENT, GrainDialModel.readGrainPercent(resetState), 1.0f)
        assertEquals(0f, resetState.contrast, 1e-4f)
        assertEquals(0f, resetState.saturation, 1e-4f)
        assertEquals(0.10f, resetState.lensCalibExposureEv, 1e-4f)
        assertEquals(leicaMeta, resetState.sourceCameraMetadata)
        assertEquals(GrainAspectRatio.R3_2.id, resetState.aspectRatio)
        assertEquals(180, resetRot)

        // 2. Explicit aspect override -> updates aspect only, keeps hardware metadata
        LightboxBatchSidecarEditor.applyToRecords(
            context = app,
            records = listOf(rec),
            action = LightboxBatchEditAction.ApplyAspectOnly(GrainAspectRatio.R65_24),
        )
        val (aspectState, aspectRot) = readSidecarFor(rec)
        assertEquals(GrainAspectRatio.R65_24.id, aspectState.aspectRatio)
        assertEquals(leicaMeta, aspectState.sourceCameraMetadata)
        assertEquals(180, aspectRot)
    }

    // -----------------------------------------------------------------------
    // 2. Serial Batch Export: strict concurrency=1, error skip, cancellation
    // -----------------------------------------------------------------------

    @Test
    fun serialBatchExportRunsStrictlyOneAtATimeAndSkipsCorruptFramesWithoutAborting() = runBlocking {
        val records = (1..4).map { i -> makeRecord("EXP_$i", "shot_$i.dng") }
        val activeConcurrency = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        val exportedIds = mutableListOf<String>()
        val progressSnapshots = mutableListOf<LightboxBatchExportProgress>()

        val outcome = executeSerialBatchExport(
            records = records,
            onProgress = { progressSnapshots.add(it) },
            exportOne = { rec, _, _ ->
                val cur = activeConcurrency.incrementAndGet()
                maxObservedConcurrency.accumulateAndGet(cur, ::maxOf)
                try {
                    if (rec.id == "EXP_2") {
                        throw IOException("Corrupt RAW header")
                    }
                    exportedIds.add(rec.id)
                } finally {
                    activeConcurrency.decrementAndGet()
                }
            },
        )

        assertEquals(1, maxObservedConcurrency.get())
        assertEquals(listOf("EXP_1", "EXP_3", "EXP_4"), exportedIds)
        assertFalse(outcome.cancelled)
        assertEquals(4, outcome.total)
        assertEquals(3, outcome.succeededCount)
        assertEquals(1, outcome.failedCount)

        // Progress tracked 1/4, 2/4, 3/4, 4/4, and terminal finished snapshot
        assertEquals(listOf(1, 2, 3, 4), progressSnapshots.filterNot { it.finished }.map { it.currentIndex })
        val last = progressSnapshots.last()
        assertTrue(last.finished)
        assertFalse(last.cancelled)
        assertEquals(3, last.succeededCount)
        assertEquals(1, last.failedCount)
    }

    @Test
    fun serialBatchExportStopsImmediatelyOnCancellationAndReportsCompletedCount() = runBlocking {
        val records = (1..5).map { i -> makeRecord("CAN_$i", "shot_$i.dng") }
        val startedIds = mutableListOf<String>()
        val progressSnapshots = mutableListOf<LightboxBatchExportProgress>()
        val enteredSecond = CompletableDeferred<Unit>()
        val blockSecond = CompletableDeferred<Unit>()
        var outcome: com.spectrafilm.app.lightbox.LightboxBatchExportOutcome? = null

        val job = launch {
            outcome = executeSerialBatchExport(
                records = records,
                onProgress = { progressSnapshots.add(it) },
                exportOne = { rec, _, _ ->
                    startedIds.add(rec.id)
                    if (rec.id == "CAN_2") {
                        enteredSecond.complete(Unit)
                        blockSecond.await()
                    }
                },
            )
        }

        enteredSecond.await()
        job.cancel()
        job.join()

        assertEquals(listOf("CAN_1", "CAN_2"), startedIds)
        val finalProgress = progressSnapshots.last()
        assertTrue(finalProgress.finished)
        assertTrue(finalProgress.cancelled)
        assertEquals(1, finalProgress.succeededCount)
        assertEquals(0, finalProgress.failedCount)
        val finalOutcome = requireNotNull(outcome)
        assertTrue(finalOutcome.cancelled)
        assertEquals(1, finalOutcome.succeededCount)
    }

    // -----------------------------------------------------------------------
    // 3. Permanent Batch Delete: original RAW/JPEG + Sidecar + renders + thumbs
    // -----------------------------------------------------------------------

    @Test
    fun batchDeletePermanentlyRemovesOriginalsSidecarsRendersAndAllCachedThumbnails() = runBlocking {
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR).apply { mkdirs() }
        val importedDir = File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).apply { mkdirs() }
        val rendersDir = File(app.filesDir, "captured_renders").apply { mkdirs() }
        val thumbsDir = File(app.filesDir, "captured_thumbs").apply { mkdirs() }

        // Create physical files for 3 negatives (2 to delete, 1 survivor)
        val orig1 = File(capturedDir, "VORA_DEL_1.dng").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val render1 = File(rendersDir, "DEL_1.jpg").apply { writeBytes(byteArrayOf(4, 5)) }
        val thumb1Current = File(thumbsDir, "DEL_1_abc123_thumb.jpg").apply { writeBytes(byteArrayOf(6)) }
        val thumb1Stale = File(thumbsDir, "DEL_1_old999_thumb.jpg").apply { writeBytes(byteArrayOf(7)) }

        val orig2 = File(importedDir, "imp_del_2.arw").apply { writeBytes(byteArrayOf(8, 9)) }
        val render2 = File(rendersDir, "DEL_2.jpg").apply { writeBytes(byteArrayOf(10)) }
        val thumb2 = File(thumbsDir, "DEL_2_def456_thumb.jpg").apply { writeBytes(byteArrayOf(11)) }

        val origKeep = File(capturedDir, "VORA_KEEP_3.dng").apply { writeBytes(byteArrayOf(12, 13)) }
        val renderKeep = File(rendersDir, "KEEP_3.jpg").apply { writeBytes(byteArrayOf(14)) }
        val thumbKeep = File(thumbsDir, "KEEP_3_ghi789_thumb.jpg").apply { writeBytes(byteArrayOf(15)) }

        val rec1 = makeRecord("DEL_1", orig1.name, GrainCameraController.CAPTURED_DIR, capturedAtMs = 3000L).copy(
            renderedFilePath = render1.absolutePath,
            thumbFilePath = thumb1Current.absolutePath,
        )
        val rec2 = makeRecord(
            "DEL_2",
            orig2.name,
            ExternalPhotoImporter.IMPORTED_DIR,
            capturedAtMs = 2000L,
            origin = PhotoOrigin.IMPORTED,
        ).copy(
            renderedFilePath = render2.absolutePath,
            thumbFilePath = thumb2.absolutePath,
        )
        val recKeep = makeRecord("KEEP_3", origKeep.name, GrainCameraController.CAPTURED_DIR, capturedAtMs = 1000L).copy(
            renderedFilePath = renderKeep.absolutePath,
            thumbFilePath = thumbKeep.absolutePath,
        )

        CaptureFilmRoll.upsert(app, rec1)
        CaptureFilmRoll.upsert(app, rec2)
        CaptureFilmRoll.upsert(app, recKeep)
        saveSidecarFor(rec1, GrainDefaultLook.createParamsState())
        saveSidecarFor(rec2, GrainDefaultLook.createParamsState())
        saveSidecarFor(recKeep, GrainDefaultLook.createParamsState())

        val key1 = Recipes.keyFor(Uri.parse(rec1.sourceUri))
        val key2 = Recipes.keyFor(Uri.parse(rec2.sourceUri))
        val keyKeep = Recipes.keyFor(Uri.parse(recKeep.sourceUri))
        assertTrue(Recipes.exists(app, key1))
        assertTrue(Recipes.exists(app, key2))
        assertTrue(Recipes.exists(app, keyKeep))

        val deletedCount = LightboxBatchDeleter.deletePermanently(app, listOf("DEL_1", "DEL_2"))
        assertEquals(2, deletedCount)

        // Film roll updated immediately with only survivor remaining
        assertEquals(listOf("KEEP_3"), CaptureFilmRoll.records.value.map { it.id })

        // Deleted entries: ZERO residue across originals, Sidecars, renders, and all hashed thumbs
        assertFalse("Captured original RAW must be deleted", orig1.exists())
        assertFalse("Rendered preview 1 must be deleted", render1.exists())
        assertFalse("Current thumb 1 must be deleted", thumb1Current.exists())
        assertFalse("Stale hashed thumb 1 must be deleted", thumb1Stale.exists())
        assertFalse("Sidecar 1 must be deleted", Recipes.exists(app, key1))

        assertFalse("Imported copy 2 must be deleted", orig2.exists())
        assertFalse("Rendered preview 2 must be deleted", render2.exists())
        assertFalse("Thumb 2 must be deleted", thumb2.exists())
        assertFalse("Sidecar 2 must be deleted", Recipes.exists(app, key2))

        // Survivor entry: 100% untouched
        assertTrue("Survivor original must remain", origKeep.exists())
        assertTrue("Survivor render must remain", renderKeep.exists())
        assertTrue("Survivor thumb must remain", thumbKeep.exists())
        assertTrue("Survivor Sidecar must remain", Recipes.exists(app, keyKeep))
    }
}
