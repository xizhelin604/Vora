/*
 * Vora (Spektrafilm for Android) — Landscape 3-column darkroom HUD components. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Implements the seal-grade horizontal camera ergonomics:
 *   - Left Rail (vertical): Back circle -> compact RAW | Aspect split pill -> vertical tool group
 *   - Center Viewfinder overlays: minimalist film capsule (default collapsed; tap to expand
 *     floating strip; auto-collapse on pick or blank tap) + horizontal EV slider
 *   - Right Rail (right-hand thumb zone):
 *       * Inner aux column (vertical): EV, vertical focal stack (15mm / 23mm / 100mm), 原图
 *       * Outer primary column (vertical): Switch camera (top), Shutter (center), Gallery thumb (bottom)
 *
 * Uses lightweight Smoked Liquid Glass ([voraSmokedGlass]) on the pure-black side rails to
 * guarantee 60/120fps with zero cross-layer Haze/TextureView black artifacts or double-alpha
 * haze, while viewfinder-overlaid pills reuse [GrainGlassSurface] / [GrainGlassButton].
 */
package com.spectrafilm.app.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.GrainAmberUnderline
import com.spectrafilm.app.GrainAspectRatio
import com.spectrafilm.app.GrainFilmSelection
import com.spectrafilm.app.GrainGlassButton
import com.spectrafilm.app.GrainGlassSurface
import com.spectrafilm.app.GrainHaptics
import com.spectrafilm.app.GrainLayoutTestTags
import com.spectrafilm.app.ProvideGrainHudDensity
import com.spectrafilm.app.R
import com.spectrafilm.app.SpectraIcons
import com.spectrafilm.app.SpektraBrand
import com.spectrafilm.app.VoraSmokedGlassTier
import com.spectrafilm.app.voraSmokedGlass
import dev.chrisbanes.haze.HazeState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight smoked-glass clickable button for darkroom side rails over pure `#000000` backdrop.
 * Zero cross-layer RenderEffect blur, zero double-alpha stacking, solid amber accent rim when active.
 */
@Composable
private fun LandscapeRailGlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    accentRim: Boolean = false,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    contentPadding: PaddingValues = PaddingValues(0.dp),
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.42f)
            .voraSmokedGlass(
                tier = VoraSmokedGlassTier.CAPSULE,
                shape = shape,
                accentRimColor = if (accentRim) SpektraBrand.cameraAccentAmber else null,
                shadowElevation = 0.dp,
            )
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SpektraBrand.onCanvas.copy(alpha = 0.16f)),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(contentPadding),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * Left vertical darkroom control rail for landscape camera mode:
 *   Top: Back (`<-`)
 *   Mid: Compact `RAW | 4:3` split pill
 *   Bottom: Vertical glass capsule containing Look/LUT, Grid, Flash, and Gallery Auto-Save tools
 */
@Composable
internal fun CameraLandscapeLeftRail(
    spec: CameraLandscapeLayoutSpec,
    lens: CameraLensInfo,
    aspectRatio: GrainAspectRatio,
    lutEnabled: Boolean,
    showGrid: Boolean,
    flashMode: CameraFlashMode,
    autoSaveGallery: Boolean,
    isAutoDowngradedToJpeg: Boolean,
    onBack: () -> Unit,
    onToggleCaptureFormat: () -> Unit,
    onCycleAspectRatio: () -> Unit,
    onToggleLut: () -> Unit,
    onToggleGrid: () -> Unit,
    onCycleFlash: () -> Unit,
    onToggleGallerySave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ProvideGrainHudDensity {
        val compact = spec.compactRail
        val backSize = if (compact) 38.dp else 42.dp
        val railVerticalPad = if (compact) 2.dp else 4.dp
        val pillWidth = (spec.leftRailWidthDp - 8f).coerceAtLeast(46f).dp
        val capsuleShape = RoundedCornerShape(22.dp)

        Column(
            modifier = modifier
                .width(spec.leftRailWidthDp.dp)
                .fillMaxHeight()
                .padding(vertical = railVerticalPad)
                .testTag(GrainLayoutTestTags.CAMERA_TOP_BAR),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top: Back circular smoked-glass button
            LandscapeRailGlassButton(
                onClick = onBack,
                shape = CircleShape,
                modifier = Modifier.size(backSize),
            ) {
                Icon(
                    imageVector = SpectraIcons.Back,
                    contentDescription = stringResource(R.string.editor_nav_back),
                    tint = SpektraBrand.onCanvas,
                    modifier = Modifier.size(18.dp),
                )
            }

            // Middle: Compact stacked RAW | 4:3 split capsule (vertical stack avoids rail overflow)
            val aspectActive = !aspectRatio.isDefault
            Column(
                modifier = Modifier
                    .width(pillWidth)
                    .voraSmokedGlass(
                        tier = VoraSmokedGlassTier.CAPSULE,
                        shape = capsuleShape,
                        accentRimColor = if (aspectActive) SpektraBrand.cameraAccentAmber else null,
                        shadowElevation = 0.dp,
                    ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                        .clickable(
                            onClickLabel = stringResource(R.string.camera_format_toggle_desc),
                            onClick = onToggleCaptureFormat,
                        )
                        .padding(vertical = if (compact) 6.dp else 7.dp)
                        .testTag(GrainLayoutTestTags.CAMERA_FORMAT_BADGE),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (lens.isRaw) {
                            stringResource(R.string.camera_badge_raw)
                        } else {
                            stringResource(R.string.camera_badge_jpg)
                        },
                        color = when {
                            lens.isRaw -> SpektraBrand.cameraAccentAmber
                            isAutoDowngradedToJpeg -> SpektraBrand.onCanvas.copy(alpha = 0.72f)
                            else -> SpektraBrand.onCanvas.copy(alpha = 0.90f)
                        },
                        fontSize = if (compact) 10.sp else 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(22.dp)
                        .height(0.75.dp)
                        .background(SpektraBrand.onCanvas.copy(alpha = 0.20f)),
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp))
                        .clickable(
                            onClickLabel = stringResource(R.string.camera_aspect_toggle_desc),
                            onClick = onCycleAspectRatio,
                        )
                        .padding(vertical = if (compact) 6.dp else 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = aspectRatio.label,
                        color = if (aspectActive) {
                            SpektraBrand.cameraAccentAmber
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = 0.90f)
                        },
                        style = TextStyle(
                            fontSize = if (compact) 10.sp else 11.sp,
                            fontWeight = if (aspectActive) FontWeight.Bold else FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            // Bottom: Vertical glass capsule with the 4 top utility tools (LUT / Grid / Flash / Gallery Save)
            Column(
                modifier = Modifier
                    .width(pillWidth)
                    .voraSmokedGlass(
                        tier = VoraSmokedGlassTier.CAPSULE,
                        shape = capsuleShape,
                        shadowElevation = 0.dp,
                    )
                    .padding(vertical = if (compact) 4.dp else 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
            ) {
                LandscapeRailToolIcon(
                    icon = SpectraIcons.StageLook,
                    contentDescription = stringResource(R.string.camera_toggle_lut),
                    tint = if (lutEnabled) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                    selected = lutEnabled,
                    compact = compact,
                    onClick = onToggleLut,
                )
                LandscapeRailToolIcon(
                    icon = SpectraIcons.GridOn,
                    contentDescription = stringResource(R.string.camera_toggle_grid),
                    tint = if (showGrid) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                    selected = showGrid,
                    compact = compact,
                    onClick = onToggleGrid,
                )
                if (lens.flashAvailable) {
                    val (icon, desc, tint) = when (flashMode) {
                        CameraFlashMode.OFF -> Triple(
                            SpectraIcons.FlashOff,
                            stringResource(R.string.camera_flash_off),
                            SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        )
                        CameraFlashMode.AUTO -> Triple(
                            SpectraIcons.FlashAuto,
                            stringResource(R.string.camera_flash_auto),
                            SpektraBrand.onCanvas.copy(alpha = 0.92f),
                        )
                        CameraFlashMode.ON -> Triple(
                            SpectraIcons.Preflash,
                            stringResource(R.string.camera_flash_on),
                            SpektraBrand.cameraAccentAmber,
                        )
                    }
                    LandscapeRailToolIcon(
                        icon = icon,
                        contentDescription = desc,
                        tint = tint,
                        selected = flashMode == CameraFlashMode.ON,
                        compact = compact,
                        onClick = onCycleFlash,
                    )
                }
                LandscapeRailToolIcon(
                    icon = SpectraIcons.Export,
                    contentDescription = stringResource(R.string.camera_toggle_gallery_save),
                    tint = if (autoSaveGallery) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.62f),
                    selected = autoSaveGallery,
                    compact = compact,
                    onClick = onToggleGallerySave,
                )
            }
        }
    }
}

@Composable
private fun LandscapeRailToolIcon(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(vertical = if (compact) 4.dp else 5.5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(if (compact) 16.dp else 18.dp),
        )
        GrainAmberUnderline(selected = selected, selectedWidth = 10.dp)
    }
}

/**
 * Right thumb-zone darkroom rail for landscape camera mode:
 *   Inner Aux Column (vertical): EV -> vertical focal stack (15mm / 23mm / 100mm) -> 原图
 *   Outer Primary Column (vertical): Switch camera (top) -> Shutter (center) -> Gallery thumb (bottom)
 */
@Composable
internal fun CameraLandscapeRightRail(
    spec: CameraLandscapeLayoutSpec,
    hazeState: HazeState,
    rearLenses: List<CameraLensInfo>,
    rearLensIndex: Int,
    useFront: Boolean,
    canSwitchCamera: Boolean,
    effectiveLens: CameraLensInfo,
    currentEquiv35mm: Float,
    zoomPlan: ZoomPlan?,
    evSupported: Boolean,
    evSliderOpen: Boolean,
    evOffset: Float,
    lutEnabled: Boolean,
    peekingOriginal: Boolean,
    capturing: Boolean,
    latestRecord: CapturedPhotoRecord?,
    totalRollCount: Int,
    onToggleEvSlider: () -> Unit,
    onSelectRearLens: (Int) -> Unit,
    onStartZoomBarDrag: () -> Unit,
    onZoomBarDragFocal: (Float) -> Unit,
    onEndZoomBarDrag: () -> Unit,
    onPeekingChange: (Boolean) -> Unit,
    onToggleLut: () -> Unit,
    onSwitchCamera: () -> Unit,
    onFireShutter: () -> Unit,
    onOpenGalleryOrReview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val latestCurrentFocal by rememberUpdatedState(currentEquiv35mm)
    val latestZoomPlan by rememberUpdatedState(zoomPlan)
    val latestStartDrag by rememberUpdatedState(onStartZoomBarDrag)
    val latestDragFocal by rememberUpdatedState(onZoomBarDragFocal)
    val latestEndDrag by rememberUpdatedState(onEndZoomBarDrag)
    val isNonNativeFocal = rearLenses.getOrNull(rearLensIndex)?.let { active ->
        abs(currentEquiv35mm - active.equiv35mmMm) / active.equiv35mmMm.coerceAtLeast(1f) >= 0.04f
    } ?: false
    val liveFocalLabel = "${currentEquiv35mm.roundToInt().coerceAtLeast(1)}mm"

    ProvideGrainHudDensity {
        val compact = spec.compactRail
        val pillHeight = if (compact) 34.dp else 38.dp
        val railVerticalPad = if (compact) 2.dp else 4.dp
        val auxWidth = spec.rightAuxWidthDp.dp
        val primaryWidth = spec.rightPrimaryWidthDp.dp

        Row(
            modifier = modifier
                .fillMaxHeight()
                .testTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spec.railGapDp.dp),
        ) {
            // --- Inner Aux Column (vertical): EV | Focal Stack | 原图 ---
            Column(
                modifier = Modifier
                    .width(auxWidth)
                    .fillMaxHeight()
                    .padding(vertical = railVerticalPad),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top: EV capsule
                val evActive = evSupported && (evSliderOpen || abs(evOffset) > 0.05f)
                val evHasOffset = evSupported && abs(evOffset) > 0.05f
                LandscapeRailGlassButton(
                    onClick = onToggleEvSlider,
                    enabled = evSupported,
                    shape = CircleShape,
                    accentRim = evActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(pillHeight)
                        .testTag(GrainLayoutTestTags.CAMERA_EV_PILL),
                ) {
                    Text(
                        text = if (evHasOffset) {
                            String.format(Locale.US, "%+.1f", evOffset)
                        } else {
                            stringResource(R.string.camera_ev_label)
                        },
                        color = if (evActive) {
                            SpektraBrand.cameraAccentAmber
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = if (evSupported) 0.90f else 0.42f)
                        },
                        style = TextStyle(
                            fontSize = if (compact) 11.sp else 11.5.sp,
                            fontWeight = if (evActive) FontWeight.Bold else FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }

                // Middle: Vertical focal length capsule (15mm / 23mm / 100mm) with vertical drag zoom
                val focalCapsuleShape = RoundedCornerShape(22.dp)
                if (!useFront && rearLenses.isNotEmpty()) {
                    val verticalDragModifier = Modifier.pointerInput(Unit) {
                        var startedDrag = false
                        var accumPx = 0f
                        var rawProgress = 0f
                        var lastSnappedLandmark: ZoomLandmark? = null
                        detectVerticalDragGestures(
                            onDragStart = {
                                startedDrag = false
                                accumPx = 0f
                                val activePlan = latestZoomPlan
                                if (activePlan != null && activePlan.supportsContinuousZoom) {
                                    val spanPx = 320f * density
                                    rawProgress = activePlan.focalToProgress(latestCurrentFocal)
                                    lastSnappedLandmark = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = rawProgress,
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    ).snappedLandmark
                                }
                            },
                            onDragEnd = {
                                if (startedDrag) {
                                    val activePlan = latestZoomPlan
                                    if (activePlan != null && activePlan.supportsContinuousZoom) {
                                        val spanPx = 320f * density
                                        val finalDetent = ZoomRulerDetentMapper.evaluate(
                                            plan = activePlan,
                                            rawProgress = rawProgress,
                                            scaleSpanPx = spanPx,
                                            density = density,
                                        )
                                        latestDragFocal(finalDetent.snappedFocalMm)
                                    }
                                    latestEndDrag()
                                }
                                startedDrag = false
                            },
                            onDragCancel = {
                                if (startedDrag) latestEndDrag()
                                startedDrag = false
                            },
                            onVerticalDrag = { change, dragAmount ->
                                val activePlan = latestZoomPlan
                                if (activePlan == null || !activePlan.supportsContinuousZoom) {
                                    return@detectVerticalDragGestures
                                }
                                accumPx += dragAmount
                                if (!startedDrag && abs(accumPx) >= 8.dp.toPx()) {
                                    startedDrag = true
                                    val spanPx = 320f * density
                                    rawProgress = (
                                        activePlan.focalToProgress(latestCurrentFocal) -
                                            (accumPx - dragAmount) / spanPx.coerceAtLeast(120f)
                                        ).coerceIn(0f, 1f)
                                    latestStartDrag()
                                }
                                if (startedDrag) {
                                    change.consume()
                                    val spanPx = 320f * density
                                    // Drag upward (negative dy) increases focal length (zoom in).
                                    rawProgress = (rawProgress - dragAmount / spanPx.coerceAtLeast(120f))
                                        .coerceIn(0f, 1f)
                                    val detent = ZoomRulerDetentMapper.evaluate(
                                        plan = activePlan,
                                        rawProgress = rawProgress,
                                        scaleSpanPx = spanPx,
                                        density = density,
                                    )
                                    val nextLm = detent.snappedLandmark
                                    if (nextLm != null && nextLm != lastSnappedLandmark) {
                                        GrainHaptics.zoomTick(context)
                                    }
                                    lastSnappedLandmark = nextLm
                                    latestDragFocal(detent.snappedFocalMm)
                                }
                            },
                        )
                    }

                    val scrollableFocals = rearLenses.size > 4
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .padding(vertical = 6.dp)
                            .fillMaxWidth()
                            .voraSmokedGlass(
                                tier = VoraSmokedGlassTier.CAPSULE,
                                shape = focalCapsuleShape,
                                accentRimColor = if (isNonNativeFocal) SpektraBrand.cameraAccentAmber else null,
                                shadowElevation = 0.dp,
                            )
                            .then(verticalDragModifier)
                            .then(
                                if (scrollableFocals) {
                                    Modifier.verticalScroll(rememberScrollState())
                                } else {
                                    Modifier
                                },
                            )
                            .padding(vertical = if (compact) 4.dp else 6.dp)
                            .testTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
                    ) {
                        rearLenses.forEachIndexed { idx, lens ->
                            val selected = idx == rearLensIndex
                            val pillLabel = if (selected && isNonNativeFocal) {
                                liveFocalLabel
                            } else {
                                lens.focalLabel
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (compact) 28.dp else 32.dp)
                                    .clip(CircleShape)
                                    .clickable {
                                        if (rearLenses.size == 1 && !isNonNativeFocal &&
                                            zoomPlan?.supportsContinuousZoom == true
                                        ) {
                                            latestStartDrag()
                                            latestEndDrag()
                                            GrainHaptics.detentTick(context)
                                        } else {
                                            onSelectRearLens(idx)
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = pillLabel,
                                    color = if (selected) {
                                        SpektraBrand.cameraAccentAmber
                                    } else {
                                        SpektraBrand.onCanvas.copy(alpha = 0.78f)
                                    },
                                    style = TextStyle(
                                        fontSize = if (compact) 10.5.sp else 11.5.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .voraSmokedGlass(
                                tier = VoraSmokedGlassTier.CAPSULE,
                                shape = focalCapsuleShape,
                                shadowElevation = 0.dp,
                            )
                            .padding(vertical = 8.dp, horizontal = 4.dp)
                            .testTag(GrainLayoutTestTags.CAMERA_FOCAL_CAPSULE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = effectiveLens.focalLabel,
                            color = SpektraBrand.onCanvas.copy(alpha = 0.88f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Bottom: Hold-to-peek original ("原图") capsule
                val peekInteraction = remember { MutableInteractionSource() }
                val peekPressed by peekInteraction.collectIsPressedAsState()
                LaunchedEffect(peekPressed) { onPeekingChange(peekPressed) }
                val peekActive = peekingOriginal || !lutEnabled
                LandscapeRailGlassButton(
                    onClick = onToggleLut,
                    interactionSource = peekInteraction,
                    shape = CircleShape,
                    accentRim = peekActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(pillHeight)
                        .testTag(GrainLayoutTestTags.CAMERA_PEEK_PILL),
                ) {
                    Text(
                        text = stringResource(R.string.camera_peek_original),
                        color = if (peekActive) {
                            SpektraBrand.cameraAccentAmber
                        } else {
                            SpektraBrand.onCanvas.copy(alpha = 0.90f)
                        },
                        fontSize = if (compact) 11.sp else 11.5.sp,
                        fontWeight = if (peekActive) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            // --- Outer Primary Column (vertical): Switch Camera | Shutter | Gallery Thumb ---
            Column(
                modifier = Modifier
                    .width(primaryWidth)
                    .fillMaxHeight()
                    .padding(vertical = railVerticalPad),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top: Switch front/rear camera
                val secondaryBtnSize = if (compact) 44.dp else 48.dp
                LandscapeRailGlassButton(
                    onClick = onSwitchCamera,
                    enabled = canSwitchCamera,
                    shape = CircleShape,
                    modifier = Modifier.size(secondaryBtnSize),
                ) {
                    Icon(
                        imageVector = SpectraIcons.SwitchCamera,
                        contentDescription = stringResource(R.string.camera_switch_facing),
                        tint = SpektraBrand.onCanvas.copy(alpha = 0.92f),
                        modifier = Modifier.size(20.dp),
                    )
                }

                // Center: Tactile film shutter button
                FilmShutterButton(
                    hazeState = hazeState,
                    capturing = capturing,
                    onClick = onFireShutter,
                    outerSize = spec.shutterButtonSizeDp.dp,
                    modifier = Modifier.testTag(GrainLayoutTestTags.CAMERA_SHUTTER_BUTTON),
                )

                // Bottom: Latest capture thumbnail with count badge
                LatestCaptureThumbButton(
                    record = latestRecord,
                    totalCount = totalRollCount,
                    onClick = onOpenGalleryOrReview,
                    buttonSize = secondaryBtnSize,
                )
            }
        }
    }
}

/**
 * Minimalist active film capsule anchored at the bottom center of the landscape viewfinder
 * (e.g. `Negative · LUT ▾`). Film quick-strip stays collapsed by default and opens as a floating
 * overlay above this pill.
 */
@Composable
internal fun CameraLandscapeFilmPill(
    hazeState: HazeState,
    selectedLook: GrainFilmSelection,
    lutEnabled: Boolean,
    peekingOriginal: Boolean,
    filmStripOpen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GrainGlassButton(
        hazeState = hazeState,
        onClick = onClick,
        shape = CircleShape,
        backdropColor = SpektraBrand.cameraBackground,
        clear = true,
        accentRim = filmStripOpen,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(Color(selectedLook.accentColorArgb)),
            )
            Text(
                text = if (lutEnabled && !peekingOriginal) {
                    "${selectedLook.shortLabel} · LUT"
                } else {
                    stringResource(R.string.camera_peek_original)
                },
                color = if (filmStripOpen) {
                    SpektraBrand.cameraAccentAmber
                } else {
                    SpektraBrand.onCanvas.copy(alpha = 0.94f)
                },
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = if (filmStripOpen) "▴" else "▾",
                color = if (filmStripOpen) {
                    SpektraBrand.cameraAccentAmber
                } else {
                    SpektraBrand.onCanvas.copy(alpha = 0.65f)
                },
                fontSize = 9.5.sp,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * Compact horizontal EV slider capsule floating over the lower edge of the landscape viewfinder.
 */
@Composable
internal fun CameraLandscapeEvSlider(
    hazeState: HazeState,
    evOffset: Float,
    evRange: ClosedFloatingPointRange<Float>,
    onEvChange: (Float) -> Unit,
    onResetEv: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GrainGlassSurface(
        hazeState = hazeState,
        shape = CircleShape,
        backdropColor = SpektraBrand.cameraBackground,
        clear = true,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = String.format(Locale.US, "%+.1f EV", evOffset),
                color = SpektraBrand.cameraAccentAmber,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .clickable(onClick = onResetEv)
                    .width(54.dp),
            )
            Slider(
                value = evOffset.coerceIn(evRange.start, evRange.endInclusive),
                onValueChange = { onEvChange(it.coerceIn(evRange.start, evRange.endInclusive)) },
                valueRange = evRange,
                steps = 15,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = SpektraBrand.cameraAccentAmber,
                    activeTrackColor = SpektraBrand.cameraAccentAmber,
                    inactiveTrackColor = SpektraBrand.onCanvas.copy(alpha = 0.24f),
                ),
            )
        }
    }
}

/**
 * Dedicated reachable shutter column displayed on the far right while Live Recipe Editor
 * (`氛围盘` / `微调`) is open in landscape mode, ensuring the user can always snap a frame
 * without dismissing the recipe panel.
 */
@Composable
internal fun CameraLandscapeLiveRecipeShutterRail(
    spec: CameraLiveRecipeLandscapeSpec,
    hazeState: HazeState,
    capturing: Boolean,
    onFireShutter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .width(spec.shutterRailWidthDp.dp)
            .fillMaxHeight()
            .testTag(GrainLayoutTestTags.CAMERA_SHUTTER_DECK),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Spacer(Modifier.weight(1f))
        FilmShutterButton(
            hazeState = hazeState,
            capturing = capturing,
            onClick = onFireShutter,
            outerSize = spec.shutterButtonSizeDp.dp,
            modifier = Modifier.testTag(GrainLayoutTestTags.CAMERA_SHUTTER_BUTTON),
        )
        Spacer(Modifier.weight(1f))
    }
}
