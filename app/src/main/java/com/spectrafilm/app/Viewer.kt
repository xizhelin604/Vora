/*
 * Spektrafilm for Android — editor-grade preview viewer. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * A set of self-contained composables that turn the flat preview Image into an
 * editor-grade viewer:
 *   - ZoomableImage: pinch-zoom + pan + double-tap fit/2x, clamped to bounds.
 *   - CompareSlider: a draggable split handle revealing the input (before) vs the
 *     rendered output (after) in the same frame.
 *   - PreviewHistogramOverlay: compact RGB + luma histogram overlaid on the live
 *     preview, computed off the main thread and drawn with a Compose Canvas.
 *   - MagnifierOverlay: a full-screen 1:1 view of a real full-resolution crop that
 *     the caller renders through the engine, so dye-cloud grain truly resolves.
 *
 * No new gradle dependency: everything is built on Compose pointerInput, graphicsLayer
 * and Canvas plus the Material3 widgets already used elsewhere.
 *
 * CompareSlider lives in CompareSlider.kt, the histogram in Histogram.kt and the preview
 * Bitmap read leases in PreviewLeases.kt (#273).
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.spectrafilm.engine.LinearImage
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlin.math.min
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.platform.LocalDensity

/** Zoom limits for [ZoomableImage]. */
private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 8f
internal const val ZOOMED_THRESHOLD = 1.01f
internal const val DOUBLE_TAP_ZOOM = 2.5f
private const val DOUBLE_TAP_ANIM_MS = 240
private const val MIN_PINCH_SPAN_PX = 12f
private const val MAX_PINCH_FRAME_RATIO = 2.0f
private const val MIN_PINCH_FRAME_RATIO = 0.5f

/**
 * Unified priority-dispatched gesture state inside [ZoomableImage]'s single `awaitEachGesture`
 * loop so pinch zoom, double-tap zoom, press-and-hold original comparison, and 1.0x pager swipe
 * never stack competing `pointerInput` modifiers or prematurely consume multi-touch events.
 */
private enum class CanvasGestureMode {
    IDLE,
    PINCH_ZOOM,
    SINGLE_PAN,
    PEEK_ORIGINAL,
    YIELD_TO_PAGER,
}

/**
 * Pure pager-scroll gate: HorizontalPager may scroll ONLY at fit zoom (`scale <= 1.01f`) when
 * neither multi-touch pinch nor press-and-hold original comparison is active.
 */
internal fun shouldAllowHorizontalPagerScroll(
    scale: Float,
    multiTouchActive: Boolean,
    peekingOriginal: Boolean,
): Boolean = scale <= ZOOMED_THRESHOLD && !multiTouchActive && !peekingOriginal

/**
 * Pure centroid-anchored zoom + pan step for multi-touch gestures. Keeps the image point
 * under [centroid] pinned in place as scale changes, applies [panDelta], and clamps via
 * [clamp]. Returns `(MIN_ZOOM, Offset.Zero)` cleanly when zooming back down to fit.
 */
internal fun applyCentroidZoomTransform(
    scale: Float,
    offset: Offset,
    centroid: Offset,
    fitCenter: Offset,
    zoomFactor: Float,
    panDelta: Offset,
    clamp: (Offset, Float) -> Offset,
): Pair<Float, Offset> {
    if (!scale.isFinite() || scale <= 0f || !zoomFactor.isFinite() || zoomFactor <= 0f) {
        return MIN_ZOOM to Offset.Zero
    }
    val safeZoom = zoomFactor.coerceIn(MIN_PINCH_FRAME_RATIO, MAX_PINCH_FRAME_RATIO)
    val newScale = (scale * safeZoom).coerceIn(MIN_ZOOM, MAX_ZOOM)
    if (newScale <= MIN_ZOOM) return MIN_ZOOM to Offset.Zero
    val centroidRel = centroid - fitCenter
    val rawOffset = (offset - centroidRel) * (newScale / scale) + centroidRel + panDelta
    return newScale to clamp(rawOffset, newScale)
}

/**
 * Pure target `(scale, offset)` for double-tap zoom toggle (`1.0x` <-> `2.5x`), anchoring the
 * tapped point under the finger and clamping pan offset to content bounds.
 */
internal fun doubleTapZoomTransform(
    currentScale: Float,
    tapPosition: Offset,
    fitCenter: Offset,
    clamp: (Offset, Float) -> Offset,
): Pair<Float, Offset> {
    if (currentScale > ZOOMED_THRESHOLD) {
        return MIN_ZOOM to Offset.Zero
    }
    val targetScale = DOUBLE_TAP_ZOOM.coerceIn(MIN_ZOOM, MAX_ZOOM)
    val rawOffset = (fitCenter - tapPosition) * (targetScale - 1f)
    return targetScale to clamp(rawOffset, targetScale)
}

/** Zoom factor per mouse-wheel notch (scrollDelta.y of 1). */
private const val WHEEL_ZOOM_STEP = 1.25f

/** A keyboard zoom request (Ctrl+= / Ctrl+- / Ctrl+0) for whichever preview is on screen. */
enum class ViewerZoom { IN, OUT, FIT }

/**
 * New (scale, offset) for a keyboard zoom: one wheel notch about the view centre, so the
 * keys behave exactly like the wheel with the cursor in the middle; FIT returns to 1x.
 */
internal fun keyboardZoomTransform(scale: Float, offset: Offset, zoom: ViewerZoom): Pair<Float, Offset> =
    when (zoom) {
        ViewerZoom.FIT -> MIN_ZOOM to Offset.Zero
        ViewerZoom.IN -> wheelZoomTransform(scale, offset, Offset.Zero, Offset(0f, -1f), 0f)
        ViewerZoom.OUT -> wheelZoomTransform(scale, offset, Offset.Zero, Offset(0f, 1f), 0f)
    }

/**
 * Mouse wheel / trackpad scroll over the preview (DeX, ChromeOS, desktop windows, tablets with
 * a mouse). Delivers each scroll event's delta and pointer position, then consumes it so a
 * scrollable parent does not also move. Plain pointer-event plumbing: touch is untouched.
 */
private fun Modifier.onPointerScroll(onScroll: (delta: Offset, position: Offset) -> Unit): Modifier =
    pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Scroll) continue
                val change = event.changes.firstOrNull() ?: continue
                onScroll(change.scrollDelta, change.position)
                event.changes.forEach { it.consume() }
            }
        }
    }

/**
 * New (scale, offset) for one scroll event, before pan clamping. Vertical wheel zooms about
 * [pointerFromCentre] (the pointer relative to the view centre, so the pixel under the cursor
 * stays put, same anchoring as the pinch centroid); wheel up (negative y) zooms in. Horizontal
 * scroll (trackpad, tilt wheel) pans while zoomed. Pure so it is unit-tested.
 */
internal fun wheelZoomTransform(
    scale: Float,
    offset: Offset,
    pointerFromCentre: Offset,
    scrollDelta: Offset,
    panPxPerUnit: Float,
): Pair<Float, Offset> {
    val newScale = (scale * WHEEL_ZOOM_STEP.pow(-scrollDelta.y)).coerceIn(MIN_ZOOM, MAX_ZOOM)
    val zoomed = (offset - pointerFromCentre) * (newScale / scale) + pointerFromCentre
    val pan = if (newScale > MIN_ZOOM) Offset(-scrollDelta.x * panPxPerUnit, 0f) else Offset.Zero
    return newScale to (if (newScale <= MIN_ZOOM) Offset.Zero else zoomed + pan)
}

/**
 * GPU LUT preview surface for the FIT view. Shows the current look INSTANTLY — the engine's
 * baked 3D LUT sampled on-GPU (see [GpuLutPreview]) — with no per-edit CPU re-render, the way
 * Lightroom's loupe stays live. It is fit-only by design: a pinch or double-tap calls
 * [onZoomStart] so the caller hands off to the CPU [ZoomableImage], which renders the zoomed
 * region with grain/halation (a pointwise LUT can't carry those — but at the downscaled fit
 * preview they're averaged to near-invisibility anyway, so nothing meaningful is lost at fit).
 * A single tap reports normalized image coords for the magnifier. If the GL program can't build
 * on this device, [onUnavailable] fires once so the caller falls back to the CPU bitmap.
 */
@Composable
fun GpuPreviewSurface(
    proxy: LinearImage,
    lut: CubeLut,
    modifier: Modifier = Modifier,
    exposureGain: Float = 1f,
    onPointPicked: ((Float, Float) -> Unit)? = null,
    onZoomStart: () -> Unit = {},
    onZoomIn: () -> Unit = onZoomStart,
    onUnavailable: () -> Unit = {},
    onFirstFrameRendered: () -> Unit = {},
    // Keyboard zoom. This surface is fit-only, so zoom-in hands off like a double-tap and
    // zoom-out / fit have nothing to do.
    zoomRequests: Flow<ViewerZoom>? = null,
) {
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val aspect = proxy.width.toFloat() / proxy.height.toFloat()
    val latestOnZoomIn by rememberUpdatedState(onZoomIn)
    LaunchedEffect(zoomRequests) {
        zoomRequests?.collect { if (it == ViewerZoom.IN) latestOnZoomIn() }
    }
    val previewDesc = stringResource(R.string.tool_viewer_preview_desc)
    val zoomInLabel = stringResource(R.string.tool_viewer_zoom_in)
    Box(
        modifier = modifier
            .onSizeChanged { viewSize = it }
            // The GL view has no semantics of its own; describe the preview + its gestures here.
            // No on-screen zoom button (pinch and double-tap zoom): a screen reader zooms in
            // through this action instead.
            .semantics {
                contentDescription = previewDesc
                customActions = listOf(CustomAccessibilityAction(zoomInLabel) { latestOnZoomIn(); true })
            }
            .pointerInput(Unit) {
                // This surface is fit-only; any pinch hands off to the CPU zoom path.
                detectTransformGestures { _, _, zoom, _ ->
                    if (kotlin.math.abs(zoom - 1f) > 0.001f) onZoomStart()
                }
            }
            .onPointerScroll { delta, _ -> if (delta.y < 0f) onZoomIn() }
            .pointerInput(onPointPicked) {
                detectTapGestures(
                    onDoubleTap = { onZoomStart() },
                    onTap = { tap ->
                        val cb = onPointPicked ?: return@detectTapGestures
                        val n = fitViewToImageNormalized(tap, viewSize, aspect)
                            ?: return@detectTapGestures
                        cb(n.first, n.second)
                    },
                )
            },
    ) {
        GpuLutPreview(
            proxy = proxy, lut = lut,
            exposureGain = exposureGain,
            modifier = Modifier.fillMaxSize(),
            onUnavailable = onUnavailable,
            onFirstFrameRendered = onFirstFrameRendered,
        )
    }
}

/** Map a tap to normalized image coords for a ContentScale.Fit (letterboxed) image at fit zoom. */
private fun fitViewToImageNormalized(tap: Offset, view: IntSize, aspect: Float): Pair<Float, Float>? {
    if (view.width == 0 || view.height == 0) return null
    val viewA = view.width.toFloat() / view.height
    val dispW: Float
    val dispH: Float
    if (viewA > aspect) { dispH = view.height.toFloat(); dispW = dispH * aspect }
    else { dispW = view.width.toFloat(); dispH = dispW / aspect }
    val x0 = (view.width - dispW) / 2f
    val y0 = (view.height - dispH) / 2f
    val nx = (tap.x - x0) / dispW
    val ny = (tap.y - y0) / dispH
    return if (nx in 0f..1f && ny in 0f..1f) nx to ny else null
}

/**
 * A pinch-zoom + pan image that fits its bitmap to the available width (ContentScale.Fit)
 * at zoom 1. Pinch to zoom up to [MAX_ZOOM]x; drag to pan while zoomed; double-tap toggles
 * between fit (1x) and 2x centred on the tap. Pan is clamped so the image cannot be dragged
 * past its own edges. [onPointPicked] reports the tapped location in normalized image
 * coordinates (0..1, 0..1) for the magnifier; it is invoked on a single tap when not zoomed
 * past fit, otherwise a single tap is ignored (the gesture is treated as a pan inspect).
 */
@OptIn(FlowPreview::class)
@Composable
fun ZoomableImage(
    bitmap: Bitmap,
    modifier: Modifier = Modifier,
    onPointPicked: ((Float, Float) -> Unit)? = null,
    // The UNEDITED render of the same frame. Press and hold the photo to see it, release to
    // come back — Lightroom's before/after, with no button. Null disables the gesture.
    //
    // It is swapped only into the drawn Image, never into [bitmap]: bitmap is what the 1:1
    // double-tap and the ROI settle do their arithmetic on, and re-keying those on a
    // momentary peek would fire a full native ROI render of the BEFORE frame every time a
    // finger rested on the photo. Sharing the Image's graphicsLayer also means the peek
    // inherits the live zoom and pan for free.
    peek: Bitmap? = null,
    // Show [peek] while true, as if the photo were held: the top bar's Compare button,
    // touched and held, peeks at the original from there.
    forcePeek: Boolean = false,
    // Lightroom-style zoom: when zoomed past fit, [onRoiSettled] fires (debounced) with the
    // visible region so the caller can render that crop at native resolution and pass it back
    // as [roiOverlay]; [onRoiCleared] fires when zoom returns to fit. [renderKey] (e.g. the
    // preview tick) re-fires the settle so an edit while zoomed re-renders the sharp region.
    renderKey: Int = 0,
    onRoiSettled: ((RoiRect) -> Unit)? = null,
    onRoiCleared: (() -> Unit)? = null,
    roiOverlay: RoiOverlay? = null,
    // Height of whatever overlays the bottom of this view (the floating adjustment panel):
    // the zoom readout centres in the part that is still visible (#181, 200% font).
    controlsBottomInset: Dp = 0.dp,
    // Optional safe-area insets for the default (fit) resting position of the photo while
    // keeping the ZoomableImage Box full-bleed so panning/zooming lets pixels glide behind
    // floating Liquid Glass bars/dials for real-time refraction.
    fitTopInset: Dp = 0.dp,
    fitBottomInset: Dp = 0.dp,
    // Scale to start at on first composition — used when the GPU fit surface hands off via its
    // "+" button so zoom-in lands already zoomed instead of at fit. Default 1f (fit) everywhere else.
    initialScale: Float = 1f,
    // A same-size mask drawn over the photo through the SAME transform (the clipping
    // warnings). Hidden while peeking at the unedited frame, which it does not describe.
    overlay: Bitmap? = null,
    // Keyboard zoom (Ctrl+= / Ctrl+- / Ctrl+0), about the view centre.
    zoomRequests: Flow<ViewerZoom>? = null,
    // Told when the view leaves fit (true) or comes back to it (false): a sideways swipe to
    // the next photo only applies at fit, where one finger has nothing to pan.
    onZoomedChange: ((Boolean) -> Unit)? = null,
    // Told immediately while 2+ fingers are on the canvas so outer HorizontalPager
    // stays disabled throughout multi-touch pinch even while scale is still crossing 1.01x.
    onMultiTouchChange: ((Boolean) -> Unit)? = null,
    // Told immediately when press-and-hold original peek starts/ends so HorizontalPager
    // never steals a slight finger jitter during Before/After comparison.
    onPeekingChange: ((Boolean) -> Unit)? = null,
    // Identity key of the active photo: changing it resets zoom to 1.0x and clears peek.
    resetKey: Any? = null,
    // Invoked on the main thread after [bitmap] has completed its draw pass, so callers
    // keeping a static underlay underneath can remove it without a 1-frame black gap.
    onBitmapDrawn: ((Bitmap) -> Unit)? = null,
) {
    var scale by remember { mutableFloatStateOf(initialScale) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val zoomScope = rememberCoroutineScope()
    var doubleTapAnimJob by remember { mutableStateOf<Job?>(null) }
    var pendingSingleTapJob by remember { mutableStateOf<Job?>(null) }
    // While zoomed, an edit (renderKey bump) makes the current sharp ROI crop stale: hide it so the
    // live (soft) proxy — which the draft render keeps current — shows through, then reveal the
    // freshly rendered crop when it lands. The zoom-path half of the draft/final render port.
    var overlayStale by remember { mutableStateOf(false) }
    LaunchedEffect(renderKey) { overlayStale = true }
    LaunchedEffect(roiOverlay) { overlayStale = false }

    val ctx = LocalContext.current
    val density = LocalDensity.current
    val fitTopPx = with(density) { fitTopInset.toPx() }
    val fitBottomPx = with(density) { fitBottomInset.toPx() }
    val doubleTapSlopPx = with(density) { 48.dp.toPx() }
    val hasFitInsets = fitTopPx > 0.5f || fitBottomPx > 0.5f
    // True only while a finger is held down past the long-press threshold.
    var peeking by remember { mutableStateOf(false) }
    val image = rememberLeasedImage(bitmap) ?: return
    // Leased exactly like the main preview: the before bitmap is a live render owned by the
    // editor and is retired on the next settle, so drawing it without a lease is a
    // use-after-recycle waiting for a slow finger.
    val peekImage = peek?.let { rememberLeasedImage(it) }
    val peekShown = peeking || forcePeek
    val aspect = bitmap.width.toFloat() / bitmap.height.toFloat()
    // scale/offset are read in the draw phase by graphicsLayer {}. These three reads are
    // genuinely composition-phase (a string, two visibility gates), so derive them: the
    // percentage changes once per integer and the gates once per crossing, instead of on
    // every pointer sample.
    val zoomPercent by remember { derivedStateOf { (scale * 100f).roundToInt() } }
    val zoomedIn by remember { derivedStateOf { scale > ZOOMED_THRESHOLD } }
    val zoomState = stringResource(R.string.tool_viewer_zoom_state, zoomPercent)
    val latestZoomedChange by rememberUpdatedState(onZoomedChange)
    val latestMultiTouchChange by rememberUpdatedState(onMultiTouchChange)
    val latestPeekingChange by rememberUpdatedState(onPeekingChange)
    val latestOnPointPicked by rememberUpdatedState(onPointPicked)
    val latestHasPeek by rememberUpdatedState(peekImage != null)
    val latestForcePeek by rememberUpdatedState(forcePeek)
    val latestFitTopPx by rememberUpdatedState(fitTopPx)
    val latestFitBottomPx by rememberUpdatedState(fitBottomPx)
    val latestAspect by rememberUpdatedState(aspect)
    val latestOnBitmapDrawn by rememberUpdatedState(onBitmapDrawn)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var lastNotifiedDrawnBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { zoomedIn }.collect { latestZoomedChange?.invoke(it) }
    }
    // Switching to another photo automatically resets zoom to 1.0x and clears any active peek.
    LaunchedEffect(resetKey) {
        if (resetKey != null) {
            doubleTapAnimJob?.cancel()
            doubleTapAnimJob = null
            pendingSingleTapJob?.cancel()
            pendingSingleTapJob = null
            scale = MIN_ZOOM
            offset = Offset.Zero
            if (peeking) {
                peeking = false
                latestPeekingChange?.invoke(false)
            }
        }
    }

    // Drive the sharp ROI render off the zoom/pan transform (and re-fire on a param edit via
    // renderKey). Debounced so we render on settle, not every gesture frame; the instantly
    // graphicsLayer-scaled proxy stays visible until the sharp crop lands (progressive, like
    // the two-pass preview). Reverts to the proxy when zoom returns to fit.
    if (onRoiSettled != null) {
        LaunchedEffect(renderKey, aspect, fitTopPx, fitBottomPx) {
            snapshotFlow { Triple(scale, offset, viewSize) }
                // Raised from 280ms: each zoom settle triggers a full RAW proxy decode + an
                // all-core engine render (~1s). A longer settle coalesces a pinch/pan into a
                // single render instead of a herd of overlapping decodes (the main editing
                // battery drain seen in the device logcat).
                .debounce(500L)
                .collectLatest { (s, o, v) ->
                    val roi = viewportRoiNormalized(v, s, o, aspect, fitTopPx, fitBottomPx)
                    if (roi == null) onRoiCleared?.invoke() else onRoiSettled(roi)
                }
        }
    }

    fun clampOffset(raw: Offset, s: Float): Offset =
        clampPanOffset(raw, viewSize, s, aspect, fitTopPx, fitBottomPx)

    val zoomInLabel = stringResource(R.string.tool_viewer_zoom_in)
    val zoomOutLabel = stringResource(R.string.tool_viewer_zoom_out)
    val zoomFitLabel = stringResource(R.string.tool_viewer_zoom_fit)

    // The viewport shrinks and grows as the editor's panel opens and closes (the photo fits
    // above it). A pan that was legal in the taller view can overshoot the shorter one, so
    // re-clamp whenever the size changes rather than waiting for the next gesture.
    LaunchedEffect(viewSize, fitTopPx, fitBottomPx) { offset = clampOffset(offset, scale) }
    // The wheel and keyboard handlers outlive recompositions (pointerInput(Unit) / a
    // long-lived collector), so they clamp through the LATEST clampOffset: a rotate or crop
    // changes [aspect], and a stale closure would clamp against the old content bounds.
    val latestClamp = rememberUpdatedState<(Offset, Float) -> Offset> { raw, s -> clampOffset(raw, s) }
    LaunchedEffect(zoomRequests) {
        zoomRequests?.collect { zoom ->
            val (ns, no) = keyboardZoomTransform(scale, offset, zoom)
            scale = ns
            offset = latestClamp.value(no, ns)
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { viewSize = it }
            .semantics {
                stateDescription = zoomState
                // No on-screen zoom buttons: a screen reader zooms through these actions.
                customActions = buildList {
                    add(CustomAccessibilityAction(zoomInLabel) {
                        val ns = (scale * 1.6f).coerceIn(MIN_ZOOM, MAX_ZOOM)
                        scale = ns
                        offset = clampOffset(offset, ns)
                        true
                    })
                    if (scale > 1.01f) {
                        add(CustomAccessibilityAction(zoomOutLabel) {
                            val ns = (scale / 1.6f).coerceIn(MIN_ZOOM, MAX_ZOOM)
                            scale = ns
                            offset = if (ns <= 1.01f) Offset.Zero else clampOffset(offset, ns)
                            true
                        })
                        add(CustomAccessibilityAction(zoomFitLabel) {
                            scale = 1f
                            offset = Offset.Zero
                            true
                        })
                    }
                }
            }
            // Mouse cursor: an open hand while zoomed says "drag to pan".
            .pointerHoverIcon(if (zoomedIn) PointerIcon.Hand else PointerIcon.Default)
            // SINGLE unified gesture dispatcher for the entire image canvas:
            //   Priority 1: Multi-touch pinch zoom & pan (pointerCount >= 2) — immediately
            //               disables HorizontalPager & cancels long-press original peek.
            //   Priority 2: Double-tap smooth zoom toggle (1.0x <-> 2.5x).
            //   Priority 3: Single-finger stationary long-press Before/After original peek
            //               with PRIMITIVE_LOW_TICK haptic; releases instantly on lift or 2nd finger.
            //   Priority 4: Single-finger horizontal drag at 1.0x left unconsumed so parent
            //               HorizontalPager smoothly switches to previous/next negative.
            .pointerInput(Unit) {
                var lastTapUpTimeMs = 0L
                var lastTapUpPos = Offset.Zero
                awaitEachGesture {
                    val firstDown = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Main,
                    )
                    doubleTapAnimJob?.cancel()
                    doubleTapAnimJob = null

                    val downPos = firstDown.position
                    val downTimeMs = firstDown.uptimeMillis
                    var lastEventTimeMs = downTimeMs
                    var mode = CanvasGestureMode.IDLE
                    var hadMultiTouchThisGesture = false
                    var reportedMultiTouch = false
                    var movedBeyondSlop = false
                    var gestureEnded = false
                    var longPressCancelled = false
                    var prevCentroid = Offset.Zero
                    var prevSpan = 0f
                    var prevSingleId = firstDown.id
                    var prevSinglePos = firstDown.position
                    val touchSlop = viewConfiguration.touchSlop
                    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis

                    fun cancelLongPressTimer(jobRef: Job?) {
                        longPressCancelled = true
                        jobRef?.cancel()
                    }

                    fun endPeekIfActive() {
                        if (peeking) {
                            peeking = false
                            latestPeekingChange?.invoke(false)
                        }
                    }

                    var longPressJob: Job? = if (latestHasPeek && !latestForcePeek) {
                        zoomScope.launch {
                            delay(longPressTimeoutMs)
                            if (!gestureEnded && !longPressCancelled && mode == CanvasGestureMode.IDLE) {
                                mode = CanvasGestureMode.PEEK_ORIGINAL
                                peeking = true
                                latestPeekingChange?.invoke(true)
                                GrainHaptics.peekOriginalTick(ctx)
                            }
                        }
                    } else null

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            event.changes.firstOrNull()?.let { lastEventTimeMs = it.uptimeMillis }
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break

                            // Priority 1: Multi-touch pinch zoom & pan (pointerCount >= 2).
                            if (pressed.size >= 2) {
                                cancelLongPressTimer(longPressJob)
                                longPressJob = null
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                endPeekIfActive()

                                if (!reportedMultiTouch) {
                                    reportedMultiTouch = true
                                    latestMultiTouchChange?.invoke(true)
                                }
                                hadMultiTouchThisGesture = true

                                var sumX = 0f
                                var sumY = 0f
                                for (c in pressed) {
                                    sumX += c.position.x
                                    sumY += c.position.y
                                }
                                val centroid = Offset(sumX / pressed.size, sumY / pressed.size)
                                var spanSum = 0f
                                for (c in pressed) {
                                    spanSum += (c.position - centroid).getDistance()
                                }
                                val currSpan = spanSum / pressed.size

                                if (mode == CanvasGestureMode.PINCH_ZOOM &&
                                    prevSpan >= MIN_PINCH_SPAN_PX &&
                                    currSpan >= MIN_PINCH_SPAN_PX
                                ) {
                                    val zoomFactor = currSpan / prevSpan
                                    val panDelta = centroid - prevCentroid
                                    val fitCenter = safeFitCenter(viewSize, latestFitTopPx, latestFitBottomPx)
                                    val (ns, no) = applyCentroidZoomTransform(
                                        scale = scale,
                                        offset = offset,
                                        centroid = centroid,
                                        fitCenter = fitCenter,
                                        zoomFactor = zoomFactor,
                                        panDelta = panDelta,
                                        clamp = latestClamp.value,
                                    )
                                    scale = ns
                                    offset = no
                                }
                                if (currSpan >= MIN_PINCH_SPAN_PX) {
                                    mode = CanvasGestureMode.PINCH_ZOOM
                                    prevCentroid = centroid
                                    prevSpan = currSpan
                                }
                                for (c in event.changes) c.consume()
                            } else {
                                val single = pressed[0]
                                when (mode) {
                                    CanvasGestureMode.PINCH_ZOOM -> {
                                        // Clean 2->1 finger handoff: zero jump; stay locked out of
                                        // pager for the rest of this gesture so lifting one finger
                                        // after pinching never triggers an accidental page swipe.
                                        prevSpan = 0f
                                        prevSingleId = single.id
                                        prevSinglePos = single.position
                                        mode = CanvasGestureMode.SINGLE_PAN
                                        single.consume()
                                    }
                                    CanvasGestureMode.PEEK_ORIGINAL -> {
                                        // Holding original peek: consume jitter so HorizontalPager
                                        // does not slide while comparing.
                                        single.consume()
                                    }
                                    CanvasGestureMode.SINGLE_PAN -> {
                                        if (single.id != prevSingleId) {
                                            prevSingleId = single.id
                                            prevSinglePos = single.position
                                        } else if (scale > ZOOMED_THRESHOLD) {
                                            val delta = single.position - prevSinglePos
                                            offset = latestClamp.value(offset + delta, scale)
                                            prevSinglePos = single.position
                                        } else {
                                            prevSinglePos = single.position
                                        }
                                        single.consume()
                                    }
                                    CanvasGestureMode.YIELD_TO_PAGER -> {
                                        // At 1.0x single-finger drag: leave unconsumed for parent
                                        // HorizontalPager; a 2nd finger still preempts via branch above.
                                        prevSinglePos = single.position
                                    }
                                    CanvasGestureMode.IDLE -> {
                                        if (single.id != prevSingleId) {
                                            prevSingleId = single.id
                                            prevSinglePos = single.position
                                        } else {
                                            val totalDist = (single.position - downPos).getDistance()
                                            if (totalDist > touchSlop) {
                                                movedBeyondSlop = true
                                                cancelLongPressTimer(longPressJob)
                                                longPressJob = null
                                                if (scale > ZOOMED_THRESHOLD || hadMultiTouchThisGesture) {
                                                    mode = CanvasGestureMode.SINGLE_PAN
                                                    if (scale > ZOOMED_THRESHOLD) {
                                                        val delta = single.position - prevSinglePos
                                                        offset = latestClamp.value(offset + delta, scale)
                                                    }
                                                    prevSinglePos = single.position
                                                    single.consume()
                                                } else {
                                                    // Priority 4: 1.0x single-finger move past slop
                                                    // yields cleanly to HorizontalPager without consuming.
                                                    mode = CanvasGestureMode.YIELD_TO_PAGER
                                                    prevSinglePos = single.position
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Priority 2: Double-tap smooth 1.0x <-> 2.5x zoom (or clean single-tap).
                        if (mode == CanvasGestureMode.IDLE &&
                            !movedBeyondSlop &&
                            !hadMultiTouchThisGesture &&
                            !peeking
                        ) {
                            val dt = lastEventTimeMs - lastTapUpTimeMs
                            val tapDist = (downPos - lastTapUpPos).getDistance()
                            val isDoubleTap = lastTapUpTimeMs > 0L &&
                                dt in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
                                tapDist <= doubleTapSlopPx

                            if (isDoubleTap) {
                                pendingSingleTapJob?.cancel()
                                pendingSingleTapJob = null
                                lastTapUpTimeMs = 0L
                                doubleTapAnimJob?.cancel()
                                val startScale = scale
                                val startOffset = offset
                                val fitCenter = safeFitCenter(viewSize, latestFitTopPx, latestFitBottomPx)
                                val (targetScale, targetOffset) = doubleTapZoomTransform(
                                    currentScale = startScale,
                                    tapPosition = downPos,
                                    fitCenter = fitCenter,
                                    clamp = latestClamp.value,
                                )
                                doubleTapAnimJob = zoomScope.launch {
                                    val progress = Animatable(0f)
                                    progress.animateTo(
                                        targetValue = 1f,
                                        animationSpec = tween(
                                            durationMillis = DOUBLE_TAP_ANIM_MS,
                                            easing = FastOutSlowInEasing,
                                        ),
                                    ) {
                                        val t = value
                                        val interpScale = startScale + (targetScale - startScale) * t
                                        val interpOffset = Offset(
                                            startOffset.x + (targetOffset.x - startOffset.x) * t,
                                            startOffset.y + (targetOffset.y - startOffset.y) * t,
                                        )
                                        scale = interpScale
                                        offset = if (interpScale <= MIN_ZOOM) {
                                            Offset.Zero
                                        } else {
                                            latestClamp.value(interpOffset, interpScale)
                                        }
                                    }
                                    scale = targetScale
                                    offset = targetOffset
                                }
                            } else {
                                lastTapUpTimeMs = lastEventTimeMs
                                lastTapUpPos = downPos
                                val cb = latestOnPointPicked
                                if (cb != null) {
                                    pendingSingleTapJob?.cancel()
                                    val tapPos = downPos
                                    pendingSingleTapJob = zoomScope.launch {
                                        delay(viewConfiguration.doubleTapTimeoutMillis)
                                        val n = viewToImageNormalized(
                                            tapPos,
                                            viewSize,
                                            scale,
                                            offset,
                                            latestAspect,
                                            latestFitTopPx,
                                            latestFitBottomPx,
                                        )
                                        if (n != null) cb(n.x, n.y)
                                    }
                                }
                            }
                        }
                    } finally {
                        gestureEnded = true
                        cancelLongPressTimer(longPressJob)
                        longPressJob = null
                        // Instant release of original comparison on finger-up or cancellation.
                        endPeekIfActive()
                        if (reportedMultiTouch) {
                            latestMultiTouchChange?.invoke(false)
                        }
                        // Preserve zoomed scale on lift; only snap cleanly to 1.0x when already at fit.
                        if (scale <= ZOOMED_THRESHOLD && doubleTapAnimJob == null) {
                            scale = MIN_ZOOM
                            offset = Offset.Zero
                        }
                    }
                }
            }
            .onPointerScroll { delta, position ->
                doubleTapAnimJob?.cancel()
                doubleTapAnimJob = null
                val c = safeFitCenter(viewSize, latestFitTopPx, latestFitBottomPx)
                val (ns, no) = wheelZoomTransform(
                    scale, offset, position - c, delta, panPxPerUnit = viewSize.width / 10f,
                )
                scale = ns
                offset = latestClamp.value(no, ns)
            },
        contentAlignment = Alignment.Center,
    ) {
        val effectiveViewSize = if (viewSize.width > 0 && viewSize.height > 0) {
            viewSize
        } else if (constraints.hasBoundedWidth && constraints.hasBoundedHeight &&
            constraints.maxWidth > 0 && constraints.maxHeight > 0
        ) {
            IntSize(constraints.maxWidth, constraints.maxHeight)
        } else {
            IntSize.Zero
        }
        val imageSizeModifier = if (hasFitInsets && effectiveViewSize.width > 0 && effectiveViewSize.height > 0) {
            val rect = fitRect(effectiveViewSize, aspect, fitTopPx, fitBottomPx)
            Modifier.requiredSize(
                width = with(density) { rect[2].toDp() },
                height = with(density) { rect[3].toDp() },
            )
        } else {
            Modifier.aspectRatio(aspect)
        }
        val baseOffsetY = if (hasFitInsets && effectiveViewSize.height > 0) {
            safeFitCenter(effectiveViewSize, fitTopPx, fitBottomPx).y - effectiveViewSize.height / 2f
        } else {
            0f
        }
        Image(
            bitmap = if (peekShown && peekImage != null) peekImage else image,
            contentDescription = if (peekShown && peekImage != null) {
                stringResource(R.string.tool_viewer_original_desc)
            } else {
                stringResource(R.string.tool_viewer_preview_desc)
            },
            contentScale = ContentScale.Fit,
            modifier = imageSizeModifier
                .drawWithContent {
                    drawContent()
                    if (latestOnBitmapDrawn != null && lastNotifiedDrawnBitmap !== bitmap) {
                        lastNotifiedDrawnBitmap = bitmap
                        mainHandler.post { latestOnBitmapDrawn?.invoke(bitmap) }
                    }
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = baseOffsetY + offset.y
                },
        )

        // Sharp ROI overlay: project the cached crop's normalized rect through the SAME
        // transform as the proxy, so it registers exactly and tracks pan/zoom. Drawn over the
        // (soft) scaled proxy; clipToBounds on the Box clips any overflow.
        val ov = roiOverlay
        // Shown only while it covers the whole visible region. Zooming out (or panning) past
        // the patch used to leave it up as a small box with its own look over the soft proxy
        // until the next settle replaced it: a visible seam that then "popped". Hiding it the
        // moment the view leaves it lets the proxy show alone until the next patch lands.
        val overlayCoversView by remember(ov, aspect, fitTopPx, fitBottomPx) {
            derivedStateOf {
                ov != null && overlayCoversViewport(
                    RoiRect(ov.cxN, ov.cyN, ov.wN, ov.hN),
                    viewportRoiNormalized(viewSize, scale, offset, aspect, fitTopPx, fitBottomPx),
                )
            }
        }
        // Suppressed while peeking: the cached ROI crop is a render of the EDITED frame, so
        // leaving it up would paint the edit back over the middle of the before image.
        if (
            ov != null && !overlayStale && zoomedIn && overlayCoversView &&
            viewSize.width > 0 && !peekShown
        ) {
            val roiImage = rememberLeasedImage(ov.bitmap) ?: return@BoxWithConstraints
            Canvas(Modifier.fillMaxSize()) {
                val p0 = imageNormToView(
                    ov.cxN - ov.wN / 2f, ov.cyN - ov.hN / 2f, viewSize, scale, offset, aspect, fitTopPx, fitBottomPx,
                )
                val p1 = imageNormToView(
                    ov.cxN + ov.wN / 2f, ov.cyN + ov.hN / 2f, viewSize, scale, offset, aspect, fitTopPx, fitBottomPx,
                )
                val dstW = (p1.x - p0.x).toInt()
                val dstH = (p1.y - p0.y).toInt()
                if (dstW > 0 && dstH > 0) {
                    drawImage(
                        image = roiImage,
                        srcOffset = IntOffset.Zero,
                        srcSize = IntSize(roiImage.width, roiImage.height),
                        dstOffset = IntOffset(p0.x.toInt(), p0.y.toInt()),
                        dstSize = IntSize(dstW, dstH),
                    )
                }
            }
        }

        val overlayImage = remember(overlay) { overlay?.asImageBitmap() }
        if (overlayImage != null && !peekShown) {
            Image(
                bitmap = overlayImage,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = imageSizeModifier
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = baseOffsetY + offset.y
                    },
            )
        }

        // Lightweight corner "原图" badge while press-and-hold comparing against pre-normalization
        // original (anchored neatly in top-end below the floating top bar, clear of subject center).
        if (peekShown && peekImage != null) {
            Text(
                text = stringResource(R.string.grain_peek_original_badge),
                color = SpektraBrand.cameraAccentAmber,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = fitTopInset + 10.dp, end = 14.dp)
                    .background(SpektraBrand.lightboxBadgeScrim, RoundedCornerShape(18.dp))
                    .border(
                        width = 0.75.dp,
                        color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(18.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        // Zoom is pinch and double-tap only: the "+", "−" and "Fit" buttons were removed
        // (they covered the photo and repeated the gestures). While zoomed, a small "%"
        // readout stays at the right edge so the zoom level is still visible.
        if (scale > 1.01f) {
            Text(
                stringResource(R.string.tool_viewer_zoom_percent, (scale * 100f).roundToInt()),
                color = SpektraBrand.onCanvas,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp, bottom = maxOf(controlsBottomInset, fitBottomInset))
                    .background(SpektraBrand.scrim.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
    }
}

/** A normalized image rectangle (centre + size, all in 0..1) — the visible region under zoom. */
data class RoiRect(val cxN: Float, val cyN: Float, val wN: Float, val hN: Float)

/**
 * True when the patch rect [overlay] contains the visible region [view] (both normalized to the
 * image), with a little slack for rounding. A null [view] (at fit) is never covered: the
 * patch is only meant for zoomed views.
 */
internal fun overlayCoversViewport(overlay: RoiRect, view: RoiRect?): Boolean {
    if (view == null) return false
    val eps = 1e-3f
    return view.cxN - view.wN / 2f >= overlay.cxN - overlay.wN / 2f - eps &&
        view.cxN + view.wN / 2f <= overlay.cxN + overlay.wN / 2f + eps &&
        view.cyN - view.hN / 2f >= overlay.cyN - overlay.hN / 2f - eps &&
        view.cyN + view.hN / 2f <= overlay.cyN + overlay.hN / 2f + eps
}

/** A sharp region-of-interest render plus the normalized image rect it represents, so the
 *  overlay tracks pan/zoom (and survives a stale frame) by re-projecting that rect. */
class RoiOverlay(
    val bitmap: Bitmap,
    val cxN: Float, val cyN: Float, val wN: Float, val hN: Float,
)

private fun safeFitCenter(view: IntSize, topInsetPx: Float = 0f, bottomInsetPx: Float = 0f): Offset {
    val safeH = (view.height - topInsetPx - bottomInsetPx).coerceAtLeast(1f)
    return Offset(view.width / 2f, topInsetPx + safeH / 2f)
}

/** The fitted (zoom=1) image rectangle inside [view] under ContentScale.Fit: (left, top, w, h). */
private fun fitRect(
    view: IntSize,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): FloatArray {
    val safeW = view.width.toFloat().coerceAtLeast(1f)
    val safeH = (view.height - topInsetPx - bottomInsetPx).coerceAtLeast(1f)
    val safeAspect = safeW / safeH
    val fitW: Float
    val fitH: Float
    if (aspect > safeAspect) {
        fitW = safeW
        fitH = fitW / aspect
    } else {
        fitH = safeH
        fitW = fitH * aspect
    }
    val center = safeFitCenter(view, topInsetPx, bottomInsetPx)
    val left = center.x - fitW / 2f
    val top = center.y - fitH / 2f
    return floatArrayOf(left, top, fitW, fitH)
}

/**
 * Clamp a pan offset so the SCALED CONTENT cannot be dragged outside the viewport.
 * When floating glass insets are active (`topInsetPx` / `bottomInsetPx`), panning while zoomed
 * lets the image extend freely into the full viewport behind floating top/bottom glass chrome.
 */
internal fun clampPanOffset(
    raw: Offset,
    view: IntSize,
    scale: Float,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): Offset {
    if (view.width <= 0 || view.height <= 0 || !(aspect > 0f)) return Offset.Zero
    val (_, _, fitW, fitH) = fitRect(view, aspect, topInsetPx, bottomInsetPx)
    val maxX = max(0f, (fitW * scale - view.width) / 2f)
    val clampedX = raw.x.coerceIn(-maxX, maxX)

    val hasInsets = topInsetPx > 0.5f || bottomInsetPx > 0.5f
    if (!hasInsets) {
        val maxY = max(0f, (fitH * scale - view.height) / 2f)
        return Offset(clampedX, raw.y.coerceIn(-maxY, maxY))
    }
    if (scale <= 1.01f) {
        return Offset(clampedX, 0f)
    }
    val safeCy = safeFitCenter(view, topInsetPx, bottomInsetPx).y
    val scaledHalfH = fitH * scale / 2f
    val (minCy, maxCy) = if (fitH * scale >= view.height) {
        (view.height - scaledHalfH) to scaledHalfH
    } else {
        min(safeCy, scaledHalfH) to max(safeCy, view.height - scaledHalfH)
    }
    val clampedY = (safeCy + raw.y).coerceIn(minCy, maxCy) - safeCy
    return Offset(clampedX, clampedY)
}

/** Inverse of the viewport transform: a view-space point → normalized image coords (UNclamped). */
internal fun mapViewToImageNorm(
    p: Offset,
    view: IntSize,
    scale: Float,
    offset: Offset,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): Offset {
    val center = safeFitCenter(view, topInsetPx, bottomInsetPx)
    val ux = (p.x - center.x - offset.x) / scale + center.x
    val uy = (p.y - center.y - offset.y) / scale + center.y
    val (left, top, fitW, fitH) = fitRect(view, aspect, topInsetPx, bottomInsetPx)
    return Offset((ux - left) / fitW, (uy - top) / fitH)
}

/** Forward transform: normalized image coords → view-space point under the current zoom/pan. */
internal fun imageNormToView(
    nx: Float,
    ny: Float,
    view: IntSize,
    scale: Float,
    offset: Offset,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): Offset {
    val (left, top, fitW, fitH) = fitRect(view, aspect, topInsetPx, bottomInsetPx)
    val ux = left + nx * fitW
    val uy = top + ny * fitH
    val center = safeFitCenter(view, topInsetPx, bottomInsetPx)
    return Offset(
        (ux - center.x) * scale + center.x + offset.x,
        (uy - center.y) * scale + center.y + offset.y,
    )
}

/**
 * Map a view-space tap to normalized image coordinates (0..1), accounting for the
 * ContentScale.Fit letterboxing and the current zoom/pan transform. Returns null if the
 * tap fell on the letterbox margin (outside the image).
 */
private fun viewToImageNormalized(
    tap: Offset,
    view: IntSize,
    scale: Float,
    offset: Offset,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): Offset? {
    if (view.width == 0 || view.height == 0) return null
    val n = mapViewToImageNorm(tap, view, scale, offset, aspect, topInsetPx, bottomInsetPx)
    if (n.x < 0f || n.x > 1f || n.y < 0f || n.y > 1f) return null
    return n
}

/**
 * The visible image region under the current zoom/pan, as a normalized centre + size, or null
 * when not zoomed past fit (so the caller reverts to the proxy). Maps the viewport's corners
 * through the inverse transform and clamps to the image bounds. Pure — unit-tested.
 */
internal fun viewportRoiNormalized(
    view: IntSize,
    scale: Float,
    offset: Offset,
    aspect: Float,
    topInsetPx: Float = 0f,
    bottomInsetPx: Float = 0f,
): RoiRect? {
    if (view.width == 0 || view.height == 0 || scale <= 1.01f) return null
    val a = mapViewToImageNorm(Offset(0f, 0f), view, scale, offset, aspect, topInsetPx, bottomInsetPx)
    val b = mapViewToImageNorm(
        Offset(view.width.toFloat(), view.height.toFloat()), view, scale, offset, aspect, topInsetPx, bottomInsetPx,
    )
    val nx0 = min(a.x, b.x).coerceIn(0f, 1f)
    val ny0 = min(a.y, b.y).coerceIn(0f, 1f)
    val nx1 = max(a.x, b.x).coerceIn(0f, 1f)
    val ny1 = max(a.y, b.y).coerceIn(0f, 1f)
    val wN = nx1 - nx0
    val hN = ny1 - ny0
    if (wN <= 0f || hN <= 0f) return null
    return RoiRect((nx0 + nx1) / 2f, (ny0 + ny1) / 2f, wN, hN)
}

/**
 * A full-screen overlay that shows a real, full-resolution engine render of a crop, at
 * 1:1 (pixel-for-pixel) so that grain/dye-cloud structure actually resolves. While the
 * crop is being rendered, [crop] is null and a progress state is shown. The user dismisses
 * the overlay with the close button or by tapping the scrim.
 */
@Composable
fun MagnifierOverlay(
    crop: Bitmap?,
    rendering: Boolean,
    status: String,
    onClose: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(SpektraBrand.scrim.copy(alpha = 0.85f))
            .pointerInput(Unit) { detectTapGestures(onTap = { onClose() }) },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text(
                stringResource(R.string.tool_viewer_magnifier_title),
                color = SpektraBrand.onCanvas,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            // True 1:1: a crop of N device pixels must occupy N device pixels, so the dp
            // size is N / density. Capped at 360.dp so it still fits a phone; below the cap
            // the inspector finally shows native pixels instead of a bilinear upscale.
            val density = LocalDensity.current
            val magnifierSide = with(density) {
                val cropPx = crop?.width ?: MAGNIFIER_CROP_PX
                cropPx.toDp().coerceAtMost(360.dp)
            }
            Box(
                Modifier
                    .size(magnifierSide)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                val c = crop
                if (c != null) {
                    // The crop is a real full-resolution engine render (~512px native), shown
                    // 1:1 — no upscale of the preview — so dye-cloud grain truly resolves.
                    Image(
                        bitmap = c.asImageBitmap(),
                        contentDescription = stringResource(R.string.tool_viewer_magnifier_image_desc),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    SpectraLoadingIndicator(color = SpektraBrand.onCanvas)
                }
            }
            // Progress copy is announced as it changes (polite: never interrupts).
            Text(
                status,
                color = SpektraBrand.onCanvas.copy(alpha = 0.8f),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (rendering) {
                Text(
                    stringResource(R.string.tool_viewer_magnifier_rendering),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.tool_close), color = SpektraBrand.onCanvas)
            }
        }
    }
}
