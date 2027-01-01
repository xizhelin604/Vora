/* Vora — bounded contact sheet image sources and publication. GPLv3. */
package com.spectrafilm.app.contactsheet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.ExportFormat
import com.spectrafilm.app.GrainDefaultLook
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.OpenPlaceholder
import com.spectrafilm.app.OutputBitDepth
import com.spectrafilm.app.OutputDescriptor
import com.spectrafilm.app.PlaceholderTransform
import com.spectrafilm.app.SourceExif
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import com.spectrafilm.app.platformSampleSize
import com.spectrafilm.app.saveToGallery
import com.spectrafilm.engine.ColorSpace
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal fun CapturedPhotoRecord.sheetFilm(): String {
    // The import queue populates Clear even when the sender supplied no stock.
    val placeholder = origin == PhotoOrigin.IMPORTED && revision <= 1 &&
        filmDisplayName == GrainDefaultLook.LOOK_DISPLAY_NAME
    return if (placeholder || filmDisplayName == GrainFilmLibrary.ORIGINAL_DISPLAY_NAME) "" else filmDisplayName
}

internal data class SheetPhoto(val source: Uri, val film: String, val thumbnail: Bitmap)

/** Freeze source order and identity once. Never decode a sensor-size DNG via BitmapFactory:
 * some RAW codecs ignore inSampleSize. Wait only for RAWs still being developed. */
internal suspend fun loadSheetPhotos(context: Context, ids: List<String>): List<SheetPhoto> {
    CaptureFilmRoll.ensureLoaded(context)
    val roll = CaptureFilmRoll.records.first { records ->
        records.none { it.id in ids && it.isRaw && it.status == DevelopStatus.DEVELOPING }
    }.associateBy { it.id }
    val photos = mutableListOf<SheetPhoto>()
    try {
        for (id in ids) {
            currentCoroutineContext().ensureActive()
            val record = roll[id] ?: throw IOException("Missing frame")
            val render = record.renderedFilePath?.let(::File)?.takeIf { it.isFile }?.toUri()
            // Prefer original pixels for standard files and the developed image for RAW.
            // The gallery JPEG can outlive an evicted render or a revoked picker grant.
            val candidates = listOfNotNull(
                record.sourceUri.takeUnless { record.isRaw }?.toUri(),
                render,
                record.galleryUri?.toUri(),
            ).distinct()
            photos += candidates.firstNotNullOfOrNull { source ->
                try {
                    SheetPhoto(source, record.sheetFilm(), decodeSheetPhoto(context, source, 480))
                } catch (_: IOException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            } ?: throw IOException("Missing frame pixels")
        }
        return photos
    } catch (failure: Throwable) {
        photos.forEach { it.thumbnail.recycle() }
        throw failure
    }
}

internal fun decodeSheetPhoto(context: Context, uri: Uri, maxEdge: Int): Bitmap {
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= 28) {
        // ImageDecoder applies all eight EXIF transforms, including mirrored orientations.
        try {
            val source = if (uri.scheme == "file") ImageDecoder.createSource(File(requireNotNull(uri.path)))
                else ImageDecoder.createSource(resolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val scale = maxEdge.toFloat() / maxOf(w, h)
                if (scale < 1f) decoder.setTargetSize(
                    (w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1),
                )
            }
        } catch (_: IOException) {
            // Some providers only support streams. Fall through to the bounded API 24 path.
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Invalid frame")
    options.inSampleSize = platformSampleSize(maxOf(options.outWidth, options.outHeight), maxEdge)
    // A power-of-two sample can otherwise leave a nearly 5600px intermediate.
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 3200) {
        options.inSampleSize *= 2
    }
    options.inJustDecodeBounds = false
    val transform = resolver.openInputStream(uri)?.use {
        val exif = ExifInterface(it.buffered())
        PlaceholderTransform(exif.isFlipped, exif.rotationDegrees)
    } ?: throw IOException("Missing frame")
    val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw IOException("Frame decode failed")
    return OpenPlaceholder.applyTransform(bitmap, transform, maxEdge)
}

internal suspend fun exportSheet(
    context: Context,
    renderer: ContactSheetRenderer,
    photos: List<SheetPhoto>,
): Uri = withContext(Dispatchers.IO) {
    val job = currentCoroutineContext()
    val page = createBitmap(PRINT_WIDTH, renderer.layout.printHeight)
    try {
        renderer.draw(Canvas(page), release = Bitmap::recycle) { index ->
            job.ensureActive()
            val slot = renderer.layout.slots[index]
            decodeSheetPhoto(context, photos[index].source, (slot.w * 2).roundToInt().coerceAtMost(PRINT_WIDTH))
        }
        job.ensureActive()
        val date = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
        saveToGallery(
            ctx = context, bmp = page,
            descriptor = OutputDescriptor.rendered(ExportFormat.JPEG, ColorSpace.SRGB, true, OutputBitDepth.UINT8),
            jpegQuality = 96,
            sourceExif = SourceExif(mapOf(
                ExifInterface.TAG_DATETIME to date,
                ExifInterface.TAG_DATETIME_ORIGINAL to date,
                ExifInterface.TAG_DATETIME_DIGITIZED to date,
            )),
            displayName = "VORA_CS_${System.currentTimeMillis()}",
        )
    } finally {
        page.recycle()
    }
}
