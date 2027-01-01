/* Vora — contact sheet geometry in print pixels. GPLv3. */
package com.spectrafilm.app.contactsheet

import com.spectrafilm.app.watermark.WatermarkMetadataFormatter
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

internal const val MAX_FRAMES = 12
internal const val PRINT_WIDTH = 2800
internal const val MARGIN = 112f
internal const val EDGE_HEIGHT = 86f

internal data class SheetStyle(
    val warm: Boolean = false,
    val sprockets: Boolean = false,
    val originalRatio: Boolean = false,
    val scattered: Boolean = false,
)

internal data class SheetNote(val text: String) {
    val systemFont = WatermarkMetadataFormatter.containsCjk(text)
    val spacing = if (systemFont) 0f else .012f
    val size = 100f * if (systemFont) .96f else 1f
}

internal data class BoxPx(val x: Float, val y: Float, val w: Float, val h: Float) {
    val right get() = x + w
    val bottom get() = y + h
    fun contains(px: Float, py: Float) = px in x..right && py in y..bottom

    /** Fit and fill share a centre. Only fill needs clipping to the slot. */
    fun image(width: Int, height: Int, fit: Boolean): BoxPx {
        require(width > 0 && height > 0)
        val sx = w / width
        val sy = h / height
        val scale = if (fit) minOf(sx, sy) else maxOf(sx, sy)
        val dw = width * scale
        val dh = height * scale
        return BoxPx(x + (w - dw) / 2, y + (h - dh) / 2, dw, dh)
    }
}

internal class SheetLayout(
    count: Int, sprockets: Boolean, title: String,
    val scatter: ScatteredPrints? = null,
    arrangement: PrintArrangement = PrintArrangement(),
) {
    val columns = when (count) {
        2 -> 1
        in 3..6 -> 2
        in 7..MAX_FRAMES -> 3
        else -> throw IllegalArgumentException("Invalid frame count: $count")
    }
    val rows = (count + columns - 1) / columns
    val note = SheetNote(title.trim())
    private val gutter = 52f
    private val band = if (sprockets) 68f else 0f
    private val width = (PRINT_WIDTH - 2 * MARGIN - gutter * (columns - 1)) / columns
    private val height = width * 2 / 3
    private val pitch = 2 * band + height + EDGE_HEIGHT + 36f
    private fun rowTop(row: Int) = 232f + row * pitch
    val prints = scatter?.let { base ->
        base.prints.mapIndexed { i, print -> arrangement.poses[i]?.let { base.place(i, it) } ?: print }
    }
    val slots = prints?.map { it.image } ?: List(count) { i ->
        BoxPx(MARGIN + (i % columns) * (width + gutter), rowTop(i / columns) + band, width, height)
    }
    val holes = buildList {
        if (sprockets && scatter == null) {
            // Eight perforations per 135 frame, continuous even on a partially filled last strip.
            val step = (PRINT_WIDTH - 2 * MARGIN) / (columns * 8)
            val holeWidth = min(52f, step * .42f)
            repeat(rows) { row ->
                val top = rowTop(row)
                repeat(columns * 8) { i ->
                    val x = MARGIN + step * (i + .5f) - holeWidth / 2
                    add(BoxPx(x, top + 14f, holeWidth, 34f))
                    add(BoxPx(x, top + band + height + EDGE_HEIGHT + 14f, holeWidth, 34f))
                }
            }
        }
    }
    val drawOrder = if (scatter == null) slots.indices.toList() else arrangement.layers ?: scatter.drawOrder
    val printHeight = if (scatter == null) {
        (rowTop(rows) + if (note.text.isEmpty()) 34f else 171f).roundToInt()
    } else scatter.bottom + if (note.text.isEmpty()) 100 else 220

    fun hit(x: Float, y: Float) = drawOrder.lastOrNull { i ->
        prints?.get(i)?.contains(x, y) ?: slots[i].contains(x, y)
    } ?: -1
}

internal data class WaxPoint(val x: Float, val y: Float, val pressure: Float)

/** One overrun past the start with a drifting radius so the two tapered ends cross.
 * Never seed from time, bitmap dimensions or viewport size. */
internal fun waxStroke(index: Int): List<WaxPoint> {
    val random = Random(135_000 + index)
    val start = random.nextDouble(-2.35, -1.05)
    val phase = random.nextDouble(0.0, 2 * PI)
    val tilt = random.nextDouble(-.085, .055)
    return List(181) { i ->
        val t = i / 180.0
        val a = start + t * (2 * PI + .66)
        val radius = .47 + .012 * sin(a * 3 + phase) + .009 * cos(a * 5 - phase) +
            .013 * sin(t * 10) + .018 * (t - .5) + random.nextDouble(-.002, .002)
        val dx = radius * cos(a)
        val dy = .965 * radius * sin(a) + tilt * dx
        val pressure = (.95 + .21 * sin(4 * a) + random.nextDouble(-.14, .14)) *
            min(1.0, .25 + min(t, 1 - t) * 15)
        WaxPoint((.5 + dx).toFloat(), (.5 + dy).toFloat(), pressure.toFloat())
    }
}
