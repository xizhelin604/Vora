/*
 * Spektrafilm for Android — StorageManager, LRU eviction & safe cleanup tests. GPLv3.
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
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageManagerTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        CaptureFilmRoll.resetInMemoryForTest()
        File(app.filesDir, "lumi_film_roll.json").delete()
        File(app.filesDir, GrainCameraController.CAPTURED_DIR).deleteRecursively()
        File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).deleteRecursively()
        File(app.filesDir, SharedSourceCopies.DIR).deleteRecursively()
        File(app.filesDir, "recipes").deleteRecursively()
        File(app.filesDir, StorageManager.RENDERS_DIR).deleteRecursively()
        File(app.filesDir, StorageManager.THUMBS_DIR).deleteRecursively()
        app.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun seedRecord(
        id: String,
        fileName: String,
        renderFile: File? = null,
        thumbFile: File? = null,
    ): CapturedPhotoRecord {
        val uri = "content://${SharedSourceCopies.authority(app)}/${GrainCameraController.CAPTURED_DIR}/$fileName"
        val rec = CapturedPhotoRecord(
            id = id,
            sourceUri = uri,
            sourceName = fileName,
            isRaw = true,
            lensLabel = "1x",
            equivFocalMm = 23,
            capturedAtMs = System.currentTimeMillis(),
            status = DevelopStatus.READY,
            renderedFilePath = renderFile?.absolutePath,
            thumbFilePath = thumbFile?.absolutePath,
            origin = PhotoOrigin.CAMERA,
            sourceExtension = "DNG",
            progress = 1f,
        )
        CaptureFilmRoll.upsert(app, rec)
        val key = requireNotNull(Recipes.keyFor(Uri.parse(uri)))
        Recipes.saveJson(
            ctx = app,
            key = key,
            paramsJson = Presets.toJsonString(GrainDefaultLook.createParamsState()),
            sourceName = fileName,
            rotationDegrees = 0,
        )
        return rec
    }

    @Test
    fun inspectAndClearPreviewCachesPreservesAllOriginalsAndSidecars() {
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR).apply { mkdirs() }
        val importedDir = File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).apply { mkdirs() }
        val rendersDir = File(app.filesDir, StorageManager.RENDERS_DIR).apply { mkdirs() }
        val thumbsDir = File(app.filesDir, StorageManager.THUMBS_DIR).apply { mkdirs() }
        val proxyDir = File(app.cacheDir, StorageManager.PROXY_CACHE_DIR).apply { mkdirs() }
        val exportDir = File(app.cacheDir, StorageManager.EXPORT_CACHE_DIR).apply { mkdirs() }
        val prerenderDir = File(app.cacheDir, StorageManager.PRERENDER_DIR).apply { mkdirs() }

        val dng1 = File(capturedDir, "VORA_001.dng").apply { writeBytes(ByteArray(50_000)) }
        val imp1 = File(importedDir, "IMP_001.arw").apply { writeBytes(ByteArray(40_000)) }
        val render1 = File(rendersDir, "VORA_001.webp").apply { writeBytes(ByteArray(12_000)) }
        val thumb1 = File(thumbsDir, "VORA_001_h1_thumb.webp").apply { writeBytes(ByteArray(3_000)) }
        val proxy1 = File(proxyDir, "abc.bin").apply { writeBytes(ByteArray(25_000)) }
        val exportBin = File(exportDir, "k1.bin").apply { writeBytes(ByteArray(15_000)) }
        val exportMeta = File(exportDir, "k1.json").apply { writeText("{\"key\":\"k1\"}") }
        val prerenderBin = File(prerenderDir, "payload.bin").apply { writeBytes(ByteArray(18_000)) }
        val tempStage = File(app.cacheDir, "spectrafilm-export-old.jpg.part").apply { writeBytes(ByteArray(4_000)) }
        val dngTemp = File(capturedDir, "VORA_002.dng.tmp").apply { writeBytes(ByteArray(2_000)) }

        val rec = seedRecord("VORA_001", dng1.name, render1, thumb1)
        val recipeKey = Recipes.keyFor(Uri.parse(rec.sourceUri))

        val before = StorageManager.inspectUsage(app)
        assertTrue(before.originalsBytes >= 90_000L)
        assertEquals(12_000L, before.previewRendersBytes)
        assertEquals(3_000L, before.thumbnailsBytes)
        assertEquals(25_000L, before.proxyCacheBytes)
        assertEquals(15_000L + exportMeta.length(), before.exportCacheBytes)
        assertEquals(18_000L, before.prerenderCacheBytes)
        assertEquals(6_000L, before.tempFilesBytes)

        val expectedCacheBytes = before.previewCacheBytes
        val cleared = StorageManager.clearPreviewCaches(app)

        assertEquals(expectedCacheBytes, cleared.freedBytes)
        assertEquals(0L, cleared.after.previewCacheBytes)
        assertEquals(before.originalsBytes, cleared.after.originalsBytes)

        // Originals, imported originals, Sidecar recipes & film roll MUST remain 100% intact.
        assertTrue("Original DNG must remain intact", dng1.isFile)
        assertTrue("Imported RAW must remain intact", imp1.isFile)
        assertTrue("Sidecar recipe must remain intact", Recipes.exists(app, recipeKey))
        val updatedRec = CaptureFilmRoll.records.value.firstOrNull { it.id == "VORA_001" }
        assertNotNull("Film roll record must remain intact", updatedRec)
        assertNull("Cached render path should reset for lazy rebuild", updatedRec!!.renderedFilePath)
        assertNull("Cached thumb path should reset for lazy rebuild", updatedRec.thumbFilePath)

        // All caches & temps MUST be gone.
        assertFalse(render1.exists())
        assertFalse(thumb1.exists())
        assertFalse(proxy1.exists())
        assertFalse(exportBin.exists())
        assertFalse(exportMeta.exists())
        assertFalse(prerenderBin.exists())
        assertFalse(tempStage.exists())
        assertFalse(dngTemp.exists())
    }

    @Test
    fun cleanupRemovesOrphanCachesAndStaleTempsWithoutTouchingActiveFilesOrOriginals() {
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR).apply { mkdirs() }
        val rendersDir = File(app.filesDir, StorageManager.RENDERS_DIR).apply { mkdirs() }
        val thumbsDir = File(app.filesDir, StorageManager.THUMBS_DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()
        val oldTime = now - StorageManager.STALE_TEMP_AGE_MS - 60_000L

        val dngActive = File(capturedDir, "VORA_KEEP.dng").apply { writeBytes(ByteArray(10_000)) }
        val activeRender = File(rendersDir, "VORA_KEEP.webp").apply { writeBytes(ByteArray(5_000)) }
        val legacyRender = File(rendersDir, "VORA_KEEP.jpg").apply {
            writeBytes(ByteArray(8_000))
            setLastModified(oldTime)
        }
        val orphanRender = File(rendersDir, "VORA_DELETED.jpg").apply {
            writeBytes(ByteArray(9_000))
            setLastModified(oldTime)
        }
        val activeThumb = File(thumbsDir, "VORA_KEEP_h2_thumb.webp").apply { writeBytes(ByteArray(2_000)) }
        val staleThumb = File(thumbsDir, "VORA_KEEP_h1_thumb.jpg").apply { writeBytes(ByteArray(2_000)) }
        val orphanThumb = File(thumbsDir, "VORA_DELETED_thumb.jpg").apply { writeBytes(ByteArray(2_000)) }

        val staleTemp = File(app.cacheDir, "spectrafilm-publish-123.jpg.tmp").apply {
            writeBytes(ByteArray(3_000))
            setLastModified(oldTime)
        }
        val freshTemp = File(app.cacheDir, "spectrafilm-publish-live.jpg.tmp").apply {
            writeBytes(ByteArray(3_000))
            setLastModified(now)
        }

        seedRecord("VORA_KEEP", dngActive.name, activeRender, activeThumb)

        val report = StorageManager.cleanupTempAndOrphanCaches(app)

        assertTrue(report.removedTempFiles >= 1)
        assertEquals(4, report.removedOrphanCacheFiles)

        assertTrue(dngActive.exists())
        assertTrue(activeRender.exists())
        assertTrue(activeThumb.exists())
        assertTrue("Fresh in-flight temp file must not be deleted", freshTemp.exists())

        assertFalse("Superseded legacy .jpg render should be removed", legacyRender.exists())
        assertFalse("Orphan render should be removed", orphanRender.exists())
        assertFalse("Stale thumb hash should be removed", staleThumb.exists())
        assertFalse("Orphan thumb should be removed", orphanThumb.exists())
        assertFalse("Stale temp should be removed", staleTemp.exists())
    }

    @Test
    fun enforcePreviewCacheBudgetEvictsOldestEntriesFirstByLru() {
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR).apply { mkdirs() }
        val rendersDir = File(app.filesDir, StorageManager.RENDERS_DIR).apply { mkdirs() }
        val proxyDir = File(app.cacheDir, StorageManager.PROXY_CACHE_DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()

        val dngA = File(capturedDir, "A.dng").apply { writeBytes(ByteArray(50_000)) }
        val dngB = File(capturedDir, "B.dng").apply { writeBytes(ByteArray(50_000)) }
        val renderA = File(rendersDir, "A.webp").apply {
            writeBytes(ByteArray(10_000))
            setLastModified(now - 30_000L)
        }
        val renderB = File(rendersDir, "B.webp").apply {
            writeBytes(ByteArray(10_000))
            setLastModified(now - 5_000L)
        }
        val proxyOld = File(proxyDir, "old.bin").apply {
            writeBytes(ByteArray(12_000))
            setLastModified(now - 60_000L)
        }

        seedRecord("A", dngA.name, renderA, null)
        seedRecord("B", dngB.name, renderB, null)

        // Total cache = 32_000 bytes; cap at 15_000 -> proxyOld (oldest) and renderA (second oldest)
        // must be evicted, leaving only renderB (10_000 <= 15_000). Originals must stay untouched.
        val report = StorageManager.enforcePreviewCacheBudget(app, maxBytes = 15_000L)

        assertEquals(2, report.evictedLruFiles)
        assertFalse(proxyOld.exists())
        assertFalse(renderA.exists())
        assertTrue(renderB.exists())
        assertTrue(dngA.exists())
        assertTrue(dngB.exists())
    }

    @Test
    fun removeByIdAlsoDeletesCapturedOriginalAndSidecarToPreventOrphans() {
        val capturedDir = File(app.filesDir, GrainCameraController.CAPTURED_DIR).apply { mkdirs() }
        val rendersDir = File(app.filesDir, StorageManager.RENDERS_DIR).apply { mkdirs() }
        val thumbsDir = File(app.filesDir, StorageManager.THUMBS_DIR).apply { mkdirs() }

        val dng = File(capturedDir, "VORA_FAIL_1.dng").apply { writeBytes(ByteArray(8_192)) }
        val render = File(rendersDir, "FAIL_1.webp").apply { writeBytes(ByteArray(1_024)) }
        val thumb = File(thumbsDir, "FAIL_1_h1_thumb.webp").apply { writeBytes(ByteArray(512)) }
        val rec = seedRecord("FAIL_1", dng.name, render, thumb)
        val key = Recipes.keyFor(Uri.parse(rec.sourceUri))

        val removed = CaptureFilmRoll.removeById(app, "FAIL_1")
        assertNotNull(removed)
        assertFalse("removeById must delete owned DNG original", dng.exists())
        assertFalse("removeById must delete render", render.exists())
        assertFalse("removeById must delete thumb", thumb.exists())
        assertFalse("removeById must delete Sidecar", Recipes.exists(app, key))
    }

    @Test
    fun formatBytesProducesHumanReadableSiUnits() {
        assertEquals("0 B", StorageManager.formatBytes(0L))
        assertEquals("512 KB", StorageManager.formatBytes(512_000L))
        assertEquals("300.0 MB", StorageManager.formatBytes(300_000_000L))
        assertEquals("2.82 GB", StorageManager.formatBytes(2_820_000_000L))
    }
}
