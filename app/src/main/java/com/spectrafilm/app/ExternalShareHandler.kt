/* Vora — system image shares. GPLv3. */
package com.spectrafilm.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.CapturedPhotoRecord
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.app.lightbox.ExternalImportProgress
import com.spectrafilm.app.lightbox.ExternalPhotoImporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.WeakHashMap

internal data class ImageShare(val uris: List<Uri>, val multiple: Boolean, val clipped: Boolean, val invalid: Boolean)

internal enum class ShareDestination { EDITOR, LIGHTBOX, FAILED }

/** Ordered, durable film-roll records. A partial batch never unexpectedly opens a single editor. */
internal data class ImportedBatch(val frames: List<CapturedPhotoRecord>, val multiple: Boolean, val skipped: Boolean) {
    val destination: ShareDestination
        get() = when {
            frames.isEmpty() -> ShareDestination.FAILED
            multiple -> ShareDestination.LIGHTBOX
            else -> ShareDestination.EDITOR
        }
}

/** Activity-scoped. Only accept a new delivery, never a resume or a history replay. */
internal class ExternalShareHandler : ViewModel() {
    val editorIntent = mutableStateOf<Intent?>(null)
    private val consumed = WeakHashMap<Intent, Unit>()
    private var job: Job? = null
    var progress by mutableStateOf<ExternalImportProgress?>(null)
        private set
    var notice by mutableStateOf<Int?>(null)
    var focus by mutableStateOf<ImportedBatch?>(null)
    var pending by mutableStateOf<ImportedBatch?>(null)
        private set

    var offeredRecipe by mutableStateOf<FilmRecipe?>(null)
        private set
    private var photoChoice: CompletableDeferred<Boolean>? = null

    fun finishRecipe(editPhoto: Boolean) {
        photoChoice?.complete(editPhoto)
    }

    internal suspend fun checkRecipe(app: Context, share: ImageShare, action: String?): FilmRecipe? {
        if (action != Intent.ACTION_SEND || share.invalid || share.multiple) return null
        val uri = share.uris.singleOrNull() ?: return null
        if (uri.authority?.substringAfterLast('@') == SharedSourceCopies.authority(app)) return null
        return (RecipeQr.scan(app, uri) as? RecipeRead.Valid)?.recipe
    }

    fun take(intent: Intent): ImageShare? {
        if (!accepts(intent.action) || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 ||
            consumed.put(intent, Unit) != null
        ) return null
        return runCatching { parse(intent) }.getOrElse { ImageShare(emptyList(), false, false, true) }
    }

    fun receive(app: Context, intent: Intent) {
        val share = take(intent) ?: return
        if (job?.isCompleted == false || pending != null) {
            notice = R.string.lightbox_import_busy
            return
        }
        notice = if (share.clipped) R.string.share_limit else null
        val action = intent.action
        job = viewModelScope.launch {
            try {
                // Keep the grant and this single-flight job alive across configuration changes.
                // No photo is copied, indexed or developed until the user chooses the editor.
                val recipe = checkRecipe(app, share, action)
                if (recipe != null) {
                    val choice = CompletableDeferred<Boolean>()
                    photoChoice = choice
                    offeredRecipe = recipe
                    if (!choice.await()) return@launch
                    offeredRecipe = null
                }
                val imported = ExternalPhotoImporter.importShare(app, share) { progress = it }
                val frames = imported.frames
                // Wait for the first recipe write before exposing controls. Otherwise a late
                // automatic development could overwrite the first edits on a shared RAW.
                val usable = if (!share.multiple && frames.size == 1) {
                    val id = frames.single().id
                    CaptureFilmRoll.records.first { roll ->
                        roll.find { it.id == id }?.status != DevelopStatus.DEVELOPING
                    }.filter { it.id == id && it.status == DevelopStatus.READY }
                } else frames
                pending = imported.copy(frames = usable)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                pending = ImportedBatch(emptyList(), share.multiple, true)
            } finally {
                photoChoice = null
                offeredRecipe = null
                progress = null
            }
        }
    }

    fun cancel() = job?.cancel()
    fun consume(batch: ImportedBatch) {
        if (pending === batch) pending = null
    }

    companion object {
        const val LIMIT = 24

        fun accepts(action: String?) = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE

        // The platform often mirrors EXTRA_STREAM into ClipData. Use only one representation.
        @Suppress("DEPRECATION") // Inspect the actual shape, including mixed/invalid parcelable lists.
        private fun parse(intent: Intent): ImageShare {
            val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
            if (intent.type?.startsWith("image/", ignoreCase = true) != true) {
                return ImageShare(emptyList(), multiple, false, true)
            }
            val streams = intent.extras?.get(Intent.EXTRA_STREAM)
            val clip = intent.clipData
            val items = when {
                multiple && streams is List<*> && streams.isNotEmpty() -> streams.asSequence()
                streams is Uri -> sequenceOf(streams)
                clip != null -> (0 until clip.itemCount).asSequence().map { clip.getItemAt(it).uri }
                else -> emptySequence()
            }
            val uris = linkedSetOf<Uri>()
            var invalid = false
            var clipped = false
            var count = 0
            for (item in items) {
                count++
                if (item !is Uri || item.scheme != "content" || item.authority.isNullOrBlank()) {
                    invalid = true
                } else if (uris.add(item) && uris.size > LIMIT) {
                    clipped = true
                    break
                }
                if (!multiple) break
            }
            return ImageShare(uris.take(LIMIT), multiple && count > 1, clipped, invalid || uris.isEmpty())
        }
    }
}
