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
    fun a1SplitIncludesAmberDotAndHidesItWhenParamsHidden() {
        val meta = sampleMeta()
        val layoutWithParams = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig.DEFAULT, meta)!!
        assertEquals(1, layoutWithParams.circles.size)
        assertEquals(WatermarkPaletteTokens.AMBER_DOT, layoutWithParams.circles.first().colorArgb)
        assertTrue(layoutWithParams.texts.any { it.text == "23mm  f/1.8  1/250s  ISO 100" && it.tabularNums })
        assertTrue(layoutWithParams.texts.any { it.text == "VORA" && it.fontRole == WatermarkFontRole.SOURCE_SERIF_ITALIC })

        val noParamsConfig = WatermarkConfig.DEFAULT.copy(
            enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.DATE, WatermarkField.WORDMARK),
        )
        val layoutNoParams = WatermarkLayoutEngine.layout(1500, 1000, noParamsConfig, meta)!!
        assertTrue("Amber dot must hide when param row is hidden", layoutNoParams.circles.isEmpty())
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
        assertEquals((0.070f * s).roundToInt(), withMark.photoRect.top)
        assertTrue(withMark.texts.any { it.text == "VORA" })

        val withoutMark = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.A3_TOP_WORDMARK).toggleField(WatermarkField.WORDMARK),
            meta,
        )!!
        assertEquals(
            "A3 top border must collapse to 0.022S when VORA wordmark is unchecked",
            (0.022f * s).roundToInt(),
            withoutMark.photoRect.top,
        )
        assertFalse(withoutMark.texts.any { it.text == "VORA" })
    }

    @Test
    fun b1AndB2RenderPaletteAndCollapseWhenPaletteDisabled() {
        val meta = sampleMeta()
        val analysis = WatermarkPhotoAnalysis.FALLBACK

        val b1On = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig(WatermarkTemplateId.B1_PALETTE_DOTS), meta, analysis)!!
        assertEquals(5, b1On.circles.size)
        val b1Off = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.B1_PALETTE_DOTS).toggleField(WatermarkField.PALETTE),
            meta, analysis,
        )!!
        assertTrue("B1 dots must hide when palette disabled", b1Off.circles.isEmpty())

        val b2On = WatermarkLayoutEngine.layout(1500, 1000, WatermarkConfig(WatermarkTemplateId.B2_PALETTE_BAR), meta, analysis)!!
        assertNotNull(b2On.paletteBar)
        assertEquals(5, b2On.paletteBar!!.colors.size)
        val b2Off = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.B2_PALETTE_BAR).toggleField(WatermarkField.PALETTE),
            meta, analysis,
        )!!
        assertNull("B2 bar must hide when palette disabled", b2Off.paletteBar)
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

        // 2. Empty-slot collapse: both signature & film unchecked -> bottom bar shrinks to 0.110S
        val noSigCfg = WatermarkConfig(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            enabledFields = setOf(WatermarkField.ISO, WatermarkField.SHUTTER),
            signature = "Ignored When Unchecked",
        )
        val collapsed = WatermarkLayoutEngine.layout(1500, 1000, noSigCfg, sampleMeta())!!
        assertEquals(
            "C1 bottom bar must collapse to 0.110S when signature & film are unchecked",
            (0.110f * s).roundToInt(),
            collapsed.outHeight - collapsed.photoRect.bottom,
        )
        assertEquals("2 active columns must yield exactly 1 divider", 1, collapsed.lines.size)
        assertTrue(collapsed.texts.any { it.text == "ISO" })
        assertTrue(collapsed.texts.any { it.text == "S" })
        assertFalse(collapsed.texts.any { it.text == "F" || it.text == "MM" })
    }

    @Test
    fun d1MediumFormatEnforcesNotchesNoDanglingSpacesNoFakeFrameAndOptionalCrop() {
        val metaNoFrame = sampleMeta(frameNum = null)
        val metaWithFrame = sampleMeta(frameNum = 9)

        // No frame number -> never fabricated!
        val layoutNoFrame = WatermarkLayoutEngine.layout(
            1500, 1000,
            WatermarkConfig(WatermarkTemplateId.D1_MEDIUM_FORMAT),
            metaNoFrame,
        )!!
        assertEquals(2, layoutNoFrame.notches.size)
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

        val infoLine = layout.texts.last().text
        assertTrue("Film name must remain visible", infoLine.contains("Classic Warm Negative 400"))
        assertTrue("Param group must remain visible", infoLine.contains("35mm  f/1.4  1/500s  ISO 400"))
    }

    @Test
    fun configAndTemplateSpecJsonRoundTripPreservesAllFields() {
        val spec = WatermarkBuiltInSpecs.specFor(WatermarkTemplateId.D1_MEDIUM_FORMAT)!!
        val decodedSpec = WatermarkTemplateSpec.fromJson(spec.toJson())
        assertEquals(spec, decodedSpec)

        val config = WatermarkConfig(
            templateId = WatermarkTemplateId.C1_SIGNATURE_CENTER,
            enabledFields = setOf(WatermarkField.FILM_NAME, WatermarkField.SIGNATURE, WatermarkField.ISO, WatermarkField.SHUTTER),
            signature = "Alex Lin",
            customLocation = "Hangzhou",
            d1Crop = D1AspectCrop.RECT_6X7,
            userDisabledPalette = true,
            customTemplateSpec = spec,
        )
        val roundTripped = WatermarkConfig.fromJson(config.toJson())
        assertEquals(config, roundTripped)
    }
}
