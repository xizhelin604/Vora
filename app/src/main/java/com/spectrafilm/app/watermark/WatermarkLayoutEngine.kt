/*
 * Spektrafilm for Android — single-source watermark layout engine. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Pure function `layout(photoWidth, photoHeight, config, metadata, analysis, measurer)` shared by
 * BOTH live previews and full-resolution exports. Implements all 5 categories / 10 templates:
 *  - A1 Split / A2 Center / A3 Top Wordmark / A4 Polaroid (Classic Paper)
 *  - B1 Palette Dots / B2 Palette Bar (Accent Frame)
 *  - C1 Signature Center with dynamic 1..4 parameter columns (Master Mark)
 *  - D1 Medium Format matte black with clean straight edges & optional 6x6 / 6x7 crop
 *  - E1 Bottom-Left / E2 Bottom-Center frameless adaptive overlay
 *
 * Enforces:
 *  - Square photo corners (radius = 0) across all paper/film frames
 *  - Empty-slot collapse (A3 top margin -> 0.038S, C1 bottom bar -> 0.125S, A4 fixed 0.270S)
 *  - Primary text colour selection for Class A/B/C while keeping VORA wordmark in fixed brand colours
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
    /** Optional counter-clockwise rotation in degrees around ([anchorX], [baselineY]) (e.g. -90 for F1 side text). */
    val rotationDegrees: Float = 0f,
)

/** Deterministic film-grain dot ring (used by Class F1 & F2). */
data class WatermarkGrainRing(
    val cx: Float,
    val cy: Float,
    val radius: Float,
    val colorArgb: Int,
    val seed: Long,
)

/** Full-width 6-colour Vora spectral ribbon along the very bottom edge (Class F). */
data class WatermarkSpectrumStrip(
    val heightPx: Float,
    val colors: List<Int>,
)

/** Cached asset bitmap overlay drawn above both frame paper and photo (Class F3 mascot). */
data class WatermarkMascotOverlay(
    val assetPath: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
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
    val grainRings: List<WatermarkGrainRing> = emptyList(),
    val circles: List<WatermarkCircle> = emptyList(),
    val paletteBar: WatermarkPaletteBar? = null,
    val lines: List<WatermarkLine> = emptyList(),
    val notches: List<WatermarkTriangle> = emptyList(),
    val mascotOverlay: WatermarkMascotOverlay? = null,
    val bottomSpectrumStrip: WatermarkSpectrumStrip? = null,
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

    private val PRIMARY_SLOT_FIELDS: Set<WatermarkField> = setOf(
        WatermarkField.FILM_NAME,
        WatermarkField.CAMERA_MODEL,
        WatermarkField.LENS_MODEL,
        WatermarkField.SIGNATURE,
    )

    /** Resolves primary text ink colour for white-border Class A / B / C templates. */
    fun resolvePrimaryTextColor(
        config: WatermarkConfig,
        analysis: WatermarkPhotoAnalysis,
    ): Int = when (config.textColor) {
        WatermarkTextColorOption.INK_BLACK -> WatermarkPaletteTokens.INK_PRIMARY
        WatermarkTextColorOption.ANTIQUE_GOLD -> WatermarkPaletteTokens.ANTIQUE_GOLD
        WatermarkTextColorOption.SILVER_GRAY -> WatermarkPaletteTokens.SILVER_GRAY
        WatermarkTextColorOption.PHOTO_SAMPLED -> analysis.sampledTextColor
    }

    /** Computes centered source crop rect for D1 (6x6 / 6x7) or A4 Polaroid (1:1) explicit crop. */
    fun computeSourceCropRect(
        photoWidth: Int,
        photoHeight: Int,
        templateId: WatermarkTemplateId,
        d1Crop: D1AspectCrop,
        a4Crop: A4AspectCrop = A4AspectCrop.ORIGINAL,
    ): BorderRect {
        val targetRatio = when (templateId) {
            WatermarkTemplateId.D1_MEDIUM_FORMAT -> when (d1Crop) {
                D1AspectCrop.ORIGINAL -> return BorderRect(0, 0, photoWidth, photoHeight)
                D1AspectCrop.SQUARE_6X6 -> 1.0
                D1AspectCrop.RECT_6X7 -> if (photoWidth >= photoHeight) 7.0 / 6.0 else 6.0 / 7.0
            }
            WatermarkTemplateId.A4_POLAROID -> when (a4Crop) {
                A4AspectCrop.ORIGINAL -> return BorderRect(0, 0, photoWidth, photoHeight)
                A4AspectCrop.SQUARE_1X1 -> 1.0
            }
            else -> return BorderRect(0, 0, photoWidth, photoHeight)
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
        festiveContext: FestiveContext = FestiveWatermarkCalendar.resolveForRendering(),
    ): WatermarkLayout? {
        if (photoWidth <= 0 || photoHeight <= 0 || config.isNone) return null
        val cropRect = computeSourceCropRect(
            photoWidth = photoWidth,
            photoHeight = photoHeight,
            templateId = config.templateId,
            d1Crop = config.d1Crop,
            a4Crop = config.a4Crop,
        )
        val w = cropRect.width
        val h = cropRect.height
        val s = min(w, h).toFloat()
        val fields = WatermarkMetadataFormatter.format(metadata, config)
        val primaryColor = resolvePrimaryTextColor(config, analysis)

        return when (config.templateId) {
            WatermarkTemplateId.NONE -> null
            WatermarkTemplateId.F1_FESTIVE_WHITE -> layoutF1FestiveWhite(w, h, s, cropRect, config, fields, festiveContext, measurer)
            WatermarkTemplateId.F2_FESTIVE_RED -> layoutF2FestiveRed(w, h, s, cropRect, config, fields, festiveContext, measurer)
            WatermarkTemplateId.F3_FESTIVE_NAINI -> layoutF3FestiveNaini(w, h, s, cropRect, config, fields, festiveContext, measurer)
            WatermarkTemplateId.A1_SPLIT -> layoutA1Split(w, h, s, cropRect, config, fields, primaryColor, measurer)
            WatermarkTemplateId.A2_CENTER -> layoutA2Center(w, h, s, cropRect, config, fields, primaryColor, measurer)
            WatermarkTemplateId.A3_TOP_WORDMARK -> layoutA3TopWordmark(w, h, s, cropRect, config, fields, primaryColor, measurer)
            WatermarkTemplateId.A4_POLAROID -> layoutA4Polaroid(w, h, s, cropRect, config, fields, primaryColor, measurer)
            WatermarkTemplateId.B1_PALETTE_DOTS -> layoutBAccent(w, h, s, cropRect, config, fields, analysis, primaryColor, isBar = false, measurer)
            WatermarkTemplateId.B2_PALETTE_BAR -> layoutBAccent(w, h, s, cropRect, config, fields, analysis, primaryColor, isBar = true, measurer)
            WatermarkTemplateId.C1_SIGNATURE_CENTER -> layoutC1Signature(w, h, s, cropRect, config, fields, primaryColor, measurer)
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
        val survivingTokens: List<FieldToken> = emptyList(),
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
                return full.copy(omitted = omitted, survivingTokens = current.toList())
            }
            val neededScale = (maxWidthPx / full.measuredWidthPx).coerceAtLeast(MIN_OVERFLOW_SCALE)
            return measureSpec(text, fontRole, baseSizePx, baseTrackingEm, tabularNums, neededScale, measurer)
                .copy(omitted = omitted, survivingTokens = current.toList())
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
                .copy(omitted = omitted, survivingTokens = active.toList())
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
        rotationDegrees: Float = 0f,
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
        rotationDegrees = rotationDegrees,
    )

    // --- Class F1: Festive White Frame (New Year / Spring Festival) ---

    private fun layoutF1FestiveWhite(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        festive: FestiveContext,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.052f * s).roundToInt())
        val top = max(1, (0.038f * s).roundToInt())
        val bottom = max(1, (0.170f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val stripH = max(1f, 0.004f * s)
        val spectrumStrip = WatermarkSpectrumStrip(
            heightPx = stripH,
            colors = WatermarkPaletteTokens.SPECTRAL_STRIP_COLORS,
        )

        val texts = ArrayList<WatermarkTextRun>(4)
        val frameNum = if (config.isEnabled(WatermarkField.FRAME_NUMBER)) f.frameNumber else null

        // Vertical micro label centered inside the left white margin (rotated -90 deg).
        val verticalText = if (frameNum != null) {
            "VORA · SPECTRAL FILM · No.$frameNum"
        } else {
            "VORA · SPECTRAL FILM"
        }
        val sideFit = fitSingleString(
            text = verticalText,
            fontRole = WatermarkFontRole.IBM_PLEX_MONO_REGULAR,
            baseSizePx = 0.015f * s,
            baseTrackingEm = 0.06f,
            tabularNums = true,
            maxWidthPx = max(1f, h * 0.88f),
            measurer = measurer,
        )
        texts.add(
            sideFit.toRun(
                anchorX = side / 2f + sideFit.capHeightPx / 2f,
                baselineY = photoRect.top + h / 2f,
                colorArgb = WatermarkPaletteTokens.INK_SECONDARY,
                align = WatermarkTextAlign.CENTER,
                rotationDegrees = -90f,
            ),
        )

        // Bottom bar content zone sits above the 0.004S spectral ribbon.
        val barTop = photoRect.bottom.toFloat()
        val contentBottom = outH - stripH
        val barCenterY = (barTop + contentBottom) / 2f
        val leftX = photoRect.left.toFloat()
        val rightX = photoRect.right.toFloat()

        // Bottom-right: large Source Serif 4 year digits in Antique Gold + amber grain ring on its left.
        val ringR = 0.030f * s
        val ringToYearGap = 0.024f * s
        val yearMaxW = max(1f, w * 0.42f)
        val yearFit = fitSingleString(
            text = festive.yearDigits,
            fontRole = WatermarkFontRole.SOURCE_SERIF_ITALIC,
            baseSizePx = 0.072f * s,
            baseTrackingEm = 0f,
            tabularNums = true,
            maxWidthPx = yearMaxW,
            measurer = measurer,
        )
        val yearBaseline = barCenterY + yearFit.capHeightPx / 2f
        texts.add(
            yearFit.toRun(
                anchorX = rightX,
                baselineY = yearBaseline,
                colorArgb = WatermarkPaletteTokens.ANTIQUE_GOLD,
                align = WatermarkTextAlign.RIGHT,
            ),
        )

        val ringCx = rightX - yearFit.measuredWidthPx - ringToYearGap - ringR
        val grainRing = WatermarkGrainRing(
            cx = ringCx,
            cy = barCenterY,
            radius = ringR,
            colorArgb = WatermarkPaletteTokens.AMBER_DOT,
            seed = F1_GRAIN_RING_SEED,
        )

        // Bottom-left: Film name (0.026S) + Chinese year & seasonal greeting (0.016S gray).
        val leftMaxW = max(1f, (ringCx - ringR * 1.24f - 0.024f * s) - leftX)
        val filmFit = if (config.isEnabled(WatermarkField.FILM_NAME) && !f.filmName.isNullOrBlank()) {
            fitSingleString(
                text = f.filmName,
                fontRole = WatermarkFontRole.MANROPE_SEMIBOLD,
                baseSizePx = 0.026f * s,
                baseTrackingEm = 0f,
                tabularNums = false,
                maxWidthPx = leftMaxW,
                measurer = measurer,
            )
        } else null

        val greeting = if (festive.isSpringFestival) "新春快乐" else "喜乐相随"
        val subText = "${festive.chineseYear} · $greeting"
        val subFit = fitSingleString(
            text = subText,
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0f,
            tabularNums = false,
            maxWidthPx = leftMaxW,
            measurer = measurer,
        )

        val (lb1, lb2) = opticalBaselines(
            barTop = barTop,
            barBottom = contentBottom,
            line1Cap = filmFit?.capHeightPx,
            line2Cap = subFit.capHeightPx,
            baselineStep = 0.038f * s,
        )
        filmFit?.let {
            texts.add(it.toRun(leftX, lb1!!, WatermarkPaletteTokens.INK_PRIMARY, WatermarkTextAlign.LEFT))
        }
        texts.add(subFit.toRun(leftX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))

        return WatermarkLayout(
            templateId = WatermarkTemplateId.F1_FESTIVE_WHITE,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
            grainRings = listOf(grainRing),
            bottomSpectrumStrip = spectrumStrip,
            texts = texts,
            omittedFields = emptySet(),
        )
    }

    // --- Class F2: Festive Red Frame (New Year / Spring Festival) ---

    private fun layoutF2FestiveRed(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        festive: FestiveContext,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.050f * s).roundToInt())
        val top = max(1, (0.200f * s).roundToInt())
        val bottom = max(1, (0.150f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val stripH = max(1f, 0.004f * s)
        val spectrumStrip = WatermarkSpectrumStrip(
            heightPx = stripH,
            colors = WatermarkPaletteTokens.SPECTRAL_STRIP_COLORS,
        )

        val centerX = outW / 2f
        val maxContentW = max(1f, w.toFloat())
        val texts = ArrayList<WatermarkTextRun>(4)

        // Top bar (0.200S): centered 3 non-overlapping tiers:
        //  1) Small grain ring (radius 0.028S, light gold #E8C896, top edge >= 0.045S from canvas top)
        //  2) Large year digits (0.056S Source Serif 4, warm white)
        //  3) Greeting subtitle (0.016S wide-tracked light gold: HAPPY NEW YEAR / 新春快乐)
        val ringR = 0.028f * s
        val ringTopClearance = 0.045f * s
        val ringCy = ringTopClearance + ringR
        val grainRing = WatermarkGrainRing(
            cx = centerX,
            cy = ringCy,
            radius = ringR,
            colorArgb = WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD,
            seed = F2_GRAIN_RING_SEED,
        )

        val yearFit = fitSingleString(
            text = festive.yearDigits,
            fontRole = WatermarkFontRole.SOURCE_SERIF_ITALIC,
            baseSizePx = 0.056f * s,
            baseTrackingEm = 0f,
            tabularNums = true,
            maxWidthPx = maxContentW,
            measurer = measurer,
        )
        val topGreeting = if (festive.isSpringFestival) "新春快乐" else "HAPPY NEW YEAR"
        val topSubFit = fitSingleString(
            text = topGreeting,
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0.24f,
            tabularNums = false,
            maxWidthPx = maxContentW,
            measurer = measurer,
        )

        // Distribute remaining vertical room below the grain ring so the 3 tiers never overlap.
        val ringVisualBottom = ringCy + ringR * 1.15f
        val bottomPadToPhoto = 0.022f * s
        val availBelowRing = max(1f, top - bottomPadToPhoto - ringVisualBottom)
        val textHeights = yearFit.capHeightPx + topSubFit.capHeightPx
        val freeGap = max(0.008f * s, availBelowRing - textHeights)
        val gapRingToYear = (freeGap * 0.54f).coerceIn(0.006f * s, 0.016f * s)
        val gapYearToSub = (freeGap * 0.46f).coerceIn(0.006f * s, 0.014f * s)

        val yearBaseline = ringVisualBottom + gapRingToYear + yearFit.capHeightPx
        val topSubBaseline = yearBaseline + gapYearToSub + topSubFit.capHeightPx

        texts.add(
            yearFit.toRun(
                anchorX = centerX,
                baselineY = yearBaseline,
                colorArgb = WatermarkPaletteTokens.FESTIVE_WARM_WHITE,
                align = WatermarkTextAlign.CENTER,
            ),
        )
        texts.add(
            topSubFit.toRun(
                anchorX = centerX,
                baselineY = topSubBaseline,
                colorArgb = WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD,
                align = WatermarkTextAlign.CENTER,
            ),
        )

        // Bottom bar (0.150S): centered wide-tracked VORA (warm white) + Chinese year · greeting [· No.XX] (light gold).
        val barTop = photoRect.bottom.toFloat()
        val contentBottom = outH - stripH
        val wmFit = fitSingleString(
            text = WatermarkMetadataFormatter.WORDMARK_TEXT,
            fontRole = WatermarkFontRole.MANROPE_SEMIBOLD,
            baseSizePx = 0.026f * s,
            baseTrackingEm = 0.28f,
            tabularNums = false,
            maxWidthPx = maxContentW,
            measurer = measurer,
        )
        val botGreeting = if (festive.isSpringFestival) "新春快乐" else "喜乐相随"
        val frameNum = if (config.isEnabled(WatermarkField.FRAME_NUMBER)) f.frameNumber else null
        val botSubText = buildString {
            append(festive.chineseYear)
            append(" · ")
            append(botGreeting)
            if (frameNum != null) {
                append(" · No.")
                append(frameNum)
            }
        }
        val botSubFit = fitSingleString(
            text = botSubText,
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0f,
            tabularNums = true,
            maxWidthPx = maxContentW,
            measurer = measurer,
        )

        val (bb1, bb2) = opticalBaselines(
            barTop = barTop,
            barBottom = contentBottom,
            line1Cap = wmFit.capHeightPx,
            line2Cap = botSubFit.capHeightPx,
            baselineStep = 0.038f * s,
        )
        texts.add(wmFit.toRun(centerX, bb1!!, WatermarkPaletteTokens.FESTIVE_WARM_WHITE, WatermarkTextAlign.CENTER))
        texts.add(botSubFit.toRun(centerX, bb2!!, WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD, WatermarkTextAlign.CENTER))

        return WatermarkLayout(
            templateId = WatermarkTemplateId.F2_FESTIVE_RED,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.FESTIVE_CRIMSON,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
            grainRings = listOf(grainRing),
            bottomSpectrumStrip = spectrumStrip,
            texts = texts,
            omittedFields = emptySet(),
        )
    }

    // --- Class F3: Festive Naini Mascot Frame (same layout for New Year & Spring Festival) ---

    private fun layoutF3FestiveNaini(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        festive: FestiveContext,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.050f * s).roundToInt())
        val top = max(1, (0.200f * s).roundToInt())
        val bottom = max(1, (0.190f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val stripH = max(1f, 0.004f * s)
        val spectrumStrip = WatermarkSpectrumStrip(
            heightPx = stripH,
            colors = WatermarkPaletteTokens.SPECTRAL_STRIP_COLORS,
        )

        val centerX = outW / 2f
        val leftX = photoRect.left.toFloat()
        val rightX = photoRect.right.toFloat()
        val maxTopW = max(1f, w.toFloat())
        val texts = ArrayList<WatermarkTextRun>(6)

        // Top bar (0.200S): centered Year digits + HAPPY NEW YEAR (unchanged during Spring Festival).
        val yearFit = fitSingleString(
            text = festive.yearDigits,
            fontRole = WatermarkFontRole.SOURCE_SERIF_ITALIC,
            baseSizePx = 0.068f * s,
            baseTrackingEm = 0f,
            tabularNums = true,
            maxWidthPx = maxTopW,
            measurer = measurer,
        )
        val topSubFit = fitSingleString(
            text = "HAPPY NEW YEAR",
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0.24f,
            tabularNums = false,
            maxWidthPx = maxTopW,
            measurer = measurer,
        )
        val topGap = 0.020f * s
        val topBlockH = yearFit.capHeightPx + topGap + topSubFit.capHeightPx
        val topStartY = (top - topBlockH) / 2f
        texts.add(
            yearFit.toRun(
                anchorX = centerX,
                baselineY = topStartY + yearFit.capHeightPx,
                colorArgb = WatermarkPaletteTokens.FESTIVE_WARM_WHITE,
                align = WatermarkTextAlign.CENTER,
            ),
        )
        texts.add(
            topSubFit.toRun(
                anchorX = centerX,
                baselineY = topStartY + topBlockH,
                colorArgb = WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD,
                align = WatermarkTextAlign.CENTER,
            ),
        )

        // Centered Naini mascot overlay (height 0.160S, sits on photo bottom edge overlapping 0.030S).
        val mascotH = 0.160f * s
        val mascotW = mascotH * F3_NAINI_ASPECT_RATIO
        val mascotTop = photoRect.bottom.toFloat() - 0.030f * s
        val mascotOverlay = WatermarkMascotOverlay(
            assetPath = WatermarkAssetCache.F3_NAINI_ASSET,
            left = centerX - mascotW / 2f,
            top = mascotTop,
            right = centerX + mascotW / 2f,
            bottom = mascotTop + mascotH,
        )

        // Bottom bar (0.190S): constrain both left & right columns strictly outside mascot clearance.
        val barTop = photoRect.bottom.toFloat()
        val contentBottom = outH - stripH
        val mascotClearance = 0.022f * s
        val leftMaxW = max(1f, (mascotOverlay.left - mascotClearance) - leftX)
        val rightMaxW = max(1f, rightX - (mascotOverlay.right + mascotClearance))

        // Bottom-left: "新 春 快 乐" (0.028S warm white) + "<ChineseYear> · 喜乐相随" (0.016S light gold).
        val left1 = fitSingleString(
            text = "新 春 快 乐",
            fontRole = WatermarkFontRole.MANROPE_SEMIBOLD,
            baseSizePx = 0.028f * s,
            baseTrackingEm = 0f,
            tabularNums = false,
            maxWidthPx = leftMaxW,
            measurer = measurer,
        )
        val left2 = fitSingleString(
            text = "${festive.chineseYear} · 喜乐相随",
            fontRole = WatermarkFontRole.MANROPE_REGULAR,
            baseSizePx = 0.016f * s,
            baseTrackingEm = 0f,
            tabularNums = false,
            maxWidthPx = leftMaxW,
            measurer = measurer,
        )
        val (lb1, lb2) = opticalBaselines(
            barTop = barTop,
            barBottom = contentBottom,
            line1Cap = left1.capHeightPx,
            line2Cap = left2.capHeightPx,
            baselineStep = 0.042f * s,
        )
        texts.add(left1.toRun(leftX, lb1!!, WatermarkPaletteTokens.FESTIVE_WARM_WHITE, WatermarkTextAlign.LEFT))
        texts.add(left2.toRun(leftX, lb2!!, WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD, WatermarkTextAlign.LEFT))

        // Bottom-right: VORA (wide-tracked antique gold) + No.<frame> (when enabled & present).
        val right1 = fitSingleString(
            text = WatermarkMetadataFormatter.WORDMARK_TEXT,
            fontRole = WatermarkFontRole.MANROPE_SEMIBOLD,
            baseSizePx = 0.026f * s,
            baseTrackingEm = 0.26f,
            tabularNums = false,
            maxWidthPx = rightMaxW,
            measurer = measurer,
        )
        val frameNum = if (config.isEnabled(WatermarkField.FRAME_NUMBER)) f.frameNumber else null
        val right2 = frameNum?.let { num ->
            fitSingleString(
                text = "No.$num",
                fontRole = WatermarkFontRole.IBM_PLEX_MONO_REGULAR,
                baseSizePx = 0.016f * s,
                baseTrackingEm = 0.04f,
                tabularNums = true,
                maxWidthPx = rightMaxW,
                measurer = measurer,
            )
        }
        val (rb1, rb2) = opticalBaselines(
            barTop = barTop,
            barBottom = contentBottom,
            line1Cap = right1.capHeightPx,
            line2Cap = right2?.capHeightPx,
            baselineStep = 0.042f * s,
        )
        texts.add(
            right1.toRun(
                rightX,
                rb1!!,
                WatermarkPaletteTokens.FESTIVE_ANTIQUE_GOLD_ON_RED,
                WatermarkTextAlign.RIGHT,
            ),
        )
        right2?.let {
            texts.add(it.toRun(rightX, rb2!!, WatermarkPaletteTokens.FESTIVE_LIGHT_GOLD, WatermarkTextAlign.RIGHT))
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.F3_FESTIVE_NAINI,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.FESTIVE_CRIMSON,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
            mascotOverlay = mascotOverlay,
            bottomSpectrumStrip = spectrumStrip,
            texts = texts,
            omittedFields = emptySet(),
        )
    }

    private const val F1_GRAIN_RING_SEED: Long = 0x564F5241_4631L
    private const val F2_GRAIN_RING_SEED: Long = 0x564F5241_4632L
    // Intrinsic aspect ratio of assets/奶泥羊年节日装.webp (857 x 1393).
    private const val F3_NAINI_ASPECT_RATIO: Float = 857f / 1393f

    // --- Class A1: Classic Paper Split ---

    private fun layoutA1Split(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        primaryColor: Int,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.038f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.125f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.046f * s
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
            if (showWordmark) measureSpec(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.MANROPE_SEMIBOLD, 0.027f * s, 0.22f, false, 1f, measurer).measuredWidthPx else 0f,
            parToks.takeIf { it.isNotEmpty() }?.let {
                measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx + dotReserve
            } ?: 0f,
        )
        val (leftMax, rightMax) = allocateSplitBudgets(totalUsable, minGap, leftNat, rightNat)

        val left1 = fitTokens(primToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, leftMax, measurer)
        val left2 = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, leftMax, measurer)
        val right1 = if (showWordmark) {
            fitSingleString(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.MANROPE_SEMIBOLD, 0.027f * s, 0.22f, false, rightMax, measurer)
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
            texts.add(it.toRun(insetX, lb1!!, primaryColor, WatermarkTextAlign.LEFT))
        }
        left2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
        }
        val rightX = outW - insetX
        right1?.let {
            // VORA wordmark on white-border paper is fixed in brand antique gold (#A67C2E).
            texts.add(it.toRun(rightX, rb1!!, WatermarkPaletteTokens.ANTIQUE_GOLD, WatermarkTextAlign.RIGHT))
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
            photoCornerRadiusPx = 0f,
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
        primaryColor: Int,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.038f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.130f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.046f * s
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
        val texts = ArrayList<WatermarkTextRun>(3)
        val omitted = LinkedHashSet<WatermarkField>()
        line1?.let {
            // VORA wordmark on white-border paper is fixed in brand antique gold (#A67C2E).
            texts.add(it.toRun(centerX, b1!!, WatermarkPaletteTokens.ANTIQUE_GOLD, WatermarkTextAlign.CENTER))
        }
        line2?.let { fitted ->
            omitted.addAll(fitted.omitted)
            val baseline = b2!!
            val primTokens = fitted.survivingTokens.takeWhile { it.field in PRIMARY_SLOT_FIELDS }
            val restTokens = fitted.survivingTokens.drop(primTokens.size)
            val primStr = primTokens.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { it.text }
            val restStr = restTokens.joinToString(WatermarkMetadataFormatter.SLOT_SEPARATOR) { it.text }
            when {
                primStr.isEmpty() -> {
                    texts.add(fitted.toRun(centerX, baseline, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.CENTER))
                }
                restStr.isEmpty() -> {
                    val primLine = measureSpec(primStr, WatermarkFontRole.MANROPE_SEMIBOLD, fitted.textSizePx, 0f, false, 1f, measurer)
                    val scale = if (primLine.measuredWidthPx > maxLineW) maxLineW / primLine.measuredWidthPx else 1f
                    val scaled = if (scale < 1f) measureSpec(primStr, WatermarkFontRole.MANROPE_SEMIBOLD, fitted.textSizePx, 0f, false, scale, measurer) else primLine
                    texts.add(scaled.toRun(centerX, baseline, primaryColor, WatermarkTextAlign.CENTER))
                }
                else -> {
                    // Render primary tokens in selected primaryColor (SemiBold) and params/secondary in INK_SECONDARY (Regular)
                    // on the same centered baseline so silver-gray still keeps clear typographic hierarchy.
                    val restRunStr = "${WatermarkMetadataFormatter.SLOT_SEPARATOR}$restStr"
                    val baseSize = fitted.textSizePx / (if (fitted.cjkFallback) CJK_SIZE_MULTIPLIER else 1f)
                    var primLine = measureSpec(primStr, WatermarkFontRole.MANROPE_SEMIBOLD, baseSize, 0f, false, 1f, measurer)
                    var restLine = measureSpec(restRunStr, WatermarkFontRole.MANROPE_REGULAR, baseSize, 0f, true, 1f, measurer)
                    val combinedW = primLine.measuredWidthPx + restLine.measuredWidthPx
                    if (combinedW > maxLineW && combinedW > 0f) {
                        val fixScale = (maxLineW / combinedW).coerceIn(0.45f, 1f)
                        primLine = measureSpec(primStr, WatermarkFontRole.MANROPE_SEMIBOLD, baseSize, 0f, false, fixScale, measurer)
                        restLine = measureSpec(restRunStr, WatermarkFontRole.MANROPE_REGULAR, baseSize, 0f, true, fixScale, measurer)
                    }
                    val totalW = primLine.measuredWidthPx + restLine.measuredWidthPx
                    val startX = centerX - totalW / 2f
                    texts.add(primLine.toRun(startX, baseline, primaryColor, WatermarkTextAlign.LEFT))
                    texts.add(restLine.toRun(startX + primLine.measuredWidthPx, baseline, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
                }
            }
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.A2_CENTER,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.PAPER_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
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
        primaryColor: Int,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val showWordmark = config.isEnabled(WatermarkField.WORDMARK)
        val side = max(1, (0.038f * s).roundToInt())
        // Collapse top border back to 0.038S when VORA wordmark is unchecked.
        val top = max(1, ((if (showWordmark) 0.070f else 0.038f) * s).roundToInt())
        val bottom = max(1, (0.125f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.046f * s
        val totalUsable = outW - 2f * insetX
        val minGap = 0.028f * s
        val lineStep = 0.038f * s

        val texts = ArrayList<WatermarkTextRun>(4)
        val omitted = LinkedHashSet<WatermarkField>()

        if (showWordmark) {
            val wm = fitSingleString(
                WatermarkMetadataFormatter.WORDMARK_TEXT,
                WatermarkFontRole.MANROPE_SEMIBOLD,
                0.026f * s,
                0.22f,
                false,
                totalUsable,
                measurer,
            )
            val wmBaseline = top / 2f + wm.capHeightPx / 2f
            // VORA wordmark on white-border paper is fixed in brand antique gold (#A67C2E).
            texts.add(wm.toRun(outW / 2f, wmBaseline, WatermarkPaletteTokens.ANTIQUE_GOLD, WatermarkTextAlign.CENTER))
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
            texts.add(it.toRun(insetX, lb1!!, primaryColor, WatermarkTextAlign.LEFT))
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
            photoCornerRadiusPx = 0f,
            texts = texts,
            omittedFields = omitted,
        )
    }

    // --- Class A4: Classic Paper Polaroid (warm white #FBF8F1, 0.065S sides/top, fixed 0.270S bottom) ---

    private fun layoutA4Polaroid(
        w: Int,
        h: Int,
        s: Float,
        cropRect: BorderRect,
        config: WatermarkConfig,
        f: FormattedWatermarkFields,
        primaryColor: Int,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.065f * s).roundToInt())
        val top = side
        // Polaroid keeps its signature 0.270S bottom border even when all text fields are disabled.
        val bottom = max(1, (0.270f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        // Single centered line priority: Signature > Film Name > Date; parameters are never printed.
        val caption = when {
            config.isEnabled(WatermarkField.SIGNATURE) && !f.signature.isNullOrBlank() -> f.signature
            config.isEnabled(WatermarkField.FILM_NAME) && !f.filmName.isNullOrBlank() -> f.filmName
            config.isEnabled(WatermarkField.DATE) && !f.date.isNullOrBlank() -> f.date
            else -> null
        }

        val texts = ArrayList<WatermarkTextRun>(1)
        if (caption != null) {
            val maxLineW = max(1f, w.toFloat())
            // Caveat 500 0.034S; CJK automatically falls back to system font with letterSpacing=0 & size*0.96.
            val fitted = fitSingleString(
                text = caption,
                fontRole = WatermarkFontRole.CAVEAT_MEDIUM,
                baseSizePx = 0.034f * s,
                baseTrackingEm = 0f,
                tabularNums = false,
                maxWidthPx = maxLineW,
                measurer = measurer,
            )
            val barCenterY = (photoRect.bottom + outH) / 2f
            val baselineY = barCenterY + fitted.capHeightPx / 2f
            texts.add(fitted.toRun(outW / 2f, baselineY, primaryColor, WatermarkTextAlign.CENTER))
        }

        return WatermarkLayout(
            templateId = WatermarkTemplateId.A4_POLAROID,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.POLAROID_WARM_WHITE,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
            texts = texts,
            omittedFields = emptySet(),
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
        primaryColor: Int,
        isBar: Boolean,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        val side = max(1, (0.038f * s).roundToInt())
        val top = side
        val bottom = max(1, (0.125f * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.046f * s
        val totalUsable = outW - 2f * insetX
        val minGap = 0.028f * s
        val lineStep = 0.038f * s
        val rightX = outW - insetX

        val showPalette = config.isEnabled(WatermarkField.PALETTE) && analysis.palette.isNotEmpty()
        val showWordmark = config.isEnabled(WatermarkField.WORDMARK)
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
        val wmNat = if (showWordmark) {
            measureSpec(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.MANROPE_SEMIBOLD, 0.022f * s, 0.22f, false, 1f, measurer).measuredWidthPx
        } else 0f
        val parNat = parToks.takeIf { it.isNotEmpty() }?.let {
            measureSpec(it.joinToString(WatermarkMetadataFormatter.PARAM_SEPARATOR) { t -> t.text }, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, 1f, measurer).measuredWidthPx
        } ?: 0f
        val rightNat = max(wmNat, max(paletteWidth, parNat))
        val (rawLeftMax, rightMax) = allocateSplitBudgets(totalUsable, minGap, leftNat, rightNat)

        val rightWm = if (showWordmark) {
            fitSingleString(WatermarkMetadataFormatter.WORDMARK_TEXT, WatermarkFontRole.MANROPE_SEMIBOLD, 0.022f * s, 0.22f, false, rightMax, measurer)
        } else null
        val rightPar = fitTokens(parToks, WatermarkMetadataFormatter.PARAM_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, rightMax, measurer)

        // Ensure left text never collides with fixed-width palette decoration or right wordmark.
        val rightFixedExtent = max(paletteWidth, rightWm?.measuredWidthPx ?: 0f)
        val leftMax = min(rawLeftMax, max(1f, totalUsable - minGap - rightFixedExtent))
        val left1 = fitTokens(primToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_SEMIBOLD, 0.024f * s, 0f, false, leftMax, measurer)
        val left2 = fitTokens(secToks, WatermarkMetadataFormatter.SLOT_SEPARATOR, WatermarkFontRole.MANROPE_REGULAR, 0.017f * s, 0f, true, leftMax, measurer)

        val barTop = photoRect.bottom.toFloat()
        val barBottom = outH.toFloat()
        val barCenterY = (barTop + barBottom) / 2f
        val (lb1, lb2) = opticalBaselines(barTop, barBottom, left1?.capHeightPx, left2?.capHeightPx, lineStep)

        val texts = ArrayList<WatermarkTextRun>(4)
        val circles = ArrayList<WatermarkCircle>(5)
        var paletteBar: WatermarkPaletteBar? = null
        val omitted = LinkedHashSet<WatermarkField>()

        left1?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb1!!, primaryColor, WatermarkTextAlign.LEFT))
        }
        left2?.let {
            omitted.addAll(it.omitted)
            texts.add(it.toRun(insetX, lb2!!, WatermarkPaletteTokens.INK_SECONDARY, WatermarkTextAlign.LEFT))
        }

        // Right column: optional VORA wordmark (above) + optional palette decoration + optional param line,
        // optically vertically centered as one cohesive group inside the 0.125S bottom bar.
        val gapWmToPalette = if (rightPar != null) 0.013f * s else 0.015f * s
        val gapPaletteToParam = if (rightWm != null) 0.014f * s else 0.017f * s
        val gapWmToParam = 0.017f * s

        var wmBaselineY: Float? = null
        var paletteTopY: Float? = null
        var paramBaselineY: Float? = null

        val itemsCount = (if (rightWm != null) 1 else 0) + (if (showPalette) 1 else 0) + (if (rightPar != null) 1 else 0)
        if (itemsCount > 0) {
            val totalH = when {
                rightWm != null && showPalette && rightPar != null ->
                    rightWm.capHeightPx + gapWmToPalette + paletteHeight + gapPaletteToParam + rightPar.capHeightPx
                rightWm != null && showPalette ->
                    rightWm.capHeightPx + gapWmToPalette + paletteHeight
                rightWm != null && rightPar != null ->
                    rightWm.capHeightPx + gapWmToParam + rightPar.capHeightPx
                showPalette && rightPar != null ->
                    paletteHeight + gapPaletteToParam + rightPar.capHeightPx
                rightWm != null -> rightWm.capHeightPx
                showPalette -> paletteHeight
                else -> rightPar!!.capHeightPx
            }
            var cursorY = barCenterY - totalH / 2f
            if (rightWm != null) {
                wmBaselineY = cursorY + rightWm.capHeightPx
                cursorY += rightWm.capHeightPx + when {
                    showPalette -> gapWmToPalette
                    rightPar != null -> gapWmToParam
                    else -> 0f
                }
            }
            if (showPalette) {
                paletteTopY = cursorY
                cursorY += paletteHeight + if (rightPar != null) gapPaletteToParam else 0f
            }
            if (rightPar != null) {
                paramBaselineY = cursorY + rightPar.capHeightPx
            }
        }

        if (rightWm != null && wmBaselineY != null) {
            // White-border VORA wordmark uses upright Manrope SemiBold in fixed brand antique gold (#A67C2E).
            texts.add(rightWm.toRun(rightX, wmBaselineY, WatermarkPaletteTokens.ANTIQUE_GOLD, WatermarkTextAlign.RIGHT))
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
            photoCornerRadiusPx = 0f,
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
        primaryColor: Int,
        measurer: WatermarkTextMeasurer,
    ): WatermarkLayout {
        // Signature priority: user signature (if enabled & non-blank) -> film name (if enabled & non-blank).
        val signatureText = when {
            config.isEnabled(WatermarkField.SIGNATURE) && !f.signature.isNullOrBlank() -> f.signature
            config.isEnabled(WatermarkField.FILM_NAME) && !f.filmName.isNullOrBlank() -> f.filmName
            else -> null
        }

        val side = max(1, (0.038f * s).roundToInt())
        val top = side
        // Collapse bottom bar to 0.125S when both signature and film name are absent/unchecked.
        val bottom = max(1, ((if (signatureText != null) 0.150f else 0.125f) * s).roundToInt())
        val outW = w + 2 * side
        val outH = h + top + bottom
        val photoRect = BorderRect(side, top, side + w, top + h)

        val insetX = 0.046f * s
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
            texts.add(sigFitted.toRun(centerX, sigBaselineY, primaryColor, WatermarkTextAlign.CENTER))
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
            photoCornerRadiusPx = 0f,
            lines = lines,
            texts = texts,
            omittedFields = emptySet(),
        )
    }

    // --- Class D1: Darkroom Medium Format (matte black, pure straight edges, no notches/sprocket holes) ---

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

        return WatermarkLayout(
            templateId = WatermarkTemplateId.D1_MEDIUM_FORMAT,
            outWidth = outW,
            outHeight = outH,
            sourceCropRect = cropRect,
            photoRect = photoRect,
            backgroundArgb = WatermarkPaletteTokens.DARKROOM_BLACK,
            hasFrameBackground = true,
            photoCornerRadiusPx = 0f,
            notches = emptyList(),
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
