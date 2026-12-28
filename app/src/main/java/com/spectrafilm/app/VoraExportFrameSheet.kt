/*
 * Spektrafilm for Android — Vora darkroom Liquid Glass export frame confirmation sheet. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Shared pre-export bottom sheet invoked from both:
 *   1. Darkroom Editor top-bar Export button (single photo -> `导出`)
 *   2. Lightbox multi-select bottom bar `导出` (batch -> `批量导出 (N 张)`)
 *
 * Strictly reuses the existing [FilmBorder] enum, [FrameLook]/[FrameSpec] models,
 * [FilmBorderGeometry] layout math, [FilmBorderRenderer] painter, [FrameCaptions] EXIF wording,
 * and [AppSettings.exportBorder] / [AppSettings.exportFrame] DataStore persistence — zero
 * duplicated border styles or rendering logic.
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Long edge for the lightweight framed preview in [VoraExportFrameSheet]. */
private const val SHEET_PREVIEW_EDGE = 640

/** Long edge for each built-in style's mini thumbnail in the horizontal strip. */
private const val SHEET_STYLE_THUMB_EDGE = 144

/**
 * Persistence and bitmap framing helpers shared between Editor and Lightbox exports.
 * Pure against [SettingsStore] so unit tests can verify last-used frame memory directly.
 */
internal object VoraExportFramePrefs {
    fun readLastFrame(store: SettingsStore): FrameSpec =
        FrameSpec(style = store.exportBorder, look = store.exportFrame)

    fun saveLastFrame(store: SettingsStore, spec: FrameSpec) {
        store.exportBorder = spec.style
        store.exportFrame = spec.look
    }

    /**
     * Applies [spec] around [photo] via [FilmBorderGeometry] + [FilmBorderRenderer].
     * Returns `(photo, null)` when no border/caption/aspect padding is active; otherwise returns
     * `(framedBitmap, layout)` without recycling [photo] (the caller owns lifecycle & recycle).
     */
    fun applyFrame(
        photo: Bitmap,
        spec: FrameSpec,
        frameNumber: Int,
        caption: String?,
        defaultEdgeLabel: String? = null,
    ): Pair<Bitmap, BorderLayout?> {
        if (spec.isNone) return photo to null
        val layout = FilmBorderGeometry.layout(
            spec = spec,
            width = photo.width,
            height = photo.height,
            frameNumber = frameNumber,
            caption = caption,
            defaultEdgeLabel = defaultEdgeLabel,
        ) ?: return photo to null
        val framed = FilmBorderRenderer.render(photo, layout)
        return framed to layout
    }
}

/**
 * Computes the exact caption text [FrameCaptions] will stamp for [sourceUri], honoring both
 * source EXIF and Vora Sidecar camera metadata (including external RAW authenticity guard).
 */
@Composable
internal fun rememberVoraFrameCaption(
    look: FrameLook,
    sourceUri: Uri?,
    filmProfile: String,
    sidecarMetadata: SourceCameraMetadata? = null,
    presetId: String = "",
): String? {
    val context = LocalContext.current
    val dispatchers = rememberAppDispatchers()
    val needsExif = look.caption == CaptionKind.SHOT_INFO || look.caption == CaptionKind.DATE
    val tags by produceState(emptyMap<String, String>(), sourceUri, needsExif, sidecarMetadata) {
        value = if (sourceUri == null || !needsExif) {
            emptyMap()
        } else {
            val savedMeta = sidecarMetadata?.takeUnless { it.isEmpty }
            val overrideOptical = savedMeta != null && !GrainScaleNormalizer.isExternalCameraSource(savedMeta)
            withContext(dispatchers.io) {
                readSourceExif(
                    ctx = context.applicationContext,
                    sourceUri = sourceUri,
                    keepGps = false,
                    sidecarMetadata = savedMeta,
                    overrideOpticalTags = overrideOptical,
                ).tags
            }
        }
    }
    val stock = remember(filmProfile, presetId, look.caption) {
        if (look.caption == CaptionKind.FILM_STOCK) {
            GrainFilmLibrary.exportWatermarkStockName(context, filmProfile, presetId)
        } else null
    }
    return FrameCaptions.text(look, tags, stock)
}

/**
 * Darkroom Liquid Glass bottom confirmation sheet for picking a built-in [FilmBorder] +
 * existing [FrameLook] options before single-photo or batch export.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VoraExportFrameSheet(
    spec: FrameSpec,
    onSpecChange: (FrameSpec) -> Unit,
    previewBitmap: Bitmap?,
    frameCaption: String?,
    captionKnown: Boolean,
    exportFormat: ExportFormat,
    batchCount: Int = 1,
    onConfirmExport: (FrameSpec) -> Unit,
    onDismiss: () -> Unit,
    inSheet: Boolean = true,
    defaultEdgeLabel: String? = null,
) {
    val context = LocalContext.current
    val isBatch = batchCount > 1
    val framelessFormat = exportFormat.isHighBitDepth() || exportFormat == ExportFormat.SCENE_LINEAR_TIFF
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val sheetContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .testTag(GrainLayoutTestTags.EXPORT_FRAME_SHEET),
        ) {
            // --- Header ---
            ProvideGrainHudDensity {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 18.dp, end = 10.dp, top = 4.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isBatch) {
                                stringResource(R.string.vora_export_sheet_title_batch, batchCount)
                            } else {
                                stringResource(R.string.vora_export_sheet_title)
                            },
                            color = SpektraBrand.onCanvas,
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = stringResource(
                                R.string.vora_export_dest_summary,
                                stringResource(exportFormat.labelRes),
                            ),
                            color = SpektraBrand.onCanvas.copy(alpha = 0.56f),
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = SpectraIcons.Cancel,
                            contentDescription = stringResource(R.string.lightbox_error_close),
                            tint = SpektraBrand.onCanvas.copy(alpha = 0.72f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // --- Lightweight Framed Preview Card ---
            VoraFramedPreviewStage(
                previewBitmap = previewBitmap,
                spec = if (framelessFormat) FrameSpec.NONE else spec,
                frameCaption = if (framelessFormat) null else frameCaption,
                defaultEdgeLabel = if (framelessFormat) null else defaultEdgeLabel,
                batchCount = batchCount,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )

            Spacer(Modifier.height(12.dp))

            // --- Scrollable Built-in FilmBorder & FrameLook Options ---
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (framelessFormat) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SpektraBrand.cameraRawBadgeBg,
                        border = BorderStroke(0.75.dp, SpektraBrand.cameraAccentAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tool_export_border_high_bit_note),
                            color = SpektraBrand.cameraAccentAmber,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        )
                    }
                }

                // 1. All built-in FilmBorder styles (NONE + 8 built-in styles)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkroomSectionHeading(stringResource(R.string.frame_style))
                    VoraBorderStyleRow(
                        spec = spec,
                        previewBitmap = previewBitmap,
                        onSelect = { style ->
                            GrainHaptics.detentTick(context)
                            onSpecChange(spec.copy(style = style))
                        },
                    )
                }

                // 2. Existing Caption / EXIF switches (paper styles & NONE) OR Strip edge markings
                if (spec.style.isStrip) {
                    VoraStripMarkingControls(
                        spec = spec,
                        defaultEdgeLabel = defaultEdgeLabel,
                        onSpecChange = onSpecChange,
                    )
                } else {
                    VoraCaptionControls(
                        spec = spec,
                        caption = frameCaption,
                        captionKnown = captionKnown,
                        onSpecChange = onSpecChange,
                    )
                }

                // 3. Existing FrameLook details: width, colour, aspect padding
                VoraFrameDetailControls(
                    spec = spec,
                    onSpecChange = onSpecChange,
                )
            }

            // --- Pinned Bottom Action Bar ---
            HorizontalDivider(thickness = 0.6.dp, color = GrainGlassConfig.menuDividerColor)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Surface(
                    onClick = {
                        GrainHaptics.detentTick(context)
                        onConfirmExport(spec)
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = SpektraBrand.cameraAccentAmber,
                    border = BorderStroke(0.75.dp, GrainGlassConfig.edgeOutline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag(GrainLayoutTestTags.EXPORT_FRAME_CONFIRM_BUTTON),
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = SpectraIcons.Export,
                            contentDescription = null,
                            tint = SpektraBrand.onCanvasSelected,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isBatch) {
                                stringResource(R.string.vora_export_action_batch, batchCount)
                            } else {
                                stringResource(R.string.vora_export_action_single)
                            },
                            color = SpektraBrand.onCanvasSelected,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    if (inSheet) {
        VoraSmokedGlassBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
        ) {
            sheetContent()
        }
    } else {
        VoraSmokedGlassSurface(
            tier = VoraSmokedGlassTier.PANEL,
            shape = RoundedCornerShape(
                topStart = VoraSmokedGlassTokens.SheetTopRadius,
                topEnd = VoraSmokedGlassTokens.SheetTopRadius,
            ),
            shadowElevation = 0.dp,
            contentColor = SpektraBrand.onCanvas,
        ) {
            sheetContent()
        }
    }
}

@Composable
private fun VoraFramedPreviewStage(
    previewBitmap: Bitmap?,
    spec: FrameSpec,
    frameCaption: String?,
    defaultEdgeLabel: String? = null,
    batchCount: Int,
    modifier: Modifier = Modifier,
) {
    val framed = rememberFramedPreview(previewBitmap, spec, SHEET_PREVIEW_EDGE, frameCaption, defaultEdgeLabel)
    val bareLeased = previewBitmap?.takeUnless { it.isRecycled }?.let { rememberLeasedImage(it) }
    val displayImage = if (spec.isNone) bareLeased else (framed?.asImageBitmap() ?: bareLeased)

    Box(
        modifier = modifier
            .height(186.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(SpektraBrand.canvasNearBlack)
            .border(0.75.dp, GrainGlassConfig.edgeOutline, RoundedCornerShape(18.dp))
            .testTag(GrainLayoutTestTags.EXPORT_FRAME_PREVIEW),
        contentAlignment = Alignment.Center,
    ) {
        if (displayImage != null) {
            Image(
                bitmap = displayImage,
                contentDescription = stringResource(
                    R.string.tool_export_border_preview_cd,
                    stringResource(spec.style.labelRes),
                ),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
            )
        }

        // Top-start batch preview pill ("第 1 / N 张预览")
        if (batchCount > 1) {
            ProvideGrainHudDensity {
                VoraSmokedGlassSurface(
                    tier = VoraSmokedGlassTier.CAPSULE,
                    shape = CircleShape,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.vora_export_preview_batch_badge, batchCount),
                        color = SpektraBrand.onCanvas.copy(alpha = 0.88f),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // Bottom-end active style tag
        ProvideGrainHudDensity {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.CAPSULE,
                shape = CircleShape,
                accentRimColor = if (spec.isNone) null else SpektraBrand.cameraAccentAmber,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp),
            ) {
                Text(
                    text = stringResource(spec.style.labelRes),
                    color = if (spec.isNone) {
                        SpektraBrand.onCanvas.copy(alpha = 0.78f)
                    } else {
                        SpektraBrand.cameraAccentAmber
                    },
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun VoraBorderStyleRow(
    spec: FrameSpec,
    previewBitmap: Bitmap?,
    onSelect: (FilmBorder) -> Unit,
) {
    ProvideGrainHudDensity {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilmBorder.entries.forEach { style ->
                val thumbSpec = FrameSpec(style, spec.look.copy(aspect = FrameAspect.ORIGINAL))
                val thumb = rememberFramedPreview(previewBitmap, thumbSpec, SHEET_STYLE_THUMB_EDGE)
                val selected = style == spec.style
                val label = stringResource(style.labelRes)
                Column(
                    modifier = Modifier
                        .width(74.dp)
                        .then(
                            if (selected) {
                                Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(SpektraBrand.cameraRawBadgeBg)
                                    .border(1.dp, SpektraBrand.cameraAccentAmber, RoundedCornerShape(14.dp))
                            } else {
                                Modifier.voraSmokedGlass(
                                    tier = VoraSmokedGlassTier.INSET_CARD,
                                    shape = RoundedCornerShape(14.dp),
                                )
                            },
                        )
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelect(style) },
                        )
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .testTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${style.name}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(SpektraBrand.canvasNearBlack),
                        contentAlignment = Alignment.Center,
                    ) {
                        val shown = if (style == FilmBorder.NONE) {
                            previewBitmap?.takeUnless { it.isRecycled }?.let { rememberLeasedImage(it) }
                        } else {
                            thumb?.asImageBitmap()
                        }
                        if (shown != null) {
                            Image(
                                bitmap = shown,
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(3.dp),
                            )
                        }
                    }
                    Text(
                        text = label,
                        color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.82f),
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        lineHeight = 13.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun VoraCaptionControls(
    spec: FrameSpec,
    caption: String?,
    captionKnown: Boolean,
    onSpecChange: (FrameSpec) -> Unit,
) {
    val context = LocalContext.current
    val look = spec.look
    fun update(next: FrameLook) = onSpecChange(spec.copy(look = next))

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DarkroomSectionHeading(stringResource(R.string.frame_caption))
        ProvideGrainHudDensity {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                CaptionKind.entries.forEach { kind ->
                    DarkroomChoicePill(
                        label = stringResource(kind.labelRes),
                        selected = look.caption == kind,
                        onClick = {
                            GrainHaptics.detentTick(context)
                            update(look.copy(caption = kind))
                        },
                    )
                }
            }
        }

        if (look.caption == CaptionKind.CUSTOM) {
            DarkroomTextField(
                value = look.captionText,
                onValueChange = { raw ->
                    update(look.copy(captionText = raw.replace('\n', ' ').take(FrameLook.CAPTION_MAX)))
                },
                label = stringResource(R.string.frame_caption_text),
                placeholder = null,
                supportingText = "${look.captionText.length} / ${FrameLook.CAPTION_MAX}",
            )
        }

        if (look.hasCaption) {
            if (captionKnown && caption == null && look.caption != CaptionKind.CUSTOM) {
                Text(
                    text = stringResource(R.string.frame_caption_missing),
                    color = SpektraBrand.cameraAccentAmber.copy(alpha = 0.85f),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
            ProvideGrainHudDensity {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    CaptionFont.entries.forEach { font ->
                        DarkroomChoicePill(
                            label = stringResource(font.labelRes),
                            selected = look.captionFont == font,
                            onClick = {
                                GrainHaptics.detentTick(context)
                                update(look.copy(captionFont = font))
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VoraStripMarkingControls(
    spec: FrameSpec,
    defaultEdgeLabel: String? = null,
    onSpecChange: (FrameSpec) -> Unit,
) {
    val context = LocalContext.current
    val look = spec.look
    fun update(next: FrameLook) = onSpecChange(spec.copy(look = next))

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DarkroomSectionHeading(stringResource(R.string.frame_markings))
        VoraSmokedGlassSurface(
            tier = VoraSmokedGlassTier.INSET_CARD,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable {
                    GrainHaptics.detentTick(context)
                    update(look.copy(edgeMarkings = !look.edgeMarkings))
                },
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 13.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.frame_markings_show),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.92f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
                Switch(
                    checked = look.edgeMarkings,
                    onCheckedChange = { checked ->
                        GrainHaptics.detentTick(context)
                        update(look.copy(edgeMarkings = checked))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SpektraBrand.onCanvasSelected,
                        checkedTrackColor = SpektraBrand.cameraAccentAmber,
                        uncheckedThumbColor = SpektraBrand.onCanvas.copy(alpha = 0.7f),
                        uncheckedTrackColor = SpektraBrand.lightboxSurface,
                        uncheckedBorderColor = SpektraBrand.lightboxBorder,
                    ),
                )
            }
        }

        if (look.edgeMarkings) {
            DarkroomTextField(
                value = look.edgeLabel,
                onValueChange = { raw ->
                    val typed = raw.uppercase(Locale.ROOT).filter { it in ' '..'~' }.trimStart()
                    update(look.copy(edgeLabel = typed.take(FrameLook.EDGE_LABEL_MAX)))
                },
                label = stringResource(R.string.frame_markings_label),
                placeholder = defaultEdgeLabel ?: FilmBorderGeometry.EDGE_LABEL,
                supportingText = null,
            )

            // Frame number slider (0 = automatic from photo, 1..99 = fixed)
            val currentNumber = look.frameNumber ?: 0
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.frame_number),
                        color = SpektraBrand.onCanvas.copy(alpha = 0.72f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = if (currentNumber == 0) {
                            stringResource(R.string.vora_export_frame_number_auto)
                        } else {
                            "${currentNumber}A"
                        },
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Slider(
                    value = currentNumber.toFloat(),
                    onValueChange = { v ->
                        val n = v.roundToInt()
                        update(look.copy(frameNumber = n.takeIf { it in FrameLook.FRAME_NUMBER_RANGE }))
                    },
                    valueRange = 0f..FrameLook.FRAME_NUMBER_RANGE.last.toFloat(),
                    colors = darkroomSliderColors(),
                )
                Text(
                    text = stringResource(R.string.frame_number_note),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.48f),
                    fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun VoraFrameDetailControls(
    spec: FrameSpec,
    onSpecChange: (FrameSpec) -> Unit,
) {
    val context = LocalContext.current
    val style = spec.style
    val look = spec.look
    fun update(next: FrameLook) = onSpecChange(spec.copy(look = next))

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Width slider for paper margin styles
        if (style.takesWidth) {
            val defaultPercent = FilmBorderGeometry.defaultWidth(style) * 100f
            val currentPercent = (look.width ?: FilmBorderGeometry.defaultWidth(style)) * 100f
            val range = FrameLook.WIDTH_RANGE
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    DarkroomSectionHeading(stringResource(R.string.frame_width))
                    Text(
                        text = String.format(Locale.US, "%.1f%%", currentPercent),
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Slider(
                    value = currentPercent,
                    onValueChange = { rawPct ->
                        val snapped = (rawPct * 2f).roundToInt() / 2f
                        val w = if (abs(snapped - defaultPercent) < 0.05f) null else snapped / 100f
                        update(look.copy(width = w))
                    },
                    valueRange = (range.start * 100f)..(range.endInclusive * 100f),
                    colors = darkroomSliderColors(),
                )
            }
        }

        // Frame colour swatches + chips
        if (style.takesColor || look.aspect != FrameAspect.ORIGINAL) {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                DarkroomSectionHeading(stringResource(R.string.frame_color))
                if (!style.takesColor) {
                    Text(
                        text = stringResource(R.string.frame_strip_color_note),
                        color = SpektraBrand.onCanvas.copy(alpha = 0.52f),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                    )
                }
                ProvideGrainHudDensity {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FrameColor.entries.forEach { color ->
                            val isSelected = look.color == color
                            val label = stringResource(color.labelRes)
                            val argb = color.argb
                            if (argb != null) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .border(
                                            width = if (isSelected) 2.dp else 0.75.dp,
                                            color = if (isSelected) SpektraBrand.cameraAccentAmber else GrainGlassConfig.edgeOutline,
                                            shape = CircleShape,
                                        )
                                        .padding(if (isSelected) 4.dp else 2.dp)
                                        .clip(CircleShape)
                                        .background(Color(argb))
                                        .selectable(
                                            selected = isSelected,
                                            role = Role.RadioButton,
                                            onClick = {
                                                GrainHaptics.detentTick(context)
                                                update(look.copy(color = color))
                                            },
                                        )
                                        .semantics { contentDescription = label },
                                )
                            } else {
                                DarkroomChoicePill(
                                    label = label,
                                    selected = isSelected,
                                    onClick = {
                                        GrainHaptics.detentTick(context)
                                        update(look.copy(color = color))
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Aspect padding selector
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            DarkroomSectionHeading(stringResource(R.string.frame_aspect))
            ProvideGrainHudDensity {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    FrameAspect.entries.forEach { aspect ->
                        DarkroomChoicePill(
                            label = stringResource(aspect.labelRes),
                            selected = look.aspect == aspect,
                            onClick = {
                                GrainHaptics.detentTick(context)
                                update(look.copy(aspect = aspect))
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DarkroomSectionHeading(text: String) {
    Text(
        text = text,
        color = SpektraBrand.onCanvas.copy(alpha = 0.64f),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun DarkroomChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = if (selected) SpektraBrand.cameraRawBadgeBg else SpektraBrand.lightboxSurfaceRaised.copy(alpha = 0.72f),
        border = BorderStroke(
            width = if (selected) 1.dp else 0.5.dp,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.lightboxBorder,
        ),
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(11.dp))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.86f),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DarkroomTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String?,
    supportingText: String?,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = placeholder?.let { { Text(it, color = SpektraBrand.onCanvas.copy(alpha = 0.36f)) } },
        supportingText = supportingText?.let { { Text(it, color = SpektraBrand.onCanvas.copy(alpha = 0.48f)) } },
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = SpektraBrand.onCanvas,
            unfocusedTextColor = SpektraBrand.onCanvas,
            cursorColor = SpektraBrand.cameraAccentAmber,
            focusedBorderColor = SpektraBrand.cameraAccentAmber,
            unfocusedBorderColor = SpektraBrand.lightboxBorder,
            focusedLabelColor = SpektraBrand.cameraAccentAmber,
            unfocusedLabelColor = SpektraBrand.onCanvas.copy(alpha = 0.56f),
            focusedContainerColor = SpektraBrand.lightboxSurfaceRaised.copy(alpha = 0.55f),
            unfocusedContainerColor = SpektraBrand.lightboxSurfaceRaised.copy(alpha = 0.40f),
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun darkroomSliderColors() = SliderDefaults.colors(
    thumbColor = SpektraBrand.cameraAccentAmber,
    activeTrackColor = SpektraBrand.cameraAccentAmber,
    inactiveTrackColor = SpektraBrand.onCanvas.copy(alpha = 0.16f),
)
