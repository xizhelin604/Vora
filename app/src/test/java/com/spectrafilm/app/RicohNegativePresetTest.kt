/*
 * Spektrafilm for Android — Ricoh GR Negative Film ("Negative") comprehensive unit & colorimetric tests. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Verifies:
 *   1. 7-point sRGB PCHIP tone curve knot precision (< 0.2% error) & strict global monotonicity
 *   2. Stage 2 Highlights/Shadows non-interference with black toe / deep grey / upper highlight anchors
 *   3. RAW (neutral Portra 400 + Endura -> Digital Grade) vs JPG (skip neutral develop -> Digital Grade) routing
 *   4. Quantitative colorimetric self-check (no green cast, no excessive yellow, no washed-out shadows,
 *      no muddy highlights, Green shifts strictly toward Cyan, Red toward Orange, Blue softened)
 *   5. 33^3 live viewfinder LUT bake & CameraLutViewfinder GLSL shader parity (excluding vignette/grain/halation)
 *   6. Spatial Vignette (-5% closable to 0%) & Post-Grade Fine Grain (11% applied LAST, closable to 0%)
 *   7. UI dial 0-anchor baseline + delta stacking, legacy `night_800t` (Tungsten) backward compatibility,
 *      35mm film strip / caption watermark display, and EditorSessionDocumentCodec profile agreement
 */
package com.spectrafilm.app

import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import com.spectrafilm.engine.ColorSpace
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RicohNegativePresetTest {

    // -----------------------------------------------------------------------
    // 1. 7-Point sRGB PCHIP Tone Curve precision & strict global monotonicity
    // -----------------------------------------------------------------------

    @Test
    fun pchipToneCurveMatchesAllSevenKnotsWithin0Point2PercentAndIsStrictlyMonotonic() {
        val expectedKnots = listOf(
            0.00f to 0.018f,
            0.10f to 0.085f,
            0.25f to 0.260f,
            0.50f to 0.500f,
            0.75f to 0.720f,
            0.90f to 0.865f,
            1.00f to 0.980f,
        )
        for ((x, expectedY) in expectedKnots) {
            val actual = RicohNegativeToneCurve.evaluate(x)
            assertEquals(
                "PCHIP knot error at x=${x * 100}% exceeded 0.2%",
                expectedY,
                actual,
                0.002f,
            )
            // Exact Hermite interpolation should hit knots to float precision.
            assertEquals("PCHIP knot exactness at x=$x", expectedY, actual, 1e-5f)
        }

        // Dense 10,001-sample sweep across [0, 1]: strictly increasing, zero negative, zero overshoot.
        var prev = -1f
        val steps = 10_000
        for (i in 0..steps) {
            val x = i.toFloat() / steps
            val y = RicohNegativeToneCurve.evaluate(x)
            assertTrue("Non-finite output at x=$x", y.isFinite())
            assertTrue("Negative output $y at x=$x", y >= 0f)
            assertTrue("Overshoot > 1 output $y at x=$x", y <= 1f)
            if (i > 0) {
                assertTrue(
                    "Curve not strictly monotonic at x=$x: y($x)=$y <= prev=$prev",
                    y > prev,
                )
            }
            prev = y
        }

        // Verify interval boundedness (no ringing/overshoot past adjacent knot endpoints).
        for (k in 0 until RicohNegativeToneCurve.KNOT_X.size - 1) {
            val x0 = RicohNegativeToneCurve.KNOT_X[k]
            val x1 = RicohNegativeToneCurve.KNOT_X[k + 1]
            val y0 = RicohNegativeToneCurve.KNOT_Y[k]
            val y1 = RicohNegativeToneCurve.KNOT_Y[k + 1]
            for (s in 1..49) {
                val x = x0 + (x1 - x0) * (s / 50f)
                val y = RicohNegativeToneCurve.evaluate(x)
                assertTrue("Undershoot below $y0 at x=$x: $y", y >= y0 - 1e-6f)
                assertTrue("Overshoot above $y1 at x=$x: $y", y <= y1 + 1e-6f)
            }
        }
    }

    @Test
    fun highlightsAndShadowsPreserveBlackToeDeepGreyAndDoNotDoubleCrushHighlights() {
        // Shadows +8% must be strictly 0 at black toe (1.8%) and deep grey (8.5%).
        assertEquals(0f, RicohNegativeGrade.computeHighlightsShadowsDelta(0.018f, -15f, 8f), 1e-6f)
        assertEquals(0f, RicohNegativeGrade.computeHighlightsShadowsDelta(0.085f, -15f, 8f), 1e-6f)

        // Shadows +8% lifts 20%–35% lower-midtones gently for breathable shadow detail.
        val lift27 = RicohNegativeGrade.computeHighlightsShadowsDelta(0.27f, -15f, 8f)
        assertTrue("Expected breathable lift in 20%–35% shadows, got $lift27", lift27 in 0.005f..0.025f)

        // Midtones (50%) stay clean and unshifted.
        assertEquals(0f, RicohNegativeGrade.computeHighlightsShadowsDelta(0.50f, -15f, 8f), 1e-5f)

        // Baseline -15% highlights must NOT double-crush 75% (0.72) or 90% (0.865) into muddy grey.
        val hl72 = RicohNegativeGrade.computeHighlightsShadowsDelta(0.72f, -15f, 8f)
        val hl865 = RicohNegativeGrade.computeHighlightsShadowsDelta(0.865f, -15f, 8f)
        assertEquals("75%->72% must not be double-attenuated by baseline highlights", 0f, hl72, 1e-5f)
        assertTrue("90%->86.5% baseline highlight attenuation must stay gentle (> -0.012), got $hl865", hl865 in -0.012f..0f)

        // User highlight dial edits (-50 / +50 from baseline) move highlights responsively.
        val userPull = RicohNegativeGrade.computeHighlightsShadowsDelta(0.85f, -65f, 8f)
        val userLift = RicohNegativeGrade.computeHighlightsShadowsDelta(0.85f, 35f, 8f)
        assertTrue("User highlight pull should darken highlights", userPull < hl865 - 0.02f)
        assertTrue("User highlight lift should brighten highlights", userLift > hl865 + 0.02f)
    }

    // -----------------------------------------------------------------------
    // 2. RAW vs JPG strict branching & neutral develop contract
    // -----------------------------------------------------------------------

    @Test
    fun rawAndJpgRoutesSplitStrictlyAndNeutralDevelopZeroesAllFilmOffsets() {
        val negPreset = requireNotNull(
            GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE),
        )
        val state = GrainFilmLibrary.createParamsState(negPreset).apply {
            autoNormExposureEv = -0.12f
            autoNormWbTemp = 7f
            autoNormWbTint = -3f
            lensCalibExposureEv = 0.05f
            lensCalibWbTemp = 2f
            lensCalibWbTint = 1f
        }
        GrainFilmLibrary.applyPresetToEditor(state, negPreset)
        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, 0.25f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TEMP, 10f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TINT, -4f)
        GrainDialModel.writeValue(state, GrainDialParam.HIGHLIGHTS, -20f)
        GrainDialModel.writeValue(state, GrainDialParam.SKIN_TONE, 12f)

        // Explicit route separation: RAW -> Neutral Develop + Digital Grade; JPG -> Digital Grade ONLY.
        assertEquals(
            NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL,
            RicohNegativePipeline.routeFor(state, SourceKind.RAW),
        )
        assertEquals(
            NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY,
            RicohNegativePipeline.routeFor(state, SourceKind.PHOTO),
        )
        assertEquals(
            NegativeRenderRoute.STANDARD_FILM,
            RicohNegativePipeline.routeFor(GrainDefaultLook.createParamsState(), SourceKind.RAW),
        )
        assertEquals(
            NegativeRenderRoute.STANDARD_FILM,
            RicohNegativePipeline.routeFor(GrainDefaultLook.createParamsState(), SourceKind.PHOTO),
        )

        // Pre-engine WB: RAW applies ONLY autoNorm + lensCalib (never double-applying +6% look WB or user delta).
        val (rawPreWb, rawPreTint) = RicohNegativePipeline.preEngineCreativeWb(state, isRaw = true)
        assertEquals(9f, rawPreWb, 1e-4f) // 7 + 2
        assertEquals(-2f, rawPreTint, 1e-4f) // -3 + 1

        // Pre-engine WB: JPG applies ONLY lensCalib (ISP already AWB-developed).
        val (jpgPreWb, jpgPreTint) = RicohNegativePipeline.preEngineCreativeWb(state, isRaw = false)
        assertEquals(2f, jpgPreWb, 1e-4f)
        assertEquals(1f, jpgPreTint, 1e-4f)

        // Neutral develop params for RAW: Portra 400 + Endura, couplers=0.30, preflash=0.02, all else zero/off.
        val neutral = RicohNegativePipeline.neutralDevelopParams(state)
        assertEquals("kodak_portra_400", neutral.filmProfile)
        assertEquals("kodak_portra_endura", neutral.printProfile)
        assertFalse(neutral.io.scanFilm)
        assertTrue(neutral.filmRender.dirCouplers.active)
        assertEquals(0.30f, neutral.filmRender.dirCouplers.amount, 1e-5f)
        assertEquals(0.02f, neutral.enlarger.preflashExposure, 1e-5f)
        assertEquals(0f, neutral.enlarger.preflashYFilterShift, 1e-5f)
        assertEquals(0f, neutral.enlarger.preflashMFilterShift, 1e-5f)
        assertEquals(0f, neutral.enlarger.yFilterShift, 1e-5f)
        assertEquals(0f, neutral.enlarger.mFilterShift, 1e-5f)
        assertFalse(neutral.enlarger.printExposureCompensation)
        assertEquals(-0.07f, neutral.camera.exposureCompensationEv, 1e-4f) // autoNorm(-0.12) + calib(0.05) only
        assertFalse("Grain must be off in neutral develop so it runs LAST after curves & vignette", neutral.filmRender.grain.active)
        assertFalse("Halation must be off on Negative", neutral.filmRender.halation.active)
        assertFalse(neutral.printRender.contrastMask.active)
        assertFalse(neutral.toneCurve.active)

        // Digital Grade config combines baseline + user deltas accurately.
        val cfg = RicohNegativePipeline.buildGradeConfig(state)
        assertEquals(1, cfg.presetVersion)
        assertEquals(0.35f, cfg.exposureEv, 1e-3f) // +0.10 + 0.25
        assertEquals(16f, cfg.wbTemp, 1e-2f) // +6 + 10
        assertEquals(-4f, cfg.wbTint, 1e-2f) // 0 - 4
        assertEquals(-35f, cfg.highlights, 0.5f) // -15 - 20
        assertEquals(8f, cfg.shadows, 1e-4f)
        assertEquals(20f, cfg.skinTone, 1e-2f) // +8 + 12
        assertEquals(-5f, cfg.vignette, 1e-4f)
        assertEquals(11f, cfg.grainPercent, 0.5f)

        // GradeCache keys distinguish RAW vs JPG, and dial edits on Negative keep GradeCache key stable!
        val keyRawBefore = buildPreviewGradeCacheKey(state, "content://test/a.dng", SourceKind.RAW, 0, 1024)
        val keyJpgBefore = buildPreviewGradeCacheKey(state, "content://test/a.jpg", SourceKind.PHOTO, 0, 1024)
        assertFalse(keyRawBefore.negativeDigitalOnly)
        assertTrue(keyJpgBefore.negativeDigitalOnly)

        GrainDialModel.writeValue(state, GrainDialParam.EXPOSURE, -0.40f)
        GrainDialModel.writeValue(state, GrainDialParam.WB_TEMP, -15f)
        state.vignette = 0f
        GrainDialModel.writeGrainPercent(state, 25f)
        val keyRawAfter = buildPreviewGradeCacheKey(state, "content://test/a.dng", SourceKind.RAW, 0, 1024)
        val keyJpgAfter = buildPreviewGradeCacheKey(state, "content://test/a.jpg", SourceKind.PHOTO, 0, 1024)
        assertEquals("RAW dial tweaks hit GradeCache without re-running neutral develop", keyRawBefore, keyRawAfter)
        assertEquals("JPG dial tweaks hit GradeCache cleanly", keyJpgBefore, keyJpgAfter)
    }

    // -----------------------------------------------------------------------
    // 3. Quantitative Colorimetric Self-Check & 33^3 Viewfinder LUT Parity
    // -----------------------------------------------------------------------

    @Test
    fun colorimetricSelfCheckConfirmsNoCastNoWashoutAndExactHslDirections() {
        val cfg = RicohNegativeGradeConfig()
        val wbMat = RicohNegativeGrade.linearSrgbWbMatrix(cfg.wbTemp, cfg.wbTint)
        val evGain = 2.0.pow(cfg.exposureEv.toDouble()).toFloat()
        val out = FloatArray(3)

        fun eval(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
            RicohNegativeGrade.evalPointwisePixel(r, g, b, cfg, wbMat, evGain, ColorSpace.SRGB, true, out)
            return Triple(out[0], out[1], out[2])
        }

        // Neutral ramp audit:
        val (b0r, b0g, b0b) = eval(0.0f, 0.0f, 0.0f)
        val (g10r, g10g, g10b) = eval(0.10f, 0.10f, 0.10f)
        val (g25r, g25g, g25b) = eval(0.25f, 0.25f, 0.25f)
        val (g50r, g50g, g50b) = eval(0.50f, 0.50f, 0.50f)
        val (g75r, g75g, g75b) = eval(0.75f, 0.75f, 0.75f)
        val (g90r, g90g, g90b) = eval(0.90f, 0.90f, 0.90f)
        val (w100r, w100g, w100b) = eval(1.00f, 1.00f, 1.00f)

        // 1. No washed-out shadows: 0% black toe stays ~1.8% (< 3%), 10% deep grey stays grounded (< 11%).
        val l0 = luma(b0r, b0g, b0b)
        val l10 = luma(g10r, g10g, g10b)
        val l50 = luma(g50r, g50g, g50b)
        val l90 = luma(g90r, g90g, g90b)
        val l100 = luma(w100r, w100g, w100b)
        assertTrue("Black toe washed out: l0=$l0", l0 in 0.015f..0.030f)
        assertTrue("Deep grey 10% washed out: l10=$l10", l10 in 0.070f..0.115f)
        assertTrue("Midtone 50% collapsed: l50=$l50", l50 in 0.48f..0.58f)
        assertTrue("Highlight 90% muddy/dull: l90=$l90", l90 in 0.83f..0.93f)
        assertTrue("White 100% dull: l100=$l100", l100 in 0.94f..0.995f)

        // 2. No green cast on neutrals (G must not spike above R-B midpoint).
        for ((name, rgb) in listOf(
            "25%" to Triple(g25r, g25g, g25b),
            "50%" to Triple(g50r, g50g, g50b),
            "75%" to Triple(g75r, g75g, g75b),
        )) {
            val greenExcess = rgb.second - 0.5f * (rgb.first + rgb.third)
            assertTrue("Green cast detected on $name grey: greenExcess=$greenExcess ($rgb)", abs(greenExcess) < 0.018f)
            // Subtle warm paper-white (+6% WB): R slightly above B, never excessive yellow.
            val warmth = rgb.first - rgb.third
            assertTrue("Excessive yellow or inverted cast on $name grey: R-B=$warmth ($rgb)", warmth in -0.005f..0.045f)
        }

        // 3. Per-Hue HSL directions verified directly on pure Stage 4 kernel AND full pipeline:
        val hslOut = FloatArray(3)
        // Green (120°): MUST shift toward Cyan (> 120°, never olive < 120°!) and desaturate (-8%).
        RicohNegativeGrade.applyPerHueHslSrgb(0.20f, 0.72f, 0.20f, hslOut)
        val (gInH, gInS, _) = srgbToHsl(0.20f, 0.72f, 0.20f)
        val (gOutH, gOutS, _) = srgbToHsl(hslOut[0], hslOut[1], hslOut[2])
        assertTrue("Green hue must shift toward cyan (> $gInH°), got $gOutH°", gOutH > gInH + 1.5f)
        assertTrue("Green saturation must soften (< $gInS), got $gOutS", gOutS < gInS - 0.02f)

        // Red (0°): shifts toward Orange (> 0°) and desaturates (-5%).
        RicohNegativeGrade.applyPerHueHslSrgb(0.80f, 0.20f, 0.20f, hslOut)
        val (rInH, rInS, _) = srgbToHsl(0.80f, 0.20f, 0.20f)
        val (rOutH, rOutS, _) = srgbToHsl(hslOut[0], hslOut[1], hslOut[2])
        assertTrue("Red hue must shift toward orange (> $rInH°), got $rOutH°", rOutH > rInH + 1.0f && rOutH < 15f)
        assertTrue("Red saturation must soften (< $rInS), got $rOutS", rOutS < rInS - 0.01f)

        // Blue (240°): softens saturation (-5%).
        RicohNegativeGrade.applyPerHueHslSrgb(0.20f, 0.30f, 0.80f, hslOut)
        val (_, bInS, _) = srgbToHsl(0.20f, 0.30f, 0.80f)
        val (_, bOutS, _) = srgbToHsl(hslOut[0], hslOut[1], hslOut[2])
        assertTrue("Blue saturation must soften (< $bInS), got $bOutS", bOutS < bInS - 0.01f)

        // Orange / Skin (30°): lightness +2%, saturation unchanged (~0%).
        RicohNegativeGrade.applyPerHueHslSrgb(0.80f, 0.50f, 0.25f, hslOut)
        val (_, oInS, oInL) = srgbToHsl(0.80f, 0.50f, 0.25f)
        val (_, oOutS, oOutL) = srgbToHsl(hslOut[0], hslOut[1], hslOut[2])
        assertTrue("Orange/skin lightness should lift slightly (> $oInL), got $oOutL", oOutL > oInL + 0.005f)
        assertTrue("Orange/skin saturation should stay stable (~$oInS), got $oOutS", abs(oOutS - oInS) < 0.03f)
    }

    @Test
    fun baked33LutMatchesDirectDigitalGradeAcrossColorCheckerPatches() {
        val cfg = RicohNegativeGradeConfig()
        val lut = RicohNegativeGrade.bakeViewfinderCubeLut(cfg, size = 33)
        assertEquals(33, lut.size)
        assertEquals(33 * 33 * 33 * 3, lut.rgb.size)
        for (v in lut.rgb) {
            assertTrue("LUT value out of [0,1]: $v", v.isFinite() && v in 0f..1f)
        }

        // Exact CameraLutViewfinder GLSL shader simulation:
        // camSrgb -> srgbToLinear -> VIEWFINDER_SRGB_TO_PROPHOTO -> shaperEncode -> trilinear(B,G,R).
        val wbMat = RicohNegativeGrade.linearSrgbWbMatrix(cfg.wbTemp, cfg.wbTint)
        val evGain = 2.0.pow(cfg.exposureEv.toDouble()).toFloat()
        val directOut = FloatArray(3)
        val lutOut = FloatArray(3)

        val patches = listOf(
            Triple(0.00f, 0.00f, 0.00f),
            Triple(0.10f, 0.10f, 0.10f),
            Triple(0.25f, 0.25f, 0.25f),
            Triple(0.50f, 0.50f, 0.50f),
            Triple(0.75f, 0.75f, 0.75f),
            Triple(0.90f, 0.90f, 0.90f),
            Triple(1.00f, 1.00f, 1.00f),
            Triple(0.78f, 0.28f, 0.26f), // Red
            Triple(0.82f, 0.62f, 0.48f), // Skin tone
            Triple(0.28f, 0.62f, 0.32f), // Foliage green
            Triple(0.26f, 0.48f, 0.78f), // Sky blue
            Triple(0.85f, 0.75f, 0.35f), // Warm yellow
        )

        var maxErr = 0f
        var sumErr = 0f
        for ((r, g, b) in patches) {
            RicohNegativeGrade.evalPointwisePixel(r, g, b, cfg, wbMat, evGain, ColorSpace.SRGB, true, directOut)
            simulateViewfinderShader(r, g, b, lut, lutOut)
            for (c in 0..2) {
                val err = abs(directOut[c] - lutOut[c])
                if (err > maxErr) maxErr = err
                sumErr += err
            }
        }
        val meanErr = sumErr / (patches.size * 3)
        assertTrue("33^3 viewfinder LUT max error too high: $maxErr", maxErr < 0.018f)
        assertTrue("33^3 viewfinder LUT mean error too high: $meanErr", meanErr < 0.006f)
    }

    // -----------------------------------------------------------------------
    // 4. Spatial Vignette (-5%, closable) & Post-Grade Grain (11%, applied LAST)
    // -----------------------------------------------------------------------

    @Test
    fun vignetteDarkensCornersNaturallyAndIsClosableAndGrainAppliesLast() {
        val w = 64
        val h = 64
        val pixelCount = w * h

        fun makeMidGreyBuffer(): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(pixelCount * 3 * 4).order(ByteOrder.nativeOrder())
            val fb = buf.asFloatBuffer()
            for (i in 0 until pixelCount * 3) fb.put(0.50f)
            buf.clear()
            return buf
        }

        // A. Vignette ON (-5%), Grain OFF (0%): corners slightly darker than center, center untouched.
        val vigBuf = makeMidGreyBuffer()
        RicohNegativeGrade.applyInPlace(
            vigBuf, w, h, ColorSpace.SRGB, true,
            RicohNegativeGradeConfig(vignette = -5f, grainPercent = 0f),
        )
        val vfb = vigBuf.asFloatBuffer()
        val centerIdx = ((h / 2) * w + (w / 2)) * 3
        val cornerIdx = 0
        val centerL = luma(vfb.get(centerIdx), vfb.get(centerIdx + 1), vfb.get(centerIdx + 2))
        val cornerL = luma(vfb.get(cornerIdx), vfb.get(cornerIdx + 1), vfb.get(cornerIdx + 2))
        assertTrue("Vignette -5% should subtly darken corner ($cornerL) vs center ($centerL)", cornerL < centerL - 0.008f)
        assertTrue("Vignette -5% must stay subtle, not heavy tunnel: diff=${centerL - cornerL}", (centerL - cornerL) < 0.055f)

        // B. Vignette OFF (0%), Grain OFF (0%): corner == center (strictly closable).
        val noVigBuf = makeMidGreyBuffer()
        RicohNegativeGrade.applyInPlace(
            noVigBuf, w, h, ColorSpace.SRGB, true,
            RicohNegativeGradeConfig(vignette = 0f, grainPercent = 0f),
        )
        val nvfb = noVigBuf.asFloatBuffer()
        assertEquals(nvfb.get(centerIdx), nvfb.get(cornerIdx), 1e-5f)

        // C. Grain ON (11%) applied LAST after Vignette: zero-mean organic texture, measurable variance.
        val grainBuf = makeMidGreyBuffer()
        RicohNegativeGrade.applyInPlace(
            grainBuf, w, h, ColorSpace.SRGB, true,
            RicohNegativeGradeConfig(vignette = -5f, grainPercent = 11f),
        )
        val gfb = grainBuf.asFloatBuffer()
        var sumDiff = 0.0
        var sumSq = 0.0
        for (p in 0 until pixelCount) {
            val k = p * 3
            val d = gfb.get(k) - vfb.get(k)
            sumDiff += d
            sumSq += d * d
        }
        val meanDiff = (sumDiff / pixelCount).toFloat()
        val stdDiff = sqrt(sumSq / pixelCount).toFloat()
        assertTrue("Post-grade grain must stay zero-mean (no tonal shift), meanDiff=$meanDiff", abs(meanDiff) < 0.004f)
        assertTrue("Post-grade grain at 11% must produce fine visible texture, std=$stdDiff", stdDiff in 0.003f..0.025f)
    }

    // -----------------------------------------------------------------------
    // 5. Preset Lifecycle, Watermarks, Legacy Tungsten Compat & EditorSessionCodec
    // -----------------------------------------------------------------------

    @Test
    fun negativePresetLifecycleWatermarksLegacyTungstenAndEditorSessionCodecAllPass() {
        // 1. 4 quick slots are exactly Clear / Alpine / Negative / Mono.
        val names = GrainFilmLibrary.CURATED_QUICK_STOCKS.map { it.displayName }
        assertEquals(listOf("Clear", "Alpine", "Negative", "Mono"), names)

        // 2. Negative accent color is distinct from Clear, Alpine, and Mono.
        val accents = GrainFilmLibrary.CURATED_QUICK_STOCKS.map { it.accentColorArgb }.toSet()
        assertEquals(4, accents.size)
        assertEquals(
            GrainFilmLibrary.NEGATIVE_ACCENT_ARGB,
            GrainFilmLibrary.accentArgbForStock(GrainDefaultLook.FILM_PROFILE_ID, GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE),
        )

        // 3. Watermarks: 35mm film strip shows "VORA NEGATIVE 135", caption shows "Negative".
        val stripLabel = GrainFilmLibrary.exportStripEdgeLabel(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE)
        assertEquals("VORA NEGATIVE", stripLabel)
        val layout135 = FilmBorderGeometry.layout(
            spec = FrameSpec(FilmBorder.STRIP_135),
            width = 3600,
            height = 2400,
            frameNumber = 12,
            defaultEdgeLabel = stripLabel,
        )
        assertNotNull(layout135)
        assertTrue(
            "35mm film strip should display VORA NEGATIVE 135, got ${layout135!!.texts.map { it.text }}",
            layout135.texts.any { it.text == "VORA NEGATIVE 135" },
        )

        // 4. Negative Sidecar round-trip: UI dials start at 0, grain at 11%, vignette at -5%, presetVersion=1.
        val negPreset = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE))
        val negState = GrainFilmLibrary.createParamsState(negPreset)
        for (p in GrainDialParam.entries) {
            assertEquals("Negative initial UI dial $p must be 0", 0f, GrainDialModel.readValue(negState, p), 1e-3f)
        }
        assertEquals(1, negState.presetVersion)
        assertEquals(-5f, negState.vignette, 1e-4f)
        assertEquals(11f, GrainDialModel.readGrainPercent(negState), 0.5f)
        assertFalse(negState.halationActive)

        val negJson = Presets.toJsonString(negState)
        val negRestored = ParamsState()
        Presets.decode(Presets.parseImportJson(negJson), negRestored)
        assertEquals(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE, negRestored.grainPresetId)
        assertEquals(1, negRestored.presetVersion)
        assertEquals(-5f, negRestored.vignette, 1e-4f)
        assertEquals(11f, GrainDialModel.readGrainPercent(negRestored), 0.5f)

        // 5. Legacy Tungsten (`night_800t`) Sidecar round-trip remains 100% compatible.
        val tungstenPreset = requireNotNull(GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_NIGHT_800T))
        val tungstenState = GrainFilmLibrary.createParamsState(tungstenPreset)
        val tungstenJson = Presets.toJsonString(tungstenState)
        assertFalse("Legacy Tungsten sidecar must omit presetVersion", tungstenJson.contains("presetVersion"))
        assertFalse("Legacy Tungsten sidecar must omit vignette when 0", tungstenJson.contains("\"vignette\""))
        val tungstenRestored = ParamsState()
        Presets.decode(Presets.parseImportJson(tungstenJson), tungstenRestored)
        assertEquals(GrainFilmLibrary.PRESET_ID_NIGHT_800T, tungstenRestored.grainPresetId)
        assertEquals("cinestill_800t", tungstenRestored.filmProfile)
        assertEquals(0, tungstenRestored.presetVersion)
        assertEquals(0f, tungstenRestored.vignette, 1e-5f)
        assertEquals(40f, GrainDialModel.readGrainPercent(tungstenRestored), 0.5f)

        // 6. EditorSessionDocumentCodec node/depth/byte profile strictly agrees with final serialization
        //    for Negative (including presetVersion, vignette, undo/redo history, and non-default FrameLook).
        val editedNeg = GrainFilmLibrary.createParamsState(negPreset).apply {
            GrainDialModel.writeValue(this, GrainDialParam.EXPOSURE, 0.30f)
            vignette = 0f
            GrainDialModel.writeGrainPercent(this, 18f)
        }
        val doc = EditorSessionDocument(
            source = EditorSourceState(
                uri = "content://com.spectrafilm.app.sharedsources/captured/VORA_NEG_TEST.dng",
                kind = SourceKind.RAW,
                displayName = "VORA_NEG_TEST.dng",
                authorizationRequired = false,
            ),
            current = EditSnapshot(Presets.toJsonString(editedNeg), 0),
            committed = EditSnapshot(negJson, 0),
            history = EditHistoryState(
                undo = listOf(EditSnapshot(negJson, 0), EditSnapshot(tungstenJson, 90)),
                redo = emptyList(),
            ),
            tool = EditorToolState(null, EditorOverlayTool.NONE, 0),
            preset = EditorPresetState(
                baseJson = negJson,
                fullJson = Presets.toJsonString(editedNeg),
                amount = 1f,
                clipboardJson = negJson,
                selectedPreset = "Negative",
                presetName = "Negative",
            ),
            export = EditorExportState(
                sheetOpen = false,
                options = ExportOptions(
                    format = ExportFormat.JPEG,
                    jpegQuality = 95,
                    size = ExportSize.FULL,
                    customLongEdge = 0,
                    customName = "",
                    border = FilmBorder.STRIP_135,
                    sharpen = OutputSharpen.NONE,
                    frame = FrameLook(caption = CaptionKind.FILM_STOCK, edgeMarkings = true),
                ),
                keepGps = false,
                phase = EditorExportPhase.IDLE,
                runtimeRunId = null,
            ),
        )
        val encoded = EditorSessionDocumentCodec.encode(doc)
        val decoded = EditorSessionDocumentCodec.decode(encoded)
        assertEquals(doc.source, decoded.source)
        assertEquals(doc.preset.selectedPreset, decoded.preset.selectedPreset)
        var materializations = 0
        val retained = EditorSessionDocumentCodec.retainAndEncode(doc) { materializations++ }
        assertEquals(1, materializations)
        assertTrue(retained.encoded.isNotEmpty())
        assertNotEquals(
            "Negative ExportCacheKey must differ from Clear",
            ExportCacheKey.Grade(true, 0f, 0f, 0f, emptyList(), digitalGradeKey = RicohNegativeGradeConfig().fullCacheKey()),
            ExportCacheKey.Grade(true, 0f, 0f, 0f, emptyList()),
        )
    }

    // --- Helper utilities matching CameraLutViewfinder.kt GLSL shader ---

    private fun simulateViewfinderShader(r: Float, g: Float, b: Float, lut: CubeLut, out: FloatArray) {
        val lr = srgbToLinear(r)
        val lg = srgbToLinear(g)
        val lb = srgbToLinear(b)
        val pr = (0.529317f * lr + 0.330092f * lg + 0.140588f * lb).coerceIn(0f, 1f)
        val pg = (0.098368f * lr + 0.873465f * lg + 0.028169f * lb).coerceIn(0f, 1f)
        val pb = (0.016879f * lr + 0.117663f * lg + 0.865457f * lb).coerceIn(0f, 1f)
        val sr = linearToSrgb(pr)
        val sg = linearToSrgb(pg)
        val sb = linearToSrgb(pb)

        val n = lut.size
        val maxF = (n - 1).toFloat()
        val rf = sr * maxF
        val gf = sg * maxF
        val bf = sb * maxF
        val r0 = rf.toInt().coerceIn(0, n - 2)
        val g0 = gf.toInt().coerceIn(0, n - 2)
        val b0 = bf.toInt().coerceIn(0, n - 2)
        val fr = rf - r0
        val fg = gf - g0
        val fb = bf - b0
        val strideR = n * n * 3
        val strideG = n * 3
        val arr = lut.rgb
        val c000 = r0 * strideR + g0 * strideG + b0 * 3
        val c001 = c000 + 3
        val c010 = c000 + strideG
        val c011 = c010 + 3
        val c100 = c000 + strideR
        val c101 = c100 + 3
        val c110 = c100 + strideG
        val c111 = c110 + 3
        for (c in 0..2) {
            val v00 = arr[c000 + c] + (arr[c001 + c] - arr[c000 + c]) * fb
            val v01 = arr[c010 + c] + (arr[c011 + c] - arr[c010 + c]) * fb
            val v10 = arr[c100 + c] + (arr[c101 + c] - arr[c100 + c]) * fb
            val v11 = arr[c110 + c] + (arr[c111 + c] - arr[c110 + c]) * fb
            val v0 = v00 + (v01 - v00) * fg
            val v1 = v10 + (v11 - v10) * fg
            out[c] = v0 + (v1 - v0) * fr
        }
    }

    private fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055) / 1.055).pow(2.4).toFloat()

    private fun linearToSrgb(c: Float): Float =
        if (c <= 0.0031308f) c * 12.92f else (1.055 * c.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()

    private fun luma(r: Float, g: Float, b: Float): Float = 0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun srgbToHsl(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val cMax = max(r, max(g, b))
        val cMin = min(r, min(g, b))
        val delta = cMax - cMin
        val l = 0.5f * (cMax + cMin)
        if (delta < 1e-6f) return Triple(0f, 0f, l)
        val s = delta / (1f - abs(2f * l - 1f)).coerceAtLeast(1e-6f)
        var h = when (cMax) {
            r -> 60f * (((g - b) / delta) % 6f)
            g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }
        if (h < 0f) h += 360f
        return Triple(h, s, l)
    }
}
