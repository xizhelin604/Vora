/*
 * Spektrafilm for Android — Unified Apple Liquid Glass (Haze 2) darkroom surface system. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Centralizes Haze 2 (`haze` + `haze-glass`) material recipes so Camera, Editor, and Lightbox
 * share one consistent darkroom glass aesthetic:
 *   - Translucent ~12% white tint with a subtle warm amber inflection (never opaque solid slabs)
 *   - Crisp specular highlights & top/bottom-weighted edge outline
 *   - Generous 20–28.dp radii, preferring full capsules (`CircleShape`) for control groups
 *   - Selected states stay glass-clear: indicated only by amber text / icon / fine underline
 *   - Uses `HazePerformanceMode.Default` (Balanced) by default for smooth 60/120fps operation
 */
package com.spectrafilm.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazePerformanceMode
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.hazeGlass

internal object GrainGlassConfig {
    /**
     * Balanced performance mode (`HazePerformanceMode.Default`) keeps refraction + depth blur
     * crisp without dropping frames on live camera preview or dial scrubbing.
     */
    val performanceMode: HazePerformanceMode = HazePerformanceMode.Default

    /**
     * Smoked deep-charcoal translucent glass tint with a subtle warm darkroom whisper:
     * never milky gray or creamy white, so underlying photo textures breathe through while
     * white / amber text stays crisp even directly over bright highlights.
     */
    val darkroomTint: Color = Color(0xFF141312).copy(alpha = 0.42f)

    /** Slightly airier smoked charcoal tint for floating controls over live viewfinder / photos. */
    val clearControlTint: Color = Color(0xFF141312).copy(alpha = 0.34f)

    /** Warm-inflected deep smoked charcoal tint for primary CTA capsules (e.g. Shoot). */
    val accentTint: Color = Color(0xFF1A1510).copy(alpha = 0.46f)

    /** Fine 0.75.dp specular edge rim for standard darkroom liquid glass surfaces. */
    val edgeOutline: Color = Color(0xFFFFF8EC).copy(alpha = 0.24f)

    /** Delicate warm-amber rim highlight reserved for active states & primary CTA pills. */
    val accentEdgeOutline: Color = Color(0xFFE9AA4E).copy(alpha = 0.56f)

    /** Subtle edge shadow separating darkroom glass from bright areas of underlying photos. */
    val edgeShadow: Color = Color.Black.copy(alpha = 0.36f)

    /** Graceful fallback surface on devices below AGSL RuntimeShader support. */
    val fallbackColor: Color = Color(0xC2141418)

    /** Translucent darkroom popup menu backdrop (Popup windows cannot share Haze backdrop). */
    val menuContainerColor: Color = Color(0xE8151519)
    val menuBorderColor: Color = Color(0xFFFFF8EC).copy(alpha = 0.22f)
    val menuDividerColor: Color = Color(0x1FFFFFFF)

    /** Standard panel corner radii (20.dp–28.dp range). */
    val panelRadius: Dp = 26.dp
    val stripRadius: Dp = 24.dp
    val sliderRadius: Dp = 22.dp
}

/**
 * Builds a remembered [GlassStyle] following the Grain darkroom Liquid Glass specification.
 *
 * Explicitly locks [whitePoint], [contrast], [ambientResponse], and smoked charcoal [tint]
 * onto [GlassStyle.clear] so Haze 2 never flips to light-mode milky frost (`whitePoint = +0.55`)
 * when the Android system is in Light Mode.
 */
@Composable
internal fun rememberGrainGlassStyle(
    shape: RoundedCornerShape = CircleShape,
    backdropColor: Color = SpektraBrand.cameraBackground,
    clear: Boolean = false,
    accentRim: Boolean = false,
    interactive: Boolean = false,
    specularIntensity: Float = if (clear) 0.28f else 0.26f,
): GlassStyle {
    return remember(shape, backdropColor, clear, accentRim, interactive, specularIntensity) {
        GlassStyle.clear.then {
            shape(shape)
            backgroundColor(backdropColor)
            fallbackColor(GrainGlassConfig.fallbackColor)
            tint(
                when {
                    accentRim -> GrainGlassConfig.accentTint
                    clear -> GrainGlassConfig.clearControlTint
                    else -> GrainGlassConfig.darkroomTint
                },
            )
            whitePoint(if (clear) -0.14f else -0.18f)
            contrast(if (clear) -0.14f else -0.18f)
            chromaMultiplier(1.12f)
            specularIntensity(specularIntensity)
            ambientResponse(0.06f)
            edgeShadow(GrainGlassConfig.edgeShadow)
            edgeOutline(
                color = if (accentRim) GrainGlassConfig.accentEdgeOutline else GrainGlassConfig.edgeOutline,
                width = if (accentRim) 0.9.dp else 0.75.dp,
                topAndBottomStrength = 0.80f,
            )
            chromaticAberrationStrength(0.06f)
            if (interactive) {
                pressed {
                    scale(1.03f)
                    lightingIntensity(0.20f)
                }
            }
        }
    }
}

/**
 * Applies Grain's Liquid Glass material directly to any composable container.
 */
@Composable
internal fun Modifier.grainLiquidGlass(
    hazeState: HazeState,
    shape: RoundedCornerShape = CircleShape,
    backdropColor: Color = SpektraBrand.cameraBackground,
    clear: Boolean = false,
    accentRim: Boolean = false,
    interactive: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
): Modifier {
    val style = rememberGrainGlassStyle(
        shape = shape,
        backdropColor = backdropColor,
        clear = clear,
        accentRim = accentRim,
        interactive = interactive,
    )
    return this.hazeGlass(
        input = HazeInput.Sources(hazeState),
        style = style,
        performanceMode = GrainGlassConfig.performanceMode,
        interactionSource = interactionSource,
    )
}

/**
 * Clickable Liquid Glass capsule/rounded surface with tactile pressed refraction highlight.
 * Never tints the whole glass body on selection; callers express selection via amber text,
 * icon tint, or [GrainAmberUnderline].
 */
@Composable
internal fun GrainGlassButton(
    hazeState: HazeState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = CircleShape,
    backdropColor: Color = SpektraBrand.cameraBackground,
    clear: Boolean = false,
    accentRim: Boolean = false,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    contentPadding: PaddingValues = PaddingValues(0.dp),
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val style = rememberGrainGlassStyle(
        shape = shape,
        backdropColor = backdropColor,
        clear = clear,
        accentRim = accentRim,
        interactive = enabled,
    )
    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.42f)
            .hazeGlass(
                input = HazeInput.Sources(hazeState),
                style = style,
                performanceMode = GrainGlassConfig.performanceMode,
                interactionSource = interactionSource,
            ),
        contentAlignment = contentAlignment,
        propagateMinConstraints = true,
    ) {
        Box(
            modifier = Modifier
                .clip(shape)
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
}

/**
 * Non-clickable Liquid Glass surface container (for control groups, badges, floating panels).
 */
@Composable
internal fun GrainGlassSurface(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = CircleShape,
    backdropColor: Color = SpektraBrand.cameraBackground,
    clear: Boolean = false,
    accentRim: Boolean = false,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val style = rememberGrainGlassStyle(
        shape = shape,
        backdropColor = backdropColor,
        clear = clear,
        accentRim = accentRim,
        interactive = false,
    )
    Box(
        modifier = modifier.hazeGlass(
            input = HazeInput.Sources(hazeState),
            style = style,
            performanceMode = GrainGlassConfig.performanceMode,
        ),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * Fine amber underline / dot indicator used inside glass groups so selection stays airy and
 * never fills the glass surface with solid color.
 */
@Composable
internal fun GrainAmberUnderline(
    selected: Boolean,
    modifier: Modifier = Modifier,
    dirty: Boolean = false,
    selectedWidth: Dp = 16.dp,
) {
    val width by animateDpAsState(
        targetValue = when {
            selected -> selectedWidth
            dirty -> 4.dp
            else -> 0.dp
        },
        label = "amberUnderlineWidth",
    )
    val height = 2.dp
    val color by animateColorAsState(
        targetValue = when {
            selected -> SpektraBrand.cameraAccentAmber
            dirty -> SpektraBrand.cameraAccentAmber.copy(alpha = 0.65f)
            else -> Color.Transparent
        },
        label = "amberUnderlineColor",
    )
    Box(
        modifier = modifier
            .size(width = width, height = height)
            .clip(CircleShape)
            .background(color),
    )
}

/**
 * Darkroom translucent Liquid Glass popup menu (deep charcoal base + delicate highlight rim +
 * light icons/labels) used by Lightbox and Editor overflow actions so menus never pop up white.
 */
@Composable
internal fun GrainGlassDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset(0.dp, 6.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
        shape = RoundedCornerShape(18.dp),
        containerColor = GrainGlassConfig.menuContainerColor,
        tonalElevation = 0.dp,
        shadowElevation = 14.dp,
        border = BorderStroke(0.75.dp, GrainGlassConfig.menuBorderColor),
        content = content,
    )
}

/**
 * High-contrast darkroom menu item paired with [GrainGlassDropdownMenu].
 */
@Composable
internal fun GrainGlassDropdownMenuItem(
    text: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    DropdownMenuItem(
        text = text,
        onClick = onClick,
        modifier = modifier,
        leadingIcon = leadingIcon,
        enabled = enabled,
        colors = MenuDefaults.itemColors(
            textColor = SpektraBrand.onCanvas.copy(alpha = 0.94f),
            leadingIconColor = SpektraBrand.onCanvas.copy(alpha = 0.82f),
            trailingIconColor = SpektraBrand.onCanvas.copy(alpha = 0.72f),
            disabledTextColor = SpektraBrand.onCanvas.copy(alpha = 0.36f),
            disabledLeadingIconColor = SpektraBrand.onCanvas.copy(alpha = 0.32f),
            disabledTrailingIconColor = SpektraBrand.onCanvas.copy(alpha = 0.32f),
        ),
    )
}

@Composable
internal fun GrainGlassMenuDivider() {
    HorizontalDivider(
        color = GrainGlassConfig.menuDividerColor,
        thickness = 0.6.dp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
    )
}

/**
 * Smoked Liquid Glass snackbar bar built directly on [GrainGlassSurface] so floating prompts
 * (such as the Lightbox RAW document-picker fallback bar) never fall back to Material 3's
 * light/opaque `inverseSurface`. Uses a single translucent charcoal glass layer with a subtle
 * top-weighted specular rim, warm amber action emphasis, and a restrained dismiss icon.
 */
@Composable
internal fun GrainGlassSnackbar(
    hazeState: HazeState,
    snackbarData: SnackbarData,
    modifier: Modifier = Modifier,
    backdropColor: Color = SpektraBrand.lightboxBackground,
) {
    val visuals = snackbarData.visuals
    ProvideGrainHudDensity {
        GrainGlassSurface(
            hazeState = hazeState,
            shape = RoundedCornerShape(20.dp),
            backdropColor = backdropColor,
            clear = false,
            accentRim = false,
            modifier = modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = 16.dp,
                        end = if (visuals.withDismissAction) 8.dp else 12.dp,
                        top = 11.dp,
                        bottom = 11.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = visuals.message,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.92f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                visuals.actionLabel?.let { label ->
                    val actionInteraction = remember { MutableInteractionSource() }
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = actionInteraction,
                                indication = ripple(color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.24f)),
                                role = Role.Button,
                                onClick = { snackbarData.performAction() },
                            )
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = SpektraBrand.cameraAccentAmber,
                            fontSize = 13.sp,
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
                            .size(30.dp)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = dismissInteraction,
                                indication = ripple(color = SpektraBrand.onCanvas.copy(alpha = 0.14f)),
                                role = Role.Button,
                                onClick = { snackbarData.dismiss() },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SpectraIcons.Cancel,
                            contentDescription = stringResource(R.string.lightbox_error_close),
                            tint = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}
