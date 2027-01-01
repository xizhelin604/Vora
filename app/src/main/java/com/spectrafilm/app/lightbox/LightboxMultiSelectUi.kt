/*
 * Spektrafilm for Android — Lightbox multi-select Liquid Glass chrome & batch action sheets. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Implements the darkroom Liquid Glass UI for Lightbox multi-select management:
 *   - [LightboxSelectionTopBar]: `✕` exit + `已选 N 张` + `全选 / 取消全选`
 *   - [LightboxSelectionBottomBar]: floating darkroom Liquid Glass bar (`编辑` / `导出` / `删除`)
 *   - [LightboxBatchEditSheet]: compact darkroom sheet for batch presets, full film/paper library,
 *     optional aspect ratio override, sync-from-first recipe, and batch reset
 *   - [LightboxBatchExportProgressDialog]: cancellable serial export progress (`正在导出 X / N`)
 *   - [LightboxBatchDeleteDialog]: high-contrast permanent deletion confirmation dialog
 *
 * All HUD bars respect `statusBarsPadding()` / `navigationBarsPadding()` / `displayCutoutPadding()`
 * and clamp font scaling via [ProvideGrainHudDensity] for zero clipping at 360.dp + 1.3f scale.
 */
package com.spectrafilm.app.lightbox

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.spectrafilm.app.contactsheet.MAX_FRAMES
import com.spectrafilm.app.DropdownGroup
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainGlassButton
import com.spectrafilm.app.GrainGlassConfig
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.GrainStockLibrarySheet
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SilverPrint
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.StockCatalog
import com.spectrafilm.app.VoraSmokedGlassBottomSheet
import com.spectrafilm.app.VoraSmokedGlassDialog
import com.spectrafilm.app.VoraSmokedGlassSurface
import com.spectrafilm.app.VoraSmokedGlassTier
import com.spectrafilm.app.VoraSmokedGlassTokens
import com.spectrafilm.app.voraSmokedGlass
import dev.chrisbanes.haze.HazeState

/**
 * Floating darkroom Liquid Glass top bar shown in Lightbox multi-select mode:
 *   `[✕]`  +  `已选 N 张`  +  `[全选 / 取消全选]`
 */
@Composable
internal fun LightboxSelectionTopBar(
    hazeState: HazeState,
    selectedCount: Int,
    totalCount: Int,
    onExit: () -> Unit,
    onToggleSelectAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val allSelected = totalCount > 0 && selectedCount >= totalCount

    Column(
        modifier = modifier
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        SpektraBrand.lightboxBackground.copy(alpha = 0.82f),
                        SpektraBrand.lightboxBackground.copy(alpha = 0.34f),
                        Color.Transparent,
                    ),
                ),
            )
            .statusBarsPadding()
            .displayCutoutPadding()
            .padding(bottom = 6.dp)
            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_TOP_BAR),
    ) {
        ProvideGrainHudDensity {
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val compact = maxWidth < 380.dp
                val actionHeight = 40.dp

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = if (compact) 12.dp else 16.dp,
                            end = if (compact) 10.dp else 14.dp,
                            top = 10.dp,
                            bottom = 6.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
                ) {
                    GrainGlassButton(
                        hazeState = hazeState,
                        onClick = onExit,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.lightboxBackground,
                        modifier = Modifier
                            .size(actionHeight)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EXIT_BUTTON),
                    ) {
                        Icon(
                            imageVector = SpectraIcons.Cancel,
                            contentDescription = stringResource(R.string.lightbox_selection_exit_cd),
                            tint = SpektraBrand.onCanvas,
                            modifier = Modifier.size(19.dp),
                        )
                    }

                    Text(
                        text = stringResource(R.string.lightbox_selection_count, selectedCount),
                        color = SpektraBrand.onCanvas,
                        fontSize = if (compact) 15.5.sp else 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_COUNT_TEXT),
                    )

                    GrainGlassButton(
                        hazeState = hazeState,
                        onClick = onToggleSelectAll,
                        enabled = totalCount > 0,
                        shape = CircleShape,
                        backdropColor = SpektraBrand.lightboxBackground,
                        accentRim = allSelected,
                        contentPadding = PaddingValues(horizontal = if (compact) 12.dp else 14.dp),
                        modifier = Modifier
                            .height(actionHeight)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_ALL_BUTTON),
                    ) {
                        Text(
                            text = stringResource(
                                if (allSelected) {
                                    R.string.lightbox_selection_deselect_all
                                } else {
                                    R.string.lightbox_selection_select_all
                                },
                            ),
                            color = if (allSelected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Floating darkroom Liquid Glass bottom action dock in multi-select mode (`编辑` / `导出` / `删除`).
 * Disabled & dimmed when [selectedCount] == 0.
 */
@Composable
internal fun LightboxSelectionBottomBar(
    hazeState: HazeState,
    selectedCount: Int,
    busy: Boolean,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
    onSheet: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val actionsEnabled = selectedCount > 0 && !busy

    ProvideGrainHudDensity {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .windowInsetsPadding(
                    WindowInsets.displayCutout.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = RoundedCornerShape(GrainGlassConfig.panelRadius),
                backdropColor = SpektraBrand.lightboxBackground,
                clear = false,
                accentRim = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_BOTTOM_BAR),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    SelectionDockAction(
                        icon = SpectraIcons.StageFinish,
                        label = stringResource(R.string.lightbox_selection_edit),
                        tint = SpektraBrand.cameraAccentAmber,
                        enabled = actionsEnabled,
                        onClick = onEdit,
                        modifier = Modifier
                            .weight(1f)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EDIT_BUTTON),
                    )
                    SelectionDockDivider()
                    if (selectedCount in 2..MAX_FRAMES) {
                        SelectionDockAction(
                            icon = SpectraIcons.GridView,
                            label = stringResource(R.string.cs_action),
                            tint = SpektraBrand.cameraAccentAmber,
                            enabled = actionsEnabled,
                            onClick = onSheet,
                            modifier = Modifier.weight(1f),
                        )
                        SelectionDockDivider()
                    }
                    SelectionDockAction(
                        icon = SpectraIcons.Export,
                        label = stringResource(R.string.lightbox_selection_export),
                        tint = SpektraBrand.onCanvas,
                        enabled = actionsEnabled,
                        onClick = onExport,
                        modifier = Modifier
                            .weight(1f)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_EXPORT_BUTTON),
                    )
                    SelectionDockDivider()
                    SelectionDockAction(
                        icon = SpectraIcons.Delete,
                        label = stringResource(R.string.lightbox_selection_delete),
                        tint = SpektraBrand.lightboxErrorRed,
                        enabled = actionsEnabled,
                        onClick = onDelete,
                        modifier = Modifier
                            .weight(1f)
                            .testTag(GrainLayoutTestTags.LIGHTBOX_SELECTION_DELETE_BUTTON),
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionDockDivider() {
    Box(
        modifier = Modifier
            .size(width = 0.75.dp, height = 24.dp)
            .background(SpektraBrand.onCanvas.copy(alpha = 0.14f)),
    )
}

@Composable
private fun SelectionDockAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .alpha(if (enabled) 1f else 0.34f)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            color = tint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Compact darkroom bottom sheet for batch non-destructive Sidecar editing:
 *   1. Batch apply quick preset (`Clear / Alpine / Negative / Mono`) or expand full 25-film / 9-paper library
 *   2. Optional aspect ratio override (`保持原画幅` default, `4:3`, `3:2`, `1:1`, `65:24`)
 *   3. One-tap "Sync first selected photo's recipe to others" (when selectedCount >= 2)
 *   4. One-tap "Batch reset recipes"
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LightboxBatchEditSheet(
    selectedCount: Int,
    firstSelectedFilmLabel: String,
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    applying: Boolean,
    onApplySelection: (selection: GrainFilmSelection, aspectOverride: GrainAspectRatio?) -> Unit,
    onApplyAspectOnly: (aspectRatio: GrainAspectRatio) -> Unit,
    onSyncFromFirst: (aspectOverride: GrainAspectRatio?) -> Unit,
    onResetAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var chosenSelection by remember { mutableStateOf<GrainFilmSelection?>(null) }
    var chosenAspect by remember { mutableStateOf<GrainAspectRatio?>(null) } // null = 保持原画幅
    var fullLibraryOpen by remember { mutableStateOf(false) }

    val availablePrintIds = remember(printGroups) {
        printGroups.flatMap { g -> g.options.map { it.id } }
    }
    val canApplyPrimary = !applying && (chosenSelection != null || chosenAspect != null)

    VoraSmokedGlassBottomSheet(
        onDismissRequest = { if (!applying) onDismiss() },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.lightbox_batch_edit_title, selectedCount),
                    color = SpektraBrand.onCanvas,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    enabled = !applying,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = SpectraIcons.Cancel,
                        contentDescription = stringResource(R.string.lightbox_error_close),
                        tint = SpektraBrand.onCanvas.copy(alpha = 0.72f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Section 1: Quick presets (Clear / Alpine / Negative / Mono) + Full Library entry
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.lightbox_batch_edit_section_preset),
                        color = SpektraBrand.onCanvas.copy(alpha = 0.64f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(enabled = !applying) {
                                GrainHaptics.detentTick(context)
                                fullLibraryOpen = true
                            }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.lightbox_batch_edit_more_stocks),
                            color = SpektraBrand.cameraAccentAmber,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "25+ ▸",
                            color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.85f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                ProvideGrainHudDensity {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GrainFilmLibrary.CURATED_QUICK_STOCKS.forEach { preset ->
                            val selected = chosenSelection?.lutCacheKey == preset.lutCacheKey
                            BatchChoiceChip(
                                label = preset.shortLabel,
                                dotColor = Color(preset.accentColorArgb),
                                selected = selected,
                                enabled = !applying,
                                onClick = {
                                    GrainHaptics.detentTick(context)
                                    chosenSelection = if (selected) null else preset
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // If user picked a custom film/paper from the full library, show it clearly.
                val customPicked = chosenSelection?.takeIf { sel ->
                    GrainFilmLibrary.CURATED_QUICK_STOCKS.none { it.lutCacheKey == sel.lutCacheKey }
                }
                if (customPicked != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SpektraBrand.cameraRawBadgeBg,
                        border = BorderStroke(1.dp, SpektraBrand.cameraAccentAmber),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !applying) { fullLibraryOpen = true },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(Color(customPicked.accentColorArgb)),
                            )
                            Text(
                                text = buildString {
                                    append(customPicked.displayName)
                                    if (customPicked.scanFilm) {
                                        append(" · 反转片直扫")
                                    } else {
                                        append(" · ")
                                        append(StockCatalog.displayName(context, customPicked.printId))
                                    }
                                },
                                color = SpektraBrand.cameraAccentAmber,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = SpectraIcons.Check,
                                contentDescription = null,
                                tint = SpektraBrand.cameraAccentAmber,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // Section 2: Optional aspect ratio override ("保持原画幅" default)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.lightbox_batch_edit_section_aspect),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.64f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                ProvideGrainHudDensity {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        BatchChoiceChip(
                            label = stringResource(R.string.lightbox_batch_edit_aspect_keep),
                            dotColor = null,
                            selected = chosenAspect == null,
                            enabled = !applying,
                            onClick = {
                                GrainHaptics.detentTick(context)
                                chosenAspect = null
                            },
                        )
                        GrainAspectRatio.entries.forEach { ratio ->
                            BatchChoiceChip(
                                label = ratio.label,
                                dotColor = null,
                                selected = chosenAspect == ratio,
                                enabled = !applying,
                                onClick = {
                                    GrainHaptics.detentTick(context)
                                    chosenAspect = ratio
                                },
                            )
                        }
                    }
                }
            }

            // Primary Apply CTA button
            Surface(
                onClick = {
                    val sel = chosenSelection
                    val aspect = chosenAspect
                    when {
                        sel != null -> onApplySelection(sel, aspect)
                        aspect != null -> onApplyAspectOnly(aspect)
                    }
                },
                enabled = canApplyPrimary,
                shape = RoundedCornerShape(14.dp),
                color = if (canApplyPrimary) {
                    SpektraBrand.cameraAccentAmber
                } else {
                    SpektraBrand.lightboxSurfaceRaised
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (applying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = SpektraBrand.onCanvasSelected,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.lightbox_batch_edit_apply, selectedCount),
                            color = if (canApplyPrimary) {
                                SpektraBrand.onCanvasSelected
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.36f)
                            },
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.6.dp, color = SpektraBrand.lightboxBorder)

            // Section 3: One-tap Sync from first selected photo (when >= 2 selected) & Batch Reset
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selectedCount >= 2) {
                    BatchQuickActionRow(
                        icon = SpectraIcons.SyncCopy,
                        iconTint = SpektraBrand.cameraAccentAmber,
                        title = stringResource(R.string.lightbox_batch_edit_sync_first),
                        subtitle = stringResource(
                            R.string.lightbox_batch_edit_sync_first_sub,
                            firstSelectedFilmLabel,
                        ),
                        enabled = !applying,
                        onClick = {
                            GrainHaptics.detentTick(context)
                            onSyncFromFirst(chosenAspect)
                        },
                    )
                }

                BatchQuickActionRow(
                    icon = SpectraIcons.Reset,
                    iconTint = SpektraBrand.onCanvas.copy(alpha = 0.85f),
                    title = stringResource(R.string.lightbox_batch_edit_reset),
                    subtitle = stringResource(R.string.lightbox_batch_edit_reset_sub),
                    enabled = !applying,
                    onClick = {
                        GrainHaptics.detentTick(context)
                        onResetAll()
                    },
                )
            }
        }
    }

    // Full 25-film / 9-paper stock catalog sheet
    if (fullLibraryOpen) {
        val current = chosenSelection ?: GrainFilmLibrary.defaultSelection()
        GrainStockLibrarySheet(
            filmGroups = filmGroups,
            printGroups = printGroups,
            activeFilmId = current.filmId,
            activePrintId = current.printId,
            scanFilm = current.scanFilm,
            activePresetId = current.presetId,
            paperGrade = current.paperGrade,
            onSelectPreset = { preset ->
                chosenSelection = preset
                fullLibraryOpen = false
            },
            onSelectFilm = { newFilmId ->
                val isSlide = StockCatalog.isReversalFilm(context, newFilmId)
                val nextPrint = SilverPrint.printAfterFilmChange(
                    oldFilm = current.filmId,
                    newFilm = newFilmId,
                    print = current.printId,
                    lastColourPrint = null,
                    available = availablePrintIds.ifEmpty { listOf(current.printId) },
                )
                val label = GrainFilmLibrary.shortDisplayName(context, newFilmId, nextPrint, isSlide)
                chosenSelection = GrainFilmLibrary.buildSelection(
                    filmId = newFilmId,
                    printId = nextPrint,
                    scanFilm = isSlide,
                    displayName = label,
                    availablePrints = availablePrintIds.ifEmpty { listOf(nextPrint) },
                    previousFilmId = current.filmId,
                )
                fullLibraryOpen = false
            },
            onSelectPrint = { newPrintId ->
                val label = GrainFilmLibrary.shortDisplayName(context, current.filmId, newPrintId, false)
                chosenSelection = GrainFilmLibrary.buildSelection(
                    filmId = current.filmId,
                    printId = newPrintId,
                    scanFilm = false,
                    displayName = label,
                    availablePrints = availablePrintIds.ifEmpty { listOf(newPrintId) },
                    previousFilmId = current.filmId,
                ).copy(paperGrade = current.paperGrade)
                fullLibraryOpen = false
            },
            onToggleScanFilm = { slide ->
                val label = GrainFilmLibrary.shortDisplayName(context, current.filmId, current.printId, slide)
                chosenSelection = GrainFilmLibrary.buildSelection(
                    filmId = current.filmId,
                    printId = current.printId,
                    scanFilm = slide,
                    displayName = label,
                    availablePrints = availablePrintIds.ifEmpty { listOf(current.printId) },
                    previousFilmId = current.filmId,
                )
            },
            onSelectPaperGrade = { grade ->
                chosenSelection = current.copy(paperGrade = grade)
            },
            onDismiss = { fullLibraryOpen = false },
        )
    }
}

@Composable
private fun BatchChoiceChip(
    label: String,
    dotColor: Color?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .height(38.dp)
            .then(
                if (selected) {
                    Modifier
                        .clip(shape)
                        .background(SpektraBrand.cameraRawBadgeBg)
                        .border(1.dp, SpektraBrand.cameraAccentAmber, shape)
                } else {
                    Modifier.voraSmokedGlass(
                        tier = VoraSmokedGlassTier.INSET_CARD,
                        shape = shape,
                    )
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(6.5.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = label,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.88f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BatchQuickActionRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    VoraSmokedGlassSurface(
        tier = VoraSmokedGlassTier.INSET_CARD,
        shape = shape,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(19.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = SpektraBrand.onCanvas,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Darkroom modal progress dialog for cancellable batch photo/RAW import
 * (`正在导入 X / N` + progress bar + `取消`).
 */
@Composable
internal fun LightboxImportProgressDialog(
    progress: ExternalImportProgress,
    onCancel: () -> Unit,
    fromShare: Boolean = false,
) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        VoraSmokedGlassSurface(
            tier = VoraSmokedGlassTier.PANEL,
            shape = RoundedCornerShape(VoraSmokedGlassTokens.DialogRadius),
            shadowElevation = 18.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = SpektraBrand.cameraAccentAmber,
                    )
                    Text(
                        text = stringResource(
                            R.string.lightbox_import_progress_title,
                            progress.currentIndex,
                            progress.total,
                        ),
                        color = SpektraBrand.onCanvas,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                }

                val detailText = if (fromShare) stringResource(R.string.share_preparing) else buildString {
                    if (progress.currentName.isNotBlank()) {
                        append(progress.currentName)
                        if (progress.stageLabel.isNotBlank()) {
                            append(" · ")
                            append(progress.stageLabel)
                        }
                    } else if (progress.stageLabel.isNotBlank()) {
                        append(progress.stageLabel)
                    }
                }
                if (detailText.isNotBlank()) {
                    Text(
                        text = detailText,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                LinearProgressIndicator(
                    progress = { progress.fraction },
                    color = SpektraBrand.cameraAccentAmber,
                    trackColor = SpektraBrand.onCanvas.copy(alpha = 0.14f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val statusSummary = when {
                        fromShare -> stringResource(
                            R.string.lightbox_import_progress_footer,
                            com.spectrafilm.app.ExternalShareHandler.LIMIT,
                        )
                        progress.enqueuedCount > 0 || progress.duplicateCount > 0 || progress.rejectedCount > 0 ->
                            buildList {
                                if (progress.enqueuedCount > 0) add("已入队 ${progress.enqueuedCount}")
                                if (progress.duplicateCount > 0) add("已存在 ${progress.duplicateCount}")
                                if (progress.rejectedCount > 0) add("跳过 ${progress.rejectedCount}")
                            }.joinToString(" · ")
                        else -> stringResource(
                            R.string.lightbox_import_progress_footer,
                            ExternalPhotoImporter.MAX_BATCH_IMPORT_COUNT,
                        )
                    }
                    Text(
                        text = statusSummary,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.52f),
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onCancel) {
                        Text(
                            text = stringResource(R.string.lightbox_import_progress_cancel),
                            color = SpektraBrand.cameraAccentAmber,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Darkroom modal progress dialog for strictly serial batch export (`正在导出 X / N` + progress bar + `取消`).
 */
@Composable
internal fun LightboxBatchExportProgressDialog(
    progress: LightboxBatchExportProgress,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        VoraSmokedGlassSurface(
            tier = VoraSmokedGlassTier.PANEL,
            shape = RoundedCornerShape(VoraSmokedGlassTokens.DialogRadius),
            shadowElevation = 18.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = SpektraBrand.cameraAccentAmber,
                    )
                    Text(
                        text = stringResource(
                            R.string.lightbox_batch_export_progress,
                            progress.currentIndex,
                            progress.total,
                        ),
                        color = SpektraBrand.onCanvas,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (progress.currentName.isNotBlank()) {
                    Text(
                        text = progress.currentName,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                LinearProgressIndicator(
                    progress = { progress.fraction },
                    color = SpektraBrand.cameraAccentAmber,
                    trackColor = SpektraBrand.onCanvas.copy(alpha = 0.14f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (progress.failedCount > 0) {
                            "已完成 ${progress.succeededCount} 张 · 失败 ${progress.failedCount} 张"
                        } else {
                            "保存至 Pictures/Vora"
                        },
                        color = SpektraBrand.onCanvas.copy(alpha = 0.52f),
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onCancel) {
                        Text(
                            text = stringResource(R.string.lightbox_batch_export_cancel),
                            color = SpektraBrand.cameraAccentAmber,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

/** High-contrast permanent deletion confirmation dialog. */
@Composable
internal fun LightboxBatchDeleteDialog(
    selectedCount: Int,
    deleting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    VoraSmokedGlassDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = {
            Text(
                text = stringResource(R.string.lightbox_batch_delete_title),
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.lightbox_batch_delete_message, selectedCount),
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = !deleting,
            ) {
                Text(
                    text = stringResource(R.string.lightbox_batch_delete_confirm),
                    color = SpektraBrand.lightboxErrorRed,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !deleting,
            ) {
                Text(
                    text = stringResource(R.string.lightbox_batch_delete_cancel),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.78f),
                )
            }
        },
    )
}
