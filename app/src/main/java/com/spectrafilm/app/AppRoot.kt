/*
 * Spektrafilm for Android — app root and top-level navigation. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Onboarding, startup restore and the Navigation 3 host around the editor, moved out of
 * MainActivity.kt (#273).
 */
package com.spectrafilm.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.navigation3.runtime.NavKey
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal enum class Screen { LIGHTBOX, EDITOR, SETTINGS, ABOUT, HOWTO, CURVES_FILM, CURVES_PRINT, DIAGNOSTICS, LIBRARY, CAMERA, LENS_CALIBRATION, STORAGE_MANAGEMENT }

private data class EditorStartupRead(
    val session: EditorSessionReadResult,
    val source: SourceRestoreResult,
)

/** Waits behind any process-owned grant mutation and returns only its newest durable identity. */
private suspend fun restoreLatestSourceAccess(context: Context): SourceRestoreResult {
    val runtime = context.appContainer.sources
    while (currentCoroutineContext().isActive) {
        val generation = runtime.mutations.snapshot()
        val restored = try {
            runtime.submit(generation) {
                runtime.coordinator.restore().also { source ->
                    if (source is SourceRestoreResult.Invalid) {
                        runCatching { runtime.coordinator.clear() }
                    }
                }
            }.await()?.takeIf { runtime.mutations.isCurrent(generation) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SourceRestoreResult.Invalid("source access unavailable")
        }
        if (restored != null) return restored
    }
    throw CancellationException("source restoration cancelled")
}

private val EditorSavedFallbackSaver = listSaver<EditorSavedFallback, Any>(
    save = { fallback ->
        val source = fallback.source
        if (source == null) {
            emptyList()
        } else {
            listOf(
                source.uri.orEmpty(),
                source.kind.name,
                source.displayName,
                source.authorizationRequired,
                fallback.rotationDegrees,
            )
        }
    },
    restore = { values ->
        if (values.size != 5) {
            EditorSavedFallback.Empty
        } else {
            try {
                val uri = (values[0] as String).ifEmpty { null }
                val kind = SourceKind.valueOf(values[1] as String)
                val displayName = values[2] as String
                val authorizationRequired = values[3] as Boolean
                val rotationDegrees = values[4] as Int
                require(uri == null || uri.length <= 16 * 1024)
                require(displayName.isNotBlank() && displayName.length <= 512)
                require(rotationDegrees in setOf(0, 90, 180, 270))
                if (kind == SourceKind.DEMO) {
                    require(uri == null && !authorizationRequired)
                } else {
                    val parsed = Uri.parse(requireNotNull(uri))
                    require(parsed.scheme.equals("content", ignoreCase = true))
                    require(!parsed.authority.isNullOrBlank())
                }
                EditorSavedFallback(
                    source = EditorSourceState(uri, kind, displayName, authorizationRequired),
                    rotationDegrees = rotationDegrees,
                )
            } catch (_: Exception) {
                EditorSavedFallback.Empty
            }
        }
    },
)

/** Adjustment categories shown in the bottom bar; each maps to an existing section. */

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AppRoot(
    host: AppHost,
    settings: AppSettings,
    settingsUi: SettingsUiState,
    onSettingsAction: (SettingsAction) -> Unit,
    updateUi: UpdateUiState,
    onUpdateAction: (UpdateAction) -> Unit,
) {
    val dispatchers = host.dispatchers
    val editorVm = host.editorVm
    val exportVm = host.exportVm
    val exportPresetVm = host.exportPresetVm
    val viewerVm = host.viewerVm
    val toolVm = host.toolVm
    val presetVm = host.presetVm
    val filmPreviewVm = host.filmPreviewVm
    val printPreviewVm = host.printPreviewVm
    val presetPreviewVm = host.presetPreviewVm
    val versionsVm = host.versionsVm
    val incomingImageIntent = host.incomingImageIntent
    val launcherShortcut = host.launcherShortcut
    val shares = host.shares
    val heldDropPermissions = host.heldDropPermissions
    val ctx = LocalContext.current
    // Reads evaluated DURING composition go through LocalResources, not ctx: unlike
    // LocalContext.current.getString it recomposes on a configuration change (locale,
    // font scale). ctx stays for everything else it is used for.
    val res = LocalResources.current
    val appContext = ctx.applicationContext
    // Acquire before startup read: once this host exists, callbacks from an overlapping
    // outgoing Activity may no longer publish a logically older cursor after restoration.
    val sessionCheckpointOwner = remember(appContext) {
        EditorSessionCheckpointRuntime.acquireOwner()
    }
    var startupRead by remember { mutableStateOf<EditorStartupRead?>(null) }
    var savedFallback by rememberSaveable(stateSaver = EditorSavedFallbackSaver) {
        mutableStateOf(EditorSavedFallback.Empty)
    }
    LaunchedEffect(appContext) {
        val sessionRead = withContext(dispatchers.io) {
            EditorSessionCheckpointRuntime.read(appContext)
        }
        startupRead = EditorStartupRead(sessionRead, restoreLatestSourceAccess(appContext))
    }

    // A session document can contain several megabytes of bounded undo state. Read it from
    // no-backup storage off-main before constructing the editor; rendering defaults and then
    // replaying the restored cursor would publish a wrong-source/default frame in between.
    val startup = startupRead
    if (startup == null) {
        Box(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center,
        ) {
            SpectraLoadingIndicator(
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.semantics { contentDescription = res.getString(R.string.editor_loading) },
            )
        }
        return
    }
    val sessionReadResult = startup.session
    val loadedSession = (sessionReadResult as? EditorSessionReadResult.Loaded)?.document
    val initialRestoration = remember(loadedSession, startup.source, savedFallback) {
        reconcileEditorRestoration(
            session = loadedSession,
            sourceRestore = startup.source,
            savedFallback = savedFallback,
        )
    }
    // Unsupported is a durable downgrade guard. Unavailable starts read-only until a real
    // AtomicFile read proves that transient storage IO recovered.
    var sessionWriteAccess by remember(sessionReadResult) {
        mutableStateOf(editorSessionWriteAccess(sessionReadResult))
    }
    val sessionRestoreNotice = when {
        loadedSession != null && !initialRestoration.retainedSessionCursor ->
            stringResource(R.string.editor_session_source_changed)
        initialRestoration.source.authorizationRequired ->
            stringResource(R.string.editor_session_access_expired)
        sessionReadResult is EditorSessionReadResult.CorruptQuarantined ->
            stringResource(R.string.editor_session_quarantined)
        sessionReadResult is EditorSessionReadResult.Unsupported ->
            stringResource(R.string.editor_session_newer_version)
        sessionReadResult is EditorSessionReadResult.Unavailable ->
            stringResource(R.string.editor_session_unavailable)
        else -> null
    }
    var pendingSessionRestoreNotice by remember { mutableStateOf(sessionRestoreNotice) }
    var editorRestoration by remember { mutableStateOf(initialRestoration) }
    var latestEditorSession by remember { mutableStateOf(initialRestoration.document) }
    var liveSessionMutatedDuringRecovery by remember { mutableStateOf(false) }
    var editorAuthorityReady by remember { mutableStateOf(true) }
    var editorEntryGeneration by remember { mutableLongStateOf(0L) }
    var editorCompositionGeneration by remember { mutableLongStateOf(0L) }
    var editorCallbackGeneration by remember { mutableLongStateOf(0L) }
    LaunchedEffect(appContext, sessionReadResult) {
        if (sessionWriteAccess != EditorSessionWriteAccess.RECOVERING) return@LaunchedEffect
        val recovered = awaitEditorSessionWriteRecovery(
            read = {
                withContext(dispatchers.io) {
                    EditorSessionCheckpointRuntime.read(appContext)
                }
            },
            onUnavailable = { delay(500) },
        )
        val recoveredAccess = editorSessionWriteAccess(recovered)
        when (recoveredAccess) {
            EditorSessionWriteAccess.WRITABLE -> {
                // Fence every callback owned by the outgoing composition before adopting the
                // recovery decision. Its lifecycle onDispose must not overwrite that decision.
                editorCallbackGeneration++
                editorAuthorityReady = false
                val source = restoreLatestSourceAccess(appContext)
                val resolution = (recovered as? EditorSessionReadResult.Loaded)?.let { loaded ->
                    resolveLoadedEditorSessionRecovery(
                        recovered = loaded.document,
                        sourceRestore = source,
                        savedFallback = savedFallback,
                        liveDocument = latestEditorSession,
                        liveMutated = liveSessionMutatedDuringRecovery,
                    )
                }
                val reconciled = resolution?.restoration ?: reconcileEditorRestoration(
                    session = latestEditorSession,
                    sourceRestore = source,
                    savedFallback = savedFallback,
                )
                editorRestoration = reconciled
                latestEditorSession = reconciled.document
                savedFallback = EditorSavedFallback(
                    source = reconciled.source,
                    rotationDegrees = reconciled.rotationDegrees,
                )
                // If the explicit live-mutation policy won (or recovery found no document),
                // enqueue that exact reconciled cursor before exposing WRITABLE to callbacks.
                if (
                    resolution?.policy == EditorRecoveryConflictPolicy.LIVE_MUTATION ||
                    recovered !is EditorSessionReadResult.Loaded
                ) reconciled.document?.let { document ->
                    EditorSessionCheckpointRuntime.checkpoint(
                        appContext,
                        document,
                        sessionCheckpointOwner,
                    )
                }
                editorCompositionGeneration++
                liveSessionMutatedDuringRecovery = false
                sessionWriteAccess = EditorSessionWriteAccess.WRITABLE
                editorAuthorityReady = true
                pendingSessionRestoreNotice = res.getString(R.string.editor_session_recovered)
            }
            EditorSessionWriteAccess.PROTECTED -> {
                sessionWriteAccess = EditorSessionWriteAccess.PROTECTED
                pendingSessionRestoreNotice = res.getString(R.string.editor_session_newer_version)
            }
            EditorSessionWriteAccess.RECOVERING -> error("recovery returned unavailable")
        }
    }
    val activeRestoration = latestEditorSession?.let { document ->
        EditorRestoration(
            document = document,
            source = document.source,
            rotationDegrees = document.current.rotationDegrees,
            retainedSessionCursor = true,
            usedSavedFallback = false,
        )
    } ?: editorRestoration
    SideEffect {
        if (editorAuthorityReady) {
            val fallback = EditorSavedFallback(
                source = activeRestoration.source,
                rotationDegrees = activeRestoration.rotationDegrees,
            )
            if (savedFallback != fallback) savedFallback = fallback
        }
    }
    val acceptEditorSession: (EditorSessionDocument, Boolean) -> Boolean = remember(
        appContext,
        sessionWriteAccess,
        sessionCheckpointOwner,
        editorCallbackGeneration,
    ) {
        val acceptedCallbackGeneration = editorCallbackGeneration
        checkpoint@{ document, liveMutation ->
            if (acceptedCallbackGeneration != editorCallbackGeneration) {
                return@checkpoint false
            }
            latestEditorSession = document
            if (
                sessionWriteAccess == EditorSessionWriteAccess.RECOVERING &&
                liveMutation
            ) liveSessionMutatedDuringRecovery = true
            editorProbe.publishCheckpoint()
            savedFallback = EditorSavedFallback(
                source = document.source,
                rotationDegrees = document.current.rotationDegrees,
            )
            if (sessionWriteAccess == EditorSessionWriteAccess.WRITABLE) {
                EditorSessionCheckpointRuntime.checkpoint(
                    appContext,
                    document,
                    sessionCheckpointOwner,
                )
            } else {
                false
            }
        }
    }
    // Default home is the darkroom Lightbox; only show legacy onboarding if requested from Settings.
    var showOnboarding by remember { mutableStateOf(false) }
    // Quick help ("Show me"): opened on demand from the More menu.
    val quickHelp = remember { QuickHelpState() }
    // Navigation 3 back stack (#274): LightboxRoute is the root entry and is never popped,
    // so the darkroom Lightbox is the default home screen and Back from Camera or Editor
    // always returns cleanly to it. Quick Capture cold launches seed [LightboxRoute, CameraRoute]
    // directly so the camera viewfinder appears immediately with zero Lightbox flash.
    val initialQuickCapture = remember { launcherShortcut.value == LauncherShortcut.QUICK_CAPTURE }
    val backStack = rememberNavBackStack(
        *if (initialQuickCapture) arrayOf(LightboxRoute, CameraRoute) else arrayOf(LightboxRoute),
    )
    val currentRoute = backStack.lastOrNull() ?: LightboxRoute
    val screen = currentRoute.screen

    /**
     * Every stack change goes through here. Returning to the editor from a sub-screen
     * must not compose it with its last in-memory identity: a source acquire or clear may
     * have completed while it was off screen, so the FIFO restore below waits behind that
     * and reconciles the latest session first.
     */
    fun navigate(change: () -> Unit) {
        val wasEditor = backStack.lastOrNull() == EditorRoute
        change()
        if (!wasEditor && backStack.lastOrNull() == EditorRoute) {
            editorAuthorityReady = false
            editorEntryGeneration++
        }
    }
    // A photo opened from the Lightbox / Library / Camera grows into the editor instead of sliding back.
    var growIntoEditor by remember { mutableStateOf(false) }
    fun push(route: NavKey) = navigate { growIntoEditor = false; backStack.add(route) }
    fun pop() = navigate { growIntoEditor = false; if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }
    fun popToLightbox() = navigate {
        growIntoEditor = false
        while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }
    fun openEditor(grow: Boolean = false) = navigate {
        growIntoEditor = grow
        val editorIdx = backStack.indexOf(EditorRoute)
        if (editorIdx >= 0) {
            while (backStack.lastIndex > editorIdx) backStack.removeAt(backStack.lastIndex)
        } else {
            while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
            backStack.add(EditorRoute)
        }
    }
    fun popToEditor() = openEditor(grow = growIntoEditor)

    // Internal editor requests are never registered as public VIEW handlers.
    val pendingExternalImage by incomingImageIntent
    LaunchedEffect(pendingExternalImage) {
        val intent = pendingExternalImage ?: return@LaunchedEffect
        val action = intent.action
        if ((action == Intent.ACTION_VIEW || action == Intent.ACTION_SEND) &&
            backStack.lastOrNull() != EditorRoute
        ) {
            openEditor(grow = false)
        }
    }

    // #467 launcher shortcuts & Quick Settings Tile. Quick Capture jumps straight into Camera
    // on top of Lightbox (so Back still returns cleanly to Lightbox). Library returns to root.
    val pendingShortcut by launcherShortcut
    LaunchedEffect(pendingShortcut) {
        when (pendingShortcut) {
            LauncherShortcut.QUICK_CAPTURE -> {
                launcherShortcut.value = null
                if (backStack.lastOrNull() != CameraRoute) {
                    navigate {
                        growIntoEditor = false
                        while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                        backStack.add(CameraRoute)
                    }
                }
            }
            LauncherShortcut.LIBRARY -> {
                launcherShortcut.value = null
                popToLightbox()
            }
            LauncherShortcut.OPEN_PHOTO -> if (backStack.lastOrNull() != EditorRoute) openEditor()
            null -> Unit
        }
    }
    val batch = shares.pending
    LaunchedEffect(batch) {
        if (batch == null) return@LaunchedEffect
        when (batch.destination) {
            ShareDestination.EDITOR -> {
                val frame = batch.frames.single()
                PhotoBrowse.frames = emptyList()
                incomingImageIntent.value = Intent(Intent.ACTION_VIEW, frame.sourceUri.toUri())
                    .putExtra(Intent.EXTRA_TITLE, frame.sourceName)
                openEditor()
            }
            ShareDestination.LIGHTBOX -> {
                popToLightbox()
                shares.focus = batch
                if (batch.skipped && shares.notice == null) shares.notice = R.string.share_skipped
            }
            ShareDestination.FAILED -> shares.notice = R.string.share_unreadable
        }
        shares.consume(batch)
    }

    LaunchedEffect(editorEntryGeneration) {
        if (editorEntryGeneration == 0L) return@LaunchedEffect
        val source = restoreLatestSourceAccess(appContext)
        val reconciled = reconcileEditorRestoration(
            session = latestEditorSession,
            sourceRestore = source,
            savedFallback = savedFallback,
        )
        editorRestoration = reconciled
        latestEditorSession = reconciled.document
        pendingSessionRestoreNotice = when {
            !reconciled.retainedSessionCursor -> res.getString(R.string.editor_session_source_changed)
            reconciled.source.authorizationRequired -> res.getString(R.string.editor_session_access_expired)
            else -> pendingSessionRestoreNotice
        }
        editorAuthorityReady = true
    }
    DisposableEffect(Unit) {
        editorProbe.onHostCreated()
        onDispose { }
    }

    // Profile IDs and names last opened in the Curves screens, for the test probe, which
    // names a destination without arguments.
    var lastFilmCurves by remember { mutableStateOf(FilmCurvesRoute("", "")) }
    var lastPrintCurves by remember { mutableStateOf(PrintCurvesRoute("", "")) }

    LaunchedEffect(Unit) {
        if (!editorProbe.isArmed()) return@LaunchedEffect
        editorProbe.navigationRequests.collect { request ->
            if (request.destination.isEmpty()) return@collect
            val destination = try {
                Screen.valueOf(request.destination)
            } catch (_: IllegalArgumentException) {
                return@collect
            }
            val route: NavKey = when (destination) {
                Screen.LIGHTBOX -> LightboxRoute
                Screen.EDITOR -> EditorRoute
                Screen.SETTINGS -> SettingsRoute
                Screen.DIAGNOSTICS -> DiagnosticsRoute
                Screen.ABOUT -> AboutRoute
                Screen.HOWTO -> HowToRoute
                Screen.LIBRARY -> LibraryRoute
                Screen.CAMERA -> CameraRoute
                Screen.LENS_CALIBRATION -> LensCalibrationRoute
                Screen.STORAGE_MANAGEMENT -> StorageManagementRoute
                Screen.CURVES_FILM -> lastFilmCurves
                Screen.CURVES_PRINT -> lastPrintCurves
            }
            // The probe jumps straight to a destination: the root plus that one screen.
            navigate {
                while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
                if (route != LightboxRoute) backStack.add(route)
            }
        }
    }
    SideEffect {
        if (screen != Screen.EDITOR || editorAuthorityReady) {
            editorProbe.publishDestination(screen)
        }
    }
    // Hoisted here (not inside EditorScreen) so the open adjustment category survives a
    // round-trip to Settings/About and back — you return to where you were editing,
    // Lightroom-style, instead of a collapsed panel.
    val editorCategory = remember {
        mutableStateOf(activeRestoration.document?.tool?.category)
    }
    LaunchedEffect(editorEntryGeneration, editorAuthorityReady) {
        if (editorAuthorityReady) {
            editorCategory.value = activeRestoration.document?.tool?.category
        }
    }

    // Catalog-grouped profile options for the Settings default-profile pickers.
    var settingsFilmGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }
    var settingsPrintGroups by remember { mutableStateOf<List<DropdownGroup>>(emptyList()) }
    // The editor publishes these once its engine is up, but a restored back stack can
    // open straight onto Settings without composing the editor. Load them here as well so
    // the pickers are never empty; a later editor publish replaces them.
    LaunchedEffect(Unit) {
        if (settingsFilmGroups.isNotEmpty()) return@LaunchedEffect
        val (film, print) = withContext(dispatchers.io) {
            val list = runCatching { EngineHolder.get(appContext).listProfiles() }
                .getOrDefault(emptyList())
            StockCatalog.optionsFor(appContext, list, forFilm = true).toGroups() to
                StockCatalog.optionsFor(appContext, list, forFilm = false).toGroups()
        }
        if (settingsFilmGroups.isEmpty()) {
            settingsFilmGroups = film
            settingsPrintGroups = print
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(LocalQuickHelp provides quickHelp) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        shares.progress?.let { progress ->
            com.spectrafilm.app.lightbox.LightboxImportProgressDialog(
                progress = progress,
                onCancel = { shares.cancel() },
                fromShare = true,
            )
        }
        // NavDisplay gives each entry its own rememberSaveable bucket, so EditorScreen's
        // source identity and rotation survive a trip to Settings and back (without that
        // the editor came back on the synthetic demo image). System and predictive back
        // pop one entry; the editor root has nothing below it, so back there stays with
        // the editor's own BackHandlers.
        // Expressive motion map (Pen board): screens move forward and back with a short slide
        // and fade on the theme's springs; a photo from the Library grows into the editor.
        val motion = MaterialTheme.motionScheme
        val slideSpec = motion.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
        val growSpec = motion.slowSpatialSpec<Float>()
        val fadeSpec = motion.defaultEffectsSpec<Float>()
        NavDisplay(
            backStack = backStack,
            onBack = { pop() },
            // Saveable state per entry (the default) plus a ViewModelStore per entry, so a
            // ViewModel created inside an entry lives exactly as long as that entry (#453).
            entryDecorators = listOf(
                rememberSaveableStateHolderNavEntryDecorator(),
                rememberViewModelStoreNavEntryDecorator(),
            ),
            transitionSpec = {
                (slideInHorizontally(slideSpec) { it / 5 } + fadeIn(fadeSpec)) togetherWith fadeOut(fadeSpec)
            },
            popTransitionSpec = {
                if (growIntoEditor) {
                    (scaleIn(growSpec, initialScale = 0.9f) + fadeIn(fadeSpec)) togetherWith fadeOut(fadeSpec)
                } else {
                    (slideInHorizontally(slideSpec) { -it / 5 } + fadeIn(fadeSpec)) togetherWith
                        (slideOutHorizontally(slideSpec) { it / 5 } + fadeOut(fadeSpec))
                }
            },
            entryProvider = entryProvider {
                entry<LightboxRoute> {
                    com.spectrafilm.app.lightbox.LightboxScreen(
                        importedBatch = shares.focus,
                        onBatchLocated = { shares.focus = null },
                        onOpenCamera = { push(CameraRoute) },
                        onOpenPhoto = { record, allReady ->
                            PhotoBrowse.frames = allReady.map {
                                BrowseFrame(it.sourceUri, it.isRaw)
                            }
                            incomingImageIntent.value = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(record.sourceUri),
                            ).putExtra(Intent.EXTRA_TITLE, record.sourceName)
                            openEditor(grow = true)
                        },
                        onOpenFolderLibrary = { push(LibraryRoute) },
                        onOpenSettings = { push(SettingsRoute) },
                        onOpenAbout = { push(AboutRoute) },
                    )
                }
                entry<EditorRoute> {
                    // Only the top entry may show the editor: a predictive-back preview
                    // composes it before the pop commits, while its identity is still
                    // unreconciled.
                    if (!editorAuthorityReady || backStack.lastOrNull() != EditorRoute) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            SpectraLoadingIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.semantics {
                                    contentDescription = res.getString(R.string.editor_loading)
                                },
                            )
                        }
                    } else key(editorCompositionGeneration) {
                        // Full screen editing: system bars hide while the editor is on top
                        // and come back on any other screen.
                        ImmersiveSystemBars(enabled = settingsUi.fullScreenEditing)
                        androidx.compose.runtime.CompositionLocalProvider(
                            LocalImmersiveSystemBars provides settingsUi.fullScreenEditing,
                        ) {
                        EditorScreen(
                            dispatchers = dispatchers,
                            editorVm = editorVm,
                            exportVm = exportVm,
                            exportPresetVm = exportPresetVm,
                            filmPreviewVm = filmPreviewVm,
                            printPreviewVm = printPreviewVm,
                            presetPreviewVm = presetPreviewVm,
                            presetVm = presetVm,
                            toolVm = toolVm,
                            versionsVm = versionsVm,
                            viewerVm = viewerVm,
                            incomingImageIntent = incomingImageIntent,
                            launcherShortcut = launcherShortcut,
                            setEditorShortcutHandler = { host.editorShortcutHandler = it },
                            heldDropPermissions = heldDropPermissions,
                            requestDragAndDropPermissions = { host.requestDragAndDropPermissions(it) },
                            lifecycle = host.lifecycle,
                            onBackPressedDispatcher = host.onBackPressedDispatcher,
                            settings = settings,
                            restoration = activeRestoration,
                            sessionRestoreNotice = pendingSessionRestoreNotice,
                            onSessionRestoreNoticeConsumed = { pendingSessionRestoreNotice = null },
                            onSessionCheckpoint = acceptEditorSession,
                            activeCategoryState = editorCategory,
                            onOpenSettings = { push(SettingsRoute) },
                            onOpenAbout = { push(AboutRoute) },
                            onOpenLibrary = { popToLightbox() },
                            onOpenCamera = { push(CameraRoute) },
                            onProfileGroups = { f, p -> settingsFilmGroups = f; settingsPrintGroups = p },
                            onOpenFilmCurves = { id, name ->
                                FilmCurvesRoute(id, name).let { lastFilmCurves = it; push(it) }
                            },
                            onOpenPrintCurves = { id, name ->
                                PrintCurvesRoute(id, name).let { lastPrintCurves = it; push(it) }
                            },
                            onSettingsAction = onSettingsAction,
                        )
                        }
                    }
                }
                entry<SettingsRoute> {
                    SettingsDestination(
                        onBack = { pop() },
                        onOpenDetail = { detail ->
                            push(
                                when (detail) {
                                    SettingsDetail.ABOUT -> AboutRoute
                                    SettingsDetail.HOW_TO -> HowToRoute
                                    SettingsDetail.DIAGNOSTICS -> DiagnosticsRoute
                                    SettingsDetail.LENS_CALIBRATION -> LensCalibrationRoute
                                    SettingsDetail.STORAGE -> StorageManagementRoute
                                },
                            )
                        },
                        detailContent = { detail, open ->
                            SettingsDetailContent(
                                detail = detail,
                                onOpen = open,
                                lensCalibrationProfiles = settingsUi.lensCalibrationProfiles,
                                onSettingsAction = onSettingsAction,
                            )
                        },
                    ) { selected, open ->
                        SettingsScreen(
                            state = settingsUi,
                            onAction = onSettingsAction,
                            filmGroups = settingsFilmGroups,
                            printGroups = settingsPrintGroups,
                            onShowOnboarding = { showOnboarding = true; popToEditor() },
                            onOpenDiagnostics = { open(SettingsDetail.DIAGNOSTICS) },
                            onOpenAbout = { open(SettingsDetail.ABOUT) },
                            onOpenHowTo = { open(SettingsDetail.HOW_TO) },
                            onOpenLensCalibration = { open(SettingsDetail.LENS_CALIBRATION) },
                            onOpenStorageManagement = { open(SettingsDetail.STORAGE) },
                            updateUi = updateUi,
                            onUpdateAction = onUpdateAction,
                            selectedDetail = selected,
                        )
                    }
                }
                entry<LensCalibrationRoute> {
                    NavScaffold(stringResource(R.string.screen_settings_lens_calibration), onBack = { pop() }) {
                        LensCalibrationScreen(
                            profiles = settingsUi.lensCalibrationProfiles,
                            onAction = onSettingsAction,
                        )
                    }
                }
                entry<StorageManagementRoute> {
                    NavScaffold(stringResource(R.string.screen_settings_storage_management), onBack = { pop() }) {
                        StorageManagementScreen()
                    }
                }
                entry<DiagnosticsRoute> {
                    NavScaffold(stringResource(R.string.editor_nav_diagnostics), onBack = { pop() }) {
                        DiagnosticsScreen()
                    }
                }
                entry<AboutRoute> {
                    VoraGlassScreenScaffold(
                        title = stringResource(R.string.editor_action_about),
                        onBack = { pop() },
                    ) {
                        AboutScreen(onOpenHowTo = { push(HowToRoute) })
                    }
                }
                entry<HowToRoute> {
                    NavScaffold(stringResource(R.string.screen_howto_title), onBack = { pop() }) {
                        // Header supplied by the scaffold above, so the guide draws none.
                        HowToUseScreen(onBack = null)
                    }
                }
                entry<LibraryRoute> {
                    // Scoped to this entry (#453): cleared when the Library is popped. Its
                    // writes run on the app's process scope, so leaving never cuts one short.
                    val libraryVm: LibraryViewModel =
                        viewModel(factory = ctx.appContainer.viewModelFactory)
                    val albumsVm: AlbumsViewModel =
                        viewModel(factory = ctx.appContainer.viewModelFactory)
                    val galleryVm: GalleryViewModel =
                        viewModel(factory = ctx.appContainer.viewModelFactory)
                    LibraryDestination(
                        vm = libraryVm,
                        albumsVm = albumsVm,
                        galleryVm = galleryVm,
                        currentUri = activeRestoration.source.uri,
                        onBack = { pop() },
                        onOpen = { uri, frames ->
                            // The frames on screen, in grid order (the folder after sort,
                            // filter and search, or the open album), so a sideways swipe on
                            // the photo in the editor steps to the next or previous frame the
                            // user was looking at.
                            PhotoBrowse.frames = frames.map {
                                BrowseFrame(it.documentUri, it.isRaw)
                            }
                            // The same dispatch as a shared or picked file: the editor
                            // consumes it once it is the top entry again. Popping (not
                            // pushing) the editor keeps Back from reopening the Library.
                            incomingImageIntent.value = Intent(Intent.ACTION_VIEW, uri)
                            growIntoEditor = true
                            popToEditor()
                        },
                    )
                }
                entry<CameraRoute> {
                    com.spectrafilm.app.camera.CameraScreen(
                        isActiveDestination = screen == Screen.CAMERA,
                        preferredCaptureFormat = settingsUi.cameraCaptureFormat,
                        volumeKeyShutterEnabled = settingsUi.volumeKeyShutter,
                        onSetCaptureFormat = { fmt ->
                            onSettingsAction(SettingsAction.SetCameraCaptureFormat(fmt))
                        },
                        setVolumeShutterHandler = { handler ->
                            host.cameraVolumeShutterHandler = handler
                        },
                        onBack = { pop() },
                        onOpenLightbox = { popToLightbox() },
                        onOpenInEditor = { uri, displayName ->
                            val ready = com.spectrafilm.app.camera.CaptureFilmRoll.records.value
                                .filter { it.status == com.spectrafilm.app.camera.DevelopStatus.READY }
                            if (ready.isNotEmpty()) {
                                PhotoBrowse.frames = ready.map { BrowseFrame(it.sourceUri, it.isRaw) }
                            }
                            incomingImageIntent.value = Intent(Intent.ACTION_VIEW, uri)
                                .putExtra(Intent.EXTRA_TITLE, displayName)
                            openEditor(grow = true)
                        },
                    )
                }
                entry<FilmCurvesRoute> { route ->
                    ProfileCurvesScreen(
                        profileId = route.profileId,
                        displayName = route.displayName,
                        onBack = { pop() },
                    )
                }
                entry<PrintCurvesRoute> { route ->
                    ProfileCurvesScreen(
                        profileId = route.profileId,
                        displayName = route.displayName,
                        onBack = { pop() },
                    )
                }
            },
        )

        shares.offeredRecipe?.let { recipe ->
            RecipeImportDialog(
                incoming = recipe,
                editPhoto = { shares.finishRecipe(editPhoto = true) },
                dismiss = { shares.finishRecipe(editPhoto = false) },
            )
        }

        val shareMessages = remember { SnackbarHostState() }
        val notice = shares.notice
        val importing = shares.progress != null
        LaunchedEffect(notice, importing) {
            if (notice == null || importing) return@LaunchedEffect
            val message = if (notice == R.string.share_limit) {
                res.getString(notice, ExternalShareHandler.LIMIT)
            } else res.getString(notice)
            shareMessages.showSnackbar(message)
            shares.notice = null
        }
        SnackbarHost(
            hostState = shareMessages,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(bottom = if (screen == Screen.LIGHTBOX) 156.dp else 88.dp),
        ) { data ->
            Snackbar(containerColor = SpektraBrand.lightboxSurface, contentColor = SpektraBrand.onCanvas) {
                Text(data.visuals.message, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }

        if (showOnboarding && screen == Screen.EDITOR) {
            WelcomeFlow(onFinish = { settings.seenOnboarding = true; showOnboarding = false })
        }

        // Quick help stays available on demand from More, without auto-popping over the
        // minimalist Grain Darkroom Single-Dial Editor on first open.
        if (quickHelp.sheetOpen && screen == Screen.EDITOR) {
            QuickHelpSheet(quickHelp, onOpenGuide = { push(HowToRoute) })
        }
        if (screen == Screen.EDITOR) QuickHelpPulse(quickHelp)
    }
    }
}

/**
 * A sub-screen frame: M3 `Scaffold` with a medium top app bar (back, title, actions), the
 * same family as the editor's app bar. The title starts large under the bar and folds into
 * it as the content scrolls (exit-until-collapsed), as the kit's list and gallery screens
 * do. Content is inset for the system bars by the Scaffold.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun NavScaffold(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    // A contextual (selection) app bar leads with Close, not Back: it ends the mode and stays
    // on the screen (m3-design-language, components-navigation "Contextual selection mode").
    closeNavigation: Boolean = false,
    floatingActionButton: @Composable () -> Unit = {},
    // In Scaffold's own slot a snackbar is laid out ABOVE the FAB; drawn inside [content] it
    // sat under it, and the FAB swallowed taps on the snackbar's action (Undo).
    snackbarHost: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    androidx.compose.material3.Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = floatingActionButton,
        snackbarHost = snackbarHost,
        topBar = {
            // M3 Expressive flexible bar: larger emphasized title that folds into the bar.
            MediumFlexibleTopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    actionIconContentColor = MaterialTheme.colorScheme.onBackground,
                ),
                title = {
                    Text(
                        title,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            if (closeNavigation) SpectraIcons.Cancel else SpectraIcons.Back,
                            contentDescription = stringResource(
                                if (closeNavigation) R.string.screen_close else R.string.editor_nav_back,
                            ),
                        )
                    }
                },
                actions = actions,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding),
        ) { content() }
    }
}

/** The app once settings are loaded: theme from the saved settings, then [AppRoot]. */
@Composable
internal fun AppContent(host: AppHost, settings: AppSettings) {
    val settingsVm = host.settingsVm
    val updateVm = host.updateVm
    val settingsUi by settingsVm.uiState.collectAsStateWithLifecycle()
    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        var cur: Context? = view.context
        while (cur is android.content.ContextWrapper && cur !is android.app.Activity) {
            cur = cur.baseContext
        }
        val window = (cur as? android.app.Activity)?.window ?: return@SideEffect
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }
    val updateUi by updateVm.uiState.collectAsStateWithLifecycle()
    // Launch-time "what's new" check: at most daily, off in Settings, never on Play.
    LaunchedEffect(Unit) { updateVm.onAction(UpdateAction.AutoCheck) }
    SpektraTheme {
        AppRoot(
            host = host,
            settings = settings,
            settingsUi = settingsUi,
            onSettingsAction = settingsVm::onAction,
            updateUi = updateUi,
            onUpdateAction = updateVm::onAction,
        )
        updateUi.offer?.let { offer -> UpdateDialog(offer, updateVm::onAction) }
    }
}
