package com.spectrafilm.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecipeUiTest {
    @get:Rule(order = 0) val host = ComposeHostActivityRule()
    @get:Rule(order = 1) val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val recipe = FilmRecipe("Last Snow", GrainFilmLibrary.PRESET_ID_AIRY_400, CustomPresetLookParams(), "XL")
    private fun action(id: Int) = compose.onNodeWithText(app.getString(id))
    private val clipboard get() = requireNotNull(app.getSystemService(ClipboardManager::class.java))

    @Test fun presetMenuCanSwitchPaperAndCopy() {
        val preset = CustomPreset(name = recipe.name, baseFilmId = recipe.base, look = recipe.look,
            recipeAuthor = recipe.author)
        compose.setContent {
            ManageCustomPresetDialog(preset, listOf(preset), { _, _ -> }, {}, {})
        }
        action(R.string.recipe_share).performClick()
        action(R.string.cs_warm).performScrollTo().performClick()
        compose.waitUntil(6000) { isEnabled().matches(action(R.string.recipe_copy).fetchSemanticsNode()) }
        action(R.string.recipe_copy).performScrollTo().performClick()
        assertEquals(RecipeRead.Valid(recipe), RecipeCodec.decode(clipboard.primaryClip!!.getItemAt(0).text.toString()))
    }

    @Test fun manualPasteNeedsConfirmation() {
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "【Vora】\n${RecipeCodec.encode(recipe)} #stock"))
        compose.setContent { RecipeImportButton() }
        action(R.string.recipe_import).performClick()
        action(R.string.recipe_paste).performClick()
        action(R.string.recipe_read).performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText(recipe.name).fetchSemanticsNodes().isNotEmpty() }
        action(R.string.recipe_add).assertIsDisplayed()
        action(R.string.recipe_edit).assertDoesNotExist()
        assertNull(app.appContainer.customPresets.findByNameIgnoreCase(recipe.name))
    }

    @Test fun receivedCardCanContinueAsPhotoWithoutSavingPreset() {
        var edit = false
        compose.setContent { RecipeImportDialog(recipe, { edit = true }, {}) }
        action(R.string.recipe_add).assertExists()
        action(R.string.recipe_edit).performScrollTo().performClick()
        assertTrue(edit)
        assertNull(app.appContainer.customPresets.findByNameIgnoreCase(recipe.name))
    }

    @Test fun onlySingleSendOffersACardAndCacheAttachmentIsReadable() = runBlocking {
        val card = RecipeCard(recipe, false, null)
        // Robolectric allocates a fresh cacheDir per test, while AndroidX caches roots per authority.
        val provider = FileProvider()
        val info = app.packageManager.resolveContentProvider(SharedSourceCopies.authority(app), 0)
        provider.attachInfo(app, requireNotNull(info))
        val attachment = try {
            val uri = card.publish(app, gallery = false)
            assertEquals(SharedSourceCopies.authority(app), uri.authority)
            requireNotNull(provider.openFile(uri, "r")).use { assertTrue(it.statSize > 0) }
            uri
        } finally {
            // Evict this sandbox's cached paths before other test classes run.
            FileProvider().attachInfo(app, info)
        }
        val image = card.render(app, 1024)
        val data = ByteArrayOutputStream().apply { image.compress(Bitmap.CompressFormat.JPEG, 95, this) }.toByteArray()
        image.recycle()
        val uri = Uri.parse("content://photos/images/58")
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(data) }
        val receiver = ExternalShareHandler()
        val share = ImageShare(listOf(uri), multiple = false, clipped = false, invalid = false)
        assertNull(receiver.checkRecipe(app, share, Intent.ACTION_SEND_MULTIPLE))
        assertNull(receiver.checkRecipe(app, share.copy(uris = listOf(attachment)), Intent.ACTION_SEND))
        assertEquals(recipe, receiver.checkRecipe(app, share, Intent.ACTION_SEND))
        assertNull(receiver.pending)
    }
}
