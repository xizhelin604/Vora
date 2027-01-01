/*
 * Spektrafilm for Android — Grain darkroom Single-Dial Editor layout (Liquid Glass). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Immersive full-bleed darkroom editor shell wrapping EditorScreen's existing preview, sidecar
 * recipe, undo/redo history, crop, and export infrastructure:
 *   - Full-bleed photo canvas extending beneath floating top & bottom Liquid Glass controls so
 *     zooming/panning reveals live glass refraction, while resting fit remains centered & legible
 *   - Floating Liquid Glass top controls: Back circle, Film/Paper capsule selector, and action capsule
 *   - Floating independent Grain slider Liquid Glass capsule above the dial
 *   - Floating Liquid Glass Single Dial panel with 5 parameter tabs (曝光 / 白平衡 / Tint / 高光 / 肤色)
 */
package com.spectrafilm.app.editor

import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.CustomPreset
import com.spectrafilm.app.CustomPresetLookParams
import com.spectrafilm.app.CustomPresetLutCache
import com.spectrafilm.app.CustomPresetRenameResult
import com.spectrafilm.app.CustomPresetRules
import com.spectrafilm.app.CustomPresetSaveResult
import com.spectrafilm.app.DropdownGroup
import com.spectrafilm.app.EditorTopBarLayoutPolicy
import com.spectrafilm.app.GrainAmberUnderline
import com.spectrafilm.app.GrainAspectOrientation
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainGlassButton
import com.spectrafilm.app.GrainGlassConfig
import com.spectrafilm.app.GrainGlassDropdownMenu
import com.spectrafilm.app.GrainGlassDropdownMenuItem
import com.spectrafilm.app.GrainGlassMenuDivider
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.HoldIconButton
import com.spectrafilm.app.LocalHideCanvasFrameCounter
import com.spectrafilm.app.ManageCustomPresetDialog
import com.spectrafilm.app.ParamsState
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SaveCustomPresetDialog
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraHaptics
import com.spectrafilm.app.appContainer
import com.spectrafilm.app.computeInlineStockPanelHeightDp
import com.spectrafilm.app.computeLandscapeBottomDeckMaxHeightDp
import com.spectrafilm.app.lightbox.DarkSystemBars
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.launch
import kotlin.math.hypot

private enum class DarkroomBottomDeckMode {
    DIAL,
    STOCK_PANEL,
    CROP,
}

@Composable
internal fun GrainDarkroomEditorBody(
    state: ParamsState,
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    canUndo: Boolean,
    canRedo: Boolean,
    hasPhoto: Boolean,
    previewBusy: Boolean,
    decoding: Boolean,
    redevelopingFullRes: Boolean,
    exportVisible: Boolean,
    exporting: Boolean,
    cropOpen: Boolean,
    onBack: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onShowHistory: () -> Unit,
    onRedevelop: () -> Unit,
    onExport: () -> Unit,
    onOpenCrop: () -> Unit,
    onResetLookDefaults: () -> Unit,
    onPhotoInfo: (() -> Unit)?,
    onSwitchToProMode: () -> Unit,
    onParamsMutated: () -> Unit,
    onInteractingChange: (Boolean) -> Unit,
    onShareRecipe: (() -> Unit)? = null,
    onShowMessage: (String) -> Unit = {},
    snackbarHost: androidx.compose.material3.SnackbarHostState? = null,
    frameCounterPosition: Int? = null,
    frameCounterCount: Int = 0,
    folderStripOpen: Boolean = false,
    onToggleFolderStrip: (() -> Unit)? = null,
    cropPanelContent: @Composable ColumnScope.() -> Unit,
    previewRegion: @Composable (fitTopInset: Dp, fitBottomInset: Dp) -> Unit,
) {
    DarkSystemBars()

    val ctx = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val hazeState = rememberHazeState()
    val container = remember(ctx) { ctx.appContainer }
    val customPresets by container.customPresets.presets.collectAsStateWithLifecycle()

    var activeParam by rememberSaveable { mutableStateOf(GrainDialParam.EXPOSURE) }
    var stockPanelOpen by remember { mutableStateOf(false) }
    var aspectStripOpen by remember { mutableStateOf(false) }
    var saveCustomPresetOpen by remember { mutableStateOf(false) }
    var managingCustomPreset by remember { mutableStateOf<CustomPreset?>(null) }
    val currentAspectRatio = GrainAspectRatio.fromId(state.aspectRatio)

    LaunchedEffect(cropOpen) {
        if (cropOpen) {
            stockPanelOpen = false
            aspectStripOpen = false
        }
    }

    BackHandler(enabled = stockPanelOpen) {
        stockPanelOpen = false
    }

    // Measured safe insets derived directly from the weight(1f) preview viewport so the resting
    // fit position adapts cleanly across 16:9 short, 20:9 standard, and 21:9 tall screens while
    // panning/zooming glides seamlessly underneath the floating Liquid Glass controls.
    var rootHeightPx by remember { mutableStateOf(0f) }
    var rootTopPx by remember { mutableStateOf(0f) }
    var topChromeHeightDp by remember { mutableStateOf(88.dp) }
    var bottomChromeHeightDp by remember { mutableStateOf(224.dp) }

    val availablePrintIds = remember(printGroups) {
        printGroups.flatMap { g -> g.options.map { it.id } }
    }

    val filmTitle = remember(
        state.filmProfile,
        state.printProfile,
        state.scanFilm,
        state.grainPresetId,
        state.customPresetId,
        state.customPresetName,
        customPresets,
    ) {
        GrainFilmLibrary.displayNameForState(ctx, state, customPresets)
    }
    val accentColor = remember(state.filmProfile, state.grainPresetId) {
        Color(GrainFilmLibrary.accentArgbForStock(state.filmProfile, state.grainPresetId))
    }

    val disabledParams = GrainDialModel.disabledParams(state)
    LaunchedEffect(disabledParams) {
        if (activeParam in disabledParams) {
            activeParam = GrainDialParam.EXPOSURE
        }
    }

    val effectiveParam = if (activeParam in disabledParams) GrainDialParam.EXPOSURE else activeParam
    val activeValue = GrainDialModel.readValue(state, effectiveParam)
    val grainPercent = GrainDialModel.readGrainPercent(state)
    val modifiedFlags = mapOf(
        GrainDialParam.EXPOSURE to GrainDialModel.isModified(state, GrainDialParam.EXPOSURE),
        GrainDialParam.WB_TEMP to GrainDialModel.isModified(state, GrainDialParam.WB_TEMP),
        GrainDialParam.WB_TINT to GrainDialModel.isModified(state, GrainDialParam.WB_TINT),
        GrainDialParam.HIGHLIGHTS to GrainDialModel.isModified(state, GrainDialParam.HIGHLIGHTS),
        GrainDialParam.SKIN_TONE to GrainDialModel.isModified(state, GrainDialParam.SKIN_TONE),
    )
    val developingBusy = previewBusy || decoding || redevelopingFullRes

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SpektraBrand.canvasNearBlack)
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInRoot()
                rootTopPx = bounds.top
                rootHeightPx = bounds.height
            },
    ) {
        val isLandscape = maxWidth > maxHeight
        val showFrameCounterInTopBar = isLandscape &&
            frameCounterPosition != null &&
            frameCounterCount >= 2 &&
            onToggleFolderStrip != null
        val inlineStockPanelHeight = remember(maxHeight, isLandscape) {
            computeInlineStockPanelHeightDp(maxHeight.value, isLandscape).dp
        }
        val landscapeBottomDeckMaxHeight = remember(maxHeight) {
            computeLandscapeBottomDeckMaxHeightDp(maxHeight.value).dp
        }
        val bottomDeckMode = when {
            cropOpen -> DarkroomBottomDeckMode.CROP
            stockPanelOpen -> DarkroomBottomDeckMode.STOCK_PANEL
            else -> DarkroomBottomDeckMode.DIAL
        }

        // --- Layer 1: Full-bleed Photo Preview Canvas (extends under floating glass controls) ---
        // In landscape (maxWidth > maxHeight), apply displayCutoutPadding() so the preview canvas
        // and its overlays stay clear of camera punch-holes/notches while preserving vertical space.
        // When the inline stock panel or aspect strip is open, a light non-consuming tap on the
        // unobstructed canvas dismisses it back to the Single Dial without ever blocking pinch-zoom,
        // double-tap, long-press original peek, or HorizontalPager swipe.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isLandscape) Modifier.displayCutoutPadding() else Modifier)
                .hazeSource(hazeState)
                .then(
                    if (stockPanelOpen || aspectStripOpen) {
                        Modifier.pointerInput(Unit) {
                            val touchSlop = viewConfiguration.touchSlop
                            val longPressMs = viewConfiguration.longPressTimeoutMillis
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    requireUnconsumed = false,
                                    pass = PointerEventPass.Final,
                                )
                                val downPos = down.position
                                val downTime = down.uptimeMillis
                                var cancelled = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                    val pressedCount = event.changes.count { it.pressed }
                                    if (pressedCount > 1) {
                                        cancelled = true
                                    }
                                    val tracked = event.changes.firstOrNull { it.id == down.id }
                                    if (tracked != null) {
                                        val dx = (tracked.position.x - downPos.x).toDouble()
                                        val dy = (tracked.position.y - downPos.y).toDouble()
                                        if (hypot(dx, dy) > touchSlop) {
                                            cancelled = true
                                        }
                                    }
                                    if (pressedCount == 0) {
                                        val elapsed = (tracked?.uptimeMillis ?: downTime) - downTime
                                        if (!cancelled && elapsed < longPressMs) {
                                            stockPanelOpen = false
                                            aspectStripOpen = false
                                        }
                                        break
                                    }
                                }
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val topSafeMargin = if (isLandscape) 2.dp else 6.dp
            val bottomSafeMargin = if (isLandscape) 3.dp else 8.dp
            CompositionLocalProvider(LocalHideCanvasFrameCounter provides showFrameCounterInTopBar) {
                previewRegion(topChromeHeightDp + topSafeMargin, bottomChromeHeightDp + bottomSafeMargin)
            }
        }

        // --- Layer 2: Multi-aspect-ratio Chrome Column (Top Bar + weight(1f) Preview Slot + Bottom Deck) ---
        // displayCutoutPadding() on the Column protects punch-hole/notch edges across portrait and
        // landscape; inner statusBarsPadding() and navigationBarsPadding() consume remaining insets
        // without double-padding.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .displayCutoutPadding(),
        ) {
            // Top Floating Liquid Glass Chrome + Non-Destructive Aspect Switcher
            ProvideGrainHudDensity {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GrainEditorTopBar(
                        hazeState = hazeState,
                        filmTitle = filmTitle,
                        accentColor = accentColor,
                        aspectRatio = currentAspectRatio,
                        aspectStripOpen = aspectStripOpen,
                        stockPanelOpen = stockPanelOpen,
                        compactLandscape = isLandscape,
                        frameCounterPosition = if (showFrameCounterInTopBar) frameCounterPosition else null,
                        frameCounterCount = if (showFrameCounterInTopBar) frameCounterCount else 0,
                        folderStripOpen = folderStripOpen,
                        onToggleFolderStrip = if (showFrameCounterInTopBar) onToggleFolderStrip else null,
                        canUndo = canUndo,
                        canRedo = canRedo,
                        hasPhoto = hasPhoto,
                        developingBusy = developingBusy,
                        exportVisible = exportVisible,
                        exporting = exporting,
                        onBack = onBack,
                        onOpenStockSheet = {
                            GrainHaptics.detentTick(ctx)
                            aspectStripOpen = false
                            stockPanelOpen = !stockPanelOpen
                        },
                        onToggleAspectStrip = {
                            GrainHaptics.detentTick(ctx)
                            stockPanelOpen = false
                            aspectStripOpen = !aspectStripOpen
                        },
                        onUndo = onUndo,
                        onRedo = onRedo,
                        onShowHistory = onShowHistory,
                        onRedevelop = {
                            GrainHaptics.detentTick(ctx)
                            onRedevelop()
                        },
                        onExport = onExport,
                        onOpenCrop = {
                            stockPanelOpen = false
                            aspectStripOpen = false
                            onOpenCrop()
                        },
                        onResetLookDefaults = onResetLookDefaults,
                        onShareRecipe = onShareRecipe,
                        onSaveAsCustomPreset = { saveCustomPresetOpen = true },
                        onPhotoInfo = onPhotoInfo,
                        onSwitchToProMode = onSwitchToProMode,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    AnimatedVisibility(
                        visible = aspectStripOpen && !cropOpen && hasPhoto,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        GrainEditorAspectStrip(
                            hazeState = hazeState,
                            selected = currentAspectRatio,
                            onSelect = { chosen ->
                                if (state.aspectRatio != chosen.id || state.crop) {
                                    state.aspectRatio = chosen.id
                                    state.aspectOrientation = GrainAspectOrientation.DEFAULT_ID
                                    // Switching aspect ratio non-destructively clears any manual freeform crop
                                    // so selecting 4:3 cleanly restores the full original 4:3 negative.
                                    if (state.crop) {
                                        state.crop = false
                                        state.cropCenter = 0.5f to 0.5f
                                        state.cropSize = 0.1f to 0.1f
                                    }
                                    onParamsMutated()
                                }
                                GrainHaptics.detentTick(ctx)
                                aspectStripOpen = false
                            },
                        )
                    }
                }
            }

            // Adaptive Preview Viewport Slot (weight(1f)) — strictly passive layout spacer with
            // ZERO pointerInput modifiers so all canvas touch gestures (pinch zoom, double-tap,
            // press-and-hold original peek, HorizontalPager swipe) pass straight through to Layer 1.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag(GrainLayoutTestTags.EDITOR_PREVIEW_VIEWPORT)
                    .onGloballyPositioned { coords ->
                        if (rootHeightPx > 0f) {
                            val b = coords.boundsInRoot()
                            val topPx = (b.top - rootTopPx).coerceAtLeast(0f)
                            val bottomPx = ((rootTopPx + rootHeightPx) - b.bottom).coerceAtLeast(0f)
                            with(density) {
                                topChromeHeightDp = topPx.toDp()
                                bottomChromeHeightDp = bottomPx.toDp()
                            }
                        }
                    },
            ) {
                if (snackbarHost != null) {
                    androidx.compose.material3.SnackbarHost(
                        hostState = snackbarHost,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 11.dp, start = 16.dp, end = 16.dp),
                        snackbar = { data ->
                            com.spectrafilm.app.VoraSmokedGlassSnackbar(
                                snackbarData = data,
                                hazeState = hazeState,
                                backdropColor = SpektraBrand.canvasNearBlack,
                            )
                        },
                    )
                }
            }

            // Bottom Floating Liquid Glass Control Deck (protected by navigationBarsPadding & HUD font clamp)
            // In landscape (maxWidth > maxHeight), cap the dial deck height so the preview canvas
            // always retains generous vertical space instead of shrinking into a postage stamp.
            ProvideGrainHudDensity {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(bottom = if (isLandscape) 4.dp else 10.dp)
                        .then(
                            if (isLandscape && bottomDeckMode == DarkroomBottomDeckMode.DIAL) {
                                Modifier.heightIn(max = landscapeBottomDeckMaxHeight)
                            } else {
                                Modifier
                            },
                        )
                        .testTag(GrainLayoutTestTags.EDITOR_BOTTOM_DECK),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    AnimatedContent(
                        targetState = bottomDeckMode,
                        transitionSpec = {
                            (fadeIn(tween(170)) + slideInVertically(tween(190)) { it / 8 })
                                .togetherWith(fadeOut(tween(120)))
                        },
                        label = "darkroomBottomDeckMode",
                    ) { mode ->
                        when (mode) {
                            DarkroomBottomDeckMode.CROP -> {
                                GrainGlassSurface(
                                    hazeState = hazeState,
                                    shape = RoundedCornerShape(GrainGlassConfig.panelRadius),
                                    backdropColor = SpektraBrand.canvasNearBlack,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp),
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        content = cropPanelContent,
                                    )
                                }
                            }
                            DarkroomBottomDeckMode.STOCK_PANEL -> {
                                // Non-obstructive inline film & paper comparison panel (~36%–40% height,
                                // zero fullscreen scrim, stays open on tap for rapid A/B comparison).
                                GrainInlineStockPanel(
                                    hazeState = hazeState,
                                    panelHeight = inlineStockPanelHeight,
                                    filmGroups = filmGroups,
                                    printGroups = printGroups,
                                    activeFilmId = state.filmProfile,
                                    activePrintId = state.printProfile,
                                    scanFilm = state.scanFilm,
                                    activePresetId = state.grainPresetId,
                                    activeCustomPresetId = state.customPresetId,
                                    customPresets = customPresets,
                                    paperGrade = state.paperGrade,
                                    onSelectPreset = { preset ->
                                        GrainFilmLibrary.applyPresetToEditor(state, preset)
                                        onParamsMutated()
                                    },
                                    onSelectCustomPreset = { custom ->
                                        CustomPresetRules.applyToEditor(state, custom)
                                        onParamsMutated()
                                    },
                                    onLongPressCustomPreset = { custom ->
                                        managingCustomPreset = custom
                                    },
                                    onSaveAsCustomPreset = { saveCustomPresetOpen = true },
                                    onSelectFilm = { newFilmId ->
                                        GrainFilmLibrary.applyFilmChangeToEditor(
                                            ctx = ctx,
                                            state = state,
                                            newFilmId = newFilmId,
                                            availablePrints = availablePrintIds,
                                        )
                                        onParamsMutated()
                                    },
                                    onSelectPrint = { newPrintId ->
                                        GrainFilmLibrary.applyPrintChangeToEditor(state, newPrintId)
                                        onParamsMutated()
                                    },
                                    onToggleScanFilm = { slide ->
                                        state.scanFilm = slide
                                        onParamsMutated()
                                    },
                                    onSelectPaperGrade = { grade ->
                                        state.paperGrade = grade
                                        onParamsMutated()
                                    },
                                    onDismiss = { stockPanelOpen = false },
                                )
                            }
                            DarkroomBottomDeckMode.DIAL -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (isLandscape) Modifier.widthIn(max = 600.dp) else Modifier),
                                    verticalArrangement = Arrangement.spacedBy(if (isLandscape) 4.dp else 8.dp),
                                ) {
                                    // Independent one-handed Grain slider floating as a Liquid Glass capsule.
                                    val showVignetteToggle = GrainFilmLibrary.isNegativeLook(state) ||
                                        kotlin.math.abs(state.vignette) >= 0.25f
                                    DarkroomGrainSlider(
                                        grainPercent = grainPercent,
                                        onGrainChange = { pct ->
                                            GrainDialModel.writeGrainPercent(state, pct)
                                            onParamsMutated()
                                        },
                                        onResetGrain = {
                                            GrainDialModel.writeGrainPercent(state, 0f)
                                            onParamsMutated()
                                        },
                                        onInteractingChange = onInteractingChange,
                                        hazeState = hazeState,
                                        vignettePercent = if (showVignetteToggle) state.vignette else null,
                                        onToggleVignette = if (showVignetteToggle) {
                                            {
                                                state.vignette = if (kotlin.math.abs(state.vignette) >= 0.25f) {
                                                    0f
                                                } else {
                                                    com.spectrafilm.app.RicohNegativeGrade.BASE_VIGNETTE
                                                }
                                                onParamsMutated()
                                            }
                                        } else null,
                                        compact = isLandscape,
                                        modifier = Modifier.testTag(GrainLayoutTestTags.EDITOR_GRAIN_SLIDER),
                                    )

                                    // Single Dial floating as a Liquid Glass rounded panel.
                                    GrainSingleDial(
                                        activeParam = effectiveParam,
                                        value = activeValue,
                                        modifiedFlags = modifiedFlags,
                                        disabledParams = disabledParams,
                                        onSelectParam = { activeParam = it },
                                        onValueChange = { param, nextVal ->
                                            GrainDialModel.writeValue(state, param, nextVal)
                                            onParamsMutated()
                                        },
                                        onResetParam = { param ->
                                            GrainDialModel.resetValue(state, param)
                                            onParamsMutated()
                                        },
                                        onInteractingChange = onInteractingChange,
                                        hazeState = hazeState,
                                        compact = isLandscape,
                                        modifier = Modifier.testTag(GrainLayoutTestTags.EDITOR_SINGLE_DIAL),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (saveCustomPresetOpen) {
            val baseId = CustomPresetRules.inferBaseFilmId(state)
            val baseName = GrainFilmLibrary.findQuickPresetById(baseId)?.displayName ?: "Clear"
            SaveCustomPresetDialog(
                initialName = state.customPresetName,
                baseFilmDisplayName = baseName,
                existingPresets = customPresets,
                onConfirmSave = { trimmedName, allowOverwrite ->
                    val look = CustomPresetLookParams.fromParamsState(state)
                    scope.launch {
                        container.customPresets.saveOrOverwriteIo(
                            rawName = trimmedName,
                            baseFilmId = baseId,
                            look = look,
                            allowOverwrite = allowOverwrite,
                        ).onFailure { err ->
                            onShowMessage("保存预设失败：${err.message ?: "存储异常"}")
                        }.onSuccess { result ->
                            when (result) {
                                is CustomPresetSaveResult.Saved -> {
                                    state.customPresetId = result.preset.id
                                    state.customPresetName = result.preset.name
                                    onParamsMutated()
                                    VoraHaptics.performAdjustActivated(ctx, view)
                                    val msg = if (result.overwritten) {
                                        "已覆盖更新预设「${result.preset.name}」"
                                    } else {
                                        "已保存预设「${result.preset.name}」"
                                    }
                                    onShowMessage(msg)
                                    saveCustomPresetOpen = false
                                    container.processScope.launch(container.dispatchers.default) {
                                        CustomPresetLutCache.getOrBakeViewfinderLut(ctx, result.preset)
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }
                },
                onDismiss = { saveCustomPresetOpen = false },
            )
        }

        managingCustomPreset?.let { target ->
            ManageCustomPresetDialog(
                preset = target,
                existingPresets = customPresets,
                onRename = { id, newName ->
                    scope.launch {
                        container.customPresets.renameIo(id, newName)
                            .onFailure { err ->
                                onShowMessage("重命名预设失败：${err.message ?: "存储异常"}")
                            }
                            .onSuccess { res ->
                                if (res is CustomPresetRenameResult.Renamed) {
                                    if (state.customPresetId == id) {
                                        state.customPresetName = res.preset.name
                                        onParamsMutated()
                                    }
                                    VoraHaptics.performAdjustActivated(ctx, view)
                                    onShowMessage("已重命名为「${res.preset.name}」")
                                    managingCustomPreset = null
                                }
                            }
                    }
                },
                onDelete = { toDelete ->
                    scope.launch {
                        container.customPresets.deleteIo(toDelete.id)
                            .onFailure { err ->
                                onShowMessage("删除预设失败：${err.message ?: "存储异常"}")
                            }
                            .onSuccess {
                                VoraHaptics.performAdjustActivated(ctx, view)
                                onShowMessage("已删除预设「${toDelete.name}」")
                                managingCustomPreset = null
                            }
                    }
                },
                onDismiss = { managingCustomPreset = null },
            )
        }
    }
}

@Composable
private fun GrainEditorAspectStrip(
    hazeState: HazeState,
    selected: GrainAspectRatio,
    onSelect: (GrainAspectRatio) -> Unit,
) {
    GrainGlassSurface(
        hazeState = hazeState,
        shape = CircleShape,
        backdropColor = SpektraBrand.canvasNearBlack,
        clear = false,
        modifier = Modifier.padding(horizontal = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GrainAspectRatio.entries.forEach { ratio ->
                val isSelected = ratio == selected
                Column(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onSelect(ratio) }
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = ratio.label,
                            color = if (isSelected) {
                                SpektraBrand.cameraAccentAmber
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.84f)
                            },
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                        ratio.tag?.let { tag ->
                            Text(
                                text = tag,
                                color = if (isSelected) {
                                    SpektraBrand.cameraAccentAmber.copy(alpha = 0.85f)
                                } else {
                                    SpektraBrand.onCanvas.copy(alpha = 0.48f)
                                },
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                    GrainAmberUnderline(selected = isSelected, selectedWidth = 14.dp)
                }
            }
        }
    }
}

@Composable
internal fun GrainEditorTopBar(
    hazeState: HazeState,
    filmTitle: String,
    accentColor: Color,
    aspectRatio: GrainAspectRatio,
    aspectStripOpen: Boolean,
    stockPanelOpen: Boolean = false,
    compactLandscape: Boolean = false,
    frameCounterPosition: Int? = null,
    frameCounterCount: Int = 0,
    folderStripOpen: Boolean = false,
    onToggleFolderStrip: (() -> Unit)? = null,
    canUndo: Boolean,
    canRedo: Boolean,
    hasPhoto: Boolean,
    developingBusy: Boolean,
    exportVisible: Boolean,
    exporting: Boolean,
    onBack: () -> Unit,
    onOpenStockSheet: () -> Unit,
    onToggleAspectStrip: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onShowHistory: () -> Unit,
    onRedevelop: () -> Unit,
    onExport: () -> Unit,
    onOpenCrop: () -> Unit,
    onResetLookDefaults: () -> Unit,
    onShareRecipe: (() -> Unit)? = null,
    onSaveAsCustomPreset: (() -> Unit)? = null,
    onPhotoInfo: (() -> Unit)?,
    onSwitchToProMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }

    ProvideGrainHudDensity {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxWidth()
                .testTag(GrainLayoutTestTags.EDITOR_TOP_BAR),
        ) {
            val spec = remember(maxWidth) { EditorTopBarLayoutPolicy.compute(maxWidth.value) }
            val pillHeight = if (compactLandscape) 36.dp else spec.pillHeightDp.dp
            val slotWidth = spec.actionSlotWidthDp.dp

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = spec.outerHorizontalPaddingDp.dp,
                        vertical = if (compactLandscape) 4.dp else 8.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spec.capsuleSpacingDp.dp),
            ) {
                // 1. Floating Back Liquid Glass circle button (uniform 42.dp height)
                GrainGlassButton(
                    hazeState = hazeState,
                    onClick = onBack,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.canvasNearBlack,
                    modifier = Modifier
                        .size(pillHeight)
                        .testTag(GrainLayoutTestTags.EDITOR_BACK_BUTTON),
                ) {
                    Icon(
                        imageVector = SpectraIcons.Back,
                        contentDescription = stringResource(R.string.editor_nav_back),
                        tint = SpektraBrand.onCanvas,
                        modifier = Modifier.size(18.dp),
                    )
                }

                // 2. Single-line Preset Liquid Glass Capsule ("● Clear ▾" / "● Tungsten ▾")
                // Hosted inside a weight(1f) slot so it takes natural stadium-pill width without
                // stretching awkwardly on tablets or colliding with the aspect pill on narrow phones.
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    GrainGlassButton(
                        hazeState = hazeState,
                        onClick = onOpenStockSheet,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.canvasNearBlack,
                        accentRim = stockPanelOpen,
                        modifier = Modifier
                            .height(pillHeight)
                            .widthIn(min = 84.dp)
                            .testTag(GrainLayoutTestTags.EDITOR_PRESET_PILL),
                        contentPadding = PaddingValues(horizontal = spec.presetHorizontalPaddingDp.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.5.dp)
                                    .clip(CircleShape)
                                    .background(accentColor),
                            )
                            Text(
                                text = filmTitle,
                                color = if (stockPanelOpen) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .testTag(GrainLayoutTestTags.EDITOR_PRESET_TEXT),
                            )
                            Text(
                                text = if (stockPanelOpen) "▴" else "▾",
                                color = SpektraBrand.cameraAccentAmber,
                                fontSize = 10.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }

                // 3. Non-destructive aspect ratio Liquid Glass pill (4:3 / 3:2 / 1:1 / 65:24)
                val aspectHighlighted = !aspectRatio.isDefault || aspectStripOpen
                GrainGlassButton(
                    hazeState = hazeState,
                    onClick = onToggleAspectStrip,
                    enabled = hasPhoto,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.canvasNearBlack,
                    accentRim = aspectHighlighted,
                    modifier = Modifier
                        .height(pillHeight)
                        .testTag(GrainLayoutTestTags.EDITOR_ASPECT_PILL),
                    contentPadding = PaddingValues(horizontal = spec.aspectHorizontalPaddingDp.dp),
                ) {
                    Text(
                        text = aspectRatio.label,
                        color = if (aspectHighlighted) {
                            SpektraBrand.cameraAccentAmber
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = 0.88f)
                        },
                        style = TextStyle(
                            fontSize = 11.sp,
                            fontWeight = if (aspectHighlighted) FontWeight.Bold else FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                // 3b. Merged frame counter ("2 / 2") Liquid Glass pill in landscape top bar
                if (compactLandscape &&
                    frameCounterPosition != null &&
                    frameCounterCount >= 2 &&
                    onToggleFolderStrip != null
                ) {
                    GrainGlassButton(
                        hazeState = hazeState,
                        onClick = onToggleFolderStrip,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.canvasNearBlack,
                        accentRim = folderStripOpen,
                        modifier = Modifier
                            .height(pillHeight)
                            .testTag(GrainLayoutTestTags.EDITOR_FRAME_COUNTER_PILL),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.editor_folder_strip_counter,
                                frameCounterPosition,
                                frameCounterCount,
                            ),
                            color = if (folderStripOpen) {
                                SpektraBrand.cameraAccentAmber
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.90f)
                            },
                            style = TextStyle(
                                fontSize = 11.sp,
                                fontWeight = if (folderStripOpen) FontWeight.Bold else FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                // 4. Right-side action group unified into a matching 42.dp Liquid Glass capsule
                GrainGlassSurface(
                    hazeState = hazeState,
                    shape = CircleShape,
                    backdropColor = SpektraBrand.canvasNearBlack,
                    modifier = Modifier
                        .height(pillHeight)
                        .testTag(GrainLayoutTestTags.EDITOR_ACTION_CAPSULE),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxHeight()
                            .padding(horizontal = spec.actionCapsuleHorizontalPaddingDp.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        // Undo (tap = undo, hold = history)
                        if (spec.showUndoInline) {
                            HoldIconButton(
                                onClick = onUndo,
                                onHoldStart = onShowHistory,
                                holdLabel = stringResource(R.string.editor_history_title),
                                enabled = canUndo || canRedo,
                                modifier = Modifier
                                    .size(width = slotWidth, height = pillHeight)
                                    .testTag(GrainLayoutTestTags.EDITOR_UNDO_BUTTON),
                            ) {
                                Icon(
                                    imageVector = SpectraIcons.Undo,
                                    contentDescription = stringResource(R.string.editor_action_undo),
                                    tint = if (canUndo) SpektraBrand.onCanvas else SpektraBrand.onCanvas.copy(alpha = 0.30f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        // Redo (shown inline on wide screens >= 400.dp; folded into More menu on narrow screens)
                        if (spec.showRedoInline) {
                            IconButton(
                                onClick = onRedo,
                                enabled = canRedo,
                                modifier = Modifier
                                    .size(width = slotWidth, height = pillHeight)
                                    .testTag(GrainLayoutTestTags.EDITOR_REDO_BUTTON),
                            ) {
                                Icon(
                                    imageVector = SpectraIcons.Redo,
                                    contentDescription = stringResource(R.string.editor_action_redo),
                                    tint = if (canRedo) SpektraBrand.onCanvas else SpektraBrand.onCanvas.copy(alpha = 0.30f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        // Hairline separator + explicit Re-develop ("重冲") inline on wide screens (>= 400.dp)
                        if (spec.showRedevelopInline) {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 2.dp)
                                    .size(width = 0.75.dp, height = 14.dp)
                                    .background(SpektraBrand.onCanvas.copy(alpha = 0.18f)),
                            )

                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .clip(CircleShape)
                                    .clickable(enabled = hasPhoto && !developingBusy, onClick = onRedevelop)
                                    .padding(horizontal = 5.dp)
                                    .testTag(GrainLayoutTestTags.EDITOR_REDEVELOP_BUTTON),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (developingBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 1.6.dp,
                                        color = SpektraBrand.cameraAccentAmber,
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.grain_redevelop_action),
                                        color = if (hasPhoto) {
                                            SpektraBrand.cameraAccentAmber
                                        } else {
                                            SpektraBrand.onCanvas.copy(alpha = 0.36f)
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }

                        // Export icon (always preserved inline when exportVisible)
                        if (exportVisible) {
                            IconButton(
                                onClick = onExport,
                                enabled = !exporting,
                                modifier = Modifier
                                    .size(width = slotWidth, height = pillHeight)
                                    .testTag(GrainLayoutTestTags.EDITOR_EXPORT_BUTTON),
                            ) {
                                if (exporting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 1.6.dp,
                                        color = SpektraBrand.cameraAccentAmber,
                                    )
                                } else {
                                    Icon(
                                        imageVector = SpectraIcons.Export,
                                        contentDescription = stringResource(R.string.editor_action_export),
                                        tint = SpektraBrand.onCanvas,
                                        modifier = Modifier.size(17.dp),
                                    )
                                }
                            }
                        }

                        // Compact More menu (hosts folded low-frequency actions on narrow screens)
                        Box {
                            IconButton(
                                onClick = { menuOpen = true },
                                modifier = Modifier
                                    .size(width = slotWidth, height = pillHeight)
                                    .testTag(GrainLayoutTestTags.EDITOR_MORE_BUTTON),
                            ) {
                                Icon(
                                    imageVector = SpectraIcons.More,
                                    contentDescription = stringResource(R.string.editor_action_more),
                                    tint = SpektraBrand.onCanvas.copy(alpha = 0.85f),
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                            GrainGlassDropdownMenu(
                                expanded = menuOpen,
                                onDismissRequest = { menuOpen = false },
                            ) {
                                val hasFoldedActions = spec.foldRedevelopToMenu || spec.foldUndoToMenu || spec.foldRedoToMenu
                                if (spec.foldRedevelopToMenu) {
                                    GrainGlassDropdownMenuItem(
                                        text = {
                                            Text(
                                                text = if (developingBusy) {
                                                    stringResource(R.string.grain_redeveloping)
                                                } else {
                                                    stringResource(R.string.grain_redevelop_action)
                                                },
                                                color = if (hasPhoto) {
                                                    SpektraBrand.cameraAccentAmber
                                                } else {
                                                    SpektraBrand.onCanvas.copy(alpha = 0.36f)
                                                },
                                            )
                                        },
                                        leadingIcon = {
                                            if (developingBusy) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(16.dp),
                                                    strokeWidth = 1.8.dp,
                                                    color = SpektraBrand.cameraAccentAmber,
                                                )
                                            } else {
                                                Icon(
                                                    SpectraIcons.Simulation,
                                                    contentDescription = null,
                                                    tint = SpektraBrand.cameraAccentAmber,
                                                )
                                            }
                                        },
                                        enabled = hasPhoto && !developingBusy,
                                        onClick = { menuOpen = false; onRedevelop() },
                                    )
                                }
                                if (spec.foldUndoToMenu) {
                                    GrainGlassDropdownMenuItem(
                                        text = { Text(stringResource(R.string.editor_action_undo)) },
                                        leadingIcon = { Icon(SpectraIcons.Undo, contentDescription = null) },
                                        enabled = canUndo,
                                        onClick = { menuOpen = false; onUndo() },
                                    )
                                }
                                if (spec.foldRedoToMenu) {
                                    GrainGlassDropdownMenuItem(
                                        text = { Text(stringResource(R.string.editor_action_redo)) },
                                        leadingIcon = { Icon(SpectraIcons.Redo, contentDescription = null) },
                                        enabled = canRedo,
                                        onClick = { menuOpen = false; onRedo() },
                                    )
                                }
                                if (hasFoldedActions) {
                                    GrainGlassMenuDivider()
                                }
                                if (onShareRecipe != null) {
                                    GrainGlassDropdownMenuItem(
                                        text = { Text(stringResource(R.string.recipe_share)) },
                                        leadingIcon = { Icon(SpectraIcons.Share, contentDescription = null) },
                                        enabled = hasPhoto,
                                        onClick = { menuOpen = false; onShareRecipe() },
                                    )
                                }
                                if (onSaveAsCustomPreset != null) {
                                    GrainGlassDropdownMenuItem(
                                        text = { Text("存为自定义预设") },
                                        leadingIcon = {
                                            Icon(
                                                SpectraIcons.Presets,
                                                contentDescription = null,
                                                tint = SpektraBrand.cameraAccentAmber,
                                            )
                                        },
                                        enabled = hasPhoto,
                                        onClick = { menuOpen = false; onSaveAsCustomPreset() },
                                    )
                                }
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.editor_crop_transform)) },
                                    leadingIcon = { Icon(SpectraIcons.Crop, contentDescription = null) },
                                    enabled = hasPhoto,
                                    onClick = { menuOpen = false; onOpenCrop() },
                                )
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.grain_editor_reset_all)) },
                                    leadingIcon = { Icon(SpectraIcons.Reset, contentDescription = null) },
                                    enabled = hasPhoto,
                                    onClick = { menuOpen = false; onResetLookDefaults() },
                                )
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.photo_info_title)) },
                                    leadingIcon = { Icon(SpectraIcons.Info, contentDescription = null) },
                                    enabled = onPhotoInfo != null,
                                    onClick = { menuOpen = false; onPhotoInfo?.invoke() },
                                )
                                GrainGlassMenuDivider()
                                GrainGlassDropdownMenuItem(
                                    text = { Text(stringResource(R.string.grain_editor_mode_pro)) },
                                    leadingIcon = { Icon(SpectraIcons.StageLook, contentDescription = null) },
                                    onClick = { menuOpen = false; onSwitchToProMode() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
