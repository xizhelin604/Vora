package com.spectrafilm.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.net.toUri
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecipeCardTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun jpeg(source: Bitmap, quality: Int): ByteArray = ByteArrayOutputStream().use {
        assertTrue(source.compress(Bitmap.CompressFormat.JPEG, quality, it))
        it.toByteArray()
    }

    @Test fun bothPapersSurviveGalleryJpegResizeAndSocialRecompression() {
        for (warm in listOf(false, true)) {
            val index = if (warm) 1 else 2
            val src = BitmapFactory.decodeFile(File("../docs/assets/single$index.jpg").absolutePath)
            val photo = if (warm) Bitmap.createBitmap(src, 72, 72, 1654, 1100)
                else Bitmap.createBitmap(src, 67, 67, 1500, 996)
            src.recycle()
            val base = if (warm) GrainFilmLibrary.PRESET_ID_AIRY_400 else GrainFilmLibrary.PRESET_ID_CLEAR_SKY_C200
            val stock = requireNotNull(GrainFilmLibrary.findQuickPresetById(base))
            val look = CustomPresetLookParams.fromParamsState(GrainFilmLibrary.createParamsState(stock))
                .copy(exposureCompensationEv = if (warm) .45f else -.25f, contrast = if (warm) -12f else 18f,
                    grainPercent = if (warm) 28f else 19f, halHalationAmount = if (warm) 1.2f else .8f,
                    halationActive = true, grainActive = true, vibrance = -8.5f, shadows = 7f)
            val recipe = FilmRecipe(if (warm) "雪线来信" else "Blue Divide", base, look,
                if (warm) "林熙哲" else "Xizhe Lin")
            val card = RecipeCard(recipe, warm, photo)
            val page = card.render(ctx)
            assertEquals(if (warm) 0xfffbf8f1.toInt() else 0xff0e0e0e.toInt(), page.getPixel(0, 0))
            assertNotEquals(page.getPixel(0, 0), page.getPixel(64, 64))
            photo.recycle()
            val bytes = jpeg(page, 96)
            page.recycle()
            val full = File(ctx.cacheDir, "original.jpg").apply { writeBytes(bytes) }
            assertEquals(RecipeRead.Valid(recipe), runBlocking { RecipeQr.scan(ctx, full.toUri()) })
            val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            assertEquals(RecipeRead.Valid(recipe), RecipeQr.read(ctx, original))
            for (edge in listOf(1080, 960, 800)) {
                val resized = Bitmap.createScaledBitmap(original, edge, edge, true)
                val compressed = jpeg(resized, 65)
                resized.recycle()
                val file = File(ctx.cacheDir, "recompressed.jpg").apply { writeBytes(compressed) }
                assertEquals("warm=$warm edge=$edge bytes=${card.code.length}",
                    RecipeRead.Valid(recipe), runBlocking { RecipeQr.scan(ctx, file.toUri()) })
            }
            original.recycle()
            if (System.getenv("VORA_RECIPE_SAMPLES") == "1") {
                val dir = File("/tmp/vora_recipe_card_samples").apply { mkdirs() }
                File(dir, if (warm) "recipe_card_warm.jpg" else "recipe_card_dark.jpg").writeBytes(bytes)
            }
        }
    }

    @Test fun plainPhotoAndForeignCodesFallThroughAndFullImageSearchWorks() {
        val image = Bitmap.createBitmap(960, 960, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        fun draw(text: String) {
            canvas.drawColor(Color.WHITE)
            val qr = RecipeQr.modules(text)
            for (x in 0 until qr.width) for (y in 0 until qr.height) {
                if (qr[x, y]) canvas.drawRect(x * 5f, y * 5f, x * 5f + 5, y * 5f + 5, android.graphics.Paint())
            }
        }
        assertEquals(RecipeRead.Error.NOT_VORA, RecipeQr.read(ctx, image))
        draw("https://example.org")
        assertEquals(RecipeRead.Error.NOT_VORA, RecipeQr.read(ctx, image))
        val recipe = FilmRecipe("Nord", GrainFilmLibrary.PRESET_ID_AIRY_400, CustomPresetLookParams())
        draw(RecipeCodec.encode(recipe))
        assertEquals(RecipeRead.Valid(recipe), RecipeQr.read(ctx, image))
        assertEquals(RecipeRead.Error.INVALID, decodeRecipe(ctx,
            RecipeCodec.encode(recipe.copy(look = recipe.look.copy(filmProfile = "missing")))))
        image.recycle()
    }
}
