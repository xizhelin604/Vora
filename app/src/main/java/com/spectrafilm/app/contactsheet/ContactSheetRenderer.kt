/* Vora — one Canvas renderer for print and preview. GPLv3. */
package com.spectrafilm.app.contactsheet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.withSave
import com.spectrafilm.app.R
import com.spectrafilm.app.watermark.WatermarkFontRole
import com.spectrafilm.app.watermark.WatermarkFontStore
import com.spectrafilm.app.watermark.WatermarkMetadataFormatter
import com.spectrafilm.app.watermark.WatermarkPaletteTokens as Palette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class ContactSheetRenderer(
    private val context: Context,
    private val films: List<String>,
    private val style: SheetStyle,
    marks: Int,
    title: String,
    date: Long,
    ratios: List<Float> = List(films.size) { 1.5f },
    arrangement: PrintArrangement = PrintArrangement(),
    base: ScatteredPrints? = if (style.scattered) ScatteredPrints(ratios, style, arrangement.variant) else null,
) {
    val layout = SheetLayout(films.size, style.sprockets, title,
        base, arrangement,
    )
    private val stamp = context.getString(
        R.string.cs_stamp, SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date(date)), films.size,
    )
    private val paper = if (style.warm) Palette.POLAROID_WARM_WHITE else 0xff0e0e0e.toInt()
    private val brand = if (style.warm) Palette.ANTIQUE_GOLD else Palette.DARKROOM_AMBER
    private val ink = if (style.warm) Palette.INK_PRIMARY else Palette.DARKROOM_WARM_WHITE
    private val code = if (style.warm) Palette.INK_SECONDARY else 0xffc8bcab.toInt()
    private val red = if (style.warm) 0xffc62e22.toInt() else 0xffd93829.toInt()
    private val strokes = layout.slots.mapIndexed { i, box ->
        if (marks and (1 shl i) != 0) waxPath(box, i) else null
    }

    /** The caller owns each bitmap. Print releases it before requesting the next frame. */
    fun draw(canvas: Canvas, release: (Bitmap) -> Unit = {}, acquire: (Int) -> Bitmap) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val text = TextPaint()
        fun label(
            value: String, x: Float, baseline: Float, size: Float, tracking: Float, color: Int,
            role: WatermarkFontRole, limit: Float, align: Paint.Align = Paint.Align.LEFT,
            cjk: Boolean = WatermarkMetadataFormatter.containsCjk(value),
        ) {
            WatermarkFontStore.configurePaint(text, context, role, size, tracking, true, cjk)
            text.textAlign = align
            text.color = color
            canvas.drawText(TextUtils.ellipsize(value, text, limit, TextUtils.TruncateAt.END).toString(), x, baseline, text)
        }
        val w = PRINT_WIDTH.toFloat()
        val h = layout.printHeight.toFloat()
        paint.color = paper
        canvas.drawRect(0f, 0f, w, h, paint)
        label(WatermarkMetadataFormatter.WORDMARK_TEXT, MARGIN, 159f, 104f, .23f, brand,
            WatermarkFontRole.MANROPE_SEMIBOLD, 750f)
        label(stamp, w - MARGIN, 151f, 57f, .045f, ink,
            WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 1700f, Paint.Align.RIGHT)
        paint.color = if (style.warm) 0xffe9e4d9.toInt() else 0xb5393938.toInt()
        layout.holes.forEach { canvas.drawRoundRect(it.x, it.y, it.right, it.bottom, 8f, 8f, paint) }
        paint.alpha = 255
        layout.drawOrder.forEach { index ->
            val slot = layout.slots[index]
            val print = layout.prints?.get(index)
            canvas.save()
            if (print != null) {
                canvas.rotate(print.angle, print.cx, print.cy)
                drawMount(canvas, print, paint)
            }
            val bitmap = acquire(index)
            try {
                val dst = slot.image(bitmap.width, bitmap.height, style.originalRatio)
                canvas.withSave {
                    clipRect(slot.x, slot.y, slot.right, slot.bottom)
                    drawBitmap(bitmap, null, RectF(dst.x, dst.y, dst.right, dst.bottom), paint)
                }
            } finally {
                release(bitmap)
            }
            val frame = context.getString(R.string.cs_number, index + 1)
            val name = films[index].trim().uppercase(Locale.ROOT)
            val mono = WatermarkFontRole.IBM_PLEX_MONO_REGULAR
            val typeSize = if (print == null) 42f else slot.w * .037f
            val edge = slot.bottom + if (print == null) 58f else slot.w * .052f
            val codeWidth = if (print == null) slot.w else slot.w * .48f
            if (WatermarkMetadataFormatter.containsCjk(name)) {
                // Keep the number in Plex even if a custom stock needs system glyphs.
                val prefix = frame + WatermarkMetadataFormatter.SLOT_SEPARATOR
                label(prefix, slot.x, edge, typeSize, .055f, code, mono, codeWidth)
                val prefixWidth = text.measureText(prefix)
                label(name, slot.x + prefixWidth, edge, typeSize * .96f, 0f, code, mono, codeWidth - prefixWidth)
            } else {
                val line = if (name.isBlank()) frame else frame + WatermarkMetadataFormatter.SLOT_SEPARATOR + name
                label(line, slot.x, edge, typeSize, .055f, code, mono, codeWidth)
            }
            strokes[index]?.let {
                paint.color = red
                canvas.drawPath(it, paint)
            }
            canvas.restore()
        }
        val note = layout.note
        if (note.text.isNotEmpty()) {
            label(note.text, w / 2, h - 81f, note.size, note.spacing, ink,
                WatermarkFontRole.CAVEAT_MEDIUM, w - 2 * MARGIN, Paint.Align.CENTER, note.systemFont)
        }
        val colors = Palette.SPECTRAL_STRIP_COLORS
        paint.isAntiAlias = false
        colors.forEachIndexed { i, color ->
            paint.color = color
            canvas.drawRect(i * w / colors.size, h - 12f, (i + 1) * w / colors.size, h, paint)
        }
    }

    private fun drawMount(canvas: Canvas, print: LoosePrint, paint: Paint) {
        val p = print.paper
        val photo = print.image
        // A broad ambient shadow and a sharper contact edge. Use the same Canvas
        // operations on GPU and software, without allocating offscreen layers.
        val unit = photo.w / 1200f
        for (step in 12 downTo 1) {
            val spread = unit * step * 2.4f
            val drop = unit * (7 + step)
            paint.color = if (style.warm) 0x05241407 else 0x10000000
            canvas.drawRoundRect(p.x - spread, p.y - spread + drop, p.right + spread, p.bottom + spread + drop,
                spread, spread, paint)
        }
        paint.color = if (style.warm) 0xfffffdf7.toInt() else 0xff242323.toInt()
        canvas.drawRect(p.x, p.y, p.right, p.bottom, paint)
        if (style.sprockets) {
            paint.color = if (style.warm) 0xffe2dcd0.toInt() else 0xff111111.toInt()
            val step = photo.w / 8
            repeat(8) { i ->
                val x = photo.x + (i + .5f) * step
                val half = photo.w * .021f
                val r = photo.w * .013f
                for (y in listOf(photo.y - .044f * photo.w, p.bottom - .037f * photo.w)) {
                    canvas.drawRoundRect(x - half, y - r, x + half, y + r, r * .45f, r * .45f, paint)
                }
            }
        }
    }

    /** A filled ribbon gives the stroke varying pressure without seams between segments. */
    private fun waxPath(box: BoxPx, index: Int): Path {
        val points = waxStroke(index)
        return Path().apply {
            for (side in listOf(1, -1)) {
                for (p in if (side == 1) points else points.asReversed()) {
                    val delta = side * p.pressure * .015f
                    val x = box.x + (p.x + (p.x - .5f) * delta) * box.w
                    val y = box.y + (p.y + (p.y - .5f) * delta * 1.5f) * box.h
                    if (side == 1 && p === points.first()) moveTo(x, y) else lineTo(x, y)
                }
            }
            close()
        }
    }
}
