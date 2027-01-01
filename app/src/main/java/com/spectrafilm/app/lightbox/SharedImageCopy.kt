/* Vora — bounded, private staging for transient share grants. GPLv3. */
package com.spectrafilm.app.lightbox

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.SharedSourceCopies
import com.spectrafilm.app.camera.CaptureFilmRoll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest

/** Never publish unchecked bytes or use the sender's filename as a path. A provider can reuse
 * the same URI for different photos, so deduplicate by the actual snapshot, not just the URI. */
internal object SharedImageCopy {
    private const val MAX_BYTES = 512L * 1024 * 1024

    suspend fun <T> withCopy(app: Context, uri: Uri, accept: (Uri, String) -> T): T {
        val dir = File(app.filesDir, ExternalPhotoImporter.IMPORTED_DIR)
        check(dir.isDirectory || dir.mkdirs())
        val staging = File.createTempFile("share-", ".part", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val ctx = currentCoroutineContext()
            checkNotNull(app.contentResolver.openInputStream(uri)).use { source ->
                ExternalPhotoImporter.writeCopyCancellable(
                    DigestInputStream(source, digest), dir, staging, maxBytes = MAX_BYTES,
                ) { ctx.ensureActive() }
            }
            val extension = checkNotNull(imageExtension(staging))
            ctx.ensureActive()
            val key = digest.digest().joinToString("") { "%02x".format(it) }
            val target = File(dir, "share-$key.$extension")
            val local = FileProvider.getUriForFile(app, SharedSourceCopies.authority(app), target)
            val created = !target.isFile
            if (created) check(staging.renameTo(target))
            try {
                return accept(local, extension)
            } finally {
                if (created && CaptureFilmRoll.findBySourceUri(app, local.toString()) == null) target.delete()
            }
        } finally {
            staging.delete()
        }
    }

    /** Inspect the bytes, even when a provider reports an image MIME type for a document. DNGs may
     * have no platform-readable preview, so leave their pixel decode to the RAW pipeline. */
    internal fun imageExtension(file: File): String? {
        val header = ByteArray(4)
        if (file.inputStream().use { it.read(header) } != header.size) return null
        if (header.contentEquals(byteArrayOf(73, 73, 42, 0)) || header.contentEquals(byteArrayOf(77, 77, 0, 42))) {
            val exif = ExifInterface(file)
            return "dng".takeIf { exif.hasAttribute(ExifInterface.TAG_DNG_VERSION) }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        file.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        val extension = when (bounds.outMimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heif", "image/heic" -> "heic"
            else -> return null
        }
        val edge = maxOf(bounds.outWidth, bounds.outHeight)
        if (edge <= 0) return null
        val sample = Integer.highestOneBit((edge / 256).coerceAtLeast(1))
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val preview = file.inputStream().use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        preview.recycle()
        return extension
    }
}
