/*
 * Vora (Spektrafilm for Android) — Smoked Liquid Glass Live Recipe Editor panel & dialogs. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Designed for 60 fps across Android 9–15 without cross-layer real-time blur:
 *   - Floating smoked-charcoal translucent gradient card (28dp corners, 12dp breathing margins,
 *     0.75dp top-lit curved glass refraction border + soft drop shadow).
 *   - Strictly capped at <= 38% of screen height so >= 62%–65% unobstructed live viewfinder
 *     remains visible above the panel.
 *   - Shares one real [LiveRecipeDraft] across View A (`氛围盘` 2D pad + saturation) and View B
 *     (`微调` 6 chips + precision ruler slider) with zero-jump relative drag takeover.
 */
package com.spectrafilm.app.camera

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.CUSTOM_PRESET_NAME_MAX_LEN
import com.spectrafilm.app.CustomPreset
import com.spectrafilm.app.CustomPresetNameValidation
import com.spectrafilm.app.CustomPresetRules
import com.spectrafilm.app.GrainFilmLibrary
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraSmokedGlassDialog
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating bottom smoked-liquid-glass Live Recipe Editor card.
 */
@Composable
internal fun LiveRecipeEditorPanel(
    draft: LiveRecipeDraft,
    mode: LiveRecipeEditorMode,
    selectedParam: LiveRecipeParam,
    isBakingLut: Boolean,
    onModeChange: (LiveRecipeEditorMode) -> Unit,
    onSelectParam: (LiveRecipeParam) -> Unit,
    onDraftChange: (LiveRecipeDraft) -> Unit,
    onSwitchBaseFilm: (String) -> Unit,
    onReset: () -> Unit,
    onCancel: () -> Unit,
    onRequestSave: () -> Unit,
    onPanelInteractingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    isLandscape: Boolean = false,
    compactLandscape: Boolean = false,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val maxPanelHeightDp = (config.screenHeightDp * 0.38f).coerceIn(250f, 340f).dp
    val panelShape = RoundedCornerShape(if (isLandscape) 24.dp else 28.dp)

    val glassFill = remember {
        Brush.verticalGradient(
            colors = listOf(SpektraBrand.smokedGlassTop, SpektraBrand.smokedGlassBottom),
        )
    }
    val glassRim = remember {
        Brush.verticalGradient(
            colors = listOf(SpektraBrand.smokedGlassBorderTop, SpektraBrand.smokedGlassBorderBottom),
        )
    }

    Box(
        modifier = if (isLandscape) {
            modifier
        } else {
            modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isLandscape) {
                        Modifier
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                    } else {
                        Modifier.heightIn(max = maxPanelHeightDp)
                    },
                )
                .shadow(
                    elevation = 16.dp,
                    shape = panelShape,
                    ambientColor = SpektraBrand.scrim,
                    spotColor = SpektraBrand.scrim,
                )
                .clip(panelShape)
                .background(glassFill)
                .border(0.75.dp, glassRim, panelShape)
                .padding(
                    horizontal = if (isLandscape && compactLandscape) 11.dp else 14.dp,
                    vertical = if (isLandscape && compactLandscape) 9.dp else 11.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(if (isLandscape && compactLandscape) 6.dp else 8.dp),
        ) {
            // 1. Top Action Bar: Cancel / Reset | Base Film Capsule | Amber Save
            LiveRecipeTopActionBar(
                draft = draft,
                isBakingLut = isBakingLut,
                onCancel = onCancel,
                onReset = {
                    LiveRecipeHaptics.tick(context, view)
                    onReset()
                },
                onSwitchBaseFilm = { baseId ->
                    LiveRecipeHaptics.tick(context, view)
                    onSwitchBaseFilm(baseId)
                },
                onRequestSave = {
                    LiveRecipeHaptics.tick(context, view)
                    onRequestSave()
                },
            )

            // 2. Two-Segment Mode Switcher: 氛围盘 | 微调
            LiveRecipeModeSegmentedPill(
                mode = mode,
                onModeChange = { next ->
                    if (next != mode) {
                        LiveRecipeHaptics.tick(context, view)
                        onModeChange(next)
                    }
                },
            )

            // 3. Shared Parameter Workspace (height-matched across modes to avoid jarring jumps)
            AnimatedContent(
                targetState = mode,
                transitionSpec = {
                    fadeIn(tween(170, easing = FastOutSlowInEasing)) togetherWith
                        fadeOut(tween(130, easing = FastOutSlowInEasing))
                },
                label = "liveRecipeWorkspaceMode",
            ) { activeMode ->
                when (activeMode) {
                    LiveRecipeEditorMode.MOOD_PAD -> {
                        MoodPadWorkspace(
                            draft = draft,
                            onDraftChange = onDraftChange,
                            onInteractingChange = onPanelInteractingChange,
                            padHeightDp = if (isLandscape && compactLandscape) 104 else 124,
                        )
                    }
                    LiveRecipeEditorMode.FINE_TUNE -> {
                        FineTuneWorkspace(
                            draft = draft,
                            selectedParam = selectedParam,
                            screenWidthDp = if (isLandscape) 260f else config.screenWidthDp.toFloat(),
                            fontScale = density.fontScale,
                            onSelectParam = { param ->
                                LiveRecipeHaptics.tick(context, view)
                                onSelectParam(param)
                            },
                            onDraftChange = onDraftChange,
                            onInteractingChange = onPanelInteractingChange,
                            minHeightDp = if (isLandscape && compactLandscape) 136 else 164,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveRecipeTopActionBar(
    draft: LiveRecipeDraft,
    isBakingLut: Boolean,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    onSwitchBaseFilm: (String) -> Unit,
    onRequestSave: () -> Unit,
) {
    var baseMenuExpanded by remember { mutableStateOf(false) }
    val base = draft.baseSelection

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Left: Cancel + Reset
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = "取消",
                color = SpektraBrand.onCanvas.copy(alpha = 0.78f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onCancel)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
            Text(
                text = "重置",
                color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onReset)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            )
        }

        // Center: Base Film Capsule (Clear / Alpine / Negative / Mono)
        Box {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(SpektraBrand.onCanvas.copy(alpha = 0.08f))
                    .border(0.6.dp, SpektraBrand.onCanvas.copy(alpha = 0.16f), CircleShape)
                    .clickable { baseMenuExpanded = true }
                    .padding(horizontal = 11.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Color(base.accentColorArgb)),
                )
                Text(
                    text = base.displayName,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.94f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    text = "▾",
                    color = SpektraBrand.onCanvas.copy(alpha = 0.60f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                )
            }

            DropdownMenu(
                expanded = baseMenuExpanded,
                onDismissRequest = { baseMenuExpanded = false },
                containerColor = SpektraBrand.cameraSurface,
            ) {
                GrainFilmLibrary.CURATED_QUICK_STOCKS.forEach { stock ->
                    val selected = stock.presetId == draft.baseFilmId
                    DropdownMenuItem(
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(Color(stock.accentColorArgb)),
                                )
                                Text(
                                    text = stock.displayName,
                                    color = if (selected) {
                                        SpektraBrand.cameraAccentAmber
                                    } else {
                                        SpektraBrand.onCanvas
                                    },
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        },
                        onClick = {
                            baseMenuExpanded = false
                            onSwitchBaseFilm(stock.presetId)
                        },
                    )
                }
            }
        }

        // Right: Warm Amber Save Button
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(SpektraBrand.cameraAccentAmber)
                .clickable(onClick = onRequestSave)
                .padding(horizontal = 14.dp, vertical = 5.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (isBakingLut) "保存…" else "保存",
                color = SpektraBrand.onCanvasSelected,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun LiveRecipeModeSegmentedPill(
    mode: LiveRecipeEditorMode,
    onModeChange: (LiveRecipeEditorMode) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(SpektraBrand.onCanvas.copy(alpha = 0.06f))
            .border(0.5.dp, SpektraBrand.onCanvas.copy(alpha = 0.12f), CircleShape)
            .padding(2.5.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ModeSegmentButton(
            label = "氛围盘",
            selected = mode == LiveRecipeEditorMode.MOOD_PAD,
            onClick = { onModeChange(LiveRecipeEditorMode.MOOD_PAD) },
            modifier = Modifier.weight(1f),
        )
        ModeSegmentButton(
            label = "微调",
            selected = mode == LiveRecipeEditorMode.FINE_TUNE,
            onClick = { onModeChange(LiveRecipeEditorMode.FINE_TUNE) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ModeSegmentButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(
                if (selected) SpektraBrand.cameraAccentAmber.copy(alpha = 0.22f) else Color.Transparent,
            )
            .then(
                if (selected) {
                    Modifier.border(0.6.dp, SpektraBrand.cameraAccentAmber.copy(alpha = 0.65f), CircleShape)
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onClick)
            .padding(vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.68f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun MoodPadWorkspace(
    draft: LiveRecipeDraft,
    onDraftChange: (LiveRecipeDraft) -> Unit,
    onInteractingChange: (Boolean) -> Unit,
    padHeightDp: Int = 124,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val latestDraft by rememberUpdatedState(draft)
    val latestOnChange by rememberUpdatedState(onDraftChange)
    val latestOnInteracting by rememberUpdatedState(onInteractingChange)

    val padPoint = remember(draft.temp, draft.contrast, draft.shadows, draft.isMonoBase) {
        LiveMoodPadMath.projectToPad(draft)
    }
    val padShape = RoundedCornerShape(18.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Inner dark charcoal 2D Mood Pad (~92% opacity) blocking bright scene bleed-through
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(padHeightDp.dp)
                .clip(padShape)
                .background(SpektraBrand.moodPadWell)
                .border(0.6.dp, SpektraBrand.onCanvas.copy(alpha = 0.14f), padShape)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()
                        latestOnInteracting(true)
                        val anchorDraft = latestDraft
                        val startPos = down.position
                        var prevPoint = LiveMoodPadMath.projectToPad(anchorDraft)
                        val w = size.width.coerceAtLeast(1).toFloat()
                        val h = size.height.coerceAtLeast(1).toFloat()

                        try {
                            drag(down.id) { change ->
                                change.consume()
                                val dx = ((change.position.x - startPos.x) / (w * 0.5f)).coerceIn(-2f, 2f)
                                val dy = ((startPos.y - change.position.y) / (h * 0.5f)).coerceIn(-2f, 2f)
                                val nextDraft = LiveMoodPadMath.applyRelativeDrag(
                                    anchorDraft = anchorDraft,
                                    dx = dx,
                                    dy = dy,
                                )
                                val nextPoint = LiveMoodPadMath.projectToPad(nextDraft)
                                if (LiveMoodPadMath.crossedCenterAxis(prevPoint, nextPoint)) {
                                    LiveRecipeHaptics.tick(context, view)
                                }
                                prevPoint = nextPoint
                                latestOnChange(nextDraft)
                            }
                        } finally {
                            latestOnInteracting(false)
                        }
                    }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val cx = w * 0.5f
                val cy = h * 0.5f

                // Subtle cool/warm horizontal wash (dimmed for Mono)
                if (!draft.isMonoBase) {
                    drawRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                SpektraBrand.moodPadCoolGlow,
                                Color.Transparent,
                                SpektraBrand.moodPadWarmGlow,
                            ),
                        ),
                    )
                }
                // Subtle airy/deep vertical wash
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            SpektraBrand.moodPadAiryGlow,
                            Color.Transparent,
                            SpektraBrand.moodPadDeepGlow,
                        ),
                    ),
                )

                // Fine center crosshair
                drawLine(
                    color = SpektraBrand.moodPadGridLine,
                    start = Offset(cx, 12.dp.toPx()),
                    end = Offset(cx, h - 12.dp.toPx()),
                    strokeWidth = 0.75.dp.toPx(),
                )
                drawLine(
                    color = SpektraBrand.moodPadGridLine,
                    start = Offset(14.dp.toPx(), cy),
                    end = Offset(w - 14.dp.toPx(), cy),
                    strokeWidth = 0.75.dp.toPx(),
                )

                // Center origin dot
                drawCircle(
                    color = SpektraBrand.onCanvas.copy(alpha = 0.30f),
                    radius = 2.dp.toPx(),
                    center = Offset(cx, cy),
                )

                // Active reticle dot mapped from real parameter projection
                val padX = (cx + padPoint.x * (w * 0.43f)).coerceIn(14.dp.toPx(), w - 14.dp.toPx())
                val padY = (cy - padPoint.y * (h * 0.38f)).coerceIn(14.dp.toPx(), h - 14.dp.toPx())
                val dotCenter = Offset(padX, padY)

                drawCircle(
                    color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.26f),
                    radius = 12.dp.toPx(),
                    center = dotCenter,
                )
                drawCircle(
                    color = SpektraBrand.cameraAccentAmber,
                    radius = 5.5.dp.toPx(),
                    center = dotCenter,
                )
                drawCircle(
                    color = SpektraBrand.onCanvas,
                    radius = 5.5.dp.toPx(),
                    center = dotCenter,
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }

            // Minimal edge labels: 通透 / 厚重 / 冷 / 暖
            Text(
                text = "通透",
                color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 5.dp),
            )
            Text(
                text = "厚重",
                color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 5.dp),
            )
            Text(
                text = "冷",
                color = SpektraBrand.onCanvas.copy(alpha = if (draft.isMonoBase) 0.24f else 0.56f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 9.dp),
            )
            Text(
                text = "暖",
                color = SpektraBrand.onCanvas.copy(alpha = if (draft.isMonoBase) 0.24f else 0.56f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 9.dp),
            )
        }

        // Compact horizontal Saturation slider directly below the 2D Mood Pad
        LiveRecipeRulerSlider(
            param = LiveRecipeParam.SATURATION,
            value = draft.saturation,
            enabled = !draft.isMonoBase,
            disabledHint = if (draft.isMonoBase) "黑白基底" else null,
            onValueChange = { nextVal ->
                onDraftChange(draft.withParam(LiveRecipeParam.SATURATION, nextVal))
            },
            onInteractingChange = onInteractingChange,
        )
    }
}

@Composable
private fun FineTuneWorkspace(
    draft: LiveRecipeDraft,
    selectedParam: LiveRecipeParam,
    screenWidthDp: Float,
    fontScale: Float,
    onSelectParam: (LiveRecipeParam) -> Unit,
    onDraftChange: (LiveRecipeDraft) -> Unit,
    onInteractingChange: (Boolean) -> Unit,
    minHeightDp: Int = 164,
) {
    val scrollable = remember(screenWidthDp, fontScale) {
        LiveRecipeChipLayoutPolicy.shouldScrollHorizontally(screenWidthDp, fontScale)
    }
    val params = remember { LiveRecipeParam.entries }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minHeightDp.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Spacer(Modifier.height(6.dp))

        // Single-row 6 chips: forced maxLines=1, softWrap=false; auto-scrolls on narrow/large-font
        if (scrollable) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                params.forEach { param ->
                    FineTuneParamChip(
                        param = param,
                        selected = param == selectedParam,
                        modified = draft.isModified(param),
                        dimmed = draft.isMonoBase && param.isColorOnly,
                        onClick = { onSelectParam(param) },
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                params.forEach { param ->
                    FineTuneParamChip(
                        param = param,
                        selected = param == selectedParam,
                        modified = draft.isModified(param),
                        dimmed = draft.isMonoBase && param.isColorOnly,
                        onClick = { onSelectParam(param) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        val isDisabled = draft.isMonoBase && selectedParam.isColorOnly
        LiveRecipeRulerSlider(
            param = selectedParam,
            value = draft.readParam(selectedParam),
            enabled = !isDisabled,
            disabledHint = if (isDisabled) "黑白基底下色彩项不生效" else null,
            onValueChange = { nextVal ->
                onDraftChange(draft.withParam(selectedParam, nextVal))
            },
            onInteractingChange = onInteractingChange,
        )

        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun FineTuneParamChip(
    param: LiveRecipeParam,
    selected: Boolean,
    modified: Boolean,
    dimmed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val bgColor = when {
        selected -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.22f)
        else -> SpektraBrand.onCanvas.copy(alpha = 0.06f)
    }
    val borderColor = when {
        selected -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.72f)
        modified -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.32f)
        else -> SpektraBrand.onCanvas.copy(alpha = 0.12f)
    }
    val textColor = when {
        selected -> SpektraBrand.cameraAccentAmber
        dimmed -> SpektraBrand.onCanvas.copy(alpha = 0.36f)
        else -> SpektraBrand.onCanvas.copy(alpha = 0.88f)
    }

    Column(
        modifier = modifier
            .clip(shape)
            .background(bgColor)
            .border(0.6.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            text = param.labelZh,
            color = textColor,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(
                    if (modified && !dimmed) SpektraBrand.cameraAccentAmber else Color.Transparent,
                ),
        )
    }
}

/**
 * Precision horizontal ruler slider with fine tick marks, center zero notch, live numeric readout,
 * and zero-crossing haptic feedback.
 */
@Composable
private fun LiveRecipeRulerSlider(
    param: LiveRecipeParam,
    value: Float,
    enabled: Boolean,
    disabledHint: String?,
    onValueChange: (Float) -> Unit,
    onInteractingChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val latestValue by rememberUpdatedState(value)
    val latestParam by rememberUpdatedState(param)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnInteracting by rememberUpdatedState(onInteractingChange)

    val span = (param.maxValue - param.minValue).coerceAtLeast(1f)
    val fraction = ((value - param.minValue) / span).coerceIn(0f, 1f)
    val hasCenterZero = param.minValue < 0f && param.maxValue > 0f
    val zeroFraction = if (hasCenterZero) (0f - param.minValue) / span else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.42f),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = param.labelZh,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.78f),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
                if (disabledHint != null) {
                    Text(
                        text = disabledHint,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.45f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Text(
                text = param.format(value),
                color = if (enabled) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.50f),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(30.dp)
                .pointerInput(enabled, param) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()
                        latestOnInteracting(true)
                        val w = size.width.coerceAtLeast(1).toFloat()
                        val padPx = 10.dp.toPx()
                        val usable = (w - padPx * 2f).coerceAtLeast(1f)
                        var prevVal = latestValue

                        fun updateForX(x: Float) {
                            val f = ((x - padPx) / usable).coerceIn(0f, 1f)
                            val p = latestParam
                            val raw = p.minValue + f * (p.maxValue - p.minValue)
                            val snapped = p.snap(raw)
                            if (snapped != prevVal) {
                                if (p.minValue < 0f && ((prevVal < 0f && snapped >= 0f) || (prevVal > 0f && snapped <= 0f))) {
                                    LiveRecipeHaptics.tick(context, view)
                                }
                                prevVal = snapped
                                latestOnChange(snapped)
                            }
                        }

                        updateForX(down.position.x)
                        try {
                            drag(down.id) { change ->
                                change.consume()
                                updateForX(change.position.x)
                            }
                        } finally {
                            latestOnInteracting(false)
                        }
                    }
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val padPx = 10.dp.toPx()
                val usable = (size.width - padPx * 2f).coerceAtLeast(1f)
                val cy = size.height * 0.56f

                // Fine ruler ticks
                val tickCount = 24
                for (i in 0..tickCount) {
                    val tf = i / tickCount.toFloat()
                    val tx = padPx + tf * usable
                    val isCenter = hasCenterZero && abs(tf - zeroFraction) < 0.02f
                    val isMajor = i % 6 == 0 || isCenter
                    val tickHalf = if (isCenter) 6.dp.toPx() else if (isMajor) 4.dp.toPx() else 2.2.dp.toPx()
                    drawLine(
                        color = if (isCenter) {
                            SpektraBrand.onCanvas.copy(alpha = 0.55f)
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = if (isMajor) 0.28f else 0.14f)
                        },
                        start = Offset(tx, cy - tickHalf),
                        end = Offset(tx, cy + tickHalf),
                        strokeWidth = if (isCenter) 1.2.dp.toPx() else 0.75.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // Track base
                drawLine(
                    color = SpektraBrand.onCanvas.copy(alpha = 0.20f),
                    start = Offset(padPx, cy),
                    end = Offset(padPx + usable, cy),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                // Active amber segment (from center zero or left edge)
                val thumbX = padPx + fraction * usable
                val anchorX = padPx + zeroFraction * usable
                drawLine(
                    color = SpektraBrand.cameraAccentAmber,
                    start = Offset(minOf(anchorX, thumbX), cy),
                    end = Offset(maxOf(anchorX, thumbX), cy),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )

                // Tactile thumb
                drawCircle(
                    color = SpektraBrand.cameraAccentAmber,
                    radius = 6.dp.toPx(),
                    center = Offset(thumbX, cy),
                )
                drawCircle(
                    color = SpektraBrand.onCanvas,
                    radius = 6.dp.toPx(),
                    center = Offset(thumbX, cy),
                    style = Stroke(width = 1.1.dp.toPx()),
                )
            }
        }
    }
}

/**
 * Save panel for Live Recipe Editor:
 *   - Preset name (1..20 chars, built-in name protection)
 *   - Accent color dot picker
 *   - Include WB offset toggle (default ON)
 *   - Include Exposure offset toggle (default OFF)
 *   - Overwrite vs Save As when editing an existing custom preset
 */
@Composable
internal fun LiveRecipeSaveDialog(
    draft: LiveRecipeDraft,
    existingPresets: List<CustomPreset>,
    onConfirmSave: (
        trimmedName: String,
        accentColorArgb: Long,
        includeWbOffset: Boolean,
        includeExposureOffset: Boolean,
        overwritePresetId: String?,
        allowNameOverwrite: Boolean,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    var nameText by remember(draft.editingPresetId, draft.editingPresetName) {
        mutableStateOf(draft.editingPresetName.orEmpty())
    }
    var selectedDotArgb by remember(draft.accentColorArgb) {
        mutableStateOf(draft.accentColorArgb)
    }
    var includeWbOffset by remember { mutableStateOf(true) }
    var includeExposureOffset by remember { mutableStateOf(false) }
    var conflictPreset by remember { mutableStateOf<CustomPreset?>(null) }

    val validation = remember(nameText) { CustomPresetRules.validateName(nameText) }
    val errorText = when (validation) {
        is CustomPresetNameValidation.Valid -> null
        CustomPresetNameValidation.Empty -> if (nameText.isEmpty()) null else "预设名称不能为空"
        CustomPresetNameValidation.TooLong -> "名称最多 $CUSTOM_PRESET_NAME_MAX_LEN 个字符"
        CustomPresetNameValidation.ReservedBuiltIn -> "不可与内置胶片（Clear / Alpine / Negative / Mono）重名"
    }

    val pendingConflict = conflictPreset
    if (pendingConflict != null) {
        VoraSmokedGlassDialog(
            onDismissRequest = { conflictPreset = null },
            title = {
                Text("覆盖已有预设？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            },
            text = {
                Text(
                    text = "已存在名为「${pendingConflict.name}」的自定义预设，是否用当前实景配方覆盖更新？",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = nameText.trim()
                        conflictPreset = null
                        onConfirmSave(
                            trimmed,
                            selectedDotArgb,
                            includeWbOffset,
                            includeExposureOffset,
                            null,
                            true,
                        )
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpektraBrand.cameraAccentAmber,
                        contentColor = SpektraBrand.onCanvasSelected,
                    ),
                ) {
                    Text("覆盖更新", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { conflictPreset = null }) {
                    Text("取消换名", color = SpektraBrand.onCanvas.copy(alpha = 0.80f))
                }
            },
        )
        return
    }

    VoraSmokedGlassDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (draft.isEditingExistingCustom) "保存配方改动" else "存为自定义预设",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "基底：${draft.baseSelection.displayName}",
                    fontSize = 12.sp,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.64f),
                )
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { if (it.length <= CUSTOM_PRESET_NAME_MAX_LEN + 4) nameText = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "输入预设名称（1–20字）",
                            color = SpektraBrand.onCanvas.copy(alpha = 0.42f),
                            fontSize = 13.5.sp,
                        )
                    },
                    isError = errorText != null,
                    supportingText = {
                        val msg = errorText ?: "${nameText.trim().length}/$CUSTOM_PRESET_NAME_MAX_LEN"
                        Text(
                            text = msg,
                            color = if (errorText != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.50f)
                            },
                            fontSize = 11.5.sp,
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SpektraBrand.onCanvas,
                        unfocusedTextColor = SpektraBrand.onCanvas,
                        focusedBorderColor = SpektraBrand.cameraAccentAmber,
                        unfocusedBorderColor = SpektraBrand.onCanvas.copy(alpha = 0.28f),
                        cursorColor = SpektraBrand.cameraAccentAmber,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Color swatch dot picker
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "预设色点",
                        fontSize = 12.5.sp,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.78f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SpektraBrand.recipeDotSwatches.forEach { argb ->
                            val picked = selectedDotArgb == argb
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (picked) {
                                            Modifier.border(1.5.dp, SpektraBrand.onCanvas, CircleShape)
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .clickable { selectedDotArgb = argb }
                                    .padding(3.dp)
                                    .clip(CircleShape)
                                    .background(Color(argb)),
                            )
                        }
                    }
                }

                // Toggles: WB offset (default ON) & Exposure offset (default OFF)
                SaveOptionToggleRow(
                    label = "包含白平衡偏移",
                    checked = includeWbOffset,
                    enabled = !draft.isMonoBase,
                    onCheckedChange = { includeWbOffset = it },
                )
                SaveOptionToggleRow(
                    label = "包含曝光偏移",
                    checked = includeExposureOffset,
                    enabled = true,
                    onCheckedChange = { includeExposureOffset = it },
                )
            }
        },
        confirmButton = {
            if (draft.isEditingExistingCustom) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        enabled = validation is CustomPresetNameValidation.Valid,
                        onClick = {
                            val valid = validation as? CustomPresetNameValidation.Valid ?: return@OutlinedButton
                            val existing = existingPresets.firstOrNull {
                                it.name.equals(valid.trimmedName, ignoreCase = true)
                            }
                            if (existing != null) {
                                conflictPreset = existing
                            } else {
                                onConfirmSave(
                                    valid.trimmedName,
                                    selectedDotArgb,
                                    includeWbOffset,
                                    includeExposureOffset,
                                    null,
                                    false,
                                )
                            }
                        },
                    ) {
                        Text("另存为", color = SpektraBrand.onCanvas, fontSize = 12.5.sp)
                    }
                    Button(
                        enabled = validation is CustomPresetNameValidation.Valid,
                        onClick = {
                            val valid = validation as? CustomPresetNameValidation.Valid ?: return@Button
                            val otherConflict = existingPresets.firstOrNull {
                                it.id != draft.editingPresetId && it.name.equals(valid.trimmedName, ignoreCase = true)
                            }
                            if (otherConflict != null) {
                                conflictPreset = otherConflict
                            } else {
                                onConfirmSave(
                                    valid.trimmedName,
                                    selectedDotArgb,
                                    includeWbOffset,
                                    includeExposureOffset,
                                    draft.editingPresetId,
                                    true,
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpektraBrand.cameraAccentAmber,
                            contentColor = SpektraBrand.onCanvasSelected,
                        ),
                    ) {
                        Text("覆盖保存", fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
                    }
                }
            } else {
                Button(
                    enabled = validation is CustomPresetNameValidation.Valid,
                    onClick = {
                        val valid = validation as? CustomPresetNameValidation.Valid ?: return@Button
                        val existing = existingPresets.firstOrNull {
                            it.name.equals(valid.trimmedName, ignoreCase = true)
                        }
                        if (existing != null) {
                            conflictPreset = existing
                        } else {
                            onConfirmSave(
                                valid.trimmedName,
                                selectedDotArgb,
                                includeWbOffset,
                                includeExposureOffset,
                                null,
                                false,
                            )
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpektraBrand.cameraAccentAmber,
                        contentColor = SpektraBrand.onCanvasSelected,
                    ),
                ) {
                    Text("保存", fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = SpektraBrand.onCanvas.copy(alpha = 0.78f))
            }
        },
    )
}

@Composable
private fun SaveOptionToggleRow(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            color = SpektraBrand.onCanvas.copy(alpha = 0.84f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        )
        Switch(
            checked = checked && enabled,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = SpektraBrand.onCanvasSelected,
                checkedTrackColor = SpektraBrand.cameraAccentAmber,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = SpektraBrand.onCanvas.copy(alpha = 0.72f),
                uncheckedTrackColor = SpektraBrand.onCanvas.copy(alpha = 0.16f),
                uncheckedBorderColor = SpektraBrand.onCanvas.copy(alpha = 0.28f),
            ),
        )
    }
}

/**
 * Lightweight discard confirmation when cancelling or pressing Back with unsaved recipe changes.
 */
@Composable
internal fun LiveRecipeDiscardDialog(
    onConfirmDiscard: () -> Unit,
    onDismiss: () -> Unit,
) {
    VoraSmokedGlassDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("放弃未保存的配方改动？", fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold)
        },
        text = {
            Text(
                text = "当前调色参数尚未保存，退出后将恢复进入前的预设效果。",
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirmDiscard,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("放弃改动", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("继续编辑", color = SpektraBrand.cameraAccentAmber, fontWeight = FontWeight.Medium)
            }
        },
    )
}
