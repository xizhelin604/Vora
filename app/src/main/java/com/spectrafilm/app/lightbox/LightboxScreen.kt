/*
 * Spektrafilm for Android — Module 2 darkroom Lightbox home screen. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Always-dark restrained darkroom contact sheet:
 * - Date-grouped reverse-chronological grid (with instant flat reverse-chronological view toggle)
 * - Live developing progress overlay (circular ring + progress bar + stage label)
 * - Crisp RAW / JPG format badges on every frame card
 * - Top bar external import entry via ACTION_OPEN_DOCUMENT (wildcard MIME, single & batch, zero hardcoded suffixes)
 * - Prominent bottom-right floating camera button for one-tap entry into Module 1 CameraScreen
 * - Tap ready frame -> opens existing EditorScreen (Module 3 single-dial editor comes next)
 * - Tap failed frame -> clear Chinese error dialog with Retry / Remove; never crashes
 */
package com.spectrafilm.app.lightbox

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.core.content.ContextCompat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectrafilm.app.AppSettings
import com.spectrafilm.app.DropdownGroup
import com.spectrafilm.app.ImportedBatch
import com.spectrafilm.app.contactsheet.ContactSheetScreen
import com.spectrafilm.app.contactsheet.MAX_FRAMES
import com.spectrafilm.app.contactsheet.SheetPill
import com.spectrafilm.app.EngineHolder
import com.spectrafilm.app.ExportFormat
import com.spectrafilm.app.FrameSpec
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainGlassButton
import com.spectrafilm.app.GrainGlassDropdownMenu
import com.spectrafilm.app.GrainGlassDropdownMenuItem
import com.spectrafilm.app.GrainGlassSnackbar
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.ParamsState
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraSmokedGlassDialog
import com.spectrafilm.app.VoraSmokedGlassSnackbar
import com.spectrafilm.app.VoraSmokedGlassTier
import com.spectrafilm.app.StockCatalog
import com.spectrafilm.app.VoraExportFramePrefs
import com.spectrafilm.app.VoraExportFrameSheet
import com.spectrafilm.app.rememberVoraWatermarkMetadata
import com.spectrafilm.app.watermark.WatermarkConfig
import com.spectrafilm.app.toGroups
import com.spectrafilm.app.voraSmokedGlass
import com.spectrafilm.app.camera.CameraDevelopQueue
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.camera.PhotoOrigin
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Forces light-on-dark system status/navigation bar icons while a darkroom screen
 * (Lightbox, Camera, or Editor) is visible, regardless of the phone's Light/Dark system setting.
 *
 * Intentionally does NOT restore a stale `prevStatus` in `onDispose`: during NavDisplay
 * transitions between sibling darkroom screens (e.g. Lightbox -> Camera), the departing screen's
 * `onDispose` fires AFTER the arriving screen's `DisposableEffect`, which previously flipped the
 * Camera status bar back to dark text (`isAppearanceLightStatusBars = true`).
 */
@Composable
internal fun DarkSystemBars() {
    val view = LocalView.current
    SideEffect {
        val window = view.context.findActivityOrNull()?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }
    DisposableEffect(view) {
        val window = view.context.findActivityOrNull()?.window
        if (window == null) return@DisposableEffect onDispose { }
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        onDispose { }
    }
}

private fun Context.findActivityOrNull(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return null
}

/**
 * Bounded in-memory LRU cache (~24 MB) for decoded 512px Lightbox thumbnails so scrolling
 * stays 60/120fps without main-thread disk I/O or repeated Bitmap allocations.
 * Keys incorporate the file path, active render configuration hash (preset + baselineVersion +
 * sidecar recipe), and record revision so parameter updates never serve stale bitmaps.
 */
internal object LightboxThumbCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun cacheKey(path: String, renderConfigHash: String, revision: Long): String =
        "$path|$renderConfigHash|$revision"

    fun get(key: String): Bitmap? = cache.get(key)?.takeIf { !it.isRecycled }

    fun put(key: String, bmp: Bitmap) {
        if (!bmp.isRecycled) cache.put(key, bmp)
    }

    fun evict(path: String?) {
        if (path.isNullOrEmpty()) return
        cache.remove(path)
        val prefix = "$path|"
        for (key in cache.snapshot().keys) {
            if (key.startsWith(prefix)) cache.remove(key)
        }
    }

    fun clearAll() {
        cache.evictAll()
    }
}

@Composable
internal fun LightboxScreen(
    importedBatch: ImportedBatch?,
    onBatchLocated: () -> Unit,
    onOpenCamera: () -> Unit,
    onOpenPhoto: (record: CapturedPhotoRecord, allReadyInOrder: List<CapturedPhotoRecord>) -> Unit,
    onOpenFolderLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    DarkSystemBars()

    val context = LocalContext.current
    val resources = LocalResources.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val cacheRevision by com.spectrafilm.app.StorageManager.cacheRevision.collectAsStateWithLifecycle()
    LaunchedEffect(appContext, cacheRevision) {
        CaptureFilmRoll.ensureLoaded(appContext)
        CameraDevelopQueue.reconcileStaleThumbnails(appContext)
    }

    val records by CaptureFilmRoll.records.collectAsStateWithLifecycle()
    val queueState by CameraDevelopQueue.uiState.collectAsStateWithLifecycle()
    val batchExportProgress by LightboxBatchExportController.progress.collectAsStateWithLifecycle()
    val importProgress by ExternalImportController.progress.collectAsStateWithLifecycle()
    val importCompletedResult by ExternalImportController.completedResult.collectAsStateWithLifecycle()
    val importingFiles = importProgress != null && !importProgress!!.finished
    var failedDialogRecord by remember { mutableStateOf<CapturedPhotoRecord?>(null) }

    // Multi-select management state (ordered list preserves first-selected photo for recipe sync).
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var batchEditOpen by remember { mutableStateOf(false) }
    var batchEditApplying by remember { mutableStateOf(false) }
    var batchDeleteConfirmOpen by remember { mutableStateOf(false) }
    var batchDeleting by remember { mutableStateOf(false) }
    var batchExportSheetOpen by remember { mutableStateOf(false) }
    var batchExportWatermark by remember { mutableStateOf(WatermarkConfig.DEFAULT) }
    var pendingExportAfterPerm by remember { mutableStateOf<Pair<List<CapturedPhotoRecord>, WatermarkConfig>?>(null) }

    // Lazily load full 25-film / 9-paper catalog once when the batch edit sheet is opened.
    var filmGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }
    var printGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }
    LaunchedEffect(batchEditOpen) {
        if (!batchEditOpen || filmGroups.isNotEmpty()) return@LaunchedEffect
        val (films, prints) = withContext(Dispatchers.IO) {
            val profiles = runCatching { EngineHolder.get(appContext).listProfiles() }
                .getOrDefault(emptyList())
            StockCatalog.optionsFor(appContext, profiles, forFilm = true).toGroups() to
                StockCatalog.optionsFor(appContext, profiles, forFilm = false).toGroups()
        }
        filmGroups = films
        printGroups = prints
    }

    // Keep selectedIds synced with live film-roll records and exit selection if the roll empties.
    LaunchedEffect(records) {
        val validIds = records.mapTo(HashSet()) { it.id }
        val pruned = selectedIds.filter { it in validIds }
        if (pruned.size != selectedIds.size) {
            selectedIds = pruned
        }
        if (records.isEmpty() && selectionMode) {
            selectionMode = false
            selectedIds = emptyList()
            batchEditOpen = false
            batchExportSheetOpen = false
            batchDeleteConfirmOpen = false
        }
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedIds = emptyList()
        batchEditOpen = false
        batchExportSheetOpen = false
        batchDeleteConfirmOpen = false
    }

    fun toggleRecordSelection(recordId: String) {
        GrainHaptics.selectionTick(context)
        selectedIds = if (recordId in selectedIds) {
            selectedIds.filterNot { it == recordId }
        } else {
            selectedIds + recordId
        }
    }

    // Back press exits batch edit / export sheet / multi-select mode before leaving the Lightbox or App.
    BackHandler(enabled = selectionMode || batchEditOpen || batchExportSheetOpen || batchDeleteConfirmOpen) {
        when {
            batchDeleteConfirmOpen && !batchDeleting -> batchDeleteConfirmOpen = false
            batchExportSheetOpen -> batchExportSheetOpen = false
            batchEditOpen && !batchEditApplying -> batchEditOpen = false
            selectionMode && !batchEditApplying && !batchDeleting -> exitSelectionMode()
        }
    }

    val recordById = remember(records) { records.associateBy { it.id } }
    val selectedRecordsInOrder = remember(selectedIds, recordById) {
        selectedIds.mapNotNull { recordById[it] }
    }
    val selectedIdSet = remember(selectedIds) { selectedIds.toHashSet() }

    // Surface background develop failures concisely without crashing or leaving silent errors.
    LaunchedEffect(queueState.lastError) {
        val err = queueState.lastError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = err,
            duration = SnackbarDuration.Long,
        )
        CameraDevelopQueue.clearLastError()
    }

    // Surface batch export completion / cancellation summary and auto-exit multi-select mode.
    LaunchedEffect(batchExportProgress?.finished, batchExportProgress?.cancelled) {
        val prog = batchExportProgress ?: return@LaunchedEffect
        if (!prog.finished) return@LaunchedEffect
        val message = when {
            prog.cancelled && prog.succeededCount > 0 ->
                resources.getString(R.string.lightbox_batch_export_cancelled_partial, prog.succeededCount)
            prog.cancelled ->
                resources.getString(R.string.lightbox_batch_export_cancelled)
            prog.failedCount > 0 && prog.succeededCount > 0 ->
                resources.getString(
                    R.string.lightbox_batch_export_done_with_failures,
                    prog.succeededCount,
                    prog.failedCount,
                )
            prog.failedCount > 0 ->
                resources.getString(R.string.lightbox_batch_export_all_failed, prog.failedCount)
            else ->
                resources.getString(R.string.lightbox_batch_export_done, prog.succeededCount)
        }
        LightboxBatchExportController.acknowledgeFinished()
        exitSelectionMode()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            duration = if (prog.failedCount > 0) SnackbarDuration.Long else SnackbarDuration.Short,
        )
    }

    fun launchSerialBatchExport(targets: List<CapturedPhotoRecord>, watermark: WatermarkConfig) {
        if (targets.isEmpty()) return
        when (LightboxBatchExportController.start(appContext, targets, watermarkConfig = watermark)) {
            LightboxBatchExportStart.STARTED -> Unit
            LightboxBatchExportStart.BUSY -> {
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(resources.getString(R.string.lightbox_batch_export_busy))
                }
            }
            LightboxBatchExportStart.EMPTY -> Unit
        }
    }

    val legacyStoragePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingExportAfterPerm
        pendingExportAfterPerm = null
        if (granted && pending != null) {
            launchSerialBatchExport(pending.first, pending.second)
        } else if (!granted) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(resources.getString(R.string.editor_toast_storage_permission))
            }
        }
    }

    fun requestBatchExport(targets: List<CapturedPhotoRecord>, watermark: WatermarkConfig) {
        if (targets.isEmpty()) return
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingExportAfterPerm = targets to watermark
            runCatching {
                legacyStoragePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }.onFailure {
                pendingExportAfterPerm = null
            }
            return
        }
        launchSerialBatchExport(targets, watermark)
    }

    fun executeBatchEdit(action: LightboxBatchEditAction) {
        val targets = selectedRecordsInOrder
        if (targets.isEmpty() || batchEditApplying) return
        batchEditApplying = true
        scope.launch {
            try {
                val updatedCount = LightboxBatchSidecarEditor.applyToRecords(
                    context = appContext,
                    records = targets,
                    action = action,
                )
                batchEditOpen = false
                exitSelectionMode()
                if (updatedCount > 0) {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(
                        message = resources.getString(R.string.lightbox_batch_edit_done, updatedCount),
                        duration = SnackbarDuration.Short,
                    )
                }
            } catch (t: Throwable) {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(
                    message = "批量更新配方失败：${t.message ?: "请重试"}",
                    duration = SnackbarDuration.Long,
                )
            } finally {
                batchEditApplying = false
            }
        }
    }

    // Surface external batch import completion / cancellation summary.
    LaunchedEffect(importCompletedResult?.id) {
        val done = importCompletedResult ?: return@LaunchedEffect
        val summary = done.summary
        ExternalImportController.acknowledgeFinished(done.id)
        summary.toUserMessage()?.let { msg ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = msg,
                duration = if (summary.rejectedReasons.isNotEmpty() || summary.truncatedCount > 0) {
                    SnackbarDuration.Long
                } else {
                    SnackbarDuration.Short
                },
            )
        }
    }

    fun startExternalImport(uris: List<Uri>) {
        if (uris.isEmpty()) return
        when (ExternalImportController.start(appContext, uris)) {
            ExternalImportStart.STARTED -> Unit
            ExternalImportStart.BUSY -> {
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(resources.getString(R.string.lightbox_import_busy))
                }
            }
            ExternalImportStart.EMPTY -> Unit
        }
    }

    // Fallback document picker via ACTION_OPEN_DOCUMENT with MIME "*/*" (zero hardcoded extensions).
    // Covers OEM ROMs where Photo Picker hides/greys DNG or rare camera RAWs (ARW/CR3/NEF/RAF/RW2).
    val openDocumentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        startExternalImport(uris)
    }

    val launchDocumentImport = {
        runCatching {
            openDocumentPicker.launch(arrayOf("*/*"))
        }.onFailure { err ->
            scope.launch {
                snackbarHostState.showSnackbar("无法打开系统文件选择器：${err.message ?: "未知错误"}")
            }
        }
        Unit
    }

    // Primary import entry: system Photo Picker (PickMultipleVisualMedia / ACTION_PICK_IMAGES)
    // with explicit max-items cap. If the user dismisses empty (e.g. DNG/RAW hidden on an OEM ROM),
    // offer an immediate one-tap fallback to ACTION_OPEN_DOCUMENT.
    val photoPickerMaxItems = remember(appContext) {
        ExternalPhotoImporter.resolveSystemPhotoPickerMaxItems(appContext)
    }
    val openPhotoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = photoPickerMaxItems),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            startExternalImport(uris)
        } else {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val action = snackbarHostState.showSnackbar(
                    message = resources.getString(R.string.lightbox_import_picker_fallback_prompt),
                    actionLabel = resources.getString(R.string.lightbox_import_picker_fallback_action),
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
                if (action == SnackbarResult.ActionPerformed) {
                    launchDocumentImport()
                }
            }
        }
    }

    val launchImport = {
        if (ExternalPhotoImporter.isSystemPhotoPickerAvailable(context)) {
            runCatching {
                openPhotoPicker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            }.onFailure {
                // Seamless fallback when OEM Photo Picker throws or cannot resolve.
                launchDocumentImport()
            }
        } else {
            launchDocumentImport()
        }
        Unit
    }

    val sections = remember(records) { LightboxGrouping.groupByDate(records) }
    val orderedSelectableIds = remember(sections) {
        sections.flatMap { section -> section.items.map { it.id } }
    }
    val readyRecordsInOrder = remember(records) {
        records.filter { it.status == DevelopStatus.READY }
    }
    val gridState = rememberLazyGridState()
    var sheetIds by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var sheetOffer by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var clippedSheet by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(sheetOffer, selectionMode) {
        if (sheetOffer.isEmpty()) return@LaunchedEffect
        if (!selectionMode) delay(7000)
        sheetOffer = arrayListOf()
    }
    val tooMany = selectedIds.size > MAX_FRAMES
    LaunchedEffect(tooMany) {
        if (tooMany) {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(resources.getString(R.string.cs_limit, MAX_FRAMES))
        }
    }
    var highlighted by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(importedBatch, orderedSelectableIds) {
        val batch = importedBatch ?: return@LaunchedEffect
        sheetIds = arrayListOf()
        val ids = batch.frames.mapTo(linkedSetOf()) { it.id }
        // Each date header occupies one additional grid slot. Re-shared frames can be
        // far down the roll, and a hot start can retain an arbitrary scroll position.
        var offset = 0
        for (section in sections) {
            val index = section.items.indexOfFirst { it.id in ids }
            if (index >= 0) {
                exitSelectionMode()
                failedDialogRecord = null
                gridState.scrollToItem(if (index == 0) offset else offset + 1 + index)
                highlighted = ids
                sheetOffer = if (batch.multiple && ids.size >= 2) ArrayList(ids) else arrayListOf()
                onBatchLocated()
                break
            }
            offset += 1 + section.items.size
        }
    }
    LaunchedEffect(highlighted) {
        if (highlighted.isNotEmpty()) {
            delay(3500)
            highlighted = emptySet()
        }
    }
    if (sheetIds.isNotEmpty()) {
        ContactSheetScreen(sheetIds, clippedSheet) { sheetIds = arrayListOf() }
        return
    }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val columns = remember(screenWidthDp) {
        when {
            screenWidthDp >= 840 -> 5
            screenWidthDp >= 600 -> 4
            else -> 3
        }
    }

    val hazeState = rememberHazeState()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val navPadding = WindowInsets.navigationBars.asPaddingValues()
    val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
    val gridStartPad = 12.dp + cutoutPadding.calculateStartPadding(layoutDirection)
    val gridEndPad = 12.dp + cutoutPadding.calculateEndPadding(layoutDirection)
    val gridBottomPad = 112.dp + navPadding.calculateBottomPadding()
    var topBarHeightDp by remember { mutableStateOf(104.dp) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.lightboxBackground),
    ) {
        // --- Layer 1: Full-bleed scrolling contact sheet (hazeSource for floating Liquid Glass chrome) ---
        Box(
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(hazeState),
        ) {
            if (records.isEmpty()) {
                LightboxEmptyState(
                    hazeState = hazeState,
                    onImport = launchImport,
                    onImportFromFiles = launchDocumentImport,
                    onOpenCamera = onOpenCamera,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = topBarHeightDp)
                        .navigationBarsPadding()
                        .windowInsetsPadding(
                            WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                        ),
                )
            } else {
                val gridTopPad = topBarHeightDp + 4.dp
                val selectionBottomBarClearance = 86.dp + navPadding.calculateBottomPadding()
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier
                        .fillMaxSize()
                        .lightboxDragToSelect(
                            gridState = gridState,
                            selectableIds = orderedSelectableIds,
                            selectionMode = selectionMode,
                            selectedIds = selectedIds,
                            contentStartPadding = gridStartPad,
                            contentEndPadding = gridEndPad,
                            contentTopPadding = gridTopPad,
                            topHotZoneAnchor = topBarHeightDp,
                            bottomHotZoneInset = selectionBottomBarClearance,
                            onEnterSelectionMode = { selectionMode = true },
                            onSelectedIdsChange = { selectedIds = it },
                        ),
                    contentPadding = PaddingValues(
                        start = gridStartPad,
                        end = gridEndPad,
                        top = gridTopPad,
                        bottom = gridBottomPad,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    sections.forEach { section ->
                        item(
                            key = "header_${section.dayKey}",
                            span = { GridItemSpan(maxLineSpan) },
                            contentType = LIGHTBOX_GRID_CONTENT_TYPE_HEADER,
                        ) {
                            DateSectionHeader(
                                title = section.title,
                                count = section.items.size,
                            )
                        }
                        items(
                            items = section.items,
                            key = { it.id },
                            contentType = { LIGHTBOX_GRID_CONTENT_TYPE_PHOTO },
                        ) { record ->
                            val isSelected = selectionMode && record.id in selectedIdSet
                            LightboxFrameCard(
                                record = record,
                                selectionMode = selectionMode,
                                selected = isSelected,
                                highlighted = !selectionMode && record.id in highlighted,
                                onClick = {
                                    if (selectionMode) {
                                        toggleRecordSelection(record.id)
                                    } else {
                                        when (record.status) {
                                            DevelopStatus.READY -> {
                                                onOpenPhoto(record, readyRecordsInOrder)
                                            }
                                            DevelopStatus.DEVELOPING -> {
                                                scope.launch {
                                                    snackbarHostState.currentSnackbarData?.dismiss()
                                                    snackbarHostState.showSnackbar(
                                                        resources.getString(R.string.lightbox_importing_still_wait),
                                                    )
                                                }
                                            }
                                            DevelopStatus.FAILED -> {
                                                failedDialogRecord = record
                                            }
                                        }
                                    }
                                },
                                onLongClick = {
                                    GrainHaptics.selectionTick(context)
                                    if (!selectionMode) {
                                        selectionMode = true
                                        selectedIds = listOf(record.id)
                                    } else {
                                        selectedIds = if (record.id in selectedIdSet) {
                                            selectedIds.filterNot { it == record.id }
                                        } else {
                                            selectedIds + record.id
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // --- Layer 2: Floating Liquid Glass Top Bar (switches smoothly into selection mode) ---
        AnimatedContent(
            targetState = selectionMode,
            transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(120))) },
            label = "lightboxTopBarMode",
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .onSizeChanged { sz ->
                    val h = with(density) { sz.height.toDp() }
                    if (h > 48.dp) topBarHeightDp = h
                },
        ) { inSelection ->
            if (inSelection) {
                LightboxSelectionTopBar(
                    hazeState = hazeState,
                    selectedCount = selectedIds.size,
                    totalCount = records.size,
                    onExit = {
                        GrainHaptics.selectionTick(context)
                        exitSelectionMode()
                    },
                    onToggleSelectAll = {
                        GrainHaptics.detentTick(context)
                        selectedIds = if (selectedIds.size >= records.size && records.isNotEmpty()) {
                            emptyList()
                        } else {
                            records.map { it.id }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LightboxTopBar(
                    hazeState = hazeState,
                    totalCount = records.size,
                    pendingCount = queueState.pendingCount,
                    activeStage = queueState.activeStage,
                    importing = importingFiles,
                    onImport = launchImport,
                    onImportFromFiles = launchDocumentImport,
                    onEnterSelectionMode = {
                        GrainHaptics.selectionTick(context)
                        selectionMode = true
                        selectedIds = emptyList()
                    },
                    onOpenFolderLibrary = onOpenFolderLibrary,
                    onOpenSettings = onOpenSettings,
                    onOpenAbout = onOpenAbout,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // --- Layer 3a: Prominent bottom-right Liquid Glass camera capsule (hidden in multi-select) ---
        AnimatedVisibility(
            visible = !selectionMode,
            enter = fadeIn(tween(160)) + slideInVertically(tween(180)) { it / 2 },
            exit = fadeOut(tween(120)) + slideOutVertically(tween(140)) { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .windowInsetsPadding(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(end = 18.dp, bottom = 20.dp),
        ) {
            LightboxCameraFab(
                hazeState = hazeState,
                onClick = {
                    GrainHaptics.detentTick(context)
                    onOpenCamera()
                },
                modifier = Modifier.testTag(GrainLayoutTestTags.LIGHTBOX_CAMERA_FAB),
            )
        }

        // --- Layer 3b: Multi-select floating Liquid Glass bottom action bar ---
        AnimatedVisibility(
            visible = selectionMode,
            enter = fadeIn(tween(170)) + slideInVertically(tween(200)) { it },
            exit = fadeOut(tween(130)) + slideOutVertically(tween(160)) { it },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            LightboxSelectionBottomBar(
                hazeState = hazeState,
                selectedCount = selectedIds.size,
                busy = batchEditApplying || batchDeleting || (batchExportProgress?.finished == false),
                onSheet = {
                    clippedSheet = false
                    sheetIds = ArrayList(selectedRecordsInOrder.map { it.id })
                },
                onEdit = {
                    GrainHaptics.detentTick(context)
                    batchEditOpen = true
                },
                onExport = {
                    GrainHaptics.detentTick(context)
                    if (selectedRecordsInOrder.isNotEmpty()) {
                        batchExportWatermark = VoraExportFramePrefs.readLastWatermark(AppSettings.from(appContext))
                        batchExportSheetOpen = true
                    }
                },
                onDelete = {
                    GrainHaptics.detentTick(context)
                    batchDeleteConfirmOpen = true
                },
            )
        }

        if (sheetOffer.size >= 2 && !selectionMode) {
            SheetPill(
                message = stringResource(R.string.cs_imported, sheetOffer.size),
                action = stringResource(R.string.cs_make),
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 92.dp),
            ) {
                clippedSheet = sheetOffer.size > MAX_FRAMES
                sheetIds = ArrayList(sheetOffer.take(MAX_FRAMES))
                sheetOffer = arrayListOf()
            }
        }

        // Smoked Liquid Glass snackbar host floated cleanly above the bottom-right camera capsule
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .windowInsetsPadding(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(horizontal = 16.dp)
                .padding(bottom = 88.dp),
            snackbar = { data ->
                if (tooMany && data.visuals.message == resources.getString(R.string.cs_limit, MAX_FRAMES)) {
                    VoraSmokedGlassSnackbar(data, hazeState = hazeState)
                } else GrainGlassSnackbar(
                    hazeState = hazeState,
                    snackbarData = data,
                    backdropColor = SpektraBrand.lightboxBackground,
                )
            },
        )
    }

    // Failed frame error inspection dialog (clear Chinese reason + Retry / Remove).
    failedDialogRecord?.let { rec ->
        VoraSmokedGlassDialog(
            onDismissRequest = { failedDialogRecord = null },
            title = { Text(stringResource(R.string.lightbox_error_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = rec.sourceName,
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = rec.errorMessage ?: "无法解码此文件，格式可能不受支持或文件已损坏。",
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        failedDialogRecord = null
                        CameraDevelopQueue.retry(appContext, rec)
                    },
                ) {
                    Text(
                        stringResource(R.string.lightbox_error_retry),
                        color = SpektraBrand.cameraAccentAmber,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            failedDialogRecord = null
                            LightboxThumbCache.evict(rec.thumbFilePath)
                            val container = appContext.appContainer
                            container.processScope.launch(container.dispatchers.io) {
                                CaptureFilmRoll.removeById(appContext, rec.id)
                            }
                        },
                    ) {
                        Text(
                            stringResource(R.string.lightbox_error_remove),
                            color = SpektraBrand.lightboxErrorRed,
                        )
                    }
                    TextButton(onClick = { failedDialogRecord = null }) {
                        Text(
                            stringResource(R.string.lightbox_error_close),
                            color = SpektraBrand.onCanvas.copy(alpha = 0.7f),
                        )
                    }
                }
            },
        )
    }

    // Batch edit darkroom bottom sheet
    if (batchEditOpen && selectedRecordsInOrder.isNotEmpty()) {
        val firstFilmLabel = selectedRecordsInOrder.first().filmDisplayName
            .ifBlank { com.spectrafilm.app.GrainDefaultLook.LOOK_DISPLAY_NAME }
        LightboxBatchEditSheet(
            selectedCount = selectedRecordsInOrder.size,
            firstSelectedFilmLabel = firstFilmLabel,
            filmGroups = filmGroups,
            printGroups = printGroups,
            applying = batchEditApplying,
            onApplySelection = { selection, aspectOverride ->
                executeBatchEdit(
                    LightboxBatchEditAction.ApplySelection(
                        selection = selection,
                        aspectOverride = aspectOverride,
                    ),
                )
            },
            onApplyAspectOnly = { aspectRatio ->
                executeBatchEdit(LightboxBatchEditAction.ApplyAspectOnly(aspectRatio))
            },
            onSyncFromFirst = { aspectOverride ->
                executeBatchEdit(LightboxBatchEditAction.SyncFromFirst(aspectOverride))
            },
            onResetAll = {
                executeBatchEdit(LightboxBatchEditAction.ResetToDefault)
            },
            onDismiss = { batchEditOpen = false },
        )
    }

    // Darkroom Liquid Glass frame & export confirmation sheet before batch export
    if (batchExportSheetOpen && selectedRecordsInOrder.isNotEmpty()) {
        val firstRecord = selectedRecordsInOrder.first()
        val settings = remember(appContext) { AppSettings.from(appContext) }
        val effectiveFormat = remember(settings.exportFormat) {
            if (settings.exportFormat == ExportFormat.SCENE_LINEAR_TIFF) {
                ExportFormat.JPEG
            } else {
                settings.exportFormat
            }
        }
        val firstThumbPath = firstRecord.thumbFilePath ?: firstRecord.renderedFilePath
        val firstCacheKey = remember(firstThumbPath, firstRecord.renderConfigHash, firstRecord.revision) {
            firstThumbPath?.let { LightboxThumbCache.cacheKey(it, firstRecord.renderConfigHash, firstRecord.revision) }
        }
        var firstPreviewBitmap by remember(firstRecord.id, firstCacheKey) {
            mutableStateOf(firstCacheKey?.let(LightboxThumbCache::get))
        }
        var firstLoadedState by remember(firstRecord.id) { mutableStateOf<ParamsState?>(null) }

        LaunchedEffect(firstRecord.id, firstCacheKey) {
            val (bmp, loadedState) = withContext(Dispatchers.IO) {
                val cached = firstCacheKey?.let(LightboxThumbCache::get)
                val decoded = cached ?: firstThumbPath?.let { path ->
                    val file = File(path)
                    if (!file.isFile) {
                        null
                    } else {
                        runCatching {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(path, bounds)
                            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                            var sample = 1
                            while (maxDim / (sample * 2) >= 720) sample *= 2
                            val opts = BitmapFactory.Options().apply {
                                inSampleSize = sample
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                            }
                            BitmapFactory.decodeFile(path, opts)
                        }.getOrNull()
                    }
                }
                val st = runCatching {
                    LightboxBatchSidecarEditor.loadStateForRecord(appContext, firstRecord).first
                }.getOrNull()
                decoded to st
            }
            if (bmp != null) firstPreviewBitmap = bmp
            firstLoadedState = loadedState
        }

        val firstUri = remember(firstRecord.sourceUri) {
            runCatching { Uri.parse(firstRecord.sourceUri) }.getOrNull()
        }
        val firstMetadata = rememberVoraWatermarkMetadata(
            sourceUri = firstUri,
            filmProfile = firstLoadedState?.filmProfile ?: com.spectrafilm.app.GrainDefaultLook.FILM_PROFILE_ID,
            sidecarMetadata = firstLoadedState?.sourceCameraMetadata,
            presetId = firstLoadedState?.grainPresetId.orEmpty(),
            lightboxRecordId = firstRecord.id,
        )

        VoraExportFrameSheet(
            config = batchExportWatermark,
            onConfigChange = { batchExportWatermark = it },
            previewBitmap = firstPreviewBitmap,
            photoMetadata = firstMetadata,
            exportFormat = effectiveFormat,
            batchCount = selectedRecordsInOrder.size,
            onConfirmExport = { chosenConfig ->
                batchExportSheetOpen = false
                VoraExportFramePrefs.saveLastWatermark(settings, chosenConfig)
                requestBatchExport(selectedRecordsInOrder, chosenConfig)
            },
            onDismiss = { batchExportSheetOpen = false },
            analysisCacheKey = firstRecord.id,
            alwaysShowFestive = settings.alwaysShowFestiveWatermark,
        )
    }

    // Cancellable batch import progress dialog
    val activeImportProgress = importProgress
    if (activeImportProgress != null && !activeImportProgress.finished) {
        LightboxImportProgressDialog(
            progress = activeImportProgress,
            onCancel = { ExternalImportController.cancel() },
        )
    }

    // Serial batch export progress dialog
    val activeExportProgress = batchExportProgress
    if (activeExportProgress != null && !activeExportProgress.finished) {
        LightboxBatchExportProgressDialog(
            progress = activeExportProgress,
            onCancel = { LightboxBatchExportController.cancel() },
        )
    }

    // High-contrast permanent batch deletion confirmation dialog
    if (batchDeleteConfirmOpen && selectedIds.isNotEmpty()) {
        LightboxBatchDeleteDialog(
            selectedCount = selectedIds.size,
            deleting = batchDeleting,
            onConfirm = {
                val idsToDelete = selectedIds.toList()
                batchDeleting = true
                scope.launch {
                    try {
                        val deleted = LightboxBatchDeleter.deletePermanently(appContext, idsToDelete)
                        batchDeleteConfirmOpen = false
                        exitSelectionMode()
                        if (deleted > 0) {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                message = resources.getString(R.string.lightbox_batch_delete_done, deleted),
                                duration = SnackbarDuration.Short,
                            )
                        }
                    } catch (t: Throwable) {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(
                            message = "删除底片失败：${t.message ?: "请重试"}",
                            duration = SnackbarDuration.Long,
                        )
                    } finally {
                        batchDeleting = false
                    }
                }
            },
            onDismiss = { batchDeleteConfirmOpen = false },
        )
    }
}

@Composable
internal fun LightboxTopBar(
    hazeState: HazeState,
    totalCount: Int,
    pendingCount: Int,
    activeStage: String?,
    importing: Boolean,
    onImport: () -> Unit,
    onOpenFolderLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier,
    onEnterSelectionMode: (() -> Unit)? = null,
    onImportFromFiles: (() -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            // Feather scrim only — no opaque bar or hard divider cutting off scrolling photos.
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        SpektraBrand.lightboxBackground.copy(alpha = 0.78f),
                        SpektraBrand.lightboxBackground.copy(alpha = 0.28f),
                        Color.Transparent,
                    ),
                ),
            )
            .statusBarsPadding()
            .displayCutoutPadding()
            .padding(bottom = 6.dp)
            .testTag(GrainLayoutTestTags.LIGHTBOX_TOP_BAR),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val compact = maxWidth < 380.dp
            val actionHeight = 40.dp

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (compact) 12.dp else 16.dp,
                        end = if (compact) 10.dp else 12.dp,
                        top = 10.dp,
                        bottom = 6.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.lightbox_title),
                        color = SpektraBrand.onCanvas,
                        fontSize = if (compact) 20.sp else 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.4.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (totalCount > 0) {
                        Text(
                            text = stringResource(R.string.lightbox_count_frames, totalCount),
                            color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }

                // Lightweight multi-select entry + Import capsule + More button
                ProvideGrainHudDensity {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
                    ) {
                        if (totalCount > 0 && onEnterSelectionMode != null) {
                            GrainGlassButton(
                                hazeState = hazeState,
                                onClick = onEnterSelectionMode,
                                shape = CircleShape,
                                backdropColor = SpektraBrand.lightboxBackground,
                                modifier = Modifier
                                    .size(actionHeight)
                                    .testTag(GrainLayoutTestTags.LIGHTBOX_SELECT_BUTTON),
                            ) {
                                Icon(
                                    imageVector = SpectraIcons.SelectMode,
                                    contentDescription = stringResource(R.string.lightbox_select_cd),
                                    tint = SpektraBrand.onCanvas.copy(alpha = 0.90f),
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }

                        GrainGlassButton(
                            hazeState = hazeState,
                            onClick = onImport,
                            enabled = !importing,
                            shape = CircleShape,
                            backdropColor = SpektraBrand.lightboxBackground,
                            contentPadding = PaddingValues(horizontal = if (compact) 11.dp else 14.dp),
                            modifier = Modifier
                                .height(actionHeight)
                                .testTag(GrainLayoutTestTags.LIGHTBOX_IMPORT_BUTTON)
                                .semantics {
                                    contentDescription = "导入外部照片或相机 RAW 底片"
                                },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (importing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(15.dp),
                                        strokeWidth = 1.8.dp,
                                        color = SpektraBrand.cameraAccentAmber,
                                    )
                                } else {
                                    Icon(
                                        SpectraIcons.OpenPhoto,
                                        contentDescription = null,
                                        tint = SpektraBrand.cameraAccentAmber,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.lightbox_import_action),
                                    color = SpektraBrand.onCanvas,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }

                        Box {
                            GrainGlassButton(
                                hazeState = hazeState,
                                onClick = { menuOpen = true },
                                shape = CircleShape,
                                backdropColor = SpektraBrand.lightboxBackground,
                                modifier = Modifier
                                    .size(actionHeight)
                                    .testTag(GrainLayoutTestTags.LIGHTBOX_MORE_BUTTON),
                            ) {
                                Icon(
                                    SpectraIcons.More,
                                    contentDescription = stringResource(R.string.lightbox_more_cd),
                                    tint = SpektraBrand.onCanvas.copy(alpha = 0.88f),
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            GrainGlassDropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                if (onImportFromFiles != null) {
                                    GrainGlassDropdownMenuItem(
                                        text = { Text(stringResource(R.string.lightbox_menu_import_files)) },
                                        leadingIcon = { Icon(SpectraIcons.OpenPhoto, contentDescription = null) },
                                        onClick = { menuOpen = false; onImportFromFiles() },
                                    )
                                }
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.lightbox_menu_library)) },
                                    leadingIcon = { Icon(SpectraIcons.Folder, contentDescription = null) },
                                    onClick = { menuOpen = false; onOpenFolderLibrary() },
                                )
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.lightbox_menu_settings)) },
                                    leadingIcon = { Icon(SpectraIcons.Settings, contentDescription = null) },
                                    onClick = { menuOpen = false; onOpenSettings() },
                                )
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.lightbox_menu_about)) },
                                    leadingIcon = { Icon(SpectraIcons.Info, contentDescription = null) },
                                    onClick = { menuOpen = false; onOpenAbout() },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Floating Liquid Glass developing queue progress pill when importing or developing
        AnimatedVisibility(
            visible = importing || pendingCount > 0,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = CircleShape,
                backdropColor = SpektraBrand.lightboxBackground,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = SpektraBrand.cameraAccentAmber,
                    )
                    Text(
                        text = when {
                            importing -> stringResource(R.string.lightbox_importing)
                            pendingCount > 1 && !activeStage.isNullOrBlank() ->
                                "$activeStage（剩余 $pendingCount 张）"
                            !activeStage.isNullOrBlank() -> activeStage
                            else -> stringResource(R.string.lightbox_developing_banner, pendingCount)
                        },
                        color = SpektraBrand.onCanvas.copy(alpha = 0.90f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DateSectionHeader(
    title: String,
    count: Int,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 4.dp, start = 2.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = SpektraBrand.onCanvas.copy(alpha = 0.86f),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.3.sp,
        )
        Text(
            text = "$count",
            color = SpektraBrand.onCanvas.copy(alpha = 0.38f),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LightboxFrameCard(
    record: CapturedPhotoRecord,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val thumbPath = record.thumbFilePath ?: record.renderedFilePath
    val cacheKey = remember(thumbPath, record.renderConfigHash, record.revision) {
        thumbPath?.let { LightboxThumbCache.cacheKey(it, record.renderConfigHash, record.revision) }
    }
    var thumbBitmap by remember(cacheKey) {
        mutableStateOf(cacheKey?.let(LightboxThumbCache::get))
    }

    LaunchedEffect(cacheKey, record.status) {
        if (thumbPath == null || cacheKey == null) {
            thumbBitmap = null
            return@LaunchedEffect
        }
        val cached = LightboxThumbCache.get(cacheKey)
        if (cached != null) {
            thumbBitmap = cached
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) {
            val file = File(thumbPath)
            if (!file.isFile) return@withContext null
            com.spectrafilm.app.StorageManager.touchForLru(file)
            runCatching {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
                BitmapFactory.decodeFile(thumbPath, opts)
            }.getOrNull()
        }
        if (loaded != null) {
            LightboxThumbCache.put(cacheKey, loaded)
        }
        thumbBitmap = loaded
    }

    val isDeveloping = record.status == DevelopStatus.DEVELOPING
    val isFailed = record.status == DevelopStatus.FAILED
    val borderColor = when {
        selected || highlighted -> SpektraBrand.cameraAccentAmber
        isDeveloping -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.72f)
        isFailed -> SpektraBrand.lightboxErrorRed.copy(alpha = 0.65f)
        else -> SpektraBrand.lightboxBorder
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(10.dp))
            .background(SpektraBrand.lightboxSurface)
            .border(
                width = when {
                    highlighted -> 2.5.dp
                    selected -> 1.5.dp
                    isDeveloping || isFailed -> 1.dp
                    else -> 0.5.dp
                },
                color = borderColor,
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .semantics {
                onLongClick(label = null) {
                    onLongClick()
                    true
                }
            },
    ) {
        // 1. Film print thumbnail
        val aspectRatio = remember(record.aspectRatio) { GrainAspectRatio.fromId(record.aspectRatio) }
        val bmp = thumbBitmap
        if (bmp != null && !bmp.isRecycled) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = record.sourceName,
                contentScale = if (aspectRatio.isDefault) ContentScale.Crop else ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(SpektraBrand.lightboxSurfaceRaised, SpektraBrand.lightboxSurface),
                        ),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (!isDeveloping && !isFailed) {
                    Icon(
                        SpectraIcons.Simulation,
                        contentDescription = null,
                        tint = SpektraBrand.onCanvas.copy(alpha = 0.18f),
                        modifier = Modifier.size(28.dp),
                    )
                }
            }
        }

        // 2. Developing progress overlay (corner badges carry their own smoked glass surface — no top scrim double-alpha)
        if (isDeveloping) {
            val animProgress by animateFloatAsState(
                targetValue = record.progress.coerceIn(0.05f, 0.98f),
                label = "developProgress",
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SpektraBrand.scrim.copy(alpha = 0.68f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            progress = { animProgress },
                            modifier = Modifier.size(34.dp),
                            strokeWidth = 2.6.dp,
                            color = SpektraBrand.cameraAccentAmber,
                            trackColor = SpektraBrand.onCanvas.copy(alpha = 0.16f),
                        )
                        Text(
                            text = "${(animProgress * 100).toInt()}%",
                            color = SpektraBrand.onCanvas,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = record.stageText.ifBlank { stringResource(R.string.lightbox_card_developing) },
                        color = SpektraBrand.onCanvas.copy(alpha = 0.88f),
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
                LinearProgressIndicator(
                    progress = { animProgress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp)
                        .align(Alignment.BottomCenter),
                    color = SpektraBrand.cameraAccentAmber,
                    trackColor = SpektraBrand.onCanvas.copy(alpha = 0.14f),
                )
            }
        }

        // 4. Failed state overlay
        if (isFailed) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SpektraBrand.scrim.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        SpectraIcons.Clipping,
                        contentDescription = null,
                        tint = SpektraBrand.lightboxErrorRed,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = stringResource(R.string.lightbox_card_failed),
                        color = SpektraBrand.lightboxErrorRed,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "点击查看原因",
                        color = SpektraBrand.onCanvas.copy(alpha = 0.6f),
                        fontSize = 9.sp,
                    )
                }
            }
        }

        // 5–7. Minimalist corner micro-tags (clamped HUD density so 3-col narrow cards never collide)
        if (selected) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SpektraBrand.cameraAccentAmber.copy(alpha = 0.12f)),
            )
        }

        ProvideGrainHudDensity {
            Box(modifier = Modifier.fillMaxSize()) {
                if (selectionMode) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) {
                                    SpektraBrand.cameraAccentAmber
                                } else {
                                    SpektraBrand.lightboxBadgeScrim
                                },
                            )
                            .border(
                                width = 1.5.dp,
                                color = if (selected) {
                                    SpektraBrand.onCanvasSelected.copy(alpha = 0.45f)
                                } else {
                                    SpektraBrand.onCanvas.copy(alpha = 0.85f)
                                },
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = SpectraIcons.Check,
                                contentDescription = null,
                                tint = SpektraBrand.onCanvasSelected,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }

                val formatBadge = LightboxGrouping.primaryFormatBadge(record)
                LightboxCornerBadge(
                    text = formatBadge,
                    accent = record.isRaw,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp),
                )

                if (record.status == DevelopStatus.READY && !aspectRatio.isDefault) {
                    LightboxCornerBadge(
                        text = aspectRatio.label,
                        accent = true,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(5.dp),
                    )
                }

                if (record.status == DevelopStatus.READY) {
                    val subLabel = when {
                        record.origin == PhotoOrigin.CAMERA && record.lensLabel.isNotBlank() -> record.lensLabel
                        record.origin == PhotoOrigin.IMPORTED &&
                            record.sourceExtension.isNotBlank() &&
                            record.sourceExtension != formatBadge -> record.sourceExtension
                        else -> null
                    }
                    if (subLabel != null) {
                        LightboxCornerBadge(
                            text = subLabel,
                            accent = false,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(5.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Lightweight Smoked Liquid Glass corner micro-badge for scrolling Lightbox thumbnails
 * (`JPG`, `RAW`, aspect ratio, lens). Uses [voraSmokedGlass] (pure charcoal gradient +
 * top-weighted specular hairline rim, zero per-card RenderEffect) for 60/120fps scrolling.
 */
@Composable
private fun LightboxCornerBadge(
    text: String,
    accent: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .voraSmokedGlass(
                tier = VoraSmokedGlassTier.CAPSULE,
                shape = CircleShape,
                accentRimColor = if (accent) SpektraBrand.cameraAccentAmber.copy(alpha = 0.62f) else null,
                borderWidth = 0.5.dp,
                shadowElevation = 0.dp,
            )
            .padding(horizontal = 5.5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (accent) {
                SpektraBrand.cameraAccentAmber
            } else {
                SpektraBrand.onCanvas.copy(alpha = 0.88f)
            },
            fontSize = 7.5.sp,
            fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Medium,
            letterSpacing = 0.3.sp,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun LightboxEmptyState(
    hazeState: HazeState,
    onImport: () -> Unit,
    onImportFromFiles: () -> Unit,
    onOpenCamera: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(bottom = 56.dp),
        ) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = CircleShape,
                backdropColor = SpektraBrand.lightboxBackground,
                accentRim = true,
                modifier = Modifier.size(72.dp),
            ) {
                Icon(
                    SpectraIcons.Simulation,
                    contentDescription = null,
                    tint = SpektraBrand.cameraAccentAmber,
                    modifier = Modifier.size(32.dp),
                )
            }
            Text(
                text = stringResource(R.string.lightbox_empty_title),
                color = SpektraBrand.onCanvas,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.lightbox_empty_body),
                color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                fontSize = 13.sp,
                lineHeight = 20.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GrainGlassButton(
                    hazeState = hazeState,
                    onClick = onImport,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.lightboxBackground,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            SpectraIcons.OpenPhoto,
                            contentDescription = null,
                            tint = SpektraBrand.cameraAccentAmber,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.lightbox_empty_import),
                            color = SpektraBrand.onCanvas,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                TextButton(onClick = onImportFromFiles) {
                    Text(
                        text = stringResource(R.string.lightbox_empty_import_files),
                        color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.86f),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun LightboxCameraFab(
    hazeState: HazeState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Smoked deep-charcoal translucent Liquid Glass shoot capsule with warm amber specular rim,
    // amber icon & crisp high-contrast white label readable over both bright and dark photos.
    GrainGlassButton(
        hazeState = hazeState,
        onClick = onClick,
        shape = CircleShape,
        backdropColor = SpektraBrand.lightboxBackground,
        clear = false,
        accentRim = true,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
        modifier = modifier.semantics {
            contentDescription = "打开胶片相机拍摄"
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                SpectraIcons.Camera,
                contentDescription = null,
                tint = SpektraBrand.cameraAccentAmber,
                modifier = Modifier.size(23.dp),
            )
            Text(
                text = stringResource(R.string.lightbox_shoot_action),
                color = SpektraBrand.onCanvas,
                style = androidx.compose.ui.text.TextStyle(
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.6.sp,
                    shadow = androidx.compose.ui.graphics.Shadow(
                        color = SpektraBrand.scrim.copy(alpha = 0.58f),
                        offset = androidx.compose.ui.geometry.Offset(0f, 1.dp.value),
                        blurRadius = 5f,
                    ),
                ),
            )
        }
    }
}
