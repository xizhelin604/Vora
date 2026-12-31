/*
 * Spektrafilm for Android — the editor's photo canvas: preview, compare, zoom and the
 * canvas overlays. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Split out of EditorScreen.kt (#273).
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.lightbox.LightboxThumbCache
import com.spectrafilm.engine.LinearImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import java.io.File

/**
 * Set to true by [com.spectrafilm.app.editor.GrainDarkroomEditorBody] in landscape when the
 * "N / M" frame counter is merged into the top bar so [PreviewRegion] hides its floating canvas badge.
 */
internal val LocalHideCanvasFrameCounter = compositionLocalOf { false }

/**
 * The pinned preview region on the near-black canvas.
 *
 * Nothing sits on the photo but its status: the round histogram / clipping / loupe /
 * compare / crop / rotate buttons that used to float over its bottom edge moved to the app
 * bar (Crop) and its More menu (the view toggles), and rotate lives inside Crop. The canvas
 * pattern is full-bleed content (m3-design-language, ux-flows §3, Map / canvas).
 */
@Composable
internal fun PreviewRegion(
    /** One-shot zoom commands from the app bar / keyboard (EditorViewerViewModel). */
    zoomRequests: kotlinx.coroutines.flow.Flow<ViewerZoom>,
    preview: Bitmap?,
    placeholder: Bitmap?,
    before: Bitmap?,
    busy: Boolean,
    decoding: Boolean,
    exporting: Boolean,
    lastRenderMs: Long?,
    renderErr: String?,
    compareMode: Boolean,
    showHistogram: Boolean,
    showClipping: Boolean,
    gpuEnabled: Boolean,
    gpuProxy: LinearImage?,
    gpuLut: CubeLut?,
    gpuGain: Float,
    onPointPicked: (Float, Float) -> Unit,
    onOpenMagnifier: () -> Unit,
    renderKey: Int,
    roiOverlay: RoiOverlay?,
    onRoiSettled: (RoiRect) -> Unit,
    onRoiCleared: () -> Unit,
    controlsBottomInset: Dp = 0.dp,
    /**
     * Optional safe-area insets for the photo's default resting fit position while keeping the
     * canvas full-bleed underneath floating Liquid Glass top/bottom bars so zooming & panning
     * reveals real-time refraction behind them.
     */
    fitTopInset: Dp = 0.dp,
    fitBottomInset: Dp = 0.dp,
    /** The top bar's Compare is held: show the original frame until it is released. */
    peekOriginal: Boolean = false,
    /** Library neighbours a sideways swipe on the photo opens; null when there are none. */
    swipe: PhotoSwipeNeighbours? = null,
    /**
     * Set while a sideways drag on the photo adjusts the last control (Edit open, a control
     * touched); it then takes the sideways drag from [swipe].
     */
    scrub: PhotoScrub? = null,
    /** The folder strip, shown from the frame counter; null when there is no folder. */
    strip: FolderStripModel? = null,
    /** Ordered film-roll / folder frames powering HorizontalPager swipe switching. */
    browseFrames: List<BrowseFrame> = emptyList(),
    /** Index of the currently active photo inside [browseFrames], or -1 when standalone. */
    currentBrowseIndex: Int = -1,
    /** Stable identity key of the currently edited photo (resets zoom to 1.0x on switch). */
    currentSourceKey: String? = swipe?.sourceKey,
    /** Invoked when HorizontalPager settles onto a different page in [browseFrames]. */
    onSelectBrowseIndex: ((Int) -> Unit)? = null,
    /** Optional externally driven folder-strip open state (used when counter lives in top bar). */
    externalStripOpen: Boolean? = null,
) {
    val ctx = LocalContext.current
    val previewDesc = when {
        preview == null -> stringResource(R.string.editor_preview_desc_empty)
        compareMode -> stringResource(R.string.editor_preview_desc_compare)
        else -> stringResource(R.string.editor_preview_desc_film)
    }
    val previewActions = if (preview != null && !compareMode) {
        listOf(
            CustomAccessibilityAction(stringResource(R.string.editor_preview_action_magnifier)) {
                onOpenMagnifier()
                true
            },
            CustomAccessibilityAction(stringResource(R.string.editor_toggle_chrome)) {
                onPointPicked(0.5f, 0.5f)
                true
            },
        )
    } else {
        emptyList()
    }

    // Gesture priority coordination with HorizontalPager:
    //   1. Multi-touch pinch (multiTouchActive) -> userScrollEnabled = false immediately
    //   2. Zoomed state (scale > 1.01f -> zoomed) -> userScrollEnabled = false (single-finger pan)
    //   3. Press-and-hold original peek (peekingOriginal) -> userScrollEnabled = false
    //   4. 1.0x single-finger horizontal drag -> HorizontalPager scrolls smoothly to next/prev photo
    var zoomed by remember { mutableStateOf(false) }
    var multiTouchActive by remember { mutableStateOf(false) }
    var peekingOriginal by remember { mutableStateOf(false) }
    var stripOpen by rememberSaveable { mutableStateOf(false) }
    val hideCanvasFrameCounter = LocalHideCanvasFrameCounter.current
    val effectiveStripOpen = if (hideCanvasFrameCounter && externalStripOpen != null) {
        externalStripOpen
    } else {
        stripOpen
    }
    val stripShown = strip != null && effectiveStripOpen && !zoomed && !compareMode
    var stripTopPx by remember { mutableFloatStateOf(Float.POSITIVE_INFINITY) }
    val latestStripShown by rememberUpdatedState(stripShown)
    val latestScrubEnabled by rememberUpdatedState(
        !zoomed && !multiTouchActive && !peekingOriginal && !compareMode && !peekOriginal,
    )
    val haptics = LocalHapticFeedback.current

    // Reset zoom/gesture guards whenever the active photo changes.
    LaunchedEffect(currentSourceKey) {
        zoomed = false
        multiTouchActive = false
        peekingOriginal = false
    }

    val usePager = browseFrames.size >= 2 &&
        currentBrowseIndex in browseFrames.indices &&
        onSelectBrowseIndex != null &&
        !compareMode &&
        !peekOriginal
    val pagerUserScrollEnabled = shouldAllowHorizontalPagerScroll(
        scale = if (zoomed) 2f else 1f,
        multiTouchActive = multiTouchActive,
        peekingOriginal = peekingOriginal,
    ) && !compareMode && !peekOriginal && scrub == null && !stripShown

    Box(
        Modifier
            .fillMaxSize()
            .background(if (fitTopInset > 0.dp || fitBottomInset > 0.dp) SpektraBrand.canvasNearBlack else MaterialTheme.colorScheme.surface)
            .semantics {
                contentDescription = previewDesc
                customActions = previewActions
            }
            .photoScrubGesture(
                scrub,
                enabled = { latestScrubEnabled },
                ignoreDownAt = { latestStripShown && it.y >= stripTopPx },
            ),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = preview
        var gpuBroken by remember { mutableStateOf(false) }
        var gpuZoomHandoff by remember { mutableStateOf(false) }
        var gpuZoomInitial by remember { mutableFloatStateOf(1f) }
        val clipMask = rememberClipMask(bmp, showClipping && !compareMode)
        val gpuActive = !usePager && gpuEnabled && gpuProxy != null && gpuLut != null &&
            !compareMode && !(peekOriginal && before != null) && !showClipping && !gpuBroken && !gpuZoomHandoff
        LaunchedEffect(gpuActive) { if (gpuActive) zoomed = false }

        // Zero-black-flash layer handoff state:
        //   1. Keep the 100%-opaque static underlay (saved render or openPlaceholder) pinned
        //      underneath until the active ZoomableImage completes its first draw pass (so
        //      switching from saved render -> freshly settled preview never exposes canvas black).
        //   2. Keep an opaque static cover above GpuPreviewSurface (SurfaceView punch-hole)
        //      until LutRenderer finishes uploading textures and drawing its first GL frame.
        var previewSurfaceReady by remember(currentSourceKey, bmp != null) { mutableStateOf(false) }
        var gpuFirstFrameRendered by remember(currentSourceKey, gpuActive) { mutableStateOf(false) }
        val effectivePreviewDrawn = previewSurfaceReady || (bmp != null && compareMode && before != null && !peekOriginal)

        val activeFrame = browseFrames.getOrNull(currentBrowseIndex)
            ?: currentSourceKey?.let { BrowseFrame(it, raw = true) }
        val activePhotoContent: @Composable (showSavedFallback: Boolean) -> Unit = { showSavedFallback ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(bottom = controlsBottomInset),
                contentAlignment = Alignment.Center,
            ) {
                val keepSavedFallback = shouldKeepSavedUnderlay(
                    isCurrentPage = true,
                    hasPreview = bmp != null,
                    previewFirstFrameDrawn = effectivePreviewDrawn,
                    hasPlaceholder = placeholder != null,
                    gpuActive = gpuActive,
                    gpuFirstFrameRendered = gpuFirstFrameRendered,
                )
                if (showSavedFallback && keepSavedFallback && activeFrame != null) {
                    PagerNeighbourFramePage(
                        frame = activeFrame,
                        fitTopInset = fitTopInset,
                        fitBottomInset = fitBottomInset,
                        controlsBottomInset = 0.dp,
                    )
                }
                if (placeholder != null && !gpuActive && !effectivePreviewDrawn) {
                    Image(
                        bitmap = placeholder.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = fitTopInset, bottom = fitBottomInset),
                    )
                }
                when {
                    gpuActive -> {
                        GpuPreviewSurface(
                            proxy = gpuProxy,
                            lut = gpuLut,
                            exposureGain = gpuGain,
                            modifier = Modifier.fillMaxSize(),
                            onPointPicked = onPointPicked,
                            onZoomStart = { gpuZoomHandoff = true; gpuZoomInitial = 1f },
                            onZoomIn = { gpuZoomHandoff = true; gpuZoomInitial = 2f },
                            zoomRequests = zoomRequests,
                            onUnavailable = {
                                gpuBroken = true
                                Diag.w("gpu surface unavailable (GL program build failed) -> CPU preview")
                            },
                            onFirstFrameRendered = { gpuFirstFrameRendered = true },
                        )
                        if (shouldKeepGpuCover(gpuActive = true, gpuFirstFrameRendered = gpuFirstFrameRendered)) {
                            val coverImage = bmp?.let { rememberLeasedImage(it) }
                                ?: placeholder?.takeIf { !it.isRecycled }?.asImageBitmap()
                            if (coverImage != null) {
                                Image(
                                    bitmap = coverImage,
                                    contentDescription = null,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(top = fitTopInset, bottom = fitBottomInset),
                                )
                            } else if (activeFrame != null) {
                                PagerNeighbourFramePage(
                                    frame = activeFrame,
                                    fitTopInset = fitTopInset,
                                    fitBottomInset = fitBottomInset,
                                    controlsBottomInset = 0.dp,
                                )
                            }
                        }
                    }
                    bmp != null && compareMode && before != null && !peekOriginal ->
                        CompareSlider(before = before, after = bmp)
                    bmp != null -> ZoomableImage(
                        bitmap = bmp,
                        overlay = clipMask,
                        modifier = Modifier.fillMaxSize(),
                        initialScale = gpuZoomInitial,
                        zoomRequests = zoomRequests,
                        onPointPicked = onPointPicked,
                        peek = before,
                        forcePeek = peekOriginal,
                        renderKey = renderKey,
                        onRoiSettled = onRoiSettled,
                        onRoiCleared = { onRoiCleared(); gpuZoomHandoff = false },
                        roiOverlay = roiOverlay,
                        fitTopInset = fitTopInset,
                        fitBottomInset = fitBottomInset,
                        onZoomedChange = { zoomed = it },
                        onMultiTouchChange = { multiTouchActive = it },
                        onPeekingChange = { peekingOriginal = it },
                        resetKey = currentSourceKey,
                        onBitmapDrawn = { drawn ->
                            if (drawn === bmp) {
                                previewSurfaceReady = true
                            }
                        },
                    )
                    placeholder != null || activeFrame != null -> Unit
                    else -> Text(
                        stringResource(R.string.editor_preview_none),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (usePager) {
            val pagerState = rememberPagerState(
                initialPage = currentBrowseIndex.coerceIn(0, (browseFrames.size - 1).coerceAtLeast(0)),
                pageCount = { browseFrames.size },
            )
            val latestBrowseIndex by rememberUpdatedState(currentBrowseIndex)
            val latestOnSelect by rememberUpdatedState(onSelectBrowseIndex)
            val latestMultiTouch by rememberUpdatedState(multiTouchActive)
            var pendingSelectedPage by remember { mutableStateOf<Int?>(null) }

            LaunchedEffect(currentBrowseIndex) {
                if (pendingSelectedPage == currentBrowseIndex) {
                    pendingSelectedPage = null
                }
            }
            LaunchedEffect(pendingSelectedPage) {
                if (pendingSelectedPage != null) {
                    kotlinx.coroutines.delay(2_000L)
                    pendingSelectedPage = null
                }
            }

            // Keep pager synced when external navigation (e.g. FolderStrip) changes the active photo.
            LaunchedEffect(currentBrowseIndex, browseFrames.size) {
                if (pendingSelectedPage == null &&
                    currentBrowseIndex in browseFrames.indices &&
                    pagerState.currentPage != currentBrowseIndex &&
                    !pagerState.isScrollInProgress
                ) {
                    pagerState.scrollToPage(currentBrowseIndex)
                }
            }
            // Commit the newly settled photo after a smooth horizontal swipe.
            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.settledPage }
                    .collect { settled ->
                        if (settled in browseFrames.indices &&
                            settled != latestBrowseIndex &&
                            settled != pendingSelectedPage &&
                            !latestMultiTouch
                        ) {
                            pendingSelectedPage = settled
                            GrainHaptics.detentTick(ctx)
                            latestOnSelect.invoke(settled)
                        }
                    }
            }

            HorizontalPager(
                state = pagerState,
                userScrollEnabled = pagerUserScrollEnabled,
                beyondViewportPageCount = 1,
                pageSpacing = 12.dp,
                key = { page -> browseFrames.getOrNull(page)?.uri ?: "page_$page" },
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val frame = browseFrames.getOrNull(page)
                val isCurrentPage = page == currentBrowseIndex
                Box(Modifier.fillMaxSize()) {
                    // Keep PagerNeighbourFramePage at the exact same Compose call site before and
                    // after settling onto this page so its already-decoded saved render stays
                    // pinned on screen at alpha=1f with zero reload/blank gap until the newly
                    // settled ZoomableImage (or GPU preview) finishes drawing its first frame.
                    val keepSavedUnderlay = shouldKeepSavedUnderlay(
                        isCurrentPage = isCurrentPage,
                        hasPreview = bmp != null,
                        previewFirstFrameDrawn = effectivePreviewDrawn,
                        hasPlaceholder = placeholder != null,
                        gpuActive = gpuActive,
                        gpuFirstFrameRendered = gpuFirstFrameRendered,
                    )
                    if (frame != null && keepSavedUnderlay) {
                        PagerNeighbourFramePage(
                            frame = frame,
                            fitTopInset = fitTopInset,
                            fitBottomInset = fitBottomInset,
                            controlsBottomInset = controlsBottomInset,
                        )
                    }
                    if (isCurrentPage) {
                        activePhotoContent(false)
                    }
                }
            }
        } else {
            activePhotoContent(true)
        }

        // Compact translucent histogram overlaid at the TOP EDGE of the preview.
        if (showHistogram && bmp != null) {
            PreviewHistogramOverlay(
                bitmap = bmp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = fitTopInset + 4.dp),
            )
        }

        // Status pill — top-start of the preview, over the canvas.
        StatusPill(
            exporting = exporting,
            rendering = busy,
            decoding = decoding,
            lastRenderMs = lastRenderMs,
            renderErr = renderErr,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 12.dp, top = fitTopInset + 6.dp),
        )

        // The frame counter ("7 / 24") and, when opened from it, the folder strip.
        // Hidden on the canvas when merged into the top bar in landscape so it never floats orphaned.
        if (!hideCanvasFrameCounter && strip != null && strip.currentIndex >= 0) {
            FolderStripToggle(
                position = strip.currentIndex + 1,
                count = strip.frames.size,
                open = stripOpen,
                onToggle = { stripOpen = !stripOpen },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 12.dp, top = fitTopInset + 6.dp),
            )
        }
        if (stripShown) {
            FolderStrip(
                model = FolderStripModel(
                    frames = strip.frames,
                    currentIndex = strip.currentIndex,
                    looks = strip.looks,
                    lookKey = strip.lookKey,
                    paused = strip.paused,
                    io = strip.io,
                    onOpen = { index ->
                        if (index != strip.currentIndex) {
                            haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            strip.onOpen(index)
                        }
                    },
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = maxOf(controlsBottomInset, fitBottomInset) + 8.dp)
                    .onGloballyPositioned { stripTopPx = it.positionInParent().y },
            )
        }
    }
}

/**
 * Lightweight preview page for adjacent negatives inside [HorizontalPager]. Reads the
 * photo's already-developed render or Lightbox thumbnail off-main so swiping reveals each
 * neighbour's authentic look immediately with zero blank flash and zero shared-bitmap recycle.
 */
@Composable
private fun PagerNeighbourFramePage(
    frame: BrowseFrame,
    fitTopInset: Dp,
    fitBottomInset: Dp,
    controlsBottomInset: Dp,
) {
    val ctx = LocalContext.current
    val rollRecord = remember(frame.uri) { CaptureFilmRoll.findBySourceUri(ctx, frame.uri) }
    val cacheKey = remember(rollRecord?.thumbFilePath, rollRecord?.renderConfigHash, rollRecord?.revision) {
        val path = rollRecord?.thumbFilePath
        if (path != null) {
            LightboxThumbCache.cacheKey(path, rollRecord.renderConfigHash, rollRecord.revision)
        } else null
    }
    var ownedBitmap by remember(frame.uri) { mutableStateOf<Bitmap?>(null) }
    val cachedThumb = remember(cacheKey) { cacheKey?.let { LightboxThumbCache.get(it) } }

    DisposableEffect(ownedBitmap) {
        val bmp = ownedBitmap
        onDispose { if (bmp != null && !bmp.isRecycled) bmp.recycle() }
    }

    LaunchedEffect(frame.uri, rollRecord?.renderedFilePath, rollRecord?.thumbFilePath) {
        val decoded = withContext(Dispatchers.IO) {
            val filePath = rollRecord?.renderedFilePath?.takeIf { File(it).isFile }
                ?: rollRecord?.thumbFilePath?.takeIf { File(it).isFile }
            if (filePath != null) {
                StorageManager.touchForLru(File(filePath))
                decodeFileBounded(filePath, maxEdge = 1280)
            } else {
                runCatching { LibraryThumbnails.load(ctx.applicationContext, frame.uri, frame.raw) }
                    .getOrNull()
                    ?.let { src ->
                        if (!src.isRecycled) src.copy(Bitmap.Config.ARGB_8888, false) else null
                    }
            }
        }
        if (decoded != null) {
            ownedBitmap = decoded
        }
    }

    val displayBmp = ownedBitmap?.takeIf { !it.isRecycled } ?: cachedThumb?.takeIf { !it.isRecycled }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = controlsBottomInset),
        contentAlignment = Alignment.Center,
    ) {
        if (displayBmp != null) {
            Image(
                bitmap = displayBmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = fitTopInset, bottom = fitBottomInset),
            )
        }
    }
}

internal fun decodeFileBounded(path: String, maxEdge: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
    val opts = BitmapFactory.Options().apply {
        inSampleSize = platformSampleSize(longest, maxEdge)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    BitmapFactory.decodeFile(path, opts)
}.getOrNull()

/**
 * Pure gate deciding whether the 100%-opaque saved-render underlay ([PagerNeighbourFramePage])
 * must stay pinned underneath the active darkroom canvas to guarantee zero black-background bleed.
 *
 * - Off-current pager pages always keep their saved render visible for smooth sideways swiping.
 * - On the active page:
 *   - While GPU preview is active, keep the static underlay until the GL surface reports its first
 *     uploaded & drawn frame (when no other placeholder covers it).
 *   - While CPU preview is active, keep the saved underlay until [hasPreview] is true AND
 *     [previewFirstFrameDrawn] confirms the replacement frame has actually completed its first draw.
 */
internal fun shouldKeepSavedUnderlay(
    isCurrentPage: Boolean,
    hasPreview: Boolean,
    previewFirstFrameDrawn: Boolean,
    hasPlaceholder: Boolean,
    gpuActive: Boolean,
    gpuFirstFrameRendered: Boolean,
): Boolean {
    if (!isCurrentPage) return true
    if (gpuActive) return !gpuFirstFrameRendered && !hasPlaceholder
    if (hasPlaceholder) return false
    return !hasPreview || !previewFirstFrameDrawn
}

/**
 * Pure gate deciding whether an opaque static cover must sit above [GpuPreviewSurface]
 * (a SurfaceView punch-hole) until [LutRenderer] completes its first textured draw pass.
 */
internal fun shouldKeepGpuCover(
    gpuActive: Boolean,
    gpuFirstFrameRendered: Boolean,
): Boolean = gpuActive && !gpuFirstFrameRendered
