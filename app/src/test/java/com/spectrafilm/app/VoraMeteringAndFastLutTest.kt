/*
 * Spektrafilm for Android — verification tests for:
 *   1. Zero hidden underexposure on default Camera2 metering & AutoNormalizer bright-sky inputs
 *   2. Legacy Sidecar & CaptureFilmRoll backward compatibility with removed high-contrast /
 *      highlight-protection fields (graceful unknown-key ignore, zero crash, zero dark bias)
 *   3. 33^3 3D LUT color/tone parity against exact per-pixel formulas for both Negative and Mono,
 *      plus r^2 vignette accuracy, zero-mean tiled grain verification, and 12MP fused throughput check
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.CameraRequestPolicy
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.app.editor.GrainDialParam
import com.spectrafilm.engine.ColorSpace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

class VoraMeteringAndFastLutTest {

    // -----------------------------------------------------------------------
    // 1. Default metering zero hidden underexposure (Camera2 AE & AutoNormalizer)
    // -----------------------------------------------------------------------

    @Test
    fun camera2AeCompensation_strictlyZeroAtDefaultEvAndFollowsManualDialOnly() {
        // Common hardware step sizes: 1/6 EV (-12..12), 1/3 EV (-6..6), 1/2 EV (-4..4).
        val hardwareConfigs = listOf(
            Triple(-12, 12, 1f / 6f),
            Triple(-6, 6, 1f / 3f),
            Triple(-4, 4, 0.5f),
        )
        for ((minStep, maxStep, stepSize) in hardwareConfigs) {
            // User EV = 0 -> Camera2 AE compensation steps MUST be strictly 0 (zero hidden bias).
            assertEquals(
                0,
                CameraRequestPolicy.clampEvCompensationSteps(0f, minStep, maxStep, stepSize),
            )
            // Positive & negative manual EV dials map symmetrically with zero silent negative offset.
            val plus1 = CameraRequestPolicy.clampEvCompensationSteps(+1.0f, minStep, maxStep, stepSize)
            val minus1 = CameraRequestPolicy.clampEvCompensationSteps(-1.0f, minStep, maxStep, stepSize)
            assertEquals(-minus1!!, plus1!!)
            assertTrue("Manual +1.0 EV must yield positive AE steps", plus1 > 0)
        }
    }

    @Test
    fun autoNormalizer_neverInjectsNegativeEvOnBrightSkySceneForBothJpgAndRaw() {
        // Bright overcast sky (40% white sky + 60% dark green mountain):
        // High p995 linear luminance must NEVER trigger negative highlight-guard backoff.
        for (p995 in floatArrayOf(0.85f, 1.2f, 2.5f, 4.0f, 8.0f)) {
            assertEquals(
                "computeHighlightGuardEv must stay strictly 0 for p995=$p995",
                0f,
                AutoNormalizer.computeHighlightGuardEv(p995, plannedEv = 0.30f),
                1e-6f,
            )
        }

        // JPG path: ISP already exposed the frame via Camera2 AE + user EV -> autoExposure strictly OFF.
        val jpgBrightSky = AutoNormalizer.resolveAutoExposureDecision(isRaw = false, rawMeteredEv = -1.55f)
        assertFalse(jpgBrightSky.enableAutoExposure)
        assertEquals(0f, jpgBrightSky.effectiveMeteredEv, 1e-6f)

        val jpgDark = AutoNormalizer.resolveAutoExposureDecision(isRaw = false, rawMeteredEv = +1.40f)
        assertFalse(jpgDark.enableAutoExposure)
        assertEquals(0f, jpgDark.effectiveMeteredEv, 1e-6f)

        // RAW path with bright sky yielding negative center-weighted meteredEv (-1.20 EV):
        // MUST block negative underexposure (autoExposure = false, effectiveMeteredEv = 0f).
        val rawBrightSky = AutoNormalizer.resolveAutoExposureDecision(isRaw = true, rawMeteredEv = -1.20f)
        assertFalse("RAW bright sky must not trigger negative autoExposure", rawBrightSky.enableAutoExposure)
        assertEquals(0f, rawBrightSky.effectiveMeteredEv, 1e-6f)

        // RAW path with genuinely dark linear sensor data (+2.10 EV): keeps positive lift so RAW never turns black.
        val rawUnderlitSensor = AutoNormalizer.resolveAutoExposureDecision(isRaw = true, rawMeteredEv = +2.10f)
        assertTrue(rawUnderlitSensor.enableAutoExposure)
        assertEquals(2.10f, rawUnderlitSensor.effectiveMeteredEv, 1e-5f)

        // Non-finite guard stays safe at 0.
        val rawNaN = AutoNormalizer.resolveAutoExposureDecision(isRaw = true, rawMeteredEv = Float.NaN)
        assertFalse(rawNaN.enableAutoExposure)
        assertEquals(0f, rawNaN.effectiveMeteredEv, 1e-6f)
    }

    // -----------------------------------------------------------------------
    // 2. Legacy Sidecar & FilmRoll backward compatibility (ignore unknown keys)
    // -----------------------------------------------------------------------

    @Test
    fun legacySidecarAndFilmRollWithRemovedHighContrastFieldsLoadSafelyWithoutCrash() {
        // Inject historical highlight-protection / high-contrast fields into a valid v1 Sidecar JSON.
        val freshClear = GrainDefaultLook.createParamsState()
        val baseJson = Presets.toJsonString(freshClear)
        assertFalse("New Sidecar must not emit removed highlightProtectionEv", baseJson.contains("highlightProtectionEv"))

        val legacyRoot = Presets.parseImportJson(baseJson)
        legacyRoot.getJSONObject("camera").apply {
            put("highlightProtectionEv", -0.7)
            put("rawHighlightProtection", true)
            put("highContrastMode", "AUTO_PROTECT")
            put("autoHighlightGuardEv", -0.45)
        }
        legacyRoot.put("highContrastLegacyEnum", "STRONG")
        val legacySidecarJson = legacyRoot.toString()

        // Must deserialize cleanly with zero crash and zero dark exposure bias.
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(legacySidecarJson), restored)
        OperationalParamLimits.validate(restored)
        assertEquals(GrainFilmLibrary.PRESET_ID_AIRY_400, restored.grainPresetId)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV, restored.exposureCompensationEv, 1e-4f)
        assertEquals(0f, GrainDialModel.readValue(restored, GrainDialParam.EXPOSURE), 1e-4f)

        // Re-serializing drops the removed legacy keys cleanly.
        val reEncoded = Presets.toJsonString(restored)
        assertFalse(reEncoded.contains("highlightProtectionEv"))
        assertFalse(reEncoded.contains("highContrastMode"))

        // Also test decodeLook (used by batch paste / copy-look) on legacy Sidecar JSON.
        val pasteTarget = GrainDefaultLook.createParamsState()
        Presets.decodeLook(Presets.parseImportJson(legacySidecarJson), pasteTarget)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV, pasteTarget.exposureCompensationEv, 1e-4f)

        // Legacy CaptureFilmRoll JSON containing removed `highlightProtectionEv` & unknown fields.
        val legacyRollJson = """
            {
              "version": 3,
              "items": [
                {
                  "id": "VORA_LEGACY_20261201",
                  "sourceUri": "content://com.spectrafilm.app.sharedsources/captured/VORA_LEGACY_20261201.dng",
                  "sourceName": "VORA_LEGACY_20261201.dng",
                  "isRaw": true,
                  "lensLabel": "1x",
                  "equivFocalMm": 23,
                  "capturedAtMs": 1700000000000,
                  "status": "READY",
                  "filmDisplayName": "Negative",
                  "highlightProtectionEv": -0.7,
                  "highContrastEnabled": true
                }
              ]
            }
        """.trimIndent()
        val decodedRecords = CaptureFilmRoll.decode(legacyRollJson)
        assertEquals(1, decodedRecords.size)
        assertEquals("VORA_LEGACY_20261201", decodedRecords[0].id)
        assertEquals("Negative", decodedRecords[0].filmDisplayName)
    }

    // -----------------------------------------------------------------------
    // 3. 33^3 3D LUT Color/Tone Parity for Negative & Mono + Spatial Fx Verification
    // -----------------------------------------------------------------------

    @Test
    fun negative33LutFusedPassMatchesExactPointwiseFormulaWithinStrictTolerance() {
        val cfg = RicohNegativeGradeConfig(
            exposureEv = RicohNegativeGrade.BASE_EXPOSURE_EV,
            wbTemp = RicohNegativeGrade.BASE_WB_TEMP,
            wbTint = RicohNegativeGrade.BASE_WB_TINT,
            highlights = RicohNegativeGrade.BASE_HIGHLIGHTS,
            shadows = RicohNegativeGrade.BASE_SHADOWS,
            saturation = RicohNegativeGrade.BASE_SATURATION,
            vibrance = RicohNegativeGrade.BASE_VIBRANCE,
            skinTone = RicohNegativeGrade.BASE_SKIN_TONE,
            vignette = 0f,
            grainPercent = 0f,
        )
        val wbMat = RicohNegativeGrade.linearSrgbWbMatrix(cfg.wbTemp, cfg.wbTint)
        val evGain = 2.0.pow(cfg.exposureEv.toDouble()).toFloat()

        // Create a >=65,536-pixel buffer so RicohNegativeGrade.applyInPlace takes the 33^3 LUT path.
        val w = 320
        val h = 240 // 76,800 pixels
        val patches = arrayOf(
            floatArrayOf(0.00f, 0.00f, 0.00f),
            floatArrayOf(0.10f, 0.10f, 0.10f),
            floatArrayOf(0.25f, 0.25f, 0.25f),
            floatArrayOf(0.50f, 0.50f, 0.50f),
            floatArrayOf(0.75f, 0.75f, 0.75f),
            floatArrayOf(0.90f, 0.90f, 0.90f),
            floatArrayOf(1.00f, 1.00f, 1.00f),
            floatArrayOf(0.78f, 0.28f, 0.26f), // Red
            floatArrayOf(0.82f, 0.62f, 0.48f), // Skin tone
            floatArrayOf(0.62f, 0.41f, 0.31f), // Deeper skin
            floatArrayOf(0.28f, 0.62f, 0.32f), // Mountain foliage green
            floatArrayOf(0.14f, 0.36f, 0.16f), // Deep forest green
            floatArrayOf(0.26f, 0.48f, 0.78f), // Sky blue
            floatArrayOf(0.85f, 0.75f, 0.35f), // Warm yellow
            floatArrayOf(0.58f, 0.32f, 0.66f), // Violet
            floatArrayOf(0.18f, 0.68f, 0.72f), // Cyan
        )
        val buf = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        for (i in 0 until w * h) {
            val p = patches[i % patches.size]
            fb.put(p[0]); fb.put(p[1]); fb.put(p[2])
        }
        buf.clear()

        RicohNegativeGrade.applyInPlace(
            data = buf,
            width = w,
            height = h,
            cs = ColorSpace.SRGB,
            cctfEncoded = true,
            config = cfg,
        )

        val outFb = buf.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val exact = FloatArray(3)
        var maxErr = 0f
        var sumErr = 0f
        for (idx in patches.indices) {
            val p = patches[idx]
            RicohNegativeGrade.evalPointwisePixel(p[0], p[1], p[2], cfg, wbMat, evGain, ColorSpace.SRGB, true, exact)
            for (c in 0..2) {
                val got = outFb.get(idx * 3 + c)
                val err = abs(exact[c] - got)
                if (err > maxErr) maxErr = err
                sumErr += err
            }
        }
        val meanErr = sumErr / (patches.size * 3)
        assertTrue("Negative 33^3 LUT max channel error exceeded 0.006: $maxErr", maxErr < 0.006f)
        assertTrue("Negative 33^3 LUT mean channel error exceeded 0.002: $meanErr", meanErr < 0.002f)
    }

    @Test
    fun mono33LutMatchesExactPointwiseFormulaAcrossRawHdrAndJpgSdrDomains() {
        val sdrSamples = listOf(
            Triple(0.00f, 0.00f, 0.00f),
            Triple(0.02f, 0.02f, 0.02f),
            Triple(0.08f, 0.08f, 0.08f),
            Triple(0.184f, 0.184f, 0.184f),
            Triple(0.45f, 0.45f, 0.45f),
            Triple(0.85f, 0.85f, 0.85f),
            Triple(1.00f, 1.00f, 1.00f),
            Triple(0.75f, 0.18f, 0.12f), // Red flower
            Triple(0.15f, 0.65f, 0.22f), // Green foliage
            Triple(0.12f, 0.30f, 0.80f), // Blue sky
            Triple(0.60f, 0.42f, 0.28f), // Skin
        )
        val hdrSamples = sdrSamples + listOf(
            Triple(1.50f, 1.50f, 1.50f),
            Triple(2.80f, 2.60f, 2.40f),
            Triple(4.50f, 4.50f, 4.50f),
        )

        for ((domain, samples) in listOf(
            MonoInputDomain.JPG_SDR to sdrSamples,
            MonoInputDomain.RAW_HDR to hdrSamples,
        )) {
            val lut = MonoPointwiseGrade.bakePointwiseLumaLut(
                domain = domain,
                exposureEv = 0f,
                contrastGamma = 1.18f,
                highlightsPct = -15f,
            )
            var maxErr = 0f
            var sumErr = 0f
            for ((r, g, b) in samples) {
                val exact = MonoPointwiseGrade.evalPointwiseLuma(
                    rLin = r,
                    gLin = g,
                    bLin = b,
                    exposureEv = 0f,
                    contrastGamma = 1.18f,
                    highlightsPct = -15f,
                )
                val ur = MonoPointwiseGrade.encodeShaper(r, domain)
                val ug = MonoPointwiseGrade.encodeShaper(g, domain)
                val ub = MonoPointwiseGrade.encodeShaper(b, domain)
                val fromLut = MonoPointwiseGrade.sampleLumaLut3d(lut, ur, ug, ub)
                val err = abs(exact - fromLut)
                if (err > maxErr) maxErr = err
                sumErr += err
            }
            val meanErr = sumErr / samples.size
            assertTrue("Mono $domain 33^3 LUT max error exceeded 0.008: $maxErr", maxErr < 0.008f)
            assertTrue("Mono $domain 33^3 LUT mean error exceeded 0.0025: $meanErr", meanErr < 0.0025f)
        }

        // Verify MonoFastPipeline.renderFusedToArgb emits strictly monochrome RGB (R == G == B)
        // with natural corner vignette darkening and zero-mean silver grain.
        val w = 320
        val h = 240
        val srcBuf = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
        val sfb = srcBuf.asFloatBuffer()
        for (i in 0 until w * h) {
            sfb.put(0.184f); sfb.put(0.184f); sfb.put(0.184f)
        }
        srcBuf.clear()
        val lumaLut = MonoPointwiseGrade.bakePointwiseLumaLut(MonoInputDomain.RAW_HDR)
        val noGrain = IntArray(w * h)
        MonoFastPipeline.renderFusedToArgb(
            srcBuffer = srcBuf,
            width = w,
            height = h,
            lumaLut = lumaLut,
            domain = MonoInputDomain.RAW_HDR,
            evGain = 1f,
            vignette = -20f,
            grainPercent = 0f,
            dstArgb = noGrain,
        )
        // Strictly monochrome across every pixel & corner darker than center
        for (px in noGrain) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            assertEquals(r, g)
            assertEquals(g, b)
        }
        val centerByte = noGrain[(h / 2) * w + (w / 2)] and 0xFF
        val cornerByte = noGrain[0] and 0xFF
        assertTrue("Mono vignette corner ($cornerByte) should be darker than center ($centerByte)", cornerByte < centerByte - 5)

        val withGrain = IntArray(w * h)
        MonoFastPipeline.renderFusedToArgb(
            srcBuffer = srcBuf,
            width = w,
            height = h,
            lumaLut = lumaLut,
            domain = MonoInputDomain.RAW_HDR,
            evGain = 1f,
            vignette = -20f,
            grainPercent = 45f,
            dstArgb = withGrain,
        )
        var sumDiff = 0.0
        var sumSq = 0.0
        for (i in noGrain.indices) {
            val px = withGrain[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            assertEquals("Mono grain must keep R == G == B", r, g)
            assertEquals("Mono grain must keep R == G == B", g, b)
            val d = (r - (noGrain[i] and 0xFF)).toDouble()
            sumDiff += d
            sumSq += d * d
        }
        val meanDiff = sumDiff / noGrain.size
        val stdDiff = sqrt(sumSq / noGrain.size)
        assertTrue("Mono grain must stay zero-mean (meanDiff=$meanDiff)", abs(meanDiff) < 1.0)
        assertTrue("Mono 45% silver grain must show crisp visible texture (std=$stdDiff)", stdDiff in 3.0..20.0)
    }

    @Test
    fun spatialFx_r2VignetteMatchesExactSqrtFormulaAndGrainTilesAreStrictlyZeroMean() {
        // 1. Verify r^2 vignette LUT matches exact sqrt + exp across full normalized diagonal [0..1.2].
        val vignettePct = -18f
        val vignetteEvAtCorner = (vignettePct / 100f) * 1.8f
        val lut = FastSpatialFilmFx.buildVignetteGainByR2Lut(vignettePct)
        var maxVigErr = 0f
        for (i in 0..200) {
            val rNorm = (i / 200f) * 1.2f
            val r2 = rNorm * rNorm
            val u = ((rNorm - 0.35f) / 0.65f).coerceIn(0f, 1f)
            val falloff = u * u * (3f - 2f * u)
            val t = falloff * falloff
            val exact = if (t > 1e-4f) exp(vignetteEvAtCorner * t * 0.6931472f) else 1f
            val fast = FastSpatialFilmFx.lookupVignetteGain(lut, r2)
            val err = abs(exact - fast)
            if (err > maxVigErr) maxVigErr = err
        }
        assertTrue("r^2 vignette LUT max error exceeded 0.0005: $maxVigErr", maxVigErr < 0.0005f)

        // 2. Verify all 4 pre-generated 256x256 organic grain tiles are strictly zero-mean & non-degenerate.
        val tiles = FastSpatialFilmFx.GRAIN_TILES
        assertEquals(4, tiles.size)
        for ((ch, tile) in tiles.withIndex()) {
            assertEquals(FastSpatialFilmFx.NOISE_TILE_SIZE * FastSpatialFilmFx.NOISE_TILE_SIZE, tile.size)
            var sum = 0.0
            var sumSq = 0.0
            for (v in tile) {
                sum += v
                sumSq += v * v
            }
            val mean = sum / tile.size
            val std = sqrt(sumSq / tile.size)
            assertTrue("Tile $ch mean must be 0, got $mean", abs(mean) < 1e-5)
            assertTrue("Tile $ch std must reflect organic bell distribution, got $std", std in 0.20..0.75)
        }
    }

    @Test
    fun benchmark12MpFusedNegativeAndMonoMeetsThroughputTarget() {
        // Measure exact 12MP (4000x3000) wall-clock latency for the new fused 33^3 LUT + r^2 vignette
        // + pre-baked tiled grain paths (both Negative and Mono).
        val w = 4000
        val h = 3000
        val n = w * h
        val buf = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        val row = FloatArray(w * 3)
        for (x in 0 until w) {
            val v = (x.toFloat() / w)
            row[x * 3] = v * 0.8f
            row[x * 3 + 1] = v * 0.6f + 0.1f
            row[x * 3 + 2] = v * 0.4f + 0.2f
        }
        for (y in 0 until h) {
            fb.put(row)
        }
        buf.clear()

        // Warm up JIT & tiles once on a small frame
        FastSpatialFilmFx.GRAIN_TILES
        val negCfg = RicohNegativeGradeConfig()
        val tNegLut0 = System.nanoTime()
        RicohNegativeGrade.prewarmPointwiseLut(ColorSpace.SRGB, true, negCfg)
        val negLutBakeMs = (System.nanoTime() - tNegLut0) / 1_000_000L

        val tNegRun0 = System.nanoTime()
        RicohNegativeGrade.applyInPlace(
            data = buf,
            width = w,
            height = h,
            cs = ColorSpace.SRGB,
            cctfEncoded = true,
            config = negCfg,
        )
        val negFusedMs = (System.nanoTime() - tNegRun0) / 1_000_000L

        val tMonoLut0 = System.nanoTime()
        val monoLut = MonoPointwiseGrade.bakePointwiseLumaLut(MonoInputDomain.RAW_HDR)
        val monoLutBakeMs = (System.nanoTime() - tMonoLut0) / 1_000_000L

        val dstArgb = IntArray(n)
        buf.clear()
        val tMonoRun0 = System.nanoTime()
        MonoFastPipeline.renderFusedToArgb(
            srcBuffer = buf,
            width = w,
            height = h,
            lumaLut = monoLut,
            domain = MonoInputDomain.RAW_HDR,
            evGain = 1.0f,
            vignette = -5f,
            grainPercent = 45f,
            dstArgb = dstArgb,
        )
        val monoFusedMs = (System.nanoTime() - tMonoRun0) / 1_000_000L

        println(
            "BENCH_12MP: negLutBake=${negLutBakeMs}ms negFused12Mp=${negFusedMs}ms " +
                "monoLutBake=${monoLutBakeMs}ms monoFused12Mp=${monoFusedMs}ms",
        )
        assertTrue("12MP Negative fused pass too slow: ${negFusedMs}ms", negFusedMs < 1500L)
        assertTrue("12MP Mono fused pass too slow: ${monoFusedMs}ms", monoFusedMs < 1500L)
    }
}
