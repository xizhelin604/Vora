/* Vora — shared Canvas layout for the dialog, gallery print and share attachment. GPLv3. */
package com.spectrafilm.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import com.spectrafilm.app.watermark.WatermarkFontRole
import com.spectrafilm.app.watermark.WatermarkFontStore
import com.spectrafilm.app.watermark.WatermarkMetadataFormatter
import com.spectrafilm.app.watermark.WatermarkPaletteTokens as Palette
import com.spectrafilm.engine.ColorSpace
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun FilmRecipe.byline() = listOf(stock.displayName, author).filter(String::isNotBlank)
    .joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR)

internal fun FilmRecipe.summary(ctx: Context): String = with(look) {
    val metrics = buildList {
        fun addValue(id: Int, value: Float) {
            if (value != 0f) add(String.format(Locale.US, ctx.getString(id), value))
        }
        addValue(R.string.recipe_summary_ev, exposureCompensationEv)
        addValue(R.string.recipe_summary_contrast, contrast)
        if (grainActive) addValue(R.string.recipe_summary_grain, grainPercent)
        if (halationActive) addValue(R.string.recipe_summary_halation, halHalationAmount)
        addValue(R.string.recipe_summary_sat, saturation)
        addValue(R.string.recipe_summary_wb, creativeWbTemp)
    }
    metrics.take(4).joinToString("   ").ifEmpty { StockCatalog.displayName(ctx, filmProfile) }
}

internal class RecipeCard(
    private val recipe: FilmRecipe,
    private val warm: Boolean,
    private val photo: Bitmap?,
) {
    val code = RecipeCodec.encode(recipe)

    fun render(ctx: Context, size: Int = 2048): Bitmap {
        val qr = RecipeQr.modules(code)
        val page = createBitmap(size, size)
        val canvas = Canvas(page)
        val scale = size / 2048f
        val ink = if (warm) Palette.INK_PRIMARY else Palette.DARKROOM_WARM_WHITE
        val gold = if (warm) Palette.ANTIQUE_GOLD else Palette.DARKROOM_AMBER
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val text = TextPaint()
        canvas.drawColor(if (warm) Palette.POLAROID_WARM_WHITE else 0xff0e0e0e.toInt())
        canvas.withSave {
            scale(scale, scale)
            fun label(value: String, baseline: Float, font: WatermarkFontRole, px: Float, tracking: Float, color: Int) {
                val cjk = WatermarkMetadataFormatter.containsCjk(value)
                WatermarkFontStore.configurePaint(text, ctx, font, if (cjk) px * .96f else px, tracking, true, cjk)
                text.color = color
                val width = 1290f
                text.textSize *= (width / text.measureText(value)).coerceIn(.54f, 1f)
                drawText(TextUtils.ellipsize(value, text, width, TextUtils.TruncateAt.END).toString(), 72f, baseline, text)
            }
            val frame = RectF(64f, 64f, 1984f, 1344f)
            if (photo != null && !photo.isRecycled) {
                withSave {
                    clipRect(frame)
                    val factor = maxOf(frame.width() / photo.width, frame.height() / photo.height)
                    val dx = photo.width * factor / 2
                    val dy = photo.height * factor / 2
                    drawBitmap(photo, null, RectF(1024 - dx, 704 - dy, 1024 + dx, 704 + dy), paint)
                }
            } else {
                // A stock-tinted stepped exposure wedge when no photograph is associated.
                paint.color = Color.BLACK
                drawRect(frame, paint)
                paint.color = recipe.stock.accentColorArgb.toInt()
                repeat(8) { i ->
                    paint.alpha = 32 + i * 31
                    drawRect(64f + i * 240, 64f, 304f + i * 240, 1344f, paint)
                }
            }
            val brand = WatermarkFontRole.MANROPE_SEMIBOLD
            label(WatermarkMetadataFormatter.WORDMARK_TEXT, 1512f, brand, 78f, .23f, gold)
            label(recipe.name, 1692f, brand, 124f, -.015f, ink)
            label(recipe.byline(), 1810f, WatermarkFontRole.MANROPE_REGULAR, 65f, .015f, ink)
            label(recipe.summary(ctx), 1940f, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 48f, 0f,
                if (warm) Palette.INK_SECONDARY else 0xffc8bcab.toInt())
            val strip = Palette.SPECTRAL_STRIP_COLORS
            strip.forEachIndexed { i, color ->
                paint.color = color
                drawRect(i * 2048f / strip.size, 2034f, (i + 1) * 2048f / strip.size, 2048f, paint)
            }
        }
        // Use integral pixel boundaries, even in the smaller preview. Never filter QR edges.
        val unit = (560 * scale / qr.width).toInt().coerceAtLeast(1)
        val side = qr.width * unit
        val left = (1704 * scale).toInt() - side / 2
        val top = (1689 * scale).toInt() - side / 2
        paint.color = Color.WHITE
        canvas.drawRect(left.toFloat(), top.toFloat(), (left + side).toFloat(), (top + side).toFloat(), paint)
        paint.color = Color.BLACK
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (!qr[x, y]) continue
            val l = (left + x * unit).toFloat()
            val t = (top + y * unit).toFloat()
            canvas.drawRect(l, t, l + unit, t + unit, paint)
        }
        return page
    }

    suspend fun publish(ctx: Context, gallery: Boolean): Uri = withContext(Dispatchers.IO) {
        val page = render(ctx)
        try {
            if (gallery) {
                saveToGallery(ctx, page,
                    OutputDescriptor.rendered(ExportFormat.JPEG, ColorSpace.SRGB, true, OutputBitDepth.UINT8),
                    jpegQuality = 96, displayName = "VORA_RECIPE_${System.currentTimeMillis()}")
            } else {
                val dir = File(ctx.cacheDir, "recipe-cards").apply { mkdirs() }
                val expiry = System.currentTimeMillis() - 86_400_000
                dir.listFiles()?.filter { it.lastModified() < expiry }?.forEach { it.delete() }
                val file = File.createTempFile("VORA_RECIPE_", ".jpg", dir)
                file.outputStream().use { check(page.compress(Bitmap.CompressFormat.JPEG, 96, it)) }
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.sharedsources", file)
            }
        } finally {
            page.recycle()
        }
    }
}
