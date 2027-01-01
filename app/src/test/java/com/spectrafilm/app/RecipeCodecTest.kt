package com.spectrafilm.app

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import kotlin.io.encoding.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecipeCodecTest {
    @get:Rule val folder = TemporaryFolder()
    private val look = CustomPresetLookParams(
        contrast = 27.125f, shadows = -7f, saturation = 5.2f, grainPercent = 32.7f,
        toneCurveActive = true, toneCurveRed = listOf(0f to .01f, .45f to .6123456f, 1f to 1f),
        halHalationStrengthPct = Triple(20f, .8f, 2f),
    )
    private val recipe = FilmRecipe("山影[1]", GrainFilmLibrary.PRESET_ID_AIRY_400, look, "林熙哲")

    private fun wrap(json: String): String {
        val bytes = ByteArrayOutputStream()
        DeflaterOutputStream(bytes).use { it.write(json.toByteArray()) }
        return RecipeCodec.PREFIX + Base64.UrlSafe.encode(bytes.toByteArray()).trimEnd('=')
    }

    @Test fun mixedMessageRoundTrip() {
        val code = RecipeCodec.encode(recipe)
        assertTrue(code.matches(Regex("VORA-RECIPE://v1/[A-Za-z0-9_-]+")))
        assertEquals(RecipeRead.Valid(recipe), RecipeCodec.decode("【胶片配方】\n$code。收藏 #Vora"))
    }

    @Test fun allBasesKeepTheirActualDialValues() {
        for (id in CustomPresetRules.ALLOWED_BASE_FILM_IDS) {
            val state = GrainFilmLibrary.createParamsState(requireNotNull(GrainFilmLibrary.findQuickPresetById(id)))
            val item = FilmRecipe("Field", id, CustomPresetLookParams.fromParamsState(state))
            assertEquals(RecipeRead.Valid(item), RecipeCodec.decode(RecipeCodec.encode(item)))
        }
    }

    @Test fun failuresAreTypedAndBounded() {
        val code = RecipeCodec.encode(recipe)
        assertEquals(RecipeRead.Error.NOT_VORA, RecipeCodec.decode("https://example.org/"))
        assertEquals(RecipeRead.Error.VERSION, RecipeCodec.decode(code.replace("v1/", "v2/")))
        assertEquals(RecipeRead.Error.VERSION, RecipeCodec.decode(wrap("""{"v":2,"n":"A","b":"airy_400","p":{}}""")))
        assertEquals(RecipeRead.Error.MISSING, RecipeCodec.decode(wrap("""{"v":1,"n":"A","p":{}}""")))
        assertEquals(RecipeRead.Error.INVALID, RecipeCodec.decode(wrap("""{"v":1,"n":"Clear","b":"airy_400","p":{}}""")))
        assertEquals(RecipeRead.Error.INVALID, RecipeCodec.decode(wrap("""{"v":1,"n":"A","b":"unlisted","p":{}}""")))
        for (bad in listOf(code.dropLast(2), code + "x", wrap("[".repeat(5000)), wrap(" ".repeat(50000)),
            wrap("""{"v":1,"n":"A","b":"airy_400","p":{"e":"NaN"}}"""),
            wrap("""{"v":1,"n":"A","b":"airy_400","p":{"tm":[[1,1],[0,0]]}}"""))) {
            assertEquals(RecipeRead.Error.DAMAGED, RecipeCodec.decode(bad))
        }
    }

    @Test fun futureKeysIgnoredAndPhysicalLimitsApplied() {
        val input = wrap("""{"v":1,"b":"airy_400","n":"Fog","p":{"new":1,"e":500,"c":-600,"np":999,"lb":100,"lr":[-5,120,8],"mz":0,"fg":-2}}""")
        val result = (RecipeCodec.decode(input) as RecipeRead.Valid).recipe.look
        assertEquals(CustomPresetLookParams(exposureCompensationEv = 3f, contrast = -100f, grainPercent = 100f,
            halNBounces = 5, halHalationStrengthPct = Triple(0f, 100f, 8f), contrastMaskScale = .002f,
            filmGammaFactor = .05f), result)
    }

    @Test fun conflictsRequireConsentCopiesAreUniqueAndOverwriteKeepsIdentity() = runBlocking {
        val file = folder.newFile().also { it.delete() }
        val dir = folder.newFolder()
        val repo = CustomPresetRepository(file, dir)
        val original = recipe.copy(name = "12345678901234567890")
        val stored = (repo.importRecipe(original) as CustomPresetSaveResult.Saved).preset
        val update = original.copy(look = look.copy(contrast = -41f), author = "Y")
        assertEquals(CustomPresetSaveResult.NameConflict(stored), repo.importRecipe(update))
        assertEquals(listOf(stored), repo.presets.value)
        for (i in 2..3) {
            val copy = (repo.importRecipe(update, copy = true) as CustomPresetSaveResult.Saved).preset
            assertEquals("1234567890123456 ($i)", copy.name)
            assertNotEquals(stored.id, copy.id)
        }
        val overwritten = repo.importRecipe(update, replace = stored) as CustomPresetSaveResult.Saved
        assertTrue(overwritten.overwritten)
        assertEquals(stored.id, overwritten.preset.id)
        assertTrue(repo.importRecipe(original, replace = stored) is CustomPresetSaveResult.NameConflict)
        assertEquals(overwritten.preset, CustomPresetRepository(file, dir).findById(stored.id))
        assertEquals("Y", overwritten.preset.recipeAuthor)
    }
}
