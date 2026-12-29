/*
 * Spektrafilm for Android — export EXIF. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Which source EXIF tags an export carries (GPS only on request) and how they are written.
 * Split out of ImagePipeline.kt (#273).
 */
package com.spectrafilm.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.libraw.RawDecoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream

/**
 * Comprehensive list of standard ExifInterface TAG_* attributes copied verbatim from the
 * source image into the export. Deliberately includes GPS/location (the user wants a FULL
 * copy). Tags that MUST reflect the exported (rendered) image rather than the source —
 * orientation, software, and the width/height/pixel-dimension family — are NOT in this list;
 * they are written explicitly as overrides in [applySourceExif] AFTER this bulk copy.
 */
private val EXIF_COPY_TAGS: List<String> = listOf(
    // --- Camera / image description ---
    ExifInterface.TAG_MAKE,
    ExifInterface.TAG_MODEL,
    ExifInterface.TAG_IMAGE_DESCRIPTION,
    ExifInterface.TAG_ARTIST,
    ExifInterface.TAG_COPYRIGHT,
    ExifInterface.TAG_USER_COMMENT,
    ExifInterface.TAG_X_RESOLUTION,
    ExifInterface.TAG_Y_RESOLUTION,
    ExifInterface.TAG_RESOLUTION_UNIT,
    ExifInterface.TAG_BODY_SERIAL_NUMBER,
    ExifInterface.TAG_CAMERA_OWNER_NAME,
    // --- Lens ---
    ExifInterface.TAG_LENS_MAKE,
    ExifInterface.TAG_LENS_MODEL,
    ExifInterface.TAG_LENS_SERIAL_NUMBER,
    ExifInterface.TAG_LENS_SPECIFICATION,
    // --- Exposure ---
    ExifInterface.TAG_EXPOSURE_TIME,
    ExifInterface.TAG_F_NUMBER,
    ExifInterface.TAG_EXPOSURE_PROGRAM,
    ExifInterface.TAG_SPECTRAL_SENSITIVITY,
    ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
    ExifInterface.TAG_ISO_SPEED_RATINGS,
    ExifInterface.TAG_ISO_SPEED,
    ExifInterface.TAG_SENSITIVITY_TYPE,
    ExifInterface.TAG_OECF,
    ExifInterface.TAG_SHUTTER_SPEED_VALUE,
    ExifInterface.TAG_APERTURE_VALUE,
    ExifInterface.TAG_BRIGHTNESS_VALUE,
    ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
    ExifInterface.TAG_MAX_APERTURE_VALUE,
    ExifInterface.TAG_SUBJECT_DISTANCE,
    ExifInterface.TAG_METERING_MODE,
    ExifInterface.TAG_LIGHT_SOURCE,
    ExifInterface.TAG_FLASH,
    ExifInterface.TAG_FOCAL_LENGTH,
    ExifInterface.TAG_FLASH_ENERGY,
    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
    ExifInterface.TAG_EXPOSURE_MODE,
    ExifInterface.TAG_EXPOSURE_INDEX,
    ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
    ExifInterface.TAG_SCENE_CAPTURE_TYPE,
    ExifInterface.TAG_GAIN_CONTROL,
    ExifInterface.TAG_CONTRAST,
    ExifInterface.TAG_SATURATION,
    ExifInterface.TAG_SHARPNESS,
    ExifInterface.TAG_SUBJECT_DISTANCE_RANGE,
    ExifInterface.TAG_SENSING_METHOD,
    ExifInterface.TAG_FILE_SOURCE,
    ExifInterface.TAG_SCENE_TYPE,
    ExifInterface.TAG_CUSTOM_RENDERED,
    ExifInterface.TAG_SUBJECT_AREA,
    ExifInterface.TAG_SUBJECT_LOCATION,
    // --- White balance / colour ---
    ExifInterface.TAG_WHITE_BALANCE,
    ExifInterface.TAG_COLOR_SPACE,
    ExifInterface.TAG_WHITE_POINT,
    ExifInterface.TAG_PRIMARY_CHROMATICITIES,
    ExifInterface.TAG_COMPONENTS_CONFIGURATION,
    // --- Date / time ---
    ExifInterface.TAG_DATETIME,
    ExifInterface.TAG_DATETIME_ORIGINAL,
    ExifInterface.TAG_DATETIME_DIGITIZED,
    ExifInterface.TAG_SUBSEC_TIME,
    ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
    ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
    ExifInterface.TAG_OFFSET_TIME,
    ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
    ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
    // --- EXIF / Interop versions ---
    ExifInterface.TAG_EXIF_VERSION,
    ExifInterface.TAG_FLASHPIX_VERSION,
    ExifInterface.TAG_MAKER_NOTE,
    ExifInterface.TAG_IMAGE_UNIQUE_ID,
)

/**
 * GPS / location EXIF tags, kept SEPARATE from [EXIF_COPY_TAGS] so they can be
 * gated behind the "preserve location on export" setting (default OFF — strip).
 * Security review F3: a photo app must not silently bake location into shared files.
 */
private val EXIF_GPS_TAGS: List<String> = listOf(
    ExifInterface.TAG_GPS_VERSION_ID,
    ExifInterface.TAG_GPS_LATITUDE,
    ExifInterface.TAG_GPS_LATITUDE_REF,
    ExifInterface.TAG_GPS_LONGITUDE,
    ExifInterface.TAG_GPS_LONGITUDE_REF,
    ExifInterface.TAG_GPS_ALTITUDE,
    ExifInterface.TAG_GPS_ALTITUDE_REF,
    ExifInterface.TAG_GPS_TIMESTAMP,
    ExifInterface.TAG_GPS_DATESTAMP,
    ExifInterface.TAG_GPS_SATELLITES,
    ExifInterface.TAG_GPS_STATUS,
    ExifInterface.TAG_GPS_MEASURE_MODE,
    ExifInterface.TAG_GPS_DOP,
    ExifInterface.TAG_GPS_SPEED_REF,
    ExifInterface.TAG_GPS_SPEED,
    ExifInterface.TAG_GPS_TRACK_REF,
    ExifInterface.TAG_GPS_TRACK,
    ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
    ExifInterface.TAG_GPS_IMG_DIRECTION,
    ExifInterface.TAG_GPS_MAP_DATUM,
    ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
    ExifInterface.TAG_GPS_DEST_LATITUDE,
    ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
    ExifInterface.TAG_GPS_DEST_LONGITUDE,
    ExifInterface.TAG_GPS_DEST_BEARING_REF,
    ExifInterface.TAG_GPS_DEST_BEARING,
    ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
    ExifInterface.TAG_GPS_DEST_DISTANCE,
    ExifInterface.TAG_GPS_PROCESSING_METHOD,
    ExifInterface.TAG_GPS_AREA_INFORMATION,
    ExifInterface.TAG_GPS_DIFFERENTIAL,
    ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
)

/**
 * A snapshot of the source image's standard EXIF tags, captured from the source URI before
 * export so it can be re-applied to the exported JPEG. [tags] maps tag name -> attribute
 * string for every non-null tag in [EXIF_COPY_TAGS]. Empty when the source has no readable
 * EXIF (e.g. the synthetic demo image, or a source whose EXIF cannot be parsed).
 */
class SourceExif(val tags: Map<String, String>) {
    val isEmpty: Boolean get() = tags.isEmpty()
}

/**
 * Read all standard [EXIF_COPY_TAGS] from [sourceUri] (via the content resolver). Returns an
 * empty [SourceExif] if the URI is null, has no EXIF, or cannot be parsed — never throws.
 *
 * With [keepGps], a MediaStore-backed source on Android 10+ is read through its original-media
 * form (`MediaStore.setRequireOriginal`), because MediaStore otherwise hands back a stream with
 * the location bytes redacted and the export silently loses GPS (#261). That read needs
 * `ACCESS_MEDIA_LOCATION`; if it fails for ANY reason — the permission is not held, or the
 * provider rejects the query parameter — the plain read below is the fallback, so the worst case
 * is an export without GPS, never an export without EXIF at all.
 */
/**
 * Pure-JVM predicate: true only when [name]/[mimeType] could be a LibRaw-readable RAW container.
 * Rejects positively-known non-RAW still images (JPG/PNG/HEIC/WebP/GIF/BMP), videos, and `.mcraw`.
 */
internal fun shouldQueryLibRawForSource(name: String, mimeType: String?): Boolean =
    detectSourceKind(name, mimeType) == SourceFileKind.RAW

/**
 * Rejects empty or trivially truncated regular files (< 16 bytes) before calling into LibRaw.
 * Negative sizes (`-1L` from providers that do not report `statSize`) remain eligible.
 */
internal fun isEligibleRawStatSize(statSize: Long): Boolean =
    statSize < 0L || statSize >= 16L

internal fun shouldQueryLibRawForUri(ctx: Context, uri: Uri?): Boolean {
    if (uri == null) return false
    val mimeType = runCatching { ctx.contentResolver.getType(uri) }.getOrNull()
    return shouldQueryLibRawForSource(uri.lastPathSegment.orEmpty(), mimeType)
}

/**
 * Extracts authentic camera/lens/exposure metadata directly from a RAW file header via LibRaw
 * (no pixel unpack). Handles containers where Android's [ExifInterface] misses tags (.CR3, .RAF,
 * .RW2, .ORF, newer .ARW/.NEF). Never throws; returns null if unreadable or non-RAW.
 */
internal fun extractRawMetadataFromUri(ctx: Context, uri: Uri?): SourceCameraMetadata? {
    if (uri == null || !shouldQueryLibRawForUri(ctx, uri)) return null
    val rawMeta = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            if (!isEligibleRawStatSize(pfd.statSize)) return@use null
            RawDecoder.extractMetadata(pfd.fd)
        }
    }.getOrNull() ?: return null
    val mapped = SourceCameraMetadata(
        make = rawMeta.make.takeIf { it.isNotBlank() },
        model = rawMeta.model.takeIf { it.isNotBlank() },
        lensMake = rawMeta.lensMake.takeIf { it.isNotBlank() },
        lensModel = rawMeta.lensModel.takeIf { it.isNotBlank() },
        focalLengthMm = rawMeta.focalLengthMm.takeIf { it.isFinite() && it > 0f },
        equivFocalLength35mm = rawMeta.equivFocalLength35mm.takeIf { it > 0 },
        aperture = rawMeta.aperture.takeIf { it.isFinite() && it > 0f },
        exposureTimeSec = rawMeta.exposureTimeSec.takeIf { it.isFinite() && it > 0.0 },
        iso = rawMeta.iso.takeIf { it > 0 },
        dateTimeOriginal = SourceCameraMetadata.formatExifTimestampSeconds(rawMeta.timestampSec),
        orientation = SourceCameraMetadata.exifOrientationFromLibRawFlip(rawMeta.libRawFlip),
    )
    return mapped.takeUnless { it.isEmpty }
}

/**
 * Extracts combined authentic [SourceCameraMetadata] from [uri] by reading both [ExifInterface]
 * and LibRaw header metadata (for RAW containers), merging without ever substituting host phone
 * identity.
 */
internal fun readSourceCameraMetadata(ctx: Context, uri: Uri?, isRawHint: Boolean = true): SourceCameraMetadata {
    if (uri == null) return SourceCameraMetadata.EMPTY
    val exifMeta: SourceCameraMetadata = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val exif = ExifInterface(input)
            SourceCameraMetadata.fromExifLookup { tag -> exif.getAttribute(tag) }
        }
    }.getOrNull() ?: SourceCameraMetadata.EMPTY
    val needsLibRaw = isRawHint && shouldQueryLibRawForUri(ctx, uri)
    val libRawMeta = if (needsLibRaw) extractRawMetadataFromUri(ctx, uri) else null
    return exifMeta.mergeWithFallback(libRawMeta)
}

fun readSourceExif(
    ctx: Context,
    sourceUri: Uri?,
    keepGps: Boolean = false,
    sidecarMetadata: SourceCameraMetadata? = null,
    overrideOpticalTags: Boolean = false,
): SourceExif {
    if (sourceUri == null) {
        return SourceExif(
            SourceCameraMetadata.mergeIntoExifTags(emptyMap(), sidecarMetadata, overrideOpticalTags),
        )
    }
    fun readFromOrThrow(uri: Uri): SourceExif =
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            val exif = ExifInterface(input)
            val map = HashMap<String, String>()
            // GPS/location is only captured when the user has opted in (default OFF);
            // never reading it keeps location out of the export entirely. (F3.)
            val tags = if (keepGps) EXIF_COPY_TAGS + EXIF_GPS_TAGS else EXIF_COPY_TAGS
            for (tag in tags) {
                exif.getAttribute(tag)?.let { map[tag] = it }
            }
            SourceExif(map)
        } ?: SourceExif(emptyMap())
    fun readFrom(uri: Uri): SourceExif =
        runCatching { readFromOrThrow(uri) }.getOrDefault(SourceExif(emptyMap()))
    val base = if (!keepGps) {
        readFrom(sourceUri)
    } else {
        // A shared photo's working copy (#508) was read through a location-redacted stream; its
        // original, while still granted, is where the GPS lives.
        val metadataUri = SharedSourceCopies.originOf(sourceUri) ?: sourceUri
        val originalUri = originalMediaUriForGpsMetadata(metadataUri) ?: metadataUri
        if (originalUri == sourceUri) readFrom(sourceUri)
        else runCatching { readFromOrThrow(originalUri) }.getOrElse { readFrom(sourceUri) }
    }
    // Enrich missing EXIF fields on external RAW containers (CR3/RAF/RW2/ORF/ARW/NEF) via
    // LibRaw header metadata + persisted Sidecar source metadata, never overwriting authentic
    // camera identity with host device info.
    val missingCoreTags = base.tags[ExifInterface.TAG_MODEL].isNullOrBlank() ||
        base.tags[ExifInterface.TAG_LENS_MODEL].isNullOrBlank() ||
        base.tags[ExifInterface.TAG_FOCAL_LENGTH].isNullOrBlank() ||
        base.tags[ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY].isNullOrBlank()
    val rawFallback = if (missingCoreTags && shouldQueryLibRawForUri(ctx, sourceUri)) {
        extractRawMetadataFromUri(ctx, sourceUri)
    } else {
        null
    }
    val combinedMeta = when {
        sidecarMetadata != null && !sidecarMetadata.isEmpty && rawFallback != null ->
            sidecarMetadata.mergeWithFallback(rawFallback)
        sidecarMetadata != null && !sidecarMetadata.isEmpty -> sidecarMetadata
        else -> rawFallback
    }
    val mergedTags = SourceCameraMetadata.mergeIntoExifTags(
        baseTags = base.tags,
        metadata = combinedMeta,
        overrideOpticalTags = overrideOpticalTags,
    )
    return SourceExif(mergedTags)
}

/**
 * Apply the captured [source] EXIF to the [dest] ExifInterface (opened on the exported JPEG),
 * then write the Spektrafilm overrides and call saveAttributes(). Overrides written AFTER the
 * bulk copy so they win:
 *   - TAG_ORIENTATION = ORIENTATION_NORMAL (1): Spektrafilm bakes rotation/orientation into the
 *     exported pixels (loadSource applies manual rotation), so viewers must not re-rotate.
 *   - TAG_SOFTWARE = "Vora".
 *   - width / height / pixel-x/y dimensions = the EXPORTED dimensions (the render may be
 *     cropped/resized/rotated vs the source).
 * Works for an empty [source] too: only the overrides are written, which is the desired
 * behaviour for the demo image / EXIF-less sources.
 */
private fun applySourceExif(
    dest: ExifInterface,
    source: SourceExif,
    outW: Int,
    outH: Int,
    outputColorSpace: OutputExifColorSpace,
) {
    for ((tag, value) in source.tags) {
        runCatching { dest.setAttribute(tag, value) }
    }
    dest.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
    dest.setAttribute(ExifInterface.TAG_SOFTWARE, "Vora")
    dest.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, outW.toString())
    dest.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, outH.toString())
    dest.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, outW.toString())
    dest.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, outH.toString())
    // The source tag describes the camera file, not these rendered samples. Always override it.
    dest.setAttribute(ExifInterface.TAG_COLOR_SPACE, outputColorSpace.value.toString())
    dest.saveAttributes()
}

/** Apply [source] EXIF + Spektrafilm overrides to an exported JPEG at filesystem [path]. */
internal fun writeExifToPath(
    path: String,
    source: SourceExif,
    outW: Int,
    outH: Int,
    outputColorSpace: OutputExifColorSpace,
) {
    applySourceExif(ExifInterface(path), source, outW, outH, outputColorSpace)
}

/**
 * Tiny valid 1x1 JPEG template generated once via the platform encoder so [ExifInterface]
 * can serialize a standards-compliant `APP1 (Exif\0\0)` segment in < 1 ms (~1-4 KB I/O)
 * instead of rewriting an entire multi-megabyte exported JPEG file on disk.
 */
private val MINIMAL_EXIF_TEMPLATE_JPEG: ByteArray by lazy {
    val tiny = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    try {
        val baos = ByteArrayOutputStream(512)
        check(tiny.compress(Bitmap.CompressFormat.JPEG, 80, baos)) {
            "Could not build minimal EXIF JPEG template"
        }
        baos.toByteArray()
    } finally {
        if (!tiny.isRecycled) tiny.recycle()
    }
}

private val EXIF_HEADER_MAGIC = byteArrayOf(
    'E'.code.toByte(),
    'x'.code.toByte(),
    'i'.code.toByte(),
    'f'.code.toByte(),
    0,
    0,
)

/**
 * Serialize [source] + Spektrafilm EXIF overrides into a complete JPEG `APP1 (0xFF 0xE1)`
 * segment (`FF E1 <len_hi> <len_lo> Exif\0\0 <TIFF payload>`) using AndroidX [ExifInterface]
 * on a ~600-byte 1x1 JPEG template. Returns null if serialization fails so callers can fall
 * back to [writeExifToPath].
 */
internal fun buildExifApp1Segment(
    cacheDir: File,
    source: SourceExif,
    outW: Int,
    outH: Int,
    outputColorSpace: OutputExifColorSpace,
): ByteArray? {
    val tiny = runCatching {
        File.createTempFile("vora-exif-seg-", ".jpg", cacheDir)
    }.getOrNull() ?: return null
    return try {
        tiny.writeBytes(MINIMAL_EXIF_TEMPLATE_JPEG)
        applySourceExif(ExifInterface(tiny.absolutePath), source, outW, outH, outputColorSpace)
        extractExifApp1Segment(tiny.readBytes())
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { tiny.delete() }
    }
}

/** Extract the first `APP1 (Exif\0\0)` JPEG marker segment (including `FF E1 <len>`) from [jpeg]. */
internal fun extractExifApp1Segment(jpeg: ByteArray): ByteArray? {
    if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
    var pos = 2
    while (pos + 4 <= jpeg.size) {
        if (jpeg[pos] != 0xFF.toByte()) return null
        // Skip fill 0xFF bytes per JPEG spec.
        while (pos < jpeg.size && jpeg[pos] == 0xFF.toByte()) pos++
        if (pos >= jpeg.size) return null
        val marker = jpeg[pos].toInt() and 0xFF
        pos++
        // SOS (0xDA) or EOI (0xD9): metadata segments end here.
        if (marker == 0xDA || marker == 0xD9) return null
        // Standalone markers without length field (TEM / RST0..RST7).
        if (marker == 0x01 || marker in 0xD0..0xD7) continue
        if (pos + 2 > jpeg.size) return null
        val segLen = ((jpeg[pos].toInt() and 0xFF) shl 8) or (jpeg[pos + 1].toInt() and 0xFF)
        if (segLen < 2 || pos + segLen > jpeg.size) return null
        if (marker == 0xE1 && segLen >= 8 && matchesExifMagic(jpeg, pos + 2)) {
            val totalLen = 2 + segLen
            val out = ByteArray(totalLen)
            out[0] = 0xFF.toByte()
            out[1] = 0xE1.toByte()
            System.arraycopy(jpeg, pos, out, 2, segLen)
            return out
        }
        pos += segLen
    }
    return null
}

private fun matchesExifMagic(bytes: ByteArray, offset: Int): Boolean {
    if (offset + EXIF_HEADER_MAGIC.size > bytes.size) return false
    for (i in EXIF_HEADER_MAGIC.indices) {
        if (bytes[offset + i] != EXIF_HEADER_MAGIC[i]) return false
    }
    return true
}

/**
 * Streaming [OutputStream] filter that injects a pre-built `APP1 (Exif\0\0)` segment right
 * after `SOI (FF D8)` (and after `APP0 JFIF (FF E0)` if present) while compressing a JPEG
 * via [Bitmap.compress], preserving `APP2` ICC color profiles and every compressed scan byte
 * untouched with zero full-file rewrite and zero full-JPEG heap buffering.
 */
internal class ExifInjectingJpegOutputStream(
    private val delegate: OutputStream,
    private val exifApp1Segment: ByteArray,
) : OutputStream() {

    private enum class State {
        READING_SOI,
        SCANNING_MARKER,
        PASS_APP0_LEN,
        PASS_APP0_BODY,
        READ_APP1_LEN,
        CHECK_APP1_HEADER,
        SKIP_OLD_EXIF_BODY,
        PASSTHROUGH,
    }

    private var state = State.READING_SOI
    private val headerBuf = ByteArray(10)
    private var headerLen = 0
    private var remaining = 0
    private var exifInjected = false

    override fun write(b: Int) {
        if (state == State.PASSTHROUGH) {
            delegate.write(b)
            return
        }
        processByte(b.toByte())
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        if (state == State.PASSTHROUGH) {
            delegate.write(b, off, len)
            return
        }
        var i = off
        val end = off + len
        while (i < end && state != State.PASSTHROUGH) {
            processByte(b[i++])
        }
        if (i < end) {
            delegate.write(b, i, end - i)
        }
    }

    private fun processByte(byte: Byte) {
        when (state) {
            State.READING_SOI -> {
                headerBuf[headerLen++] = byte
                if (headerLen == 2) {
                    if (headerBuf[0] == 0xFF.toByte() && headerBuf[1] == 0xD8.toByte()) {
                        delegate.write(headerBuf, 0, 2)
                        headerLen = 0
                        state = State.SCANNING_MARKER
                    } else {
                        delegate.write(headerBuf, 0, 2)
                        headerLen = 0
                        state = State.PASSTHROUGH
                    }
                }
            }
            State.SCANNING_MARKER -> {
                headerBuf[headerLen++] = byte
                if (headerLen == 2) {
                    val m0 = headerBuf[0].toInt() and 0xFF
                    val m1 = headerBuf[1].toInt() and 0xFF
                    if (m0 != 0xFF) {
                        emitExifOnce()
                        delegate.write(headerBuf, 0, 2)
                        headerLen = 0
                        state = State.PASSTHROUGH
                    } else if (m1 == 0xE0) {
                        // APP0 JFIF must stay immediately after SOI; pass it through then inject EXIF.
                        delegate.write(headerBuf, 0, 2)
                        headerLen = 0
                        state = State.PASS_APP0_LEN
                    } else if (m1 == 0xE1) {
                        // Existing APP1: inspect first 6 payload bytes to replace Exif or keep XMP.
                        state = State.READ_APP1_LEN
                    } else {
                        // APP2 ICC_PROFILE, DQT, SOF, etc.: inject EXIF right before it.
                        emitExifOnce()
                        delegate.write(headerBuf, 0, 2)
                        headerLen = 0
                        state = State.PASSTHROUGH
                    }
                }
            }
            State.PASS_APP0_LEN -> {
                headerBuf[headerLen++] = byte
                if (headerLen == 2) {
                    delegate.write(headerBuf, 0, 2)
                    val segLen = ((headerBuf[0].toInt() and 0xFF) shl 8) or (headerBuf[1].toInt() and 0xFF)
                    headerLen = 0
                    remaining = (segLen - 2).coerceAtLeast(0)
                    state = if (remaining > 0) State.PASS_APP0_BODY else State.SCANNING_MARKER
                }
            }
            State.PASS_APP0_BODY -> {
                delegate.write(byte.toInt() and 0xFF)
                remaining--
                if (remaining == 0) {
                    state = State.SCANNING_MARKER
                }
            }
            State.READ_APP1_LEN -> {
                headerBuf[headerLen++] = byte
                if (headerLen == 4) {
                    val segLen = ((headerBuf[2].toInt() and 0xFF) shl 8) or (headerBuf[3].toInt() and 0xFF)
                    remaining = (segLen - 2).coerceAtLeast(0)
                    if (remaining < EXIF_HEADER_MAGIC.size) {
                        // Too short to be Exif\0\0 -> inject our EXIF first, then pass this APP1.
                        emitExifOnce()
                        delegate.write(headerBuf, 0, 4)
                        headerLen = 0
                        state = State.PASSTHROUGH
                    } else {
                        state = State.CHECK_APP1_HEADER
                    }
                }
            }
            State.CHECK_APP1_HEADER -> {
                headerBuf[headerLen++] = byte
                remaining--
                if (headerLen == 4 + EXIF_HEADER_MAGIC.size) {
                    if (matchesExifMagic(headerBuf, 4)) {
                        // Replace existing Exif APP1 with ours and discard old Exif body.
                        emitExifOnce()
                        headerLen = 0
                        state = if (remaining > 0) State.SKIP_OLD_EXIF_BODY else State.PASSTHROUGH
                    } else {
                        // Non-Exif APP1 (e.g. XMP): emit our EXIF before it, then keep it intact.
                        emitExifOnce()
                        delegate.write(headerBuf, 0, headerLen)
                        headerLen = 0
                        state = State.PASSTHROUGH
                    }
                }
            }
            State.SKIP_OLD_EXIF_BODY -> {
                remaining--
                if (remaining == 0) {
                    state = State.PASSTHROUGH
                }
            }
            State.PASSTHROUGH -> delegate.write(byte.toInt() and 0xFF)
        }
    }

    private fun emitExifOnce() {
        if (!exifInjected) {
            delegate.write(exifApp1Segment)
            exifInjected = true
        }
    }

    override fun flush() {
        if (headerLen > 0 && state != State.PASSTHROUGH) {
            if (!exifInjected && state != State.READING_SOI) {
                emitExifOnce()
            }
            delegate.write(headerBuf, 0, headerLen)
            headerLen = 0
            state = State.PASSTHROUGH
        }
        delegate.flush()
    }

    override fun close() {
        flush()
        delegate.close()
    }
}
