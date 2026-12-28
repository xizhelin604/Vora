/*
 * Vora (Spektrafilm for Android) — Unit tests for Camera Live Recipe Editor. GPLv3.
 *
 * Covers:
 *   1. 2D Mood Pad (x, y) forward/inverse mapping, preservation of highlights/saturation/grain,
 *      and zero-jump relative drag takeover after decoupling contrast & shadows in Fine Tune.
 *   2. All-Android haptic capability detection & API < 30 graceful degradation.
 *   3. Debounced 33^3 LUT bake cancellation, generation handoff gate (`shouldZeroLiveUniforms`),
 *      rapid base switching, Mono monochrome handling, press-and-hold A/B base peek,
 *      narrow-screen / large-font chip layout policy, and CustomPresetRepository save/overwrite.
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.LiveMoodPadMath
import com.spectrafilm.app.camera.LiveRecipeBakeCoordinator
import com.spectrafilm.app.camera.LiveRecipeChipLayoutPolicy
import com.spectrafilm.app.camera.LiveRecipeDraft
import com.spectrafilm.app.camera.LiveRecipeParam
import com.spectrafilm.app.camera.LiveRecipeTickStrategy
import com.spectrafilm.app.camera.resolveLiveRecipeTickStrategy
import com.spectrafilm.app.camera.shouldZeroLiveUniforms
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class LiveRecipeEditorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun moodPadForwardAndInverseMappingAreConsistent() {
        val base = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())

        // Up-right (warm + airy): temp > 0, shadows > 0, contrast < 0.
        val mapped = LiveMoodPadMath.mapPointToDraft(base, rawX = 0.5f, rawY = 0.6f)
        assertEquals(50f, mapped.temp, 0.5f)
        assertEquals(-27f, mapped.contrast, 0.5f)
        assertEquals(39f, mapped.shadows, 0.5f)

        // Exact inverse projection recovers (0.5, 0.6) within snapping precision.
        val projected = LiveMoodPadMath.projectToPad(mapped)
        assertEquals(0.5f, projected.x, 0.02f)
        assertEquals(0.6f, projected.y, 0.02f)

        // Down-left (cool + deep): temp < 0, shadows < 0, contrast > 0.
        val deepCool = LiveMoodPadMath.mapPointToDraft(base, rawX = -0.4f, rawY = -0.8f)
        assertEquals(-40f, deepCool.temp, 0.5f)
        assertEquals(36f, deepCool.contrast, 0.5f)
        assertEquals(-52f, deepCool.shadows, 0.5f)

        val projectedDeep = LiveMoodPadMath.projectToPad(deepCool)
        assertEquals(-0.4f, projectedDeep.x, 0.02f)
        assertEquals(-0.8f, projectedDeep.y, 0.02f)
    }

    @Test
    fun moodPadDragNeverOverwritesHighlightsSaturationOrGrain() {
        val editedInFineTune = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())
            .withParam(LiveRecipeParam.HIGHLIGHTS, -32f)
            .withParam(LiveRecipeParam.SATURATION, 24f)
            .withParam(LiveRecipeParam.GRAIN, 48f)

        val afterDrag = LiveMoodPadMath.applyRelativeDrag(
            anchorDraft = editedInFineTune,
            dx = 0.35f,
            dy = -0.50f,
        )

        // Mood pad changes only temp / contrast / shadows:
        assertEquals(35f, afterDrag.temp, 0.5f)
        assertEquals(23f, afterDrag.contrast, 1.0f)
        assertEquals(-33f, afterDrag.shadows, 1.0f)

        // Highlights, saturation, and grain remain 100% intact:
        assertEquals(-32f, afterDrag.highlights, 1e-4f)
        assertEquals(24f, afterDrag.saturation, 1e-4f)
        assertEquals(48f, afterDrag.grain, 1e-4f)
    }

    @Test
    fun decouplingContrastAndShadowsInFineTuneDoesNotJumpWhenReturningToMoodPad() {
        // User independently pushes BOTH contrast=+40 and shadows=+50 (breaking the Y-axis coupling).
        val decoupled = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())
            .withParam(LiveRecipeParam.TEMP, 15f)
            .withParam(LiveRecipeParam.CONTRAST, 40f)
            .withParam(LiveRecipeParam.SHADOWS, 50f)
            .withParam(LiveRecipeParam.HIGHLIGHTS, -18f)

        // Switching back to Mood Pad projects a visual dot position WITHOUT mutating any param.
        val projected = LiveMoodPadMath.projectToPad(decoupled)
        assertEquals(0.15f, projected.x, 0.01f)
        assertTrue("projected y must stay inside [-1, 1]", projected.y in -1f..1f)
        assertEquals(40f, decoupled.contrast, 1e-4f)
        assertEquals(50f, decoupled.shadows, 1e-4f)

        // Touching down (dx=0, dy=0) causes ZERO jump.
        val onTouchDown = LiveMoodPadMath.applyRelativeDrag(decoupled, dx = 0f, dy = 0f)
        assertEquals(decoupled, onTouchDown)

        // Small upward drag (+0.10) adjusts smoothly relative to current decoupled values.
        val afterSmallDrag = LiveMoodPadMath.applyRelativeDrag(decoupled, dx = 0.05f, dy = 0.10f)
        assertEquals(20f, afterSmallDrag.temp, 0.5f)
        assertEquals(36f, afterSmallDrag.contrast, 1.0f) // 40 - 4.5 -> 35.5 -> 36
        assertEquals(57f, afterSmallDrag.shadows, 1.0f)  // 50 + 6.5 -> 56.5 -> 57
        assertEquals(-18f, afterSmallDrag.highlights, 1e-4f)
    }

    @Test
    fun hapticStrategyCapabilityProbingAndApiBelow30Degradation() {
        // API 31+ with vibrator + PRIMITIVE_LOW_TICK -> PRIMITIVE_LOW_TICK
        assertEquals(
            LiveRecipeTickStrategy.PRIMITIVE_LOW_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 31, hasVibrator = true, supportsLowTick = true),
        )
        // API 30 with vibrator + PRIMITIVE_LOW_TICK -> PRIMITIVE_LOW_TICK
        assertEquals(
            LiveRecipeTickStrategy.PRIMITIVE_LOW_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 30, hasVibrator = true, supportsLowTick = true),
        )
        // API 30+ lacking PRIMITIVE_LOW_TICK (e.g., rotor motor) -> PREDEFINED_EFFECT_TICK
        assertEquals(
            LiveRecipeTickStrategy.PREDEFINED_EFFECT_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 33, hasVibrator = true, supportsLowTick = false),
        )
        // API 29 (Android 10) -> PREDEFINED_EFFECT_TICK
        assertEquals(
            LiveRecipeTickStrategy.PREDEFINED_EFFECT_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 29, hasVibrator = true, supportsLowTick = true),
        )
        // API 28 (Android 9, < 29) -> VIEW_CLOCK_TICK fallback
        assertEquals(
            LiveRecipeTickStrategy.VIEW_CLOCK_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 28, hasVibrator = true, supportsLowTick = false),
        )
        // No vibrator on any API -> VIEW_CLOCK_TICK fallback
        assertEquals(
            LiveRecipeTickStrategy.VIEW_CLOCK_TICK,
            resolveLiveRecipeTickStrategy(sdkInt = 34, hasVibrator = false, supportsLowTick = true),
        )
    }

    @Test
    fun generationHandoffGateOnlyZeroesUniformsWhenLutCatchesUp() {
        assertFalse(shouldZeroLiveUniforms(activeLutGeneration = 0L, activeUniformGeneration = 1L))
        assertFalse(shouldZeroLiveUniforms(activeLutGeneration = 3L, activeUniformGeneration = 4L))
        assertTrue(shouldZeroLiveUniforms(activeLutGeneration = 4L, activeUniformGeneration = 4L))
        assertTrue(shouldZeroLiveUniforms(activeLutGeneration = 5L, activeUniformGeneration = 4L))
    }

    @Test
    fun debouncedBakeCoordinatorCancelsStaleTasksAndReusesSettledLutOnSave() = runBlocking {
        val bakeCalls = AtomicInteger(0)
        val completedCalls = AtomicInteger(0)
        val fakeLut = CubeLut(size = 33, rgb = FloatArray(33 * 33 * 33 * 3) { 0.5f })

        val coordinator = LiveRecipeBakeCoordinator(
            scope = this,
            debounceMs = 60L,
            baker = { _ ->
                bakeCalls.incrementAndGet()
                delay(40L)
                completedCalls.incrementAndGet()
                fakeLut
            },
        )

        val base = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())

        // Rapid continuous drag bursts: only the final settled edit should trigger a bake.
        coordinator.notifyEdit(base.withParam(LiveRecipeParam.TEMP, 10f))
        delay(15L)
        coordinator.notifyEdit(base.withParam(LiveRecipeParam.TEMP, 20f))
        delay(15L)
        val finalDraft = base.withParam(LiveRecipeParam.TEMP, 35f)
        val finalGen = coordinator.notifyEdit(finalDraft)

        // Immediately after drag, uniform generation has advanced while baked generation lags behind.
        assertEquals(finalGen, coordinator.state.value.latestUniformGeneration)
        assertFalse(
            shouldZeroLiveUniforms(
                activeLutGeneration = coordinator.state.value.bakedGeneration,
                activeUniformGeneration = coordinator.state.value.latestUniformGeneration,
            ),
        )

        // Wait for debounce + bake to settle.
        delay(150L)
        assertEquals(1, bakeCalls.get())
        assertEquals(1, completedCalls.get())
        assertEquals(finalGen, coordinator.state.value.bakedGeneration)
        assertTrue(
            shouldZeroLiveUniforms(
                activeLutGeneration = coordinator.state.value.bakedGeneration,
                activeUniformGeneration = coordinator.state.value.latestUniformGeneration,
            ),
        )

        // Save reuses the already-baked 33^3 LUT without re-baking.
        val savedLut = coordinator.getOrBakeForSave(finalDraft)
        assertNotNull(savedLut)
        assertEquals("Save must reuse settled 33^3 LUT", 1, bakeCalls.get())

        // Exit / pause cancels pending tasks and resets state cleanly.
        coordinator.notifyEdit(finalDraft.withParam(LiveRecipeParam.CONTRAST, 15f))
        coordinator.cancelAndReset()
        delay(120L)
        assertEquals("Cancelled debounce must not bake", 1, bakeCalls.get())
        assertNull(coordinator.state.value.bakedLut)
        assertEquals(0L, coordinator.state.value.latestUniformGeneration)
    }

    @Test
    fun baseSwitchMonoHandlingAndPressHoldPeekBoundaries() {
        val clearDraft = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())
            .withParam(LiveRecipeParam.TEMP, 28f)
            .withParam(LiveRecipeParam.CONTRAST, 18f)
            .withParam(LiveRecipeParam.SHADOWS, -20f)
            .withParam(LiveRecipeParam.SATURATION, 15f)

        // Normal editing uniforms are active.
        val liveU = clearDraft.toShaderUniforms(peekingBase = false)
        assertTrue(liveU.active)
        assertEquals(0.28f, liveU.temp, 1e-4f)
        assertEquals(0.18f, liveU.contrast, 1e-4f)
        assertEquals(-0.20f, liveU.shadows, 1e-4f)
        assertEquals(0.15f, liveU.saturation, 1e-4f)
        assertFalse(liveU.isMono)

        // Press-and-hold preview area disables live uniforms for clean A/B base comparison.
        val peekU = clearDraft.toShaderUniforms(peekingBase = true)
        assertFalse(peekU.active)

        // Rapidly switching bases (Clear -> Negative -> Mono) preserves parameter structure
        // and gracefully neutralizes color-only uniforms on Mono without crashing.
        val negDraft = clearDraft.switchBaseFilm(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE)
        assertEquals(GrainFilmLibrary.PRESET_ID_RICOH_NEGATIVE, negDraft.baseFilmId)
        assertEquals(28f, negDraft.temp, 1e-4f)

        val monoDraft = negDraft.switchBaseFilm(GrainFilmLibrary.PRESET_ID_BW_TRIX_400)
        assertTrue(monoDraft.isMonoBase)
        assertEquals(18f, monoDraft.contrast, 1e-4f)
        val monoU = monoDraft.toShaderUniforms(peekingBase = false)
        assertTrue(monoU.active)
        assertTrue(monoU.isMono)
        assertEquals(0f, monoU.temp, 1e-4f)
        assertEquals(0f, monoU.saturation, 1e-4f)
        assertEquals(0.18f, monoU.contrast, 1e-4f)

        // Narrow screen (<= 360dp) or large font (>= 1.15f) enables horizontal chip scrolling.
        assertFalse(LiveRecipeChipLayoutPolicy.shouldScrollHorizontally(screenWidthDp = 412f, fontScale = 1.0f))
        assertTrue(LiveRecipeChipLayoutPolicy.shouldScrollHorizontally(screenWidthDp = 360f, fontScale = 1.0f))
        assertTrue(LiveRecipeChipLayoutPolicy.shouldScrollHorizontally(screenWidthDp = 412f, fontScale = 1.15f))
    }

    @Test
    fun saveOptionsIncludeExcludeWbAndExposureAndPersistCustomDot() {
        val storeFile = File(tempFolder.newFolder("presets"), "presets.json")
        val lutCacheDir = tempFolder.newFolder("luts")
        val repo = CustomPresetRepository(storeFile, lutCacheDir)

        val draft = LiveRecipeDraft.fromBuiltIn(GrainFilmLibrary.defaultSelection())
            .withParam(LiveRecipeParam.TEMP, 25f)
            .withParam(LiveRecipeParam.CONTRAST, 14f)
            .withParam(LiveRecipeParam.SHADOWS, -16f)
            .withParam(LiveRecipeParam.GRAIN, 26f)

        // Default: include WB = true, include EV = false (camera evOffset +0.7 ignored).
        val lookDefault = draft.toLookParams(
            includeWbOffset = true,
            includeExposureOffset = false,
            cameraEvOffset = 0.7f,
        )
        assertEquals(GrainDefaultLook.BASE_WB_TEMP + 25f, lookDefault.creativeWbTemp, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV, lookDefault.exposureCompensationEv, 1e-4f)
        assertEquals(-16f, lookDefault.shadows, 1e-4f)

        // Exclude WB = false, Include EV = true (camera evOffset +0.7 folded in).
        val lookNoWbWithEv = draft.toLookParams(
            includeWbOffset = false,
            includeExposureOffset = true,
            cameraEvOffset = 0.7f,
        )
        assertEquals(GrainDefaultLook.BASE_WB_TEMP, lookNoWbWithEv.creativeWbTemp, 1e-4f)
        assertEquals(GrainDefaultLook.BASE_EXPOSURE_EV + 0.7f, lookNoWbWithEv.exposureCompensationEv, 1e-4f)

        // Persist with custom dot color and verify reload.
        val customDot = 0xFFE0665BL
        val saved = repo.saveOrOverwrite(
            rawName = "傍晚胶片",
            baseFilmId = draft.baseFilmId,
            look = lookDefault,
            customAccentColorArgb = customDot,
        ) as CustomPresetSaveResult.Saved
        assertEquals(customDot, saved.preset.accentColorArgb)

        val reloadedRepo = CustomPresetRepository(storeFile, lutCacheDir)
        val reloaded = reloadedRepo.findById(saved.preset.id)
        assertNotNull(reloaded)
        assertEquals(customDot, reloaded!!.accentColorArgb)
        assertEquals(-16f, reloaded.look.shadows, 1e-4f)
    }
}
