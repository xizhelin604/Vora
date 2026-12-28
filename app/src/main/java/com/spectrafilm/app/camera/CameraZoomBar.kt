/*
 * Spektrafilm for Android — Liquid Glass horizontal continuous zoom ruler. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Compact in-place Darkroom Liquid Glass zoom bar supporting:
 *  - Minimalist live 35mm-equivalent focal readout snugly above the ruler (e.g. 35mm)
 *  - Unified logarithmic coordinate system binding numeric focal labels & tick marks together
 *    so every landmark (15 / 23 / 28 / 35 / 50 / 85 / 100 / 135...) aligns 1:1 with the center
 *    amber needle as it scrolls
 *  - Tactile PRIMITIVE_LOW_TICK micro-haptics when crossing optical / classic documentary landmarks
 *  - Tap-to-jump on any visible landmark and 1:1 continuous finger scrubbing
 */
package com.spectrafilm.app.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.SpektraBrand
import dev.chrisbanes.haze.HazeState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Single source of truth for zoom ruler geometry, tick/label placement, 1:1 finger scrub mapping,
 * and tap-to-landmark hit testing. Because ticks and numeric labels share [focalToX], any focal
 * length equal to `currentEquiv35mm` is guaranteed to sit at exact `viewportWidthPx * 0.5f`.
 */
internal object ZoomRulerCoordinateSystem {
    /**
     * Full logarithmic track span in pixels. Sized so tightly spaced focal pairs (e.g. 23/28mm and
     * 85/100mm across 15..400mm) maintain comfortable visual clearance without colliding.
     */
    fun scaleSpanPx(viewportWidthPx: Float, density: Float): Float {
        return maxOf(viewportWidthPx * 1.55f, 520f * density)
    }

    /**
     * Returns the X coordinate of [focalMm] on a ruler centered at [currentEquiv35mm].
     * When `focalMm == currentEquiv35mm`, this returns `viewportWidthPx * 0.5f` identically.
     */
    fun focalToX(
        plan: ZoomPlan,
        focalMm: Float,
        currentEquiv35mm: Float,
        viewportWidthPx: Float,
        scaleSpanPx: Float,
    ): Float {
        val centerX = viewportWidthPx * 0.5f
        val p = plan.focalToProgress(focalMm)
        val curP = plan.focalToProgress(currentEquiv35mm)
        return centerX + (p - curP) * scaleSpanPx
    }

    /**
     * Converts a horizontal drag delta (positive = drag right = wider focal length) into the next
     * equivalent focal length using the exact same [scaleSpanPx] as rendering for 1:1 tracking.
     */
    fun applyDragDelta(
        plan: ZoomPlan,
        currentEquiv35mm: Float,
        dragDeltaPx: Float,
        scaleSpanPx: Float,
    ): Float {
        val safeSpan = scaleSpanPx.coerceAtLeast(120f)
        val curP = plan.focalToProgress(currentEquiv35mm)
        val nextP = (curP - dragDeltaPx / safeSpan).coerceIn(0f, 1f)
        return plan.progressToFocal(nextP)
    }

    /**
     * Finds the closest visible [ZoomLandmark] within [hitRadiusPx] of a tap at [tapX].
     */
    fun findLandmarkAtX(
        plan: ZoomPlan,
        tapX: Float,
        currentEquiv35mm: Float,
        viewportWidthPx: Float,
        scaleSpanPx: Float,
        hitRadiusPx: Float,
    ): ZoomLandmark? {
        var best: ZoomLandmark? = null
        var bestDist = Float.MAX_VALUE
        for (lm in plan.landmarks) {
            val x = focalToX(plan, lm.equiv35mmMm, currentEquiv35mm, viewportWidthPx, scaleSpanPx)
            if (x < 0f || x > viewportWidthPx) continue
            val dist = abs(x - tapX)
            if (dist <= hitRadiusPx && dist < bestDist) {
                best = lm
                bestDist = dist
            }
        }
        return best
    }
}

internal data class ZoomDetentResult(
    /** Continuous raw finger position on `[0f, 1f]` — never overwritten by snapping or hardware clamps. */
    val rawProgress: Float,
    /** Output progress after applying the narrow mechanical detent & smooth release ramp. */
    val snappedProgress: Float,
    /** Output 35mm-equivalent focal length driven by [snappedProgress]. */
    val snappedFocalMm: Float,
    /** Active landmark if [rawProgress] currently sits inside its narrow detent window, else null. */
    val snappedLandmark: ZoomLandmark?,
) {
    val isSnapped: Boolean get() = snappedLandmark != null
}

/**
 * Pure dual-track mechanical detent mapper:
 *  - Track 1 (`rawProgress`): driven 100% by raw cumulative finger pixel movement.
 *  - Track 2 (`snappedFocalMm`): computed purely from `rawProgress` with a crisp narrow detent
 *    window (±9dp on physical optical lenses, ±4.5dp on classic documentary focals) followed by a
 *    short continuous release ramp so a single light swipe (>10-12dp) always breaks free cleanly
 *    without swallowing displacement or snapping back.
 */
internal object ZoomRulerDetentMapper {
    /** Half-width of magnetic detent window for physical optical lenses (15 / 23 / 100mm). */
    const val OPTICAL_DETENT_HALF_DP = 9.0f
    /** Half-width of lighter mechanical detent window for classic documentary focals (28 / 35 / 50 / 85mm). */
    const val CLASSIC_DETENT_HALF_DP = 4.5f
    /** Smooth release ramp outside the detent window so un-snapping never jumps abruptly. */
    const val RELEASE_RAMP_DP = 5.0f

    fun evaluate(
        plan: ZoomPlan,
        rawProgress: Float,
        scaleSpanPx: Float,
        density: Float,
    ): ZoomDetentResult {
        val clampedRaw = rawProgress.coerceIn(0f, 1f)
        val safeSpan = scaleSpanPx.coerceAtLeast(120f)
        if (plan.landmarks.isEmpty() || !plan.supportsContinuousZoom) {
            return ZoomDetentResult(
                rawProgress = clampedRaw,
                snappedProgress = clampedRaw,
                snappedFocalMm = plan.progressToFocal(clampedRaw),
                snappedLandmark = null,
            )
        }

        val sorted = plan.landmarks
        var nearestIdx = -1
        var nearestDistPx = Float.MAX_VALUE
        var nearestLmProgress = 0f
        for (i in sorted.indices) {
            val lmP = plan.focalToProgress(sorted[i].equiv35mmMm)
            val distPx = abs(clampedRaw - lmP) * safeSpan
            if (distPx < nearestDistPx) {
                nearestDistPx = distPx
                nearestIdx = i
                nearestLmProgress = lmP
            }
        }
        if (nearestIdx < 0) {
            return ZoomDetentResult(
                rawProgress = clampedRaw,
                snappedProgress = clampedRaw,
                snappedFocalMm = plan.progressToFocal(clampedRaw),
                snappedLandmark = null,
            )
        }

        val lm = sorted[nearestIdx]
        val baseHalfPx = (if (lm.isPhysicalOptical) OPTICAL_DETENT_HALF_DP else CLASSIC_DETENT_HALF_DP) * density
        val baseRampPx = RELEASE_RAMP_DP * density

        // Clamp detent + ramp to stay well within the gap to neighboring landmarks so adjacent
        // detents never overlap or fight each other.
        val prevGapPx = if (nearestIdx > 0) {
            abs(nearestLmProgress - plan.focalToProgress(sorted[nearestIdx - 1].equiv35mmMm)) * safeSpan
        } else {
            Float.MAX_VALUE
        }
        val nextGapPx = if (nearestIdx < sorted.lastIndex) {
            abs(plan.focalToProgress(sorted[nearestIdx + 1].equiv35mmMm) - nearestLmProgress) * safeSpan
        } else {
            Float.MAX_VALUE
        }
        val minNeighborGapPx = minOf(prevGapPx, nextGapPx)
        val halfWindowPx = minOf(baseHalfPx, minNeighborGapPx * 0.30f)
        val rampPx = minOf(baseRampPx, minNeighborGapPx * 0.16f)

        val deltaPx = (clampedRaw - nearestLmProgress) * safeSpan
        val absDeltaPx = abs(deltaPx)

        // Inside the narrow detent window: lock cleanly onto the landmark center.
        if (absDeltaPx <= halfWindowPx) {
            return ZoomDetentResult(
                rawProgress = clampedRaw,
                snappedProgress = nearestLmProgress,
                snappedFocalMm = lm.equiv35mmMm,
                snappedLandmark = lm,
            )
        }

        // Just outside the detent window: smoothly ramp from landmark center back to rawProgress
        // over [halfWindowPx, halfWindowPx + rampPx] with zero jump and zero sticking.
        val totalZonePx = halfWindowPx + rampPx
        if (rampPx > 0.5f && absDeltaPx < totalZonePx) {
            val t = ((absDeltaPx - halfWindowPx) / rampPx).coerceIn(0f, 1f)
            val sign = if (deltaPx >= 0f) 1f else -1f
            val outputProgress = (nearestLmProgress + sign * (t * totalZonePx) / safeSpan).coerceIn(0f, 1f)
            return ZoomDetentResult(
                rawProgress = clampedRaw,
                snappedProgress = outputProgress,
                snappedFocalMm = plan.progressToFocal(outputProgress),
                snappedLandmark = null,
            )
        }

        return ZoomDetentResult(
            rawProgress = clampedRaw,
            snappedProgress = clampedRaw,
            snappedFocalMm = plan.progressToFocal(clampedRaw),
            snappedLandmark = null,
        )
    }
}

@Composable
internal fun CameraLiquidGlassZoomBar(
    hazeState: HazeState,
    plan: ZoomPlan,
    currentEquiv35mm: Float,
    onFocalScrub: (Float) -> Unit,
    onSelectLandmark: (ZoomLandmark) -> Unit,
    onInteractionStateChange: (Boolean) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val textMeasurer = rememberTextMeasurer()
    val planRef by rememberUpdatedState(plan)
    val currentFocalRef by rememberUpdatedState(currentEquiv35mm)
    val onFocalScrubRef by rememberUpdatedState(onFocalScrub)
    val onSelectLandmarkRef by rememberUpdatedState(onSelectLandmark)
    val onInteractionRef by rememberUpdatedState(onInteractionStateChange)
    val onScrubFinishedRef by rememberUpdatedState(onScrubFinished)

    val displayMm = currentEquiv35mm.roundToInt().coerceAtLeast(1)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag(GrainLayoutTestTags.CAMERA_ZOOM_BAR),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        // Minimalist live equivalent focal readout snugly centered above the ruler
        Text(
            text = "${displayMm}mm",
            color = SpektraBrand.cameraAccentAmber,
            style = TextStyle(
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
                shadow = Shadow(
                    color = SpektraBrand.scrim.copy(alpha = 0.78f),
                    offset = Offset(0f, 1.5f),
                    blurRadius = 6f,
                ),
            ),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(bottom = 1.dp),
        )

        // Compact single-row Liquid Glass continuous zoom ruler (in-place bottom bar footprint)
        GrainGlassSurface(
            hazeState = hazeState,
            shape = CircleShape,
            backdropColor = SpektraBrand.cameraBackground,
            clear = true,
            accentRim = false,
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    val tapHitRadiusPx = 22.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val downX = down.position.x
                        var lastX = downX
                        var dragged = false
                        // Track 1: raw continuous finger position initialized once at touch-down.
                        // Never overwritten by detents, hardware clamps, or cross-lens switches.
                        val initialPlan = planRef
                        val initialW = size.width.toFloat().coerceAtLeast(1f)
                        val initialSpanPx = ZoomRulerCoordinateSystem.scaleSpanPx(initialW, density)
                        var rawProgress = initialPlan.focalToProgress(currentFocalRef)
                        var activeDetent = ZoomRulerDetentMapper.evaluate(
                            plan = initialPlan,
                            rawProgress = rawProgress,
                            scaleSpanPx = initialSpanPx,
                            density = density,
                        )
                        var lastSnappedLandmark: ZoomLandmark? = activeDetent.snappedLandmark
                        onInteractionRef(true)
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    val activePlan = planRef
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(w, density)
                                    if (!dragged) {
                                        val hit = ZoomRulerCoordinateSystem.findLandmarkAtX(
                                            plan = activePlan,
                                            tapX = downX,
                                            currentEquiv35mm = currentFocalRef,
                                            viewportWidthPx = w,
                                            scaleSpanPx = spanPx,
                                            hitRadiusPx = tapHitRadiusPx,
                                        )
                                        if (hit != null) {
                                            GrainHaptics.zoomTick(context)
                                            onSelectLandmarkRef(hit)
                                        }
                                    } else {
                                        // Release settle: if rawProgress sits inside a detent window,
                                        // ensure final focal aligns cleanly to that landmark center.
                                        val finalDetent = ZoomRulerDetentMapper.evaluate(
                                            plan = activePlan,
                                            rawProgress = rawProgress,
                                            scaleSpanPx = spanPx,
                                            density = density,
                                        )
                                        onFocalScrubRef(finalDetent.snappedFocalMm)
                                    }
                                    break
                                }
                                val curX = change.position.x
                                if (!dragged && abs(curX - downX) >= touchSlop) {
                                    dragged = true
                                }
                                val dx = curX - lastX
                                lastX = curX
                                if (dragged && abs(dx) > 0.05f) {
                                    change.consume()
                                    val activePlan = planRef
                                    val w = size.width.toFloat().coerceAtLeast(1f)
                                    val spanPx = ZoomRulerCoordinateSystem.scaleSpanPx(w, density)
                                    rawProgress = (rawProgress - dx / spanPx.coerceAtLeast(120f)).coerceIn(0f, 1f)
                                    activeDetent = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = rawProgress,
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    )
                                    val nextSnappedLm = activeDetent.snappedLandmark
                                    if (nextSnappedLm != null && nextSnappedLm != lastSnappedLandmark) {
                                        GrainHaptics.zoomTick(context)
                                    }
                                    lastSnappedLandmark = nextSnappedLm
                                    onFocalScrubRef(activeDetent.snappedFocalMm)
                                }
                            }
                        } finally {
                            onInteractionRef(false)
                            onScrubFinishedRef()
                        }
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    if (w <= 4f || h <= 4f) return@Canvas

                    val centerX = w * 0.5f
                    val scaleSpanPx = ZoomRulerCoordinateSystem.scaleSpanPx(w, density)
                    val curProgress = plan.focalToProgress(currentEquiv35mm)
                    val edgeMarginPx = 6.dp.toPx()
                    val edgeFadeWidthPx = (w * 0.18f).coerceAtLeast(24.dp.toPx())
                    val baselineY = h - 5.dp.toPx()
                    val labelTopY = 3.5.dp.toPx()
                    val tickZoneTopY = 20.dp.toPx()
                    val landmarkExclusionPx = 3.5.dp.toPx()

                    // Precompute landmark screen positions in the unified coordinate space
                    val landmarkPositions = plan.landmarks.map { lm ->
                        lm to ZoomRulerCoordinateSystem.focalToX(
                            plan = plan,
                            focalMm = lm.equiv35mmMm,
                            currentEquiv35mm = currentEquiv35mm,
                            viewportWidthPx = w,
                            scaleSpanPx = scaleSpanPx,
                        )
                    }

                    // Subtle horizontal baseline with smooth edge fade
                    drawLine(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                SpektraBrand.onCanvas.copy(alpha = 0.16f),
                                SpektraBrand.onCanvas.copy(alpha = 0.16f),
                                Color.Transparent,
                            ),
                            startX = edgeMarginPx,
                            endX = w - edgeMarginPx,
                        ),
                        start = Offset(edgeMarginPx, baselineY),
                        end = Offset(w - edgeMarginPx, baselineY),
                        strokeWidth = 0.75.dp.toPx(),
                    )

                    // Minor logarithmic graduation ticks bound to the exact same coordinate system
                    val totalMinorTicks = 60
                    for (i in 0..totalMinorTicks) {
                        val p = i.toFloat() / totalMinorTicks.toFloat()
                        val x = centerX + (p - curProgress) * scaleSpanPx
                        if (x < edgeMarginPx || x > w - edgeMarginPx) continue
                        // Skip minor ticks sitting right on top of a landmark tick for crisp optics
                        val collidesLandmark = landmarkPositions.any { (_, lx) ->
                            abs(lx - x) < landmarkExclusionPx
                        }
                        if (collidesLandmark) continue
                        val edgeAlpha = (minOf(x, w - x) / edgeFadeWidthPx).coerceIn(0f, 1f)
                        val isMajor = i % 5 == 0
                        val tickH = (if (isMajor) 9.5.dp else 5.5.dp).toPx()
                        drawLine(
                            color = SpektraBrand.onCanvas.copy(
                                alpha = (if (isMajor) 0.40f else 0.22f) * edgeAlpha,
                            ),
                            start = Offset(x, baselineY - tickH),
                            end = Offset(x, baselineY),
                            strokeWidth = (if (isMajor) 1.15.dp else 0.85.dp).toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    // Landmark ticks + synchronized numeric focal labels sharing the exact X coordinate
                    // Prioritize physical optical lenses first during label collision protection.
                    val drawnLabelCenters = mutableListOf<Pair<Float, Float>>() // (centerX, halfWidth)
                    val minLabelClearancePx = 4.dp.toPx()
                    val orderedForLabels = landmarkPositions.sortedByDescending { (lm, _) ->
                        if (lm.isPhysicalOptical) 1 else 0
                    }

                    for ((lm, x) in landmarkPositions) {
                        if (x < edgeMarginPx || x > w - edgeMarginPx) continue
                        val edgeAlpha = (minOf(x, w - x) / edgeFadeWidthPx).coerceIn(0f, 1f)
                        val isCentered = abs(x - centerX) <= 5.dp.toPx() ||
                            abs(lm.equiv35mmMm - currentEquiv35mm) / lm.equiv35mmMm.coerceAtLeast(1f) < 0.025f
                        val tickH = (if (lm.isPhysicalOptical) 15.dp else 11.5.dp).toPx()
                        val tickColor = when {
                            isCentered -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.96f * edgeAlpha)
                            lm.isPhysicalOptical -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.78f * edgeAlpha)
                            else -> SpektraBrand.onCanvas.copy(alpha = 0.68f * edgeAlpha)
                        }
                        drawLine(
                            color = tickColor,
                            start = Offset(x, baselineY - tickH),
                            end = Offset(x, baselineY),
                            strokeWidth = (if (lm.isPhysicalOptical) 1.8.dp else 1.3.dp).toPx(),
                            cap = StrokeCap.Round,
                        )
                        if (lm.isPhysicalOptical && !isCentered) {
                            drawCircle(
                                color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.90f * edgeAlpha),
                                radius = 1.6.dp.toPx(),
                                center = Offset(x, baselineY - tickH - 3.dp.toPx()),
                            )
                        }
                    }

                    for ((lm, x) in orderedForLabels) {
                        if (x < edgeMarginPx || x > w - edgeMarginPx) continue
                        val edgeAlpha = (minOf(x, w - x) / edgeFadeWidthPx).coerceIn(0f, 1f)
                        if (edgeAlpha <= 0.04f) continue
                        val isCentered = abs(x - centerX) <= 5.dp.toPx() ||
                            abs(lm.equiv35mmMm - currentEquiv35mm) / lm.equiv35mmMm.coerceAtLeast(1f) < 0.025f
                        val labelText = lm.equiv35mmMm.roundToInt().toString()
                        val style = TextStyle(
                            color = when {
                                isCentered -> SpektraBrand.cameraAccentAmber.copy(alpha = edgeAlpha)
                                lm.isPhysicalOptical -> SpektraBrand.onCanvas.copy(alpha = 0.92f * edgeAlpha)
                                else -> SpektraBrand.onCanvas.copy(alpha = 0.56f * edgeAlpha)
                            },
                            fontSize = if (lm.isPhysicalOptical || isCentered) 10.5.sp else 9.5.sp,
                            fontWeight = if (isCentered || lm.isPhysicalOptical) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Medium
                            },
                            fontFeatureSettings = "tnum",
                        )
                        val measured = textMeasurer.measure(text = labelText, style = style)
                        val halfW = measured.size.width * 0.5f
                        val collides = drawnLabelCenters.any { (otherX, otherHalfW) ->
                            abs(otherX - x) < (otherHalfW + halfW + minLabelClearancePx)
                        }
                        if (collides) continue
                        drawnLabelCenters.add(x to halfW)

                        val textLeft = x - halfW
                        val textTop = (labelTopY + (13.dp.toPx() - measured.size.height) * 0.5f)
                            .coerceAtLeast(1.dp.toPx())
                        drawText(
                            textLayoutResult = measured,
                            topLeft = Offset(textLeft, textTop),
                        )
                    }

                    // Fixed centered amber indicator needle strictly below the label band so it
                    // points directly to the centered numeric label and aligned tick mark.
                    val needleTopY = tickZoneTopY - 1.dp.toPx()
                    val triHalfW = 2.6.dp.toPx()
                    val triHeight = 3.2.dp.toPx()
                    val pointerPath = Path().apply {
                        moveTo(centerX, needleTopY + triHeight)
                        lineTo(centerX - triHalfW, needleTopY)
                        lineTo(centerX + triHalfW, needleTopY)
                        close()
                    }
                    drawPath(
                        path = pointerPath,
                        color = SpektraBrand.cameraAccentAmber,
                    )
                    drawLine(
                        color = SpektraBrand.cameraAccentAmber,
                        start = Offset(centerX, needleTopY + triHeight * 0.6f),
                        end = Offset(centerX, baselineY + 1.5.dp.toPx()),
                        strokeWidth = 2.0.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }
        }
    }
}
