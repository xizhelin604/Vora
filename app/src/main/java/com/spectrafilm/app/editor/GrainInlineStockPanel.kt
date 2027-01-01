/*
 * Spektrafilm for Android — Non-obstructive inline darkroom Film & Paper comparison panel. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Replaces the full-screen dimmed ModalBottomSheet inside GrainDarkroomEditorBody with an
 * in-place Liquid Glass bottom panel (~36%–40% screen height) so the photo canvas above stays
 * 100% visible, un-dimmed, and live-updating while rapidly tapping across quick presets,
 * all 25 films, and all 9 print papers.
 */
package com.spectrafilm.app.editor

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.CustomPreset
import com.spectrafilm.app.DropdownGroup
import com.spectrafilm.app.GrainAmberUnderline
import com.spectrafilm.app.GrainDefaultLook
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainGlassConfig
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.RecipeImportButton
import com.spectrafilm.app.SilverPrint
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraHaptics
import dev.chrisbanes.haze.HazeState

/**
 * Compact, non-obstructive bottom Liquid Glass panel for real-time film & paper A/B comparison.
 *
 * Strictly occupies only the bottom control deck (~36%–40% of screen height) with zero fullscreen
 * scrim, keeping the photo preview above 100% visible and updating live on every tap while keeping
 * the panel open for rapid sequential stock comparison.
 */
@Composable
internal fun GrainInlineStockPanel(
    hazeState: HazeState,
    panelHeight: Dp,
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    activeFilmId: String,
    activePrintId: String,
    scanFilm: Boolean,
    activePresetId: String,
    activeCustomPresetId: String = "",
    customPresets: List<CustomPreset> = emptyList(),
    paperGrade: String?,
    onSelectPreset: (GrainFilmSelection) -> Unit,
    onSelectCustomPreset: (CustomPreset) -> Unit = {},
    onLongPressCustomPreset: (CustomPreset) -> Unit = {},
    onSaveAsCustomPreset: (() -> Unit)? = null,
    onSelectFilm: (filmId: String) -> Unit,
    onSelectPrint: (printId: String) -> Unit,
    onToggleScanFilm: (Boolean) -> Unit,
    onSelectPaperGrade: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    // 0 = 快捷, 1 = 胶片 (25), 2 = 相纸 (9)
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    val filmCount = remember(filmGroups) { filmGroups.sumOf { it.options.size } }
    val printCount = remember(printGroups) { printGroups.sumOf { it.options.size } }
    val isBwFilm = SilverPrint.isSilverFilm(activeFilmId)

    ProvideGrainHudDensity {
        GrainGlassSurface(
            hazeState = hazeState,
            shape = RoundedCornerShape(GrainGlassConfig.panelRadius),
            backdropColor = SpektraBrand.canvasNearBlack,
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .height(panelHeight)
                .testTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // --- Compact Top Tab Strip + Close Button ---
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        InlineStockTabItem(
                            text = stringResource(R.string.grain_stock_tab_quick),
                            selected = selectedTab == 0,
                            testTag = GrainLayoutTestTags.EDITOR_STOCK_TAB_QUICK,
                            onClick = {
                                if (selectedTab != 0) {
                                    GrainHaptics.detentTick(ctx)
                                    selectedTab = 0
                                }
                            },
                        )
                        InlineStockTabItem(
                            text = stringResource(R.string.grain_stock_tab_films, filmCount),
                            selected = selectedTab == 1,
                            testTag = GrainLayoutTestTags.EDITOR_STOCK_TAB_FILMS,
                            onClick = {
                                if (selectedTab != 1) {
                                    GrainHaptics.detentTick(ctx)
                                    selectedTab = 1
                                }
                            },
                        )
                        InlineStockTabItem(
                            text = stringResource(R.string.grain_stock_tab_papers, printCount),
                            selected = selectedTab == 2,
                            testTag = GrainLayoutTestTags.EDITOR_STOCK_TAB_PAPERS,
                            onClick = {
                                if (selectedTab != 2) {
                                    GrainHaptics.detentTick(ctx)
                                    selectedTab = 2
                                }
                            },
                        )
                    }

                    // Quick "存为预设" capsule button in the stock panel header
                    if (onSaveAsCustomPreset != null) {
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(SpektraBrand.cameraAccentAmber.copy(alpha = 0.16f))
                                .border(
                                    0.75.dp,
                                    SpektraBrand.cameraAccentAmber.copy(alpha = 0.45f),
                                    CircleShape,
                                )
                                .clickable(
                                    role = Role.Button,
                                    onClick = {
                                        GrainHaptics.detentTick(ctx)
                                        onSaveAsCustomPreset()
                                    },
                                )
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = SpectraIcons.Add,
                                contentDescription = null,
                                tint = SpektraBrand.cameraAccentAmber,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "存为预设",
                                color = SpektraBrand.cameraAccentAmber,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }

                    // Crisp circular close button (✕) to return to the Single Dial
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(SpektraBrand.onCanvas.copy(alpha = 0.08f))
                            .border(0.6.dp, SpektraBrand.onCanvas.copy(alpha = 0.16f), CircleShape)
                            .clickable(
                                role = Role.Button,
                                onClick = {
                                    GrainHaptics.detentTick(ctx)
                                    onDismiss()
                                },
                            )
                            .testTag(GrainLayoutTestTags.EDITOR_STOCK_PANEL_CLOSE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SpectraIcons.Cancel,
                            contentDescription = stringResource(R.string.grain_stock_panel_done),
                            tint = SpektraBrand.onCanvas.copy(alpha = 0.90f),
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.12f),
                )

                // --- Compact Scrollable Card Grid (stays open on tap for rapid A/B comparison) ---
                when (selectedTab) {
                    0 -> QuickPresetCompactGrid(
                        activePresetId = activePresetId,
                        activeCustomPresetId = activeCustomPresetId,
                        activeFilmId = activeFilmId,
                        activePrintId = activePrintId,
                        scanFilm = scanFilm,
                        customPresets = customPresets,
                        onSelectPreset = { preset ->
                            GrainHaptics.detentTick(ctx)
                            onSelectPreset(preset)
                        },
                        onSelectCustomPreset = { custom ->
                            GrainHaptics.detentTick(ctx)
                            onSelectCustomPreset(custom)
                        },
                        onLongPressCustomPreset = { custom ->
                            VoraHaptics.performAdjustActivated(ctx, view)
                            onLongPressCustomPreset(custom)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    1 -> FilmStockCompactGrid(
                        filmGroups = filmGroups,
                        activeFilmId = activeFilmId,
                        onSelectFilm = { filmId ->
                            GrainHaptics.detentTick(ctx)
                            onSelectFilm(filmId)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                    else -> PrintPaperCompactGrid(
                        printGroups = printGroups,
                        activeFilmId = activeFilmId,
                        activePrintId = activePrintId,
                        scanFilm = scanFilm,
                        isBwFilm = isBwFilm,
                        paperGrade = paperGrade,
                        onSelectPrint = { printId ->
                            GrainHaptics.detentTick(ctx)
                            onSelectPrint(printId)
                        },
                        onToggleScanFilm = { checked ->
                            GrainHaptics.detentTick(ctx)
                            onToggleScanFilm(checked)
                        },
                        onSelectPaperGrade = { grade ->
                            GrainHaptics.detentTick(ctx)
                            onSelectPaperGrade(grade)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun InlineStockTabItem(
    text: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = text,
            color = if (selected) {
                SpektraBrand.cameraAccentAmber
            } else {
                SpektraBrand.onCanvas.copy(alpha = 0.68f)
            },
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
        GrainAmberUnderline(selected = selected, selectedWidth = 16.dp)
    }
}

@Composable
private fun QuickPresetCompactGrid(
    activePresetId: String,
    activeCustomPresetId: String,
    activeFilmId: String,
    activePrintId: String,
    scanFilm: Boolean,
    customPresets: List<CustomPreset>,
    onSelectPreset: (GrainFilmSelection) -> Unit,
    onSelectCustomPreset: (CustomPreset) -> Unit,
    onLongPressCustomPreset: (CustomPreset) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        items(
            items = GrainFilmLibrary.CURATED_QUICK_STOCKS,
            key = { "inline_preset_${it.presetId}" },
        ) { preset ->
            val isSelected = activeCustomPresetId.isEmpty() &&
                activePresetId == preset.presetId &&
                activeFilmId == preset.filmId &&
                activePrintId == preset.printId &&
                scanFilm == preset.scanFilm
            CompactStockCard(
                title = preset.displayName,
                subtitle = compactPresetSubtitle(preset.presetId, preset.subtitleZh),
                accentColor = Color(preset.accentColorArgb),
                selected = isSelected,
                badgeText = if (preset.isGrainDefault) stringResource(R.string.grain_stock_default_badge) else null,
                enabled = true,
                onClick = { onSelectPreset(preset) },
                modifier = Modifier.testTag("${GrainLayoutTestTags.EDITOR_STOCK_PRESET_PREFIX}${preset.presetId}"),
            )
        }

        item(key = "recipe_import", span = { GridItemSpan(maxLineSpan) }) {
            RecipeImportButton()
        }
        if (customPresets.isNotEmpty()) {
            item(
                key = "inline_custom_presets_header",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                CompactGroupHeader("我的自定义预设（长按重命名或删除）")
            }
            items(
                items = customPresets,
                key = { "inline_custom_${it.id}" },
            ) { custom ->
                val baseName = GrainFilmLibrary.findQuickPresetById(custom.baseFilmId)?.displayName ?: "Clear"
                val isSelected = activeCustomPresetId == custom.id
                CompactStockCard(
                    title = custom.name,
                    subtitle = "自定义 · $baseName",
                    accentColor = Color(custom.accentColorArgb),
                    selected = isSelected,
                    badgeText = "自定义",
                    enabled = true,
                    onClick = { onSelectCustomPreset(custom) },
                    onLongClick = { onLongPressCustomPreset(custom) },
                    modifier = Modifier.testTag("${GrainLayoutTestTags.EDITOR_STOCK_PRESET_PREFIX}custom_${custom.id}"),
                )
            }
        }
    }
}

@Composable
private fun FilmStockCompactGrid(
    filmGroups: List<DropdownGroup>,
    activeFilmId: String,
    onSelectFilm: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        filmGroups.forEach { group ->
            item(
                key = "inline_fg_${group.title}",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                CompactGroupHeader(GrainFilmLibrary.groupTitleZh(group.title))
            }
            items(
                items = group.options,
                key = { "inline_film_${it.id}" },
            ) { opt ->
                val isSelected = opt.id == activeFilmId
                val isDefaultPortra = opt.id == GrainDefaultLook.FILM_PROFILE_ID
                CompactStockCard(
                    title = compactStockShortName(opt.label),
                    subtitle = compactStockSubtitle(opt.id, opt.spec),
                    accentColor = Color(GrainFilmLibrary.accentArgbForStock(opt.id)),
                    selected = isSelected,
                    badgeText = if (isDefaultPortra) stringResource(R.string.grain_stock_default_badge) else null,
                    enabled = true,
                    onClick = { onSelectFilm(opt.id) },
                )
            }
        }
    }
}

@Composable
private fun PrintPaperCompactGrid(
    printGroups: List<DropdownGroup>,
    activeFilmId: String,
    activePrintId: String,
    scanFilm: Boolean,
    isBwFilm: Boolean,
    paperGrade: String?,
    onSelectPrint: (String) -> Unit,
    onToggleScanFilm: (Boolean) -> Unit,
    onSelectPaperGrade: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Compact 1-line slide-scan toggle row
        item(
            key = "inline_slide_toggle",
            span = { GridItemSpan(maxLineSpan) },
        ) {
            val shape = RoundedCornerShape(11.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(
                        if (scanFilm) SpektraBrand.cameraRawBadgeBg else SpektraBrand.onCanvas.copy(alpha = 0.06f),
                    )
                    .border(
                        width = if (scanFilm) 0.9.dp else 0.6.dp,
                        color = if (scanFilm) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.12f),
                        shape = shape,
                    )
                    .clickable(role = Role.Switch) { onToggleScanFilm(!scanFilm) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.grain_stock_slide_mode),
                    color = if (scanFilm) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.90f),
                    fontSize = 11.5.sp,
                    fontWeight = if (scanFilm) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (scanFilm) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.16f),
                        )
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (scanFilm) {
                            stringResource(R.string.grain_stock_toggle_on)
                        } else {
                            stringResource(R.string.grain_grain_off)
                        },
                        color = if (scanFilm) SpektraBrand.onCanvasSelected else SpektraBrand.onCanvas.copy(alpha = 0.72f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // Compact Multigrade B&W contrast grade strip when silver paper is active
        if (!scanFilm && SilverPrint.isSilverPaper(activePrintId) && paperGrade != null) {
            item(
                key = "inline_bw_grade_picker",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SilverPrint.GRADES.forEach { g ->
                        val active = g.label == paperGrade
                        val shape = RoundedCornerShape(8.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(
                                    if (active) SpektraBrand.cameraRawBadgeBg else SpektraBrand.onCanvas.copy(alpha = 0.06f),
                                )
                                .border(
                                    width = if (active) 0.9.dp else 0.5.dp,
                                    color = if (active) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.12f),
                                    shape = shape,
                                )
                                .clickable { onSelectPaperGrade(g.label) }
                                .padding(vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = g.label,
                                color = if (active) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.82f),
                                fontSize = 11.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }

        if (isBwFilm) {
            item(
                key = "inline_bw_paper_hint",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                Text(
                    text = stringResource(R.string.grain_stock_bw_paper_only),
                    color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.80f),
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }

        printGroups.forEach { group ->
            item(
                key = "inline_pg_${group.title}",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                CompactGroupHeader(GrainFilmLibrary.groupTitleZh(group.title))
            }
            items(
                items = group.options,
                key = { "inline_print_${it.id}" },
            ) { opt ->
                val compatible = !SilverPrint.isMismatched(activeFilmId, opt.id)
                val isSelected = !scanFilm && opt.id == activePrintId
                CompactStockCard(
                    title = compactStockShortName(opt.label),
                    subtitle = compactStockSubtitle(opt.id, opt.spec),
                    accentColor = if (SilverPrint.isSilverPaper(opt.id)) {
                        SpektraBrand.silverAccent
                    } else {
                        SpektraBrand.cameraAccentAmber
                    },
                    selected = isSelected,
                    badgeText = if (opt.id == GrainDefaultLook.PRINT_PROFILE_ID) {
                        stringResource(R.string.grain_stock_default_badge)
                    } else {
                        null
                    },
                    enabled = compatible,
                    onClick = { if (compatible) onSelectPrint(opt.id) },
                )
            }
        }
    }
}

@Composable
private fun CompactGroupHeader(title: String) {
    Text(
        text = title,
        color = SpektraBrand.onCanvas.copy(alpha = 0.52f),
        fontSize = 10.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.4.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 2.dp, top = 4.dp, bottom = 1.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactStockCard(
    title: String,
    subtitle: String,
    accentColor: Color,
    selected: Boolean,
    badgeText: String?,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(12.dp)
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
        )
    } else {
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.34f)
            .clip(cardShape)
            .background(
                if (selected) SpektraBrand.cameraRawBadgeBg else SpektraBrand.onCanvas.copy(alpha = 0.06f),
            )
            .border(
                width = if (selected) 1.dp else 0.6.dp,
                color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.12f),
                shape = cardShape,
            )
            .then(clickModifier)
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(accentColor),
            )
            Text(
                text = title,
                color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas,
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Icon(
                    imageVector = SpectraIcons.Check,
                    contentDescription = null,
                    tint = SpektraBrand.cameraAccentAmber,
                    modifier = Modifier.size(13.dp),
                )
            } else if (badgeText != null) {
                Text(
                    text = badgeText,
                    color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.86f),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                fontSize = 10.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 13.dp),
            )
        }
    }
}

private fun compactPresetSubtitle(presetId: String, fallback: String): String = when (presetId) {
    GrainFilmLibrary.PRESET_ID_AIRY_400 -> "Portra 400 · 通透自然"
    GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200 -> "C200 · 清透冷高光"
    GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE -> "理光负片 · 青灰柔调"
    GrainFilmLibrary.PRESET_ID_NIGHT_800T -> "800T · 霓虹红晕"
    GrainFilmLibrary.PRESET_ID_BW_TRIX_400 -> "Tri-X · 粗颗粒银盐"
    else -> fallback
}

private fun compactStockShortName(rawLabel: String): String = rawLabel
    .removePrefix("Kodak ")
    .removePrefix("Fujifilm ")
    .removePrefix("Ilford ")
    .removePrefix("CineStill ")
    .replace("Crystal Archive Type II", "Crystal Archive II")
    .substringBefore(" (52")
    .trim()

private val COMPACT_STOCK_TAGS_ZH: Map<String, String> = mapOf(
    "kodak_portra_160" to "ISO 160 · 柔和人像",
    "kodak_portra_400" to "ISO 400 · 通透基准",
    "kodak_portra_800" to "ISO 800 · 暗光人像",
    "kodak_portra_800_push1" to "EI 1600 · 迫冲一档",
    "kodak_portra_800_push2" to "EI 3200 · 粗犷暗光",
    "kodak_ektar_100" to "ISO 100 · 高饱和风光",
    "kodak_gold_200" to "ISO 200 · 怀旧金暖",
    "kodak_ultramax_400" to "ISO 400 · 鲜明日常",
    "fujifilm_pro_400h" to "ISO 400 · 空气粉彩",
    "fujifilm_c200" to "ISO 200 · 清透微冷",
    "fujifilm_xtra_400" to "ISO 400 · 均衡日常",
    "cinestill_800t" to "ISO 800 · 钨丝红晕",
    "kodak_tri_x_400" to "ISO 400 · 纪实黑白",
    "ilford_hp5_plus_400" to "ISO 400 · 街头宽容",
    "kodak_tmax_100" to "ISO 100 · 极细黑白",
    "fujifilm_neopan_acros_100_ii" to "ISO 100 · 清透黑白",
    "kodak_ektachrome_100" to "E-6 · 现代反转",
    "fujifilm_provia_100f" to "E-6 · 基准反转",
    "fujifilm_velvia_100" to "E-6 · 浓烈风光",
    "kodak_kodachrome_64" to "K-14 · 复古暖调",
    "kodak_vision3_50d" to "5203 · 细腻日光",
    "kodak_vision3_250d" to "5207 · 全能电影",
    "kodak_vision3_200t" to "5213 · 室内钨丝",
    "kodak_vision3_500t" to "5219 · 电影暗光",
    "kodak_verita_200d" to "200D · 浓郁暖调",
    "kodak_2383" to "院线标准印片",
    "kodak_2393" to "高反差院线",
    "kodak_portra_endura" to "低反差柔润人像",
    "kodak_supra_endura" to "均衡明快色彩",
    "kodak_ultra_endura" to "高反差鲜艳",
    "kodak_endura_premier" to "细腻经典 RA-4",
    "kodak_ektacolor_edge" to "浓郁冲印风格",
    "fujifilm_crystal_archive_typeii" to "青绿润泽鲜活",
    "ilford_multigrade_iv_rc" to "可变反差银盐",
)

private fun compactStockSubtitle(stockId: String, spec: String): String =
    COMPACT_STOCK_TAGS_ZH[stockId] ?: spec.ifBlank { GrainFilmLibrary.stockNoteZh(stockId) }
