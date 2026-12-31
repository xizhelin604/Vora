/*
 * Spektrafilm for Android — unit tests for RAW <-> Preview alignment fixes:
 *   1. DngGainMapApplier: Big-Endian OpcodeList2 parsing, non-GainMap opcode skipping,
 *      malformed/absent silent skip, landscape & portrait (EXIF 6/8) orientation alignment,
 *      M_cam2pro * diag(gR,gG,gB) * M_pro2cam chromatic shading + highlight protection,
 *      positive BaselineExposure consumption, and 12MP in-place throughput.
 *   2. AutoNormalizer: AS_SHOT RAW zero gray-world WB pull when trustAsShotWb = true.
 *   3. AutoNormalizer: High-contrast dusk shadow lift with shoulder & indoor midtone guards.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class RawPreviewAlignmentTest {
    @Test fun versionedNegativeAndPhotoMetadataSurviveLookSwitches() {
        val negative = GrainFilmLibrary.findQuickPresetById("ricoh_negative")!!
        val state = GrainFilmLibrary.createParamsState(negative)
        assertEquals(NegativeRenderRoute.NEGATIVE_RAW_NEUTRAL_THEN_DIGITAL, RicohNegativePipeline.routeFor(state, true))
        val legacy = Presets.encode(state)
        state.baselineVersion = CameraBaseRender.VERSION
        state.autoExposure = false
        val curve = listOf(0f, 0f, .1f, .25f, .5f, .8f, .8f, .94f, 1f, 1f)
        val base = CameraBaseMetadata(List(3) { curve }, listOf(64f, 64f, 64f, 64f), .33f)
        state.sourceCameraMetadata = SourceCameraMetadata(cameraBase = base)
        val saved = Presets.encode(state)
        val restored = ParamsState()
        Presets.decode(saved, restored)
        assertEquals(base, restored.sourceCameraMetadata.cameraBase)
        GrainFilmLibrary.applyOriginalToEditor(restored)
        GrainFilmLibrary.applyPresetToEditor(restored, negative)
        Presets.decodeLook(legacy, restored)
        assertFalse(restored.autoExposure)
        assertEquals(NegativeRenderRoute.NEGATIVE_JPG_DIGITAL_ONLY, RicohNegativePipeline.routeFor(restored, true))
        val old = ParamsState()
        Presets.decode(legacy, old)
        Presets.decodeLook(saved, old)
        assertEquals(1, old.baselineVersion)
        assertNull(old.sourceCameraMetadata.cameraBase)
    }

    @Test fun miredInterpolationAndToneCurveGuards() {
        val mid = 2f / (1f / 2856f + 1f / 6504f)
        assertEquals(.5f, DngColorTransform.weight(mid, 6504f, 2856f), 1e-5f)
        assertEquals(1f, DngColorTransform.weight(1900f, 6504f, 2856f), 0f)
        assertFalse(CameraBaseRender.usable(emptyList()))
        for (gamma in listOf(1.0, 2.2, 2.4)) {
            assertFalse(CameraBaseRender.usable((0..16).flatMap {
                listOf(it / 16f, Math.pow(it / 16.0, 1.0 / gamma).toFloat())
            }))
        }
        assertTrue(CameraBaseRender.usable(listOf(0f, 0f, .1f, .25f, .5f, .8f, .8f, .94f, 1f, 1f)))
        var last = -1f
        for (i in 0..4000) {
            val value = CameraBaseRender.filmic(i * .001f)
            assertTrue(value in last..1f)
            last = value
        }
        assertTrue(CameraBaseRender.filmic(.02f) < .01f)
        assertTrue(CameraBaseRender.filmic(2f) < .9f)
    }

    @Test fun sharedShoulderOnlyChangesHighlightsAndKeepsHue() {
        val lut = CubeLut(2, FloatArray(24) { if (it < 3) .2f else .8f })
        GrainLutCache.foldHighlightShoulder(lut, 0f)
        assertEquals(.8f, lut.rgb.last(), 0f)
        GrainLutCache.foldHighlightShoulder(lut, -15f)
        assertEquals(.2f, lut.rgb[0], 0f)
        assertEquals(MonoPointwiseGrade.applyMonochromeHighlightShoulder(.8f, -15f), lut.rgb.last(), 1e-6f)
    }

    @Test fun hardwareCurveIsOnlyUsedForValidatedCaptureMetadata() {
        val curve = listOf(0f, 0f, .1f, .25f, .18f, .46f, .5f, .8f, .8f, .94f, 1f, 1f)
        val camera = CameraBaseMetadata(List(3) { curve })
        uniformLinearImage(32, 32, .02f, .02f, .02f).use { image ->
            assertTrue(CameraBaseRender.apply(image, camera).hardware)
        }
        val identity = listOf(0f, 0f, 1f, 1f)
        uniformLinearImage(32, 32, .02f, .02f, .02f).use { image ->
            assertFalse(CameraBaseRender.apply(image, CameraBaseMetadata(List(3) { identity })).hardware)
        }
        for (t in listOf(0f, .5f, 1f)) {
            assertTrue(CameraBaseRender.filmic(.8f, t) in .57f.. .68f)
            assertTrue(CameraBaseRender.filmic(.02f, t) < .01f)
        }
    }

    @Test fun cameraBaseNeutralAndFloatPrecision() {
        uniformLinearImage(16, 16, .02f, .02f, .02f).use { image ->
            val result = CameraBaseRender.apply(image, CameraBaseMetadata(manual = true))
            assertFalse(result.hardware)
            image.acquireDataLease().use { lease ->
                val f = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (c in 0..2) assertEquals(CameraBaseRender.filmic(.16f), f[c], 1e-4f)
            }
        }
    }


    // -----------------------------------------------------------------------
    // 1. DngGainMapApplier: Big-Endian OpcodeList2, multi-opcode skip, safety
    // -----------------------------------------------------------------------

    @Test
    fun parseOpcodeList2_strictlyBigEndianAndSkipsNonGainMapOpcodes() {
        // Build a Big-Endian OpcodeList2 with:
        //   Op[0]: OpcodeID = 4 (FixBadPixelsConstant) -> 12 bytes payload -> must be skipped
        //   Op[1]: OpcodeID = 9 (GainMap) 2x2 grid: TL=4.0, TR=2.0, BL=3.0, BR=1.0
        //   Op[2]: OpcodeID = 5 (FixBadPixelsList) -> 8 bytes payload -> must be skipped
        val gainPayload = buildGainMapPayloadBE(
            top = 0, left = 0, bottom = 100, right = 200,
            plane = 0, planes = 1, rowPitch = 1, colPitch = 1,
            ptsV = 2, ptsH = 2, spV = 1.0, spH = 1.0, origV = 0.0, origH = 0.0,
            mapPlanes = 1,
            gains = floatArrayOf(4.0f, 2.0f, 3.0f, 1.0f),
        )
        val opList = buildOpcodeListBE(
            listOf(
                4 to ByteArray(12) { 0x55 },
                9 to gainPayload,
                5 to ByteArray(8) { 0x22 },
            ),
        )

        val parsed = DngGainMapApplier.parseOpcodeListGainMap(opList)
        assertNotNull("GainMap after non-GainMap opcode must parse", parsed)
        val gm = parsed!!.greenPlane
        assertEquals(2, gm.mapPointsV)
        assertEquals(2, gm.mapPointsH)
        assertEquals(4.0f, gm.sample(0f, 0f), 1e-4f)
        assertEquals(2.0f, gm.sample(200f, 0f), 1e-4f)
        assertEquals(3.0f, gm.sample(0f, 100f), 1e-4f)
        assertEquals(1.0f, gm.sample(200f, 100f), 1e-4f)
        assertEquals(2.5f, gm.sample(100f, 50f), 1e-4f) // exact bilinear center average
    }

    @Test
    fun parseMetadata_malformedOrMissingOpcodeListNeverThrows() {
        assertNull(DngGainMapApplier.parseMetadata(ByteArray(0)))
        assertNull(DngGainMapApplier.parseMetadata("not a tiff file at all".toByteArray()))
        assertNull(DngGainMapApplier.parseOpcodeListGainMap(ByteArray(2)))
        // Truncated opcode list claiming 5 opcodes in 8 bytes
        val corrupt = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(5).putInt(9).array()
        assertNull(DngGainMapApplier.parseOpcodeListGainMap(corrupt))
    }

    @Test
    fun gainMapOrientationAlignment_portraitExif6MatchesRotatedCornersWithout90DegError() {
        // Sensor is landscape 400x200 with asymmetric corner gains:
        //   Sensor TL(0,0)=4.0, TR(400,0)=2.0, BL(0,200)=3.0, BR(400,200)=1.0
        val gmPlane = DngGainMapPlane(
            top = 0, left = 0, bottom = 200, right = 400,
            plane = 0, planes = 1, rowPitch = 1, colPitch = 1,
            mapPointsV = 2, mapPointsH = 2,
            mapSpacingV = 1.0, mapSpacingH = 1.0,
            mapOriginV = 0.0, mapOriginH = 0.0,
            mapPlanes = 1,
            gains = floatArrayOf(4.0f, 2.0f, 3.0f, 1.0f),
        )
        val parsed = ParsedDngGainMap(gmPlane, gmPlane, gmPlane, maxChromaRatioDelta = 0f)
        // EXIF Orientation 6 = 90 deg CW -> upright portrait image is 200x400:
        //   Upright TL (0,0) <- Sensor BL (0,200) -> gain 3.0
        //   Upright TR (199,0) <- Sensor TL (0,0) -> gain 4.0
        //   Upright BL (0,399) <- Sensor BR (400,200) -> gain 1.0
        //   Upright BR (199,399) <- Sensor TR (400,0) -> gain 2.0
        val meta = DngOpticalMetadata(
            gainMap = parsed,
            orientation = 6,
            rawWidth = 400,
            rawHeight = 200,
            activeTop = 0,
            activeLeft = 0,
            activeBottom = 200,
            activeRight = 400,
            cropLeft = 0.0,
            cropTop = 0.0,
            cropWidth = 400.0,
            cropHeight = 200.0,
            hasValidAsShotNeutral = true,
            asShotNeutral = floatArrayOf(0.5f, 1f, 0.5f),
            camToProPhoto = null,
            proPhotoToCam = null,
        )

        val w = 200
        val h = 400
        val img = uniformLinearImage(w, h, 0.1f, 0.1f, 0.1f)
        img.use {
            val stats = DngGainMapApplier.applyInPlace(it, meta)
            assertTrue(stats.appliedGainMap)
            assertFalse(stats.usedChromaticMatrix)
            it.acquireDataLease().use { lease ->
                val fb = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
                fun redAt(x: Int, y: Int): Float = fb.get((y * w + x) * 3)
                assertEquals(0.30f, redAt(0, 0), 0.02f)         // Upright TL <- Sensor BL (3.0x)
                assertEquals(0.40f, redAt(w - 1, 0), 0.02f)     // Upright TR <- Sensor TL (4.0x)
                assertEquals(0.10f, redAt(0, h - 1), 0.02f)     // Upright BL <- Sensor BR (1.0x)
                assertEquals(0.20f, redAt(w - 1, h - 1), 0.02f) // Upright BR <- Sensor TR (2.0x)
            }
        }
    }

    @Test
    fun gainMapChromaticMatrixAndHighlightProtection_avoidsClippedHighlightColorCast() {
        // Construct chromatic shading with gR=2.2, gG=2.0, gB=1.8 (10% R/G and B/G delta).
        fun constPlane(v: Float) = DngGainMapPlane(
            top = 0, left = 0, bottom = 10, right = 10,
            plane = 0, planes = 1, rowPitch = 2, colPitch = 2,
            mapPointsV = 2, mapPointsH = 2,
            mapSpacingV = 1.0, mapSpacingH = 1.0,
            mapOriginV = 0.0, mapOriginH = 0.0,
            mapPlanes = 1,
            gains = floatArrayOf(v, v, v, v),
        )
        val parsed = ParsedDngGainMap(
            redPlane = constPlane(2.2f),
            greenPlane = constPlane(2.0f),
            bluePlane = constPlane(1.8f),
            maxChromaRatioDelta = 0.10f,
        )
        // Non-trivial invertible cam->ProPhoto matrix (sRGB-like primaries)
        val camToPro = floatArrayOf(
            0.85f, 0.12f, 0.03f,
            0.08f, 0.88f, 0.04f,
            0.02f, 0.10f, 0.88f,
        )
        val proToCam = DngGainMapApplier.invert3x3(camToPro)!!
        val meta = DngOpticalMetadata(
            gainMap = parsed,
            orientation = 1,
            rawWidth = 10,
            rawHeight = 10,
            activeTop = 0,
            activeLeft = 0,
            activeBottom = 10,
            activeRight = 10,
            cropLeft = 0.0,
            cropTop = 0.0,
            cropWidth = 10.0,
            cropHeight = 10.0,
            hasValidAsShotNeutral = true,
            asShotNeutral = floatArrayOf(0.5f, 1f, 0.5f),
            camToProPhoto = camToPro,
            proPhotoToCam = proToCam,
        )

        // Pixel 0: midtone neutral (0.20, 0.20, 0.20) -> should receive chromatic matrix shading (R > G > B)
        // Pixel 1: clipped highlight (1.00, 1.00, 1.00) -> highlight protection must keep R == G == B (no cast)
        val buf = ByteBuffer.allocateDirect(2 * 3 * 4).order(ByteOrder.nativeOrder())
        buf.asFloatBuffer().put(floatArrayOf(0.20f, 0.20f, 0.20f, 1.00f, 1.00f, 1.00f))
        LinearImage(buf, 2, 1, "ProPhoto RGB").use { img ->
            val stats = DngGainMapApplier.applyInPlace(img, meta, baselineExposureEv = 0f)
            assertTrue(stats.appliedGainMap)
            assertTrue(stats.usedChromaticMatrix)
            img.acquireDataLease().use { lease ->
                val fb = lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val midR = fb.get(0); val midG = fb.get(1); val midB = fb.get(2)
                assertTrue("Midtone should apply chromatic shading (R > G > B): ($midR, $midG, $midB)", midR > midG && midG > midB)
                val hiR = fb.get(3); val hiG = fb.get(4); val hiB = fb.get(5)
                assertEquals("Clipped highlight must stay neutral (no pink/cyan cast)", hiR, hiG, 1e-4f)
                assertEquals("Clipped highlight must stay neutral (no pink/cyan cast)", hiG, hiB, 1e-4f)
                assertEquals(2.0f, hiG, 1e-4f)
            }
        }
    }

    @Test
    fun baselineExposure_onlyPositiveValuesScaleLinearPixels() {
        val imgPos = uniformLinearImage(4, 4, 0.10f, 0.10f, 0.10f)
        imgPos.use {
            val stats = DngGainMapApplier.applyInPlace(it, metadata = null, baselineExposureEv = +1.0f)
            assertFalse(stats.appliedGainMap)
            assertEquals(1.0f, stats.appliedBaselineExposureEv, 1e-5f)
            it.acquireDataLease().use { lease ->
                assertEquals(0.20f, lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer().get(0), 1e-4f)
            }
        }
        val imgNeg = uniformLinearImage(4, 4, 0.10f, 0.10f, 0.10f)
        imgNeg.use {
            val stats = DngGainMapApplier.applyInPlace(it, metadata = null, baselineExposureEv = -0.5f)
            assertEquals(0f, stats.appliedBaselineExposureEv, 1e-5f)
            it.acquireDataLease().use { lease ->
                assertEquals(0.10f, lease.data.order(ByteOrder.nativeOrder()).asFloatBuffer().get(0), 1e-4f)
            }
        }
    }

    // -----------------------------------------------------------------------
    // 2. AutoNormalizer: AS_SHOT RAW zero gray-world WB pull
    // -----------------------------------------------------------------------

    @Test
    fun computeAutoWb_trustAsShotWbProducesZeroGrayWorldOffsetWhileKeepingPresetBase() {
        // Warm indoor tungsten-like frame (strong R > G > B).
        val warmImg = uniformLinearImage(64, 64, 0.36f, 0.22f, 0.11f)
        warmImg.use { img ->
            val trusted = AutoNormalizer.computeAutoWb(
                linearImage = img,
                baseWbTemp = 0f,
                baseWbTint = 4f,
                isMonochrome = false,
                trustAsShotWb = true,
            )
            assertEquals("AS_SHOT RAW must have 0 autoWbTemp", 0f, trusted.autoWbTemp, 1e-6f)
            assertEquals("AS_SHOT RAW must have 0 autoWbTint", 0f, trusted.autoWbTint, 1e-6f)
            assertEquals(0f, trusted.totalWbTemp, 1e-6f)
            assertEquals(4f, trusted.totalWbTint, 1e-6f)
            assertTrue("p995Luma must still be collected", trusted.p995Luma > 0.2f)

            // Non-trusted (e.g. legacy / non-AsShotNeutral) still applies gray-world damping.
            val legacy = AutoNormalizer.computeAutoWb(
                linearImage = img,
                baseWbTemp = 0f,
                baseWbTint = 4f,
                isMonochrome = false,
                trustAsShotWb = false,
            )
            assertTrue("Untrusted warm frame should pull negative autoWbTemp: ${legacy.autoWbTemp}", legacy.autoWbTemp < -5f)
        }
    }

    // -----------------------------------------------------------------------
    // 3. AutoNormalizer: High-contrast shadow lift with highlight & indoor guards
    // -----------------------------------------------------------------------

    @Test
    fun highContrastShadowLift_recoversDuskShadowsWithoutBlowingSkyOrWashingIndoor() {
        // 1) Balanced normal scene (skewEv = log2(0.18 / 0.14) = 0.36 EV <= 1.5 EV): strictly 0 lift.
        val balanced = HighContrastMeteringStats(
            cwMeanLuma = 0.18f,
            cwGeoLumaClip90 = 0.14f,
            p50Luma = 0.15f,
            p95Luma = 0.45f,
            p995Luma = 0.65f,
        )
        assertEquals(
            0f,
            AutoNormalizer.computeHighContrastShadowLiftEv(balanced, effectiveEngineEv = 0f, baseEv = 0.30f),
            1e-6f,
        )

        // 2) Dusk high-contrast scene (like V2324A 174010 after GainMap):
        //    cwMean=0.0209, cwGeo=0.0029 (skew=2.85 EV), p50=0.0024, p95=0.0764, engineEv=3.14
        val dusk = HighContrastMeteringStats(
            cwMeanLuma = 0.0209f,
            cwGeoLumaClip90 = 0.0029f,
            p50Luma = 0.0024f,
            p95Luma = 0.0764f,
            p995Luma = 0.0878f,
        )
        val duskLift = AutoNormalizer.computeHighContrastShadowLiftEv(dusk, effectiveEngineEv = 3.14f, baseEv = 0.30f)
        assertTrue("Dusk high-contrast RAW should get meaningful shadow lift (got $duskLift)", duskLift in 0.45f..0.75f)
        val projectedSkyP95 = dusk.p95Luma * Math.pow(2.0, (3.14f + 0.30f + duskLift).toDouble()).toFloat()
        assertTrue("Sky p95 must stay within film shoulder <= 1.36 (got $projectedSkyP95)", projectedSkyP95 <= 1.36f)

        // 3) Extreme backlit sky already at shoulder limit (projected p95 >= 1.35): lift clamped to 0.
        val blownSky = HighContrastMeteringStats(
            cwMeanLuma = 0.25f,
            cwGeoLumaClip90 = 0.03f,
            p50Luma = 0.03f,
            p95Luma = 1.40f,
            p995Luma = 2.00f,
        )
        assertEquals(
            "Must not lift when sky p95 is already at film shoulder",
            0f,
            AutoNormalizer.computeHighContrastShadowLiftEv(blownSky, effectiveEngineEv = 0f, baseEv = 0.30f),
            1e-5f,
        )
    }

    // -----------------------------------------------------------------------
    // 4. Optional local V2324A real DNG parsing & 12MP timing smoke test
    // -----------------------------------------------------------------------

    @Test
    fun realV2324aDngSamples_parseGainMapAndBenchmark12MpInPlace() {
        val sampleDir = File(System.getenv("VORA_DNG_SAMPLES") ?: return)
        val sample = File(sampleDir, "VORA_20261228_174010_136_2.dng")
        if (!sample.isFile) return // Skip silently in CI environments without local samples

        val meta = DngGainMapApplier.parseMetadata(sample)
        assertNotNull("Real V2324A DNG must parse metadata", meta)
        assertNotNull("Real V2324A DNG must parse OpcodeList2 GainMap", meta!!.gainMap)
        assertTrue(meta.isDng)
        assertNotNull(meta.transform)
        assertEquals(6, meta.orientation)
        assertTrue(meta.hasValidAsShotNeutral)
        assertNotNull(meta.camToProPhoto)
        assertNotNull(meta.proPhotoToCam)
        assertTrue("V2324A should detect >= 5% chromatic shading delta", meta.gainMap!!.maxChromaRatioDelta > 0.05f)

        // Benchmark 12MP upright portrait (3056x4080) in-place GainMap application
        val w = 3056
        val h = 4080
        val img = uniformLinearImage(w, h, 0.05f, 0.05f, 0.05f)
        img.use {
            val stats = DngGainMapApplier.applyInPlace(it, meta)
            println("BENCH_GAINMAP_12MP: matrix=${stats.usedChromaticMatrix} elapsed=${stats.elapsedMs}ms (${w}x$h)")
            assertTrue(stats.appliedGainMap)
            assertTrue(stats.usedChromaticMatrix)
            assertTrue(stats.elapsedMs >= 0L)
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private fun uniformLinearImage(w: Int, h: Int, r: Float, g: Float, b: Float): LinearImage {
        val buf = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
        val fb = buf.asFloatBuffer()
        val row = FloatArray(w * 3)
        for (x in 0 until w) {
            row[x * 3] = r
            row[x * 3 + 1] = g
            row[x * 3 + 2] = b
        }
        for (y in 0 until h) fb.put(row)
        buf.clear()
        return LinearImage(buf, w, h, "ProPhoto RGB")
    }

    private fun buildOpcodeListBE(opcodes: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeU32BE(v: Int) {
            val b = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()
            out.write(b)
        }
        writeU32BE(opcodes.size)
        for ((id, payload) in opcodes) {
            writeU32BE(id)
            writeU32BE(0x01030000)
            writeU32BE(1)
            writeU32BE(payload.size)
            out.write(payload)
        }
        return out.toByteArray()
    }

    private fun buildGainMapPayloadBE(
        top: Int, left: Int, bottom: Int, right: Int,
        plane: Int, planes: Int, rowPitch: Int, colPitch: Int,
        ptsV: Int, ptsH: Int, spV: Double, spH: Double, origV: Double, origH: Double,
        mapPlanes: Int, gains: FloatArray,
    ): ByteArray {
        val buf = ByteBuffer.allocate(76 + gains.size * 4).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(top).putInt(left).putInt(bottom).putInt(right)
        buf.putInt(plane).putInt(planes).putInt(rowPitch).putInt(colPitch)
        buf.putInt(ptsV).putInt(ptsH)
        buf.putDouble(spV).putDouble(spH).putDouble(origV).putDouble(origH)
        buf.putInt(mapPlanes)
        for (g in gains) buf.putFloat(g)
        return buf.array()
    }
}
