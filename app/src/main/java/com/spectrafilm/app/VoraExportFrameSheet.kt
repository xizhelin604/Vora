/*
 * Spektrafilm for Android — Vora darkroom Watermark & Paper-Frame export sheet. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Shared pre-export bottom sheet invoked from both:
 *   1. Darkroom Editor top-bar Export button (single photo -> `导出`)
 *   2. Lightbox multi-select bottom bar `导出` (batch -> `批量导出 (N 张)`)
 *
 * Features:
 *   - 5 grouped categories × 9 curated templates (+ No Watermark option), each card rendered
 *     asynchronously from ONE shared 420px-short-edge thumbnail and ONE cached 120px palette /
 *     luminance analysis (zero jank, zero full-res scanning).
 *   - 14 multi-select field chips with live overflow feedback (`空间不足未显示`), never silently
 *     dropping fields.
 *   - Contextual quick inputs for Signature, offline manual Location, and optional D1 6×6 / 6×7
 *     export-only center crop.
 *   - Single layout truth ([WatermarkLayoutEngine.layout]) shared verbatim with full-res export.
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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spectrafilm.app.camera.CaptureFilmRoll
import com.spectrafilm.app.watermark.A4AspectCrop
import com.spectrafilm.app.watermark.D1AspectCrop
import com.spectrafilm.app.watermark.FestiveContext
import com.spectrafilm.app.watermark.FestiveDate
import com.spectrafilm.app.watermark.FestiveWatermarkCalendar
import com.spectrafilm.app.watermark.WatermarkCategory
import com.spectrafilm.app.watermark.WatermarkColorAnalyzer
import com.spectrafilm.app.watermark.WatermarkConfig
import com.spectrafilm.app.watermark.WatermarkField
import com.spectrafilm.app.watermark.WatermarkLayout
import com.spectrafilm.app.watermark.WatermarkMetadataFormatter
import com.spectrafilm.app.watermark.WatermarkPaletteTokens
import com.spectrafilm.app.watermark.WatermarkPhotoAnalysis
import com.spectrafilm.app.watermark.WatermarkPhotoMetadata
import com.spectrafilm.app.watermark.WatermarkPreviewCache
import com.spectrafilm.app.watermark.WatermarkRenderResult
import com.spectrafilm.app.watermark.WatermarkRenderer
import com.spectrafilm.app.watermark.WatermarkTemplateId
import com.spectrafilm.app.watermark.WatermarkTextColorOption
import kotlinx.coroutines.withContext

/**
 * Persistence and bitmap framing helpers shared between Editor and Lightbox exports.
 * Pure against [SettingsStore] so unit tests can verify last-used watermark/frame memory directly.
 */
internal object VoraExportFramePrefs {
    fun readLastFrame(store: SettingsStore): FrameSpec =
        FrameSpec(style = store.exportBorder, look = store.exportFrame)

    fun saveLastFrame(store: SettingsStore, spec: FrameSpec) {
        store.exportBorder = spec.style
        store.exportFrame = spec.look
    }

    fun readLastWatermark(store: SettingsStore): WatermarkConfig = store.watermarkConfig

    fun saveLastWatermark(store: SettingsStore, config: WatermarkConfig) {
        store.watermarkConfig = config
    }

    /** Legacy [FilmBorder] framing helper preserved for Pro-mode compatibility. */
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

    /** Applies Vora watermark [config] around/onto [photo] without recycling [photo]. */
    fun applyWatermark(
        context: android.content.Context?,
        photo: Bitmap,
        config: WatermarkConfig,
        metadata: WatermarkPhotoMetadata,
        analysisCacheKey: String? = null,
    ): Pair<Bitmap, WatermarkLayout?> {
        if (config.isNone) return photo to null
        val rendered = WatermarkRenderer.render(
            context = context,
            photo = photo,
            config = config,
            metadata = metadata,
            analysisCacheKey = analysisCacheKey,
        ) ?: return photo to null
        return rendered.bitmap to rendered.layout
    }
}

/**
 * Reads authentic EXIF + Sidecar camera metadata, film stock display name, and genuine Lightbox
 * sequence number (never fabricated) for the watermark picker preview.
 */
@Composable
internal fun rememberVoraWatermarkMetadata(
    sourceUri: Uri?,
    filmProfile: String,
    sidecarMetadata: SourceCameraMetadata? = null,
    presetId: String = "",
    lightboxRecordId: String? = null,
): WatermarkPhotoMetadata {
    val context = LocalContext.current
    val dispatchers = rememberAppDispatchers()
    val stockName = remember(filmProfile, presetId) {
        GrainFilmLibrary.exportWatermarkStockName(context.applicationContext, filmProfile, presetId)
    }
    val metadata by produceState(
        initialValue = WatermarkPhotoMetadata(filmName = stockName),
        sourceUri,
        stockName,
        sidecarMetadata,
        lightboxRecordId,
    ) {
        value = withContext(dispatchers.io) {
            val savedMeta = sidecarMetadata?.takeUnless { it.isEmpty }
            val overrideOptical = savedMeta != null && !GrainScaleNormalizer.isExternalCameraSource(savedMeta)
            val tags = if (sourceUri != null) {
                readSourceExif(
                    ctx = context.applicationContext,
                    sourceUri = sourceUri,
                    keepGps = false,
                    sidecarMetadata = savedMeta,
                    overrideOpticalTags = overrideOptical,
                ).tags
            } else {
                savedMeta?.toExifTags().orEmpty()
            }
            val rollFrameNum = when {
                !lightboxRecordId.isNullOrBlank() ->
                    CaptureFilmRoll.frameNumberForId(context.applicationContext, lightboxRecordId)
                sourceUri != null ->
                    CaptureFilmRoll.frameNumberForSourceUri(context.applicationContext, sourceUri.toString())
                else -> null
            }
            WatermarkMetadataFormatter.fromExifTags(
                tags = tags,
                filmName = stockName,
                lightboxFrameNumber = rollFrameNum,
            )
        }
    }
    return metadata
}

/**
 * Shared prepared preview asset for the picker: ONE downscaled 420px-short-edge thumbnail and
 * ONE cached 120px palette/luminance analysis reused across the stage and all 9 style cards.
 */
private data class SharedPickerPreviewSource(
    val key: String,
    val thumb: Bitmap,
    val analysis: WatermarkPhotoAnalysis,
)

@Composable
private fun rememberSharedPickerPreviewSource(
    previewBitmap: Bitmap?,
    analysisCacheKey: String? = null,
): SharedPickerPreviewSource? {
    val dispatchers = rememberAppDispatchers()
    var prepared by remember { mutableStateOf<SharedPickerPreviewSource?>(null) }

    LaunchedEffect(previewBitmap, analysisCacheKey) {
        val next = withContext(dispatchers.default) {
            val src = previewBitmap ?: return@withContext null
            acquirePreviewLease(src)?.use { lease ->
                val bmp = lease.value
                if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return@use null
                val key = "${System.identityHashCode(bmp)}_${bmp.width}x${bmp.height}_${bmp.generationId}"
                val thumb = WatermarkRenderer.createSharedPickerThumb(
                    source = bmp,
                    targetShortEdgePx = WatermarkRenderer.PICKER_SHARED_SHORT_EDGE_PX,
                )
                val analysis = WatermarkColorAnalyzer.analyzeBitmap(thumb, cacheKey = key)
                if (!analysisCacheKey.isNullOrBlank()) {
                    // Mirror latest preview analysis under the export cache key so preview and
                    // full-resolution export always use the exact same sampled text ink colour.
                    WatermarkColorAnalyzer.putCached(analysisCacheKey, analysis)
                }
                SharedPickerPreviewSource(key = key, thumb = thumb, analysis = analysis)
            }
        }
        val old = prepared
        prepared = next
        if (old != null && old.thumb !== next?.thumb && old.thumb !== previewBitmap && !old.thumb.isRecycled) {
            old.thumb.recycle()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val current = prepared
            if (current != null && current.thumb !== previewBitmap && !current.thumb.isRecycled) {
                current.thumb.recycle()
            }
        }
    }
    return prepared
}

@Composable
private fun rememberRenderedWatermarkCard(
    source: SharedPickerPreviewSource?,
    config: WatermarkConfig,
    metadata: WatermarkPhotoMetadata,
    festiveContext: FestiveContext = FestiveWatermarkCalendar.resolveForRendering(),
): WatermarkRenderResult? {
    val context = LocalContext.current
    val dispatchers = rememberAppDispatchers()
    val cacheKey = remember(source?.key, config, metadata, festiveContext) {
        if (source == null || config.isNone) null
        else buildString {
            append(source.key).append('|').append(config.cacheKey()).append('|').append(metadata.cacheKey())
            if (config.templateId.isFestive) append('|').append(festiveContext.cacheKey())
        }
    }
    var result by remember(cacheKey) {
        mutableStateOf(cacheKey?.let(WatermarkPreviewCache::get))
    }
    LaunchedEffect(source, config, metadata, festiveContext, cacheKey) {
        if (source == null || config.isNone || cacheKey == null) {
            result = null
            return@LaunchedEffect
        }
        WatermarkPreviewCache.get(cacheKey)?.let { cached ->
            result = cached
            return@LaunchedEffect
        }
        val rendered = withContext(dispatchers.default) {
            if (source.thumb.isRecycled) return@withContext null
            runCatching {
                WatermarkRenderer.render(
                    context = context.applicationContext,
                    photo = source.thumb,
                    config = config,
                    metadata = metadata,
                    analysisCacheKey = source.key,
                    precomputedAnalysis = source.analysis,
                    festiveContext = festiveContext,
                )
            }.getOrNull()
        }
        if (rendered != null) {
            WatermarkPreviewCache.put(cacheKey, rendered)
        }
        result = rendered
    }
    return result
}

/**
 * Darkroom smoked-glass watermark & paper-frame confirmation sheet for single-photo and batch export.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun VoraExportFrameSheet(
    config: WatermarkConfig,
    onConfigChange: (WatermarkConfig) -> Unit,
    previewBitmap: Bitmap?,
    photoMetadata: WatermarkPhotoMetadata,
    exportFormat: ExportFormat,
    batchCount: Int = 1,
    onConfirmExport: (WatermarkConfig) -> Unit,
    onDismiss: () -> Unit,
    inSheet: Boolean = true,
    confirmLabelOverride: String? = null,
    analysisCacheKey: String? = null,
    alwaysShowFestive: Boolean = false,
    festiveDate: FestiveDate = FestiveDate.today(),
) {
    val context = LocalContext.current
    val isBatch = batchCount > 1
    val framelessFormat = exportFormat.isHighBitDepth() || exportFormat == ExportFormat.SCENE_LINEAR_TIFF
    val effectiveConfig = if (framelessFormat) WatermarkConfig.NONE else config
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val pickerFestiveContext = remember(festiveDate, alwaysShowFestive) {
        FestiveWatermarkCalendar.resolveForPicker(festiveDate, alwaysShowFestive)
    }
    val renderFestiveContext = remember(festiveDate) {
        FestiveWatermarkCalendar.resolveForRendering(festiveDate)
    }

    val sharedSource = rememberSharedPickerPreviewSource(previewBitmap, analysisCacheKey)
    val activeRender = rememberRenderedWatermarkCard(
        source = sharedSource,
        config = effectiveConfig,
        metadata = photoMetadata,
        festiveContext = renderFestiveContext,
    )
    val omittedFields = activeRender?.layout?.omittedFields.orEmpty()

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

            // --- Live Watermark Preview Stage ---
            VoraWatermarkPreviewStage(
                sharedSource = sharedSource,
                previewBitmap = previewBitmap,
                rendered = activeRender,
                config = effectiveConfig,
                batchCount = batchCount,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )

            Spacer(Modifier.height(10.dp))

            // --- Scrollable 5-Category Grouped Style Cards + Field Chips + Contextual Inputs ---
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                VoraWatermarkPickerBody(
                    config = config,
                    onConfigChange = onConfigChange,
                    sharedSource = sharedSource,
                    previewBitmap = previewBitmap,
                    photoMetadata = photoMetadata,
                    omittedFields = omittedFields,
                    framelessFormat = framelessFormat,
                    showFestiveGroup = pickerFestiveContext != null,
                    festiveContext = renderFestiveContext,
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
                        onConfirmExport(config)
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
                        if (confirmLabelOverride == null) {
                            Icon(
                                imageVector = SpectraIcons.Export,
                                contentDescription = null,
                                tint = SpektraBrand.onCanvasSelected,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text = confirmLabelOverride ?: if (isBatch) {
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
private fun VoraWatermarkPreviewStage(
    sharedSource: SharedPickerPreviewSource?,
    previewBitmap: Bitmap?,
    rendered: WatermarkRenderResult?,
    config: WatermarkConfig,
    batchCount: Int,
    modifier: Modifier = Modifier,
) {
    val fallbackImage = sharedSource?.thumb?.takeUnless { it.isRecycled }?.asImageBitmap()
        ?: previewBitmap?.takeUnless { it.isRecycled }?.let { rememberLeasedImage(it) }
    val displayImage = if (config.isNone) {
        fallbackImage
    } else {
        rendered?.bitmap?.takeUnless { it.isRecycled }?.asImageBitmap() ?: fallbackImage
    }

    Box(
        modifier = modifier
            .height(192.dp)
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
                    stringResource(config.templateId.labelRes),
                ),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(12.dp),
            )
        }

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

        ProvideGrainHudDensity {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.CAPSULE,
                shape = CircleShape,
                accentRimColor = if (config.isNone) null else SpektraBrand.cameraAccentAmber,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp),
            ) {
                Text(
                    text = stringResource(config.templateId.labelRes),
                    color = if (config.isNone) {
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
private fun WatermarkCategoryGroupSection(
    category: WatermarkCategory,
    templates: List<WatermarkTemplateId>,
    selectedTemplate: WatermarkTemplateId,
    baseConfig: WatermarkConfig,
    sharedSource: SharedPickerPreviewSource?,
    previewBitmap: Bitmap?,
    metadata: WatermarkPhotoMetadata,
    festiveContext: FestiveContext,
    onSelectTemplate: (WatermarkTemplateId) -> Unit,
) {
    Column(
        modifier = Modifier.testTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}group_${category.name}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DarkroomSectionHeading(stringResource(category.labelRes))
        ProvideGrainHudDensity {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                templates.forEach { tpl ->
                    val cardConfig = remember(baseConfig, tpl) { baseConfig.forPreviewCard(tpl) }
                    val cardRender = rememberRenderedWatermarkCard(
                        source = sharedSource,
                        config = cardConfig,
                        metadata = metadata,
                        festiveContext = festiveContext,
                    )
                    val selected = tpl == selectedTemplate
                    WatermarkTemplateCard(
                        templateId = tpl,
                        selected = selected,
                        renderedBitmap = cardRender?.bitmap,
                        fallbackBitmap = sharedSource?.thumb ?: previewBitmap,
                        onClick = { onSelectTemplate(tpl) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WatermarkTemplateCard(
    templateId: WatermarkTemplateId,
    selected: Boolean,
    renderedBitmap: Bitmap?,
    fallbackBitmap: Bitmap?,
    onClick: () -> Unit,
) {
    val label = stringResource(templateId.labelRes)
    val shown = renderedBitmap?.takeUnless { it.isRecycled }?.asImageBitmap()
        ?: fallbackBitmap?.takeUnless { it.isRecycled }?.asImageBitmap()

    Column(
        modifier = Modifier
            .width(126.dp)
            .then(
                if (selected) {
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(SpektraBrand.cameraRawBadgeBg)
                        .border(1.2.dp, SpektraBrand.cameraAccentAmber, RoundedCornerShape(14.dp))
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
                onClick = onClick,
            )
            .padding(6.dp)
            .testTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${templateId.name}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .clip(RoundedCornerShape(9.dp))
                .background(SpektraBrand.canvasNearBlack),
            contentAlignment = Alignment.Center,
        ) {
            if (shown != null) {
                Image(
                    bitmap = shown,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(4.dp),
                )
            }
            if (selected) {
                Text(
                    text = stringResource(R.string.watermark_badge_in_use),
                    color = SpektraBrand.onCanvasSelected,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .clip(CircleShape)
                        .background(SpektraBrand.cameraAccentAmber)
                        .padding(horizontal = 6.dp, vertical = 1.5.dp),
                )
            }
        }
        Text(
            text = label,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.86f),
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun WatermarkFieldChip(
    field: WatermarkField,
    checked: Boolean,
    omitted: Boolean,
    inactive: Boolean,
    inactiveBadgeRes: Int?,
    onToggle: () -> Unit,
) {
    val bg = when {
        omitted -> SpektraBrand.lightboxSurface.copy(alpha = 0.55f)
        inactive -> SpektraBrand.lightboxSurface.copy(alpha = 0.58f)
        checked -> SpektraBrand.cameraRawBadgeBg
        else -> SpektraBrand.lightboxSurface
    }
    val borderColor = when {
        omitted -> SpektraBrand.onCanvas.copy(alpha = 0.22f)
        inactive -> SpektraBrand.onCanvas.copy(alpha = 0.20f)
        checked -> SpektraBrand.cameraAccentAmber
        else -> SpektraBrand.lightboxBorder
    }
    val textColor = when {
        omitted -> SpektraBrand.onCanvas.copy(alpha = 0.44f)
        inactive -> SpektraBrand.onCanvas.copy(alpha = 0.42f)
        checked -> SpektraBrand.cameraAccentAmber
        else -> SpektraBrand.onCanvas.copy(alpha = 0.80f)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(if (checked && !omitted && !inactive) 1.dp else 0.75.dp, borderColor),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .testTag("${GrainLayoutTestTags.EXPORT_WATERMARK_FIELD_PREFIX}${field.name}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(field.labelRes),
                color = textColor,
                fontSize = 12.sp,
                fontWeight = if (checked && !omitted && !inactive) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
            )
            if (omitted) {
                Text(
                    text = stringResource(R.string.watermark_field_omitted_badge),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.46f),
                    fontSize = 9.5.sp,
                    maxLines = 1,
                )
            } else if (inactiveBadgeRes != null) {
                Text(
                    text = stringResource(inactiveBadgeRes),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.38f),
                    fontSize = 9.5.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun WatermarkTextColorPickerRow(
    selectedColor: WatermarkTextColorOption,
    sampledArgb: Int,
    onSelectColor: (WatermarkTextColorOption) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DarkroomSectionHeading(stringResource(R.string.watermark_section_text_color))
        ProvideGrainHudDensity {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WatermarkTextColorOption.entries.forEach { option ->
                    val selected = option == selectedColor
                    val swatchArgb = option.fixedArgb ?: sampledArgb
                    val isSampled = option == WatermarkTextColorOption.PHOTO_SAMPLED
                    val label = stringResource(option.labelRes)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { onSelectColor(option) },
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("${GrainLayoutTestTags.EXPORT_WATERMARK_COLOR_PREFIX}${option.name}"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .then(
                                    if (selected) {
                                        Modifier.border(1.8.dp, SpektraBrand.cameraAccentAmber, CircleShape)
                                    } else {
                                        Modifier.border(0.8.dp, SpektraBrand.onCanvas.copy(alpha = 0.24f), CircleShape)
                                    },
                                )
                                .padding(3.dp)
                                .clip(CircleShape)
                                .background(Color(swatchArgb)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isSampled) {
                                Icon(
                                    imageVector = SpectraIcons.Eyedropper,
                                    contentDescription = null,
                                    tint = Color(WatermarkPaletteTokens.PAPER_WHITE),
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        Text(
                            text = label,
                            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.72f),
                            fontSize = 10.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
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
        color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.5.sp,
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
    Box(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(SpektraBrand.cameraRawBadgeBg)
                        .border(1.dp, SpektraBrand.cameraAccentAmber, RoundedCornerShape(10.dp))
                } else {
                    Modifier.voraSmokedGlass(
                        tier = VoraSmokedGlassTier.INSET_CARD,
                        shape = RoundedCornerShape(10.dp),
                    )
                },
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.80f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
        singleLine = true,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = placeholder?.let { p -> { Text(p, fontSize = 13.sp, color = SpektraBrand.onCanvas.copy(alpha = 0.35f)) } },
        supportingText = supportingText?.let { s -> { Text(s, fontSize = 10.5.sp, color = SpektraBrand.onCanvas.copy(alpha = 0.48f)) } },
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = SpektraBrand.onCanvas,
            unfocusedTextColor = SpektraBrand.onCanvas.copy(alpha = 0.9f),
            focusedBorderColor = SpektraBrand.cameraAccentAmber,
            unfocusedBorderColor = SpektraBrand.lightboxBorder,
            focusedLabelColor = SpektraBrand.cameraAccentAmber,
            unfocusedLabelColor = SpektraBrand.onCanvas.copy(alpha = 0.6f),
            cursorColor = SpektraBrand.cameraAccentAmber,
            focusedContainerColor = SpektraBrand.lightboxSurface,
            unfocusedContainerColor = SpektraBrand.lightboxSurface.copy(alpha = 0.7f),
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Shared 5-category / 9-style + 14-field chip picker body used by both [VoraExportFrameSheet]
 * (Simple mode, Lightbox batch, and Pro ExportSheet modal) and [VoraWatermarkInlineControls]
 * (Pro-mode bottom rail Frame tab).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoraWatermarkPickerBody(
    config: WatermarkConfig,
    onConfigChange: (WatermarkConfig) -> Unit,
    sharedSource: SharedPickerPreviewSource?,
    previewBitmap: Bitmap?,
    photoMetadata: WatermarkPhotoMetadata,
    omittedFields: Set<WatermarkField>,
    framelessFormat: Boolean,
    showFestiveGroup: Boolean,
    festiveContext: FestiveContext,
) {
    val context = LocalContext.current
    val resources = LocalResources.current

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

    // Quick "No Watermark" option pill row
    ProvideGrainHudDensity {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val noneSelected = config.isNone
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (noneSelected) SpektraBrand.cameraRawBadgeBg else SpektraBrand.lightboxSurface,
                border = BorderStroke(
                    width = if (noneSelected) 1.dp else 0.75.dp,
                    color = if (noneSelected) SpektraBrand.cameraAccentAmber else SpektraBrand.lightboxBorder,
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .selectable(
                        selected = noneSelected,
                        role = Role.RadioButton,
                        onClick = {
                            GrainHaptics.detentTick(context)
                            onConfigChange(config.withTemplate(WatermarkTemplateId.NONE))
                        },
                    )
                    .testTag("${GrainLayoutTestTags.EXPORT_FRAME_STYLE_PREFIX}${WatermarkTemplateId.NONE.name}"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.watermark_style_none),
                        color = if (noneSelected) SpektraBrand.cameraAccentAmber else SpektraBrand.onCanvas.copy(alpha = 0.82f),
                        fontSize = 12.sp,
                        fontWeight = if (noneSelected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                    if (noneSelected) {
                        Text(
                            text = stringResource(R.string.watermark_badge_in_use),
                            color = SpektraBrand.onCanvasSelected,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(SpektraBrand.cameraAccentAmber)
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                        )
                    }
                }
            }
        }
    }

    // Grouped template categories (Festive Limited sits first during holiday windows or when enabled in Settings).
    val visibleCategories = remember(showFestiveGroup) {
        WatermarkCategory.entries.filter { cat ->
            cat != WatermarkCategory.FESTIVE_LIMITED || showFestiveGroup
        }
    }
    visibleCategories.forEach { category ->
        val templates = remember(category) { WatermarkTemplateId.byCategory(category) }
        WatermarkCategoryGroupSection(
            category = category,
            templates = templates,
            selectedTemplate = config.templateId,
            baseConfig = config,
            sharedSource = sharedSource,
            previewBitmap = previewBitmap,
            metadata = photoMetadata,
            festiveContext = festiveContext,
            onSelectTemplate = { tpl ->
                GrainHaptics.detentTick(context)
                onConfigChange(config.withTemplate(tpl))
            },
        )
    }

    // Multi-select field chips (when a watermark style is active)
    if (!config.isNone) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DarkroomSectionHeading(stringResource(R.string.watermark_section_fields))
            ProvideGrainHudDensity {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    WatermarkField.entries.forEach { field ->
                        val checked = config.isEnabled(field)
                        val omitted = field in omittedFields
                        val paletteInactive = field == WatermarkField.PALETTE && !config.templateId.usesPalette
                        val polaroidInactive = config.templateId.isPolaroid && field !in WatermarkField.A4_SUPPORTED_FIELDS
                        val festiveInactive = config.templateId.isFestive && field !in WatermarkField.FESTIVE_SUPPORTED_FIELDS
                        val inactive = paletteInactive || polaroidInactive || festiveInactive
                        val inactiveBadgeRes = when {
                            festiveInactive && checked -> R.string.watermark_field_festive_hidden_badge
                            paletteInactive -> R.string.watermark_field_palette_only_b
                            polaroidInactive && checked -> R.string.watermark_field_polaroid_hidden_badge
                            else -> null
                        }
                        WatermarkFieldChip(
                            field = field,
                            checked = checked,
                            omitted = omitted,
                            inactive = inactive,
                            inactiveBadgeRes = inactiveBadgeRes,
                            onToggle = {
                                GrainHaptics.detentTick(context)
                                onConfigChange(config.toggleField(field))
                            },
                        )
                    }
                }
            }

            if (config.templateId.isPolaroid) {
                Text(
                    text = stringResource(R.string.watermark_a4_fields_hint),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.50f),
                    fontSize = 11.sp,
                    lineHeight = 15.5.sp,
                    modifier = Modifier.testTag(GrainLayoutTestTags.EXPORT_WATERMARK_A4_HINT),
                )
            }

            if (config.templateId.isFestive) {
                Text(
                    text = stringResource(R.string.watermark_f_fields_hint),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.50f),
                    fontSize = 11.sp,
                    lineHeight = 15.5.sp,
                    modifier = Modifier.testTag(GrainLayoutTestTags.EXPORT_WATERMARK_FESTIVE_HINT),
                )
            }

            if (omittedFields.isNotEmpty()) {
                val omittedNames = omittedFields.joinToString("、") { field ->
                    resources.getString(field.labelRes)
                }
                Text(
                    text = stringResource(R.string.watermark_field_omitted_hint, omittedNames),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.54f),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.testTag(GrainLayoutTestTags.EXPORT_WATERMARK_OMITTED_HINT),
                )
            }
        }

        // Primary text ink colour picker (Class A / B / C white-border templates only; hidden on D1 & E).
        if (config.templateId.supportsTextColorPicker) {
            WatermarkTextColorPickerRow(
                selectedColor = config.textColor,
                sampledArgb = sharedSource?.analysis?.sampledTextColor ?: WatermarkPaletteTokens.INK_PRIMARY,
                onSelectColor = { nextColor ->
                    GrainHaptics.detentTick(context)
                    onConfigChange(config.copy(textColor = nextColor))
                },
            )
        }

        // Contextual quick input: Signature (C1, A4 Polaroid, or when Signature field is toggled on; hidden on F-class)
        if (!config.templateId.isFestive && (
                config.templateId == WatermarkTemplateId.C1_SIGNATURE_CENTER ||
                    config.templateId == WatermarkTemplateId.A4_POLAROID ||
                    config.isEnabled(WatermarkField.SIGNATURE)
                )
        ) {
            DarkroomTextField(
                value = config.signature,
                onValueChange = { raw ->
                    val cleaned = raw.replace('\n', ' ').take(WatermarkConfig.SIGNATURE_MAX_CHARS)
                    val shouldAutoEnable = config.signature.isBlank() &&
                        cleaned.isNotBlank() &&
                        !config.isEnabled(WatermarkField.SIGNATURE)
                    val nextFields = if (shouldAutoEnable) {
                        config.enabledFields + WatermarkField.SIGNATURE
                    } else {
                        config.enabledFields
                    }
                    onConfigChange(config.copy(signature = cleaned, enabledFields = nextFields))
                },
                label = stringResource(R.string.watermark_signature_label),
                placeholder = stringResource(R.string.watermark_signature_placeholder),
                supportingText = "${config.signature.length} / ${WatermarkConfig.SIGNATURE_MAX_CHARS}",
            )
        }

        // Contextual quick input: Manual offline Location (when Location chip is checked & not Polaroid/Festive)
        if (config.isEnabled(WatermarkField.LOCATION) && !config.templateId.isPolaroid && !config.templateId.isFestive) {
            DarkroomTextField(
                value = config.customLocation,
                onValueChange = { raw ->
                    val cleaned = raw.replace('\n', ' ').take(WatermarkConfig.LOCATION_MAX_CHARS)
                    onConfigChange(config.copy(customLocation = cleaned))
                },
                label = stringResource(R.string.watermark_location_label),
                placeholder = photoMetadata.exifLocationText
                    ?: stringResource(R.string.watermark_location_placeholder),
                supportingText = null,
            )
        }

        // Contextual A4 Polaroid explicit export 1:1 crop toggle (independent from D1 crop; never silent)
        if (config.templateId == WatermarkTemplateId.A4_POLAROID) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DarkroomSectionHeading(stringResource(R.string.watermark_d1_crop_title))
                ProvideGrainHudDensity {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        A4AspectCrop.entries.forEach { crop ->
                            DarkroomChoicePill(
                                label = stringResource(crop.labelRes),
                                selected = config.a4Crop == crop,
                                onClick = {
                                    GrainHaptics.detentTick(context)
                                    onConfigChange(config.copy(a4Crop = crop))
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("${GrainLayoutTestTags.EXPORT_WATERMARK_A4_CROP_PREFIX}${crop.name}"),
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.watermark_d1_crop_note),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.48f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }

        // Contextual D1 explicit export aspect crop toggle (default ORIGINAL, never silent)
        if (config.templateId == WatermarkTemplateId.D1_MEDIUM_FORMAT) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                DarkroomSectionHeading(stringResource(R.string.watermark_d1_crop_title))
                ProvideGrainHudDensity {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        D1AspectCrop.entries.forEach { crop ->
                            DarkroomChoicePill(
                                label = stringResource(crop.labelRes),
                                selected = config.d1Crop == crop,
                                onClick = {
                                    GrainHaptics.detentTick(context)
                                    onConfigChange(config.copy(d1Crop = crop))
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("${GrainLayoutTestTags.EXPORT_WATERMARK_D1_CROP_PREFIX}${crop.name}"),
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.watermark_d1_crop_note),
                    color = SpektraBrand.onCanvas.copy(alpha = 0.48f),
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
        }
    }
}

/**
 * Inline 5-category / 9-style watermark controls for Pro-mode's bottom rail `Frame` tab.
 * Shares the exact same picker body, 420px shared preview source, and persisted state.
 */
@Composable
internal fun VoraWatermarkInlineControls(
    config: WatermarkConfig,
    onConfigChange: (WatermarkConfig) -> Unit,
    previewBitmap: Bitmap?,
    photoMetadata: WatermarkPhotoMetadata,
    framelessFormat: Boolean,
    alwaysShowFestive: Boolean = false,
    festiveDate: FestiveDate = FestiveDate.today(),
) {
    val sharedSource = rememberSharedPickerPreviewSource(previewBitmap)
    val effectiveConfig = if (framelessFormat) WatermarkConfig.NONE else config
    val pickerFestiveContext = remember(festiveDate, alwaysShowFestive) {
        FestiveWatermarkCalendar.resolveForPicker(festiveDate, alwaysShowFestive)
    }
    val renderFestiveContext = remember(festiveDate) {
        FestiveWatermarkCalendar.resolveForRendering(festiveDate)
    }
    val activeRender = rememberRenderedWatermarkCard(
        source = sharedSource,
        config = effectiveConfig,
        metadata = photoMetadata,
        festiveContext = renderFestiveContext,
    )
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        VoraWatermarkPickerBody(
            config = config,
            onConfigChange = onConfigChange,
            sharedSource = sharedSource,
            previewBitmap = previewBitmap,
            photoMetadata = photoMetadata,
            omittedFields = activeRender?.layout?.omittedFields.orEmpty(),
            framelessFormat = framelessFormat,
            showFestiveGroup = pickerFestiveContext != null,
            festiveContext = renderFestiveContext,
        )
    }
}

/**
 * Compact smoked-glass watermark entry card embedded in Pro-mode [ExportSheet].
 * Shows a live miniature preview of the active template + active field summary; tapping opens
 * the unified [VoraExportFrameSheet] picker.
 */
@Composable
internal fun VoraWatermarkEntryCard(
    config: WatermarkConfig,
    previewBitmap: Bitmap?,
    photoMetadata: WatermarkPhotoMetadata,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val sharedSource = rememberSharedPickerPreviewSource(previewBitmap)
    val activeRender = rememberRenderedWatermarkCard(sharedSource, config, photoMetadata)
    val thumbImage = if (config.isNone) {
        sharedSource?.thumb?.takeUnless { it.isRecycled }?.asImageBitmap()
    } else {
        activeRender?.bitmap?.takeUnless { it.isRecycled }?.asImageBitmap()
            ?: sharedSource?.thumb?.takeUnless { it.isRecycled }?.asImageBitmap()
    }
    val styleTitle = if (config.isNone) {
        stringResource(R.string.watermark_style_none)
    } else {
        val catLabel = config.templateId.category?.let { resources.getString(it.labelRes) }
        val tplLabel = resources.getString(config.templateId.labelRes)
        if (catLabel != null) "$catLabel · $tplLabel" else tplLabel
    }
    val subtitle = if (config.isNone) {
        stringResource(R.string.watermark_picker_change)
    } else {
        buildList {
            add(resources.getString(R.string.watermark_fields_count, config.enabledFields.size))
            if (config.templateId == WatermarkTemplateId.D1_MEDIUM_FORMAT && config.d1Crop != D1AspectCrop.ORIGINAL) {
                add(resources.getString(config.d1Crop.labelRes))
            }
            if (config.templateId == WatermarkTemplateId.A4_POLAROID && config.a4Crop != A4AspectCrop.ORIGINAL) {
                add(resources.getString(config.a4Crop.labelRes))
            }
        }.joinToString(" · ")
    }

    VoraSmokedGlassSurface(
        tier = VoraSmokedGlassTier.INSET_CARD,
        shape = RoundedCornerShape(14.dp),
        accentRimColor = if (config.isNone) null else SpektraBrand.cameraAccentAmber.copy(alpha = 0.5f),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag(GrainLayoutTestTags.EXPORT_FRAME_PREVIEW),
    ) {
        ProvideGrainHudDensity {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SpektraBrand.canvasNearBlack),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbImage != null) {
                        Image(
                            bitmap = thumbImage,
                            contentDescription = stringResource(
                                R.string.tool_export_border_preview_cd,
                                stringResource(config.templateId.labelRes),
                            ),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(3.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = styleTitle,
                        color = SpektraBrand.onCanvas,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = SpektraBrand.cameraRawBadgeBg,
                    border = BorderStroke(0.75.dp, SpektraBrand.cameraAccentAmber.copy(alpha = 0.55f)),
                ) {
                    Text(
                        text = stringResource(R.string.watermark_picker_change),
                        color = SpektraBrand.cameraAccentAmber,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/** Live full-canvas watermark preview shown in Pro-mode while the bottom rail `Frame` tab is open. */
@Composable
internal fun VoraWatermarkPreviewCanvas(
    preview: Bitmap,
    config: WatermarkConfig,
    photoMetadata: WatermarkPhotoMetadata,
    bottomInset: Dp,
) {
    val context = LocalContext.current
    val dispatchers = rememberAppDispatchers()
    var rendered by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(preview, config, photoMetadata) {
        val next = withContext(dispatchers.default) {
            if (config.isNone) return@withContext null
            acquirePreviewLease(preview)?.use { lease ->
                val bmp = lease.value
                if (bmp.isRecycled) return@use null
                runCatching {
                    WatermarkRenderer.render(
                        context = context.applicationContext,
                        photo = bmp,
                        config = config,
                        metadata = photoMetadata,
                    )?.bitmap
                }.getOrNull()
            }
        }
        val old = rendered
        rendered = next
        if (old != null && old !== next && old !== preview && !old.isRecycled) {
            old.recycle()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val cur = rendered
            if (cur != null && cur !== preview && !cur.isRecycled) cur.recycle()
        }
    }
    val shown = rendered?.takeUnless { it.isRecycled }?.asImageBitmap() ?: rememberLeasedImage(preview)
    Box(
        Modifier
            .fillMaxSize()
            .background(SpektraBrand.canvasNearBlack)
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomInset + 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (shown != null) {
            Image(
                bitmap = shown,
                contentDescription = stringResource(R.string.frame_preview_cd),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
