/* Vora — darkroom contact sheet. GPLv3. */
package com.spectrafilm.app.contactsheet

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.graphics.withSave
import com.spectrafilm.app.AppSettings
import com.spectrafilm.app.ExportFormat
import com.spectrafilm.app.R
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraSmokedGlassSnackbar
import com.spectrafilm.app.VoraSmokedGlassSurface
import com.spectrafilm.app.VoraSmokedGlassTier
import com.spectrafilm.app.openExportedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SheetPill(message: String, action: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    VoraSmokedGlassSurface(modifier.padding(horizontal = 12.dp), VoraSmokedGlassTier.CAPSULE, CircleShape) {
        Row(
            Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 48.dp).padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(message, color = SpektraBrand.onCanvas, fontSize = 13.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Box(Modifier.size(1.dp, 16.dp).background(SpektraBrand.onCanvas.copy(alpha = .2f)))
            Text(action, color = SpektraBrand.cameraAccentAmber, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
internal fun ContactSheetScreen(ids: List<String>, clipped: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val app = context.applicationContext
    val settings = remember(app) { AppSettings.from(app) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val amber = SpektraBrand.cameraAccentAmber
    val messages = remember { SnackbarHostState() }
    var style by remember { mutableStateOf(settings.sheetStyle) }
    var title by rememberSaveable { mutableStateOf("") }
    val editor = rememberSaveable(ids, saver = PrintEditor.Saver) { PrintEditor() }
    val editing = style.scattered && editor.editing
    var marks by rememberSaveable { mutableIntStateOf(0) }
    val date = rememberSaveable { System.currentTimeMillis() }
    var photos by remember(ids) { mutableStateOf<List<SheetPhoto>>(emptyList()) }
    var failed by remember(ids) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var saved by rememberSaveable { mutableStateOf<String?>(null) }

    fun notify(res: Int) {
        saved = null
        scope.launch {
            messages.currentSnackbarData?.dismiss()
            messages.showSnackbar(resources.getString(res))
        }
    }
    LaunchedEffect(saved) {
        if (saved != null) {
            delay(6500)
            saved = null
        }
    }
    LaunchedEffect(clipped) {
        if (clipped) messages.showSnackbar(resources.getString(R.string.cs_first, MAX_FRAMES))
    }
    // Only the ordered IDs key this cache. The render thread may still own a display list
    // when we leave, so let Android retire the preview bitmaps with it.
    LaunchedEffect(ids) {
        try {
            photos = withContext(Dispatchers.IO) { loadSheetPhotos(app, ids) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        } catch (_: OutOfMemoryError) {
            failed = true
        }
    }
    val arrangement = editor.current
    val base = remember(photos, style, arrangement.variant) {
        if (style.scattered && photos.isNotEmpty()) ScatteredPrints(
            photos.map { it.thumbnail.width.toFloat() / it.thumbnail.height }, style, arrangement.variant,
        ) else null
    }
    val renderer = remember(context, photos, style, marks, title, date, arrangement, base) {
        if (photos.isEmpty()) null else ContactSheetRenderer(
            context, photos.map { it.film }, style, marks, title, date,
            arrangement = arrangement, base = base,
        )
    }
    fun save() {
        if (busy || renderer == null) return
        busy = true
        saved = null
        scope.launch {
            try {
                saved = exportSheet(app, renderer, photos).toString()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notify(R.string.cs_failed)
            } catch (_: OutOfMemoryError) {
                notify(R.string.cs_failed)
            } finally {
                busy = false
            }
        }
    }
    val storage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) save() else notify(R.string.editor_toast_storage_permission)
    }
    val back = { if (editing) editor.done() else onBack() }
    BackHandler { if (!busy) back() }
    Box(Modifier.fillMaxSize().background(SpektraBrand.scrim).safeDrawingPadding().imePadding()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back, enabled = !busy) {
                    Icon(SpectraIcons.Back, stringResource(R.string.screen_back), tint = SpektraBrand.onCanvas)
                }
                Text(stringResource(if (editing) R.string.cs_free else R.string.cs_title), color = SpektraBrand.onCanvas, fontSize = 17.sp,
                    fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1)
                if (busy) {
                    CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp), color = amber, strokeWidth = 2.dp)
                } else {
                    TextButton(onClick = {
                        focus.clearFocus()
                        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
                        if (Build.VERSION.SDK_INT <= 28 &&
                            ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED
                        ) storage.launch(permission) else save()
                    }, enabled = renderer != null, colors = ButtonDefaults.textButtonColors(contentColor = amber)) {
                        Text(stringResource(R.string.editor_action_export), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            val preview: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        when {
                            failed -> Text(stringResource(R.string.cs_missing), color = SpektraBrand.onCanvas.copy(alpha = .8f))
                            renderer == null -> CircularProgressIndicator(color = amber)
                            else -> SheetCanvas(renderer, photos, marks, !busy, editor, { focus.clearFocus() }) { index ->
                                focus.clearFocus()
                                marks = marks xor (1 shl index)
                            }
                        }
                        saved?.let { uri ->
                            SheetPill(stringResource(R.string.cs_saved), stringResource(R.string.editor_export_open),
                                Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) {
                                saved = null
                                if (!runCatching { openExportedFile(context, uri, ExportFormat.JPEG.mime) }.getOrDefault(false)) {
                                    notify(R.string.cs_open_failed)
                                }
                            }
                        }
                        SnackbarHost(messages, Modifier.align(Alignment.BottomCenter)) {
                            VoraSmokedGlassSnackbar(it)
                        }
                    }
                    Row(Modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (editing) {
                            Text(stringResource(R.string.cs_gestures), fontSize = 12.sp,
                                color = SpektraBrand.onCanvas.copy(alpha = .72f))
                        } else if (marks != 0) {
                            TextButton(onClick = { marks = 0 }, enabled = !busy) {
                                Text(stringResource(R.string.cs_clear), fontSize = 12.sp, color = amber)
                            }
                        } else if (renderer != null) {
                            Text(stringResource(R.string.cs_hint), color = SpektraBrand.onCanvas.copy(alpha = .55f),
                                fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
                        }
                        if (style.scattered && !editing) {
                            TextButton(onClick = { editor.commit(editor.current.reshuffle()) }, enabled = !busy) {
                                Text(stringResource(R.string.cs_rearrange), fontSize = 12.sp, color = amber)
                            }
                        }
                    }
                }
            }
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                if (editing && renderer != null) {
                    FreeLayoutControls(renderer.layout, editor, !busy, modifier)
                } else {
                    SheetControls(style, title, !busy, modifier,
                        change = { style = it; settings.sheetStyle = it },
                        edit = { title = it },
                        arrange = {
                            focus.clearFocus()
                            style = style.copy(scattered = true)
                            settings.sheetStyle = style
                            editor.editing = true
                        },
                    )
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(bottom = 12.dp)) {
                if (maxWidth > maxHeight && maxWidth > 550.dp) {
                    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                        preview(Modifier.weight(1f).fillMaxHeight())
                        controls(Modifier.width(272.dp))
                    }
                } else {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        preview(Modifier.weight(1f).fillMaxWidth())
                        controls(Modifier.widthIn(max = 500.dp).heightIn(max = this@BoxWithConstraints.maxHeight * .65f))
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetCanvas(
    renderer: ContactSheetRenderer, photos: List<SheetPhoto>, marks: Int,
    enabled: Boolean, editor: PrintEditor, onStart: () -> Unit, toggle: (Int) -> Unit,
) {
    val layout = renderer.layout
    val selected = editor.selected
    val editing = editor.editing && layout.prints != null
    val accent = SpektraBrand.cameraAccentAmber
    BoxWithConstraints(Modifier.aspectRatio(PRINT_WIDTH.toFloat() / layout.printHeight)
        .printGestures(layout, editor, enabled, onStart)) {
        Canvas(Modifier.fillMaxSize()) {
            drawContext.canvas.nativeCanvas.withSave {
                scale(size.width / PRINT_WIDTH, size.height / layout.printHeight)
                renderer.draw(this) { photos[it].thumbnail }
            }
            // Only the editor draws this overlay. It stays visible even for a buried print.
            if (editing) {
                val print = checkNotNull(layout.prints)[selected]
                val k = size.width / PRINT_WIDTH
                val centre = Offset(print.cx * k, print.cy * k)
                rotate(print.angle, centre) {
                    val topLeft = Offset(print.paper.x * k, print.paper.y * k)
                    val extent = Size(print.paper.w * k, print.paper.h * k)
                    drawRect(accent, topLeft, extent, style = Stroke(2.dp.toPx()))
                    drawCircle(accent, 3.dp.toPx(), topLeft)
                    drawCircle(accent, 3.dp.toPx(), topLeft + Offset(extent.width, extent.height))
                }
            }
        }
        // Real switch targets keep TalkBack, keyboard and touch aligned with the printed slots.
        val unit = maxWidth / PRINT_WIDTH
        layout.drawOrder.forEach { i ->
            val print = layout.prints?.get(i)
            val slot = print?.paper ?: layout.slots[i]
            val description = stringResource(if (editing) R.string.cs_select else R.string.cs_toggle, i + 1)
            val start = if (LocalLayoutDirection.current == LayoutDirection.Rtl) PRINT_WIDTH - slot.right else slot.x
            // A rotated print can be wider than the page before rotation.
            Box(Modifier.offset(unit * start, unit * slot.y)
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .size(unit * slot.w, unit * slot.h)
                .then(if (print != null) Modifier.graphicsLayer { rotationZ = print.angle } else Modifier)
                .semantics { contentDescription = description }
                .toggleable(if (editing) selected == i else marks and (1 shl i) != 0, enabled, Role.Checkbox) {
                    if (editing) editor.selected = i else toggle(i)
                })
        }
    }
}

@Composable
private fun SheetControls(
    style: SheetStyle, title: String, enabled: Boolean, modifier: Modifier,
    change: (SheetStyle) -> Unit, edit: (String) -> Unit, arrange: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val amber = SpektraBrand.cameraAccentAmber
    @Composable
    fun RowScope.chip(label: Int, active: Boolean, action: () -> Unit) {
        Box(Modifier.weight(1f).heightIn(min = 42.dp).clip(CircleShape)
            .background(if (active) amber.copy(alpha = .16f) else SpektraBrand.onCanvas.copy(alpha = .045f))
            .toggleable(active, enabled, Role.Switch) { action() }.padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center) {
            Text(stringResource(label), fontSize = 13.sp, color = if (active) amber else SpektraBrand.onCanvas.copy(alpha = .8f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    VoraSmokedGlassSurface(modifier, shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp, 10.dp, 12.dp, 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                chip(R.string.cs_grid, !style.scattered) { change(style.copy(scattered = false)) }
                chip(R.string.cs_scatter, style.scattered) { change(style.copy(scattered = true)) }
                chip(R.string.cs_free, false, arrange)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                chip(R.string.cs_black, !style.warm) { change(style.copy(warm = false)) }
                chip(R.string.cs_warm, style.warm) { change(style.copy(warm = true)) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                chip(R.string.cs_sprockets, style.sprockets) { change(style.copy(sprockets = !style.sprockets)) }
                chip(R.string.cs_ratio, style.originalRatio) { change(style.copy(originalRatio = !style.originalRatio)) }
            }
            BasicTextField(
                value = title,
                onValueChange = { input ->
                    val line = input.filterNot { it.isISOControl() || it == '\u2028' || it == '\u2029' }
                    if (line.codePointCount(0, line.length) <= 32) edit(line)
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(horizontal = 12.dp),
                enabled = enabled, singleLine = true, cursorBrush = SolidColor(amber),
                textStyle = TextStyle(color = SpektraBrand.onCanvas, fontSize = 15.sp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                decorationBox = { field ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (title.isEmpty()) Text(stringResource(R.string.cs_note), fontSize = 14.sp,
                            color = SpektraBrand.onCanvas.copy(alpha = .5f))
                        field()
                    }
                },
            )
        }
    }
}
