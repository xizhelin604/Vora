/*
 * Spektrafilm for Android — Cross-device responsive HUD layout rules & density clamping. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Centralizes multi-device Android adaptation rules shared across Camera, Darkroom Editor, and
 * Lightbox without altering any developing pipeline, color parameter, sidecar format, or Liquid
 * Glass visual styling:
 *   1. Controlled LocalDensity font-scale clamping (1.0f..1.1f) for precision HUD capsules so
 *      system Large/XL font settings never burst fixed-height controls, while Settings/About
 *      and long-form sheets retain full system font scaling.
 *   2. Pure width-tier degradation policy for the Darkroom Editor top bar (400.dp breakpoint)
 *      guaranteeing "Back + Preset (single-line Tungsten) + Aspect (65:24) + Export + More"
 *      never collide, clip, or ellipsize even on 360.dp narrow screens.
 *   3. Multi-aspect-ratio viewport helpers so 16:9 short, 20:9 standard, and 21:9 tall screens
 *      keep bottom shutter decks and the single dial strictly on-screen.
 */
package com.spectrafilm.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Clamped font-scale range for precision darkroom HUD capsules (Camera & Editor). */
internal const val GRAIN_HUD_MIN_FONT_SCALE = 1.0f
internal const val GRAIN_HUD_MAX_FONT_SCALE = 1.1f

/** Unified top-bar capsule height for Darkroom Editor (strictly within 40.dp..44.dp). */
internal val GRAIN_EDITOR_TOP_BAR_PILL_HEIGHT: Dp = 42.dp

/** Primary width breakpoint dividing wide vs standard/narrow top-bar layouts. */
internal const val GRAIN_EDITOR_TOP_BAR_WIDE_BREAKPOINT_DP = 400f
internal const val GRAIN_EDITOR_TOP_BAR_RELAXED_BREAKPOINT_DP = 440f
internal const val GRAIN_EDITOR_TOP_BAR_ULTRA_NARROW_DP = 330f

/** Pure clamping helper for unit tests and [ProvideGrainHudDensity]. */
internal fun clampHudFontScale(fontScale: Float): Float =
    fontScale.coerceIn(GRAIN_HUD_MIN_FONT_SCALE, GRAIN_HUD_MAX_FONT_SCALE)

/**
 * Target viewport-height fraction for the inline darkroom film & paper comparison panel so the
 * bottom deck stays strictly within ~36%–40% of screen height and leaves the photo canvas above
 * 100% unobstructed.
 */
internal const val GRAIN_INLINE_STOCK_PANEL_HEIGHT_FRACTION = 0.365f

/** Maximum viewport-height fraction and dp clamp for the bottom control deck in landscape. */
internal const val GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MAX_FRACTION = 0.34f
internal const val GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MIN_DP = 104f
internal const val GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MAX_DP = 136f

internal fun computeLandscapeBottomDeckMaxHeightDp(viewportHeightDp: Float): Float {
    if (viewportHeightDp <= 0f) return 124f
    return (viewportHeightDp * GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MAX_FRACTION)
        .coerceIn(GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MIN_DP, GRAIN_EDITOR_LANDSCAPE_BOTTOM_DECK_MAX_DP)
}

internal fun computeInlineStockPanelHeightDp(
    viewportHeightDp: Float,
    isLandscape: Boolean = false,
): Float {
    if (viewportHeightDp <= 0f) return if (isLandscape) 156f else 240f
    if (isLandscape) {
        return (viewportHeightDp * 0.42f).coerceIn(132f, 180f)
    }
    return (viewportHeightDp * GRAIN_INLINE_STOCK_PANEL_HEIGHT_FRACTION)
        .coerceIn(208f, (viewportHeightDp * 0.39f).coerceAtLeast(208f))
}

/**
 * Provides a controlled [LocalDensity] whose [Density.fontScale] is clamped to `[1.0f, 1.1f]`.
 * Wrap precision darkroom HUD capsules (status badges, preset pill, focal-length bar, aspect
 * ratio pills, single-dial tabs and numeric readouts) in this composable so large/XL system fonts
 * cannot blow up fixed-height controls. Do NOT wrap Settings, About, or body-copy dialogs.
 */
@Composable
internal fun ProvideGrainHudDensity(
    content: @Composable () -> Unit,
) {
    val current = LocalDensity.current
    val clampedScale = clampHudFontScale(current.fontScale)
    val hudDensity = remember(current.density, clampedScale) {
        Density(density = current.density, fontScale = clampedScale)
    }
    CompositionLocalProvider(LocalDensity provides hudDensity, content = content)
}

internal enum class EditorTopBarWidthTier {
    /** maxWidth >= 440.dp: generous spacing, all high-frequency actions + text "重冲" inline. */
    WIDE_RELAXED,
    /** 400.dp <= maxWidth < 440.dp: standard wide phones, all high-frequency actions inline. */
    WIDE_STANDARD,
    /** 330.dp <= maxWidth < 400.dp: narrow phones (e.g. 360.dp), folds "重冲" & Redo into ⋮ More. */
    COMPACT,
    /** maxWidth < 330.dp: ultra-narrow split-screen / cover screen, folds Undo too. */
    ULTRA_COMPACT,
}

internal data class EditorTopBarLayoutSpec(
    val tier: EditorTopBarWidthTier,
    val pillHeightDp: Int,
    val outerHorizontalPaddingDp: Int,
    val capsuleSpacingDp: Int,
    val presetHorizontalPaddingDp: Int,
    val aspectHorizontalPaddingDp: Int,
    val actionCapsuleHorizontalPaddingDp: Int,
    val actionSlotWidthDp: Int,
    val showUndoInline: Boolean,
    val showRedoInline: Boolean,
    val showRedevelopInline: Boolean,
) {
    val foldUndoToMenu: Boolean get() = !showUndoInline
    val foldRedoToMenu: Boolean get() = !showRedoInline
    val foldRedevelopToMenu: Boolean get() = !showRedevelopInline
}

/**
 * Pure BoxWithConstraints width-adaptation policy for the Darkroom Editor top bar.
 *
 * Guarantees that across all Android screen widths (including 360.dp ultra-narrow phones with
 * longest preset "Tungsten" and "65:24" aspect pill), the core row:
 *   `Back + Preset Pill (single-line) + Aspect Pill + Export + More`
 * stays strictly aligned at uniform 42.dp height with zero collision, clipping, or truncation.
 */
internal object EditorTopBarLayoutPolicy {
    fun compute(maxWidthDp: Float): EditorTopBarLayoutSpec = when {
        maxWidthDp >= GRAIN_EDITOR_TOP_BAR_RELAXED_BREAKPOINT_DP -> EditorTopBarLayoutSpec(
            tier = EditorTopBarWidthTier.WIDE_RELAXED,
            pillHeightDp = 42,
            outerHorizontalPaddingDp = 12,
            capsuleSpacingDp = 8,
            presetHorizontalPaddingDp = 12,
            aspectHorizontalPaddingDp = 10,
            actionCapsuleHorizontalPaddingDp = 4,
            actionSlotWidthDp = 30,
            showUndoInline = true,
            showRedoInline = true,
            showRedevelopInline = true,
        )
        maxWidthDp >= GRAIN_EDITOR_TOP_BAR_WIDE_BREAKPOINT_DP -> EditorTopBarLayoutSpec(
            tier = EditorTopBarWidthTier.WIDE_STANDARD,
            pillHeightDp = 42,
            outerHorizontalPaddingDp = 10,
            capsuleSpacingDp = 6,
            presetHorizontalPaddingDp = 10,
            aspectHorizontalPaddingDp = 8,
            actionCapsuleHorizontalPaddingDp = 3,
            actionSlotWidthDp = 28,
            showUndoInline = true,
            showRedoInline = true,
            showRedevelopInline = true,
        )
        maxWidthDp >= GRAIN_EDITOR_TOP_BAR_ULTRA_NARROW_DP -> EditorTopBarLayoutSpec(
            tier = EditorTopBarWidthTier.COMPACT,
            pillHeightDp = 42,
            outerHorizontalPaddingDp = 8,
            capsuleSpacingDp = 5,
            presetHorizontalPaddingDp = 10,
            aspectHorizontalPaddingDp = 8,
            actionCapsuleHorizontalPaddingDp = 4,
            actionSlotWidthDp = 30,
            showUndoInline = true,
            showRedoInline = false,
            showRedevelopInline = false,
        )
        else -> EditorTopBarLayoutSpec(
            tier = EditorTopBarWidthTier.ULTRA_COMPACT,
            pillHeightDp = 42,
            outerHorizontalPaddingDp = 6,
            capsuleSpacingDp = 4,
            presetHorizontalPaddingDp = 9,
            aspectHorizontalPaddingDp = 7,
            actionCapsuleHorizontalPaddingDp = 3,
            actionSlotWidthDp = 28,
            showUndoInline = false,
            showRedoInline = false,
            showRedevelopInline = false,
        )
    }
}

/** Shared test tags for multi-device layout regression verification. */
internal object GrainLayoutTestTags {
    const val EDITOR_TOP_BAR = "grain_editor_top_bar"
    const val EDITOR_BACK_BUTTON = "grain_editor_back_btn"
    const val EDITOR_PRESET_PILL = "grain_editor_preset_pill"
    const val EDITOR_PRESET_TEXT = "grain_editor_preset_text"
    const val EDITOR_ASPECT_PILL = "grain_editor_aspect_pill"
    const val EDITOR_FRAME_COUNTER_PILL = "grain_editor_frame_counter_pill"
    const val EDITOR_ACTION_CAPSULE = "grain_editor_action_capsule"
    const val EDITOR_UNDO_BUTTON = "grain_editor_undo_btn"
    const val EDITOR_REDO_BUTTON = "grain_editor_redo_btn"
    const val EDITOR_REDEVELOP_BUTTON = "grain_editor_redevelop_btn"
    const val EDITOR_EXPORT_BUTTON = "grain_editor_export_btn"
    const val EDITOR_MORE_BUTTON = "grain_editor_more_btn"
    const val EDITOR_PREVIEW_VIEWPORT = "grain_editor_preview_viewport"
    const val EDITOR_BOTTOM_DECK = "grain_editor_bottom_deck"
    const val EDITOR_GRAIN_SLIDER = "grain_editor_grain_slider"
    const val EDITOR_SINGLE_DIAL = "grain_editor_single_dial"
    const val EDITOR_STOCK_PANEL = "grain_editor_stock_panel"
    const val EDITOR_STOCK_TAB_QUICK = "grain_editor_stock_tab_quick"
    const val EDITOR_STOCK_TAB_FILMS = "grain_editor_stock_tab_films"
    const val EDITOR_STOCK_TAB_PAPERS = "grain_editor_stock_tab_papers"
    const val EDITOR_STOCK_PANEL_CLOSE = "grain_editor_stock_panel_close"
    const val EDITOR_STOCK_PRESET_PREFIX = "grain_editor_stock_preset_"

    const val CAMERA_TOP_BAR = "grain_camera_top_bar"
    const val CAMERA_VIEWFINDER_SLOT = "grain_camera_viewfinder_slot"
    const val CAMERA_SHUTTER_DECK = "grain_camera_shutter_deck"
    const val CAMERA_SHUTTER_BUTTON = "grain_camera_shutter_btn"
    const val CAMERA_EV_PILL = "grain_camera_ev_pill"
    const val CAMERA_FOCAL_CAPSULE = "grain_camera_focal_capsule"
    const val CAMERA_PEEK_PILL = "grain_camera_peek_pill"
    const val CAMERA_ZOOM_BAR = "grain_camera_zoom_bar"
    const val CAMERA_FORMAT_BADGE = "grain_camera_format_badge"

    const val LIGHTBOX_TOP_BAR = "grain_lightbox_top_bar"
    const val LIGHTBOX_SELECT_BUTTON = "grain_lightbox_select_btn"
    const val LIGHTBOX_IMPORT_BUTTON = "grain_lightbox_import_btn"
    const val LIGHTBOX_MORE_BUTTON = "grain_lightbox_more_btn"
    const val LIGHTBOX_CAMERA_FAB = "grain_lightbox_camera_fab"
    const val LIGHTBOX_SELECTION_TOP_BAR = "grain_lightbox_selection_top_bar"
    const val LIGHTBOX_SELECTION_EXIT_BUTTON = "grain_lightbox_selection_exit_btn"
    const val LIGHTBOX_SELECTION_COUNT_TEXT = "grain_lightbox_selection_count_text"
    const val LIGHTBOX_SELECTION_ALL_BUTTON = "grain_lightbox_selection_all_btn"
    const val LIGHTBOX_SELECTION_BOTTOM_BAR = "grain_lightbox_selection_bottom_bar"
    const val LIGHTBOX_SELECTION_EDIT_BUTTON = "grain_lightbox_selection_edit_btn"
    const val LIGHTBOX_SELECTION_EXPORT_BUTTON = "grain_lightbox_selection_export_btn"
    const val LIGHTBOX_SELECTION_DELETE_BUTTON = "grain_lightbox_selection_delete_btn"

    const val EXPORT_FRAME_SHEET = "vora_export_frame_sheet"
    const val EXPORT_FRAME_PREVIEW = "vora_export_frame_preview"
    const val EXPORT_FRAME_STYLE_PREFIX = "vora_export_frame_style_"
    const val EXPORT_WATERMARK_FIELD_PREFIX = "vora_export_watermark_field_"
    const val EXPORT_WATERMARK_OMITTED_HINT = "vora_export_watermark_omitted_hint"
    const val EXPORT_WATERMARK_A4_HINT = "vora_export_watermark_a4_hint"
    const val EXPORT_WATERMARK_FESTIVE_HINT = "vora_export_watermark_festive_hint"
    const val EXPORT_WATERMARK_COLOR_PREFIX = "vora_export_watermark_color_"
    const val EXPORT_WATERMARK_D1_CROP_PREFIX = "vora_export_watermark_d1_crop_"
    const val EXPORT_WATERMARK_A4_CROP_PREFIX = "vora_export_watermark_a4_crop_"
    const val EXPORT_FRAME_CONFIRM_BUTTON = "vora_export_frame_confirm_btn"
}
