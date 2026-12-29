/*
 * Spektrafilm for Android — high-precision anti-OOM watermark Canvas renderer & preview cache. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Anti-OOM guarantees:
 *  - Zero `canvas.saveLayer` on full-resolution bitmaps.
 *  - Zero duplicate full-resolution photo copies for D1/A4 explicit center crop (`srcRect`).
 *  - Preserves `Bitmap.Config.RGBA_F16` under `SDK_INT >= 26` guard and output `ColorSpace`.
 *  - Picker style previews share a single short-edge 420px thumbnail and a single 120px
 *    color/luminance analysis per photo.
 */
package com.spectrafilm.app.watermark

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Process-wide decoded bitmap cache for festive mascot assets (decoded once, never per preview frame). */
internal object WatermarkAssetCache {
    const val F3_NAINI_ASSET = "奶泥羊年节日装.webp"

    private val lock = Any()
    private val cache = HashMap<String, Bitmap>()

    fun getBitmap(context: Context?, assetPath: String): Bitmap? {
        if (context == null) return null
        synchronized(lock) {
            cache[assetPath]?.takeUnless { it.isRecycled }?.let { return it }
        }
        val appContext = context.applicationContext ?: context
        val bytes = readAssetBytes(appContext, assetPath) ?: return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        synchronized(lock) {
            val existing = cache[assetPath]?.takeUnless { it.isRecycled }
            if (existing != null) {
                if (existing !== decoded) decoded.recycle()
                return existing
            }
            cache[assetPath] = decoded
            return decoded
        }
    }

    private fun readAssetBytes(appContext: Context, assetPath: String): ByteArray? {
        // 1. Primary path: Android runtime AssetManager2 (UTF-8 raw byte lookup in APK).
        runCatching {
            appContext.assets.open(assetPath).use { return it.readBytes() }
        }
        // 2. Fallback for JVM/Robolectric ZipFile when non-ASCII asset entry lacks UTF-8 flag bit 0x800.
        runCatching {
            val cp437Path = String(assetPath.toByteArray(Charsets.UTF_8), java.nio.charset.Charset.forName("IBM437"))
            appContext.assets.open(cp437Path).use { return it.readBytes() }
        }
        // 3. Final JVM unit-test fallback reading directly from module assets directory on host filesystem.
        val localCandidates = listOf(
            java.io.File("src/main/assets/$assetPath"),
            java.io.File("app/src/main/assets/$assetPath"),
        )
        for (file in localCandidates) {
            if (file.isFile) {
                return runCatching { file.readBytes() }.getOrNull()
            }
        }
        return null
    }
}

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
        festiveContext: FestiveContext = FestiveWatermarkCalendar.resolveForRendering(),
    ): WatermarkRenderResult? {
        if (config.isNone || photo.isRecycled || photo.width <= 0 || photo.height <= 0) return null

        val needsAnalysis = config.templateId.usesPalette ||
            config.templateId.isOverlay ||
            (config.templateId.supportsTextColorPicker && config.textColor == WatermarkTextColorOption.PHOTO_SAMPLED)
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
            festiveContext = festiveContext,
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

        // 3. Optional rounded photo corners (all built-in templates use 0px pure square corners).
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

        // 4. Class E adaptive bottom linear gradient scrim (0 -> 0.28 alpha black, height 0.16S).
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

        // 5. Class F deterministic film-grain rings (F1 amber / F2 light gold).
        if (layout.grainRings.isNotEmpty()) {
            drawGrainRings(canvas, layout.grainRings)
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

        // 8b. Class F3 cached mascot overlay (drawn AFTER both paper background and photo).
        layout.mascotOverlay?.let { ov ->
            val mascotBmp = WatermarkAssetCache.getBitmap(context, ov.assetPath)
            if (mascotBmp != null && !mascotBmp.isRecycled) {
                val mascotPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                val dst = RectF(ov.left, ov.top, ov.right, ov.bottom)
                canvas.drawBitmap(mascotBmp, null, dst, mascotPaint)
            }
        }

        // 9. Text runs with exact letterSpacing alignment compensation, rotation & "tnum".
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
                if (run.rotationDegrees != 0f) {
                    canvas.save()
                    canvas.rotate(run.rotationDegrees, run.anchorX, run.baselineY)
                    canvas.drawText(run.text, drawX, run.baselineY, textPaint)
                    canvas.restore()
                } else {
                    canvas.drawText(run.text, drawX, run.baselineY, textPaint)
                }
            }
        }

        // 10. Class F full-width 6-colour Vora spectral ribbon along the very bottom edge.
        layout.bottomSpectrumStrip?.let { strip ->
            if (strip.colors.isNotEmpty() && strip.heightPx > 0f) {
                val segPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
                val segW = layout.outWidth.toFloat() / strip.colors.size.toFloat()
                val topY = layout.outHeight.toFloat() - strip.heightPx
                val botY = layout.outHeight.toFloat()
                strip.colors.forEachIndexed { idx, argb ->
                    segPaint.color = argb
                    val x0 = idx * segW
                    val x1 = if (idx == strip.colors.lastIndex) layout.outWidth.toFloat() else x0 + segW + 0.5f
                    canvas.drawRect(x0, topY, x1, botY, segPaint)
                }
            }
        }
    }

    /**
     * Draws deterministic film-grain dot rings with fixed PRNG seeds so low-res picker previews
     * and full-resolution exports match identically.
     */
    private fun drawGrainRings(canvas: Canvas, rings: List<WatermarkGrainRing>) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        for (ring in rings) {
            val rng = Random(ring.seed)
            val baseRgb = ring.colorArgb and 0x00FFFFFF
            val r = ring.radius
            val twoPi = 2.0 * PI

            // Core silver-grain ring band (120 evenly distributed particles with triangular radial jitter).
            val coreCount = 120
            for (i in 0 until coreCount) {
                val angle = (i.toDouble() / coreCount) * twoPi + (rng.nextDouble() - 0.5) * (twoPi / coreCount) * 0.9
                val radialJitter = (rng.nextFloat() + rng.nextFloat() - 1f) * 0.14f
                val dist = r * (1.0f + radialJitter)
                val px = ring.cx + (cos(angle) * dist).toFloat()
                val py = ring.cy + (sin(angle) * dist).toFloat()
                val dotR = max(0.6f, r * (0.036f + rng.nextFloat() * 0.052f))
                val alpha = (140 + rng.nextInt(106)).coerceIn(0, 255)
                paint.color = (alpha shl 24) or baseRgb
                canvas.drawCircle(px, py, dotR, paint)
            }

            // Soft inner & outer halation scatter particles (54 finer grains).
            val scatterCount = 54
            for (i in 0 until scatterCount) {
                val angle = rng.nextDouble() * twoPi
                val band = if (rng.nextBoolean()) {
                    1.08f + rng.nextFloat() * 0.16f
                } else {
                    0.74f + rng.nextFloat() * 0.16f
                }
                val dist = r * band
                val px = ring.cx + (cos(angle) * dist).toFloat()
                val py = ring.cy + (sin(angle) * dist).toFloat()
                val dotR = max(0.5f, r * (0.022f + rng.nextFloat() * 0.032f))
                val alpha = (58 + rng.nextInt(82)).coerceIn(0, 255)
                paint.color = (alpha shl 24) or baseRgb
                canvas.drawCircle(px, py, dotR, paint)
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
