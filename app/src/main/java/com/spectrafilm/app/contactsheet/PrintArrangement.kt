/* Vora — reversible, resolution-independent placement of individual prints. GPLv3. */
package com.spectrafilm.app.contactsheet

import java.io.Serializable
import kotlin.math.cos
import kotlin.math.sin

private const val TOP = 220f
private const val SIDE = 32f

/** Centres are relative to the available table, independent of screen pixels and the note. */
internal data class PrintPose(val x: Float, val y: Float, val scale: Float, val angle: Float) : Serializable

internal data class PrintArrangement(
    val variant: Int = 0,
    val poses: Map<Int, PrintPose> = emptyMap(),
    val layers: List<Int>? = null,
) : Serializable {
    fun layer(order: List<Int>, index: Int, front: Boolean): PrintArrangement {
        val others = order - index
        return copy(layers = if (front) others + index else listOf(index) + others)
    }

    fun reset() = PrintArrangement(variant)
    fun reshuffle() = PrintArrangement(variant + 1)
}

/** Store only small numeric snapshots. One continuous gesture or slider drag is one step. */
internal data class ArrangementHistory(
    val current: PrintArrangement = PrintArrangement(),
    val past: List<PrintArrangement> = emptyList(),
    val future: List<PrintArrangement> = emptyList(),
) : Serializable {
    fun commit(next: PrintArrangement) = if (next == current) this
        else ArrangementHistory(next, (past + current).takeLast(32))

    fun undo() = if (past.isEmpty()) this
        else ArrangementHistory(past.last(), past.dropLast(1), future + current)

    fun redo() = if (future.isEmpty()) this
        else ArrangementHistory(future.last(), past + current, future.dropLast(1))
}

private val ScatteredPrints.tableHeight get() = bottom + 36f - TOP

internal fun ScatteredPrints.pose(index: Int, print: LoosePrint): PrintPose =
    PrintPose(print.cx / PRINT_WIDTH, (print.cy - TOP) / tableHeight,
        print.paper.w / prints[index].paper.w, print.angle)

internal fun ScatteredPrints.maxScale(index: Int, angle: Float): Float {
    val rotated = prints[index].copy(angle = angle)
    return minOf(4f, (PRINT_WIDTH / 2f - SIDE) / rotated.halfWidth, tableHeight / 2 / rotated.halfHeight)
}

internal fun ScatteredPrints.place(index: Int, pose: PrintPose): LoosePrint {
    val rotated = prints[index].copy(angle = pose.angle)
    val scale = pose.scale.coerceIn(.3f, maxScale(index, pose.angle))
    val cx = PRINT_WIDTH / 2f
    val cy = TOP + tableHeight / 2
    val roomX = (cx - SIDE - rotated.halfWidth * scale).coerceAtLeast(0f)
    val roomY = (tableHeight / 2 - rotated.halfHeight * scale).coerceAtLeast(0f)
    val x = (pose.x * PRINT_WIDTH).coerceIn(cx - roomX, cx + roomX)
    val y = (TOP + pose.y * tableHeight).coerceIn(cy - roomY, cy + roomY)
    return rotated.transform(scale, x - rotated.cx * scale, y - rotated.cy * scale)
}

/** Apply pinch and twist around the fingers, rather than snapping the print to its centre. */
internal fun ScatteredPrints.adjust(
    index: Int, print: LoosePrint,
    dx: Float = 0f, dy: Float = 0f, zoom: Float = 1f, turn: Float = 0f,
    pivotX: Float = print.cx, pivotY: Float = print.cy,
): PrintPose {
    val old = pose(index, print)
    val raw = (old.angle + turn) % 360f
    val angle = when {
        raw > 180f -> raw - 360f
        raw < -180f -> raw + 360f
        else -> raw
    }
    val scale = (old.scale * zoom).coerceIn(.3f, maxScale(index, angle))
    val radians = Math.toRadians(turn.toDouble())
    val c = cos(radians).toFloat() * scale / old.scale
    val s = sin(radians).toFloat() * scale / old.scale
    val x = pivotX + dx + (print.cx - pivotX) * c - (print.cy - pivotY) * s
    val y = pivotY + dy + (print.cx - pivotX) * s + (print.cy - pivotY) * c
    // Return the clamped pose so reversing at an edge has no dead zone.
    return pose(index, place(index, PrintPose(x / PRINT_WIDTH, (y - TOP) / tableHeight, scale, angle)))
}
