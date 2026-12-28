/*
 * Vora (Spektrafilm for Android) — Unit tests for Custom Presets Round 1. GPLv3.
 *
 * Covers:
 *   1. CRUD, atomic persistence, process-restart reload & corrupt presets.json quarantine recovery.
 *   2. Strict look-only whitelist filtering (no crop/aspect/previewMaxSize/outputColorSpace leakage)
 *      and non-destructive apply preserving per-photo geometry & system settings.
 *   3. Self-healing 33^3 LUT disk cache: missing, truncated/corrupt bytes, hash change, domain
 *      isolation (VIEWFINDER_SRGB vs RAW_HDR vs JPG_SDR), and stale `.lut` cleanup on delete/overwrite.
 *   4. Sidecar snapshot crash-proof guarantee: deleting a custom preset leaves historical Sidecars
 *      100% intact (base film, colour, tone curve, grain, vignette, halation).
 *   5. Built-in 4-preset name protection (case-insensitive) & camera active-selection fallback on delete.
 */
package com.spectrafilm.app

import com.spectrafilm.app.camera.resolveCameraSelectionAfterPresetChange
import com.spectrafilm.app.editor.GrainDialModel
import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.OutputGamutCompress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class CustomPresetRound1Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var storeFile: File
    private lateinit var lutCacheDir: File

    @Before
    fun setUp() {
        CustomPresetLutCache.clearMemoryForTest()
        storeFile = File(tempFolder.newFolder("custom_presets"), "presets.json")
        lutCacheDir = tempFolder.newFolder("custom_preset_luts")
    }

    @Test
    fun crudAtomicWriteReloadAndStateFlowSync() {
        var now = 1_700_000_000_000L
        val repo = CustomPresetRepository(storeFile, lutCacheDir) { now }
        assertTrue(repo.presets.value.isEmpty())

        val look1 = CustomPresetLookParams(
            exposureCompensationEv = 0.45f,
            creativeWbTemp = 12f,
            creativeWbTint = -3f,
            saturation = -15f,
            grainPercent = 28f,
            vignette = -12f,
        )
        val saved = repo.saveOrOverwrite("  日落暖调  ", GrainFilmLibrary.PRESET_ID_AIRY_400, look1)
        assertTrue(saved is CustomPresetSaveResult.Saved)
        val preset = (saved as CustomPresetSaveResult.Saved).preset
        assertFalse(saved.overwritten)
        assertEquals("日落暖调", preset.name)
        assertEquals(GrainFilmLibrary.PRESET_ID_AIRY_400, preset.baseFilmId)
        assertEquals(1, repo.presets.value.size)
        assertTrue(storeFile.isFile)

        // Duplicate name without allowOverwrite returns NameConflict.
        val conflict = repo.saveOrOverwrite("日落暖调", GrainFilmLibrary.PRESET_ID_AIRY_400, look1, allowOverwrite = false)
        assertTrue(conflict is CustomPresetSaveResult.NameConflict)

        // Overwrite preserves ID & createdAt while updating look & updatedAt.
        now += 5_000L
        val look2 = look1.copy(exposureCompensationEv = 0.80f, vignette = -20f)
        val overwritten = repo.saveOrOverwrite("日落暖调", GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, look2, allowOverwrite = true)
        assertTrue(overwritten is CustomPresetSaveResult.Saved)
        val updated = (overwritten as CustomPresetSaveResult.Saved).preset
        assertTrue(overwritten.overwritten)
        assertEquals(preset.id, updated.id)
        assertEquals(preset.createdAt, updated.createdAt)
        assertEquals(now, updated.updatedAt)
        assertEquals(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, updated.baseFilmId)
        assertEquals(0.80f, updated.look.exposureCompensationEv, 1e-4f)

        // Rename succeeds and updates StateFlow.
        val renamed = repo.rename(preset.id, "  山野青暖  ")
        assertTrue(renamed is CustomPresetRenameResult.Renamed)
        assertEquals("山野青暖", repo.presets.value.single().name)

        // Simulate app restart with a fresh repository instance reading the same file.
        val restartedRepo = CustomPresetRepository(storeFile, lutCacheDir) { now }
        assertEquals(1, restartedRepo.presets.value.size)
        val reloaded = restartedRepo.presets.value.single()
        assertEquals(preset.id, reloaded.id)
        assertEquals("山野青暖", reloaded.name)
        assertEquals(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, reloaded.baseFilmId)
        assertEquals(-20f, reloaded.look.vignette, 1e-4f)
        assertEquals(28f, reloaded.look.grainPercent, 1e-4f)

        // Delete removes item and persists empty list.
        val removed = restartedRepo.delete(preset.id)
        assertNotNull(removed)
        assertTrue(restartedRepo.presets.value.isEmpty())
        val afterDelete = CustomPresetRepository(storeFile, lutCacheDir) { now }
        assertTrue(afterDelete.presets.value.isEmpty())
    }

    @Test
    fun corruptPresetsJsonIsQuarantinedAndFallsBackSafelyToEmpty() {
        storeFile.parentFile?.mkdirs()
        storeFile.writeText("{not-valid-json!!!", Charsets.UTF_8)

        val repo = CustomPresetRepository(storeFile, lutCacheDir) { 1_700_000_123_456L }
        assertTrue("corrupt json must fall back to empty list", repo.presets.value.isEmpty())
        assertFalse("corrupt active file should be moved aside", storeFile.exists())
        val quarantined = storeFile.parentFile?.listFiles { f -> f.name.startsWith("presets.json.corrupt-") }.orEmpty()
        assertEquals("corrupt file must be backed up", 1, quarantined.size)
    }

    @Test
    fun builtInPresetNamesAreProtectedCaseInsensitively() {
        val repo = CustomPresetRepository(storeFile, lutCacheDir)
        val look = CustomPresetLookParams()

        val forbidden = listOf("Clear", "clear", "CLEAR", "Alpine", "alpine", "Negative", "NEGATIVE", "Mono", "mono", "原图", "Original")
        for (name in forbidden) {
            val res = repo.saveOrOverwrite(name, GrainFilmLibrary.PRESET_ID_AIRY_400, look, allowOverwrite = true)
            assertTrue("expected InvalidName for built-in '$name'", res is CustomPresetSaveResult.InvalidName)
            assertEquals(
                CustomPresetNameValidation.ReservedBuiltIn,
                (res as CustomPresetSaveResult.InvalidName).validation,
            )
        }
        assertTrue(repo.presets.value.isEmpty())

        // Empty and >20-char names are also rejected.
        assertTrue(
            repo.saveOrOverwrite("   ", GrainFilmLibrary.PRESET_ID_AIRY_400, look)
                is CustomPresetSaveResult.InvalidName,
        )
        assertTrue(
            repo.saveOrOverwrite("123456789012345678901", GrainFilmLibrary.PRESET_ID_AIRY_400, look)
                is CustomPresetSaveResult.InvalidName,
        )

        // Rename to a built-in name is also blocked.
        val created = (repo.saveOrOverwrite("胶片暖调", GrainFilmLibrary.PRESET_ID_AIRY_400, look) as CustomPresetSaveResult.Saved).preset
        val renameRes = repo.rename(created.id, "mono")
        assertTrue(renameRes is CustomPresetRenameResult.InvalidName)
        assertEquals("胶片暖调", repo.findById(created.id)?.name)
    }

    @Test
    fun whitelistExcludesNonLookFieldsAndApplyPreservesPhotoFramingAndSystemSettings() {
        val sourceState = GrainFilmLibrary.createParamsState(GrainFilmLibrary.defaultSelection()).apply {
            exposureCompensationEv = 0.65f
            creativeWbTemp = 18f
            creativeWbTint = -6f
            contrast = 12f
            saturation = -14f
            vibrance = 10f
            skinTone = 15f
            vignette = -18f
            GrainDialModel.writeGrainPercent(this, 34f)
            // Non-look / per-photo / export fields that MUST NOT enter the custom preset:
            crop = true
            cropCenter = 0.42f to 0.58f
            cropSize = 0.6f to 0.7f
            straightenDegrees = 4.5f
            aspectRatio = GrainAspectRatio.R65_24.id
            aspectOrientation = GrainAspectOrientation.LANDSCAPE.id
            previewMaxSize = 1280
            outputColorSpace = ColorSpace.ADOBE_RGB
            outputGamutCompress = OutputGamutCompress.ACES_RGC
        }

        val extracted = CustomPresetLookParams.fromParamsState(sourceState)
        val serializedJson = extracted.toJson().toString()
        // Verify forbidden keys are completely absent from persisted preset JSON.
        val forbiddenKeys = listOf(
            "crop",
            "cropCenter",
            "cropSize",
            "straighten",
            "aspectRatio",
            "aspectOrientation",
            "previewMaxSize",
            "outputColorSpace",
            "outputGamutCompress",
            "sourceMeta",
            "masks",
        )
        for (key in forbiddenKeys) {
            assertFalse("whitelist JSON must not contain '$key'", serializedJson.contains("\"$key\""))
        }

        val preset = CustomPreset(
            id = "preset-whitelist-1",
            name = "复古暖影",
            baseFilmId = GrainFilmLibrary.PRESET_ID_AIRY_400,
            look = extracted,
        )

        // Apply onto a target photo with completely different framing & system settings.
        val targetPhoto = GrainFilmLibrary.createParamsState(GrainFilmLibrary.defaultSelection()).apply {
            crop = true
            cropCenter = 0.30f to 0.70f
            cropSize = 0.80f to 0.50f
            straightenDegrees = -2.5f
            aspectRatio = GrainAspectRatio.R1_1.id
            aspectOrientation = GrainAspectOrientation.PORTRAIT.id
            previewMaxSize = 960
            outputColorSpace = ColorSpace.ADOBE_RGB
            outputGamutCompress = OutputGamutCompress.ACES_RGC
        }

        CustomPresetRules.applyToEditor(targetPhoto, preset)

        // Look & texture fields ARE applied:
        assertEquals(0.65f, targetPhoto.exposureCompensationEv, 1e-4f)
        assertEquals(18f, targetPhoto.creativeWbTemp, 1e-4f)
        assertEquals(-6f, targetPhoto.creativeWbTint, 1e-4f)
        assertEquals(12f, targetPhoto.contrast, 1e-4f)
        assertEquals(-14f, targetPhoto.saturation, 1e-4f)
        assertEquals(10f, targetPhoto.vibrance, 1e-4f)
        assertEquals(15f, targetPhoto.skinTone, 1e-4f)
        assertEquals(-18f, targetPhoto.vignette, 1e-4f)
        assertEquals(34f, GrainDialModel.readGrainPercent(targetPhoto), 0.5f)

        // Per-photo framing & system settings are strictly preserved:
        assertTrue(targetPhoto.crop)
        assertEquals(0.30f to 0.70f, targetPhoto.cropCenter)
        assertEquals(0.80f to 0.50f, targetPhoto.cropSize)
        assertEquals(-2.5f, targetPhoto.straightenDegrees, 1e-4f)
        assertEquals(GrainAspectRatio.R1_1.id, targetPhoto.aspectRatio)
        assertEquals(GrainAspectOrientation.PORTRAIT.id, targetPhoto.aspectOrientation)
        assertEquals(960, targetPhoto.previewMaxSize)
        assertEquals(ColorSpace.ADOBE_RGB, targetPhoto.outputColorSpace)
        assertEquals(OutputGamutCompress.ACES_RGC, targetPhoto.outputGamutCompress)
    }

    @Test
    fun lutCacheSelfHealsOnMissingCorruptHashChangeAndCleansOnDelete() = runBlocking {
        val repo = CustomPresetRepository(storeFile, lutCacheDir)
        val initialLook = CustomPresetLookParams(
            exposureCompensationEv = 0.25f,
            creativeWbTemp = 8f,
            saturation = -10f,
            grainPercent = 20f,
            vignette = -8f,
        )
        val preset = (repo.saveOrOverwrite("胶片测试", GrainFilmLibrary.PRESET_ID_AIRY_400, initialLook) as CustomPresetSaveResult.Saved).preset

        val bakeCount = AtomicInteger(0)
        fun fakeBake(seed: Float): CubeLut {
            bakeCount.incrementAndGet()
            val arr = FloatArray(33 * 33 * 33 * 3) { idx -> ((idx % 97) / 97f + seed).coerceIn(0f, 1f) }
            return CubeLut(33, arr)
        }

        // 1. Missing cache -> bakes once and writes disk file.
        val first = CustomPresetLutCache.getOrBakeLut(
            cacheDir = lutCacheDir,
            preset = preset,
            domain = CustomPresetLutDomain.VIEWFINDER_SRGB,
            baker = { fakeBake(0.1f) },
        )
        assertNotNull(first)
        assertEquals(1, bakeCount.get())
        val cachedFile = CustomPresetLutCache.lutFile(lutCacheDir, preset, CustomPresetLutDomain.VIEWFINDER_SRGB)
        assertTrue(cachedFile.isFile)

        // 2. Clear memory cache -> loads from disk with 0 re-bakes.
        CustomPresetLutCache.clearMemoryForTest()
        val fromDisk = CustomPresetLutCache.getOrBakeLut(
            cacheDir = lutCacheDir,
            preset = preset,
            domain = CustomPresetLutDomain.VIEWFINDER_SRGB,
            baker = { fakeBake(0.9f) },
        )
        assertNotNull(fromDisk)
        assertEquals(1, bakeCount.get())
        assertEquals(first!!.rgb[10], fromDisk!!.rgb[10], 1e-6f)

        // 3. Input-domain isolation: RAW_HDR must not reuse VIEWFINDER_SRGB file.
        val rawDomainLut = CustomPresetLutCache.getOrBakeLut(
            cacheDir = lutCacheDir,
            preset = preset,
            domain = CustomPresetLutDomain.RAW_HDR,
            baker = { fakeBake(0.2f) },
        )
        assertNotNull(rawDomainLut)
        assertEquals(2, bakeCount.get())

        // 4. Corrupt bytes (truncate file) -> self-heals by re-baking and rewriting cleanly.
        CustomPresetLutCache.clearMemoryForTest()
        cachedFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        val healed = CustomPresetLutCache.getOrBakeLut(
            cacheDir = lutCacheDir,
            preset = preset,
            domain = CustomPresetLutDomain.VIEWFINDER_SRGB,
            baker = { fakeBake(0.3f) },
        )
        assertNotNull(healed)
        assertEquals(3, bakeCount.get())
        assertTrue(cachedFile.length() > 400_000L)

        // 5. Pointwise parameter change -> new hash triggers re-bake and prunes old file.
        val updatedPreset = preset.copy(look = preset.look.copy(creativeWbTemp = 24f))
        assertNotEquals(preset.pointwiseLutHash, updatedPreset.pointwiseLutHash)
        val rebaked = CustomPresetLutCache.getOrBakeLut(
            cacheDir = lutCacheDir,
            preset = updatedPreset,
            domain = CustomPresetLutDomain.VIEWFINDER_SRGB,
            baker = { fakeBake(0.4f) },
        )
        assertNotNull(rebaked)
        assertEquals(4, bakeCount.get())
        assertFalse("old hash file should be pruned", cachedFile.exists())
        val newFile = CustomPresetLutCache.lutFile(lutCacheDir, updatedPreset, CustomPresetLutDomain.VIEWFINDER_SRGB)
        assertTrue(newFile.isFile)

        // 6. Deleting preset from repository purges all its `.lut` files across domains.
        repo.delete(preset.id)
        val remaining = lutCacheDir.listFiles { f -> f.name.endsWith(".lut") }.orEmpty()
        assertTrue("all .lut files for deleted preset must be removed", remaining.isEmpty())
    }

    @Test
    fun deletingCustomPresetDoesNotBreakHistoricalPhotoSidecar() {
        val repo = CustomPresetRepository(storeFile, lutCacheDir)
        val look = CustomPresetLookParams(
            filmProfile = "fujifilm_c200",
            printProfile = "fujifilm_crystal_archive_typeii",
            exposureCompensationEv = 0.55f,
            creativeWbTemp = -14f,
            creativeWbTint = 7f,
            contrast = 9f,
            saturation = -12f,
            vibrance = 16f,
            skinTone = 6f,
            grainPercent = 31f,
            vignette = -14f,
            halationActive = true,
            halHalationAmount = 0.85f,
            toneCurveActive = true,
            toneCurveMaster = listOf(0f to 0f, 0.5f to 0.54f, 1f to 1f),
        )
        val saved = (repo.saveOrOverwrite("清冷松林", GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, look) as CustomPresetSaveResult.Saved).preset

        // Produce a full photo Sidecar using the custom preset.
        val photoState = CustomPresetRules.createParamsState(saved)
        val sidecarJson = Presets.toJsonString(photoState)

        // Completely delete the custom preset from repository & disk.
        assertNotNull(repo.delete(saved.id))
        assertNull(repo.findById(saved.id))
        assertTrue(repo.presets.value.isEmpty())

        // Re-open the historical Sidecar after deletion -> must deserialize 100% intact.
        val restored = ParamsState()
        Presets.decode(Presets.parseImportJson(sidecarJson), restored)

        assertEquals(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200, restored.grainPresetId)
        assertEquals("fujifilm_c200", restored.filmProfile)
        assertEquals("fujifilm_crystal_archive_typeii", restored.printProfile)
        assertEquals(saved.id, restored.customPresetId)
        assertEquals("清冷松林", restored.customPresetName)
        assertEquals(0.55f, restored.exposureCompensationEv, 1e-4f)
        assertEquals(-14f, restored.creativeWbTemp, 1e-4f)
        assertEquals(7f, restored.creativeWbTint, 1e-4f)
        assertEquals(9f, restored.contrast, 1e-4f)
        assertEquals(-12f, restored.saturation, 1e-4f)
        assertEquals(16f, restored.vibrance, 1e-4f)
        assertEquals(6f, restored.skinTone, 1e-4f)
        assertEquals(31f, GrainDialModel.readGrainPercent(restored), 0.5f)
        assertEquals(-14f, restored.vignette, 1e-4f)
        assertTrue(restored.halationActive)
        assertEquals(0.85f, restored.halHalationAmount, 1e-4f)
        assertTrue(restored.toneCurveActive)
        assertEquals(3, restored.toneCurveMaster.size)
    }

    @Test
    fun deletingActiveCustomPresetFallsBackSafelyToBaseBuiltInFilm() {
        val customMono = CustomPreset(
            id = "custom-mono-99",
            name = "高反差银盐",
            baseFilmId = GrainFilmLibrary.PRESET_ID_BW_TRIX_400,
            look = CustomPresetLookParams(
                filmProfile = "kodak_tri_x_400",
                printProfile = SilverPrint.MULTIGRADE,
                grainPercent = 52f,
            ),
        )
        val activeSelection = CustomPresetRules.toFilmSelection(customMono)
        assertTrue(activeSelection.isCustomPreset)

        // Rename updates the active camera selection in place.
        val renamed = customMono.copy(name = "纪实银盐")
        val afterRename = resolveCameraSelectionAfterPresetChange(activeSelection, listOf(renamed))
        assertEquals("纪实银盐", afterRename.displayName)
        assertEquals(customMono.id, afterRename.customPresetId)

        // Deleting the active preset falls back immediately to its built-in base (Mono).
        val afterDelete = resolveCameraSelectionAfterPresetChange(activeSelection, emptyList())
        assertFalse(afterDelete.isCustomPreset)
        assertNull(afterDelete.customPresetId)
        assertEquals(GrainFilmLibrary.PRESET_ID_BW_TRIX_400, afterDelete.presetId)
        assertEquals("Mono", afterDelete.displayName)

        // Built-in selections are never altered.
        val builtInAlpine = GrainFilmLibrary.findQuickPresetById(GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200)!!
        assertEquals(builtInAlpine, resolveCameraSelectionAfterPresetChange(builtInAlpine, emptyList()))
    }

    @Test
    fun smokedGlassDialogLayoutAdaptsToLandscapeAndPortraitBounds() {
        // Short phone landscape (e.g. 800x360 dp) uses compact vertical chrome and bounded height/width.
        val landscape = resolveVoraDialogLayoutSpec(screenWidthDp = 800, screenHeightDp = 360)
        assertTrue(landscape.isCompactHeight)
        assertTrue("landscape maxHeight must stay below screen height", landscape.maxHeightDp in 220f..340f)
        assertTrue("landscape maxWidth must stay balanced", landscape.maxWidthDp in 320f..480f)
        assertEquals(14f, landscape.verticalPaddingDp, 1e-4f)
        assertEquals(8f, landscape.titleBottomSpacerDp, 1e-4f)
        assertEquals(10f, landscape.actionsTopSpacerDp, 1e-4f)

        // Portrait phone (360x800 dp) keeps standard breathing room.
        val portrait = resolveVoraDialogLayoutSpec(screenWidthDp = 360, screenHeightDp = 800)
        assertFalse(portrait.isCompactHeight)
        assertTrue(portrait.maxWidthDp in 280f..420f)
        assertTrue(portrait.maxHeightDp in 320f..680f)
        assertEquals(20f, portrait.verticalPaddingDp, 1e-4f)
        assertEquals(12f, portrait.titleBottomSpacerDp, 1e-4f)
        assertEquals(18f, portrait.actionsTopSpacerDp, 1e-4f)
    }
}
