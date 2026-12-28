/*
 * Spektrafilm for Android — WYSIWYG digital-zoom center crop for RAW (DNG) negatives. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Unlike Camera2 JPEG streams (where the ISP bakes CONTROL_ZOOM_RATIO / SCALER_CROP_REGION
 * directly into the output pixels), RAW_SENSOR DNG frames on almost all Android devices capture
 * the full uncropped sensor array. Persisting `digitalZoomRatio` (and the lens's full sensor
 * dimensions) in the Sidecar lets Lightbox thumbnails, Editor previews, and full-res exports
 * apply an exact centered 1/digitalZoomRatio crop — while cross-checking actual DNG dimensions
 * against the full sensor dimensions first so devices whose HAL pre-crops DNGs are never
 * double-cropped.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object RawDigitalZoomCrop {
    const val MIN_ACTIVE_ZOOM = 1.01f
    const val MAX_ZOOM = 12.0f
    /** Tolerance ratio below which a DNG is recognized as already pre-cropped by HAL. */
    private const val PRECROPPED_DIM_RATIO_THRESHOLD = 0.90f

    fun sanitizeZoomRatio(raw: Float): Float {
        if (!raw.isFinite() || raw < MIN_ACTIVE_ZOOM) return 1.0f
        return raw.coerceIn(1.0f, MAX_ZOOM)
    }

    fun isActive(digitalZoomRatio: Float): Boolean = sanitizeZoomRatio(digitalZoomRatio) >= MIN_ACTIVE_ZOOM

    /**
     * Pure-JVM decision guarding against double-cropping on OEMs whose HAL already outputs a
     * pre-cropped DNG buffer:
     *  - JPEG / non-RAW sources -> always false (ISP already cropped JPEG pixels).
     *  - `digitalZoomRatio <= 1.01f` -> false (legacy sidecars & native 1.0x shots untouched).
     *  - When both actual DNG dimensions and full uncropped sensor dimensions are known:
     *    compares orientation-invariant long/short edges. If the DNG is already significantly
     *    smaller than the full sensor (< 90% of full edge), assumes HAL already cropped and
     *    returns false; if they match (>= 90%), confirms uncropped full-sensor DNG and returns true.
     *  - When full sensor dimensions are unknown (0), returns true for RAW with active zoom > 1.01x.
     */
    fun shouldApplyZoomCrop(
        isRaw: Boolean,
        digitalZoomRatio: Float,
        dngActualWidth: Int,
        dngActualHeight: Int,
        sensorFullWidth: Int,
        sensorFullHeight: Int,
    ): Boolean {
        if (!isRaw) return false
        val zoom = sanitizeZoomRatio(digitalZoomRatio)
        if (zoom < MIN_ACTIVE_ZOOM) return false
        if (dngActualWidth > 0 && dngActualHeight > 0 && sensorFullWidth > 0 && sensorFullHeight > 0) {
            val dngLong = max(dngActualWidth, dngActualHeight).toFloat()
            val dngShort = min(dngActualWidth, dngActualHeight).toFloat()
            val fullLong = max(sensorFullWidth, sensorFullHeight).toFloat()
            val fullShort = min(sensorFullWidth, sensorFullHeight).toFloat()
            if (dngLong < fullLong * PRECROPPED_DIM_RATIO_THRESHOLD ||
                dngShort < fullShort * PRECROPPED_DIM_RATIO_THRESHOLD
            ) {
                return false
            }
        }
        return true
    }

    /**
     * Computes an exact centered pixel crop box inside `[0, width) x [0, height)` for [zoomRatio].
     */
    fun computeCenteredCropBox(width: Int, height: Int, zoomRatio: Float): CropBox {
        require(width > 0 && height > 0) { "Invalid dimensions ${width}x$height" }
        val zoom = sanitizeZoomRatio(zoomRatio)
        if (zoom < MIN_ACTIVE_ZOOM || width <= 2 || height <= 2) {
            return CropBox(0, 0, width, height)
        }
        val cropW = (width / zoom).roundToInt().coerceIn(2, width)
        val cropH = (height / zoom).roundToInt().coerceIn(2, height)
        val x0 = ((width - cropW) / 2).coerceIn(0, (width - cropW).coerceAtLeast(0))
        val y0 = ((height - cropH) / 2).coerceIn(0, (height - cropH).coerceAtLeast(0))
        return CropBox(x0 = x0, y0 = y0, width = cropW, height = cropH)
    }

    /**
     * When decoding a preview/thumbnail of a digitally-zoomed RAW, request a proportionally larger
     * pre-crop decode edge (capped at [EXPORT_MAX_EDGE_PX]) so the post-crop preview retains the
     * full requested sharpness instead of downscaling to a tiny thumbnail.
     */
    fun preCropDecodeEdge(requestedMaxEdge: Int, digitalZoomRatio: Float): Int {
        val zoom = sanitizeZoomRatio(digitalZoomRatio)
        if (zoom < MIN_ACTIVE_ZOOM || requestedMaxEdge >= EXPORT_MAX_EDGE_PX) return requestedMaxEdge
        return (requestedMaxEdge * zoom).roundToInt().coerceIn(requestedMaxEdge, EXPORT_MAX_EDGE_PX)
    }
}

/**
 * Center-crops this [LinearImage] by `1 / zoomRatio` (float32 RGB row-major) using off-heap
 * allocation for large export frames ([allocRotBuf]) so full-res DNG zooms never OOM ART heap.
 * Consumes (closes) `this` when a new cropped image is produced, matching [LinearImage.rotated].
 */
internal fun LinearImage.centerCroppedForDigitalZoom(
    zoomRatio: Float,
    isCancelled: () -> Boolean = { false },
): LinearImage {
    val zoom = RawDigitalZoomCrop.sanitizeZoomRatio(zoomRatio)
    if (zoom < RawDigitalZoomCrop.MIN_ACTIVE_ZOOM) return this
    val box = RawDigitalZoomCrop.computeCenteredCropBox(width, height, zoom)
    if (box.x0 == 0 && box.y0 == 0 && box.width == width && box.height == height) return this

    val outFloats = Math.multiplyExact(Math.multiplyExact(box.width, box.height), 3)
    val (dstBuf, dstClose) = allocRotBuf(outFloats)
    var success = false
    try {
        acquireDataLease().use { lease ->
            val srcWin = checkedRotationSourceWindow(lease.data)
            val srcFb = srcWin.order(ByteOrder.nativeOrder()).asFloatBuffer()
            val dstFb = dstBuf.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val rowFloats = box.width * 3
            val row = FloatArray(rowFloats)
            for (y in 0 until box.height) {
                if ((y and 63) == 0 && isCancelled()) {
                    throw CancellationException("digital zoom crop cancelled")
                }
                val srcRowOffset = ((box.y0 + y) * width + box.x0) * 3
                srcFb.position(srcRowOffset)
                srcFb.get(row, 0, rowFloats)
                dstFb.position(y * rowFloats)
                dstFb.put(row, 0, rowFloats)
            }
        }
        dstBuf.rewind()
        val cropped = if (dstClose != null) {
            LinearImage.fromDataLease(dstBuf, box.width, box.height, colorSpace, dstClose)
        } else {
            LinearImage(dstBuf, box.width, box.height, colorSpace)
        }
        success = true
        close()
        return cropped
    } finally {
        if (!success) {
            runCatching { dstClose?.close() }
        }
    }
}
