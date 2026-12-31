/*
 * Spektrafilm for Android — DNG OpcodeList2 GainMap (Lens Shading Correction) & BaselineExposure applier. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * LibRaw decodes DNGs into scene-linear ProPhoto RGB without executing DNG OpcodeList2 GainMap
 * opcodes (OpcodeID == 9), leaving large-sensor mobile RAWs (e.g. vivo V2324A 23mm main camera)
 * with 2+ EV of physical corner light falloff and subtle corner chromatic shading.
 *
 * This module parses the DNG TIFF header directly via bounded random reads (never loading the
 * full RAW file into the JVM heap), decodes OpcodeList2 (0xC741, with OpcodeList3 0xC742 fallback)
 * strictly in Big-Endian per the Adobe DNG 1.3+ specification, aligns the GainMap coordinates with
 * ActiveArea / DefaultCrop / EXIF Orientation (1..8), and applies the correction in-place on the
 * linear ProPhoto RGB float buffer BEFORE AutoNormalizer metering:
 *   - When significant per-channel corner chromatic shading exists (>= 1.5% R/G or B/G delta) and
 *     camera color matrices are available, applies the exact linear-space equivalent matrix
 *     M_cam2pro · diag(gR, gG, gB) · M_pro2cam with highlight chroma-desaturation protection.
 *   - Otherwise applies a fast scalar luminance gain.
 *   - Optionally fuses positive DNG BaselineExposure (> 0 EV) into the same in-place pass.
 */
package com.spectrafilm.app

import android.content.Context
import android.net.Uri
import com.spectrafilm.engine.LinearImage
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

internal data class DngGainMapPlane(
    val top: Int,
    val left: Int,
    val bottom: Int,
    val right: Int,
    val plane: Int,
    val planes: Int,
    val rowPitch: Int,
    val colPitch: Int,
    val mapPointsV: Int,
    val mapPointsH: Int,
    val mapSpacingV: Double,
    val mapSpacingH: Double,
    val mapOriginV: Double,
    val mapOriginH: Double,
    val mapPlanes: Int,
    val gains: FloatArray,
) {
    /** Bilinearly sample [channelOffset] (0 until mapPlanes) at sensor-relative (sensorX, sensorY). */
    fun sample(sensorX: Float, sensorY: Float, channelOffset: Int = 0): Float {
        val spanH = (right - left).toFloat()
        val spanV = (bottom - top).toFloat()
        if (spanH <= 0f || spanV <= 0f) return 1f
        val relH = (sensorX - left) / spanH
        val relV = (sensorY - top) / spanV
        val gx = if (mapPointsH <= 1 || mapSpacingH <= 0.0) {
            0f
        } else {
            (((relH.toDouble() - mapOriginH) / mapSpacingH).toFloat()).coerceIn(0f, (mapPointsH - 1).toFloat())
        }
        val gy = if (mapPointsV <= 1 || mapSpacingV <= 0.0) {
            0f
        } else {
            (((relV.toDouble() - mapOriginV) / mapSpacingV).toFloat()).coerceIn(0f, (mapPointsV - 1).toFloat())
        }
        val x0 = floor(gx).toInt().coerceIn(0, mapPointsH - 1)
        val y0 = floor(gy).toInt().coerceIn(0, mapPointsV - 1)
        val x1 = (x0 + 1).coerceAtMost(mapPointsH - 1)
        val y1 = (y0 + 1).coerceAtMost(mapPointsV - 1)
        val fx = gx - x0
        val fy = gy - y0
        val ch = channelOffset.coerceIn(0, mapPlanes - 1)
        val stride = mapPlanes
        val rowStride = mapPointsH * stride
        val g00 = gains[y0 * rowStride + x0 * stride + ch]
        val g10 = gains[y0 * rowStride + x1 * stride + ch]
        val g01 = gains[y1 * rowStride + x0 * stride + ch]
        val g11 = gains[y1 * rowStride + x1 * stride + ch]
        val topVal = g00 + (g10 - g00) * fx
        val botVal = g01 + (g11 - g01) * fx
        return topVal + (botVal - topVal) * fy
    }
}

internal data class ParsedDngGainMap(
    val redPlane: DngGainMapPlane,
    val greenPlane: DngGainMapPlane,
    val bluePlane: DngGainMapPlane,
    val redChannelOffset: Int = 0,
    val greenChannelOffset: Int = 0,
    val blueChannelOffset: Int = 0,
    val maxChromaRatioDelta: Float,
)

internal data class DngOpticalMetadata(
    val gainMap: ParsedDngGainMap?,
    val orientation: Int,
    val rawWidth: Int,
    val rawHeight: Int,
    val activeTop: Int,
    val activeLeft: Int,
    val activeBottom: Int,
    val activeRight: Int,
    val cropLeft: Double,
    val cropTop: Double,
    val cropWidth: Double,
    val cropHeight: Double,
    val hasValidAsShotNeutral: Boolean,
    val asShotNeutral: FloatArray?,
    val camToProPhoto: FloatArray?,
    val proPhotoToCam: FloatArray?,
    val transform: DngColorTransform.Transform? = null,
    val isDng: Boolean = false,
)

internal data class DngLinearCorrectionStats(
    val appliedGainMap: Boolean = false,
    val usedChromaticMatrix: Boolean = false,
    val appliedBaselineExposureEv: Float = 0f,
    val elapsedMs: Long = 0L,
)

internal object DngGainMapApplier {

    // TIFF/DNG Tag IDs
    private const val TAG_IMAGE_WIDTH = 0x0100
    private const val TAG_IMAGE_LENGTH = 0x0101
    private const val TAG_ORIENTATION = 0x0112
    private const val TAG_SUB_IFDS = 0x014A
    private const val TAG_CFA_PATTERN = 0x828E
    private const val TAG_DEFAULT_CROP_ORIGIN = 0xC61F
    private const val TAG_DEFAULT_CROP_SIZE = 0xC620
    private const val TAG_COLOR_MATRIX_1 = 0xC621
    private const val TAG_COLOR_MATRIX_2 = 0xC622
    private const val TAG_AS_SHOT_NEUTRAL = 0xC628
    private const val TAG_CALIBRATION_ILLUMINANT_1 = 0xC65A
    private const val TAG_CALIBRATION_ILLUMINANT_2 = 0xC65B
    private const val TAG_ACTIVE_AREA = 0xC68D
    private const val TAG_FORWARD_MATRIX_1 = 0xC714
    private const val TAG_FORWARD_MATRIX_2 = 0xC715
    private const val TAG_OPCODE_LIST_2 = 0xC741
    private const val TAG_OPCODE_LIST_3 = 0xC742

    private const val OPCODE_ID_GAIN_MAP = 9
    private const val MAX_OPCODES = 64
    private const val MAX_OPCODE_LIST_BYTES = 4 * 1024 * 1024
    private const val MAX_IFDS = 32
    private const val MIN_GAIN = 0.25f
    private const val MAX_GAIN = 8.0f
    private const val CHROMA_MATRIX_THRESHOLD = 0.015f
    private const val MAX_BASELINE_EXPOSURE_EV = 4.0f
    private const val HIGHLIGHT_PROTECT_START = 0.75f
    private const val HIGHLIGHT_PROTECT_END = 0.95f

    // CIE XYZ (D50) -> linear ProPhoto RGB (ROMM RGB D50), row-major 3x3
    private val XYZ_D50_TO_PROPHOTO = floatArrayOf(
        1.3459433f, -0.2556075f, -0.0511118f,
        -0.5445989f, 1.5081673f, 0.0205351f,
        0.0000000f, 0.0000000f, 1.2118128f,
    )

    // Bradford chromatic adaptation D65 -> D50 (for ColorMatrix fallback when ForwardMatrix is absent)
    private val BRADFORD_D65_TO_D50 = floatArrayOf(
        1.0478112f, 0.0228866f, -0.0501270f,
        0.0295424f, 0.9904844f, -0.0170491f,
        -0.0092345f, 0.0150436f, 0.7521316f,
    )

    // -------------------------------------------------------------------------
    // Public parsing API
    // -------------------------------------------------------------------------

    fun parseMetadata(ctx: Context, uri: Uri): DngOpticalMetadata? = runCatching {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            FileInputStream(pfd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val size = ch.size()
                if (size < 16L) return@runCatching null
                parseFromReader(ChannelReader(ch, size))
            }
        }
    }.getOrNull()

    fun parseMetadata(file: File): DngOpticalMetadata? = runCatching {
        if (!file.isFile || file.length() < 16L) return@runCatching null
        RandomAccessFile(file, "r").use { raf ->
            parseFromReader(ChannelReader(raf.channel, raf.length()))
        }
    }.getOrNull()

    fun parseMetadata(bytes: ByteArray): DngOpticalMetadata? = runCatching {
        if (bytes.size < 16) return@runCatching null
        parseFromReader(ByteArrayReader(bytes))
    }.getOrNull()

    // -------------------------------------------------------------------------
    // In-place application on linear ProPhoto RGB LinearImage
    // -------------------------------------------------------------------------

    /**
     * Applies DNG GainMap (LSC) and/or positive [baselineExposureEv] (> 0) in-place on [image]
     * (scene-linear ProPhoto RGB). Safe no-op when neither correction is needed.
     *
     * Must be invoked AFTER LibRaw decode (which already applied DefaultCrop + EXIF Orientation)
     * and BEFORE digital zoom crop, manual user rotation, creative WB, and AutoNormalizer metering.
     */
    fun applyInPlace(
        image: LinearImage,
        metadata: DngOpticalMetadata?,
        baselineExposureEv: Float? = null,
        correctAsShot: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): DngLinearCorrectionStats {
        val delta = if (correctAsShot) metadata?.transform?.delta else null
        val gainMap = metadata?.gainMap
        val effectiveBaselineEv = baselineExposureEv
            ?.takeIf { it.isFinite() && it > 0.001f }
            ?.coerceAtMost(MAX_BASELINE_EXPOSURE_EV)
            ?: 0f
        if (gainMap == null && delta == null && effectiveBaselineEv == 0f) {
            return DngLinearCorrectionStats()
        }
        val t0 = System.nanoTime()
        val baselineScale = if (effectiveBaselineEv > 0f) {
            2.0.pow(effectiveBaselineEv.toDouble()).toFloat()
        } else {
            1f
        }
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) return DngLinearCorrectionStats()

        // Fast path: only BaselineExposure, no GainMap.
        if (gainMap == null && delta == null) {
            image.acquireDataLease().use { lease ->
                applyScalarScaleInPlace(lease.data, w, h, baselineScale, isCancelled)
            }
            return DngLinearCorrectionStats(
                appliedGainMap = false,
                usedChromaticMatrix = false,
                appliedBaselineExposureEv = effectiveBaselineEv,
                elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
            )
        }

        val meta = requireNotNull(metadata)
        val useMatrix = gainMap != null && gainMap.maxChromaRatioDelta >= CHROMA_MATRIX_THRESHOLD &&
            meta.camToProPhoto != null &&
            meta.proPhotoToCam != null
        val effectiveOrientation = resolveEffectiveOrientation(meta, w, h)

        image.acquireDataLease().use { lease ->
            applyGainMapBufferInPlace(
                buffer = lease.data,
                width = w,
                height = h,
                meta = meta,
                gainMap = gainMap,
                orientation = effectiveOrientation,
                baselineScale = baselineScale,
                useMatrix = useMatrix,
                delta = delta,
                isCancelled = isCancelled,
            )
        }

        return DngLinearCorrectionStats(
            appliedGainMap = gainMap != null,
            usedChromaticMatrix = useMatrix,
            appliedBaselineExposureEv = effectiveBaselineEv,
            elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
        )
    }

    /**
     * Maps normalized upright image coordinate (uImg, vImg) in [0, 1]^2 back into unrotated
     * sensor coordinates (uSensor, vSensor) in [0, 1]^2 by inverting EXIF [orientation] (1..8).
     */
    internal fun inverseExifOrientationUv(
        uImg: Float,
        vImg: Float,
        orientation: Int,
        out: FloatArray,
    ) {
        when (orientation) {
            2 -> { // Flip Horizontal
                out[0] = 1f - uImg
                out[1] = vImg
            }
            3 -> { // Rotate 180
                out[0] = 1f - uImg
                out[1] = 1f - vImg
            }
            4 -> { // Flip Vertical
                out[0] = uImg
                out[1] = 1f - vImg
            }
            5 -> { // Transpose
                out[0] = vImg
                out[1] = uImg
            }
            6 -> { // Rotate 90 CW (portrait from landscape sensor)
                out[0] = vImg
                out[1] = 1f - uImg
            }
            7 -> { // Transverse
                out[0] = 1f - vImg
                out[1] = 1f - uImg
            }
            8 -> { // Rotate 270 CW / 90 CCW
                out[0] = 1f - vImg
                out[1] = uImg
            }
            else -> { // 1 = Normal
                out[0] = uImg
                out[1] = vImg
            }
        }
    }

    /**
     * Guards against double/wrong 90° transpose if a decoded image did not swap axes despite
     * EXIF Orientation 5..8 (e.g. a non-rotated fallback).
     */
    private fun resolveEffectiveOrientation(meta: DngOpticalMetadata, imgW: Int, imgH: Int): Int {
        val orient = meta.orientation
        if (orient !in 5..8) return orient
        val sensorW = meta.cropWidth.takeIf { it > 0.0 } ?: meta.rawWidth.toDouble()
        val sensorH = meta.cropHeight.takeIf { it > 0.0 } ?: meta.rawHeight.toDouble()
        if (sensorW <= 0.0 || sensorH <= 0.0 || abs(sensorW - sensorH) < 1.0) return orient
        val sensorLandscape = sensorW > sensorH
        val imgLandscape = imgW > imgH
        // If orientation swaps axes (5..8), a landscape sensor MUST produce a portrait image.
        return if (sensorLandscape != imgLandscape) orient else 1
    }

    private fun applyScalarScaleInPlace(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        scale: Float,
        isCancelled: () -> Boolean,
    ) {
        val totalPixels = width * height
        val workers = workerCountFor(totalPixels)
        runRowsInParallel(height, workers, isCancelled) { yStart, yEnd ->
            val fb = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowLen = width * 3
            val rowBuf = FloatArray(rowLen)
            for (y in yStart until yEnd) {
                if ((y and 63) == 0 && isCancelled()) throw CancellationException("BaselineExposure cancelled")
                val rowOff = y * rowLen
                fb.position(rowOff)
                fb.get(rowBuf, 0, rowLen)
                var i = 0
                while (i < rowLen) {
                    rowBuf[i] *= scale
                    rowBuf[i + 1] *= scale
                    rowBuf[i + 2] *= scale
                    i += 3
                }
                fb.position(rowOff)
                fb.put(rowBuf, 0, rowLen)
            }
        }
    }

    private fun applyGainMapBufferInPlace(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        meta: DngOpticalMetadata,
        gainMap: ParsedDngGainMap?,
        delta: FloatArray?,
        orientation: Int,
        baselineScale: Float,
        useMatrix: Boolean,
        isCancelled: () -> Boolean,
    ) {
        val cropLeft = meta.cropLeft.toFloat()
        val cropTop = meta.cropTop.toFloat()
        val cropW = meta.cropWidth.toFloat().coerceAtLeast(1f)
        val cropH = meta.cropHeight.toFloat().coerceAtLeast(1f)
        val invW = 1f / width.toFloat()
        val invH = 1f / height.toFloat()

        val fwd = meta.camToProPhoto
        val inv = meta.proPhotoToCam
        val fwd00 = fwd?.get(0) ?: 1f; val fwd02 = fwd?.get(2) ?: 0f
        val fwd10 = fwd?.get(3) ?: 0f; val fwd12 = fwd?.get(5) ?: 0f
        val fwd20 = fwd?.get(6) ?: 0f; val fwd22 = fwd?.get(8) ?: 1f
        val inv00 = inv?.get(0) ?: 1f; val inv01 = inv?.get(1) ?: 0f; val inv02 = inv?.get(2) ?: 0f
        val inv20 = inv?.get(6) ?: 0f; val inv21 = inv?.get(7) ?: 0f; val inv22 = inv?.get(8) ?: 1f

        val rPlane = gainMap?.redPlane
        val gPlane = gainMap?.greenPlane
        val bPlane = gainMap?.bluePlane
        val rCh = gainMap?.redChannelOffset ?: 0
        val gCh = gainMap?.greenChannelOffset ?: 0
        val bCh = gainMap?.blueChannelOffset ?: 0

        val workers = workerCountFor(width * height)
        runRowsInParallel(height, workers, isCancelled) { yStart, yEnd ->
            val fb = buffer.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowLen = width * 3
            val rowBuf = FloatArray(rowLen)
            val uv = FloatArray(2)
            for (y in yStart until yEnd) {
                if ((y and 31) == 0 && isCancelled()) throw CancellationException("GainMap cancelled")
                val vImg = (y + 0.5f) * invH
                val rowOff = y * rowLen
                fb.position(rowOff)
                fb.get(rowBuf, 0, rowLen)
                var x = 0
                var idx = 0
                while (x < width) {
                    val uImg = (x + 0.5f) * invW
                    inverseExifOrientationUv(uImg, vImg, orientation, uv)
                    val sx = cropLeft + uv[0] * cropW
                    val sy = cropTop + uv[1] * cropH

                    var r = rowBuf[idx]
                    var g = rowBuf[idx + 1]
                    var b = rowBuf[idx + 2]
                    if (delta != null) {
                        // Correct in the same pass as LSC, before mapping back to sensor primaries.
                        val blend = ((.95f - max(r, max(g, b))) / .20f).coerceIn(0f, 1f)
                        val dr = r - g
                        val db = b - g
                        r += blend * ((delta[0] - 1f) * dr + delta[2] * db)
                        g += blend * (delta[3] * dr + delta[5] * db)
                        b += blend * (delta[6] * dr + (delta[8] - 1f) * db)
                    }

                    if (gPlane == null || rPlane == null || bPlane == null) {
                        rowBuf[idx] = r * baselineScale
                        rowBuf[idx + 1] = g * baselineScale
                        rowBuf[idx + 2] = b * baselineScale
                    } else if (useMatrix) {
                        val gG = gPlane.sample(sx, sy, gCh)
                        val gR = rPlane.sample(sx, sy, rCh)
                        val gB = bPlane.sample(sx, sy, bCh)
                        val totalG = gG * baselineScale

                        val peak = max(r, max(g, b))
                        val chromaBlend = if (peak <= HIGHLIGHT_PROTECT_START) {
                            1f
                        } else if (peak >= HIGHLIGHT_PROTECT_END) {
                            0f
                        } else {
                            (HIGHLIGHT_PROTECT_END - peak) / (HIGHLIGHT_PROTECT_END - HIGHLIGHT_PROTECT_START)
                        }

                        if (chromaBlend <= 1e-4f || gG <= 1e-5f) {
                            rowBuf[idx] = r * totalG
                            rowBuf[idx + 1] = g * totalG
                            rowBuf[idx + 2] = b * totalG
                        } else {
                            val dR = (gR / gG - 1f) * chromaBlend
                            val dB = (gB / gG - 1f) * chromaBlend
                            val camR = inv00 * r + inv01 * g + inv02 * b
                            val camB = inv20 * r + inv21 * g + inv22 * b
                            val sR = dR * camR
                            val sB = dB * camB
                            rowBuf[idx] = totalG * (r + fwd00 * sR + fwd02 * sB)
                            rowBuf[idx + 1] = totalG * (g + fwd10 * sR + fwd12 * sB)
                            rowBuf[idx + 2] = totalG * (b + fwd20 * sR + fwd22 * sB)
                        }
                    } else {
                        val gG = gPlane.sample(sx, sy, gCh)
                        val gain = if (rPlane === gPlane && bPlane === gPlane && rCh == gCh && bCh == gCh) {
                            gG * baselineScale
                        } else {
                            val gR = rPlane.sample(sx, sy, rCh)
                            val gB = bPlane.sample(sx, sy, bCh)
                            (0.25f * gR + 0.50f * gG + 0.25f * gB) * baselineScale
                        }
                        rowBuf[idx] = r * gain
                        rowBuf[idx + 1] = g * gain
                        rowBuf[idx + 2] = b * gain
                    }
                    x++
                    idx += 3
                }
                fb.position(rowOff)
                fb.put(rowBuf, 0, rowLen)
            }
        }
    }

    internal fun workerCountFor(pixelCount: Int): Int {
        if (pixelCount < 262_144) return 1
        return Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    }

    internal fun runRowsInParallel(
        height: Int,
        workers: Int,
        isCancelled: () -> Boolean,
        task: (yStart: Int, yEnd: Int) -> Unit,
    ) {
        if (workers <= 1 || height < 64) {
            task(0, height)
            return
        }
        val latch = CountDownLatch(workers)
        val failure = AtomicReference<Throwable?>(null)
        val chunk = (height + workers - 1) / workers
        for (w in 0 until workers) {
            val yStart = w * chunk
            val yEnd = min(height, yStart + chunk)
            if (yStart >= yEnd) {
                latch.countDown()
                continue
            }
            if (w == workers - 1) {
                try {
                    if (failure.get() == null && !isCancelled()) task(yStart, yEnd)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            } else {
                Thread({
                    try {
                        if (failure.get() == null && !isCancelled()) task(yStart, yEnd)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }, "dng-gainmap-$w").start()
            }
        }
        latch.await()
        failure.get()?.let { throw it }
        if (isCancelled()) throw CancellationException("RAW processing cancelled")
    }

    // -------------------------------------------------------------------------
    // TIFF / DNG Random-Access Reader & Parser
    // -------------------------------------------------------------------------

    private interface RandomReader {
        val length: Long
        fun readBytes(offset: Long, count: Int): ByteArray?
    }

    private class ChannelReader(private val ch: FileChannel, override val length: Long) : RandomReader {
        override fun readBytes(offset: Long, count: Int): ByteArray? {
            if (offset < 0L || count < 0 || offset + count > length) return null
            val out = ByteArray(count)
            val buf = ByteBuffer.wrap(out)
            var pos = offset
            while (buf.hasRemaining()) {
                val n = ch.read(buf, pos)
                if (n <= 0) return null
                pos += n
            }
            return out
        }
    }

    private class ByteArrayReader(private val data: ByteArray) : RandomReader {
        override val length: Long = data.size.toLong()
        override fun readBytes(offset: Long, count: Int): ByteArray? {
            if (offset < 0L || count < 0 || offset + count > data.size) return null
            return data.copyOfRange(offset.toInt(), offset.toInt() + count)
        }
    }

    private data class TiffEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val rawValueOrOffset: ByteArray,
        val valueOffset: Long,
        val byteSize: Long,
    )

    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 0
    }

    private fun parseFromReader(reader: RandomReader): DngOpticalMetadata? {
        val header = reader.readBytes(0L, 8) ?: return null
        val order = when {
            header[0] == 'I'.code.toByte() && header[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            header[0] == 'M'.code.toByte() && header[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val hb = ByteBuffer.wrap(header).order(order)
        val magic = hb.getShort(2).toInt() and 0xFFFF
        if (magic != 42) return null
        val ifd0Offset = hb.getInt(4).toLong() and 0xFFFF_FFFFL

        val visited = HashSet<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(ifd0Offset)

        val collected = HashMap<Int, TiffEntry>()
        var bestRawArea = -1L

        while (queue.isNotEmpty() && visited.size < MAX_IFDS) {
            val ifdOff = queue.removeFirst()
            if (ifdOff <= 0L || ifdOff >= reader.length || !visited.add(ifdOff)) continue
            val countBytes = reader.readBytes(ifdOff, 2) ?: continue
            val entryCount = ByteBuffer.wrap(countBytes).order(order).short.toInt() and 0xFFFF
            if (entryCount <= 0 || entryCount > 512) continue
            val dirBytes = reader.readBytes(ifdOff + 2L, entryCount * 12 + 4) ?: continue
            val db = ByteBuffer.wrap(dirBytes).order(order)

            val ifdEntries = HashMap<Int, TiffEntry>(entryCount)
            for (i in 0 until entryCount) {
                val base = i * 12
                val tag = db.getShort(base).toInt() and 0xFFFF
                val type = db.getShort(base + 2).toInt() and 0xFFFF
                val count = db.getInt(base + 4)
                val ts = typeSize(type)
                if (count < 0 || ts == 0) continue
                val byteSize = count.toLong() * ts.toLong()
                val raw4 = dirBytes.copyOfRange(base + 8, base + 12)
                val valOff = db.getInt(base + 8).toLong() and 0xFFFF_FFFFL
                ifdEntries[tag] = TiffEntry(tag, type, count, raw4, valOff, byteSize)
            }
            val nextIfd = db.getInt(entryCount * 12).toLong() and 0xFFFF_FFFFL
            if (nextIfd > 0L) queue.add(nextIfd)

            ifdEntries[TAG_SUB_IFDS]?.let { subEntry ->
                readUIntArray(reader, subEntry, order)?.forEach { subOff ->
                    if (subOff > 0L) queue.add(subOff)
                }
            }

            val ifdW = ifdEntries[TAG_IMAGE_WIDTH]?.let { readUIntArray(reader, it, order)?.firstOrNull() } ?: 0L
            val ifdH = ifdEntries[TAG_IMAGE_LENGTH]?.let { readUIntArray(reader, it, order)?.firstOrNull() } ?: 0L
            val area = ifdW * ifdH
            val isPrimaryRawIfd = ifdEntries.containsKey(TAG_OPCODE_LIST_2) ||
                ifdEntries.containsKey(TAG_CFA_PATTERN) ||
                ifdEntries.containsKey(TAG_ACTIVE_AREA) ||
                area > bestRawArea
            if (isPrimaryRawIfd && area > bestRawArea) bestRawArea = area

            for ((tag, entry) in ifdEntries) {
                if (!collected.containsKey(tag) ||
                    (isPrimaryRawIfd && tag in intArrayOf(
                        TAG_IMAGE_WIDTH,
                        TAG_IMAGE_LENGTH,
                        TAG_CFA_PATTERN,
                        TAG_ACTIVE_AREA,
                        TAG_DEFAULT_CROP_ORIGIN,
                        TAG_DEFAULT_CROP_SIZE,
                        TAG_OPCODE_LIST_2,
                        TAG_OPCODE_LIST_3,
                    ))
                ) {
                    collected[tag] = entry
                }
            }
        }

        val rawW = collected[TAG_IMAGE_WIDTH]?.let { readUIntArray(reader, it, order)?.firstOrNull()?.toInt() } ?: 0
        val rawH = collected[TAG_IMAGE_LENGTH]?.let { readUIntArray(reader, it, order)?.firstOrNull()?.toInt() } ?: 0
        val orientation = collected[TAG_ORIENTATION]
            ?.let { readUIntArray(reader, it, order)?.firstOrNull()?.toInt() }
            ?.takeIf { it in 1..8 }
            ?: 1

        val activeArea = collected[TAG_ACTIVE_AREA]?.let { readUIntArray(reader, it, order) }
        val activeTop = activeArea?.getOrNull(0)?.toInt() ?: 0
        val activeLeft = activeArea?.getOrNull(1)?.toInt() ?: 0
        val activeBottom = activeArea?.getOrNull(2)?.toInt()?.takeIf { it > activeTop } ?: rawH
        val activeRight = activeArea?.getOrNull(3)?.toInt()?.takeIf { it > activeLeft } ?: rawW
        val activeW = (activeRight - activeLeft).coerceAtLeast(1)
        val activeH = (activeBottom - activeTop).coerceAtLeast(1)

        val cropOrigin = collected[TAG_DEFAULT_CROP_ORIGIN]?.let { readNumberArray(reader, it, order) }
        val cropSize = collected[TAG_DEFAULT_CROP_SIZE]?.let { readNumberArray(reader, it, order) }
        val cropLeft = cropOrigin?.getOrNull(0)?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val cropTop = cropOrigin?.getOrNull(1)?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val cropW = cropSize?.getOrNull(0)?.takeIf { it.isFinite() && it > 0.0 } ?: activeW.toDouble()
        val cropH = cropSize?.getOrNull(1)?.takeIf { it.isFinite() && it > 0.0 } ?: activeH.toDouble()

        val cfaPattern = collected[TAG_CFA_PATTERN]?.let { readEntryBytes(reader, it) }
            ?.takeIf { it.size >= 4 }
            ?.let { intArrayOf(it[0].toInt() and 0xFF, it[1].toInt() and 0xFF, it[2].toInt() and 0xFF, it[3].toInt() and 0xFF) }

        val asShotNeutral = collected[TAG_AS_SHOT_NEUTRAL]?.let { readNumberArray(reader, it, order) }
            ?.takeIf { it.size >= 3 }
            ?.let { arr -> floatArrayOf(arr[0].toFloat(), arr[1].toFloat(), arr[2].toFloat()) }
        val hasValidAsShotNeutral = asShotNeutral != null &&
            asShotNeutral.all { it.isFinite() && it > 1e-5f && it < 1e4f }

        val fm1 = collected[TAG_FORWARD_MATRIX_1]?.let { readMatrix3x3(reader, it, order) }
        val fm2 = collected[TAG_FORWARD_MATRIX_2]?.let { readMatrix3x3(reader, it, order) }
        val cm1 = collected[TAG_COLOR_MATRIX_1]?.let { readMatrix3x3(reader, it, order) }
        val cm2 = collected[TAG_COLOR_MATRIX_2]?.let { readMatrix3x3(reader, it, order) }
        val ill1 = collected[TAG_CALIBRATION_ILLUMINANT_1]?.let { readUIntArray(reader, it, order)?.firstOrNull()?.toInt() } ?: 21
        val ill2 = collected[TAG_CALIBRATION_ILLUMINANT_2]?.let { readUIntArray(reader, it, order)?.firstOrNull()?.toInt() } ?: 17

        val transform = DngColorTransform.build(
            cm1, cm2, fm1, fm2, ill1, ill2, asShotNeutral.takeIf { hasValidAsShotNeutral }, XYZ_D50_TO_PROPHOTO,
            collected[50723]?.let { readMatrix3x3(reader, it, order) },
            collected[50724]?.let { readMatrix3x3(reader, it, order) },
            collected[50727]?.let { readNumberArray(reader, it, order) }
                ?.takeIf { it.size == 3 }?.let { values -> FloatArray(3) { values[it].toFloat() } },
        )
        val (camToPro, proToCam) = transform?.let { it.cameraToPro to invert3x3(it.cameraToPro) }
            ?: buildCamToProPhotoMatrices(
            fm1 = fm1,
            fm2 = fm2,
            cm1 = cm1,
            cm2 = cm2,
            ill1 = ill1,
            ill2 = ill2,
            asShotNeutral = asShotNeutral.takeIf { hasValidAsShotNeutral },
        )

        val opcode2Bytes = collected[TAG_OPCODE_LIST_2]
            ?.takeIf { it.byteSize in 4L..MAX_OPCODE_LIST_BYTES.toLong() }
            ?.let { readEntryBytes(reader, it) }
        val opcode3Bytes = if (opcode2Bytes == null) {
            collected[TAG_OPCODE_LIST_3]
                ?.takeIf { it.byteSize in 4L..MAX_OPCODE_LIST_BYTES.toLong() }
                ?.let { readEntryBytes(reader, it) }
        } else null

        val gainMap = opcode2Bytes?.let { parseOpcodeListGainMap(it, cfaPattern) }
            ?: opcode3Bytes?.let { parseOpcodeListGainMap(it, cfaPattern) }

        return DngOpticalMetadata(
            gainMap = gainMap,
            orientation = orientation,
            rawWidth = rawW,
            rawHeight = rawH,
            activeTop = activeTop,
            activeLeft = activeLeft,
            activeBottom = activeBottom,
            activeRight = activeRight,
            cropLeft = cropLeft,
            cropTop = cropTop,
            cropWidth = cropW,
            cropHeight = cropH,
            hasValidAsShotNeutral = hasValidAsShotNeutral,
            asShotNeutral = asShotNeutral,
            camToProPhoto = camToPro,
            proPhotoToCam = proToCam,
            transform = transform,
            isDng = collected.containsKey(50706),
        )
    }

    /**
     * Parses a DNG OpcodeList byte stream strictly in Big-Endian (per Adobe DNG 1.3+ spec).
     * Processes only OpcodeID == 9 (GainMap) and safely skips all other opcodes.
     */
    internal fun parseOpcodeListGainMap(
        opcodeListBytes: ByteArray,
        cfaPattern: IntArray? = null,
    ): ParsedDngGainMap? {
        if (opcodeListBytes.size < 4) return null
        val buf = ByteBuffer.wrap(opcodeListBytes).order(ByteOrder.BIG_ENDIAN)
        val opcodeCount = buf.getInt(0)
        if (opcodeCount <= 0 || opcodeCount > MAX_OPCODES) return null

        var pos = 4
        val planes = ArrayList<DngGainMapPlane>(4)
        for (i in 0 until opcodeCount) {
            if (pos + 16 > opcodeListBytes.size) break
            val opcodeId = buf.getInt(pos)
            // dngVersion = buf.getInt(pos + 4)
            // flags = buf.getInt(pos + 8)
            val paramSize = buf.getInt(pos + 12)
            pos += 16
            if (paramSize < 0 || pos.toLong() + paramSize.toLong() > opcodeListBytes.size.toLong()) break
            if (opcodeId == OPCODE_ID_GAIN_MAP && paramSize >= 76) {
                parseSingleGainMap(opcodeListBytes, pos, paramSize)?.let { planes.add(it) }
            }
            pos += paramSize
        }
        if (planes.isEmpty()) return null
        return assembleRgbGainMap(planes, cfaPattern)
    }

    private fun parseSingleGainMap(bytes: ByteArray, offset: Int, size: Int): DngGainMapPlane? {
        val buf = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.BIG_ENDIAN)
        val top = buf.getInt(offset)
        val left = buf.getInt(offset + 4)
        val bottom = buf.getInt(offset + 8)
        val right = buf.getInt(offset + 12)
        val plane = buf.getInt(offset + 16)
        val planes = buf.getInt(offset + 20)
        val rowPitch = buf.getInt(offset + 24)
        val colPitch = buf.getInt(offset + 28)
        val mapPointsV = buf.getInt(offset + 32)
        val mapPointsH = buf.getInt(offset + 36)
        val mapSpacingV = buf.getDouble(offset + 40)
        val mapSpacingH = buf.getDouble(offset + 48)
        val mapOriginV = buf.getDouble(offset + 56)
        val mapOriginH = buf.getDouble(offset + 64)
        val mapPlanes = buf.getInt(offset + 72)

        if (bottom <= top || right <= left || rowPitch <= 0 || colPitch <= 0) return null
        if (mapPointsV <= 0 || mapPointsH <= 0 || mapPlanes <= 0 || mapPlanes > 4) return null
        if (!mapSpacingV.isFinite() || !mapSpacingH.isFinite() || !mapOriginV.isFinite() || !mapOriginH.isFinite()) {
            return null
        }
        val floatCountLong = mapPointsV.toLong() * mapPointsH.toLong() * mapPlanes.toLong()
        if (floatCountLong <= 0L || floatCountLong > 262_144L) return null
        val neededBytes = 76L + floatCountLong * 4L
        if (neededBytes > size.toLong()) return null

        val floatCount = floatCountLong.toInt()
        val gains = FloatArray(floatCount)
        var gPos = offset + 76
        for (i in 0 until floatCount) {
            val v = buf.getFloat(gPos)
            if (!v.isFinite() || v <= 0f) return null
            gains[i] = v.coerceIn(MIN_GAIN, MAX_GAIN)
            gPos += 4
        }
        return DngGainMapPlane(
            top = top,
            left = left,
            bottom = bottom,
            right = right,
            plane = plane,
            planes = planes,
            rowPitch = rowPitch,
            colPitch = colPitch,
            mapPointsV = mapPointsV,
            mapPointsH = mapPointsH,
            mapSpacingV = mapSpacingV,
            mapSpacingH = mapSpacingH,
            mapOriginV = mapOriginV,
            mapOriginH = mapOriginH,
            mapPlanes = mapPlanes,
            gains = gains,
        )
    }

    private fun assembleRgbGainMap(
        planes: List<DngGainMapPlane>,
        cfaPattern: IntArray?,
    ): ParsedDngGainMap? {
        // Case 1: Single 3-plane RGB GainMap (e.g. OpcodeList3 / LinearRaw)
        if (planes.size == 1 && planes[0].mapPlanes >= 3) {
            val p = planes[0]
            val delta = computeMaxChromaDeltaMultiPlane(p)
            return ParsedDngGainMap(
                redPlane = p,
                greenPlane = p,
                bluePlane = p,
                redChannelOffset = 0,
                greenChannelOffset = 1,
                blueChannelOffset = 2,
                maxChromaRatioDelta = delta,
            )
        }
        // Case 2: Single scalar GainMap (uniform across channels)
        if (planes.size == 1) {
            val p = planes[0]
            return ParsedDngGainMap(
                redPlane = p,
                greenPlane = p,
                bluePlane = p,
                maxChromaRatioDelta = 0f,
            )
        }
        // Case 3: 3 separate single-plane GainMaps indexed by plane (0=R, 1=G, 2=B)
        if (planes.size == 3 && planes.all { it.rowPitch == 1 && it.colPitch == 1 && it.mapPlanes == 1 }) {
            val byPlane = planes.associateBy { it.plane }
            val r = byPlane[0] ?: planes[0]
            val g = byPlane[1] ?: planes[1]
            val b = byPlane[2] ?: planes[2]
            return ParsedDngGainMap(
                redPlane = r,
                greenPlane = g,
                bluePlane = b,
                maxChromaRatioDelta = computeMaxChromaDeltaSeparate(r, g, b),
            )
        }
        // Case 4: Standard 4-plane Bayer 2x2 GainMap (rowPitch=2, colPitch=2)
        val cfa = cfaPattern ?: intArrayOf(0, 1, 1, 2) // default RGGB
        val reds = ArrayList<DngGainMapPlane>(1)
        val greens = ArrayList<DngGainMapPlane>(2)
        val blues = ArrayList<DngGainMapPlane>(1)
        for (p in planes) {
            val color = cfa[(p.top and 1) * 2 + (p.left and 1)]
            when (color) {
                0 -> reds.add(p)
                1 -> greens.add(p)
                2 -> blues.add(p)
            }
        }
        val rPlane = reds.firstOrNull() ?: planes.first()
        val bPlane = blues.firstOrNull() ?: planes.last()
        val gPlane = when (greens.size) {
            0 -> planes.first()
            1 -> greens[0]
            else -> averageCompatiblePlanes(greens[0], greens[1])
        }
        return ParsedDngGainMap(
            redPlane = rPlane,
            greenPlane = gPlane,
            bluePlane = bPlane,
            maxChromaRatioDelta = computeMaxChromaDeltaSeparate(rPlane, gPlane, bPlane),
        )
    }

    private fun averageCompatiblePlanes(a: DngGainMapPlane, b: DngGainMapPlane): DngGainMapPlane {
        if (a.mapPointsV != b.mapPointsV || a.mapPointsH != b.mapPointsH || a.gains.size != b.gains.size) {
            return a
        }
        val avg = FloatArray(a.gains.size) { i -> 0.5f * (a.gains[i] + b.gains[i]) }
        return a.copy(gains = avg)
    }

    private fun computeMaxChromaDeltaSeparate(
        r: DngGainMapPlane,
        g: DngGainMapPlane,
        b: DngGainMapPlane,
    ): Float {
        if (r.gains.size != g.gains.size || b.gains.size != g.gains.size) return 0f
        var maxDelta = 0f
        for (i in g.gains.indices) {
            val gg = g.gains[i]
            if (gg <= 1e-5f) continue
            val dR = abs(r.gains[i] / gg - 1f)
            val dB = abs(b.gains[i] / gg - 1f)
            if (dR > maxDelta) maxDelta = dR
            if (dB > maxDelta) maxDelta = dB
        }
        return maxDelta
    }

    private fun computeMaxChromaDeltaMultiPlane(p: DngGainMapPlane): Float {
        var maxDelta = 0f
        var i = 0
        while (i + 2 < p.gains.size) {
            val gg = p.gains[i + 1]
            if (gg > 1e-5f) {
                val dR = abs(p.gains[i] / gg - 1f)
                val dB = abs(p.gains[i + 2] / gg - 1f)
                if (dR > maxDelta) maxDelta = dR
                if (dB > maxDelta) maxDelta = dB
            }
            i += p.mapPlanes
        }
        return maxDelta
    }

    // -------------------------------------------------------------------------
    // Camera RGB <-> Linear ProPhoto RGB Matrix Derivation
    // -------------------------------------------------------------------------

    private fun buildCamToProPhotoMatrices(
        fm1: FloatArray?,
        fm2: FloatArray?,
        cm1: FloatArray?,
        cm2: FloatArray?,
        ill1: Int,
        ill2: Int,
        asShotNeutral: FloatArray?,
    ): Pair<FloatArray?, FloatArray?> {
        // Prefer DNG ForwardMatrix (maps WB-scaled camera RGB -> XYZ D50 directly).
        val fm = chooseOrBlendMatrix(fm1, fm2, ill1, ill2, asShotNeutral)
        if (fm != null) {
            val camToPro = mul3x3(XYZ_D50_TO_PROPHOTO, fm)
            val proToCam = invert3x3(camToPro)
            if (proToCam != null) return camToPro to proToCam
        }
        // Fallback: ColorMatrix maps XYZ -> camera RGB, so cam -> XYZ_D50 ≈ Bradford * inv(CM).
        val cm = chooseOrBlendMatrix(cm1, cm2, ill1, ill2, asShotNeutral)
        if (cm != null) {
            val invCm = invert3x3(cm) ?: return null to null
            val camToXyzD50 = mul3x3(BRADFORD_D65_TO_D50, invCm)
            val camToPro = mul3x3(XYZ_D50_TO_PROPHOTO, camToXyzD50)
            val proToCam = invert3x3(camToPro)
            if (proToCam != null) return camToPro to proToCam
        }
        return null to null
    }

    private fun chooseOrBlendMatrix(
        m1: FloatArray?,
        m2: FloatArray?,
        ill1: Int,
        ill2: Int,
        asShotNeutral: FloatArray?,
    ): FloatArray? {
        if (m1 == null) return m2
        if (m2 == null) return m1
        if (asShotNeutral == null) {
            // Prefer daylight illuminant (D65=21, D55=20, D50=23) when no neutral hint.
            return if (ill2 in intArrayOf(20, 21, 23) && ill1 !in intArrayOf(20, 21, 23)) m2 else m1
        }
        // Simple monotonic blend between StdA (17, ~2856K) and D65 (21, ~6504K) using R/B ratio.
        val rb = (asShotNeutral[0] / asShotNeutral[2].coerceAtLeast(1e-4f)).coerceIn(0.25f, 2.5f)
        // Under D65 on typical mobile sensors R/B ≈ 0.55..0.75; under tungsten A R/B ≈ 1.1..1.6.
        val tWarm = ((rb - 0.65f) / (1.35f - 0.65f)).coerceIn(0f, 1f)
        val ill1IsWarm = ill1 == 17 || ill1 == 3 || ill1 == 18
        val ill2IsWarm = ill2 == 17 || ill2 == 3 || ill2 == 18
        val w2 = when {
            ill2IsWarm && !ill1IsWarm -> tWarm
            ill1IsWarm && !ill2IsWarm -> 1f - tWarm
            else -> 0.5f
        }
        val w1 = 1f - w2
        return FloatArray(9) { i -> m1[i] * w1 + m2[i] * w2 }
    }

    internal fun mul3x3(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[0] * b[0] + a[1] * b[3] + a[2] * b[6],
        a[0] * b[1] + a[1] * b[4] + a[2] * b[7],
        a[0] * b[2] + a[1] * b[5] + a[2] * b[8],
        a[3] * b[0] + a[4] * b[3] + a[5] * b[6],
        a[3] * b[1] + a[4] * b[4] + a[5] * b[7],
        a[3] * b[2] + a[4] * b[5] + a[5] * b[8],
        a[6] * b[0] + a[7] * b[3] + a[8] * b[6],
        a[6] * b[1] + a[7] * b[4] + a[8] * b[7],
        a[6] * b[2] + a[7] * b[5] + a[8] * b[8],
    )

    internal fun invert3x3(m: FloatArray): FloatArray? {
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = m[5] * m[6] - m[3] * m[8]
        val c02 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c00 + m[1] * c01 + m[2] * c02
        if (!det.isFinite() || abs(det) < 1e-6f) return null
        val invDet = 1f / det
        return floatArrayOf(
            c00 * invDet,
            (m[2] * m[7] - m[1] * m[8]) * invDet,
            (m[1] * m[5] - m[2] * m[4]) * invDet,
            c01 * invDet,
            (m[0] * m[8] - m[2] * m[6]) * invDet,
            (m[2] * m[3] - m[0] * m[5]) * invDet,
            c02 * invDet,
            (m[1] * m[6] - m[0] * m[7]) * invDet,
            (m[0] * m[4] - m[1] * m[3]) * invDet,
        )
    }

    // -------------------------------------------------------------------------
    // TIFF Entry Value Readers
    // -------------------------------------------------------------------------

    private fun readEntryBytes(reader: RandomReader, entry: TiffEntry): ByteArray? {
        if (entry.byteSize <= 0L || entry.byteSize > MAX_OPCODE_LIST_BYTES.toLong()) return null
        return if (entry.byteSize <= 4L) {
            entry.rawValueOrOffset.copyOfRange(0, entry.byteSize.toInt())
        } else {
            reader.readBytes(entry.valueOffset, entry.byteSize.toInt())
        }
    }

    private fun readUIntArray(reader: RandomReader, entry: TiffEntry, order: ByteOrder): LongArray? {
        if (entry.count <= 0 || entry.count > 64) return null
        val bytes = readEntryBytes(reader, entry) ?: return null
        val bb = ByteBuffer.wrap(bytes).order(order)
        return when (entry.type) {
            3 -> LongArray(entry.count) { bb.getShort(it * 2).toLong() and 0xFFFFL }
            4 -> LongArray(entry.count) { bb.getInt(it * 4).toLong() and 0xFFFF_FFFFL }
            1 -> LongArray(entry.count) { bytes[it].toLong() and 0xFFL }
            else -> null
        }
    }

    private fun readNumberArray(reader: RandomReader, entry: TiffEntry, order: ByteOrder): DoubleArray? {
        if (entry.count <= 0 || entry.count > 32) return null
        val bytes = readEntryBytes(reader, entry) ?: return null
        val bb = ByteBuffer.wrap(bytes).order(order)
        return when (entry.type) {
            3 -> DoubleArray(entry.count) { (bb.getShort(it * 2).toInt() and 0xFFFF).toDouble() }
            4 -> DoubleArray(entry.count) { (bb.getInt(it * 4).toLong() and 0xFFFF_FFFFL).toDouble() }
            5 -> DoubleArray(entry.count) {
                val num = (bb.getInt(it * 8).toLong() and 0xFFFF_FFFFL).toDouble()
                val den = (bb.getInt(it * 8 + 4).toLong() and 0xFFFF_FFFFL).toDouble()
                if (den != 0.0) num / den else 0.0
            }
            10 -> DoubleArray(entry.count) {
                val num = bb.getInt(it * 8).toDouble()
                val den = bb.getInt(it * 8 + 4).toDouble()
                if (den != 0.0) num / den else 0.0
            }
            11 -> DoubleArray(entry.count) { bb.getFloat(it * 4).toDouble() }
            12 -> DoubleArray(entry.count) { bb.getDouble(it * 8) }
            else -> null
        }
    }

    private fun readMatrix3x3(reader: RandomReader, entry: TiffEntry, order: ByteOrder): FloatArray? {
        if (entry.count != 9) return null
        val nums = readNumberArray(reader, entry, order) ?: return null
        val out = FloatArray(9) { nums[it].toFloat() }
        return if (out.all { it.isFinite() }) out else null
    }
}
