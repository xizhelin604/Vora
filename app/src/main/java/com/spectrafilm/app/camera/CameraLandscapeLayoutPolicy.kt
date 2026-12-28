/*
 * Vora (Spektrafilm for Android) — Adaptive landscape 3-column darkroom layout policy. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure geometry & tier computation driven strictly by actual available BoxWithConstraints
 * dimensions (`maxWidth > maxHeight`), supporting landscape phones, split-screen windows,
 * and unfolded foldables without adding any AndroidManifest orientation/aspect locks.
 */
package com.spectrafilm.app.camera

import kotlin.math.min

internal data class CameraLandscapeLayoutSpec(
    val leftRailWidthDp: Float,
    val rightAuxWidthDp: Float,
    val rightPrimaryWidthDp: Float,
    val railGapDp: Float,
    val outerHorizontalPaddingDp: Float,
    val outerVerticalPaddingDp: Float,
    val shutterButtonSizeDp: Float,
    val compactRail: Boolean,
    val centerAvailableWidthDp: Float,
    val centerAvailableHeightDp: Float,
    val viewfinderWidthDp: Float,
    val viewfinderHeightDp: Float,
) {
    val rightRailTotalWidthDp: Float
        get() = rightAuxWidthDp + railGapDp + rightPrimaryWidthDp
}

internal data class CameraLiveRecipeLandscapeSpec(
    val panelWidthDp: Float,
    val shutterRailWidthDp: Float,
    val shutterButtonSizeDp: Float,
    val railGapDp: Float,
    val outerPaddingDp: Float,
    val compactPanel: Boolean,
    val viewfinderAreaWidthDp: Float,
    val viewfinderWidthDp: Float,
    val viewfinderHeightDp: Float,
)

internal object CameraLandscapeLayoutPolicy {
    /** Native landscape sensor viewfinder aspect ratio (4:3, preview viewport only). */
    const val LANDSCAPE_VIEWFINDER_ASPECT: Float = 4f / 3f

    /**
     * Switches to the 3-column landscape darkroom layout strictly when actual available container
     * width exceeds height (`maxWidth > maxHeight`). Portrait (`maxHeight >= maxWidth`) stays on
     * the untouched vertical layout path.
     */
    fun isLandscape(maxWidthDp: Float, maxHeightDp: Float): Boolean =
        maxWidthDp > maxHeightDp && maxWidthDp > 0f && maxHeightDp > 0f

    /**
     * Computes height-first 3-column darkroom metrics so the center 4:3 viewfinder fills available
     * vertical height while Left Rail (back / RAW|aspect / tools) and Right Rail (inner aux +
     * outer primary shutter column) stay ergonomic, non-overlapping, and strictly within bounds.
     */
    fun compute(
        maxWidthDp: Float,
        maxHeightDp: Float,
        viewfinderAspect: Float = LANDSCAPE_VIEWFINDER_ASPECT,
    ): CameraLandscapeLayoutSpec {
        val safeW = maxWidthDp.coerceAtLeast(320f)
        val safeH = maxHeightDp.coerceAtLeast(240f)
        val compact = safeW < 640f || safeH < 350f

        val outerH = if (compact) 6f else 10f
        val outerV = if (safeH < 360f) 6f else 10f
        val railGap = if (compact) 6f else 8f

        val leftRailW = when {
            safeW < 560f -> 56f
            compact -> 60f
            else -> 66f
        }
        val rightAuxW = when {
            safeW < 560f -> 50f
            compact -> 54f
            else -> 58f
        }
        val rightPrimaryW = when {
            safeW < 560f -> 66f
            compact -> 72f
            else -> 78f
        }
        val shutterSize = when {
            safeW < 560f || safeH < 340f -> 62f
            compact -> 66f
            else -> 74f
        }

        val rightRailTotal = rightAuxW + railGap + rightPrimaryW
        val centerAvailW = (safeW - outerH * 2f - leftRailW - rightRailTotal - railGap * 2f)
            .coerceAtLeast(120f)
        val centerAvailH = (safeH - outerV * 2f).coerceAtLeast(120f)

        // Height-first 4:3 viewfinder sizing: maximize vertical height first, clamp by center width.
        val idealWidthForFullHeight = centerAvailH * viewfinderAspect
        val vfW = min(centerAvailW, idealWidthForFullHeight).coerceAtLeast(120f)
        val vfH = (vfW / viewfinderAspect).coerceAtMost(centerAvailH).coerceAtLeast(90f)

        return CameraLandscapeLayoutSpec(
            leftRailWidthDp = leftRailW,
            rightAuxWidthDp = rightAuxW,
            rightPrimaryWidthDp = rightPrimaryW,
            railGapDp = railGap,
            outerHorizontalPaddingDp = outerH,
            outerVerticalPaddingDp = outerV,
            shutterButtonSizeDp = shutterSize,
            compactRail = compact,
            centerAvailableWidthDp = centerAvailW,
            centerAvailableHeightDp = centerAvailH,
            viewfinderWidthDp = vfW,
            viewfinderHeightDp = vfH,
        )
    }

    /**
     * Computes the landscape Live Recipe Editor (`氛围盘` / `微调`) fallback geometry:
     *   [ Left: Unobstructed Live Viewfinder ] [ Mid-Right: Smoked-Glass Recipe Drawer ] [ Far-Right: Reachable Shutter ]
     * Guarantees the core viewfinder stays wide and unobstructed while keeping the shutter
     * reachable at all times.
     */
    fun computeLiveRecipe(
        maxWidthDp: Float,
        maxHeightDp: Float,
        viewfinderAspect: Float = LANDSCAPE_VIEWFINDER_ASPECT,
    ): CameraLiveRecipeLandscapeSpec {
        val safeW = maxWidthDp.coerceAtLeast(360f)
        val safeH = maxHeightDp.coerceAtLeast(240f)
        val compact = safeH < 380f || safeW < 680f

        val outerPad = if (compact) 6f else 10f
        val railGap = if (compact) 6f else 8f
        val shutterRailW = if (safeW < 620f) 64f else 76f
        val shutterSize = if (safeW < 620f || safeH < 340f) 58f else 70f

        val maxPanelForViewport = (safeW - outerPad * 2f - shutterRailW - railGap * 2f) * 0.48f
        val desiredPanelW = (safeW * 0.36f).coerceIn(248f, 320f)
        val panelW = min(desiredPanelW, maxPanelForViewport).coerceAtLeast(220f)

        val vfAreaW = (safeW - outerPad * 2f - panelW - shutterRailW - railGap * 2f)
            .coerceAtLeast(140f)
        val vfAreaH = (safeH - outerPad * 2f).coerceAtLeast(120f)

        val vfW = min(vfAreaW, vfAreaH * viewfinderAspect).coerceAtLeast(120f)
        val vfH = (vfW / viewfinderAspect).coerceAtMost(vfAreaH).coerceAtLeast(90f)

        return CameraLiveRecipeLandscapeSpec(
            panelWidthDp = panelW,
            shutterRailWidthDp = shutterRailW,
            shutterButtonSizeDp = shutterSize,
            railGapDp = railGap,
            outerPaddingDp = outerPad,
            compactPanel = compact,
            viewfinderAreaWidthDp = vfAreaW,
            viewfinderWidthDp = vfW,
            viewfinderHeightDp = vfH,
        )
    }
}
