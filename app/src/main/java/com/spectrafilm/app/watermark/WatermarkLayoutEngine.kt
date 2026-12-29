/*
 * Spektrafilm for Android — single-source watermark layout engine. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure function `layout(photoWidth, photoHeight, config, metadata, analysis, measurer)` shared by
 * BOTH live previews and full-resolution exports. Implements all 5 categories / 9 templates:
 *  - A1 Split / A2 Center / A3 Top Wordmark (Classic Paper)
 *  - B1 Palette Dots / B2 Palette Bar (Accent Frame)
 *  - C1 Signature Center with dynamic 1..4 parameter columns (Master Mark)
 *  - D1 Medium Format matte black with left double V-notches & optional 6x6 / 6x7 crop
 *  - E1 Bottom-Left / E2 Bottom-Center frameless adaptive overlay
 *
 * Enforces:
 *  - Empty-slot collapse (A3 top margin -> 0.022S, C1 bottom bar -> 0.110S, D1 clean spacing)
 *  - Overflow degradation (scale to 0.82x floor, then drop Location > Lens > Time > Camera,
 *    never dropping Film Name or Parameter Group, reporting every omitted field to UI chips)
 *  - CJK fallback (system font, letterSpacing=0, size*0.96, no uppercase, no tofu)
 *  - Optical cap-height centering & letterSpacing alignment compensation
 */
package com.spectrafilm.app.watermark

import com.spectrafilm.app.BorderLayout
import com.spectrafilm.app.BorderRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class WatermarkTextAlign { LEFT, CENTER, RIGHT }

/** Text measurement abstraction: real Android Paint metrics at runtime, deterministic stub on plain JVM. */
interface WatermarkTextMeasurer {
    fun measureWidth(
        text: String,
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        letterSpacingEm: Float,
        tabularNums: Boolean,
        cjkFallback: Boolean,
    ): Float

    /** Measured cap height in px (e.g. from Paint.getTextBounds("H") or FontMetrics fallback). */
    fun measureCapHeight(
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        cjkFallback: Boolean,
    ): Float
}

/** Deterministic JVM-only text measurer for fast plain-JVM unit tests. */
object JvmEstimateTextMeasurer : WatermarkTextMeasurer {
    override fun measureWidth(
        text: String,
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        letterSpacingEm: Float,
        tabularNums: Boolean,
        cjkFallback: Boolean,
    ): Float {
        if (text.isEmpty()) return 0f
        val baseAdvance = when {
            cjkFallback -> 0.56f
            fontRole == WatermarkFontRole.IBM_PLEX_MONO_REGULAR ||
                fontRole == WatermarkFontRole.IBM_PLEX_MONO_SEMIBOLD -> 0.60f
            fontRole == WatermarkFontRole.CAVEAT_MEDIUM -> 0.48f
            fontRole == WatermarkFontRole.SOURCE_SERIF_ITALIC -> 0.54f
            fontRole == WatermarkFontRole.MANROPE_SEMIBOLD -> 0.58f
            else -> 0.55f
        }
        var width = 0f
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val adv = when {
                cp == ' '.code -> 0.30f
                cp in 0x2E80..0x9FFF || cp in 0xAC00..0xD7AF || cp in 0xFF00..0xFFEF -> 1.00f
                else -> baseAdvance
            }
            width += (adv + letterSpacingEm) * textSizePx
            i += Character.charCount(cp)
        }
        return width
    }

    override fun measureCapHeight(
        fontRole: WatermarkFontRole,
        textSizePx: Float,
        cjkFallback: Boolean,
    ): Float = textSizePx * when {
        cjkFallback -> 0.78f
        fontRole == WatermarkFontRole.CAVEAT_MEDIUM -> 0.64f
        else -> 0.72f
    }
}

data class WatermarkTextRun(
    val text: String,
    /** Anchor X: left edge for LEFT, center X for CENTER, right edge for RIGHT. */
    val anchorX: Float,
    /** Baseline Y computed via optical cap-height centering. */
    val baselineY: Float,
    val fontRole: WatermarkFontRole,
    val textSizePx: Float,
    val letterSpacingEm: Float,
    val colorArgb: Int,
    val align: WatermarkTextAlign,
    val tabularNums: Boolean = false,
    val cjkFallback: Boolean = false,
    /** Optional soft drop shadow (used by Class E overlay). */
    val shadowRadiusPx: Float = 0f,
    val shadowDyPx: Float = 0f,
    val shadowColorArgb: Int = 0,
    /** Measured advance width (including trailing tracking) at [textSizePx]. */
    val measuredWidthPx: Float = 0f,
)

data class WatermarkCircle(
    val cx: Float,
    val cy: Float,
    val radius: Float,
    val colorArgb: Int,
)

data class WatermarkPaletteBar(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val cornerRadius: Float,
    val colors: List<Int>,
)

data class WatermarkLine(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val strokeWidth: Float,
    val colorArgb: Int,
)

data class WatermarkTriangle(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val x3: Float,
    val y3: Float,
    val colorArgb: Int,
)

data class WatermarkScrim(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val topColorArgb: Int,
    val bottomColorArgb: Int,
)

/**
 * Complete pixel-accurate layout produced by [WatermarkLayoutEngine.layout].
 * [sourceCropRect] is in source-photo pixel coordinates (equal to full photo except when D1 6x6/6x7
 * explicit crop is active).
 */
data class WatermarkLayout(
    val templateId: WatermarkTemplateId,
    val outWidth: Int,
    val outHeight: Int,
    val sourceCropRect: BorderRect,
    val photoRect: BorderRect,
    val backgroundArgb: Int,
    val hasFrameBackground: Boolean,
    val photoCornerRadiusPx: Float,
    val scrim: WatermarkScrim? = null,
    val circles: List<WatermarkCircle> = emptyList(),
    val paletteBar: WatermarkPaletteBar? = null,
    val lines: List<WatermarkLine> = emptyList(),
    val notches: List<WatermarkTriangle> = emptyList(),
    val texts: List<WatermarkTextRun> = emptyList(),
    /** Fields enabled with valid data that were omitted due to insufficient horizontal space. */
    val omittedFields: Set<WatermarkField> = emptySet(),
) {
    /** Lightweight [BorderLayout] adapter for Ultra HDR gainmap padding when source is uncropped. */
    fun toGainMapBorderLayoutOrNull(origPhotoW: Int, origPhotoH: Int): BorderLayout? {
        if (sourceCropRect.left != 0 || sourceCropRect.top != 0 ||
            sourceCropRect.width != origPhotoW || sourceCropRect.height != origPhotoH
        ) {
            return null
        }
        return BorderLayout(
            outWidth = outWidth,
            outHeight = outHeight,
            image = photoRect,
            background = backgroundArgb,
            holes = emptyList(),
            holeRadius = 0f,
            holeColor = backgroundArgb,
            texts = emptyList(),
            textColor = backgroundArgb,
        )
    }
}

object WatermarkLayoutEngine {
    const val MIN_OVERFLOW_SCALE = 0.82f
    private const val CJK_SIZE_MULTIPLIER = 0.96f

    /** Priority order for dropping fields when 0.82x scaling is still too wide (lowest priority first). */
    val OMISSION_PRIORITY: List<WatermarkField> = listOf(
        WatermarkField.LOCATION,
        WatermarkField.LENS_MODEL,
        WatermarkField.TIME,
        WatermarkField.CAMERA_MODEL,
        WatermarkField.SIGNATURE,
        WatermarkField.DATE,
    )

    private val NEVER_DROP_FIELDS: Set<WatermarkField> = setOf(
        WatermarkField.FILM_NAME,
        WatermarkField.FOCAL_LENGTH,
        WatermarkField.APERTURE,
        WatermarkField.SHUTTER,
        WatermarkField.ISO,
    )

    /** Computes centered source crop rect for D1 optional 6x6 / 6x7 aspect ratio. */
    fun computeSourceCropRect(
        photoWidth: Int,
        photoHeight: Int,
        templateId: WatermarkTemplateId,
        d1Crop: D1AspectCrop,
    ): BorderRect {
        if (templateId != WatermarkTemplateId.D1_MEDIUM_FORMAT || d1Crop == D1AspectCrop.ORIGINAL) {
            return BorderRect(0, 0, photoWidth, photoHeight)
        }
        val targetRatio = when (d1Crop) {
            D1AspectCrop.ORIGINAL -> return BorderRect(0, 0, photoWidth, photoHeight)
            D1AspectCrop.SQUARE_6X6 -> 1.0
            D1AspectCrop.RECT_6X7 -> if (photoWidth >= photoHeight) 7.0 / 6.0 else 6.0 / 7.0
        }
        val currentRatio = photoWidth.toDouble() / photoHeight.toDouble()
        val cropW: Int
        val cropH: Int
        if (currentRatio > targetRatio) {
            cropH = photoHeight
            cropW = (photoHeight * targetRatio).roundToInt().coerceIn(1, photoWidth)
        } else {
            cropW = photoWidth
            cropH = (photoWidth / targetRatio).roundToInt().coerceIn(1, photoHeight)
        }
        val left = (photoWidth - cropW) / 2
        val top = (photoHeight - cropH) / 2
        return BorderRect(left, top, left + cropW, top + cropH)
    }

    /**
     * Single-source pure layout entry point shared by preview and full-resolution export.
     * Returns null when [config.isNone] or dimensions are invalid.
     */
    fun layout(
        photoWidth: Int,
        photoHeight: Int,
        config: WatermarkConfig,
        metadata: WatermarkPhotoMetadata,
        analysis: WatermarkPhotoAnalysis = WatermarkPhotoAnalysis.FALLBACK,
        measurer: WatermarkTextMeasurer = JvmEstimateTextMeasurer,
    ): WatermarkLayout? {
        if (photoWidth <= 0 || photoHeight <= 0 || config.isNone) return null
        val cropRect = computeSourceCropRect(photoWidth, photoHeight, config.templateId, config.d1Crop)
        val w = cropRect.width
        val h = cropRect.height
        val s = min(w, h).toFloat()
        val fields = WatermarkMetadataFormatter.format(metadata, config)

        return when (config.templateId) {
            WatermarkTemplateId.NONE -> null
            WatermarkTemplateId.A1_SPLIT -> layoutA1Split(w, h, s, cropRect, config, fields, measurer)
            WatermarkTemplateId.A2_CENTER -> layoutA2Center(w, h, s, cropRect, config, fields, measurer)
            WatermarkTemplateId.A3_TOP_WORDMARK -> layoutA3TopWordmark(w, h, s, cropRect, config, fields, measurer)
            WatermarkTemplateId.B1_PALETTE_DOTS -> layoutBAccent(w, h, s, cropRect, config, fields, analysis, isBar = false, measurer)
            WatermarkTemplateId.B2_PALETTE_BAR -> layoutBAccent(w, h, s, cropRect, config, fields, analysis, isBar = true, measurer)
            WatermarkTemplateId.C1_SIGNATURE_CENTER -> layoutC1Signature(w, h, s, cropRect, config, fields, measurer)
            WatermarkTemplateId.D1_MEDIUM_FORMAT -> layoutD1MediumFormat(w, h, s, cropRect, config, fields, measurer)
            WatermarkTemplateId.E1_OVERLAY_LEFT -> layoutEOverlay(w, h, s, cropRect, config, fields, analysis, centered = false, measurer)
            WatermarkTemplateId.E2_OVERLAY_CENTER -> layoutEOverlay(w, h, s, cropRect, config, fields, analysis, centered = true, measurer)
        }
    }

    // --- Slot builders & overflow resolver ---

    private data class FieldToken(val field: WatermarkField, val text: String)

    private data class FittedLine(
        val text: String,
        val fontRole: WatermarkFontRole,
        val textSizePx: Float,
        val letterSpacingEm: Float,
        val tabularNums: Boolean,
        val cjkFallback: Boolean,
        val measuredWidthPx: Float,
        val capHeightPx: Float,
        val omitted: Set<WatermarkField>,
    )

    private fun primaryTokens(config: WatermarkConfig, f: FormattedWatermarkFields): List<FieldToken> =
        buildList {
            if (config.isEnabled(WatermarkField.FILM_NAME)) f.filmName?.let { add(FieldToken(WatermarkField.FILM_NAME, it)) }
            if (config.isEnabled(WatermarkField.CAMERA_MODEL)) f.cameraModel?.let { add(FieldToken(WatermarkField.CAMERA_MODEL, it)) }
            if (config.isEnabled(WatermarkField.LENS_MODEL)) f.lensModel?.let { add(FieldToken(WatermarkField.LENS_MODEL, it)) }
            if (config.isEnabled(WatermarkField.SIGNATURE)) f.signature?.let { add(FieldToken(WatermarkField.SIGNATURE, it)) }
        }

    private fun secondaryTokens(config: WatermarkConfig, f: FormattedWatermarkFields): List<FieldToken> =
        buildList {
            if (config.isEnabled(WatermarkField.DATE)) f.date?.let { add(FieldToken(WatermarkField.DATE, it)) }
            if (config.isEnabled(WatermarkField.TIME)) f.time?.let { add(FieldToken(WatermarkField.TIME, it)) }
            if (config.isEnabled(WatermarkField.LOCATION)) f.location?.let { add(FieldToken(WatermarkField.LOCATION, it)) }
        }

    private fun paramTokens(config: WatermarkConfig, f: FormattedWatermarkFields): List<FieldToken> =
        buildList {
            if (config.isEnabled(WatermarkField.FOCAL_LENGTH)) f.focal?.let { add(FieldToken(WatermarkField.FOCAL_LENGTH, it)) }
            if (config.isEnabled(WatermarkField.APERTURE)) f.aperture?.let { add(FieldToken(WatermarkField.APERTURE, it)) }
            if (config.isEnabled(WatermarkField.SHUTTER)) f.shutter?.let { add(FieldToken(WatermarkField.SHUTTER, it)) }
            if (config.isEnabled(WatermarkField.ISO)) f.iso?.let { add(FieldToken(WatermarkField.ISO, it)) }
        }

    private fun measureSpec(
        text: String,
        fontRole: WatermarkFontRole,
        baseSizePx: Float,
        baseTrackingEm: Float,
        tabularNums: Boolean,
        scale: Float,
        measurer: WatermarkTextMeasurer,
    ): FittedLine {
        val cjk = WatermarkMetadataFormatter.containsCjk(text)
        val effSize = baseSizePx * scale * (if (cjk) CJK_SIZE_MULTIPLIER else 1f)
        val effTrack = if (cjk) 0f else baseTrackingEm
        val w = measurer.measureWidth(text, fontRole, effSize, effTrack, tabularNums, cjk)
        val cap = measurer.measureCapHeight(fontRole, effSize, cjk)
        return FittedLine(text, fontRole, effSize, effTrack, tabularNums, cjk, w, cap, emptySet())
    }

    /**
     * Fits a token list joined by [separator] into [maxWidthPx]:
     *  1. Measure at 1.0x; if fits, done.
     *  2. Uniformly scale down to fit, clamped at [MIN_OVERFLOW_SCALE] (0.82x).
     *  3. If still wider than [maxWidthPx], drop fields one-by-one in [OMISSION_PRIORITY] order
     *     (Location > Lens > Time > Camera > Signature > Date), NEVER dropping Film Name or
     *     parameter group fields, re-evaluating fit at up to 1.0x down to 0.82x.
     *  4. If only never-drop tokens remain and still exceed [maxWidthPx], shrink further so text
     *     never clips outside the frame, while keeping all never-drop fields intact.
     */
    private fun fitTokens(
        tokens: List<FieldToken>,
        separator: String,
        fontRole: WatermarkFontRole,
        baseSizePx: Float,
        baseTrackingEm: Float,
        tabularNums: Boolean,
        maxWidthPx: Float,
        measurer: WatermarkTextMeasurer,
    ): FittedLine? {
        if (tokens.isEmpty()) return null
        val active = tokens.toMutableList()
        val omitted = LinkedHashSet<WatermarkField>()

        fun tryFit(current: List<FieldToken>): FittedLine {
            val text = current.joinToString(separator) { it.text }
            val full = measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, 1f, measurer)
            if (maxWidthPx <= 0f || full.measuredWidthPx <= maxWidthPx) {
                return full.copy(omitted = omitted)
            }
            val neededScale = (maxWidthPx / full.measuredWidthPx).coerceAtLeast(MIN_OVERFLOW_SCALE)
            return measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, neededScale, measurer)
                .copy(omitted = omitted)
        }

        var fitted = tryFit(active)
        if (maxWidthPx > 0f && fitted.measuredWidthPx > maxWidthPx) {
            for (dropField in OMISSION_PRIORITY) {
                if (dropField in NEVER_DROP_FIELDS) continue
                val idx = active.indexOfFirst { it.field == dropField }
                if (idx >= 0 && active.size > 1) {
                    active.removeAt(idx)
                    omitted.add(dropField)
                    fitted = tryFit(active)
                    if (fitted.measuredWidthPx <= maxWidthPx) break
                }
            }
        }
        // Final safety shrink for never-drop tokens (e.g. very long film name or full 4 params on narrow portrait).
        if (maxWidthPx > 0f && fitted.measuredWidthPx > maxWidthPx) {
            val text = active.joinToString(separator) { it.text }
            val rawFull = measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, 1f, measurer)
            val hardScale = (maxWidthPx / rawFull.measuredWidthPx).coerceIn(0.45f, MIN_OVERFLOW_SCALE)
            fitted = measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, hardScale, measurer)
                .copy(omitted = omitted)
        }
        return fitted
    }

    /** Fits a single plain string (like wordmark or signature) into [maxWidthPx] without dropping. */
    private fun fitSingleString(
        text: String,
        fontRole: WatermarkFontRole,
        baseSizePx: Float,
        baseTrackingEm: Float,
        tabularNums: Boolean,
        maxWidthPx: Float,
        measurer: WatermarkTextMeasurer,
    ): FittedLine {
        val full = measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, 1f, measurer)
        if (maxWidthPx <= 0f || full.measuredWidthPx <= maxWidthPx) return full
        val scale = (maxWidthPx / full.measuredWidthPx).coerceIn(0.45f, 1f)
        return measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, scale, measurer)
    }

    /** Allocates left/right column budgets fairly given natural widths and minimum center gap. */
    private fun allocateSplitBudgets(
        totalUsable: Float,
        minGap: Float,
        leftNatural: Float,
        rightNatural: Float,
    ): Pair<Float, Float> {
        if (leftNatural <= 0f) return 0f to totalUsable
        if (rightNatural <= 0f) return totalUsable to 0f
        val avail = max(1f, totalUsable - minGap)
        if (leftNatural + rightNatural <= avail) {
            return max(leftNatural, avail - rightNatural) to max(rightNatural, avail - leftNatural)
        }
        // Keep right column readable (param line / wordmark) while giving left column fair room.
        val rightShare = (rightNatural / (leftNatural + rightNatural)).coerceIn(0.42f, 0.56f)
        val rightBudget = avail * rightShare
        val leftBudget = avail - rightBudget
        return leftBudget to rightBudget
    }

    /** Optical cap-height baselines for 1 or 2 lines centered inside `[barTop, barBottom]`. */
    private fun opticalBaselines(
        barTop: Float,
        barBottom: Float,
        line1Cap: Float?,
        line2Cap: Float?,
        baselineStep: Float,
    ): Pair<Float?, Float?> {
        val centerY = (barTop + barBottom) / 2f
        return when {
            line1Cap != null && line2Cap != null -> {
                val totalVisualHeight = line1Cap + baselineStep
                val top = centerY - totalVisualHeight / 2f
                val b1 = top + line1Cap
                val b2 = b1 + baselineStep
                b1 to b2
            }
            line1Cap != null -> (centerY + line1Cap / 2f) to null
            line2Cap != null -> null to (centerY + line2Cap / 2f)
            else -> null to null
        }
    }

    private fun FittedLine.toRun(
        anchorX: Float,
        baselineY: Float,
        colorArgb: Int,
        align: WatermarkTextAlign,
        shadowRadiusPx: Float = 0f,
        shadowDyPx: Float = 0f,
        shadowColorArgb: Int = 0,
    ) = WatermarkTextRun(
        text = text,
        anchorX = anchorX,
        baselineY = baselineY,
        fontRole = fontRole,
        textSizePx = textSizePx,
        letterSpacingEm = letterSpacingEm,
        colorArgb = colorArgb,
        align = align,
        tabularNums = tabularNums,
        cjkFallback = cjkFallback,
        shadowRadiusPx = shadowRadiusPx,
        shadowDyPx = shadowDyPx,
        shadowColorArgb = shadowColorArgb,
        measuredWidthPx = measuredWidthPx,
    )

    // --- Class A1: Classic Paper Split ---

    private fun layoutA1Split(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.022f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.110f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.034f * s
        val totalUsable = outW - 2f * insetX
        val minGap = 0.028f * s
        val lineStep = 0.038f * s

        val primToks = primaryTokens(config, f)
        val secToks = secondaryTokens(config, f)
        val parToks = paramTokens(config, f)
        val showWordmark = config.isEnabled(WatermarkField.WORDMARK)

        val dotDia = 0.010f * s
        val dotGap = 0.010f * s
        val dotReserve = if (parToks.isNotEmpty()) dotDia + dotGap else 0f

        val leftNat = max(
            primToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, 1f, measurer).measuredWidthPx
            } ?: 0f,
            secToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
            } ?: 0f,
        )
        val rightNat = max(
            if (showWordmark) measureSpec(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.SOURCE_SERIF_ITALIC, 0.027f * s, 0.18f, false, 1f, measurer).measuredWidthPx else 0f,
            parToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx + dotReserve
            } ?: 0f,
        )
        val (leftMax, rightMax) = allocateSplitBudgets(totalUsable, minGap, leftNat, rightNat)

        val left1 = fitTokens(primToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, leftMax, measurer)
        val left2 = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, leftMax, measurer)
        val right1 = if (showWordmark) {
            fitSingleString(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.SOURCE_SERIF_ITALIC, 0.027f * s, 0.18f, false, rightMax, measurer)
        } else null
        val right2 = fitTokens(parToks, WatermarkMetadataFormatter.PARAM_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, max(1f, rightMax - dotReserve), measurer)

        val barTop = photoRect.bottom.toFloat()
        val barBottom = outH.toFloat()
        val (lb1, lb2) = opticalBaselines(barTop, barBottom, left1?.capHeightPx, left2?.capHeightPx, lineStep)
        val (rb1, rb2) = opticalBaselines(barTop, barBottom, right1?.capHeightPx, right2?.capHeightPx, lineStep)

        val texts = ArrayList<WatermarkTextRun>(4)
        val circles = ArrayList<WatermarkCircle>(1)
        val omitted = LinkedHashSet<WatermarkField>()

        left1?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.LEFT))
        }
        left2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
        }
        val rightX = outW - insetX
        right1?.let {
            texts.add(it.toRun(rightX, rb1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.RIGHT))
        }
        right2?.let {
            omitted.addAll(it.omitted)
            val baseline = rb2!!
            texts.add(it.toRun(rightX, baseline, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.RIGHT))
            // Amber dot optically centered with param text cap-height, hidden when param line hidden.
            val dotCenterX = rightX - it.measuredWidthPx - dotGap - dotDia / 2f
            val dotCenterY = baseline - it.capHeightPx / 2f
            circles.add(WatermarkCircle(dotCenterX, dotCenterY, dotDia / 2f, WatermarkPaletteTokens.AMBER_DOT))
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.A1_SPLIT,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.012f * s,
            circles = circles,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class A2: Classic Paper Centered ---

    private fun layoutA2Center(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.022f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.130f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.034f * s
        val maxLineW = outW - 2f * insetX
        val lineStep = 0.040f * s
        val centerX = outW / 2f

        val line1 = if (config.isEnabled(WatermarkField.WORDMARK)) {
            fitSingleString(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.MANROPE_SEMIBOLD, 0.026f * s, 0.22f, false, maxLineW, measurer)
        } else null

        // Single centered info line: Primary + ParamGroup + Secondary joined with " · " (no dangling separators).
        val combinedTokens = ArrayList<FieldToken>()
        combinedTokens.addAll(primaryTokens(config, f))
        val paramGroupText = paramTokens(config, f).joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { it.text }
        if (paramGroupText.isNotEmpty()) {
            // Parameter group acts as an atomic never-drop token inside A2's combined line.
            combinedTokens.add(FieldToken(WatermarkField.FOCAL_LENGTH, paramGroupText))
        }
        combinedTokens.addAll(secondaryTokens(config, f))

        val line2 = fitTokens(
            tokens = combinedTokens,
            separator = WatermarkMetadataFormatter.SLOT_SEPARATOR,
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0f,
            tabularNums = true,
            maxWidthPx = maxLineW,
            measurer = measurer,
        )

        val (b1, b2) = opticalBaselines(photoRect.bottom.toFloat(), outH.toFloat(), line1?.capHeightPx, line2?.capHeightPx, lineStep)
        val texts = ArrayList<WatermarkTextRun>(2)
        val omitted = LinkedHashSet<WatermarkField>()
        line1?.let { texts.add(it.toRun(centerX, b1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.CENTER)) }
        line2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(centerX, b2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.CENTER))
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.A2_CENTER,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.012f * s,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class A3: Classic Paper Top Wordmark (with empty-slot top collapse) ---

    private fun layoutA3TopWordmark(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val showWordmark = config.isEnabled(WatermarkField.WORDMARK)
        val side = max(1, (0.022f * s).roundToInt())
        // Hard constraint #1: collapse top border back to 0.022S when VORA wordmark is unchecked.
        val top = max(1, ((if (showWordmark) 0.070f else 0.022f) * s).roundToInt())
        val bottom = max(1, (0.110f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.034f * s
        val totalUsable = outW - 2f * insetX
        val minGap = 0.028f * s
        val lineStep = 0.038f * s

        val texts = ArrayList<WatermarkTextRun>(4)
        val omitted = LinkedHashSet<WatermarkField>()

        if (showWordmark) {
            val wm = fitSingleString(
                WatermarkMetadataFormatter.WORDMARK_TEXT,
                WatermarkFontRole.SOURCE_SERIF_ITALIC,
                0.026f * s,
                0.18f,
                false,
                totalUsable,
                measurer,
            )
            val wmBaseline = top / 2f + wm.capHeightPx / 2f
            texts.add(wm.toRun(outW / 2f, wmBaseline, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.CENTER))
        }

        val primToks = primaryTokens(config, f)
        val secToks = secondaryTokens(config, f)
        val parToks = paramTokens(config, f)

        val leftNat = max(
            primToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, 1f, measurer).measuredWidthPx
            } ?: 0f,
            secToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
            } ?: 0f,
        )
        val rightNat = parToks.takeIf { it.isNotEmpty() }?.let {
            measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
        } ?: 0f
        val (leftMax, rightMax) = allocateSplitBudgets(totalUsable, minGap, leftNat, rightNat)

        val left1 = fitTokens(primToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, leftMax, measurer)
        val left2 = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, leftMax, measurer)
        val rightPar = fitTokens(parToks, WatermarkMetadataFormatter.PARAM_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, rightMax, measurer)

        val barTop = photoRect.bottom.toFloat()
        val barBottom = outH.toFloat()
        val (lb1, lb2) = opticalBaselines(barTop, barBottom, left1?.capHeightPx, left2?.capHeightPx, lineStep)

        left1?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.LEFT))
        }
        left2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
        }
        rightPar?.let {
            omitted.addAll(it.omitted)
            val rb = (barTop + barBottom) / 2f + it.capHeightPx / 2f
            texts.add(it.toRun(outW - insetX, rb, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.RIGHT))
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.A3_TOP_WORDMARK,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.012f * s,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class B1 & B2: Accent Palette Frame ---

    private fun layoutBAccent(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        analysis: WatermarkPhotoAnalysis,
        isBar: Boolean,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.022f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.110f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.034f * s
        val totalUsable = outW - 2f * insetX
        val minGap = 0.028f * s
        val lineStep = 0.038f * s
        val rightX = outW - insetX

        val showPalette = config.isEnabled(WatermarkField.PALETTE) && analysis.palette.isNotEmpty()
        val paletteWidth = if (!showPalette) 0f else if (isBar) 0.110f * s else (5 * 0.018f + 4 * 0.008f) * s
        val paletteHeight = if (!showPalette) 0f else if (isBar) 0.016f * s else 0.018f * s

        val primToks = primaryTokens(config, f)
        val secToks = secondaryTokens(config, f)
        val parToks = paramTokens(config, f)

        val leftNat = max(
            primToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, 1f, measurer).measuredWidthPx
            } ?: 0f,
            secToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
            } ?: 0f,
        )
        val parNat = parToks.takeIf { it.isNotEmpty() }?.let {
            measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
        } ?: 0f
        val rightNat = max(paletteWidth, parNat)
        val (leftMax, rightMax) = allocateSplitBudgets(totalUsable, minGap, leftNat, rightNat)

        val left1 = fitTokens(primToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, leftMax, measurer)
        val left2 = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, leftMax, measurer)
        val rightPar = fitTokens(parToks, WatermarkMetadataFormatter.PARAM_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, rightMax, measurer)

        val barTop = photoRect.bottom.toFloat()
        val barBottom = outH.toFloat()
        val barCenterY = (barTop + barBottom) / 2f
        val (lb1, lb2) = opticalBaselines(barTop, barBottom, left1?.capHeightPx, left2?.capHeightPx, lineStep)

        val texts = ArrayList<WatermarkTextRun>(3)
        val circles = ArrayList<WatermarkCircle>(5)
        var paletteBar: WatermarkPaletteBar? = null
        val omitted = LinkedHashSet<WatermarkField>()

        left1?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.LEFT))
        }
        left2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
        }

        // Right column: palette decoration (optional) + param line (optional), with automatic collapse.
        val paletteGap = 0.017f * s
        val paletteTopY: Float?
        val paramBaselineY: Float?
        when {
            showPalette && rightPar != null -> {
                val totalH = paletteHeight + paletteGap + rightPar.capHeightPx
                val blockTop = barCenterY - totalH / 2f
                paletteTopY = blockTop
                paramBaselineY = blockTop + totalH
            }
            showPalette -> {
                paletteTopY = barCenterY - paletteHeight / 2f
                paramBaselineY = null
            }
            rightPar != null -> {
                paletteTopY = null
                paramBaselineY = barCenterY + rightPar.capHeightPx / 2f
            }
            else -> {
                paletteTopY = null
                paramBaselineY = null
            }
        }

        if (showPalette && paletteTopY != null) {
            val colors5 = (0 until 5).map { idx -> analysis.palette.getOrElse(idx) { analysis.palette.last() } }
            if (isBar) {
                val barW = 0.110f * s
                paletteBar = WatermarkPaletteBar(
                    left = rightX - barW,
                    top = paletteTopY,
                    right = rightX,
                    bottom = paletteTopY + 0.016f * s,
                    cornerRadius = 0.004f * s,
                    colors = colors5,
                )
            } else {
                val dotDia = 0.018f * s
                val dotR = dotDia / 2f
                val dotGap = 0.008f * s
                val totalDotsW = 5 * dotDia + 4 * dotGap
                val startCx = rightX - totalDotsW + dotR
                val cy = paletteTopY + dotR
                colors5.forEachIndexed { idx, argb ->
                    circles.add(WatermarkCircle(startCx + idx * (dotDia + dotGap), cy, dotR, argb))
                }
            }
        }

        if (rightPar != null && paramBaselineY != null) {
            omitted.addAll(rightPar.omitted)
            texts.add(rightPar.toRun(rightX, paramBaselineY, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.RIGHT))
        }

        return WatermarkLayout(
            templateId = if (isBar) WatermarkTemplateId.B2_PALETTE_BAR else WatermarkTemplateId.B1_PALETTE_DOTS,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.012f * s,
            circles = circles,
            paletteBar = paletteBar,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class C1: Master Mark Signature Centered (with collapse & CJK anti-tofu) ---

    private fun layoutC1Signature(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        // Signature priority: user signature (if enabled & non-blank) -> film name (if enabled & non-blank).
        val signatureText = when {
            config.isEnabled(WatermarkField.SIGNATURE) && !f.signature.isNullOrBlank() -> f.signature
            config.isEnabled(WatermarkField.FILM_NAME) && !f.filmName.isNullOrBlank() -> f.filmName
            else -> null
        }

        val side = max(1, (0.022f * s).roundToInt())
        val top = side
        // Hard constraint #1: collapse bottom bar to 0.110S when both signature and film name are absent/unchecked.
        val bottom = max(1, ((if (signatureText != null) 0.150f else 0.110f) * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.044f * s
        val maxContentW = outW - 2f * insetX
        val centerX = outW / 2f
        val barTop = photoRect.bottom.toFloat()
        val barBottom = outH.toFloat()
        val barCenterY = (barTop + barBottom) / 2f

        // Build active parameter columns in fixed order: ISO / F / MM / S.
        data class ParamCol(val value: String, val label: String)
        val cols = buildList {
            if (config.isEnabled(WatermarkField.ISO)) f.isoNumber?.let { add(ParamCol(it, "ISO")) }
            if (config.isEnabled(WatermarkField.APERTURE)) f.apertureNumber?.let { add(ParamCol(it, "F")) }
            if (config.isEnabled(WatermarkField.FOCAL_LENGTH)) f.focalNumber?.let { add(ParamCol(it, "MM")) }
            if (config.isEnabled(WatermarkField.SHUTTER)) f.shutterNumber?.let { add(ParamCol(it, "S")) }
        }

        // Signature run (Caveat 500 for Latin, automatic CJK system-font fallback * 0.96 for Chinese).
        val sigFitted = signatureText?.let { raw ->
            val isCjk = WatermarkMetadataFormatter.containsCjk(raw)
            // Caveat has generous script ascenders; CJK system font sits visually fuller so use calibrated base.
            val baseSize = (if (isCjk) 0.032f else 0.044f) * s
            fitSingleString(raw, WatermarkFontRole.CAVEAT_MEDIUM, baseSize, 0f, false, maxContentW, measurer)
        }

        val valBaseSize = 0.020f * s
        val lblBaseSize = 0.011f * s
        val colBlockH = if (cols.isNotEmpty()) {
            val valCap = measurer.measureCapHeight(WatermarkFontRole.MANROPE_SEMIBOLD, valBaseSize, false)
            val lblCap = measurer.measureCapHeight(WatermarkFontRole.MANROPE_REGULAR, lblBaseSize, false)
            valCap + 0.011f * s + lblCap
        } else 0f

        val gapSigToCols = 0.022f * s
        val sigBaselineY: Float?
        val colsTopY: Float?
        when {
            sigFitted != null && cols.isNotEmpty() -> {
                val totalH = sigFitted.capHeightPx + gapSigToCols + colBlockH
                val topY = barCenterY - totalH / 2f
                sigBaselineY = topY + sigFitted.capHeightPx
                colsTopY = topY + sigFitted.capHeightPx + gapSigToCols
            }
            sigFitted != null -> {
                sigBaselineY = barCenterY + sigFitted.capHeightPx / 2f
                colsTopY = null
            }
            cols.isNotEmpty() -> {
                sigBaselineY = null
                colsTopY = barCenterY - colBlockH / 2f
            }
            else -> {
                sigBaselineY = null
                colsTopY = null
            }
        }

        val texts = ArrayList<WatermarkTextRun>(9)
        val lines = ArrayList<WatermarkLine>(3)

        if (sigFitted != null && sigBaselineY != null) {
            texts.add(sigFitted.toRun(centerX, sigBaselineY, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.CENTER))
        }

        if (cols.isNotEmpty() && colsTopY != null) {
            val colCount = cols.size
            // Centered column strip: compact balanced width that never stretches awkwardly on wide landscapes.
            val idealStripW = min(maxContentW, max(0.56f * s, colCount * 0.165f * s))
            val colW = idealStripW / colCount.toFloat()
            val stripLeft = centerX - idealStripW / 2f
            val innerColMax = max(1f, colW - 0.024f * s)

            val valCap = measurer.measureCapHeight(WatermarkFontRole.MANROPE_SEMIBOLD, valBaseSize, false)
            val lblCap = measurer.measureCapHeight(WatermarkFontRole.MANROPE_REGULAR, lblBaseSize, false)
            val valBaseline = colsTopY + valCap
            val lblBaseline = colsTopY + valCap + 0.011f * s + lblCap
            val strokeW = max(1f, 0.0014f * s)

            cols.forEachIndexed { idx, col ->
                val cx = stripLeft + (idx + 0.5f) * colW
                val vFit = fitSingleString(col.value, WatermarkFontRole.MANROPE_SEMIBOLD, valBaseSize, 0f, true, innerColMax, measurer)
                val lFit = fitSingleString(col.label, WatermarkFontRole.MANROPE_REGULAR, lblBaseSize, 0.10f, false, innerColMax, measurer)
                texts.add(vFit.toRun(cx, valBaseline, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.CENTER))
                texts.add(lFit.toRun(cx, lblBaseline, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.CENTER))
                if (idx > 0) {
                    val divX = stripLeft + idx * colW
                    lines.add(
                        WatermarkLine(
                            x1 = divX,
                            y1 = colsTopY + 0.002f * s,
                            x2 = divX,
                            y2 = colsTopY + colBlockH - 0.002f * s,
                            strokeWidth = strokeW,
                            colorArgb = WatermarkPaletteTokens.HAIRLINE_DIVIDER,
                        ),
                    )
                }
            }
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.012f * s,
            lines = lines,
            texts = texts,
            omittedFields = emptySet(),
        )
    }

    // --- Class D1: Darkroom Medium Format (matte black, left double V-notches, no sprocket holes) ---

    private fun layoutD1MediumFormat(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.048f * s).roundToInt())
        val top = max(1, (0.062f * s).roundToInt())
        val bottom = max(1, (0.078f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val leftX = photoRect.left.toFloat()
        val rightX = photoRect.right.toFloat()
        val usableW = w.toFloat()
        val minGap = 0.030f * s

        val texts = ArrayList<WatermarkTextRun>(4)
        val omitted = LinkedHashSet<WatermarkField>()

        // Top rebate: left "VORA  <film>" (strictly no dangling spaces on single item), right frame number.
        val showWordmark = config.isEnabled(WatermarkField.WORDMARK)
        val filmText = if (config.isEnabled(WatermarkField.FILM_NAME)) f.filmName else null
        val frameText = if (config.isEnabled(WatermarkField.FRAME_NUMBER)) f.frameNumber else null

        val topLeftParts = buildList {
            if (showWordmark) add(WatermarkMetadataFormatter.WORDMARK_TEXT)
            if (!filmText.isNullOrBlank()) {
                // Keep CJK verbatim; uppercase Latin film stock names for authentic rebate typography.
                add(if (WatermarkMetadataFormatter.containsCjk(filmText)) filmText else filmText.uppercase(java.util.Locale.ROOT))
            }
        }
        val topLeftStr = topLeftParts.joinToString("  ")

        val topLeftNat = if (topLeftStr.isNotEmpty()) {
            measureSpec(topLeftStr, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.021f * s, 0.08f, false, 1f, measurer).measuredWidthPx
        } else 0f
        val topRightNat = if (frameText != null) {
            measureSpec(frameText, WatermarkFontRole.IBM_PLEX_MONO_SEMIBOLD, 0.024f * s, 0.06f, true, 1f, measurer).measuredWidthPx
        } else 0f
        val (topLeftMax, topRightMax) = allocateSplitBudgets(usableW, minGap, topLeftNat, topRightNat)

        if (topLeftStr.isNotEmpty()) {
            val tl = fitSingleString(topLeftStr, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.021f * s, 0.08f, false, topLeftMax, measurer)
            val baseline = top / 2f + tl.capHeightPx / 2f
            texts.add(tl.toRun(leftX, baseline, WatermarkPaletteTokens.DARKROOM_AMBER, WatermarkTextAlign.LEFT))
        }
        if (frameText != null) {
            val tr = fitSingleString(frameText, WatermarkFontRole.IBM_PLEX_MONO_SEMIBOLD, 0.024f * s, 0.06f, true, topRightMax, measurer)
            val baseline = top / 2f + tr.capHeightPx / 2f
            texts.add(tr.toRun(rightX, baseline, WatermarkPaletteTokens.DARKROOM_AMBER, WatermarkTextAlign.RIGHT))
        }

        // Bottom rebate: left param group (warm white), right date / secondary (muted gray).
        val parToks = paramTokens(config, f)
        val secToks = secondaryTokens(config, f)
        val botLeftNat = parToks.takeIf { it.isNotEmpty() }?.let {
            measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.019f * s, 0f, true, 1f, measurer).measuredWidthPx
        } ?: 0f
        val botRightNat = secToks.takeIf { it.isNotEmpty() }?.let {
            measureSpec(it.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { t -> t.text }, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.019f * s, 0f, true, 1f, measurer).measuredWidthPx
        } ?: 0f
        val (botLeftMax, botRightMax) = allocateSplitBudgets(usableW, minGap, botLeftNat, botRightNat)

        val botLeft = fitTokens(parToks, WatermarkMetadataFormatter.PARAM_SEPARATOR, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.019f * s, 0f, true, botLeftMax, measurer)
        val botRight = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.IBM_PLEX_MONO_REGULAR, 0.019f * s, 0f, true, botRightMax, measurer)
        val botCenterY = photoRect.bottom + bottom / 2f

        botLeft?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(leftX, botCenterY + it.capHeightPx / 2f, WatermarkPaletteTokens.DARKROOM_WARM_WHITE, WatermarkTextAlign.LEFT))
        }
        botRight?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(rightX, botCenterY + it.capHeightPx / 2f, WatermarkPaletteTokens.DARKROOM_MUTED_GRAY, WatermarkTextAlign.RIGHT))
        }

        // Left double V-notches at 36% and 42% of photo height (width 0.016S inward, height 0.028S).
        val notchW = 0.016f * s
        val notchHalfH = 0.014f * s
        val notchBaseX = photoRect.left.toFloat() - 0.5f // 0.5px overlap eliminates hairline seam
        val notches = listOf(0.36f, 0.42f).map { frac ->
            val cy = photoRect.top + h * frac
            WatermarkTriangle(
                x1 = notchBaseX, y1 = cy - notchHalfH,
                x2 = photoRect.left + notchW, y2 = cy,
                x3 = notchBaseX, y3 = cy + notchHalfH,
                colorArgb = WatermarkPaletteTokens.DARKROOM_BLACK,
            )
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.D1_MEDIUM_FORMAT,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.DARKROOM_BLACK,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0.008f * s,
            notches = notches,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class E1 & E2: Frameless Adaptive Text Overlay ---

    private fun layoutEOverlay(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        analysis: WatermarkPhotoAnalysis,
        centered: Boolean,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val insetX = 0.040f * s
        val insetBottom = 0.036f * s
        val maxLineW = max(1f, w - 2f * insetX)
        val lineStep = 0.036f * s

        val line1Tokens = buildList {
            if (config.isEnabled(WatermarkField.WORDMARK)) {
                add(FieldToken(WatermarkField.WORDMARK, WatermarkMetadataFormatter.WORDMARK_TEXT))
            }
            addAll(primaryTokens(config, f))
        }
        val line2Tokens = ArrayList<FieldToken>()
        val paramGroupText = paramTokens(config, f).joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { it.text }
        if (paramGroupText.isNotEmpty()) {
            line2Tokens.add(FieldToken(WatermarkField.FOCAL_LENGTH, paramGroupText))
        }
        line2Tokens.addAll(secondaryTokens(config, f))

        val line1 = fitTokens(line1Tokens, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.025f * s, 0f, false, maxLineW, measurer)
        val line2 = fitTokens(line2Tokens, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, maxLineW, measurer)

        val hasAnyText = line1 != null || line2 != null
        val scrim = if (hasAnyText && analysis.needsOverlayScrim) {
            WatermarkScrim(
                left = 0f,
                top = h - 0.16f * s,
                right = w.toFloat(),
                bottom = h.toFloat(),
                topColorArgb = 0x00000000,
                bottomColorArgb = (WatermarkPaletteTokens.OVERLAY_SCRIM_BOTTOM_ALPHA shl 24),
            )
        } else null

        val primaryColor = if (analysis.useDarkOverlayText) WatermarkPaletteTokens.OVERLAY_DARK_PRIMARY else WatermarkPaletteTokens.OVERLAY_LIGHT_PRIMARY
        val secondaryColor = if (analysis.useDarkOverlayText) WatermarkPaletteTokens.OVERLAY_DARK_SECONDARY else WatermarkPaletteTokens.OVERLAY_LIGHT_SECONDARY
        val shadowColor = if (analysis.useDarkOverlayText) WatermarkPaletteTokens.OVERLAY_SHADOW_LIGHT else WatermarkPaletteTokens.OVERLAY_SHADOW_DARK
        val shadowRadius = max(1f, 0.008f * s)
        val shadowDy = max(0.5f, 0.002f * s)

        val anchorX = if (centered) w / 2f else insetX
        val align = if (centered) WatermarkTextAlign.CENTER else WatermarkTextAlign.LEFT

        val texts = ArrayList<WatermarkTextRun>(2)
        val omitted = LinkedHashSet<WatermarkField>()

        val bottomBaseline = h - insetBottom
        when {
            line1 != null && line2 != null -> {
                omitted.addAll(line1.omitted)
                omitted.addAll(line2.omitted)
                texts.add(line1.toRun(anchorX, bottomBaseline - lineStep, primaryColor, align, shadowRadius, shadowDy, shadowColor))
                texts.add(line2.toRun(anchorX, bottomBaseline, secondaryColor, align, shadowRadius, shadowDy, shadowColor))
            }
            line1 != null -> {
                omitted.addAll(line1.omitted)
                texts.add(line1.toRun(anchorX, bottomBaseline, primaryColor, align, shadowRadius, shadowDy, shadowColor))
            }
            line2 != null -> {
                omitted.addAll(line2.omitted)
                texts.add(line2.toRun(anchorX, bottomBaseline, secondaryColor, align, shadowRadius, shadowDy, shadowColor))
            }
        }

        return WatermarkLayout(
            templateId = if (centered) WatermarkTemplateId.E2_OVERLAY_CENTER else WatermarkTemplateId.E1_OVERLAY_LEFT,
            outWidth = w,
            outHeight = h,
            sourceCropRect = cropRect,
            photoRect = BorderRect(0, 0, w, h),
            backgroundArgb = 0,
            hasFrameBackground = false,
            photoCornerRadiusPx = 0f,
            scrim = scrim,
            texts = texts,
            omittedFields = omitted,
        )
    }
}
