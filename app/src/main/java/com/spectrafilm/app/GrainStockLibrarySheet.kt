/*
 * Spektrafilm for Android — shared darkroom film & paper picker sheet + camera quick strip. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Shared between:
 *   1. CameraScreen: lightweight non-obstructive quick film strip + "更多" full 25-film / 9-paper sheet
 *   2. GrainDarkroomEditorBody: secondary menu for browsing and switching all 25 films & 9 papers
 */
package com.spectrafilm.app

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState

/**
 * Lightweight horizontal film switcher strip for the Camera viewfinder.
 * Floats as a single translucent Liquid Glass pill above the live viewfinder; selection uses
 * amber text + fine underline without solid-tinting the glass body.
 */
@Composable
internal fun CameraFilmQuickStrip(
    activeSelection: GrainFilmSelection,
    bakingSelectionKey: String?,
    onSelectQuick: (GrainFilmSelection) -> Unit,
    onOpenFullLibrary: () -> Unit,
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    customPresets: List<CustomPreset> = emptyList(),
    onSelectCustomPreset: (CustomPreset) -> Unit = {},
    onLongPressCustomPreset: (CustomPreset) -> Unit = {},
    onTweakActivePreset: (() -> Unit)? = null,
    onCreateNewPreset: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val haptics = LocalHapticFeedback.current
    val quickList = GrainFilmLibrary.CURATED_QUICK_STOCKS
    val activeMatchesQuickOrCustom = remember(activeSelection.lutCacheKey, activeSelection.customPresetId, customPresets) {
        quickList.any { it.lutCacheKey == activeSelection.lutCacheKey } ||
            (!activeSelection.customPresetId.isNullOrBlank() &&
                customPresets.any { it.id == activeSelection.customPresetId })
    }

    val stripShape = RoundedCornerShape(GrainGlassConfig.stripRadius)
    val containerModifier = if (hazeState != null) {
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .grainLiquidGlass(
                hazeState = hazeState,
                shape = stripShape,
                backdropColor = SpektraBrand.cameraBackground,
                clear = true,
            )
    } else {
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(stripShape)
            .background(SpektraBrand.cameraPillScrim)
            .border(0.75.dp, SpektraBrand.onCanvas.copy(alpha = 0.2f), stripShape)
    }

    ProvideGrainHudDensity {
        Box(modifier = containerModifier) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(stripShape)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // If user picked a non-curated film from the full 25-stock library, show it first as active.
                if (!activeMatchesQuickOrCustom) {
                    QuickFilmGlassItem(
                        label = activeSelection.shortLabel,
                        accentColor = Color(activeSelection.accentColorArgb),
                        selected = true,
                        baking = bakingSelectionKey == activeSelection.lutCacheKey,
                        onClick = onOpenFullLibrary,
                    )
                }

                quickList.forEach { preset ->
                    val selected = !activeSelection.isCustomPreset &&
                        activeSelection.lutCacheKey == preset.lutCacheKey
                    val baking = bakingSelectionKey == preset.lutCacheKey
                    QuickFilmGlassItem(
                        label = preset.shortLabel,
                        accentColor = Color(preset.accentColorArgb),
                        selected = selected,
                        baking = baking,
                        onClick = {
                            if (!selected) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelectQuick(preset)
                            }
                        },
                        onTweakClick = if (selected) onTweakActivePreset else null,
                    )
                }

                if (customPresets.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .size(width = 0.75.dp, height = 18.dp)
                            .background(SpektraBrand.onCanvas.copy(alpha = 0.22f)),
                    )
                    customPresets.forEach { custom ->
                        val customSelection = remember(custom) { CustomPresetRules.toFilmSelection(custom) }
                        val selected = activeSelection.customPresetId == custom.id
                        val baking = bakingSelectionKey == customSelection.lutCacheKey
                        QuickFilmGlassItem(
                            label = custom.name,
                            accentColor = Color(custom.accentColorArgb),
                            selected = selected,
                            baking = baking,
                            isCustom = true,
                            onClick = {
                                if (!selected) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelectCustomPreset(custom)
                                }
                            },
                            onLongClick = {
                                VoraHaptics.performAdjustActivated(ctx, view)
                                onLongPressCustomPreset(custom)
                            },
                            onTweakClick = if (selected) onTweakActivePreset else null,
                        )
                    }
                }

                // Subtle divider before the full-library entry.
                Box(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(width = 0.75.dp, height = 18.dp)
                        .background(SpektraBrand.onCanvas.copy(alpha = 0.22f)),
                )

                // "更多 25+" entry to open the full 25 films / 9 papers sheet.
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenFullLibrary()
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = stringResource(R.string.grain_stock_more_chip),
                        color = SpektraBrand.onCanvas.copy(alpha = 0.92f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = "25+",
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                RecipeImportButton()
                if (onCreateNewPreset != null) {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .size(width = 0.75.dp, height = 18.dp)
                            .background(SpektraBrand.onCanvas.copy(alpha = 0.22f)),
                    )
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(SpektraBrand.cameraAccentAmber.copy(alpha = 0.16f))
                            .border(0.6.dp, SpektraBrand.cameraAccentAmber.copy(alpha = 0.55f), CircleShape)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCreateNewPreset()
                            }
                            .padding(horizontal = 10.dp, vertical = 5.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "+ 新建",
                            color = SpektraBrand.cameraAccentAmber,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickFilmGlassItem(
    label: String,
    accentColor: Color,
    selected: Boolean,
    baking: Boolean,
    onClick: () -> Unit,
    isCustom: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onTweakClick: (() -> Unit)? = null,
) {
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Column(
        modifier = Modifier
            .clip(CircleShape)
            .then(
                if (isCustom) {
                    Modifier.border(
                        width = 0.6.dp,
                        color = if (selected) {
                            SpektraBrand.cameraAccentAmber.copy(alpha = 0.55f)
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = 0.18f)
                        },
                        shape = CircleShape,
                    )
                } else {
                    Modifier
                },
            )
            .then(clickModifier)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (baking) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.5.dp,
                    color = SpektraBrand.cameraAccentAmber,
                )
            } else if (isCustom) {
                Box(
                    modifier = Modifier
                        .size(7.5.dp)
                        .clip(CircleShape)
                        .border(1.1.dp, SpektraBrand.cameraAccentAmber.copy(alpha = 0.85f), CircleShape)
                        .padding(1.5.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
            }
            Text(
                text = label,
                color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.90f),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
            if (selected && onTweakClick != null) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(SpektraBrand.cameraAccentAmber.copy(alpha = 0.22f))
                        .clickable(onClick = onTweakClick)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "微调",
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        GrainAmberUnderline(selected = selected, selectedWidth = 18.dp)
    }
}

/**
 * Shared darkroom secondary menu displaying all 25 films & 9 print papers grouped in Chinese.
 * Supports immediate live preview in both Camera (via on-demand 33^3 LUT) and Editor.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GrainStockLibrarySheet(
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    activeFilmId: String,
    activePrintId: String,
    scanFilm: Boolean,
    activePresetId: String = "",
    paperGrade: String? = null,
    onSelectPreset: ((GrainFilmSelection) -> Unit)? = null,
    onSelectFilm: (filmId: String) -> Unit,
    onSelectPrint: (printId: String) -> Unit,
    onToggleScanFilm: (Boolean) -> Unit,
    onSelectPaperGrade: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val haptics = LocalHapticFeedback.current
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = films, 1 = papers

    val filmCount = remember(filmGroups) { filmGroups.sumOf { it.options.size } }
    val printCount = remember(printGroups) { printGroups.sumOf { it.options.size } }
    val isBwFilm = SilverPrint.isSilverFilm(activeFilmId)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SpektraBrand.lightboxSurface,
        contentColor = SpektraBrand.onCanvas,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(SpektraBrand.onCanvas.copy(alpha = 0.24f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .heightIn(max = 560.dp),
        ) {
            // Header + Segmented Tabs (胶片 / 相纸)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.grain_stock_sheet_title),
                    color = SpektraBrand.onCanvas,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(SpektraBrand.lightboxBackground)
                        .border(0.5.dp, SpektraBrand.lightboxBorder, RoundedCornerShape(18.dp))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    StockLibraryTabChip(
                        text = stringResource(R.string.grain_stock_tab_films, filmCount),
                        selected = selectedTab == 0,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            selectedTab = 0
                        },
                    )
                    StockLibraryTabChip(
                        text = stringResource(R.string.grain_stock_tab_papers, printCount),
                        selected = selectedTab == 1,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            selectedTab = 1
                        },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            HorizontalDivider(thickness = 0.5.dp, color = SpektraBrand.lightboxBorder)

            if (selectedTab == 0) {
                // --- 4 Quick Film Presets + Film Stocks (all 25 grouped in Chinese) ---
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item(key = "recipe_import") { RecipeImportButton() }
                    if (onSelectPreset != null) {
                        item(key = "quick_presets_header") {
                            StockGroupHeader(stringResource(R.string.grain_stock_quick_presets_header))
                        }
                        items(GrainFilmLibrary.CURATED_QUICK_STOCKS, key = { "preset_${it.presetId}" }) { preset ->
                            val isSelected = activePresetId == preset.presetId &&
                                activeFilmId == preset.filmId &&
                                activePrintId == preset.printId &&
                                scanFilm == preset.scanFilm
                            StockOptionRow(
                                name = preset.displayName,
                                spec = "",
                                note = preset.subtitleZh,
                                accentColor = Color(preset.accentColorArgb),
                                selected = isSelected,
                                badgeText = if (preset.isGrainDefault) stringResource(R.string.grain_stock_default_badge) else null,
                                enabled = true,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelectPreset(preset)
                                },
                            )
                        }
                    }

                    filmGroups.forEach { group ->
                        item(key = "fg_${group.title}") {
                            StockGroupHeader(GrainFilmLibrary.groupTitleZh(group.title))
                        }
                        items(group.options, key = { "film_${it.id}" }) { opt ->
                            val isSelected = opt.id == activeFilmId
                            val isDefaultPortra = opt.id == GrainDefaultLook.FILM_PROFILE_ID
                            val label = if (isDefaultPortra) {
                                "${opt.label} (${GrainDefaultLook.LOOK_DISPLAY_NAME})"
                            } else {
                                opt.label
                            }
                            StockOptionRow(
                                name = label,
                                spec = opt.spec,
                                note = GrainFilmLibrary.stockNoteZh(opt.id, opt.summary),
                                accentColor = Color(GrainFilmLibrary.accentArgbForStock(opt.id)),
                                selected = isSelected,
                                badgeText = if (isDefaultPortra) stringResource(R.string.grain_stock_default_badge) else null,
                                enabled = true,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelectFilm(opt.id)
                                },
                            )
                        }
                    }
                }
            } else {
                // --- Print Papers (all 9 grouped in Chinese) + Slide Toggle + Multigrade ---
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Slide mode switch
                    item(key = "slide_toggle") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = SpektraBrand.lightboxSurfaceRaised,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(0.5.dp, SpektraBrand.lightboxBorder, RoundedCornerShape(12.dp)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.grain_stock_slide_mode),
                                        color = SpektraBrand.onCanvas,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = stringResource(R.string.grain_stock_slide_subtitle),
                                        color = SpektraBrand.onCanvas.copy(alpha = 0.55f),
                                        fontSize = 11.sp,
                                    )
                                }
                                Switch(
                                    checked = scanFilm,
                                    onCheckedChange = { checked ->
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleScanFilm(checked)
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = SpektraBrand.onCanvasSelected,
                                        checkedTrackColor = SpektraBrand.cameraAccentAmber,
                                    ),
                                )
                            }
                        }
                    }

                    // Multigrade B&W contrast grade picker when on silver paper
                    if (!scanFilm && SilverPrint.isSilverPaper(activePrintId) &&
                        paperGrade != null && onSelectPaperGrade != null
                    ) {
                        item(key = "bw_grade_picker") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp, bottom = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.grain_stock_bw_grade_title),
                                    color = SpektraBrand.onCanvas.copy(alpha = 0.65f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SilverPrint.GRADES.forEach { g ->
                                        val active = g.label == paperGrade
                                        Surface(
                                            onClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onSelectPaperGrade(g.label)
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (active) SpektraBrand.cameraRawBadgeBg else SpektraBrand.lightboxSurfaceRaised,
                                            modifier = Modifier
                                                .weight(1f)
                                                .border(
                                                    width = if (active) 1.dp else 0.5.dp,
                                                    color = if (active) SpektraBrand.cameraAccentAmber else SpektraBrand.lightboxBorder,
                                                    shape = RoundedCornerShape(10.dp),
                                                ),
                                        ) {
                                            Box(
                                                modifier = Modifier.padding(vertical = 7.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    text = g.label,
                                                    color = if (active) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.85f),
                                                    fontSize = 12.sp,
                                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isBwFilm) {
                        item(key = "bw_paper_hint") {
                            Text(
                                text = stringResource(R.string.grain_stock_bw_paper_only),
                                color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.8f),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }

                    printGroups.forEach { group ->
                        item(key = "pg_${group.title}") {
                            StockGroupHeader(GrainFilmLibrary.groupTitleZh(group.title))
                        }
                        items(group.options, key = { "print_${it.id}" }) { opt ->
                            val compatible = !SilverPrint.isMismatched(activeFilmId, opt.id)
                            val isSelected = !scanFilm && opt.id == activePrintId
                            StockOptionRow(
                                name = opt.label,
                                spec = opt.spec,
                                note = GrainFilmLibrary.stockNoteZh(opt.id, opt.summary),
                                accentColor = if (SilverPrint.isSilverPaper(opt.id)) {
                                    SpektraBrand.silverAccent
                                } else {
                                    SpektraBrand.cameraAccentAmber
                                },
                                selected = isSelected,
                                badgeText = if (opt.id == GrainDefaultLook.PRINT_PROFILE_ID) {
                                    stringResource(R.string.grain_stock_default_badge)
                                } else null,
                                enabled = compatible,
                                onClick = {
                                    if (compatible) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelectPrint(opt.id)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StockLibraryTabChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(15.dp),
        color = if (selected) SpektraBrand.cameraRawBadgeBg else Color.Transparent,
    ) {
        Text(
            text = text,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.65f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun StockGroupHeader(title: String) {
    Text(
        text = title,
        color = SpektraBrand.onCanvas.copy(alpha = 0.55f),
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.6.sp,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 2.dp),
    )
}

@Composable
private fun StockOptionRow(
    name: String,
    spec: String,
    note: String,
    accentColor: Color,
    selected: Boolean,
    badgeText: String?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) SpektraBrand.cameraRawBadgeBg else SpektraBrand.lightboxSurfaceRaised,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.36f)
            .border(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.lightboxBorder,
                shape = RoundedCornerShape(12.dp),
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = name,
                        color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas,
                        fontSize = 13.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (badgeText != null) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = SpektraBrand.cameraRawBadgeBg,
                        ) {
                            Text(
                                text = badgeText,
                                color = SpektraBrand.cameraAccentAmber,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                if (note.isNotBlank() || spec.isNotBlank()) {
                    Text(
                        text = buildString {
                            if (spec.isNotBlank()) {
                                append(spec)
                                if (note.isNotBlank()) append(" · ")
                            }
                            append(note)
                        },
                        color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (selected) {
                Icon(
                    imageVector = SpectraIcons.Check,
                    contentDescription = null,
                    tint = SpektraBrand.cameraAccentAmber,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
