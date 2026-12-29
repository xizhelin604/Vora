/*
 * Spektrafilm for Android — Grain darkroom Single Dial & independent Grain slider. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Tactile darkroom control surface:
 *   - Independent Grain slider fixed directly above the dial (one-thumb continuous control)
 *   - 5 concise parameter tabs (曝光 / 白平衡 / Tint / 高光 / 肤色) with dirty-state dots
 *     and double-tap-to-zero reset
 *   - Curved precision physical tick dial with perspective falloff, moving zero detent dot,
 *     fixed amber center needle, fine haptic feedback per tick, and double-tap-to-zero
 */
package com.spectrafilm.app.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.GrainAmberUnderline
import com.spectrafilm.app.GrainGlassConfig
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import dev.chrisbanes.haze.HazeState
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Independent slim film-grain strength slider fixed right above the Single Dial.
 * One-handed drag adjusts grain from 0% (off) to 100% (coarse); double-tap label resets to 0%.
 */
@Composable
internal fun DarkroomGrainSlider(
    grainPercent: Float,
    onGrainChange: (Float) -> Unit,
    onResetGrain: () -> Unit,
    onInteractingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    vignettePercent: Float? = null,
    onToggleVignette: (() -> Unit)? = null,
    compact: Boolean = false,
) {
    val ctx = LocalContext.current
    val latestGrain by rememberUpdatedState(grainPercent)
    val latestOnChange by rememberUpdatedState(onGrainChange)
    val latestOnInteracting by rememberUpdatedState(onInteractingChange)
    var lastHapticBucket by remember { mutableIntStateOf((grainPercent / 5f).roundToInt()) }

    val roundedPct = grainPercent.roundToInt().coerceIn(0, 100)
    val isActive = roundedPct > 0

    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) 12.dp else 16.dp,
                    vertical = if (compact) 2.dp else 7.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
        ) {
            // Left label: double-tap to zero/turn off grain.
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                GrainHaptics.dialZeroDetent(ctx)
                                onResetGrain()
                            },
                        )
                    }
                    .padding(
                        horizontal = if (compact) 3.dp else 4.dp,
                        vertical = if (compact) 1.dp else 4.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp),
            ) {
                Icon(
                    imageVector = SpectraIcons.Grain,
                    contentDescription = stringResource(R.string.grain_grain_label),
                    tint = if (isActive) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.56f),
                    modifier = Modifier.size(if (compact) 13.dp else 15.dp),
                )
                Text(
                    text = stringResource(R.string.grain_grain_label),
                    color = if (isActive) SpektraBrand.onCanvas.copy(alpha = 0.94f) else SpektraBrand.onCanvas.copy(alpha = 0.68f),
                    fontSize = if (compact) 11.sp else 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }

            // Tactile custom darkroom slider track
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(if (compact) 22.dp else 30.dp)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                GrainHaptics.dialZeroDetent(ctx)
                                onResetGrain()
                            },
                            onTap = { pos ->
                                val w = size.width.coerceAtLeast(1).toFloat()
                                val pct = ((pos.x / w) * 100f).coerceIn(0f, 100f)
                                GrainHaptics.dialTick(ctx)
                                latestOnChange(pct)
                            },
                        )
                    }
                    .pointerInput(Unit) {
                        var dragPct = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { startOffset ->
                                val w = size.width.coerceAtLeast(1).toFloat()
                                dragPct = ((startOffset.x / w) * 100f).coerceIn(0f, 100f)
                                lastHapticBucket = (dragPct / 5f).roundToInt()
                                latestOnInteracting(true)
                                latestOnChange(dragPct)
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val w = size.width.coerceAtLeast(1).toFloat()
                                dragPct = (dragPct + (dragAmount / w) * 100f).coerceIn(0f, 100f)
                                val bucket = (dragPct / 5f).roundToInt()
                                if (bucket != lastHapticBucket) {
                                    lastHapticBucket = bucket
                                    if (bucket == 0) {
                                        GrainHaptics.dialZeroDetent(ctx)
                                    } else {
                                        GrainHaptics.dialTick(ctx)
                                    }
                                }
                                latestOnChange(dragPct)
                            },
                            onDragEnd = { latestOnInteracting(false) },
                            onDragCancel = { latestOnInteracting(false) },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(if (compact) 18.dp else 26.dp)) {
                    val trackY = size.height / 2f
                    val trackH = if (compact) 2.5.dp.toPx() else 3.dp.toPx()
                    val frac = (latestGrain / 100f).coerceIn(0f, 1f)
                    val thumbRadius = if (compact) 5.dp.toPx() else 6.dp.toPx()
                    val thumbX = (frac * size.width).coerceIn(thumbRadius, size.width - thumbRadius)

                    // Background rail
                    drawRoundRect(
                        color = SpektraBrand.onCanvas.copy(alpha = 0.20f),
                        topLeft = Offset(0f, trackY - trackH / 2f),
                        size = Size(size.width, trackH),
                        cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
                    )

                    // Subtle calibration ticks along rail
                    val tickCount = 10
                    val tickHalfH = if (compact) 2.5.dp.toPx() else 3.5.dp.toPx()
                    for (i in 1 until tickCount) {
                        val tx = size.width * (i.toFloat() / tickCount)
                        drawLine(
                            color = SpektraBrand.onCanvas.copy(alpha = 0.22f),
                            start = Offset(tx, trackY - tickHalfH),
                            end = Offset(tx, trackY + tickHalfH),
                            strokeWidth = 1.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    // Active amber fill
                    if (frac > 0.005f) {
                        drawRoundRect(
                            color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.90f),
                            topLeft = Offset(0f, trackY - trackH / 2f),
                            size = Size(thumbX, trackH),
                            cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
                        )
                    }

                    // Crisp darkroom thumb
                    drawCircle(
                        color = if (isActive) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.78f),
                        radius = thumbRadius,
                        center = Offset(thumbX, trackY),
                    )
                    drawCircle(
                        color = SpektraBrand.settingsGlassThumbCore,
                        radius = if (compact) 1.8.dp.toPx() else 2.2.dp.toPx(),
                        center = Offset(thumbX, trackY),
                    )
                }
            }

            // Right numeric percentage readout
            Text(
                text = if (isActive) "$roundedPct%" else stringResource(R.string.grain_grain_off),
                style = TextStyle(
                    fontFeatureSettings = "tnum",
                    fontSize = if (compact) 11.sp else 11.5.sp,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = TextAlign.End,
                ),
                color = if (isActive) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.56f),
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.width(if (compact) 34.dp else 38.dp),
            )

            // Optional 1-tap Vignette toggle chip (shown for Negative or when vignette is active)
            if (vignettePercent != null && onToggleVignette != null) {
                val vigRounded = vignettePercent.roundToInt()
                val vigOn = vigRounded != 0
                Box(
                    modifier = Modifier
                        .size(width = 0.75.dp, height = if (compact) 12.dp else 14.dp)
                        .background(SpektraBrand.onCanvas.copy(alpha = 0.18f)),
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (vigOn) SpektraBrand.cameraRawBadgeBg else SpektraBrand.onCanvas.copy(alpha = 0.06f),
                        )
                        .border(
                            width = 0.6.dp,
                            color = if (vigOn) {
                                SpektraBrand.cameraAccentAmber.copy(alpha = 0.65f)
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.18f)
                            },
                            shape = CircleShape,
                        )
                        .pointerInput(onToggleVignette) {
                            detectTapGestures(
                                onTap = {
                                    GrainHaptics.detentTick(ctx)
                                    onToggleVignette()
                                },
                            )
                        }
                        .padding(
                            horizontal = if (compact) 6.dp else 8.dp,
                            vertical = if (compact) 2.dp else 4.dp,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (vigOn) {
                            "${stringResource(R.string.grain_vignette_label)} $vigRounded%"
                        } else {
                            "${stringResource(R.string.grain_vignette_label)} ${stringResource(R.string.grain_grain_off)}"
                        },
                        style = TextStyle(
                            fontFeatureSettings = "tnum",
                            fontSize = if (compact) 10.sp else 10.5.sp,
                            fontWeight = if (vigOn) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (vigOn) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.58f),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    ProvideGrainHudDensity {
        if (hazeState != null) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = CircleShape,
                backdropColor = SpektraBrand.canvasNearBlack,
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compact) 12.dp else 14.dp),
            ) {
                content()
            }
        } else {
            Box(modifier = modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

/**
 * Grain darkroom Single Dial deck wrapped in a translucent Liquid Glass floating panel:
 *  - 5 parameter switcher tabs on top (amber text + fine underline, never solid-tinted glass)
 *  - Live tabular numeric readout
 *  - Tactile curved/arc tick wheel with fine haptics and double-tap-to-zero
 */
@Composable
internal fun GrainSingleDial(
    activeParam: GrainDialParam,
    value: Float,
    modifiedFlags: Map<GrainDialParam, Boolean>,
    disabledParams: Set<GrainDialParam> = emptySet(),
    onSelectParam: (GrainDialParam) -> Unit,
    onValueChange: (GrainDialParam, Float) -> Unit,
    onResetParam: (GrainDialParam) -> Unit,
    onInteractingChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hazeState: HazeState? = null,
    compact: Boolean = false,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current

    val latestParam by rememberUpdatedState(activeParam)
    val latestValue by rememberUpdatedState(value)
    val latestOnSelectParam by rememberUpdatedState(onSelectParam)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnReset by rememberUpdatedState(onResetParam)
    val latestOnInteracting by rememberUpdatedState(onInteractingChange)

    val isModified = modifiedFlags[activeParam] == true

    val dialContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    top = if (compact) 3.dp else 6.dp,
                    bottom = if (compact) 4.dp else 10.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // --- 5 Parameter Tabs (曝光 / 白平衡 / Tint / 高光 / 肤色) ---
            // In compact landscape mode, place the live numeric readout inline on the right of
            // the 5 tabs to reclaim an entire vertical row for the photo canvas.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GrainDialParam.entries.forEach { param ->
                    val disabled = param in disabledParams
                    val selected = !disabled && param == activeParam
                    val dirty = !disabled && modifiedFlags[param] == true
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(CircleShape)
                            .pointerInput(param, disabled) {
                                if (!disabled) {
                                    detectTapGestures(
                                        onTap = {
                                            if (latestParam != param) {
                                                GrainHaptics.detentTick(ctx)
                                                latestOnSelectParam(param)
                                            }
                                        },
                                        onDoubleTap = {
                                            GrainHaptics.dialZeroDetent(ctx)
                                            latestOnSelectParam(param)
                                            latestOnReset(param)
                                        },
                                    )
                                }
                            }
                            .padding(vertical = if (compact) 3.dp else 7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (compact) 1.5.dp else 3.dp),
                    ) {
                        Text(
                            text = stringResource(param.labelRes),
                            color = when {
                                disabled -> SpektraBrand.onCanvas.copy(alpha = 0.24f)
                                selected -> SpektraBrand.cameraAccentAmber
                                dirty -> SpektraBrand.onCanvas.copy(alpha = 0.92f)
                                else -> SpektraBrand.onCanvas.copy(alpha = 0.64f)
                            },
                            fontSize = if (compact) 11.5.sp else 12.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                        GrainAmberUnderline(
                            selected = selected,
                            dirty = dirty,
                            selectedWidth = if (compact) 14.dp else 18.dp,
                        )
                    }
                }

                if (compact) {
                    Box(
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .size(width = 0.75.dp, height = 14.dp)
                            .background(SpektraBrand.onCanvas.copy(alpha = 0.16f)),
                    )
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .pointerInput(activeParam) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        GrainHaptics.dialZeroDetent(ctx)
                                        latestOnReset(latestParam)
                                    },
                                )
                            }
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text(
                            text = GrainDialModel.formatValue(activeParam, value),
                            style = TextStyle(
                                fontFeatureSettings = "tnum",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 0.3.sp,
                            ),
                            color = if (isModified) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.86f),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            // --- Live Numeric Value Readout + Subtle Double-Tap Reset Hint (portrait) ---
            if (!compact) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .pointerInput(activeParam) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        GrainHaptics.dialZeroDetent(ctx)
                                        latestOnReset(latestParam)
                                    },
                                )
                            }
                            .padding(horizontal = 10.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = GrainDialModel.formatValue(activeParam, value),
                                style = TextStyle(
                                    fontFeatureSettings = "tnum",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 0.4.sp,
                                ),
                                color = if (isModified) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.86f),
                                maxLines = 1,
                                softWrap = false,
                            )
                            if (isModified) {
                                Text(
                                    text = "· ${stringResource(R.string.grain_editor_hint_reset)}",
                                    color = SpektraBrand.onCanvas.copy(alpha = 0.45f),
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
            }

            // --- Tactile Curved Arc Precision Tick Dial ---
            var dragAccumulator by remember(activeParam) { mutableFloatStateOf(value) }
            var lastHapticStep by remember(activeParam) {
                mutableIntStateOf(GrainDialModel.stepIndex(activeParam, value))
            }

            val wellHeight = if (compact) 40.dp else 62.dp
            val wellShape = RoundedCornerShape(if (compact) 14.dp else 20.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(wellHeight)
                    .padding(horizontal = 10.dp)
                    .clip(wellShape)
                    .background(SpektraBrand.scrim.copy(alpha = 0.14f))
                    .border(0.6.dp, SpektraBrand.onCanvas.copy(alpha = 0.14f), wellShape)
                    .pointerInput(activeParam) {
                        detectTapGestures(
                            onDoubleTap = {
                                GrainHaptics.dialZeroDetent(ctx)
                                dragAccumulator = latestParam.defaultZero
                                lastHapticStep = GrainDialModel.stepIndex(latestParam, latestParam.defaultZero)
                                latestOnReset(latestParam)
                            },
                        )
                    }
                    .pointerInput(activeParam, density) {
                        val pxPerStep = with(density) { latestParam.dpPerStep.dp.toPx() }.coerceAtLeast(4f)
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragAccumulator = latestValue
                                lastHapticStep = GrainDialModel.stepIndex(latestParam, latestValue)
                                latestOnInteracting(true)
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val deltaSteps = -dragAmount / pxPerStep
                                val nextRaw = (dragAccumulator + deltaSteps * latestParam.step)
                                    .coerceIn(latestParam.minValue, latestParam.maxValue)
                                dragAccumulator = nextRaw
                                val snapped = GrainDialModel.snapValue(latestParam, nextRaw)
                                val newStep = GrainDialModel.stepIndex(latestParam, snapped)
                                if (newStep != lastHapticStep) {
                                    val crossedZero = (lastHapticStep < 0 && newStep >= 0) ||
                                        (lastHapticStep > 0 && newStep <= 0) ||
                                        newStep == 0
                                    lastHapticStep = newStep
                                    if (crossedZero) {
                                        GrainHaptics.dialZeroDetent(ctx)
                                    } else {
                                        GrainHaptics.dialTick(ctx)
                                    }
                                }
                                latestOnValueChange(latestParam, snapped)
                            },
                            onDragEnd = { latestOnInteracting(false) },
                            onDragCancel = { latestOnInteracting(false) },
                        )
                    },
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(wellHeight)) {
                    val w = size.width
                    val h = size.height
                    val centerX = w / 2f
                    val stepPx = with(density) { activeParam.dpPerStep.dp.toPx() * 1.65f }.coerceAtLeast(8.dp.toPx())
                    val currentSteps = value / activeParam.step
                    val minSteps = (activeParam.minValue / activeParam.step).roundToInt()
                    val maxSteps = (activeParam.maxValue / activeParam.step).roundToInt()

                    // Optional subtle WB / Tint chromatic reference hairline along bottom of dial.
                    val gradientStops = when (activeParam) {
                        GrainDialParam.WB_TEMP -> SpektraBrand.warmthStops
                        GrainDialParam.WB_TINT -> SpektraBrand.tintStops
                        else -> null
                    }
                    if (gradientStops != null) {
                        drawRoundRect(
                            brush = Brush.horizontalGradient(
                                colors = gradientStops.map { it.copy(alpha = 0.62f) },
                                startX = w * 0.12f,
                                endX = w * 0.88f,
                            ),
                            topLeft = Offset(w * 0.12f, h - (if (compact) 3.dp else 5.dp).toPx()),
                            size = Size(w * 0.76f, 2.dp.toPx()),
                            cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx()),
                        )
                    }

                    // Visible step window around the center needle.
                    val halfSpanSteps = ceil((w / 2f) / stepPx).toInt() + 1
                    val firstVisible = maxOf(minSteps, floor(currentSteps).toInt() - halfSpanSteps)
                    val lastVisible = minOf(maxSteps, ceil(currentSteps).toInt() + halfSpanSteps)
                    val arcDropPx = (if (compact) 6.dp else 11.dp).toPx()
                    val baseTopY = (if (compact) 11.dp else 17.dp).toPx()
                    val zeroTickHeight = (if (compact) 15.dp else 22.dp).toPx()

                    for (s in firstVisible..lastVisible) {
                        val dx = (s - currentSteps) * stepPx
                        val x = centerX + dx
                        if (x < 4f || x > w - 4f) continue
                        val normDist = (abs(dx) / (w / 2f)).coerceIn(0f, 1f)
                        val arcOffsetY = normDist * normDist * arcDropPx
                        val edgeAlpha = (1f - normDist * normDist * 0.85f).coerceIn(0.08f, 1f)

                        val isZero = s == 0
                        val isMajor = s % activeParam.majorTickEverySteps == 0
                        val tickHeight = when {
                            isZero -> zeroTickHeight
                            isMajor -> (if (compact) 12.dp else 18.dp).toPx()
                            else -> (if (compact) 8.dp else 11.dp).toPx()
                        }
                        val tickStroke = when {
                            isZero -> 2.dp.toPx()
                            isMajor -> 1.4.dp.toPx()
                            else -> 1.dp.toPx()
                        }
                        val tickColor = when {
                            isZero -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.95f * edgeAlpha)
                            isMajor -> SpektraBrand.onCanvas.copy(alpha = 0.82f * edgeAlpha)
                            else -> SpektraBrand.onCanvas.copy(alpha = 0.42f * edgeAlpha)
                        }

                        val yTop = baseTopY + arcOffsetY + (zeroTickHeight - tickHeight) * 0.45f
                        val yBottom = yTop + tickHeight
                        drawLine(
                            color = tickColor,
                            start = Offset(x, yTop),
                            end = Offset(x, yBottom),
                            strokeWidth = tickStroke,
                            cap = StrokeCap.Round,
                        )

                        // Tiny amber zero-detent dot right above the 0 tick.
                        if (isZero) {
                            drawCircle(
                                color = SpektraBrand.cameraAccentAmber.copy(alpha = edgeAlpha),
                                radius = (if (compact) 2.dp else 2.4.dp).toPx(),
                                center = Offset(x, yTop - (if (compact) 4.5.dp else 6.dp).toPx()),
                            )
                        }
                    }

                    // Fixed center amber index needle (stays stationary as ticks glide past).
                    val needleTop = (if (compact) 4.dp else 7.dp).toPx()
                    val needleBottom = (if (compact) 30.dp else 43.dp).toPx()
                    drawLine(
                        color = SpektraBrand.cameraAccentAmber,
                        start = Offset(centerX, needleTop),
                        end = Offset(centerX, needleBottom),
                        strokeWidth = 2.4.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawCircle(
                        color = SpektraBrand.cameraAccentAmber,
                        radius = (if (compact) 2.4.dp else 3.dp).toPx(),
                        center = Offset(centerX, needleTop),
                    )
                }
            }
        }
    }

    ProvideGrainHudDensity {
        if (hazeState != null) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = RoundedCornerShape(GrainGlassConfig.panelRadius),
                backdropColor = SpektraBrand.canvasNearBlack,
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
            ) {
                dialContent()
            }
        } else {
            Box(
                modifier = modifier
                    .fillMaxWidth()
                    .background(SpektraBrand.lightboxBackground),
            ) {
                dialContent()
            }
        }
    }
}
