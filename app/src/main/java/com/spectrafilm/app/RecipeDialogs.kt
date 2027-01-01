/* Vora — recipe exchange in the existing darkroom glass. GPLv3. */
package com.spectrafilm.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import com.spectrafilm.app.contactsheet.decodeSheetPhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun RecipeDialog(
    title: Int,
    busy: Boolean,
    messages: SnackbarHostState,
    dismiss: () -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    VoraSmokedGlassDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp), content = body)
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                SnackbarHost(messages) { VoraSmokedGlassSnackbar(it) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = SpektraBrand.cameraAccentAmber)
                TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.tool_close)) }
            }
        },
    )
}

@Composable
private fun RecipeAction(label: Int, enabled: Boolean = true, action: () -> Unit) {
    FilledTonalButton(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = SpektraBrand.cameraAccentAmber.copy(alpha = .14f),
            contentColor = SpektraBrand.cameraAccentAmber,
        )) { Text(stringResource(label)) }
}

@Composable
internal fun RecipeShareDialog(
    initial: FilmRecipe,
    photo: Bitmap? = null,
    source: Uri? = null,
    dismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    fun notify(id: Int) {
        messages.currentSnackbarData?.dismiss()
        scope.launch { messages.showSnackbar(resources.getString(id)) }
    }
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var author by rememberSaveable { mutableStateOf(initial.author) }
    var warm by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val valid = CustomPresetRules.validateName(name) is CustomPresetNameValidation.Valid &&
        RecipeCodec.validLabel(name) && RecipeCodec.validLabel(author)
    val recipe = initial.copy(name = name.trim(), author = author.trim())
    var card by remember { mutableStateOf<RecipeCard?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    // The editor owns and may retire its preview. Keep a bounded independent copy.
    var loadingCover by remember(photo, source) { mutableStateOf(photo != null || source != null) }
    val cover by produceState<Bitmap?>(null, photo, source) {
        value = withContext(Dispatchers.IO) {
            try {
                if (photo != null && !photo.isRecycled) {
                    val factor = minOf(1f, 2048f / maxOf(photo.width, photo.height))
                    if (factor == 1f) photo.copy(Bitmap.Config.ARGB_8888, false)
                    else photo.scale((photo.width * factor).toInt().coerceAtLeast(1),
                        (photo.height * factor).toInt().coerceAtLeast(1), true)
                } else source?.let { decodeSheetPhoto(ctx, it, 2048) }
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
        loadingCover = false
    }
    LaunchedEffect(recipe, warm, cover, valid, loadingCover) {
        card = null
        if (!valid || loadingCover) return@LaunchedEffect
        delay(100)
        try {
            val (next, bitmap) = withContext(Dispatchers.Default) {
                val next = RecipeCard(recipe, warm, cover)
                next to next.render(ctx, 896)
            }
            preview = bitmap
            card = next
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            notify(R.string.recipe_card_error)
        } catch (_: OutOfMemoryError) {
            notify(R.string.recipe_card_error)
        }
    }

    fun publish(gallery: Boolean) {
        val current = card ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val uri = current.publish(ctx, gallery)
                if (gallery) notify(R.string.cs_saved) else {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        clipData = ClipData.newRawUri(null, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, resources.getString(R.string.recipe_send)))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notify(R.string.recipe_card_error)
            } catch (_: OutOfMemoryError) {
                notify(R.string.recipe_card_error)
            } finally {
                busy = false
            }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) publish(true) else notify(R.string.editor_toast_storage_permission)
    }
    RecipeDialog(R.string.recipe_share, busy, messages, dismiss) {
        preview?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 294.dp).aspectRatio(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            listOf(false, true).forEach { paper ->
                FilterChip(selected = warm == paper, enabled = !busy, onClick = { warm = paper },
                    label = { Text(stringResource(if (paper) R.string.cs_warm else R.string.cs_black)) })
            }
        }
        OutlinedTextField(name, { if (it.length <= CUSTOM_PRESET_NAME_MAX_LEN) name = it },
            Modifier.fillMaxWidth(), enabled = !busy, singleLine = true, isError = !valid,
            label = { Text(stringResource(R.string.recipe_name)) })
        if (!valid) Text(stringResource(R.string.recipe_invalid_name), color = MaterialTheme.colorScheme.error)
        OutlinedTextField(author, { if (it.length <= RecipeCodec.MAX_AUTHOR) author = it },
            Modifier.fillMaxWidth(), enabled = !busy, singleLine = true,
            label = { Text(stringResource(R.string.recipe_author)) })
        val ready = !busy && valid && card != null
        RecipeAction(R.string.recipe_save, ready) {
            val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (Build.VERSION.SDK_INT < 29 && ContextCompat.checkSelfPermission(ctx, write) != PackageManager.PERMISSION_GRANTED) {
                permission.launch(write)
            } else publish(true)
        }
        RecipeAction(R.string.recipe_send, ready) { publish(false) }
        RecipeAction(R.string.recipe_copy, ready) {
            val code = card?.code ?: return@RecipeAction
            val copied = runCatching {
                requireNotNull(ctx.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText(name, code))
            }
            notify(if (copied.isSuccess) R.string.recipe_copied else R.string.recipe_card_error)
        }
    }
}

@Composable
internal fun RecipeImportButton() {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Text(stringResource(R.string.recipe_import), color = SpektraBrand.cameraAccentAmber)
    }
    if (open) RecipeImportDialog(dismiss = { open = false })
}

private fun RecipeRead.Error.message() = when (this) {
    RecipeRead.Error.NOT_VORA -> R.string.recipe_none
    RecipeRead.Error.VERSION -> R.string.recipe_version
    RecipeRead.Error.DAMAGED -> R.string.recipe_damaged
    RecipeRead.Error.INVALID -> R.string.recipe_invalid
    RecipeRead.Error.MISSING -> R.string.recipe_missing
}

@Composable
internal fun RecipeImportDialog(
    incoming: FilmRecipe? = null,
    editPhoto: (() -> Unit)? = null,
    dismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val app = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    var recipe by remember(incoming) { mutableStateOf(incoming) }
    var conflict by remember { mutableStateOf<CustomPreset?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    var paste by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    fun notify(id: Int) {
        messages.currentSnackbarData?.dismiss()
        scope.launch { messages.showSnackbar(resources.getString(id)) }
    }
    fun read(block: suspend () -> RecipeRead) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                when (val result = block()) {
                    is RecipeRead.Valid -> {
                        messages.currentSnackbarData?.dismiss()
                        recipe = result.recipe
                    }
                    is RecipeRead.Error -> notify(result.message())
                }
            } finally {
                busy = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) read { RecipeQr.scan(ctx, uri) }
    }

    fun save(item: FilmRecipe, copy: Boolean = false, replace: CustomPreset? = null) {
        if (busy || saved) return
        busy = true
        scope.launch {
            try {
                val container = app.appContainer
                when (val result = container.customPresets.importRecipe(item, copy, replace)) {
                    is CustomPresetSaveResult.NameConflict -> conflict = result.existing
                    is CustomPresetSaveResult.InvalidName -> notify(R.string.recipe_invalid_name)
                    is CustomPresetSaveResult.Saved -> {
                        container.processScope.launch {
                            CustomPresetLutCache.getOrBakeViewfinderLut(app, result.preset)
                        }
                        saved = true
                        notify(R.string.recipe_success)
                        delay(1100)
                        dismiss()
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notify(R.string.recipe_failed)
            } finally {
                busy = false
            }
        }
    }
    val item = recipe
    val title = when {
        conflict != null -> R.string.recipe_conflict
        item != null -> R.string.recipe_found
        else -> R.string.recipe_import
    }
    RecipeDialog(title, busy, messages, dismiss) {
        if (item != null) {
            Text(item.name, style = MaterialTheme.typography.titleLarge, color = SpektraBrand.cameraAccentAmber)
            Text(item.byline())
            Text(item.summary(ctx))
            if (conflict != null) {
                RecipeAction(R.string.recipe_duplicate, !busy) { save(item, copy = true) }
                RecipeAction(R.string.recipe_replace, !busy) { save(item, replace = conflict) }
            } else {
                RecipeAction(R.string.recipe_add, !busy) { save(item) }
            }
            if (editPhoto != null) RecipeAction(R.string.recipe_edit, !busy, editPhoto)
        } else {
            RecipeAction(R.string.recipe_pick, !busy) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            RecipeAction(R.string.recipe_paste, !busy) {
                paste = true
                val clip = runCatching { ctx.getSystemService(ClipboardManager::class.java)?.primaryClip }.getOrNull()
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).text?.let { text = it.take(65536).toString() }
                }
            }
            if (paste) {
                OutlinedTextField(text, { text = it.take(65536) }, Modifier.fillMaxWidth(), enabled = !busy,
                    maxLines = 5, label = { Text(stringResource(R.string.recipe_input)) })
                RecipeAction(R.string.recipe_read, !busy && text.isNotBlank()) {
                    val message = text
                    read { withContext(Dispatchers.Default) { decodeRecipe(ctx, message) } }
                }
            }
        }
    }
}
