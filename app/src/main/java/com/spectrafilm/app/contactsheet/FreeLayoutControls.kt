/* Vora — gesture handling and controls for the print table. GPLv3. */
package com.spectrafilm.app.contactsheet

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.R
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraSmokedGlassSurface
import kotlin.math.roundToInt

@Stable
internal class PrintEditor(
    history: ArrangementHistory = ArrangementHistory(), selected: Int = 0, editing: Boolean = false,
) {
    var history by mutableStateOf(history)
        private set
    var selected by mutableIntStateOf(selected)
    var editing by mutableStateOf(editing)
    private var pending by mutableStateOf<PrintArrangement?>(null)
    val current get() = pending ?: history.current

    fun preview(index: Int, pose: PrintPose) {
        selected = index
        pending = current.copy(poses = current.poses + (index to pose))
    }

    fun commit(next: PrintArrangement = current) {
        history = history.commit(next)
        pending = null
    }

    fun undo() { commit(); history = history.undo() }
    fun redo() { history = history.redo() }
    fun done() { commit(); editing = false }

    companion object {
        val Saver = listSaver<PrintEditor, Any>(
            save = { listOf(it.history.commit(it.current), it.selected, it.editing) },
            restore = { PrintEditor(it[0] as ArrangementHistory, it[1] as Int, it[2] as Boolean) },
        )
    }
}

/** Observe before the individual tap targets. Once slop is crossed, consume movement so
 * a drag cannot accidentally add a wax mark. Keep the first hit even across overlaps. */
@Composable
internal fun Modifier.printGestures(
    layout: SheetLayout, editor: PrintEditor, enabled: Boolean, onStart: () -> Unit,
): Modifier {
    val base = layout.scatter ?: return this
    val latest by rememberUpdatedState(layout)
    val start by rememberUpdatedState(onStart)
    if (!enabled) return this
    return pointerInput(base, editor) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val sx = PRINT_WIDTH.toFloat() / size.width
            val sy = latest.printHeight.toFloat() / size.height
            val index = latest.hit(down.position.x * sx, down.position.y * sy)
            if (index < 0) return@awaitEachGesture
            var frame = checkNotNull(latest.prints)[index]
            var dragging = false
            var motion = Offset.Zero
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pan = event.calculatePan()
                    motion += pan
                    val multiple = event.changes.count { it.pressed } > 1
                    val begin = !dragging && (multiple || motion.getDistance() > viewConfiguration.touchSlop)
                    if (begin) {
                        start()
                        dragging = true
                        editor.selected = index
                    }
                    if (dragging) {
                        val delta = if (begin) motion else pan
                        val pivot = event.calculateCentroid(useCurrent = false)
                        val zoom = event.calculateZoom()
                        val turn = event.calculateRotation()
                        if (pivot != Offset.Unspecified && zoom.isFinite() && turn.isFinite() &&
                            (delta != Offset.Zero || zoom != 1f || turn != 0f)
                        ) {
                            val pose = base.adjust(index, frame, delta.x * sx, delta.y * sy, zoom, turn,
                                pivot.x * sx, pivot.y * sy)
                            frame = base.place(index, pose)
                            editor.preview(index, pose)
                        }
                        event.changes.forEach { it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            } finally {
                if (dragging) {
                    editor.commit()
                    editor.editing = true
                }
            }
        }
    }
}

@Composable
internal fun FreeLayoutControls(
    layout: SheetLayout, editor: PrintEditor, enabled: Boolean, modifier: Modifier,
) {
    val base = checkNotNull(layout.scatter)
    val i = editor.selected
    val order = layout.drawOrder
    val frame = checkNotNull(layout.prints)[i]
    val scale = frame.paper.w / base.prints[i].paper.w
    val amber = SpektraBrand.cameraAccentAmber
    val white = SpektraBrand.onCanvas
    val list = rememberLazyListState()
    LaunchedEffect(i) {
        if (list.layoutInfo.visibleItemsInfo.none { it.index == i && it.offset >= 0 &&
                it.offset + it.size <= list.layoutInfo.viewportEndOffset }) list.scrollToItem(i)
    }
    @Composable
    fun action(label: Int, available: Boolean = true, accent: Boolean = false, click: () -> Unit) {
        TextButton(
            onClick = click, enabled = enabled && available, contentPadding = PaddingValues(horizontal = 7.dp),
            modifier = Modifier.defaultMinSize(minWidth = 44.dp).height(42.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = if (accent) amber else white,
                disabledContentColor = white.copy(alpha = .32f)),
        ) { Text(stringResource(label), fontSize = 13.sp, maxLines = 1) }
    }
    @Composable
    fun adjustment(label: Int, value: Float, range: ClosedFloatingPointRange<Float>, readout: String, apply: (Float) -> Unit) {
        val description = stringResource(label)
        Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(description, fontSize = 12.sp, color = white)
            Slider(
                value = value.coerceIn(range), valueRange = range, enabled = enabled,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = description },
                onValueChange = apply, onValueChangeFinished = { editor.commit() },
                colors = SliderDefaults.colors(thumbColor = amber, activeTrackColor = amber,
                    inactiveTrackColor = white.copy(alpha = .16f)),
            )
            Text(readout, color = amber, fontSize = 12.sp, modifier = Modifier.width(46.dp), maxLines = 1)
        }
    }
    VoraSmokedGlassSurface(modifier, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)) {
            LazyRow(state = list, modifier = Modifier.fillMaxWidth().height(42.dp)) {
                items(order.size) { n ->
                    TextButton(
                        enabled = enabled, onClick = { editor.commit(); editor.selected = n },
                        modifier = Modifier.width(52.dp), contentPadding = PaddingValues(0.dp),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = if (n == i) amber else white.copy(alpha = .65f),
                            containerColor = if (n == i) amber.copy(alpha = .16f) else androidx.compose.ui.graphics.Color.Transparent,
                        ),
                    ) { Text(stringResource(R.string.cs_number, n + 1), fontSize = 13.sp) }
                }
            }
            adjustment(R.string.cs_scale, scale, .3f..base.maxScale(i, frame.angle),
                stringResource(R.string.cs_percent, (scale * 100).roundToInt())) {
                editor.preview(i, base.adjust(i, frame, zoom = it / scale))
            }
            adjustment(R.string.cs_rotation, frame.angle, -180f..180f,
                stringResource(R.string.cs_degrees, frame.angle.roundToInt())) {
                editor.preview(i, base.adjust(i, frame, turn = it - frame.angle))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                action(R.string.cs_front, order.last() != i) { editor.commit(editor.current.layer(order, i, true)) }
                action(R.string.cs_back, order.first() != i) { editor.commit(editor.current.layer(order, i, false)) }
                action(R.string.cs_straighten, frame.angle != 0f) {
                    editor.commit(editor.current.copy(poses = editor.current.poses +
                        (i to base.adjust(i, frame, turn = -frame.angle))))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { editor.undo() }, enabled = enabled && editor.history.past.isNotEmpty()) {
                    Icon(SpectraIcons.Undo, stringResource(R.string.cs_undo))
                }
                IconButton(onClick = { editor.redo() }, enabled = enabled && editor.history.future.isNotEmpty()) {
                    Icon(SpectraIcons.Redo, stringResource(R.string.cs_redo))
                }
                Spacer(Modifier.weight(1f))
                action(R.string.cs_reset, editor.current != editor.current.reset()) { editor.commit(editor.current.reset()) }
                action(R.string.cs_done, accent = true) { editor.done() }
            }
        }
    }
}
