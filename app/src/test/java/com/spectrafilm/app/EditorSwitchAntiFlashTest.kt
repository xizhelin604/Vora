/*
 * Spektrafilm for Android — unit tests for darkroom photo-switch anti-flash state machine
 * and baselineVersion = 2 proxy/placeholder CameraBase domain consistency.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import com.spectrafilm.libraw.WhiteBalance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EditorSwitchAntiFlashTest {

    // -----------------------------------------------------------------------
    // 1. baselineVersion = 2 proxy / placeholder CameraBase domain alignment
    // -----------------------------------------------------------------------

    @Test
    fun placeholderLinearNormalization_appliesCameraBaseOnlyToV2RawAndPreservesLegacyAndJpg() {
        val v2RawState = GrainFilmLibrary.createParamsState(
            GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200)!!,
        ).apply {
            baselineVersion = CameraBaseRender.VERSION
            autoExposure = false
            sourceCameraMetadata = SourceCameraMetadata(
                cameraBase = CameraBaseMetadata(aeEv = 0f, manual = false),
            )
        }

        // Dark linear RAW sensor level (~0.02, matching real vivo V2324A DNG p50) must match
        // CameraBaseRender.apply identically so autoExposure=false never plunges pitch black.
        val expectedLuma = uniformLinearImage(32, 32, 0.02f, 0.02f, 0.02f).use { ref ->
            CameraBaseRender.apply(ref, v2RawState.sourceCameraMetadata.cameraBase)
            readCenterLuma(ref)
        }
        uniformLinearImage(32, 32, 0.02f, 0.02f, 0.02f).use { v2Linear ->
            val applied = PlaceholderLook.normalizeLinearForPreview(
                linear = v2Linear,
                state = v2RawState,
                rawSource = true,
            )
            assertTrue("baselineVersion=2 RAW must run CameraBaseRender", applied)
            val lumaAfter = readCenterLuma(v2Linear)
            assertTrue("CameraBase must lift dark 0.02 RAW out of underexposure (got $lumaAfter)", lumaAfter > 0.25f)
            assertEquals("Placeholder normalization must be isomorphic to CameraBaseRender.apply", expectedLuma, lumaAfter, 1e-5f)
        }

        // Non-RAW (JPG) must remain completely untouched even if baselineVersion == 2.
        uniformLinearImage(16, 16, 0.02f, 0.02f, 0.02f).use { jpgLinear ->
            val applied = PlaceholderLook.normalizeLinearForPreview(
                linear = jpgLinear,
                state = v2RawState,
                rawSource = false,
            )
            assertFalse("JPG must never re-run CameraBaseRender", applied)
            assertEquals(0.02f, readCenterLuma(jpgLinear), 1e-6f)
        }

        // Historical baselineVersion = 0 and 1 RAWs must remain bit-for-bit untouched (zero regression).
        for (legacyVersion in listOf(0, 1)) {
            val legacyState = ParamsState().apply {
                baselineVersion = legacyVersion
                autoExposure = true
            }
            uniformLinearImage(16, 16, 0.02f, 0.02f, 0.02f).use { legacyLinear ->
                val applied = PlaceholderLook.normalizeLinearForPreview(
                    linear = legacyLinear,
                    state = legacyState,
                    rawSource = true,
                )
                assertFalse("Legacy baselineVersion=$legacyVersion must not apply CameraBase", applied)
                assertEquals(0.02f, readCenterLuma(legacyLinear), 1e-6f)
            }
        }
    }

    @Test
    fun gradeCacheAndProxyDiskCacheKeys_isolateV2CameraBaseFromLegacyProxies() {
        val alpine = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200)!!
        val legacyState = GrainFilmLibrary.createParamsState(alpine).apply {
            baselineVersion = 1
            autoExposure = false
        }
        val v2State = GrainFilmLibrary.createParamsState(alpine).apply {
            baselineVersion = CameraBaseRender.VERSION
            autoExposure = false
            sourceCameraMetadata = SourceCameraMetadata(
                cameraBase = CameraBaseMetadata(aeEv = 0.25f, manual = false),
            )
        }
        val v2DifferentAe = GrainFilmLibrary.createParamsState(alpine).apply {
            baselineVersion = CameraBaseRender.VERSION
            autoExposure = false
            sourceCameraMetadata = SourceCameraMetadata(
                cameraBase = CameraBaseMetadata(aeEv = -0.50f, manual = false),
            )
        }

        val uri = "content://com.spectrafilm.app.fileprovider/raw/test_alpine.dng"
        val keyLegacy = buildPreviewGradeCacheKey(legacyState, uri, SourceKind.RAW, 0, 1024)
        val keyV2 = buildPreviewGradeCacheKey(v2State, uri, SourceKind.RAW, 0, 1024)
        val keyV2Diff = buildPreviewGradeCacheKey(v2DifferentAe, uri, SourceKind.RAW, 0, 1024)

        assertFalse(keyLegacy.decode.cameraBase)
        assertTrue(keyV2.decode.cameraBase)
        assertNotEquals("v2 CameraBase grade key must not alias v1 key", keyLegacy, keyV2)
        assertNotEquals("Different capture metadata must produce distinct grade keys", keyV2, keyV2Diff)

        val proxyReqLegacy = DecodedSourceCache.Request(
            uri = uri,
            kind = SourceKind.RAW.name,
            authorizationRequired = false,
            whiteBalance = WhiteBalance.AS_SHOT,
            temperature = 5500f,
            tint = 1f,
            creativeTemp = -4f,
            creativeTint = 0f,
            filmBalance = "",
            rotationDegrees = 0,
            maxEdge = 1024,
            cameraBase = false,
            capture = null,
        )
        val proxyReqV2 = proxyReqLegacy.copy(
            cameraBase = true,
            capture = v2State.sourceCameraMetadata.cameraBase,
        )
        val proxyReqV2Diff = proxyReqLegacy.copy(
            cameraBase = true,
            capture = v2DifferentAe.sourceCameraMetadata.cameraBase,
        )
        val diskLegacy = ProxyDiskCache.cacheKey(proxyReqLegacy, "size=100;mtime=1;sample=abc", "app=18@1")
        val diskV2 = ProxyDiskCache.cacheKey(proxyReqV2, "size=100;mtime=1;sample=abc", "app=18@1")
        val diskV2Diff = ProxyDiskCache.cacheKey(proxyReqV2Diff, "size=100;mtime=1;sample=abc", "app=18@1")

        assertNotEquals("v2 proxy disk cache key must not alias legacy key", diskLegacy, diskV2)
        assertNotEquals("Different CameraBaseMetadata must not alias disk cache key", diskV2, diskV2Diff)
    }

    // -----------------------------------------------------------------------
    // 2. EditorPreviewLock: atomic photo switch + Sidecar + final-frame lock
    // -----------------------------------------------------------------------

    @Test
    fun savedFinishedPhoto_locksCanvasUntilSidecarAndFinalFrameLandThenAllowsSliderDrafts() {
        val lock = EditorPreviewLock()
        val photoB = "content://photos/alpine_v2.dng"

        val bound = lock.bindSource(
            photoId = photoB,
            requiresSidecar = true,
            hasSavedFinishedCache = true,
        )
        val gen = bound.generation
        assertTrue(gen > 0L)
        assertFalse("Sidecar not yet restored", bound.sidecarReady)
        assertFalse("Final frame not yet rendered", bound.finalFrameReady)

        // Phase 1: Sidecar restore in flight — nothing may render or overwrite saved photo.
        assertFalse(lock.canStartRender(photoB, gen))
        assertFalse(lock.canPublishIntermediatePlaceholder(photoB, gen))
        assertFalse(lock.canRunPlaceholderLook(photoB, gen))
        assertFalse(lock.canPublishDraft(photoB, gen))
        assertFalse(lock.tryAcceptFinalFrame(photoB, gen))

        // Phase 2: Sidecar restored — final render starts, but intermediate/draft frames stay barred.
        assertTrue(lock.markSidecarReady(photoB, gen))
        assertTrue(lock.canStartRender(photoB, gen))
        assertFalse(
            "Saved finished cache must remain locked during decode/render (no raw placeholder)",
            lock.canPublishIntermediatePlaceholder(photoB, gen),
        )
        assertFalse(lock.canRunPlaceholderLook(photoB, gen))
        assertFalse(
            "Draft frames must not overwrite saved finished photo before first final frame lands",
            lock.canPublishDraft(photoB, gen),
        )

        // Phase 3: Final frame ready — atomic acceptance succeeds and unlocks live slider drafts.
        assertTrue(lock.tryAcceptFinalFrame(photoB, gen))
        assertTrue(lock.current.finalFrameReady)
        assertTrue("Slider drags must work immediately after first final frame", lock.canPublishDraft(photoB, gen))

        // Re-binding the exact same photo (e.g. CaptureFilmRoll revision update) must NOT reset generation.
        val rebound = lock.bindSource(
            photoId = photoB,
            requiresSidecar = true,
            hasSavedFinishedCache = true,
        )
        assertEquals(gen, rebound.generation)
        assertTrue(rebound.sidecarReady)
        assertTrue(rebound.finalFrameReady)
    }

    @Test
    fun rapidPhotoSwitch_rejectsAllStaleSidecarPlaceholderDraftAndFinalCallbacks() {
        val lock = EditorPreviewLock()
        val photoA = "content://photos/clear_a.dng"
        val photoB = "content://photos/alpine_b.dng"
        val photoC = "content://photos/clear_c.dng"

        val stateA = lock.bindSource(photoA, requiresSidecar = true, hasSavedFinishedCache = true)
        assertTrue(lock.markSidecarReady(photoA, stateA.generation))
        assertTrue(lock.tryAcceptFinalFrame(photoA, stateA.generation))

        // Swipe A -> B (retireSourceResources invalidates first, then composition binds B).
        lock.invalidate()
        val stateB = lock.bindSource(photoB, requiresSidecar = true, hasSavedFinishedCache = true)
        assertTrue(stateB.generation > stateA.generation)

        // Late callbacks from A must be strictly rejected.
        assertFalse(lock.canStartRender(photoA, stateA.generation))
        assertFalse(lock.canPublishDraft(photoA, stateA.generation))
        assertFalse(lock.tryAcceptFinalFrame(photoA, stateA.generation))

        // Rapid swipe B -> C before B's Sidecar or final render finishes.
        lock.invalidate()
        val stateC = lock.bindSource(photoC, requiresSidecar = true, hasSavedFinishedCache = true)
        assertTrue(stateC.generation > stateB.generation)

        // Late Sidecar completion from B must NOT unlock C!
        assertFalse(lock.markSidecarReady(photoB, stateB.generation))
        assertFalse(lock.current.sidecarReady)
        assertFalse(lock.canStartRender(photoC, stateC.generation))
        assertFalse(lock.tryAcceptFinalFrame(photoB, stateB.generation))

        // Only C's own (photoId, generation) can unlock and publish.
        assertTrue(lock.markSidecarReady(photoC, stateC.generation))
        assertTrue(lock.canStartRender(photoC, stateC.generation))
        assertTrue(lock.tryAcceptFinalFrame(photoC, stateC.generation))
        assertEquals(photoC, lock.current.photoId)
        assertTrue(lock.current.finalFrameReady)
    }

    @Test
    fun uncachedExternalPhoto_gatesPlaceholderLookOnSidecarAndDemoStartsReady() {
        val lock = EditorPreviewLock()
        val externalUri = "content://media/external/photo_uncached.dng"

        val ext = lock.bindSource(externalUri, requiresSidecar = true, hasSavedFinishedCache = false)
        assertTrue(
            "Uncached external photo may show embedded thumbnail",
            lock.canPublishIntermediatePlaceholder(externalUri, ext.generation),
        )
        assertFalse(
            "PlaceholderLook must wait until Sidecar restores to avoid wrong-preset flash",
            lock.canRunPlaceholderLook(externalUri, ext.generation),
        )

        assertTrue(lock.markSidecarReady(externalUri, ext.generation))
        assertTrue(lock.canRunPlaceholderLook(externalUri, ext.generation))

        assertTrue(lock.tryAcceptFinalFrame(externalUri, ext.generation))
        assertFalse(
            "Once final frame is published, late placeholders must be rejected",
            lock.canPublishIntermediatePlaceholder(externalUri, ext.generation),
        )

        // Demo source requires no Sidecar and is immediately ready to render.
        lock.invalidate()
        val demo = lock.bindSource(photoId = null, requiresSidecar = false, hasSavedFinishedCache = false)
        assertTrue(demo.sidecarReady)
        assertTrue(lock.canStartRender(null, demo.generation))
    }

    // -----------------------------------------------------------------------
    // 3. Zero-black-flash canvas handoff gates (saved underlay & GPU cover)
    // -----------------------------------------------------------------------

    @Test
    fun savedUnderlay_staysOpaqueThroughPreviewArrivalUntilFirstFrameDraws() {
        // Off-screen / neighbour pager pages always keep their saved render.
        assertTrue(
            shouldKeepSavedUnderlay(
                isCurrentPage = false,
                hasPreview = true,
                previewFirstFrameDrawn = true,
                hasPlaceholder = false,
                gpuActive = false,
                gpuFirstFrameRendered = false,
            ),
        )

        // Current page before settled preview arrives -> keep saved underlay.
        assertTrue(
            shouldKeepSavedUnderlay(
                isCurrentPage = true,
                hasPreview = false,
                previewFirstFrameDrawn = false,
                hasPlaceholder = false,
                gpuActive = false,
                gpuFirstFrameRendered = false,
            ),
        )

        // Settled preview JUST arrived ("预览已更新"), before ZoomableImage draws its first frame ->
        // MUST still keep saved underlay pinned underneath so zero canvas black bleeds through.
        assertTrue(
            shouldKeepSavedUnderlay(
                isCurrentPage = true,
                hasPreview = true,
                previewFirstFrameDrawn = false,
                hasPlaceholder = false,
                gpuActive = false,
                gpuFirstFrameRendered = false,
            ),
        )

        // Once ZoomableImage completes its first draw pass -> safe to retire saved underlay.
        assertFalse(
            shouldKeepSavedUnderlay(
                isCurrentPage = true,
                hasPreview = true,
                previewFirstFrameDrawn = true,
                hasPlaceholder = false,
                gpuActive = false,
                gpuFirstFrameRendered = false,
            ),
        )
    }

    @Test
    fun gpuPreviewCover_blocksSurfaceViewPunchHoleUntilFirstGlFrameRenders() {
        // GPU path activates: cover stays up until onFirstFrameRendered fires.
        assertTrue(shouldKeepGpuCover(gpuActive = true, gpuFirstFrameRendered = false))
        assertTrue(
            shouldKeepSavedUnderlay(
                isCurrentPage = true,
                hasPreview = true,
                previewFirstFrameDrawn = true,
                hasPlaceholder = false,
                gpuActive = true,
                gpuFirstFrameRendered = false,
            ),
        )

        // Once LutRenderer finishes uploading proxy + LUT and drawing frame 1 -> retire cover.
        assertFalse(shouldKeepGpuCover(gpuActive = true, gpuFirstFrameRendered = true))
        assertFalse(
            shouldKeepSavedUnderlay(
                isCurrentPage = true,
                hasPreview = true,
                previewFirstFrameDrawn = true,
                hasPlaceholder = false,
                gpuActive = true,
                gpuFirstFrameRendered = true,
            ),
        )

        // GPU inactive -> never show GPU cover.
        assertFalse(shouldKeepGpuCover(gpuActive = false, gpuFirstFrameRendered = false))
    }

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

    private fun readCenterLuma(img: LinearImage): Float = img.acquireDataLease().use { lease ->
        val fb = lease.data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val cx = img.width / 2
        val cy = img.height / 2
        val idx = (cy * img.width + cx) * 3
        0.28804f * fb.get(idx) + 0.71187f * fb.get(idx + 1) + 0.00009f * fb.get(idx + 2)
    }
}
