/*
 * Spektrafilm for Android — the editor's open placeholder, the swipe to the neighbouring photo
 * and the folder strip. GPLv3. Film modeling powered by spektrafilm.
 *
 * Moved verbatim out of EditorScreen (#273). Editor values that the effects read after launch
 * (the preview, preview-busy, rotation) are passed as their state holders and re-bound as
 * local delegates, so those reads stay live exactly as before.
 */
package com.spectrafilm.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.camera.DevelopStatus
import com.spectrafilm.engine.SpektraEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private const val OPEN_PLACEHOLDER_HOLD_MS = 600L

internal class EditorPhotoBrowse(
    val openPlaceholder: Bitmap?,
    val photoSwipe: PhotoSwipeNeighbours?,
    val folderStrip: FolderStripModel?,
    val browseFrames: List<BrowseFrame> = emptyList(),
    val currentBrowseIndex: Int = -1,
)

@Composable
internal fun rememberEditorPhotoBrowse(
    ctx: Context,
    dispatchers: AppDispatchers,
    settings: AppSettings,
    profiles: List<String>,
    engine: SpektraEngine?,
    state: ParamsState,
    sourceUri: Uri?,
    sourceKind: SourceKind,
    sourceAuthorizationRequired: Boolean,
    rotationState: State<SourceRotation>,
    previewState: State<Bitmap?>,
    previewBusyState: State<Boolean>,
    interacting: State<Boolean>,
    previewTick: Int,
    previewLock: EditorPreviewLock,
    previewLockState: EditorPreviewLockState,
    incomingImageIntent: MutableState<Intent?>,
    onSelectFrame: ((BrowseFrame) -> Unit)? = null,
): EditorPhotoBrowse {
    val rotation by rotationState
    val preview by previewState
    val previewBusy by previewBusyState
    // #286: a display-only stand-in (the file's embedded thumbnail, else the provider's) shown
    // from the moment a source is picked or restored until the first engine render lands.
    // It never feeds the engine, an export or a cache. Keyed on the source identity only:
    // a later rotate does not reload it, because by then the render is on screen.
    var openPlaceholder by remember { mutableStateOf<Bitmap?>(null) }
    // The plain thumbnail the stand-in came from, kept so its film look can still be
    // rendered when the engine finishes loading after the thumbnail arrived (cold start).
    var placeholderSource by remember { mutableStateOf<Bitmap?>(null) }
    // The neighbour a swipe slid in, already in the film look: it stands in for the opened
    // photo until that photo's own graded thumbnail is ready, so the hand-off never steps
    // back to the plain thumbnail (film look -> plain -> film look).
    var swipeHandoff by remember { mutableStateOf<Pair<String, Bitmap>?>(null) }
    LaunchedEffect(
        sourceUri,
        sourceKind,
        sourceAuthorizationRequired,
        previewLockState.photoId,
        previewLockState.generation,
        previewLockState.hasSavedFinishedCache,
    ) {
        val expectedPhotoId = previewLockState.photoId
        val expectedGeneration = previewLockState.generation
        val handoff = swipeHandoff?.takeIf { it.first == sourceUri?.toString() }?.second
        swipeHandoff = null
        // When the target photo already has a saved developed render cache on disk, keep
        // the canvas locked on that authentic finished photo until the settled final render
        // arrives — never load raw/ungraded DNG provider thumbnails or flash PlaceholderLook.
        if (!previewLock.canPublishIntermediatePlaceholder(expectedPhotoId, expectedGeneration)) {
            openPlaceholder = null
            placeholderSource = null
            return@LaunchedEffect
        }
        openPlaceholder = handoff?.takeIf { !it.isRecycled && preview == null }
        val seeded = openPlaceholder != null
        placeholderSource = null
        val uri = sourceUri ?: return@LaunchedEffect
        if (sourceKind == SourceKind.DEMO || sourceAuthorizationRequired) return@LaunchedEffect
        OpenPlaceholder.load(
            ctx.applicationContext,
            uri,
            rotation,
            dispatchers.io,
            rawSource = sourceKind == SourceKind.RAW,
        ) { bmp ->
            // A render that already landed, a source switch, or a saved-cache lock wins.
            if (
                preview == null &&
                previewLock.canPublishIntermediatePlaceholder(expectedPhotoId, expectedGeneration)
            ) {
                // A graded swipe hand-off stays up; the look effect below replaces it.
                if (!seeded) openPlaceholder = bmp
                placeholderSource = bmp
            } else if (!bmp.isRecycled) {
                bmp.recycle()
            }
        }
    }
    // Give the stand-in the photo's film look (PlaceholderLook), so the real render changes
    // only detail when it lands. Strictly gated on Sidecar readiness + (photoId, generation)
    // and skipped whenever a saved finished render already backs the canvas.
    LaunchedEffect(
        placeholderSource,
        engine,
        previewTick,
        previewLockState.photoId,
        previewLockState.generation,
        previewLockState.sidecarReady,
        previewLockState.hasSavedFinishedCache,
    ) {
        val expectedPhotoId = previewLockState.photoId
        val expectedGeneration = previewLockState.generation
        val src = placeholderSource ?: return@LaunchedEffect
        val e = engine ?: return@LaunchedEffect
        if (preview != null) return@LaunchedEffect
        if (!previewLock.canRunPlaceholderLook(expectedPhotoId, expectedGeneration)) return@LaunchedEffect
        val look = PlaceholderLook.render(
            ctx.applicationContext,
            e,
            src,
            state,
            dispatchers.default,
            rawSource = sourceKind == SourceKind.RAW,
        ) ?: return@LaunchedEffect
        // Dropped if this effect was restarted meanwhile, the photo switched, or the real render won.
        val cancelled = !isActive
        val published = !cancelled &&
            preview == null &&
            previewLock.canRunPlaceholderLook(expectedPhotoId, expectedGeneration)
        if (published) {
            openPlaceholder = look.bitmap
        } else if (!look.bitmap.isRecycled) {
            look.bitmap.recycle()
        }
        PlaceholderLook.report(look, published = published, cancelled = cancelled)
    }
    // Resolve the active browse filmstrip: prefer PhotoBrowse.frames when it contains the
    // current photo, otherwise automatically fall back to CaptureFilmRoll's ready records so
    // sideways HorizontalPager navigation always works across the darkroom film roll.
    val currentUriString = sourceUri?.toString()
    val rollRecords by CaptureFilmRoll.records.collectAsStateWithLifecycle()
    val activeBrowseFrames = remember(currentUriString, rollRecords) {
        val explicit = PhotoBrowse.frames
        if (currentUriString != null && explicit.any { it.uri == currentUriString }) {
            explicit
        } else {
            val rollFrames = rollRecords
                .filter { it.status == DevelopStatus.READY }
                .map { BrowseFrame(it.sourceUri, it.isRaw) }
            if (currentUriString != null && rollFrames.any { it.uri == currentUriString }) {
                PhotoBrowse.frames = rollFrames
                rollFrames
            } else {
                explicit
            }
        }
    }
    val currentBrowseIndex = remember(currentUriString, activeBrowseFrames) {
        if (currentUriString == null) -1
        else activeBrowseFrames.indexOfFirst { it.uri == currentUriString }
    }
    val nextFrame = remember(currentBrowseIndex, activeBrowseFrames) {
        if (currentBrowseIndex >= 0) activeBrowseFrames.getOrNull(currentBrowseIndex + 1) else null
    }
    val previousFrame = remember(currentBrowseIndex, activeBrowseFrames) {
        if (currentBrowseIndex > 0) activeBrowseFrames.getOrNull(currentBrowseIndex - 1) else null
    }
    val dispatchFrameSelect: (BrowseFrame) -> Unit = { target ->
        if (onSelectFrame != null) {
            onSelectFrame(target)
        } else {
            incomingImageIntent.value = Intent(Intent.ACTION_VIEW, Uri.parse(target.uri))
        }
    }
    val photoSwipe = if (nextFrame == null && previousFrame == null) {
        null
    } else {
        PhotoSwipeNeighbours(
            sourceKey = currentUriString,
            next = null,
            previous = null,
            hasNext = nextFrame != null,
            hasPrevious = previousFrame != null,
            onCommit = { step ->
                val target = if (step > 0) nextFrame else previousFrame
                if (target != null) {
                    dispatchFrameSelect(target)
                }
            },
        )
    }
    // The folder strip (FolderStrip): the same browse roll, each frame drawn in this
    // photo's current look, opened from the frame counter on the canvas.
    val stripFrames = activeBrowseFrames
    val stripIndex = currentBrowseIndex
    val stripLooks = remember(engine) {
        engine?.let { FolderStripLooks(ctx.applicationContext, it, state, dispatchers.default) }
    }
    val folderStrip = if (stripIndex < 0 || stripFrames.size < 2) {
        null
    } else {
        FolderStripModel(
            frames = stripFrames,
            currentIndex = stripIndex,
            looks = stripLooks,
            lookKey = previewTick,
            paused = previewBusy || interacting.value,
            io = dispatchers.io,
            onOpen = { index ->
                stripFrames.getOrNull(index)?.let { target ->
                    dispatchFrameSelect(target)
                }
            },
        )
    }
    // Keep the stand-in under the fading-in render briefly, then drop it.
    LaunchedEffect(preview != null) {
        if (preview != null && openPlaceholder != null) {
            delay(OPEN_PLACEHOLDER_HOLD_MS)
            if (preview != null) {
                openPlaceholder = null
                placeholderSource = null
            }
        }
    }
    return EditorPhotoBrowse(
        openPlaceholder = openPlaceholder,
        photoSwipe = photoSwipe,
        folderStrip = folderStrip,
        browseFrames = activeBrowseFrames,
        currentBrowseIndex = currentBrowseIndex,
    )
}
