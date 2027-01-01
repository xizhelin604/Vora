/* Vora — inbound shares. GPLv3. */
package com.spectrafilm.app

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import com.spectrafilm.app.lightbox.SharedImageCopy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExternalShareHandlerTest {
    private val receiver = ExternalShareHandler()
    private fun uri(n: Int) = Uri.parse("content://photos/images/$n")
    private fun single() = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri(1))
    private fun multiple(items: List<Uri>) = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items))

    @Test fun sendAcceptsImageTypesAndDoesNotReadMirroredClipTwice() {
        for (type in listOf("image/jpeg", "image/png", "image/webp", "image/x-adobe-dng")) {
            val intent = single().setType(type).apply { clipData = ClipData.newRawUri(null, uri(1)) }
            assertEquals(ImageShare(listOf(uri(1)), false, false, false), receiver.take(intent))
        }
    }

    @Test fun deliveryIsConsumedOnceAndHistoryNeverReplays() {
        val intent = single()
        assertEquals(listOf(uri(1)), receiver.take(intent)?.uris)
        assertNull(receiver.take(intent))
        assertNull(ExternalShareHandler().take(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)))
        // A deliberate subsequent share can reopen the same durable frame.
        assertEquals(listOf(uri(1)), receiver.take(single())?.uris)
    }

    @Test fun multipleKeepsFirstSeenOrderAndCapsDistinctUris() {
        val uris = listOf(uri(3), uri(3)) + (1..40).map(::uri)
        val intent = multiple(uris)
        val share = requireNotNull(receiver.take(intent))
        assertTrue(share.multiple)
        assertTrue(share.clipped)
        assertEquals(uris.distinct().take(24), share.uris)
        assertNull(receiver.take(intent))
        assertFalse(requireNotNull(receiver.take(multiple(share.uris))).clipped)
    }

    @Test fun clipDataIsAFallbackForBothActions() {
        val clip = ClipData.newRawUri(null, uri(2)).apply { addItem(ClipData.Item(uri(4))) }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").apply { clipData = clip }
        assertEquals(listOf(uri(2), uri(4)), receiver.take(intent)?.uris)
        assertEquals(listOf(uri(2)), receiver.take(Intent(intent).setAction(Intent.ACTION_SEND))?.uris)
    }

    @Test fun rejectEmptyNonContentAndNonImagesWithoutAdoptingPaths() {
        for (intent in listOf(
            Intent(Intent.ACTION_SEND).setType("image/png"),
            single().putExtra(Intent.EXTRA_STREAM, "not a URI"),
            single().putExtra(Intent.EXTRA_STREAM, Uri.EMPTY),
            single().putExtra(Intent.EXTRA_STREAM, Uri.parse("content:///bad")),
            single().putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///data/private.jpg")),
            single().setType("text/plain"),
            multiple(emptyList()),
        )) {
            val share = requireNotNull(receiver.take(intent))
            assertTrue(share.invalid)
            assertTrue(share.uris.isEmpty())
        }
        assertNull(receiver.take(single().setAction(Intent.ACTION_VIEW)))
        assertNull(receiver.take(single().setAction(Intent.ACTION_EDIT)))
    }

    @Test fun partialBatchStaysOnLightboxEvenWhenOnlyOneFrameSurvives() {
        val share = requireNotNull(receiver.take(multiple(listOf(Uri.EMPTY, uri(7)))))
        assertTrue(share.invalid)
        assertEquals(listOf(uri(7)), share.uris)
        val frame = CapturedPhotoRecord(
            "IMP_1", uri(7).toString(), "test.jpg", false, "", 0, 1L, DevelopStatus.READY,
            origin = PhotoOrigin.IMPORTED,
        )
        val result = ImportedBatch(listOf(frame), share.multiple, share.invalid)
        assertEquals(ShareDestination.LIGHTBOX, result.destination)
        assertEquals(ShareDestination.EDITOR, result.copy(multiple = false).destination)
        assertEquals(ShareDestination.FAILED, result.copy(frames = emptyList()).destination)
    }

    @Test fun missingGrantAndPrivateProviderDoNotPublishAnything() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val own = Uri.parse("content://${SharedSourceCopies.authority(app)}/captured/1.dng")
        val request = requireNotNull(receiver.take(multiple(listOf(uri(9), own))))
        val result = ExternalPhotoImporter.importShare(app, request) {}
        assertTrue(result.frames.isEmpty())
        assertTrue(File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).listFiles().isNullOrEmpty())
    }

    @Test fun identicalSnapshotsReuseAnIdentityAndUnclaimedCopiesAreRemoved() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        suspend fun snapshot(color: Int): Uri {
            bitmap.eraseColor(color)
            val bytes = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            shadowOf(app.contentResolver).registerInputStream(uri(1), bytes.toByteArray().inputStream())
            return SharedImageCopy.withCopy(app, uri(1)) { local, extension ->
                assertEquals("png", extension)
                assertTrue(ExternalPhotoImporter.isImportedCopy(app, local.toString()))
                local
            }
        }
        try {
            val first = snapshot(android.graphics.Color.RED)
            assertEquals(first, snapshot(android.graphics.Color.RED))
            assertFalse(first == snapshot(android.graphics.Color.BLUE))
            assertTrue(File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR).listFiles().isNullOrEmpty())
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun validatedTypeComesFromBytesEvenForMisleadingFileNames() {
        val file = RuntimeEnvironment.getApplication().cacheDir.resolve("misleading.dng")
        val bitmap = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888)
        try {
            for ((format, extension) in listOf(
                Bitmap.CompressFormat.JPEG to "jpg",
                Bitmap.CompressFormat.PNG to "png",
                Bitmap.CompressFormat.WEBP_LOSSLESS to "webp",
            )) {
                file.outputStream().use { assertTrue(bitmap.compress(format, 95, it)) }
                assertEquals(extension, SharedImageCopy.imageExtension(file))
            }
        } finally {
            bitmap.recycle()
            file.delete()
        }
    }

    @Test fun corruptAndOversizedSnapshotsDoNotSurvive() {
        val dir = RuntimeEnvironment.getApplication().cacheDir.resolve("share-test").apply { mkdirs() }
        val file = dir.resolve("bad.jpg")
        file.writeText("plain text")
        assertNull(SharedImageCopy.imageExtension(file))
        file.delete()
        val error = runCatching {
            ExternalPhotoImporter.writeCopyCancellable(ByteArray(10).inputStream(), dir, file, maxBytes = 9)
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(dir.listFiles().isNullOrEmpty())
    }
}
