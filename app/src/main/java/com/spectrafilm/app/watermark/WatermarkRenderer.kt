/*
 * Spektrafilm for Android — high-precision anti-OOM watermark Canvas renderer & preview cache. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Anti-OOM guarantees:
 *  - Zero `canvas.saveLayer` on full-resolution bitmaps.
 *  - Zero duplicate full-resolution photo copies for rounded corners, D1 crop, or V-notches:
 *    D1 6x6/6x7 crop draws directly from `srcRect`; rounded corners paint 4 tiny anti-aliased
 *    background-coloured corner spandrels (`Path.FillType.EVEN_ODD`); D1 V-notches paint 2 tiny
 *    solid black triangles directly over the photo edge.
 *  - Preserves `Bitmap.Config.RGBA_F16` under `SDK_INT >= 26` guard and output `ColorSpace`.
 *  - Picker 9-style previews share a single short-edge 420px thumbnail and a single 120px
 *    color/luminance analysis per photo.
 */
package com.spectrafilm.app.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import com.spectrafilm.app.FilmBorderRenderer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Result of rendering a watermarked bitmap alongside its [WatermarkLayout]. */
internal data class WatermarkRenderResult(
    val bitmap: Bitmap,
    val layout: WatermarkLayout,
)

internal object WatermarkRenderer {
    /** Shared lightweight thumbnail short edge for picker previews (spec: 360–480px). */
    const val PICKER_SHARED_SHORT_EDGE_PX = 420

    /**
     * Renders [config] onto [photo] using the single-source [WatermarkLayoutEngine].
     * Returns null when [config.isNone]. Does NOT recycle [photo]; the caller owns both.
     */
    fun render(
        context: Context?,
        photo: Bitmap,
        config: WatermarkConfig,
        metadata: WatermarkPhotoMetadata,
        analysisCacheKey: String? = null,
        precomputedAnalysis: WatermarkPhotoAnalysis? = null,
    ): WatermarkRenderResult? {
        if (config.isNone || photo.isRecycled || photo.width <= 0 || photo.height <= 0) return null

        val needsAnalysis = config.templateId.usesPalette || config.templateId.isOverlay
        val analysis = when {
            precomputedAnalysis != null -> precomputedAnalysis
            needsAnalysis -> WatermarkColorAnalyzer.analyzeBitmap(photo, analysisCacheKey)
            else -> WatermarkPhotoAnalysis.FALLBACK
        }
        val measurer = AndroidWatermarkTextMeasurer(context)
        val layout = WatermarkLayoutEngine.layout(
            photoWidth = photo.width,
            photoHeight = photo.height,
            config = config,
            metadata = metadata,
            analysis = analysis,
            measurer = measurer,
        ) ?: return null

        val out = renderWithLayout(context, photo, layout)
        return WatermarkRenderResult(out, layout)
    }

    /** Paints [photo] with an already computed [WatermarkLayout]. */
    fun renderWithLayout(
        context: Context?,
        photo: Bitmap,
        layout: WatermarkLayout,
    ): Bitmap {
        val config = photo.config ?: Bitmap.Config.ARGB_8888
        val bytesPerPixel = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            config == Bitmap.Config.RGBA_F16
        ) {
            8L
        } else {
            when (config) {
                Bitmap.Config.RGB_565, Bitmap.Config.ARGB_4444 -> 2L
                Bitmap.Config.ALPHA_8 -> 1L
                else -> 4L
            }
        }
        val outBytes = layout.outWidth.toLong() * layout.outHeight.toLong() * bytesPerPixel
        if (layout.outWidth <= 0 || layout.outHeight <= 0 || outBytes > FilmBorderRenderer.MAX_FRAMED_BYTES) {
            throw OutOfMemoryError(
                "watermark canvas ${layout.outWidth}x${layout.outHeight} ($outBytes B) " +
                    "exceeds the ${FilmBorderRenderer.MAX_FRAMED_BYTES} B frame budget",
            )
        }
        val out = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val space = photo.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            Bitmap.createBitmap(layout.outWidth, layout.outHeight, config, photo.hasAlpha(), space)
        } else {
            Bitmap.createBitmap(layout.outWidth, layout.outHeight, config)
        }
        try {
            paint(context, Canvas(out), photo, layout)
        } catch (t: Throwable) {
            out.recycle()
            throw t
        }
        return out
    }

    private fun paint(
        context: Context?,
        canvas: Canvas,
        photo: Bitmap,
        layout: WatermarkLayout,
    ) {
        // 1. Frame background (skipped for frameless Class E).
        if (layout.hasFrameBackground) {
            canvas.drawColor(layout.backgroundArgb)
        }

        // 2. Draw photo directly from sourceCropRect -> photoRect (zero intermediate crop bitmap).
        val srcRect = Rect(
            layout.sourceCropRect.left,
            layout.sourceCropRect.top,
            layout.sourceCropRect.right,
            layout.sourceCropRect.bottom,
        )
        val dstRect = Rect(
            layout.photoRect.left,
            layout.photoRect.top,
            layout.photoRect.right,
            layout.photoRect.bottom,
        )
        val photoPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(photo, srcRect, dstRect, photoPaint)

        // 3. Anti-OOM rounded photo corners: overdraw ONLY the 4 tiny corner spandrels in the
        //    frame background colour using EVEN_ODD path fill. Zero saveLayer, zero bitmap copy,
        //    crisp anti-aliased edges on all Android API levels.
        if (layout.hasFrameBackground && layout.photoCornerRadiusPx > 0.5f) {
            val outer = RectF(
                layout.photoRect.left - 1f,
                layout.photoRect.top - 1f,
                layout.photoRect.right + 1f,
                layout.photoRect.bottom + 1f,
            )
            val inner = RectF(
                layout.photoRect.left.toFloat(),
                layout.photoRect.top.toFloat(),
                layout.photoRect.right.toFloat(),
                layout.photoRect.bottom.toFloat(),
            )
            val r = layout.photoCornerRadiusPx
            val cornerMask = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(outer, Path.Direction.CW)
                addRoundRect(inner, r, r, Path.Direction.CW)
            }
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = layout.backgroundArgb
                style = Paint.Style.FILL
            }
            canvas.drawPath(cornerMask, maskPaint)
        }

        // 4. D1 left double V-notches (drawn directly over left photo edge, zero saveLayer).
        if (layout.notches.isNotEmpty()) {
            val notchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val path = Path()
            for (tri in layout.notches) {
                notchPaint.color = tri.colorArgb
                path.reset()
                path.moveTo(tri.x1, tri.y1)
                path.lineTo(tri.x2, tri.y2)
                path.lineTo(tri.x3, tri.y3)
                path.close()
                canvas.drawPath(path, notchPaint)
            }
        }

        // 5. Class E adaptive bottom linear gradient scrim (0 -> 0.28 alpha black, height 0.16S).
        layout.scrim?.let { sc ->
            val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    sc.left, sc.top, sc.left, sc.bottom,
                    sc.topColorArgb, sc.bottomColorArgb,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawRect(sc.left, sc.top, sc.right, sc.bottom, scrimPaint)
        }

        // 6. Circles (A1 amber dot / B1 5-colour palette dots).
        if (layout.circles.isNotEmpty()) {
            val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            for (c in layout.circles) {
                circlePaint.color = c.colorArgb
                canvas.drawCircle(c.cx, c.cy, c.radius, circlePaint)
            }
        }

        // 7. B2 5-colour segmented palette bar with rounded outer corners.
        layout.paletteBar?.let { bar ->
            if (bar.colors.isNotEmpty()) {
                val barRect = RectF(bar.left, bar.top, bar.right, bar.bottom)
                val clipPath = Path().apply {
                    addRoundRect(barRect, bar.cornerRadius, bar.cornerRadius, Path.Direction.CW)
                }
                val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val segW = (bar.right - bar.left) / bar.colors.size.toFloat()
                canvas.save()
                canvas.clipPath(clipPath)
                bar.colors.forEachIndexed { idx, argb ->
                    segPaint.color = argb
                    val x0 = bar.left + idx * segW
                    val x1 = if (idx == bar.colors.lastIndex) bar.right + 0.5f else x0 + segW + 0.5f
                    canvas.drawRect(x0, bar.top, x1, bar.bottom, segPaint)
                }
                canvas.restore()
            }
        }

        // 8. C1 ultra-thin hairline dividers.
        if (layout.lines.isNotEmpty()) {
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            for (l in layout.lines) {
                linePaint.color = l.colorArgb
                linePaint.strokeWidth = l.strokeWidth
                canvas.drawLine(l.x1, l.y1, l.x2, l.y2, linePaint)
            }
        }

        // 9. Text runs with exact letterSpacing alignment compensation & "tnum".
        if (layout.texts.isNotEmpty()) {
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            for (run in layout.texts) {
                WatermarkFontStore.configurePaint(
                    paint = textPaint,
                    context = context,
                    role = run.fontRole,
                    textSizePx = run.textSizePx,
                    letterSpacingEm = run.letterSpacingEm,
                    tabularNums = run.tabularNums,
                    cjkFallback = run.cjkFallback,
                )
                textPaint.color = run.colorArgb
                if (run.shadowRadiusPx > 0f && run.shadowColorArgb != 0) {
                    textPaint.setShadowLayer(run.shadowRadiusPx, 0f, run.shadowDyPx, run.shadowColorArgb)
                } else {
                    textPaint.clearShadowLayer()
                }
                val measured = if (run.measuredWidthPx > 0f) run.measuredWidthPx else textPaint.measureText(run.text)
                val trailingTrack = if (run.cjkFallback) 0f else run.letterSpacingEm * run.textSizePx
                // Android Paint.letterSpacing appends tracking after the final glyph:
                // right-aligned compensates full tracking; centered compensates half.
                val drawX = when (run.align) {
                    WatermarkTextAlign.LEFT -> run.anchorX
                    WatermarkTextAlign.CENTER -> run.anchorX - measured / 2f + 0.5f * trailingTrack
                    WatermarkTextAlign.RIGHT -> run.anchorX - measured + trailingTrack
                }
                canvas.drawText(run.text, drawX, run.baselineY, textPaint)
            }
        }
    }

    /**
     * Downscales [source] once so its short edge is at most [targetShortEdgePx] (default 420px)
     * for sharing across all 9 picker preview cards without jank or OOM.
     */
    fun createSharedPickerThumb(
        source: Bitmap,
        targetShortEdgePx: Int = PICKER_SHARED_SHORT_EDGE_PX,
    ): Bitmap {
        val short = min(source.width, source.height)
        if (short <= targetShortEdgePx) {
            return source.copy(Bitmap.Config.ARGB_8888, false) ?: source
        }
        val scale = targetShortEdgePx.toDouble() / short.toDouble()
        val dstW = max(1, (source.width * scale).roundToInt())
        val dstH = max(1, (source.height * scale).roundToInt())
        val scaled = Bitmap.createScaledBitmap(source, dstW, dstH, true)
        return if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            (scaled.copy(Bitmap.Config.ARGB_8888, false) ?: scaled).also {
                if (it !== scaled && scaled !== source) scaled.recycle()
            }
        }
    }
}

/**
 * Bounded LRU cache for picker card previews (9 templates sharing one 420px thumbnail + 120px analysis).
 * Evicts smoothly so scrolling or toggling chips never leaks memory or stutters.
 */
internal object WatermarkPreviewCache {
    private const val MAX_ENTRIES = 24
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, WatermarkRenderResult>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WatermarkRenderResult>?): Boolean =
            size > MAX_ENTRIES
    }

    fun get(key: String): WatermarkRenderResult? = synchronized(lock) {
        cache[key]?.takeUnless { it.bitmap.isRecycled }
    }

    fun put(key: String, value: WatermarkRenderResult) {
        synchronized(lock) {
            cache[key] = value
        }
    }

    fun clear() {
        synchronized(lock) { cache.clear() }
    }
}
