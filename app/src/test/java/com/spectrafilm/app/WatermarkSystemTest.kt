/*
 * Spektrafilm for Android — comprehensive unit tests for Vora Watermark System v1. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app.watermark

import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class WatermarkSystemTest {

    // --- 1. Parameter validation & formatting ---

    @Test
    fun isoRangeValidationIntercepts65535AndOutOfBounds() {
        assertNull(WatermarkMetadataFormatter.validIso(null))
        assertNull(WatermarkMetadataFormatter.validIso(0))
        assertNull(WatermarkMetadataFormatter.validIso(24))
        assertEquals(25, WatermarkMetadataFormatter.validIso(25))
        assertEquals(100, WatermarkMetadataFormatter.validIso(100))
        assertEquals(6400, WatermarkMetadataFormatter.validIso(6400))
        // Explicit UINT16 overflow sentinel interception
        assertNull(WatermarkMetadataFormatter.validIso(65535))
        assertEquals(102400, WatermarkMetadataFormatter.validIso(102400))
        assertNull(WatermarkMetadataFormatter.validIso(102401))
    }

    @Test
    fun apertureFocalShutterDateFormattingMatchesSpec() {
        // Aperture: 0.7..64, integer omits .0
        assertNull(WatermarkMetadataFormatter.formatApertureNumber(0.5))
        assertEquals("0.7", WatermarkMetadataFormatter.formatApertureNumber(0.7))
        assertEquals("1.8", WatermarkMetadataFormatter.formatApertureNumber(1.8))
        assertEquals("2", WatermarkMetadataFormatter.formatApertureNumber(2.0))
        assertEquals("11", WatermarkMetadataFormatter.formatApertureNumber(11.0))
        assertEquals("64", WatermarkMetadataFormatter.formatApertureNumber(64.0))
        assertNull(WatermarkMetadataFormatter.formatApertureNumber(65.0))

        // Focal: prefers equiv 35mm integer, falls back to actual integer, 8..1200mm
        assertEquals(23, WatermarkMetadataFormatter.validFocalMm(23, 6.8))
        assertEquals(50, WatermarkMetadataFormatter.validFocalMm(null, 50.2))
        assertEquals(35, WatermarkMetadataFormatter.validFocalMm(0, 35.0))
        assertNull(WatermarkMetadataFormatter.validFocalMm(7, 4.2))
        assertNull(WatermarkMetadataFormatter.validFocalMm(1201, null))

        // Shutter: 1/16000..60s, <1s standard fractions, >=1s "2" / "2.5"
        assertNull(WatermarkMetadataFormatter.formatShutterNumber(1.0 / 32000.0))
        assertEquals("1/16000", WatermarkMetadataFormatter.formatShutterNumber(1.0 / 16000.0))
        assertEquals("1/250", WatermarkMetadataFormatter.formatShutterNumber(0.004))
        assertEquals("1/2", WatermarkMetadataFormatter.formatShutterNumber(0.5))
        assertEquals("2", WatermarkMetadataFormatter.formatShutterNumber(2.0))
        assertEquals("2.5", WatermarkMetadataFormatter.formatShutterNumber(2.5))
        assertEquals("60", WatermarkMetadataFormatter.formatShutterNumber(60.0))
        assertNull(WatermarkMetadataFormatter.formatShutterNumber(61.0))

        // Date & Time
        val (d, t) = WatermarkMetadataFormatter.parseDateAndTime("2026:12:29 15:32:08")
        assertEquals("2026.12.29", d)
        assertEquals("15:32", t)
        assertEquals(null to null, WatermarkMetadataFormatter.parseDateAndTime("0000:00:00 00:00:00"))
    }

    @Test
    fun exifTagsMapFormatsCleanlyWithoutPlaceholders() {
        val tags = mapOf(
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM to "23",
            ExifInterface.TAG_FOCAL_LENGTH to "680/100",
            ExifInterface.TAG_F_NUMBER to "18/10",
            ExifInterface.TAG_EXPOSURE_TIME to "0.004",
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY to "100",
            ExifInterface.TAG_DATETIME_ORIGINAL to "2026:12:29 15:32:00",
        )
        val meta = WatermarkMetadataFormatter.fromExifTags(tags, "Classic Chrome 400", lightboxFrameNumber = 7)
        val formatted = WatermarkMetadataFormatter.format(meta, WatermarkConfig.DEFAULT)
        assertEquals("23mm", formatted.focal)
        assertEquals("f/1.8", formatted.aperture)
        assertEquals("1/250s", formatted.shutter)
        assertEquals("ISO 100", formatted.iso)
        assertEquals("2026.12.29", formatted.date)
        assertEquals("15:32", formatted.time)
        assertEquals("07", formatted.frameNumber)

        // Missing EXIF + ISO 65535 produces nulls (never "--")
        val broken = WatermarkMetadataFormatter.fromExifTags(
            mapOf(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY to "65535"),
            filmName = null,
            lightboxFrameNumber = null,
        )
        val brokenFmt = WatermarkMetadataFormatter.format(broken, WatermarkConfig.DEFAULT)
        assertNull(brokenFmt.iso)
        assertNull(brokenFmt.focal)
        assertNull(brokenFmt.aperture)
        assertNull(brokenFmt.shutter)
        assertNull(brokenFmt.date)
        assertNull(brokenFmt.frameNumber)
    }

    // --- 2. MedianCut determinism & Class E luminance ---

    @Test
    fun medianCutPaletteIsDeterministicAndSortedBrightestToDarkest() {
        val w = 120
        val h = 80
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x < 24 -> 0xFFF4E6C8.toInt()
                x < 48 -> 0xFFC98A3D.toInt()
                x < 72 -> 0xFF4C7A68.toInt()
                x < 96 -> 0xFF2C4257.toInt()
                else -> 0xFF151412.toInt() + ((y % 4) shl 8)
            }
        }
        val run1 = WatermarkColorAnalyzer.extractPaletteMedianCut(pixels, 5)
        val run2 = WatermarkColorAnalyzer.extractPaletteMedianCut(pixels.copyOf(), 5)
        assertEquals(5, run1.size)
        assertEquals("MedianCut must be 100% deterministic", run1, run2)

        for (i in 0 until run1.lastIndex) {
            val l1 = WatermarkColorAnalyzer.perceivedLuminance255(run1[i])
            val l2 = WatermarkColorAnalyzer.perceivedLuminance255(run1[i + 1])
            assertTrue("Palette must be sorted brightest to darkest: $l1 >= $l2", l1 >= l2 - 1e-6)
        }
    }

    @Test
    fun medianCutHandlesFlatUniformImageGracefully() {
        val flat = IntArray(40 * 40) { 0xFF808080.toInt() }
        val palette = WatermarkColorAnalyzer.extractPaletteMedianCut(flat, 5)
        assertEquals(5, palette.size)
        assertTrue(palette.all { it == 0xFF808080.toInt() })
    }

    @Test
    fun bottomStripLuminanceSelectsAdaptiveContrastAndScrim() {
        val bright = IntArray(120 * 90) { 0xFFF2F0EA.toInt() }
        val brightAnalysis = WatermarkColorAnalyzer.analyzePixels(bright, 120, 90)
        assertTrue("Bright bottom strip should use dark ink text", brightAnalysis.useDarkOverlayText)
        assertFalse("Bright uniform bottom strip needs no scrim", brightAnalysis.needsOverlayScrim)

        val dark = IntArray(120 * 90) { 0xFF101214.toInt() }
        val darkAnalysis = WatermarkColorAnalyzer.analyzePixels(dark, 120, 90)
        assertFalse("Dark bottom strip should use light text", darkAnalysis.useDarkOverlayText)
        assertFalse("Dark uniform bottom strip needs no scrim", darkAnalysis.needsOverlayScrim)

        val mid = IntArray(120 * 90) { 0xFF7D7B76.toInt() }
        val midAnalysis = WatermarkColorAnalyzer.analyzePixels(mid, 120, 90)
        assertFalse("Mid-tone strip should use light text", midAnalysis.useDarkOverlayText)
        assertTrue("Mid-tone strip with low contrast must enable 0->0.28 scrim", midAnalysis.needsOverlayScrim)
    }

    // --- 3. Pure layout engine & all 3 hard constraints ---

    private fun sampleMeta(
        film: String? = "Warm Negative 200",
        frameNum: Int? = 12,
        iso: Int? = 100,
    ) = WatermarkPhotoMetadata(
        filmName = film,
        dateTimeRaw = "2026:12:29 15:32:00",
        equivFocalLength35mm = 23,
        aperture = 1.8,
        exposureTimeSec = 0.004,
        iso = iso,
        cameraModel = "Vora Digital M1",
        lensModel = "23mm f/1.8 Prime",
        exifLocationText = "Shanghai Bund Riverside",
        lightboxFrameNumber = frameNum,
    )

    @Test
    fun a1SplitIncludesAmberDotWiderMarginsSquareCornersAndAntiqueGoldWordmark() {
        val meta = sampleMeta()
        val s = 1000f
        val layoutWithParams = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig.DEFAULT, meta)!!
        // Wide borders: 0.038S side/top, 0.125S bottom, 0.046S text inset, 0 corner radius
        assertEquals((0.038f * s).roundToInt(), layoutWithParams.photoRect.left)
        assertEquals((0.038f * s).roundToInt(), layoutWithParams.photoRect.top)
        assertEquals((0.125f * s).roundToInt(), layoutWithParams.outHeight - layoutWithParams.photoRect.bottom)
        assertEquals(0f, layoutWithParams.photoCornerRadiusPx, 1e-5f)
        val primaryRun = layoutWithParams.texts.first { it.text == "Warm Negative 200" }
        assertEquals(0.046f * s, primaryRun.anchorX, 1e-3f)
        assertEquals(WatermarkPaletteTokens.INK_PRIMARY, primaryRun.colorArgb)

        assertEquals(1, layoutWithParams.circles.size)
        assertEquals(WatermarkPaletteTokens.AMBER_DOT, layoutWithParams.circles.first().colorArgb)
        assertTrue(layoutWithParams.texts.any { it.text == "23mm  f/1.8  1/250s  ISO 100" && it.tabularNums })
        val wordmarkRun = layoutWithParams.texts.first {
            it.text == "VORA" && it.fontRole == WatermarkFontRole.MANROPE_SEMIBOLD
        }
        assertEquals(
            "White-border VORA wordmark must use fixed brand antique gold #A67C2E",
            WatermarkPaletteTokens.ANTIQUE_GOLD,
            wordmarkRun.colorArgb,
        )

        val noParamsConfig = WatermarkConfig.DEFAULT.copy(
            enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.DATE, WatermarkField.WORDMARK),
        )
        val layoutNoParams = WatermarkLayoutEngine.layout(1500, 1000, noParamsConfig, meta)!!
        assertTrue("Amber dot must hide when param row is hidden", layoutNoParams.circles.isEmpty())
    }

    @Test
    fun allBuiltInTemplatesUseZeroPhotoCornerRadius() {
        val meta = sampleMeta()
        for (tpl in WatermarkTemplateId.BUILT_IN_STYLES) {
            val layout = WatermarkLayoutEngine.layout(
                1500, 1000,
                WatermarkConfig(templateId = tpl),
                meta,
            )!!
            assertEquals("Photo corner radius must be 0 for $tpl", 0f, layout.photoCornerRadiusPx, 1e-5f)
            val spec = WatermarkBuiltInSpecs.specFor(tpl)!!
            assertEquals("Spec corner radius must be 0 for $tpl", 0f, spec.geometry.photoCornerRadiusRatio, 1e-5f)
        }
    }

    @Test
    fun a3TopWordmarkCollapsesTopBorderWhenWordmarkDisabled() {
        val meta = sampleMeta()
        val s = 1000f
        val withMark = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A3_TOP_WORDMARK),
            meta,
        )!!
        assertEquals((0.038f * s).roundToInt(), withMark.photoRect.left)
        assertEquals((0.070f * s).roundToInt(), withMark.photoRect.top)
        assertEquals((0.125f * s).roundToInt(), withMark.outHeight - withMark.photoRect.bottom)
        val wmRun = withMark.texts.first { it.text == "VORA" }
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, wmRun.colorArgb)

        val withoutMark = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A3_TOP_WORDMARK).toggleField(WatermarkField.WORDMARK),
            meta,
        )!!
        assertEquals(
            "A3 top border must collapse to 0.038S when VORA wordmark is unchecked",
            (0.038f * s).roundToInt(),
            withoutMark.photoRect.top,
        )
        assertFalse(withoutMark.texts.any { it.text == "VORA" })
    }

    @Test
    fun a4PolaroidGeometryPriorityCjkFallbackFixedBottomAndIndependent1x1Crop() {
        val s = 1000f
        val meta = sampleMeta()

        // 1. Default: Film name shown (signature unchecked), warm white paper, 0.065S / 0.270S, 0 corner radius, no params
        val defaultA4 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A4_POLAROID),
            meta,
        )!!
        assertEquals(WatermarkPaletteTokens.POLAROID_WARM_WHITE, defaultA4.backgroundArgb)
        assertEquals((0.065f * s).roundToInt(), defaultA4.photoRect.left)
        assertEquals((0.065f * s).roundToInt(), defaultA4.photoRect.top)
        assertEquals((0.270f * s).roundToInt(), defaultA4.outHeight - defaultA4.photoRect.bottom)
        assertEquals(0f, defaultA4.photoCornerRadiusPx, 1e-5f)
        assertEquals(1500, defaultA4.sourceCropRect.width)
        assertEquals(1000, defaultA4.sourceCropRect.height)
        assertEquals(1, defaultA4.texts.size)
        assertEquals("Warm Negative 200", defaultA4.texts.first().text)
        assertEquals(WatermarkFontRole.CAVEAT_MEDIUM, defaultA4.texts.first().fontRole)
        assertEquals(0.034f * s, defaultA4.texts.first().textSizePx, 0.5f)
        assertFalse("Params must never print on A4", defaultA4.texts.any { it.text.contains("mm") || it.text.contains("ISO") })

        // 2. Signature priority over film name + CJK fallback (letterSpacing=0, size * 0.96)
        val sigA4 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                templateId = WatermarkTemplateId.A4_POLAROID,
                enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
                signature = "林熙哲手作",
                textColor = WatermarkTextColorOption.ANTIQUE_GOLD,
            ),
            meta,
        )!!
        assertEquals(1, sigA4.texts.size)
        val sigRun = sigA4.texts.first()
        assertEquals("林熙哲手作", sigRun.text)
        assertTrue("Chinese caption on A4 must trigger CJK system font fallback", sigRun.cjkFallback)
        assertEquals(0f, sigRun.letterSpacingEm, 1e-5f)
        assertEquals(0.034f * s * 0.96f, sigRun.textSizePx, 0.5f)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, sigRun.colorArgb)

        // 3. Date fallback when signature & film are disabled
        val dateOnlyA4 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                templateId = WatermarkTemplateId.A4_POLAROID,
                enabledFields = setOf(WatermarkField.DATE, WatermarkField.ISO),
            ),
            meta,
        )!!
        assertEquals(1, dateOnlyA4.texts.size)
        assertEquals("2026.12.29", dateOnlyA4.texts.first().text)

        // 4. All three disabled -> empty text, 0.270S bottom border MUST NOT collapse
        val emptyA4 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                templateId = WatermarkTemplateId.A4_POLAROID,
                enabledFields = setOf(WatermarkField.ISO, WatermarkField.APERTURE),
            ),
            meta,
        )!!
        assertTrue(emptyA4.texts.isEmpty())
        assertEquals(
            "A4 Polaroid must keep 0.270S bottom border even when all captions are off",
            (0.270f * s).roundToInt(),
            emptyA4.outHeight - emptyA4.photoRect.bottom,
        )

        // 5. Optional 1:1 center crop independent of D1 crop
        val croppedA4 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                templateId = WatermarkTemplateId.A4_POLAROID,
                d1Crop = D1AspectCrop.RECT_6X7,
                a4Crop = A4AspectCrop.SQUARE_1X1,
            ),
            meta,
        )!!
        assertEquals(1000, croppedA4.sourceCropRect.width)
        assertEquals(1000, croppedA4.sourceCropRect.height)
        assertEquals(250, croppedA4.sourceCropRect.left)
        assertEquals(0, croppedA4.sourceCropRect.top)
    }

    @Test
    fun textColorAppliesToPrimaryC1SignatureAndA4WhileWordmarkAndSecondaryStayFixed() {
        val meta = sampleMeta()
        val warmSampled = WatermarkColorAnalyzer.darkenForPaperInk(0xFFE9A15A.toInt())
        val analysis = WatermarkPhotoAnalysis.FALLBACK.copy(sampledTextColor = warmSampled)

        // Silver gray on A1: primary turns silver gray, secondary/params stay INK_SECONDARY, VORA stays ANTIQUE_GOLD, dot stays AMBER_DOT
        val a1Silver = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A1_SPLIT, textColor = WatermarkTextColorOption.SILVER_GRAY),
            meta,
            analysis,
        )!!
        assertEquals(WatermarkPaletteTokens.SILVER_GRAY, a1Silver.texts.first { it.text == "Warm Negative 200" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.INK_SECONDARY, a1Silver.texts.first { it.text == "2026.12.29" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.INK_SECONDARY, a1Silver.texts.first { it.text.contains("ISO 100") }.colorArgb)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, a1Silver.texts.first { it.text == "VORA" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.AMBER_DOT, a1Silver.circles.first().colorArgb)

        // Photo sampled on A1: primary uses darkened sampled colour, VORA STILL fixed ANTIQUE_GOLD
        val a1Sampled = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A1_SPLIT, textColor = WatermarkTextColorOption.PHOTO_SAMPLED),
            meta,
            analysis,
        )!!
        assertEquals(warmSampled, a1Sampled.texts.first { it.text == "Warm Negative 200" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, a1Sampled.texts.first { it.text == "VORA" }.colorArgb)

        // A2 centered: VORA stays ANTIQUE_GOLD, primary part uses chosen colour, params/date stay INK_SECONDARY
        val a2Gold = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A2_CENTER, textColor = WatermarkTextColorOption.ANTIQUE_GOLD),
            meta,
            analysis,
        )!!
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, a2Gold.texts.first { it.text == "VORA" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, a2Gold.texts.first { it.text.contains("Warm Negative 200") }.colorArgb)
        assertEquals(WatermarkPaletteTokens.INK_SECONDARY, a2Gold.texts.first { it.text.contains("ISO 100") }.colorArgb)

        // C1 signature: signature uses chosen colour, param values & labels unchanged
        val c1Sampled = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
                enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
                signature = "Alex Lin",
                textColor = WatermarkTextColorOption.PHOTO_SAMPLED,
            ),
            meta,
            analysis,
        )!!
        assertEquals(warmSampled, c1Sampled.texts.first { it.text == "Alex Lin" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.INK_PRIMARY, c1Sampled.texts.first { it.text == "100" }.colorArgb)
        assertEquals(WatermarkPaletteTokens.INK_SECONDARY, c1Sampled.texts.first { it.text == "ISO" }.colorArgb)

        // D1 & E1 ignore user textColor selection
        val d1 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, textColor = WatermarkTextColorOption.SILVER_GRAY),
            meta,
            analysis,
        )!!
        assertEquals(WatermarkPaletteTokens.DARKROOM_AMBER, d1.texts.first { it.text.contains("VORA") }.colorArgb)

        val e1Dark = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.E1_OVERLAY_LEFT, textColor = WatermarkTextColorOption.ANTIQUE_GOLD),
            meta,
            WatermarkPhotoAnalysis.FALLBACK.copy(useDarkOverlayText = false),
        )!!
        assertEquals(WatermarkPaletteTokens.OVERLAY_LIGHT_PRIMARY, e1Dark.texts.first().colorArgb)
    }

    @Test
    fun photoSampledColorDarkensToMaxLightnessAndFallsBackToInkBlackOnMonochrome() {
        // Vivid bright sky/gold photo -> extracted colour must be chromatic and darkened to L <= 0.45
        val w = 120
        val h = 80
        val brightCoral = IntArray(w * h) { 0xFFFF8C69.toInt() } // coral pink L ~ 0.71
        val coralAnalysis = WatermarkColorAnalyzer.analyzePixels(brightCoral, w, h)
        assertTrue(
            "Chromatic photo should not fall back to ink black",
            coralAnalysis.sampledTextColor != WatermarkPaletteTokens.INK_PRIMARY,
        )
        val (_, _, sampledL) = WatermarkColorAnalyzer.rgbToHsl(coralAnalysis.sampledTextColor)
        assertTrue("Sampled text colour lightness must be <= 0.45, got $sampledL", sampledL <= 0.45 + 1e-6)

        // Pure grayscale / B&W photo -> must fall back to Ink Black #1A1917
        val grayscale = IntArray(w * h) { idx ->
            val v = (idx * 7) % 256
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val grayAnalysis = WatermarkColorAnalyzer.analyzePixels(grayscale, w, h)
        assertEquals(
            "Grayscale/B&W image must fall back to Ink Black #1A1917",
            WatermarkPaletteTokens.INK_PRIMARY,
            grayAnalysis.sampledTextColor,
        )
    }

    @Test
    fun b1AndB2RenderPaletteWordmarkAlignmentAndCollapseWhenDisabled() {
        val meta = sampleMeta()
        val analysis = WatermarkPhotoAnalysis.FALLBACK
        val s = 1000f

        // B1: default has WORDMARK + PALETTE enabled -> upright antique-gold VORA sits directly above dots, right-aligned
        val b1On = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig(WatermarkTemplateId.B1_PALETTE_DOTS), meta, analysis)!!
        assertEquals(5, b1On.circles.size)
        val b1Wm = b1On.texts.first { it.text == "VORA" }
        assertEquals(WatermarkFontRole.MANROPE_SEMIBOLD, b1Wm.fontRole)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, b1Wm.colorArgb)
        assertEquals(WatermarkTextAlign.RIGHT, b1Wm.align)
        val b1RightMostDotEdge = b1On.circles.maxOf { it.cx + it.radius }
        val b1DotsTop = b1On.circles.minOf { it.cy - it.radius }
        assertEquals("B1 VORA must right-align with 5-colour dots", b1RightMostDotEdge, b1Wm.anchorX, 0.5f)
        assertTrue("B1 VORA must sit cleanly above 5-colour dots", b1Wm.baselineY < b1DotsTop)
        assertTrue("B1 VORA must stay inside 0.125S bottom bar", b1Wm.baselineY - b1Wm.textSizePx * 0.72f > b1On.photoRect.bottom)

        // B1: unchecking WORDMARK removes VORA and centers dots alone when params are also off
        val b1NoWmOnlyDots = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                WatermarkTemplateId.B1_PALETTE_DOTS,
                enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.PALETTE),
            ),
            meta, analysis,
        )!!
        assertFalse(b1NoWmOnlyDots.texts.any { it.text == "VORA" })
        val barCenterY = (b1NoWmOnlyDots.photoRect.bottom + b1NoWmOnlyDots.outHeight) / 2f
        assertEquals("B1 dots must center vertically when VORA & params are off", barCenterY, b1NoWmOnlyDots.circles.first().cy, 0.5f)

        val b1Off = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.B1_PALETTE_DOTS).toggleField(WatermarkField.PALETTE),
            meta, analysis,
        )!!
        assertTrue("B1 dots must hide when palette disabled", b1Off.circles.isEmpty())
        assertTrue("B1 VORA still renders when palette is disabled", b1Off.texts.any { it.text == "VORA" })

        // B2: default has WORDMARK + PALETTE enabled -> upright antique-gold VORA sits directly above palette bar, right-aligned
        val b2On = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig(WatermarkTemplateId.B2_PALETTE_BAR), meta, analysis)!!
        assertNotNull(b2On.paletteBar)
        assertEquals(5, b2On.paletteBar!!.colors.size)
        val b2Wm = b2On.texts.first { it.text == "VORA" }
        assertEquals(WatermarkFontRole.MANROPE_SEMIBOLD, b2Wm.fontRole)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, b2Wm.colorArgb)
        assertEquals(WatermarkTextAlign.RIGHT, b2Wm.align)
        assertEquals("B2 VORA must right-align with palette bar", b2On.paletteBar!!.right, b2Wm.anchorX, 0.5f)
        assertTrue("B2 VORA must sit cleanly above palette bar", b2Wm.baselineY < b2On.paletteBar!!.top)
        assertTrue("B2 VORA must stay inside 0.125S bottom bar", b2Wm.baselineY - b2Wm.textSizePx * 0.72f > b2On.photoRect.bottom)

        // Left text must not overlap right palette bar or wordmark even on narrow portrait with long film name
        val longMeta = meta.copy(filmName = "Ultra Long Film Stock Name Portrait Test 800T")
        val b2Narrow = WatermarkLayoutEngine.layout(
            1000, 1500,
            WatermarkConfig(WatermarkTemplateId.B2_PALETTE_BAR),
            longMeta, analysis,
        )!!
        val leftPrimary = b2Narrow.texts.first { it.align == WatermarkTextAlign.LEFT }
        val rightEdgeLeftCol = leftPrimary.anchorX + leftPrimary.measuredWidthPx
        val rightColLeftEdge = minOf(b2Narrow.paletteBar!!.left, b2Narrow.texts.first { it.text == "VORA" }.let { it.anchorX - it.measuredWidthPx })
        assertTrue("B2 left text ($rightEdgeLeftCol) must not overlap right column ($rightColLeftEdge)", rightEdgeLeftCol < rightColLeftEdge)

        // B2: unchecking WORDMARK removes VORA and centers bar alone when params are also off
        val b2NoWmOnlyBar = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(
                WatermarkTemplateId.B2_PALETTE_BAR,
                enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.PALETTE),
            ),
            meta, analysis,
        )!!
        assertFalse(b2NoWmOnlyBar.texts.any { it.text == "VORA" })
        val b2BarMidY = (b2NoWmOnlyBar.paletteBar!!.top + b2NoWmOnlyBar.paletteBar!!.bottom) / 2f
        val b2CenterY = (b2NoWmOnlyBar.photoRect.bottom + b2NoWmOnlyBar.outHeight) / 2f
        assertEquals("B2 palette bar must center vertically when VORA & params are off", b2CenterY, b2BarMidY, 0.5f)

        val b2Off = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.B2_PALETTE_BAR).toggleField(WatermarkField.PALETTE),
            meta, analysis,
        )!!
        assertNull("B2 bar must hide when palette disabled", b2Off.paletteBar)
        assertEquals((0.125f * s).roundToInt(), b2On.outHeight - b2On.photoRect.bottom)
    }

    @Test
    fun allVoraWordmarksAcrossTemplatesUseUprightNonItalicFont() {
        val meta = sampleMeta()
        val festiveCtx = FestiveWatermarkCalendar.resolveForRendering(FestiveDate(2026, 12, 29))
        for (tpl in WatermarkTemplateId.BUILT_IN_STYLES) {
            val layout = WatermarkLayoutEngine.layout(
                1500, 1000,
                WatermarkConfig(templateId = tpl),
                meta,
                festiveContext = festiveCtx,
            )!!
            val voraRuns = layout.texts.filter { it.text == "VORA" || it.text.startsWith("VORA ") || it.text.startsWith("VORA ·") }
            for (run in voraRuns) {
                assertTrue(
                    "VORA wordmark on $tpl must never use italic font, got ${run.fontRole}",
                    run.fontRole != WatermarkFontRole.SOURCE_SERIF_ITALIC && run.fontRole != WatermarkFontRole.CAVEAT_MEDIUM,
                )
            }
        }
    }

    @Test
    fun c1SignatureCollapsesBottomBarAndDynamicColumnsAndHandlesCjkAntiTofu() {
        val s = 1000f
        // 1. User Chinese signature overrides film name and activates CJK fallback (no tofu in Caveat)
        val cjkCfg = WatermarkConfig(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            enabledFields = WatermarkField.CORE_DEFAULT_SET + WatermarkField.SIGNATURE,
            signature = "林熙哲摄影作品",
        )
        val cjkLayout = WatermarkLayoutEngine.layout(1500, 1000, cjkCfg, sampleMeta())!!
        assertEquals((0.150f * s).roundToInt(), cjkLayout.outHeight - cjkLayout.photoRect.bottom)
        val sigRun = cjkLayout.texts.first { it.text == "林熙哲摄影作品" }
        assertTrue("CJK signature must enable system font fallback", sigRun.cjkFallback)
        assertEquals(0f, sigRun.letterSpacingEm, 1e-5f)
        assertEquals(3, cjkLayout.lines.size) // 4 columns -> 3 hairline dividers

        // 2. Empty-slot collapse: both signature & film unchecked -> bottom bar shrinks to 0.125S
        val noSigCfg = WatermarkConfig(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            enabledFields = setOf(WatermarkField.ISO, WatermarkField.SHUTTER),
            signature = "Ignored When Unchecked",
        )
        val collapsed = WatermarkLayoutEngine.layout(1500, 1000, noSigCfg, sampleMeta())!!
        assertEquals(
            "C1 bottom bar must collapse to 0.125S when signature & film are unchecked",
            (0.125f * s).roundToInt(),
            collapsed.outHeight - collapsed.photoRect.bottom,
        )
        assertEquals("2 active columns must yield exactly 1 divider", 1, collapsed.lines.size)
        assertTrue(collapsed.texts.any { it.text == "ISO" })
        assertTrue(collapsed.texts.any { it.text == "S" })
        assertFalse(collapsed.texts.any { it.text == "F" || it.text == "MM" })
    }

    @Test
    fun d1MediumFormatHasNoVNotchesSquareCornersNoDanglingSpacesNoFakeFrameAndOptionalCrop() {
        val metaNoFrame = sampleMeta(frameNum = null)
        val metaWithFrame = sampleMeta(frameNum = 9)

        // No frame number -> never fabricated! No double V-notches! Square photo corners!
        val layoutNoFrame = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT),
            metaNoFrame,
        )!!
        assertTrue("D1 must not draw V-notches", layoutNoFrame.notches.isEmpty())
        assertEquals(0f, layoutNoFrame.photoCornerRadiusPx, 1e-5f)
        assertFalse("Must never fabricate frame number", layoutNoFrame.texts.any { it.text == "01" || it.text == "09" })
        assertTrue(layoutNoFrame.texts.any { it.text == "VORA  WARM NEGATIVE 200" })

        // With lightbox frame number -> shown cleanly
        val layoutWithFrame = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT),
            metaWithFrame,
        )!!
        assertTrue(layoutWithFrame.texts.any { it.text == "09" })

        // Film unchecked -> strictly "VORA" (no trailing spaces)
        val wordmarkOnly = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT).toggleField(WatermarkField.FILM_NAME),
            metaWithFrame,
        )!!
        assertTrue(wordmarkOnly.texts.any { it.text == "VORA" })

        // Wordmark unchecked -> strictly film name (no leading spaces)
        val filmOnly = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT).toggleField(WatermarkField.WORDMARK),
            metaWithFrame,
        )!!
        assertTrue(filmOnly.texts.any { it.text == "WARM NEGATIVE 200" })

        // Optional 6x6 crop only when explicitly selected
        val cropped6x6 = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, d1Crop = D1AspectCrop.SQUARE_6X6),
            metaWithFrame,
        )!!
        assertEquals(1000, cropped6x6.sourceCropRect.width)
        assertEquals(1000, cropped6x6.sourceCropRect.height)
        assertEquals(250, cropped6x6.sourceCropRect.left)

        // Optional 6x7 landscape crop -> 7:6
        val cropped6x7 = WatermarkLayoutEngine.layout(
            1800, 1200,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT, d1Crop = D1AspectCrop.RECT_6X7),
            metaWithFrame,
        )!!
        assertTrue(abs(cropped6x7.sourceCropRect.width.toDouble() / cropped6x7.sourceCropRect.height - 7.0 / 6.0) < 0.01)
    }

    @Test
    fun overflowDropsLowPriorityFieldsNeverDropsFilmOrParamsAndReportsOmitted() {
        val allFields = WatermarkField.entries.toSet()
        val config = WatermarkConfig(
            templateId = WatermarkTemplateId.A2_CENTER,
            enabledFields = allFields,
            signature = "Long Photographer Studio Signature",
            customLocation = "Very Long Location Name Downtown District",
        )
        val meta = WatermarkPhotoMetadata(
            filmName = "Classic Warm Negative 400",
            dateTimeRaw = "2026:12:29 15:32:00",
            equivFocalLength35mm = 35,
            aperture = 1.4,
            exposureTimeSec = 0.002,
            iso = 400,
            cameraModel = "Vora Full Frame Body MK II",
            lensModel = "35mm f/1.4 Aspherical Prime Lens",
        )
        // Narrow portrait photo triggers overflow on single combined A2 line.
        val layout = WatermarkLayoutEngine.layout(1000, 1500, config, meta)!!
        assertTrue("Overflow must omit lowest-priority LOCATION first", WatermarkField.LOCATION in layout.omittedFields)
        assertTrue("Overflow must omit LENS_MODEL when still too wide", WatermarkField.LENS_MODEL in layout.omittedFields)
        assertFalse("FILM_NAME must never be omitted", WatermarkField.FILM_NAME in layout.omittedFields)
        assertFalse("FOCAL_LENGTH must never be omitted", WatermarkField.FOCAL_LENGTH in layout.omittedFields)
        assertFalse("ISO must never be omitted", WatermarkField.ISO in layout.omittedFields)

        val infoLine = layout.texts.filter { it.text != "VORA" }.joinToString("") { it.text }
        assertTrue("Film name must remain visible", infoLine.contains("Classic Warm Negative 400"))
        assertTrue("Param group must remain visible", infoLine.contains("35mm  f/1.4  1/500s  ISO 400"))
    }

    @Test
    fun configAndTemplateSpecJsonRoundTripPreservesAllFields() {
        val spec = WatermarkBuiltInSpecs.specFor(WatermarkTemplateId.D1_MEDIUM_FORMAT)!!
        assertFalse(spec.geometry.hasLeftDoubleVNotch)
        assertEquals(0f, spec.geometry.photoCornerRadiusRatio, 1e-5f)
        val decodedSpec = WatermarkTemplateSpec.fromJson(spec.toJson())
        assertEquals(spec, decodedSpec)

        val config = WatermarkConfig(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.SIGNATURE, WatermarkField.ISO, WatermarkField.SHUTTER),
            signature = "Alex Lin",
            customLocation = "Hangzhou",
            d1Crop = D1AspectCrop.RECT_6X7,
            a4Crop = A4AspectCrop.SQUARE_1X1,
            textColor = WatermarkTextColorOption.PHOTO_SAMPLED,
            userDisabledPalette = true,
            customTemplateSpec = spec,
        )
        val roundTripped = WatermarkConfig.fromJson(config.toJson())
        assertEquals(config, roundTripped)
    }

    // --- 4. Class F Festive window, cross-year & Lunar Spring Festival rules ---

    @Test
    fun festiveCalendarCrossYearNewYearWindowResolvesTargetYearAndChineseNumerals() {
        // Dec 24 is 8 days before Jan 1 -> outside window
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 12, 24)))

        // Dec 25 (-7) through Dec 31 (-1) match NEXT year's New Year (2027 / 二零二七)
        for (day in 25..31) {
            val ctx = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 12, day))
            assertNotNull("2026-12-$day must fall in 2027 New Year window", ctx)
            assertEquals(FestiveOccasion.NEW_YEAR, ctx!!.occasion)
            assertEquals(2027, ctx.targetYear)
            assertEquals("2027", ctx.yearDigits)
            assertEquals("二零二七", ctx.chineseYear)
            assertTrue(ctx.inWindow)
        }

        // Jan 1 (0) through Jan 4 (+3) match 2027 New Year
        for (day in 1..4) {
            val ctx = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 1, day))
            assertNotNull("2027-01-0$day must fall in 2027 New Year window", ctx)
            assertEquals(FestiveOccasion.NEW_YEAR, ctx!!.occasion)
            assertEquals(2027, ctx.targetYear)
            assertEquals("二零二七", ctx.chineseYear)
        }

        // Jan 5 (+4) -> outside window
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 1, 5)))
    }

    @Test
    fun festiveCalendarHardcodedSpringFestivalWindows2026To2028AndAlwaysShowToggle() {
        // 2026 Spring Festival: 2026-02-17 -> window 2026-02-10..2026-02-20
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 2, 9)))
        val sf2026Start = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 2, 10))!!
        assertEquals(FestiveOccasion.SPRING_FESTIVAL, sf2026Start.occasion)
        assertEquals(2026, sf2026Start.targetYear)
        assertEquals("二零二六", sf2026Start.chineseYear)
        val sf2026End = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 2, 20))!!
        assertEquals(FestiveOccasion.SPRING_FESTIVAL, sf2026End.occasion)
        assertEquals(2026, sf2026End.targetYear)
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2026, 2, 21)))

        // 2027 Spring Festival: 2027-02-06 -> window 2027-01-30..2027-02-09
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 1, 29)))
        val sf2027Start = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 1, 30))!!
        assertEquals(FestiveOccasion.SPRING_FESTIVAL, sf2027Start.occasion)
        assertEquals(2027, sf2027Start.targetYear)
        assertEquals("二零二七", sf2027Start.chineseYear)
        val sf2027End = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 2, 9))!!
        assertEquals(FestiveOccasion.SPRING_FESTIVAL, sf2027End.occasion)
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2027, 2, 10)))

        // 2028 Spring Festival: 2028-01-26 -> window 2028-01-19..2028-01-29
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2028, 1, 18)))
        val sf2028 = FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2028, 1, 26))!!
        assertEquals(FestiveOccasion.SPRING_FESTIVAL, sf2028.occasion)
        assertEquals(2028, sf2028.targetYear)
        assertEquals("二零二八", sf2028.chineseYear)
        assertNotNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2028, 1, 19)))
        assertNotNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2028, 1, 29)))
        assertNull(FestiveWatermarkCalendar.matchHolidayWindow(FestiveDate(2028, 1, 30)))

        // Outside all windows: picker hides unless alwaysShowFestive is true (then defaults to New Year + current year)
        val summer = FestiveDate(2026, 6, 15)
        assertNull(FestiveWatermarkCalendar.resolveForPicker(summer, alwaysShowFestive = false))
        val forced = FestiveWatermarkCalendar.resolveForPicker(summer, alwaysShowFestive = true)!!
        assertEquals(FestiveOccasion.NEW_YEAR, forced.occasion)
        assertEquals(2026, forced.targetYear)
        assertEquals("二零二六", forced.chineseYear)
        assertFalse(forced.inWindow)
    }

    @Test
    fun f1F2F3FestiveLayoutsMatchGeometryNonOverlapAndSpringFestivalSwitch() {
        val s = 1000f
        val meta = sampleMeta(film = "Warm Negative 200", frameNum = 14)
        val newYear2027 = FestiveWatermarkCalendar.resolveForRendering(FestiveDate(2026, 12, 29))
        val spring2027 = FestiveWatermarkCalendar.resolveForRendering(FestiveDate(2027, 2, 6))

        // --- F1 New Year White ---
        val f1Ny = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F1_FESTIVE_WHITE),
            meta,
            festiveContext = newYear2027,
        )!!
        assertEquals(WatermarkPaletteTokens.PAPER_WHITE, f1Ny.backgroundArgb)
        assertEquals((0.052f * s).roundToInt(), f1Ny.photoRect.left)
        assertEquals((0.038f * s).roundToInt(), f1Ny.photoRect.top)
        assertEquals((0.170f * s).roundToInt(), f1Ny.outHeight - f1Ny.photoRect.bottom)
        assertEquals(0f, f1Ny.photoCornerRadiusPx, 1e-5f)
        val f1Strip = f1Ny.bottomSpectrumStrip!!
        assertEquals(6, f1Strip.colors.size)
        assertEquals(0.004f * s, f1Strip.heightPx, 0.1f)
        assertEquals(1, f1Ny.grainRings.size)
        assertEquals(0.030f * s, f1Ny.grainRings.first().radius, 0.1f)
        assertTrue(f1Ny.texts.any { it.text == "VORA · SPECTRAL FILM · No.14" && it.rotationDegrees == -90f })
        assertTrue(f1Ny.texts.any { it.text == "Warm Negative 200" })
        assertTrue(f1Ny.texts.any { it.text == "二零二七 · 喜乐相随" })
        val f1Year = f1Ny.texts.first { it.text == "2027" }
        assertEquals(WatermarkFontRole.SOURCE_SERIF_ITALIC, f1Year.fontRole)
        assertEquals(WatermarkPaletteTokens.ANTIQUE_GOLD, f1Year.colorArgb)
        assertEquals(0.072f * s, f1Year.textSizePx, 0.5f)
        assertTrue("Grain ring must sit to the left of year digits", f1Ny.grainRings.first().cx < f1Year.anchorX - f1Year.measuredWidthPx)

        // F1 Spring Festival switch
        val f1Sf = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F1_FESTIVE_WHITE),
            meta,
            festiveContext = spring2027,
        )!!
        assertTrue(f1Sf.texts.any { it.text == "二零二七 · 新春快乐" })
        assertTrue(f1Sf.texts.any { it.text == "2027" })

        // --- F2 New Year Red ---
        val f2Ny = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F2_FESTIVE_RED),
            meta,
            festiveContext = newYear2027,
        )!!
        assertEquals(WatermarkPaletteTokens.FESTIVE_CRIMSON, f2Ny.backgroundArgb)
        assertEquals((0.050f * s).roundToInt(), f2Ny.photoRect.left)
        assertEquals((0.200f * s).roundToInt(), f2Ny.photoRect.top)
        assertEquals((0.150f * s).roundToInt(), f2Ny.outHeight - f2Ny.photoRect.bottom)
        assertEquals(0f, f2Ny.photoCornerRadiusPx, 1e-5f)
        assertEquals(1, f2Ny.grainRings.size)
        val f2Ring = f2Ny.grainRings.first()
        assertEquals(0.028f * s, f2Ring.radius, 0.1f)
        assertTrue("F2 grain ring top edge must be >= 0.045S from top", f2Ring.cy - f2Ring.radius >= 0.045f * s - 0.1f)
        val f2Year = f2Ny.texts.first { it.text == "2027" }
        val f2TopSub = f2Ny.texts.first { it.text == "HAPPY NEW YEAR" }
        assertTrue("F2 year must sit below grain ring without overlap", f2Year.baselineY - f2Year.textSizePx * 0.72f > f2Ring.cy + f2Ring.radius)
        assertTrue("F2 subtitle must sit below year without overlap", f2TopSub.baselineY - f2TopSub.textSizePx * 0.72f > f2Year.baselineY)
        assertTrue("F2 subtitle must stay above photo top", f2TopSub.baselineY < f2Ny.photoRect.top)
        assertTrue(f2Ny.texts.any { it.text == "VORA" })
        assertTrue(f2Ny.texts.any { it.text == "二零二七 · 喜乐相随 · No.14" })

        // F2 Spring Festival switch
        val f2Sf = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F2_FESTIVE_RED),
            meta,
            festiveContext = spring2027,
        )!!
        assertTrue(f2Sf.texts.any { it.text == "新春快乐" })
        assertTrue(f2Sf.texts.any { it.text == "二零二七 · 新春快乐 · No.14" })
        assertTrue(f2Sf.texts.any { it.text == "2027" })

        // --- F3 Festive Naini ---
        val f3Ny = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F3_FESTIVE_NAINI),
            meta,
            festiveContext = newYear2027,
        )!!
        assertEquals(WatermarkPaletteTokens.FESTIVE_CRIMSON, f3Ny.backgroundArgb)
        assertEquals((0.200f * s).roundToInt(), f3Ny.photoRect.top)
        assertEquals((0.190f * s).roundToInt(), f3Ny.outHeight - f3Ny.photoRect.bottom)
        assertEquals(0f, f3Ny.photoCornerRadiusPx, 1e-5f)
        assertNotNull("F3 must carry Naini mascot overlay", f3Ny.mascotOverlay)
        assertNull("F1 must not carry mascot overlay", f1Ny.mascotOverlay)
        assertNull("F2 must not carry mascot overlay", f2Ny.mascotOverlay)
        val mascot = f3Ny.mascotOverlay!!
        assertEquals(0.160f * s, mascot.bottom - mascot.top, 0.5f)
        assertEquals(f3Ny.photoRect.bottom - 0.030f * s, mascot.top, 0.5f)
        // Left & right bottom text must not horizontally collide with mascot
        val f3LeftGreeting = f3Ny.texts.first { it.text == "新 春 快 乐" }
        val f3RightVora = f3Ny.texts.first { it.text == "VORA" }
        assertTrue("F3 left text must not overlap mascot", f3LeftGreeting.anchorX + f3LeftGreeting.measuredWidthPx < mascot.left)
        assertTrue("F3 right text must not overlap mascot", f3RightVora.anchorX - f3RightVora.measuredWidthPx > mascot.right)
        assertTrue(f3Ny.texts.any { it.text == "No.14" })
        assertTrue(f3Ny.texts.any { it.text == "二零二七 · 喜乐相随" })

        // F3 remains unchanged during Spring Festival
        val f3Sf = WatermarkLayoutEngine.layout(
            1000, 1333,
            WatermarkConfig(WatermarkTemplateId.F3_FESTIVE_NAINI),
            meta,
            festiveContext = spring2027,
        )!!
        assertTrue(f3Sf.texts.any { it.text == "HAPPY NEW YEAR" })
        assertTrue(f3Sf.texts.any { it.text == "二零二七 · 喜乐相随" })
    }
}
