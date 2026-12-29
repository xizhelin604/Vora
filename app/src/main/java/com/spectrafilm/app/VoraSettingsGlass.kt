/*
 * Vora (Spektrafilm for Android) — Smoked Liquid Glass (熏黑液态玻璃) grouped list system
 * shared by Settings and About screens. GPLv3.
 * Film modeling powered by spektrafilm.
 */
package com.spectrafilm.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Exact design tokens for the unified Smoked Liquid Glass grouped list system
 * used across Settings and About screens.
 */
internal object VoraSettingsGlassTokens {
    val ScreenBackground: Color = SpektraBrand.settingsGlassBackground
    val CardFillTop: Color = SpektraBrand.settingsGlassCardFillTop
    val CardFillBottom: Color = SpektraBrand.settingsGlassCardFillBottom
    val CardRimTop: Color = SpektraBrand.settingsGlassCardRimTop
    val CardRimBottom: Color = SpektraBrand.settingsGlassCardRimBottom
    val CardRadius: Dp = 16.dp
    val CardBorderWidth: Dp = 0.75.dp

    val DividerColor: Color = SpektraBrand.settingsGlassDivider
    val DividerThickness: Dp = 0.5.dp
    val VerticalSeparatorColor: Color = SpektraBrand.settingsGlassVerticalSep

    val PageHorizontalPadding: Dp = 16.dp
    val RowHorizontalPadding: Dp = 16.dp
    val LeadingIconSize: Dp = 20.dp
    val LeadingIconTint: Color = SpektraBrand.settingsGlassIconTint
    val LeadingIconGap: Dp = 14.dp
    val DividerStartIndent: Dp = RowHorizontalPadding + LeadingIconSize + LeadingIconGap // 50.dp
    val TrailingIconSize: Dp = 18.dp
    val TrailingIconTint: Color = SpektraBrand.settingsGlassIconTint

    val GroupTitleBottomSpacing: Dp = 8.dp
    val GroupSpacing: Dp = 24.dp
    val SingleLineMinHeight: Dp = 56.dp
    val TwoLineMinHeight: Dp = 64.dp
    val TwoLineMaxHeight: Dp = 76.dp

    val TitleColor: Color = SpektraBrand.settingsGlassTitle
    val BodyColor: Color = SpektraBrand.settingsGlassBody
    val BodyMutedColor: Color = SpektraBrand.settingsGlassBodyMuted
    val NoticeTextColor: Color = SpektraBrand.settingsGlassNoticeText
    val SubtitleColor: Color = SpektraBrand.settingsGlassSubtitle
    val FootnoteColor: Color = SpektraBrand.settingsGlassFootnote
    val AccentAmber: Color = SpektraBrand.cameraAccentAmber

    val TopBarScrolledFallback: Color = SpektraBrand.settingsGlassTopBarFallback
    val TopBarScrolledTint: Color = SpektraBrand.settingsGlassTopBarTint
    val TopBarHairlineColor: Color = SpektraBrand.settingsGlassTopBarHairline

    val CardFillBrush: Brush = Brush.verticalGradient(listOf(CardFillTop, CardFillBottom))
    val CardRimBrush: Brush = Brush.verticalGradient(listOf(CardRimTop, CardRimBottom))
    val CapsuleRimBrush: Brush = Brush.verticalGradient(
        listOf(SpektraBrand.settingsGlassCapsuleRimTop, SpektraBrand.settingsGlassCapsuleRimBottom),
    )
}

internal data class VoraGlassScaffoldHost(
    val contentPadding: PaddingValues,
    val scrollState: ScrollState,
)

internal val LocalVoraGlassScaffoldHost = compositionLocalOf<VoraGlassScaffoldHost?> { null }

/**
 * Full-screen darkroom scaffold with a solid darkroom top bar + bottom fade scrim:
 *  - Circular smoked-glass Back capsule matching the Editor's top bar + 24sp page title.
 *  - Pure solid darkroom background matching the screen ground, followed by an 18dp vertical
 *    fade (100% opaque -> 0% transparent) so scrolling cards dissolve cleanly underneath with
 *    zero text ghosting and no hard divider line.
 */
@Composable
internal fun VoraGlassScreenScaffold(
    title: String,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val navPadding = WindowInsets.navigationBars.asPaddingValues()
    val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
    var topBarSolidHeightPx by remember { mutableIntStateOf(0) }
    val topBarSolidHeightDp = if (topBarSolidHeightPx > 0) {
        with(density) { topBarSolidHeightPx.toDp() }
    } else {
        84.dp
    }
    val fadeScrimBrush = remember {
        Brush.verticalGradient(
            listOf(
                VoraSettingsGlassTokens.ScreenBackground,
                VoraSettingsGlassTokens.ScreenBackground.copy(alpha = 0f),
            ),
        )
    }

    val host = remember(topBarSolidHeightDp, navPadding, scrollState) {
        VoraGlassScaffoldHost(
            contentPadding = PaddingValues(
                top = topBarSolidHeightDp + 6.dp,
                bottom = navPadding.calculateBottomPadding() + 28.dp,
            ),
            scrollState = scrollState,
        )
    }

    ProvideVoraDarkGlassContentTheme {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(VoraSettingsGlassTokens.ScreenBackground),
        ) {
            // Layer 1: Scrolling content.
            Box(modifier = Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalVoraGlassScaffoldHost provides host) {
                    content()
                }
            }

            // Layer 2: Solid darkroom top bar + 18dp soft bottom fade scrim.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(VoraSettingsGlassTokens.ScreenBackground)
                        .onSizeChanged { topBarSolidHeightPx = it.height }
                        .statusBarsPadding()
                        .padding(
                            start = VoraSettingsGlassTokens.PageHorizontalPadding +
                                cutoutPadding.calculateStartPadding(layoutDirection),
                            end = VoraSettingsGlassTokens.PageHorizontalPadding +
                                cutoutPadding.calculateEndPadding(layoutDirection),
                            top = 10.dp,
                            bottom = 10.dp,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (onBack != null) {
                        VoraPlainBackButton(onClick = onBack)
                    }
                    Text(
                        text = title,
                        fontSize = 24.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = VoraSettingsGlassTokens.TitleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { heading() },
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(18.dp)
                        .background(fadeScrimBrush),
                )
            }
        }
    }
}

/**
 * Clean borderless Back icon button for Settings and About top bars.
 */
@Composable
internal fun VoraPlainBackButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = false, radius = 20.dp, color = SpektraBrand.settingsGlassRippleStrong),
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = SpectraIcons.Back,
            contentDescription = stringResource(R.string.editor_nav_back),
            tint = VoraSettingsGlassTokens.TitleColor,
            modifier = Modifier.size(22.dp),
        )
    }
}

/**
 * Single Smoked Liquid Glass card: #161616 darkroom glass fill, 16dp corner radius,
 * 0.75dp vertical gradient specular rim (White 12% -> White 3%).
 */
@Composable
internal fun VoraGlassCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(VoraSettingsGlassTokens.CardRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(VoraSettingsGlassTokens.CardFillBrush, shape)
            .border(
                width = VoraSettingsGlassTokens.CardBorderWidth,
                brush = VoraSettingsGlassTokens.CardRimBrush,
                shape = shape,
            ),
        content = content,
    )
}

/**
 * 0.5dp hairline divider (#262626) indented to align with row text start (never cutting under icons).
 */
@Composable
internal fun VoraGlassHairlineDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = VoraSettingsGlassTokens.DividerStartIndent,
    endIndent: Dp = VoraSettingsGlassTokens.RowHorizontalPadding,
) {
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent, end = endIndent),
        thickness = VoraSettingsGlassTokens.DividerThickness,
        color = VoraSettingsGlassTokens.DividerColor,
    )
}

/**
 * One grouped section: amber heading (8dp above card) + one [VoraGlassCard] with hairline
 * dividers between rows + optional 12sp grey footnote below the card.
 */
@Composable
internal fun VoraSettingsGroup(
    title: String,
    rows: List<@Composable () -> Unit>,
    modifier: Modifier = Modifier,
    note: String? = null,
    isFirst: Boolean = false,
) {
    if (rows.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = if (isFirst) 4.dp else VoraSettingsGlassTokens.GroupSpacing),
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.2.sp,
            color = VoraSettingsGlassTokens.AccentAmber,
            modifier = Modifier
                .padding(start = 4.dp, bottom = VoraSettingsGlassTokens.GroupTitleBottomSpacing)
                .semantics { heading() },
        )
        VoraGlassCard {
            rows.forEachIndexed { index, row ->
                if (index > 0) VoraGlassHairlineDivider()
                row()
            }
        }
        if (note != null) {
            Text(
                text = note,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = VoraSettingsGlassTokens.FootnoteColor,
                modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
            )
        }
    }
}

/** Leading 20dp outlined icon in the aligned left column. */
@Composable
internal fun VoraSettingsLeadingIcon(
    icon: ImageVector,
    tint: Color = VoraSettingsGlassTokens.LeadingIconTint,
) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(VoraSettingsGlassTokens.LeadingIconSize),
    )
    Spacer(Modifier.width(VoraSettingsGlassTokens.LeadingIconGap))
}

/**
 * Restrained Smoked Liquid Glass capsule switch replacing oversized M3 Switch.
 * Off: translucent deep well + 0.75dp hairline border; On: warm amber micro-glow fill.
 */
@Composable
internal fun VoraGlassSwitch(
    checked: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val trackWidth = 44.dp
    val trackHeight = 24.dp
    val thumbSize = 18.dp
    val thumbPadding = 3.dp
    val thumbTravel = trackWidth - thumbSize - thumbPadding * 2

    val trackFill by animateColorAsState(
        targetValue = if (checked) {
            VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.34f)
        } else {
            SpektraBrand.settingsGlassWellBg
        },
        animationSpec = tween(160),
        label = "voraSwitchTrackFill",
    )
    val trackBorder by animateColorAsState(
        targetValue = if (checked) {
            VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.76f)
        } else {
            SpektraBrand.settingsGlassWellBorder
        },
        animationSpec = tween(160),
        label = "voraSwitchTrackBorder",
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) {
            VoraSettingsGlassTokens.AccentAmber
        } else {
            SpektraBrand.settingsGlassThumbOff
        },
        animationSpec = tween(160),
        label = "voraSwitchThumbColor",
    )
    val thumbStart by animateDpAsState(
        targetValue = if (checked) thumbPadding + thumbTravel else thumbPadding,
        animationSpec = tween(160),
        label = "voraSwitchThumbPos",
    )

    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.42f)
            .size(width = trackWidth, height = trackHeight)
            .clip(CircleShape)
            .background(trackFill, CircleShape)
            .border(0.75.dp, trackBorder, CircleShape),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .padding(start = thumbStart)
                .size(thumbSize)
                .clip(CircleShape)
                .background(thumbColor),
        )
    }
}

/**
 * Standard tappable list row: 20dp leading icon, 16sp title, optional 13sp 1-line subtitle,
 * 18dp trailing icon. Single-line 56dp; two-line <= 76dp.
 */
@Composable
internal fun VoraSettingsNavRow(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    enabled: Boolean = true,
    supportingLive: Boolean = false,
    selected: Boolean = false,
    trailing: ImageVector? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val minHeight = if (supporting != null) {
        VoraSettingsGlassTokens.TwoLineMinHeight
    } else {
        VoraSettingsGlassTokens.SingleLineMinHeight
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (supporting != null) {
                    Modifier.heightIn(min = minHeight, max = VoraSettingsGlassTokens.TwoLineMaxHeight)
                } else {
                    Modifier.heightIn(min = minHeight)
                },
            )
            .then(
                if (selected) {
                    Modifier.background(VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.12f))
                } else {
                    Modifier
                },
            )
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SpektraBrand.settingsGlassRipple),
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { if (selected) this.selected = true }
            .padding(
                horizontal = VoraSettingsGlassTokens.RowHorizontalPadding,
                vertical = if (supporting != null) 10.dp else 12.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoraSettingsLeadingIcon(
            icon = icon,
            tint = if (selected) VoraSettingsGlassTokens.AccentAmber else VoraSettingsGlassTokens.LeadingIconTint,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.Normal,
                color = VoraSettingsGlassTokens.TitleColor.copy(alpha = if (enabled) 1f else 0.42f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (supporting != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = supporting,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    color = VoraSettingsGlassTokens.SubtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (supportingLive) {
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    } else {
                        Modifier
                    },
                )
            }
        }
        if (trailing != null) {
            Icon(
                imageVector = trailing,
                contentDescription = null,
                tint = VoraSettingsGlassTokens.TrailingIconTint,
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(VoraSettingsGlassTokens.TrailingIconSize),
            )
        }
    }
}

/**
 * Switch row with the full row acting as the accessible [Role.Switch] toggle.
 */
@Composable
internal fun VoraSettingsToggleRow(
    title: String,
    icon: ImageVector,
    note: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(
                min = VoraSettingsGlassTokens.TwoLineMinHeight,
                max = VoraSettingsGlassTokens.TwoLineMaxHeight,
            )
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = ripple(color = SpektraBrand.settingsGlassRipple),
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = VoraSettingsGlassTokens.RowHorizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoraSettingsLeadingIcon(icon = icon)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                lineHeight = 21.sp,
                fontWeight = FontWeight.Normal,
                color = VoraSettingsGlassTokens.TitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = note,
                fontSize = 13.sp,
                lineHeight = 17.sp,
                color = VoraSettingsGlassTokens.SubtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        VoraGlassSwitch(checked = checked)
    }
}

/**
 * Standard choice row for settings with > 3 options: opens a Smoked Liquid Glass radio dialog.
 */
@Composable
internal fun <T> VoraSettingsChoiceRow(
    title: String,
    icon: ImageVector,
    selected: T,
    options: List<T>,
    display: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    VoraSettingsNavRow(
        title = title,
        icon = icon,
        supporting = display(selected),
        trailing = MaterialSymbols.ChevronRight,
        onClick = { open = true },
        modifier = modifier,
    )
    if (open) {
        VoraSmokedGlassDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column(
                    Modifier
                        .selectableGroup()
                        .verticalScroll(rememberScrollState()),
                ) {
                    options.forEach { option ->
                        val isSelected = option == selected
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = isSelected,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(option); open = false },
                                )
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = VoraSettingsGlassTokens.AccentAmber,
                                    unselectedColor = VoraSettingsGlassTokens.SubtitleColor,
                                ),
                            )
                            Text(
                                text = display(option),
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (isSelected) {
                                    VoraSettingsGlassTokens.AccentAmber
                                } else {
                                    VoraSettingsGlassTokens.TitleColor
                                },
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { open = false }) {
                    Text(stringResource(R.string.editor_cancel))
                }
            },
        )
    }
}

/**
 * Clean grouped-profile picker row (replaces OutlinedTextField GroupedDropdown in Settings):
 * 20dp leading icon + 16sp title + 13sp current selection + 18dp chevron. Tapping opens a
 * Smoked Liquid Glass grouped selector dialog preserving every stock group, spec, and summary.
 */
@Composable
internal fun VoraSettingsGroupedChoiceRow(
    title: String,
    icon: ImageVector,
    selectedId: String,
    groups: List<DropdownGroup>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val selectedLabel = remember(selectedId, groups) {
        groups.firstNotNullOfOrNull { g -> g.options.firstOrNull { it.id == selectedId }?.label }
            ?: selectedId
    }
    VoraSettingsNavRow(
        title = title,
        icon = icon,
        supporting = selectedLabel,
        trailing = MaterialSymbols.ChevronRight,
        onClick = { open = true },
        modifier = modifier,
    )
    if (open) {
        VoraSmokedGlassDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column(
                    Modifier
                        .selectableGroup()
                        .verticalScroll(rememberScrollState()),
                ) {
                    groups.forEachIndexed { gi, group ->
                        if (group.title.isNotBlank()) {
                            Text(
                                text = group.title,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = VoraSettingsGlassTokens.AccentAmber,
                                modifier = Modifier
                                    .padding(
                                        start = 4.dp,
                                        top = if (gi == 0) 2.dp else 14.dp,
                                        bottom = 4.dp,
                                    )
                                    .semantics { heading() },
                            )
                        }
                        group.options.forEach { opt ->
                            val isSelected = opt.id == selectedId
                            val detail = opt.spec.takeIf { it.isNotBlank() }
                            val note = opt.summary.takeIf { it.isNotBlank() }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .then(
                                        if (isSelected) {
                                            Modifier.background(
                                                VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.12f),
                                            )
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .selectable(
                                        selected = isSelected,
                                        role = Role.RadioButton,
                                        onClick = { onSelect(opt.id); open = false },
                                    )
                                    .padding(horizontal = 8.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = opt.label,
                                        fontSize = 15.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isSelected) {
                                            VoraSettingsGlassTokens.AccentAmber
                                        } else {
                                            VoraSettingsGlassTokens.TitleColor
                                        },
                                    )
                                    if (detail != null) {
                                        Text(
                                            text = detail,
                                            fontSize = 11.5.sp,
                                            color = VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.85f),
                                        )
                                    }
                                    if (note != null) {
                                        Text(
                                            text = note,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = VoraSettingsGlassTokens.SubtitleColor,
                                            modifier = Modifier.padding(top = 1.dp),
                                        )
                                    }
                                }
                                if (isSelected) {
                                    Icon(
                                        imageVector = MaterialSymbols.Check,
                                        contentDescription = null,
                                        tint = VoraSettingsGlassTokens.AccentAmber,
                                        modifier = Modifier
                                            .padding(start = 8.dp)
                                            .size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { open = false }) {
                    Text(stringResource(R.string.editor_cancel))
                }
            },
        )
    }
}

/**
 * Slim micro-tick slider row (inspired by Editor's Grain slider):
 * 20dp leading icon aligned with sibling rows + title + glass numeric value capsule on top,
 * calibrated thin tick track + amber dot thumb underneath. Commits value on release/tap.
 */
@Composable
internal fun VoraTickSliderRow(
    label: String,
    icon: ImageVector,
    value: Int,
    range: IntRange,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    valueSuffix: String = "",
) {
    val ctx = LocalContext.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var draft by remember(value) { mutableIntStateOf(value.coerceIn(range.first, range.last)) }
    val latestSaved by rememberUpdatedState(value)
    val latestCommit by rememberUpdatedState(onCommit)
    val span = (range.last - range.first).coerceAtLeast(1)
    var lastHapticBucket by remember {
        mutableIntStateOf((((draft - range.first).toFloat() / span) * 20f).roundToInt())
    }

    fun fractionToValue(fraction: Float): Int {
        val f = if (isRtl) (1f - fraction) else fraction
        return (range.first + f.coerceIn(0f, 1f) * span).roundToInt().coerceIn(range.first, range.last)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(
                min = VoraSettingsGlassTokens.TwoLineMinHeight,
                max = VoraSettingsGlassTokens.TwoLineMaxHeight,
            )
            .padding(horizontal = VoraSettingsGlassTokens.RowHorizontalPadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VoraSettingsLeadingIcon(icon = icon)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = label,
                    fontSize = 16.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Normal,
                    color = VoraSettingsGlassTokens.TitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(SpektraBrand.settingsGlassPillBg, CircleShape)
                        .border(0.6.dp, VoraSettingsGlassTokens.CapsuleRimBrush, CircleShape)
                        .padding(horizontal = 9.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "$draft$valueSuffix",
                        style = TextStyle(
                            fontFeatureSettings = "tnum",
                            fontSize = 12.sp,
                            lineHeight = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = VoraSettingsGlassTokens.AccentAmber,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            val fraction = ((draft - range.first).toFloat() / span).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .semantics {
                        stateDescription = "$draft$valueSuffix"
                        setProgress { target ->
                            val next = (range.first + target.coerceIn(0f, 1f) * span)
                                .roundToInt()
                                .coerceIn(range.first, range.last)
                            draft = next
                            if (next != latestSaved) latestCommit(next)
                            true
                        }
                    }
                    .pointerInput(range, isRtl) {
                        detectTapGestures { offset ->
                            val w = size.width.coerceAtLeast(1).toFloat()
                            val next = fractionToValue(offset.x / w)
                            draft = next
                            GrainHaptics.dialTick(ctx)
                            if (next != latestSaved) latestCommit(next)
                        }
                    }
                    .pointerInput(range, isRtl) {
                        var dragFraction = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { startOffset ->
                                val w = size.width.coerceAtLeast(1).toFloat()
                                dragFraction = (startOffset.x / w).coerceIn(0f, 1f)
                                val next = fractionToValue(dragFraction)
                                draft = next
                                lastHapticBucket = (((next - range.first).toFloat() / span) * 20f).roundToInt()
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val w = size.width.coerceAtLeast(1).toFloat()
                                dragFraction = (dragFraction + dragAmount / w).coerceIn(0f, 1f)
                                val next = fractionToValue(dragFraction)
                                draft = next
                                val bucket = (((next - range.first).toFloat() / span) * 20f).roundToInt()
                                if (bucket != lastHapticBucket) {
                                    lastHapticBucket = bucket
                                    GrainHaptics.dialTick(ctx)
                                }
                            },
                            onDragEnd = {
                                if (draft != latestSaved) latestCommit(draft)
                            },
                            onDragCancel = {
                                if (draft != latestSaved) latestCommit(draft)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxWidth().height(18.dp)) {
                    val trackY = size.height / 2f
                    val trackH = 2.25.dp.toPx()
                    val thumbRadius = 5.5.dp.toPx()
                    val visualFraction = if (isRtl) (1f - fraction) else fraction
                    val thumbX = (visualFraction * size.width)
                        .coerceIn(thumbRadius, size.width - thumbRadius)

                    // Base rail
                    drawRoundRect(
                        color = SpektraBrand.settingsGlassRailBase,
                        topLeft = Offset(0f, trackY - trackH / 2f),
                        size = Size(size.width, trackH),
                        cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
                    )

                    // Subtle calibration micro-ticks
                    val tickCount = 12
                    val tickHalfH = 3.dp.toPx()
                    for (i in 1 until tickCount) {
                        val tx = size.width * (i.toFloat() / tickCount)
                        drawLine(
                            color = SpektraBrand.settingsGlassRailTick,
                            start = Offset(tx, trackY - tickHalfH),
                            end = Offset(tx, trackY + tickHalfH),
                            strokeWidth = 0.9.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    // Active amber track
                    val activeStart = if (isRtl) thumbX else 0f
                    val activeWidth = if (isRtl) (size.width - thumbX) else thumbX
                    if (activeWidth > 1f) {
                        drawRoundRect(
                            color = VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.90f),
                            topLeft = Offset(activeStart, trackY - trackH / 2f),
                            size = Size(activeWidth, trackH),
                            cornerRadius = CornerRadius(trackH / 2f, trackH / 2f),
                        )
                    }

                    // Amber dot handle with subtle dark core
                    drawCircle(
                        color = VoraSettingsGlassTokens.AccentAmber,
                        radius = thumbRadius,
                        center = Offset(thumbX, trackY),
                    )
                    drawCircle(
                        color = SpektraBrand.settingsGlassThumbCore,
                        radius = 2.dp.toPx(),
                        center = Offset(thumbX, trackY),
                    )
                }
            }
        }
    }
}

/**
 * Combined single-row "Check for updates" + auto-check toggle with strict tap isolation
 * and non-intrusive inline feedback (no interrupting dialog).
 */
@Composable
internal fun VoraUpdateSettingsRow(
    updateUi: UpdateUiState,
    onCheckNow: () -> Unit,
    onOpenRelease: () -> Unit,
    onSetAutoCheck: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val checking = updateUi.status == UpdateStatus.CHECKING
    val available = updateUi.status == UpdateStatus.AVAILABLE
    val cleanVersion = updateUi.latestTag.orEmpty().removePrefix("v")
    val supportingText = when (updateUi.status) {
        UpdateStatus.CHECKING -> stringResource(R.string.screen_settings_checking)
        UpdateStatus.UP_TO_DATE -> stringResource(R.string.screen_settings_update_inline_up_to_date)
        UpdateStatus.AVAILABLE -> stringResource(R.string.screen_settings_update_inline_available, cleanVersion)
        UpdateStatus.FAILED -> stringResource(R.string.screen_settings_update_inline_failed)
        UpdateStatus.IDLE -> if (updateUi.autoCheck) {
            stringResource(R.string.screen_settings_update_auto_on_note)
        } else {
            stringResource(R.string.screen_settings_update_auto_off_note)
        }
    }
    val supportingColor = when (updateUi.status) {
        UpdateStatus.AVAILABLE -> VoraSettingsGlassTokens.AccentAmber
        else -> VoraSettingsGlassTokens.SubtitleColor
    }
    val mainInteraction = remember { MutableInteractionSource() }
    val switchInteraction = remember { MutableInteractionSource() }
    val autoCheckLabel = stringResource(R.string.screen_settings_auto_update)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(
                min = VoraSettingsGlassTokens.TwoLineMinHeight,
                max = VoraSettingsGlassTokens.TwoLineMaxHeight,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left isolated tap target: manual check OR open release page when available.
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = VoraSettingsGlassTokens.TwoLineMinHeight)
                .clickable(
                    interactionSource = mainInteraction,
                    indication = ripple(color = SpektraBrand.settingsGlassRipple),
                    enabled = !checking,
                    role = Role.Button,
                    onClick = {
                        if (available) onOpenRelease() else onCheckNow()
                    },
                )
                .padding(
                    start = VoraSettingsGlassTokens.RowHorizontalPadding,
                    end = 12.dp,
                    top = 10.dp,
                    bottom = 10.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            VoraSettingsLeadingIcon(icon = MaterialSymbols.SystemUpdate)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screen_settings_check_updates),
                        fontSize = 16.sp,
                        lineHeight = 21.sp,
                        fontWeight = FontWeight.Normal,
                        color = VoraSettingsGlassTokens.TitleColor.copy(alpha = if (checking) 0.56f else 1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (available) {
                        Text(
                            text = stringResource(R.string.screen_settings_update_inline_download),
                            fontSize = 12.5.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = VoraSettingsGlassTokens.AccentAmber,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = supportingText,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    color = supportingColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            if (checking) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .size(16.dp),
                    strokeWidth = 1.75.dp,
                    color = VoraSettingsGlassTokens.AccentAmber,
                    trackColor = SpektraBrand.settingsGlassProgressTrack,
                )
            }
        }

        // Hairline vertical guard separating tap-to-check from auto-check toggle.
        Box(
            modifier = Modifier
                .size(width = 0.5.dp, height = 24.dp)
                .background(VoraSettingsGlassTokens.VerticalSeparatorColor),
        )

        // Right isolated tap target: toggles auto-check persistence only.
        Box(
            modifier = Modifier
                .toggleable(
                    value = updateUi.autoCheck,
                    interactionSource = switchInteraction,
                    indication = ripple(bounded = false, radius = 26.dp, color = SpektraBrand.settingsGlassRippleStrong),
                    role = Role.Switch,
                    onValueChange = onSetAutoCheck,
                )
                .semantics { contentDescription = autoCheckLabel }
                .padding(
                    start = 12.dp,
                    end = VoraSettingsGlassTokens.RowHorizontalPadding,
                    top = 14.dp,
                    bottom = 14.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            VoraGlassSwitch(checked = updateUi.autoCheck)
        }
    }
}

/**
 * Compact dark-glass pill chip for links on the About screen (Thanks / License).
 */
@Composable
internal fun VoraGlassLinkChip(
    label: String,
    url: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    showExternalIcon: Boolean = false,
) {
    val ctx = LocalContext.current
    val opensInBrowser = stringResource(R.string.screen_opens_in_browser)
    val interactionSource = remember { MutableInteractionSource() }
    val bgColor = if (accent) {
        VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.16f)
    } else {
        SpektraBrand.settingsGlassChipBg
    }
    val borderBrush = if (accent) {
        Brush.verticalGradient(
            listOf(
                VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.58f),
                VoraSettingsGlassTokens.AccentAmber.copy(alpha = 0.24f),
            ),
        )
    } else {
        VoraSettingsGlassTokens.CapsuleRimBrush
    }
    val textColor = if (accent) {
        VoraSettingsGlassTokens.AccentAmber
    } else {
        VoraSettingsGlassTokens.BodyColor
    }

    Row(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(CircleShape)
            .background(bgColor, CircleShape)
            .border(0.75.dp, borderBrush, CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = SpektraBrand.settingsGlassRippleStrong),
                role = Role.Button,
                onClickLabel = opensInBrowser,
                onClick = { Links.open(ctx, url) },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
        )
        if (showExternalIcon) {
            Icon(
                imageVector = MaterialSymbols.OpenInNew,
                contentDescription = null,
                tint = textColor.copy(alpha = 0.82f),
                modifier = Modifier.size(13.dp),
            )
        }
    }
}
