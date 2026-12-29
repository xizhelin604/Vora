/*
 * Vora (Spektrafilm for Android) — Unified Smoked Liquid Glass (熏黑液态玻璃) surface system. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Complements the existing Haze 2 Liquid Glass controls in [GrainLiquidGlass.kt] without modifying
 * them. Designed exclusively for previously opaque / solid containers (panels, sheets, cards,
 * dialogs, navigation chrome, and status capsules) so the entire app shares one seamless darkroom
 * glass language at a guaranteed 60fps across Android 9–15:
 *   - Pure neutral charcoal fills (R == G == B: never cool-blue, never milky gray)
 *   - Pure neutral-white top-weighted specular edge stroke fading softly toward the bottom
 *   - Pure GPU-lightweight gradient + hairline border rendering (zero cross-layer RenderEffect blur
 *     over SurfaceView or scrolling lists, zero double-stacked translucent scrims)
 *   - Solid amber primary CTAs, active icons, and waveform curves remain untouched at full opacity
 */
package com.spectrafilm.app

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetState
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Three-tier Smoked Liquid Glass material hierarchy aligned with [GrainGlassConfig].
 */
internal enum class VoraSmokedGlassTier {
    /**
     * Tier 1 — Floating capsules, badges, and status pills (e.g. `正在渲染…`).
     * 75%–82% pure neutral deep charcoal vertical gradient + 0.75dp neutral-white specular rim.
     */
    CAPSULE,

    /**
     * Tier 2 — Bottom work panels, secondary settings containers, bottom sheets, and modal dialogs.
     * 83%–88% pure neutral charcoal vertical gradient + 0.85dp top-weighted glass highlight rim.
     */
    PANEL,

    /**
     * Tier 3 — Embedded parameter cards, instrument wells, unselected chips, and code blocks.
     * 89%–92% low-distraction deep charcoal + 0.5dp crisp hairline glass border.
     */
    INSET_CARD,
}

/**
 * Exact pure-neutral smoked charcoal & specular edge tokens for [VoraSmokedGlassTier].
 * Every fill strictly uses R == G == B neutral charcoal so color-critical photo judgment and
 * film-amber accents (`#E9AA4E`) stay uncontaminated.
 */
internal object VoraSmokedGlassTokens {
    // --- Tier 1: CAPSULE (75%–82% neutral charcoal) ---
    val CapsuleFillTop: Color = Color(0xD10F0F0F)      // #0F0F0F @ 82%
    val CapsuleFillBottom: Color = Color(0xBF0A0A0A)   // #0A0A0A @ 75%
    val CapsuleRimTop: Color = Color(0x2EFFFFFF)       // #FFFFFF @ 18%
    val CapsuleRimBottom: Color = Color(0x0AFFFFFF)    // #FFFFFF @ 4%
    val CapsuleBorderWidth: Dp = 0.75.dp
    val CapsuleShadowElevation: Dp = 8.dp

    // --- Tier 2: PANEL / SHEET / DIALOG (83%–88% neutral charcoal) ---
    val PanelFillTop: Color = Color(0xE0121212)        // #121212 @ 88%
    val PanelFillBottom: Color = Color(0xD40B0B0B)     // #0B0B0B @ 83%
    val PanelRimTop: Color = Color(0x33FFFFFF)         // #FFFFFF @ 20%
    val PanelRimBottom: Color = Color(0x0DFFFFFF)      // #FFFFFF @ 5%
    val PanelBorderWidth: Dp = 0.85.dp
    val PanelShadowElevation: Dp = 14.dp

    // --- Tier 3: INSET_CARD / WELL / CHIP (89%–92% neutral charcoal) ---
    val InsetFillTop: Color = Color(0xEB141414)        // #141414 @ 92%
    val InsetFillBottom: Color = Color(0xE30E0E0E)     // #0E0E0E @ 89%
    val InsetRimTop: Color = Color(0x21FFFFFF)         // #FFFFFF @ 13%
    val InsetRimBottom: Color = Color(0x0AFFFFFF)      // #FFFFFF @ 4%
    val InsetBorderWidth: Dp = 0.5.dp
    val InsetShadowElevation: Dp = 0.dp

    // --- Geometry & darkroom scrim ---
    val DialogRadius: Dp = 26.dp
    val SheetTopRadius: Dp = 28.dp
    val CardRadius: Dp = 16.dp
    val DragHandleColor: Color = Color(0x42FFFFFF)     // #FFFFFF @ 26%
    val DividerColor: Color = Color(0x1CFFFFFF)        // #FFFFFF @ 11%
    val DarkroomScrim: Color = Color(0x9E000000)       // #000000 @ 62% pure darkroom scrim
    const val DialogDimAmount: Float = 0.62f

    fun fillBrush(tier: VoraSmokedGlassTier): Brush = when (tier) {
        VoraSmokedGlassTier.CAPSULE -> Brush.verticalGradient(listOf(CapsuleFillTop, CapsuleFillBottom))
        VoraSmokedGlassTier.PANEL -> Brush.verticalGradient(listOf(PanelFillTop, PanelFillBottom))
        VoraSmokedGlassTier.INSET_CARD -> Brush.verticalGradient(listOf(InsetFillTop, InsetFillBottom))
    }

    fun rimBrush(tier: VoraSmokedGlassTier, accentRimColor: Color? = null): Brush =
        if (accentRimColor != null) {
            Brush.verticalGradient(
                listOf(
                    accentRimColor.copy(alpha = 0.78f),
                    accentRimColor.copy(alpha = 0.34f),
                ),
            )
        } else {
            when (tier) {
                VoraSmokedGlassTier.CAPSULE -> Brush.verticalGradient(listOf(CapsuleRimTop, CapsuleRimBottom))
                VoraSmokedGlassTier.PANEL -> Brush.verticalGradient(listOf(PanelRimTop, PanelRimBottom))
                VoraSmokedGlassTier.INSET_CARD -> Brush.verticalGradient(listOf(InsetRimTop, InsetRimBottom))
            }
        }

    fun borderWidth(tier: VoraSmokedGlassTier): Dp = when (tier) {
        VoraSmokedGlassTier.CAPSULE -> CapsuleBorderWidth
        VoraSmokedGlassTier.PANEL -> PanelBorderWidth
        VoraSmokedGlassTier.INSET_CARD -> InsetBorderWidth
    }

    fun defaultShadowElevation(tier: VoraSmokedGlassTier): Dp = when (tier) {
        VoraSmokedGlassTier.CAPSULE -> CapsuleShadowElevation
        VoraSmokedGlassTier.PANEL -> PanelShadowElevation
        VoraSmokedGlassTier.INSET_CARD -> InsetShadowElevation
    }
}

/**
 * Pure GPU-lightweight Smoked Liquid Glass container modifier.
 * Renders a single neutral smoked-charcoal vertical micro-gradient + top-weighted specular
 * hairline border with optional diffuse darkroom shadow, guaranteeing 60fps with zero blur passes.
 */
internal fun Modifier.voraSmokedGlass(
    tier: VoraSmokedGlassTier = VoraSmokedGlassTier.PANEL,
    shape: Shape = RoundedCornerShape(VoraSmokedGlassTokens.CardRadius),
    accentRimColor: Color? = null,
    borderWidth: Dp = VoraSmokedGlassTokens.borderWidth(tier),
    shadowElevation: Dp = VoraSmokedGlassTokens.defaultShadowElevation(tier),
): Modifier = this
    .then(
        if (shadowElevation > 0.dp) {
            Modifier.shadow(
                elevation = shadowElevation,
                shape = shape,
                clip = false,
                ambientColor = Color.Black,
                spotColor = Color.Black,
            )
        } else {
            Modifier
        },
    )
    .clip(shape)
    .background(VoraSmokedGlassTokens.fillBrush(tier), shape)
    .border(
        width = borderWidth,
        brush = VoraSmokedGlassTokens.rimBrush(tier, accentRimColor),
        shape = shape,
    )

/**
 * Ensures text, icons, sliders, and radio buttons inside a dark smoked-glass container always
 * retain high contrast even if the user switched the app theme to Light Mode, without mutating
 * the global theme or dynamic dark palette.
 */
@Composable
internal fun ProvideVoraDarkGlassContentTheme(content: @Composable () -> Unit) {
    val isLightScheme = MaterialTheme.colorScheme.surface.luminance() > 0.5f
    if (isLightScheme) {
        MaterialTheme(colorScheme = spektraDarkScheme(), content = content)
    } else {
        content()
    }
}

/**
 * Non-interactive Smoked Liquid Glass container that provides high-contrast darkroom content color.
 */
@Composable
internal fun VoraSmokedGlassSurface(
    modifier: Modifier = Modifier,
    tier: VoraSmokedGlassTier = VoraSmokedGlassTier.PANEL,
    shape: Shape = RoundedCornerShape(VoraSmokedGlassTokens.CardRadius),
    accentRimColor: Color? = null,
    borderWidth: Dp = VoraSmokedGlassTokens.borderWidth(tier),
    shadowElevation: Dp = VoraSmokedGlassTokens.defaultShadowElevation(tier),
    contentColor: Color = SpektraBrand.onCanvas,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.voraSmokedGlass(
            tier = tier,
            shape = shape,
            accentRimColor = accentRimColor,
            borderWidth = borderWidth,
            shadowElevation = shadowElevation,
        ),
        contentAlignment = contentAlignment,
    ) {
        ProvideVoraDarkGlassContentTheme {
            CompositionLocalProvider(LocalContentColor provides contentColor) {
                content()
            }
        }
    }
}

/**
 * Tier-2 Smoked Liquid Glass modal bottom sheet with explicit pure-black darkroom scrim and
 * single-layer 28dp top-rounded smoked glass body (no double-stacked translucent layers).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoraSmokedGlassBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    showDragHandle: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val sheetShape = RoundedCornerShape(
        topStart = VoraSmokedGlassTokens.SheetTopRadius,
        topEnd = VoraSmokedGlassTokens.SheetTopRadius,
    )
    val immersiveBars = LocalImmersiveSystemBars.current
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        shape = sheetShape,
        containerColor = Color.Transparent,
        contentColor = SpektraBrand.onCanvas,
        tonalElevation = 0.dp,
        scrimColor = VoraSmokedGlassTokens.DarkroomScrim,
        dragHandle = null,
    ) {
        SyncDialogWindowImmersiveBars(enabled = immersiveBars)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .voraSmokedGlass(
                    tier = VoraSmokedGlassTier.PANEL,
                    shape = sheetShape,
                    shadowElevation = 0.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showDragHandle) {
                Box(
                    modifier = Modifier
                        .padding(top = 10.dp, bottom = 6.dp)
                        .size(width = 38.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(VoraSmokedGlassTokens.DragHandleColor)
                        .semantics {
                            dismiss {
                                onDismissRequest()
                                true
                            }
                        },
                )
            }
            ProvideVoraDarkGlassContentTheme {
                CompositionLocalProvider(LocalContentColor provides SpektraBrand.onCanvas) {
                    content()
                }
            }
        }
    }
}

internal data class VoraDialogLayoutSpec(
    val isCompactHeight: Boolean,
    val maxWidthDp: Float,
    val maxHeightDp: Float,
    val horizontalPaddingDp: Float,
    val verticalPaddingDp: Float,
    val titleBottomSpacerDp: Float,
    val actionsTopSpacerDp: Float,
)

/**
 * Pure sizing policy for [VoraSmokedGlassDialog] so portrait and short landscape windows
 * (e.g. 800x360 dp phones) always keep dialog chrome, scrollable body, and action buttons
 * readable without vertical squashing or IME occlusion.
 */
internal fun resolveVoraDialogLayoutSpec(
    screenWidthDp: Int,
    screenHeightDp: Int,
): VoraDialogLayoutSpec {
    val safeW = screenWidthDp.coerceAtLeast(280)
    val safeH = screenHeightDp.coerceAtLeast(240)
    val isLandscape = safeW > safeH
    val isCompactHeight = safeH < 480
    val maxWidthDp = if (isLandscape) {
        (safeW * 0.62f).coerceIn(320f, 480f)
    } else {
        (safeW * 0.90f).coerceIn(280f, 420f)
    }
    val maxHeightDp = if (isCompactHeight) {
        (safeH * 0.88f).coerceIn(220f, 420f)
    } else {
        (safeH * 0.86f).coerceIn(320f, 680f)
    }
    return VoraDialogLayoutSpec(
        isCompactHeight = isCompactHeight,
        maxWidthDp = maxWidthDp,
        maxHeightDp = maxHeightDp,
        horizontalPaddingDp = if (isCompactHeight) 20f else 22f,
        verticalPaddingDp = if (isCompactHeight) 14f else 20f,
        titleBottomSpacerDp = if (isCompactHeight) 8f else 12f,
        actionsTopSpacerDp = if (isCompactHeight) 10f else 18f,
    )
}

/**
 * Tier-2 Smoked Liquid Glass modal dialog (26dp radius, pure neutral charcoal vertical gradient,
 * top-weighted white specular rim, and explicit darkroom scrim dim) replacing flat solid
 * [androidx.compose.material3.AlertDialog] windows.
 */
@Composable
internal fun VoraSmokedGlassDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    val config = LocalConfiguration.current
    val layoutSpec = resolveVoraDialogLayoutSpec(
        screenWidthDp = config.screenWidthDp,
        screenHeightDp = config.screenHeightDp,
    )
    val effectiveProperties = DialogProperties(
        dismissOnBackPress = properties.dismissOnBackPress,
        dismissOnClickOutside = properties.dismissOnClickOutside,
        securePolicy = properties.securePolicy,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
    )
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = effectiveProperties,
    ) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                window.setDimAmount(VoraSmokedGlassTokens.DialogDimAmount)
                @Suppress("DEPRECATION")
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
        val shape = RoundedCornerShape(VoraSmokedGlassTokens.DialogRadius)
        Box(
            modifier = Modifier
                .systemBarsPadding()
                .displayCutoutPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = shape,
                shadowElevation = 18.dp,
                contentColor = SpektraBrand.onCanvas,
                modifier = modifier
                    .widthIn(min = 280.dp, max = layoutSpec.maxWidthDp.dp)
                    .fillMaxWidth()
                    .heightIn(max = layoutSpec.maxHeightDp.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = layoutSpec.horizontalPaddingDp.dp,
                            vertical = layoutSpec.verticalPaddingDp.dp,
                        ),
                ) {
                    if (title != null) {
                        CompositionLocalProvider(LocalContentColor provides SpektraBrand.onCanvas) {
                            ProvideTextStyle(MaterialTheme.typography.titleLarge) {
                                title()
                            }
                        }
                        if (text != null) {
                            Spacer(Modifier.height(layoutSpec.titleBottomSpacerDp.dp))
                        }
                    }
                    if (text != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .clipToBounds(),
                        ) {
                            CompositionLocalProvider(
                                LocalContentColor provides SpektraBrand.onCanvas.copy(alpha = 0.84f),
                            ) {
                                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                                    text()
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(layoutSpec.actionsTopSpacerDp.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (dismissButton != null) {
                            dismissButton()
                        }
                        confirmButton()
                    }
                }
            }
        }
    }
}

/**
 * Slim Smoked Liquid Glass snackbar capsule aligned with the Editor's Grain slider pill:
 *  - When [hazeState] is supplied (Editor darkroom canvas), reuses the exact [GrainGlassSurface]
 *    full-capsule (`CircleShape`) translucent darkroom glass + crisp specular rim; otherwise
 *    falls back to [VoraSmokedGlassSurface] (`CAPSULE` tier).
 *  - Minimal single-line interior: warm-white message + `0.5dp × 14dp` low-opacity vertical
 *    hairline divider + borderless amber text action (e.g. "打开").
 */
@Composable
internal fun VoraSmokedGlassSnackbar(
    snackbarData: SnackbarData,
    modifier: Modifier = Modifier,
    hazeState: dev.chrisbanes.haze.HazeState? = null,
    backdropColor: Color = SpektraBrand.canvasNearBlack,
) {
    val visuals = snackbarData.visuals
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(
                start = 16.dp,
                end = when {
                    visuals.actionLabel != null -> 14.dp
                    visuals.withDismissAction -> 10.dp
                    else -> 16.dp
                },
                top = 8.dp,
                bottom = 8.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = visuals.message,
                color = SpektraBrand.onCanvas.copy(alpha = 0.94f),
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            visuals.actionLabel?.let { label ->
                Box(
                    modifier = Modifier
                        .size(width = 0.5.dp, height = 14.dp)
                        .background(SpektraBrand.onCanvas.copy(alpha = 0.22f)),
                )
                val actionInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = actionInteraction,
                            indication = ripple(
                                bounded = false,
                                radius = 22.dp,
                                color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.24f),
                            ),
                            role = Role.Button,
                            onClick = { snackbarData.performAction() },
                        )
                        .padding(horizontal = 2.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            if (visuals.withDismissAction) {
                val dismissInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = dismissInteraction,
                            indication = ripple(
                                bounded = false,
                                radius = 16.dp,
                                color = SpektraBrand.onCanvas.copy(alpha = 0.16f),
                            ),
                            role = Role.Button,
                            onClick = { snackbarData.dismiss() },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SpectraIcons.Cancel,
                        contentDescription = null,
                        tint = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }

    ProvideGrainHudDensity {
        if (hazeState != null) {
            GrainGlassSurface(
                hazeState = hazeState,
                shape = CircleShape,
                backdropColor = backdropColor,
                modifier = modifier.widthIn(max = 360.dp),
            ) {
                content()
            }
        } else {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.CAPSULE,
                shape = CircleShape,
                shadowElevation = 8.dp,
                contentColor = SpektraBrand.onCanvas,
                modifier = modifier.widthIn(max = 360.dp),
            ) {
                content()
            }
        }
    }
}
