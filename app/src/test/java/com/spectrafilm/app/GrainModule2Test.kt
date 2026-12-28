/*
 * Spektrafilm for Android — Module 2 unit tests (Lightbox grouping, external import classification,
 * batch feedback summaries, and film roll JSON backward compatibility). GPLv3.
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.lightbox.ExternalImportClassification
import com.spectrafilm.app.lightbox.ExternalImportItemOutcome
import com.spectrafilm.app.lightbox.ExternalImportProgress
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import com.spectrafilm.app.lightbox.ImportBatchSummary
import com.spectrafilm.app.lightbox.LightboxGrouping
import com.spectrafilm.app.lightbox.executeSerialImportBatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.TimeZone

class GrainModule2Test {

    @Test
    fun externalImportAcceptsAllCameraRawsAndPhotosWithoutHardcodedSuffixList() {
        val rawCases = listOf(
            Triple("IMG_20261227_vivo.dng", "image/x-adobe-dng", "DNG"),
            Triple("DSC01234.ARW", "application/octet-stream", "ARW"),
            Triple("IMG_4567.CR3", null, "CR3"),
            Triple("DSC_8901.NEF", "image/x-nikon-nef", "NEF"),
            Triple("DSCF0012.RAF", null, "RAF"),
            Triple("P1000456.RW2", null, "RW2"),
            Triple("L1000999.RWL", null, "RWL"),
            Triple("image:220439", "image/tiff", "RAW"), // extension-less SAF DNG URI
            Triple("document_42", null, "RAW"), // unknown extension SAF URI -> LibRaw
        )
        for ((name, mime, expectedExt) in rawCases) {
            val res = ExternalPhotoImporter.classifyExternalImport(name, mime, 12_345_678L)
            assertTrue("Expected Accepted RAW for $name ($mime), got $res", res is ExternalImportClassification.Accepted)
            val accepted = res as ExternalImportClassification.Accepted
            assertTrue("Expected isRaw=true for $name", accepted.isRaw)
            assertEquals("Extension for $name", expectedExt, accepted.extension)
        }

        val photoCases = listOf(
            Triple("IMG_001.jpg", "image/jpeg", "JPG"),
            Triple("IMG_002.JPEG", null, "JPEG"),
            Triple("shot.heic", "image/heic", "HEIC"),
            Triple("frame.png", "image/png", "PNG"),
            Triple("image:1001", "image/jpeg", "JPEG"),
        )
        for ((name, mime, expectedExt) in photoCases) {
            val res = ExternalPhotoImporter.classifyExternalImport(name, mime, 2_500_000L)
            assertTrue("Expected Accepted PHOTO for $name ($mime), got $res", res is ExternalImportClassification.Accepted)
            val accepted = res as ExternalImportClassification.Accepted
            assertFalse("Expected isRaw=false for $name", accepted.isRaw)
            assertEquals("Extension for $name", expectedExt, accepted.extension)
        }
    }

    @Test
    fun externalImportRejectsUnsupportedAndEmptyFilesWithClearChineseReason() {
        val rejectedCases = listOf(
            Triple("clip.mp4", "video/mp4", 50_000_000L),
            Triple("movie.mov", "video/quicktime", 80_000_000L),
            Triple("raw_video.mcraw", "application/octet-stream", 100_000_000L),
            Triple("manual.pdf", "application/pdf", 1_024_000L),
            Triple("notes.txt", "text/plain", 512L),
            Triple("archive.zip", "application/zip", 4_096L),
            Triple("song.mp3", "audio/mpeg", 3_000_000L),
            Triple("empty.dng", "image/x-adobe-dng", 0L),
        )
        for ((name, mime, size) in rejectedCases) {
            val res = ExternalPhotoImporter.classifyExternalImport(name, mime, size)
            assertTrue("Expected Rejected for $name ($mime, size=$size), got $res", res is ExternalImportClassification.Rejected)
            val reason = (res as ExternalImportClassification.Rejected).reasonZh
            assertTrue("Reason should be non-blank Chinese: $reason", reason.isNotBlank())
        }
    }

    @Test
    fun lightboxGroupsByDateInReverseChronologicalOrder() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        fun ts(year: Int, month: Int, day: Int, hour: Int): Long =
            Calendar.getInstance(tz).apply {
                set(year, month - 1, day, hour, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        val now = ts(2026, 12, 27, 15)
        val records = listOf(
            sampleRecord("old_year", ts(2025, 11, 8, 10), isRaw = true, ext = "ARW"),
            sampleRecord("today_early", ts(2026, 12, 27, 9), isRaw = false, ext = "JPG"),
            sampleRecord("yesterday", ts(2026, 12, 26, 18), isRaw = true, ext = "CR3"),
            sampleRecord("today_late", ts(2026, 12, 27, 14), isRaw = true, ext = "DNG"),
            sampleRecord("same_year", ts(2026, 12, 20, 12), isRaw = true, ext = "NEF"),
        )

        val sections = LightboxGrouping.groupByDate(records, nowMs = now, timeZone = tz)
        assertEquals(4, sections.size)
        assertEquals("今天", sections[0].title)
        assertEquals(listOf("today_late", "today_early"), sections[0].items.map { it.id })
        assertEquals("昨天", sections[1].title)
        assertEquals(listOf("yesterday"), sections[1].items.map { it.id })
        assertEquals("12月20日", sections[2].title)
        assertEquals("2025年11月8日", sections[3].title)

        assertEquals("RAW", LightboxGrouping.primaryFormatBadge(sections[0].items[0]))
        assertEquals("JPG", LightboxGrouping.primaryFormatBadge(sections[0].items[1]))
        assertEquals("RAW · ARW", LightboxGrouping.detailFormatLabel(sections[3].items[0]))
    }

    @Test
    fun captureFilmRollDecodesLegacyV1AndV2Records() {
        val legacyV1Json = """
            {
              "version": 1,
              "items": [
                {
                  "id": "LUMI_20261226_120000_2",
                  "sourceUri": "content://com.spectrafilm.app.sharedsources/captured/LUMI_20261226_120000_2.dng",
                  "sourceName": "LUMI_20261226_120000_2.dng",
                  "isRaw": true,
                  "lensLabel": "1x",
                  "equivFocalMm": 23,
                  "capturedAtMs": 1700000000000,
                  "status": "READY"
                }
              ]
            }
        """.trimIndent()
        val decodedLegacy = CaptureFilmRoll.decode(legacyV1Json)
        assertEquals(1, decodedLegacy.size)
        assertEquals(PhotoOrigin.CAMERA, decodedLegacy[0].origin)
        assertEquals("DNG", decodedLegacy[0].sourceExtension)
        assertEquals(1f, decodedLegacy[0].progress, 1e-6f)

        val imported = sampleRecord("IMP_1", 1700000005000L, isRaw = true, ext = "RAF")
            .copy(origin = PhotoOrigin.IMPORTED, status = DevelopStatus.DEVELOPING, progress = 0.45f)
        val roundTripped = CaptureFilmRoll.decode(CaptureFilmRoll.encode(listOf(imported)))
        assertEquals(1, roundTripped.size)
        assertEquals(PhotoOrigin.IMPORTED, roundTripped[0].origin)
        assertEquals("RAF", roundTripped[0].sourceExtension)
        assertEquals(0.45f, roundTripped[0].progress, 1e-4f)
    }

    @Test
    fun importBatchSummaryProducesClearChineseFeedback() {
        val allGood = ImportBatchSummary(enqueuedCount = 3, duplicateCount = 0, rejectedReasons = emptyList())
        assertEquals("已导入 3 张照片，正在后台显影", allGood.toUserMessage())

        val singleReject = ImportBatchSummary(
            enqueuedCount = 0,
            duplicateCount = 0,
            rejectedReasons = listOf("暂不支持导入视频文件（clip.mp4），请选择照片或 RAW 底片"),
        )
        assertEquals("暂不支持导入视频文件（clip.mp4），请选择照片或 RAW 底片", singleReject.toUserMessage())

        val mixed = ImportBatchSummary(
            enqueuedCount = 2,
            duplicateCount = 1,
            rejectedReasons = listOf("不支持的文件格式 .pdf（doc.pdf）"),
        )
        assertTrue(mixed.toUserMessage()!!.contains("已导入 2 张照片"))
        assertTrue(mixed.toUserMessage()!!.contains("1 张已在观片台中"))
        assertTrue(mixed.toUserMessage()!!.contains("1 个文件无法导入"))

        val truncated = ImportBatchSummary(
            enqueuedCount = ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT,
            duplicateCount = 0,
            rejectedReasons = emptyList(),
            truncatedCount = 5,
        )
        assertTrue(truncated.toUserMessage()!!.contains("单次最多导入 ${ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT} 张"))
        assertTrue(truncated.toUserMessage()!!.contains("已跳过超出上限的 5 张"))

        val cancelledPartial = ImportBatchSummary(
            enqueuedCount = 4,
            duplicateCount = 1,
            rejectedReasons = emptyList(),
            cancelled = true,
        )
        assertEquals("已取消导入，已保留 4 张照片在后台显影", cancelledPartial.toUserMessage())

        val cancelledEmpty = ImportBatchSummary(
            enqueuedCount = 0,
            duplicateCount = 0,
            rejectedReasons = emptyList(),
            cancelled = true,
        )
        assertEquals("已取消导入", cancelledEmpty.toUserMessage())
    }

    @Test
    fun resolvePhotoPickerMaxItemsClampsSafelyToSystemLimit() {
        assertEquals(30, ExternalPhotoImporter.resolvePhotoPickerMaxItems(systemMaxLimit = 100, configuredMax = 30))
        assertEquals(20, ExternalPhotoImporter.resolvePhotoPickerMaxItems(systemMaxLimit = 20, configuredMax = 30))
        assertEquals(30, ExternalPhotoImporter.resolvePhotoPickerMaxItems(systemMaxLimit = null, configuredMax = 30))
        assertEquals(30, ExternalPhotoImporter.resolvePhotoPickerMaxItems(systemMaxLimit = 1, configuredMax = 30))
        assertEquals(2, ExternalPhotoImporter.resolvePhotoPickerMaxItems(systemMaxLimit = 2, configuredMax = 30))
    }

    @Test
    fun prepareBatchDeduplicatesAndCapsExplicitly() {
        val input = (1..35).map { "uri_$it" } + listOf("uri_1", "uri_2", "uri_3")
        val prepared = ExternalPhotoImporter.prepareBatch(input, maxCount = 30)
        assertEquals(30, prepared.items.size)
        assertEquals("uri_1", prepared.items.first())
        assertEquals("uri_30", prepared.items.last())
        assertEquals(3, prepared.batchDuplicateCount)
        assertEquals(5, prepared.truncatedCount)
    }

    @Test
    fun executeSerialImportBatchReportsProgressIsolatesFaultsAndSupportsCancellation() = runBlocking {
        val snapshots = mutableListOf<ExternalImportProgress>()
        val summary = executeSerialImportBatch(
            rawItems = listOf("a.dng", "b.jpg", "a.dng", "bad.pdf", "c.arw", "d.cr3"),
            maxCount = 4,
            onProgress = { snapshots.add(it) },
        ) { item, _, _, reportStage ->
            when (item) {
                "a.dng" -> {
                    reportStage(item, "正在复制底片…")
                    ExternalImportItemOutcome.Enqueued
                }
                "b.jpg" -> ExternalImportItemOutcome.Duplicate
                "bad.pdf" -> throw IllegalStateException("simulated I/O failure")
                else -> ExternalImportItemOutcome.Enqueued
            }
        }
        assertEquals(2, summary.enqueuedCount)
        assertEquals(1, summary.duplicateCount)
        assertEquals(1, summary.rejectedReasons.size)
        assertEquals(1, summary.truncatedCount) // d.cr3 exceeded maxCount=4 after deduplicating a.dng
        assertFalse(summary.cancelled)
        assertTrue(snapshots.any { it.currentName == "a.dng" && it.stageLabel == "正在复制底片…" })
        assertTrue(snapshots.last().finished)
        assertFalse(snapshots.last().cancelled)

        // Cancellation test: cancel on item 3, keeping 2 already-enqueued items.
        val cancelSnapshots = mutableListOf<ExternalImportProgress>()
        val cancelledSummary = executeSerialImportBatch(
            rawItems = listOf("1.dng", "2.dng", "3.dng", "4.dng"),
            maxCount = 10,
            onProgress = { cancelSnapshots.add(it) },
        ) { item, _, _, _ ->
            if (item == "3.dng") throw CancellationException("user cancelled")
            ExternalImportItemOutcome.Enqueued
        }
        assertTrue(cancelledSummary.cancelled)
        assertEquals(2, cancelledSummary.enqueuedCount)
        assertTrue(cancelSnapshots.last().finished)
        assertTrue(cancelSnapshots.last().cancelled)
    }

    @Test
    fun writeCopyCancellableCleansPartialFileOnCancelAndSucceedsNormally() {
        val dir = Files.createTempDirectory("vora_import_test").toFile()
        try {
            val payload = ByteArray(160 * 1024) { (it % 251).toByte() }
            val okTarget = File(dir, "ok.dng")
            ExternalPhotoImporter.writeCopyCancellable(
                input = ByteArrayInputStream(payload),
                dir = dir,
                target = okTarget,
            )
            assertTrue(okTarget.isFile)
            assertArrayEquals(payload, okTarget.readBytes())

            val cancelTarget = File(dir, "cancelled.dng")
            var checks = 0
            var caughtCancel = false
            try {
                ExternalPhotoImporter.writeCopyCancellable(
                    input = ByteArrayInputStream(payload),
                    dir = dir,
                    target = cancelTarget,
                    checkCancelled = {
                        checks++
                        if (checks >= 2) throw CancellationException("cancelled mid-copy")
                    },
                )
            } catch (_: CancellationException) {
                caughtCancel = true
            }
            assertTrue("Expected CancellationException", caughtCancel)
            assertFalse("Target file must not exist after cancel", cancelTarget.exists())
            val leftovers = dir.listFiles()?.filter { it.name.contains(".partial-") }.orEmpty()
            assertTrue("No .partial temp files should remain: $leftovers", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sampleRecord(id: String, ts: Long, isRaw: Boolean, ext: String): CapturedPhotoRecord =
        CapturedPhotoRecord(
            id = id,
            sourceUri = "content://com.spectrafilm.app.sharedsources/captured/$id.${ext.lowercase()}",
            sourceName = "$id.$ext",
            isRaw = isRaw,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = ts,
            status = DevelopStatus.READY,
            sourceExtension = ext,
            progress = 1f,
        )
}
