/* Vora — loose prints on the darkroom table. GPLv3. */
package com.spectrafilm.app.contactsheet

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Paper and image share a rotation about the centre of the paper. */
internal data class LoosePrint(val paper: BoxPx, val image: BoxPx, val angle: Float) {
    val cx get() = paper.x + paper.w / 2
    val cy get() = paper.y + paper.h / 2
    private val radians = Math.toRadians(angle.toDouble())
    val halfWidth = ((abs(cos(radians)) * paper.w + abs(sin(radians)) * paper.h) / 2).toFloat()
    val halfHeight = ((abs(cos(radians)) * paper.h + abs(sin(radians)) * paper.w) / 2).toFloat()

    fun transform(scale: Float, dx: Float, dy: Float): LoosePrint {
        fun BoxPx.map() = BoxPx(x * scale + dx, y * scale + dy, w * scale, h * scale)
        return LoosePrint(paper.map(), image.map(), angle)
    }

    fun contains(x: Float, y: Float): Boolean {
        val dx = x - cx
        val dy = y - cy
        return paper.contains(
            cx + (dx * cos(radians) + dy * sin(radians)).toFloat(),
            cy + (dy * cos(radians) - dx * sin(radians)).toFloat(),
        )
    }
}

/** Build staggered piles with independently sized prints. Rotate the entire mount,
 * including its caption. The overall scale reserves the header, note and a safe margin. */
internal class ScatteredPrints(ratios: List<Float>, style: SheetStyle, variant: Int) {
    private val count = ratios.size.also { require(it in 2..MAX_FRAMES) }
    private val across = when (count) {
        2 -> 1
        in 3..7 -> 2
        else -> 3
    }
    private val fit = style.originalRatio
    private val rng = Random(4703 + variant * 131 + count)
    private fun between(low: Float, high: Float) = low + rng.nextFloat() * (high - low)
    val prints: List<LoosePrint>
    val bottom: Int

    init {
        val cols = List(across) { col -> (col until count step across).toList() }
        // Unequal pile widths balance portraits against landscapes. A pair shares one
        // column with opposing offsets, while an odd last print stays with its pile.
        val aspect = ratios.map { if (fit) it.coerceIn(.72f, 1.9f) else 1.5f }
        val lengths = cols.map { col -> col.sumOf { 1.0 / aspect[it] + .12 }.toFloat() }
        val mean = lengths.average().toFloat()
        val mounts = List(count) { i ->
            val col = i % across
            val row = i / across
            val balance = (mean / lengths[col]).coerceIn(.79f, 1.26f)
            val emphasis = if ((row + col + variant) % 2 == 0) 1.08f else .92f
            val w = 1200f * balance * emphasis * between(.95f, 1.055f)
            val h = w / aspect[i]
            val angle = between(3.5f, 11.5f) * if ((col + row + variant) % 2 == 0) -1 else 1
            val rim = w * .036f
            val band = if (style.sprockets) w * .052f else 0f
            val paper = BoxPx(0f, 0f, w + 2 * rim, h + rim + w * .079f + 2 * band)
            LoosePrint(paper, BoxPx(rim, rim + band, w, h), angle)
        }
        val placed = mounts.toMutableList()
        var right = 0f
        cols.forEachIndexed { col, indices ->
            val widest = indices.maxOf { mounts[it].halfWidth }
            val centre = right + widest - if (col == 0) 0f else if (fit) 22f else 265f
            var y = when {
                across == 1 -> 0f
                count == 3 && col == 1 -> between(290f, 465f)
                (col + variant) % 2 == 0 -> 0f
                else -> between(185f, 370f)
            }
            indices.forEachIndexed { row, i ->
                val mount = mounts[i]
                val direction = if ((row + variant) % 2 == 0) -1 else 1
                val offset = when {
                    across == 1 -> direction * between(135f, 225f)
                    fit -> direction * (widest - mount.halfWidth) * between(.45f, 1f)
                    else -> direction * between(20f, 100f)
                }
                val x = centre + offset
                // In original-ratio mode only the unprinted paper edges may overlap.
                if (row > 0) y -= if (fit) 22f else between(180f, 260f)
                placed[i] = mount.transform(1f, x - mount.cx, y + mount.halfHeight - mount.cy)
                y += mount.halfHeight * 2
            }
            right = centre + widest
        }
        val left = placed.minOf { it.cx - it.halfWidth }
        val width = placed.maxOf { it.cx + it.halfWidth } - left
        val height = placed.maxOf { it.cy + it.halfHeight }
        val scale = minOf((PRINT_WIDTH - 176f) / width, 3800f / height)
        val dx = (PRINT_WIDTH - width * scale) / 2 - left * scale
        prints = placed.map { it.transform(scale, dx, 256f) }
        bottom = (256f + height * scale).roundToInt()
    }

    // Higher prints cover the top corners below. The right neighbour lies above the
    // left, keeping the left-aligned edge codes readable. Frame numbers never change.
    val drawOrder = ratios.indices.sortedWith(compareBy<Int> { it % across }.thenByDescending { it / across })
}
