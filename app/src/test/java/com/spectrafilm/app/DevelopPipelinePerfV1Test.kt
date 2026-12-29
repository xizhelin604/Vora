package com.spectrafilm.app

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.engine.ColorSpace
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Phase 1 develop-pipeline optimization baseline & regression suite:
 *   1. Deterministic synthetic test image pixel checksums locked BEFORE optimization for
 *      halation preset ("Clear" / "Tungsten") and no-halation / B&W presets ("Negative" / "Mono").
 *   2. Dynamic preset short-circuit rules (halation=0 / off, B&W / couplers=0, grain=0).
 *   3. Single-threaded GPU session affinity & background/low-memory safe release + lazy rebuild.
 *   4. Single-pass JPEG + EXIF injection pixel/EXIF/ICC parity against legacy ExifInterface rewrite.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DevelopPipelinePerfV1Test {

    companion object {
        private const val W = 64
        private const val H = 48

        // Locked pre-optimization SHA-256 pixel checksums recorded before Phase 1 edits.
        private const val BASELINE_CLEAR_ARGB_SHA256 =
            "8f979b3b3029fd22bdde9fa3f26f3c029168add2db4ccf1394e3cdd522310b2c"
        private const val BASELINE_MONO_ARGB_SHA256 =
            "17eded51d7ee1a0757df81b1b37c18e7d8b65f9d2e7d812202e27eed5f691488"
        private const val BASELINE_JPEG_DECODED_SHA256 =
            "53c6859c9b70c47fd35bd68a0f642a2cf1b1e7fc5acddea3c212262892b61765"

        private fun syntheticDisplayFloatBuffer(): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(W * H * 3 * 4).order(ByteOrder.nativeOrder())
            val fb = buf.asFloatBuffer()
            for (y in 0 until H) {
                val v = y.toFloat() / (H - 1)
                for (x in 0 until W) {
                    val u = x.toFloat() / (W - 1)
                    var r = (0.08f + 0.72f * u + 0.12f * v).coerceIn(0f, 1f)
                    var g = (0.10f + 0.58f * v + 0.14f * (1f - u)).coerceIn(0f, 1f)
                    var b = (0.06f + 0.64f * (1f - u) + 0.16f * v).coerceIn(0f, 1f)
                    if (x in 8..23 && y in 16..31) {
                        r = 0.78f; g = 0.58f; b = 0.46f
                    }
                    val dx = x - 48
                    val dy = y - 28
                    if (dx * dx + dy * dy <= 25) {
                        r = 0.99f; g = 0.96f; b = 0.92f
                    }
                    fb.put(r); fb.put(g); fb.put(b)
                }
            }
            buf.rewind()
            return buf
        }

        private fun syntheticBwDisplayFloatBuffer(): ByteBuffer {
            val buf = ByteBuffer.allocateDirect(W * H * 3 * 4).order(ByteOrder.nativeOrder())
            val fb = buf.asFloatBuffer()
            for (y in 0 until H) {
                val v = y.toFloat() / (H - 1)
                for (x in 0 until W) {
                    val u = x.toFloat() / (W - 1)
                    val luma = (0.05f + 0.60f * u + 0.30f * v).coerceIn(0f, 1f)
                    fb.put(luma); fb.put(luma); fb.put(luma)
                }
            }
            buf.rewind()
            return buf
        }

        private fun sha256Argb(bitmap: Bitmap): String {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(pixels.size * 4)
            var o = 0
            for (p in pixels) {
                bytes[o++] = (p ushr 24).toByte()
                bytes[o++] = (p ushr 16).toByte()
                bytes[o++] = (p ushr 8).toByte()
                bytes[o++] = p.toByte()
            }
            return md.digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    @Test
    fun pixelChecksums_matchLockedPreOptimizationBaselines_andSinglePassExifMatchesLegacy() {
        val clearState = GrainFilmLibrary.createParamsState(GrainFilmLibrary.defaultSelection())
        val clearBmp = gradeBufferToBitmap(
            data = syntheticDisplayFloatBuffer(),
            width = W,
            height = H,
            colorSpace = ColorSpace.SRGB,
            cctfEncoded = true,
            saturation = clearState.saturation,
            vibrance = clearState.vibrance,
            gamutCompress = clearState.gamutCompress,
            skinTone = clearState.skinTone,
            vignette = clearState.vignette,
        )
        val clearHash = sha256Argb(clearBmp)
        assertEquals("Clear preset ARGB pixels must match pre-opt baseline", BASELINE_CLEAR_ARGB_SHA256, clearHash)

        val monoSelection = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_BW_TRIX_400)!!
        val monoState = GrainFilmLibrary.createParamsState(monoSelection)
        val monoBmp = gradeBufferToBitmap(
            data = syntheticBwDisplayFloatBuffer(),
            width = W,
            height = H,
            colorSpace = ColorSpace.SRGB,
            cctfEncoded = true,
            saturation = monoState.saturation,
            vibrance = monoState.vibrance,
            gamutCompress = monoState.gamutCompress,
            skinTone = monoState.skinTone,
            vignette = monoState.vignette,
        )
        val monoHash = sha256Argb(monoBmp)
        assertEquals("Mono B&W preset ARGB pixels must match pre-opt baseline", BASELINE_MONO_ARGB_SHA256, monoHash)
        assertNotEquals(clearHash, monoHash)

        val tmpDir = File(System.getProperty("java.io.tmpdir"), "vora-perf-v1-verify-${System.nanoTime()}").apply {
            mkdirs()
        }
        try {
            val srcExif = SourceExif(
                mapOf(
                    ExifInterface.TAG_MAKE to "vivo",
                    ExifInterface.TAG_MODEL to "V2324A",
                    ExifInterface.TAG_LENS_MODEL to "ZEISS 50mm f/1.75",
                    ExifInterface.TAG_FOCAL_LENGTH to "50/1",
                    ExifInterface.TAG_F_NUMBER to "1.75",
                    ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY to "400",
                    ExifInterface.TAG_DATETIME_ORIGINAL to "2026:12:29 19:30:00",
                    ExifInterface.TAG_GPS_LATITUDE to "31/1,14/1,2400/100",
                    ExifInterface.TAG_GPS_LATITUDE_REF to "N",
                ),
            )

            // 1. Legacy two-pass file write + ExifInterface.saveAttributes rewrite
            val legacyFile = File(tmpDir, "legacy.jpg")
            FileOutputStream(legacyFile).use { fos ->
                assertTrue(clearBmp.compress(Bitmap.CompressFormat.JPEG, 92, fos))
            }
            writeExifToPath(legacyFile.absolutePath, srcExif, W, H, OutputExifColorSpace.SRGB)

            // 2. Optimized single-pass EXIF APP1 inline injection (zero full-file rewrite)
            val app1 = buildExifApp1Segment(tmpDir, srcExif, W, H, OutputExifColorSpace.SRGB)
            assertNotNull("APP1 EXIF segment must be built", app1)
            val fastFile = File(tmpDir, "fast.jpg")
            FileOutputStream(fastFile).use { fos ->
                ExifInjectingJpegOutputStream(fos, app1!!).use { out ->
                    assertTrue(clearBmp.compress(Bitmap.CompressFormat.JPEG, 92, out))
                }
            }

            // Decoded pixels must be 100% bit-identical to pre-opt baseline & legacy
            val legacyDecoded = BitmapFactory.decodeFile(legacyFile.absolutePath)
            val fastDecoded = BitmapFactory.decodeFile(fastFile.absolutePath)
            try {
                assertEquals(BASELINE_JPEG_DECODED_SHA256, sha256Argb(legacyDecoded))
                assertEquals(
                    "Single-pass JPEG pixels must be 100% identical to legacy rewrite",
                    BASELINE_JPEG_DECODED_SHA256,
                    sha256Argb(fastDecoded),
                )
            } finally {
                legacyDecoded.recycle()
                fastDecoded.recycle()
            }

            // Every EXIF tag must match legacy ExifInterface output identically
            val legacyExif = ExifInterface(legacyFile.absolutePath)
            val fastExif = ExifInterface(fastFile.absolutePath)
            val tagsToCompare = listOf(
                ExifInterface.TAG_MAKE,
                ExifInterface.TAG_MODEL,
                ExifInterface.TAG_LENS_MODEL,
                ExifInterface.TAG_FOCAL_LENGTH,
                ExifInterface.TAG_F_NUMBER,
                ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_GPS_LATITUDE,
                ExifInterface.TAG_GPS_LATITUDE_REF,
                ExifInterface.TAG_SOFTWARE,
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.TAG_IMAGE_WIDTH,
                ExifInterface.TAG_IMAGE_LENGTH,
                ExifInterface.TAG_PIXEL_X_DIMENSION,
                ExifInterface.TAG_PIXEL_Y_DIMENSION,
                ExifInterface.TAG_COLOR_SPACE,
            )
            for (tag in tagsToCompare) {
                assertEquals(
                    "EXIF tag $tag must match legacy writeExifToPath",
                    legacyExif.getAttribute(tag),
                    fastExif.getAttribute(tag),
                )
            }
        } finally {
            clearBmp.recycle()
            monoBmp.recycle()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun exifInjectingStream_preservesApp0IccProfileAndHandlesOneByteWrites() {
        // Synthetic JPEG: SOI + APP0(JFIF) + APP2(ICC_PROFILE) + DQT + EOI
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x06, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte())
        val icc = byteArrayOf(0xFF.toByte(), 0xE2.toByte(), 0x00, 0x06, 'I'.code.toByte(), 'C'.code.toByte(), 'C'.code.toByte(), 0x01)
        val tail = byteArrayOf(0xFF.toByte(), 0xDB.toByte(), 0x00, 0x03, 0x42, 0xFF.toByte(), 0xD9.toByte())
        val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + icc + tail
        val fakeExifApp1 = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0A,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            0x4D, 0x4D,
        )

        // Write 1 byte at a time to stress state-machine boundary splits
        val out = ByteArrayOutputStream()
        ExifInjectingJpegOutputStream(out, fakeExifApp1).use { stream ->
            for (b in rawJpeg) stream.write(b.toInt() and 0xFF)
        }
        val expected = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app0 + fakeExifApp1 + icc + tail
        assertArrayEquals(expected, out.toByteArray())
        assertArrayEquals(fakeExifApp1, extractExifApp1Segment(out.toByteArray()))
    }

    @Test
    fun presetShortCircuit_coversHalationCouplersBwAndGrain() {
        // 1. Active halation preset stays active
        val tungsten = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_NIGHT_800T)!!
        val tungstenParams = GrainFilmLibrary.createParamsState(tungsten).toParams()
        assertTrue("Tungsten 800T must keep halation active", tungstenParams.filmRender.halation.active)
        assertTrue("Tungsten 800T must keep couplers active", tungstenParams.filmRender.dirCouplers.active)
        assertTrue("Tungsten 800T must keep grain active", tungstenParams.filmRender.grain.active)

        // 2. Halation active flag true, but amount=0 & scatter=0 -> short-circuited false
        val zeroHalState = GrainFilmLibrary.createParamsState(tungsten).apply {
            halationActive = true
            halHalationAmount = 0f
            halScatterAmount = 0f
        }
        assertFalse(
            "Halation with amount=0 and scatter=0 must short-circuit",
            zeroHalState.toParams().filmRender.halation.active,
        )

        // 3. Negative preset has halation off
        val negative = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE)!!
        val negState = GrainFilmLibrary.createParamsState(negative)
        assertFalse("Negative preset has halation disabled", negState.toParams().filmRender.halation.active)

        // 4. B&W silver film forces DIR couplers off even if couplersActive/amount were left enabled
        val bwState = ParamsState().apply {
            filmProfile = "kodak_tri_x_400"
            printProfile = SilverPrint.MULTIGRADE
            couplersActive = true
            couplersAmount = 1.0f
        }
        assertFalse(
            "B&W silver film must short-circuit DIR couplers",
            bwState.toParams().filmRender.dirCouplers.active,
        )

        // 5. Colour film with couplersAmount = 0 or zero inhibitions -> short-circuited false
        val zeroCouplerState = GrainFilmLibrary.createParamsState(tungsten).apply {
            couplersActive = true
            couplersAmount = 0f
        }
        assertFalse(
            "Couplers with amount=0 must short-circuit",
            zeroCouplerState.toParams().filmRender.dirCouplers.active,
        )
        val zeroInhibState = GrainFilmLibrary.createParamsState(tungsten).apply {
            couplersActive = true
            couplersAmount = 1.0f
            couplersInhibitionSamelayer = 0f
            couplersInhibitionInterlayer = 0f
        }
        assertFalse(
            "Couplers with both inhibitions=0 must short-circuit",
            zeroInhibState.toParams().filmRender.dirCouplers.active,
        )

        // 6. Grain 0% or particleArea=0 -> short-circuited false
        GrainDialModel.writeGrainPercent(negState, 0f)
        assertFalse("0% grain disables grain pass", negState.toParams().filmRender.grain.active)
        val zeroAreaGrain = GrainFilmLibrary.createParamsState(tungsten).apply {
            grainActive = true
            grainParticleAreaUm2 = 0f
        }
        assertFalse(
            "grainParticleAreaUm2=0 must short-circuit grain",
            zeroAreaGrain.toParams().filmRender.grain.active,
        )
    }

    @Test
    fun developGpuSession_enforcesSingleThreadAffinityAndBackgroundReleaseRebuild() = runBlocking {
        val releaseCalls = AtomicInteger(0)
        val releaseThreadIds = CopyOnWriteArrayList<Long>()
        val releaseLatch = CountDownLatch(2)
        val session = DevelopGpuSessionRunner(
            threadName = "test-gpu-session",
            releaseGpuBuffers = {
                releaseThreadIds.add(Thread.currentThread().id)
                releaseCalls.incrementAndGet()
                releaseLatch.countDown()
                true
            },
        )
        try {
            assertEquals(DevelopGpuSessionState.IDLE, session.state())

            // Fan out 8 concurrent calls from Dispatchers.Default -> all must land on ONE thread
            val workerThreadIds = (0 until 8).map { idx ->
                async(Dispatchers.Default) {
                    session.withGpuThread {
                        assertTrue("Must execute on dedicated GPU thread", session.isOnGpuThread())
                        Thread.currentThread().id to idx
                    }
                }
            }.awaitAll().map { it.first }.toSet()
            assertEquals("All GPU work must share exactly 1 thread", 1, workerThreadIds.size)
            val gpuTid = workerThreadIds.single()
            assertEquals(DevelopGpuSessionState.WARM, session.state())
            assertEquals(8L, session.completedRenders())

            // Trim after render + background memory trim both run on the same single GPU thread
            session.trimBuffersAfterRender("unit-test")
            @Suppress("DEPRECATION")
            session.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertTrue("Trim callbacks must finish promptly", releaseLatch.await(5, TimeUnit.SECONDS))
            assertEquals(2, releaseCalls.get())
            assertTrue("All release calls must run on the same GPU thread", releaseThreadIds.all { it == gpuTid })
            assertEquals(DevelopGpuSessionState.BACKGROUND_RELEASED, session.state())

            // Next render lazily re-warms on the exact same GPU thread
            val resumedTid = session.withGpuThread {
                assertTrue(session.isOnGpuThread())
                Thread.currentThread().id
            }
            assertEquals(gpuTid, resumedTid)
            assertEquals(DevelopGpuSessionState.WARM, session.state())
        } finally {
            session.shutdownForTest()
        }
    }
}
