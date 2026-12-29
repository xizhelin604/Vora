/*
 * Spektrafilm for Android — Settings screen (Smoked Liquid Glass grouped list). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * App-level settings persisted via AppSettings (DataStore): appearance, camera, export &
 * storage, render defaults, updates & diagnostics, and help & feedback. Stateless over the
 * persisted values: it renders [SettingsUiState] and reports edits as [SettingsAction]s to
 * [SettingsViewModel], which writes them to AppSettings.
 */
package com.spectrafilm.app

import android.os.Build
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.spectrafilm.engine.ColorSpace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Settings UI rendered with the unified Smoked Liquid Glass grouped list system (6 groups):
 * 1. Appearance, 2. Camera, 3. Export & storage, 4. Render defaults, 5. Updates & diagnostics,
 * 6. Help & feedback.
 */
@Composable
internal fun SettingsScreen(
    state: SettingsUiState,
    onAction: (SettingsAction) -> Unit,
    filmGroups: List<DropdownGroup>,
    printGroups: List<DropdownGroup>,
    onShowOnboarding: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onOpenAbout: () -> Unit = {},
    onOpenHowTo: () -> Unit = {},
    onOpenLensCalibration: () -> Unit = {},
    onOpenStorageManagement: () -> Unit = {},
    updateUi: UpdateUiState = UpdateUiState(),
    selectedDetail: SettingsDetail? = null,
    onUpdateAction: (UpdateAction) -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
) {
    val ctx = LocalContext.current
    val scaffoldHost = LocalVoraGlassScaffoldHost.current
    val effectiveScrollState = scaffoldHost?.scrollState ?: scrollState
    val outerPadding = scaffoldHost?.contentPadding ?: PaddingValues(top = 8.dp, bottom = 24.dp)

    val cacheRevision by StorageManager.cacheRevision.collectAsStateWithLifecycle()
    var storageSummaryUsage by remember { mutableStateOf<StorageUsageBreakdown?>(null) }
    LaunchedEffect(ctx, cacheRevision) {
        storageSummaryUsage = withContext(Dispatchers.IO) {
            runCatching { StorageManager.inspectUsage(ctx.applicationContext) }.getOrNull()
        }
    }

    val formatLabels = ExportFormat.entries.associateWith { stringResource(it.labelRes) }

    val opensInBrowser = stringResource(R.string.screen_opens_in_browser)
    val linkSemantics = Modifier.semantics { onClick(label = opensInBrowser, action = null) }

    ProvideVoraDarkGlassContentTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(VoraSettingsGlassTokens.ScreenBackground)
                .verticalScroll(effectiveScrollState)
                .padding(outerPadding)
                .padding(horizontal = VoraSettingsGlassTokens.PageHorizontalPadding),
        ) {
            // --- 1. Appearance ---
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_appearance),
                isFirst = true,
                rows = buildList<@Composable () -> Unit> {
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_full_screen),
                            icon = MaterialSymbols.Fullscreen,
                            note = stringResource(R.string.screen_settings_full_screen_note),
                            checked = state.fullScreenEditing,
                            onCheckedChange = { onAction(SettingsAction.SetFullScreenEditing(it)) },
                        )
                    }
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_haptics),
                            icon = MaterialSymbols.Vibration,
                            note = stringResource(R.string.screen_settings_haptics_note),
                            checked = state.hapticsEnabled,
                            onCheckedChange = { enabled ->
                                onAction(SettingsAction.SetHapticsEnabled(enabled))
                                if (enabled) GrainHaptics.detentTick(ctx)
                            },
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && appLanguageChoiceAvailable(ctx)) add {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_language),
                            icon = MaterialSymbols.Translate,
                            trailing = MaterialSymbols.OpenInNew,
                            supporting = stringResource(
                                R.string.screen_settings_language_note,
                                currentAppLanguageLabel(ctx),
                            ),
                            onClick = { ctx.startActivity(appLanguageSettingsIntent(ctx)) },
                        )
                    }
                },
            )

            // --- 2. Camera ---
            val calibratedCount = state.lensCalibrationProfiles.nonZeroCount
            val lensCalSummary = if (calibratedCount > 0) {
                stringResource(R.string.screen_settings_lens_calibration_active_note, calibratedCount)
            } else {
                stringResource(R.string.screen_settings_lens_calibration_default_note)
            }
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_camera),
                rows = listOf<@Composable () -> Unit>(
                    {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_camera_default_raw),
                            icon = MaterialSymbols.RawOn,
                            note = stringResource(R.string.screen_settings_camera_default_raw_note),
                            checked = state.cameraCaptureFormat.isRawPreferred,
                            onCheckedChange = { preferRaw ->
                                onAction(
                                    SettingsAction.SetCameraCaptureFormat(
                                        if (preferRaw) CameraCaptureFormat.RAW else CameraCaptureFormat.JPEG,
                                    ),
                                )
                            },
                        )
                    },
                    {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_volume_key_shutter),
                            icon = MaterialSymbols.PhotoCamera,
                            note = stringResource(R.string.screen_settings_volume_key_shutter_note),
                            checked = state.volumeKeyShutter,
                            onCheckedChange = { onAction(SettingsAction.SetVolumeKeyShutter(it)) },
                        )
                    },
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_lens_calibration),
                            icon = MaterialSymbols.Tune,
                            trailing = MaterialSymbols.ChevronRight,
                            supporting = lensCalSummary,
                            onClick = onOpenLensCalibration,
                            selected = selectedDetail == SettingsDetail.LENS_CALIBRATION,
                        )
                    },
                ),
            )

            // --- 3. Export & storage (Storage folded into Export) ---
            val storageSummaryText = storageSummaryUsage?.let { usage ->
                stringResource(
                    R.string.screen_settings_storage_summary_line,
                    StorageManager.formatBytes(usage.originalsBytes),
                    StorageManager.formatBytes(usage.previewCacheBytes),
                )
            } ?: stringResource(R.string.screen_settings_storage_loading)
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_export_storage),
                rows = buildList<@Composable () -> Unit> {
                    add {
                        // ExportFormat has 7 options (> 3), so keep standard choice row with chevron.
                        VoraSettingsChoiceRow(
                            title = stringResource(R.string.screen_settings_export_format),
                            icon = MaterialSymbols.IosShare,
                            selected = state.exportFormat,
                            options = ExportFormat.entries.toList(),
                            display = { formatLabels.getValue(it) },
                            onSelect = { onAction(SettingsAction.SetExportFormat(it)) },
                        )
                    }
                    if (state.showsQuality) add {
                        VoraTickSliderRow(
                            label = stringResource(R.string.screen_settings_jpeg_quality),
                            icon = MaterialSymbols.Image,
                            value = state.exportQuality,
                            range = 1..100,
                            onCommit = { onAction(SettingsAction.SetExportQuality(it)) },
                        )
                    }
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_keep_gps),
                            icon = MaterialSymbols.LocationOff,
                            note = stringResource(R.string.screen_settings_keep_gps_note),
                            checked = state.keepGps,
                            onCheckedChange = { onAction(SettingsAction.SetKeepGps(it)) },
                        )
                    }
                    add {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_storage_management),
                            icon = MaterialSymbols.FolderOpen,
                            trailing = MaterialSymbols.ChevronRight,
                            supporting = storageSummaryText,
                            onClick = onOpenStorageManagement,
                            selected = selectedDetail == SettingsDetail.STORAGE,
                        )
                    }
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_always_show_festive),
                            icon = MaterialSymbols.AutoAwesome,
                            note = stringResource(R.string.screen_settings_always_show_festive_note),
                            checked = state.alwaysShowFestiveWatermark,
                            onCheckedChange = { onAction(SettingsAction.SetAlwaysShowFestiveWatermark(it)) },
                        )
                    }
                },
            )

            // --- 4. Render defaults ---
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_render_defaults),
                rows = buildList<@Composable () -> Unit> {
                    add {
                        VoraSettingsChoiceRow(
                            title = stringResource(R.string.screen_settings_default_output_cs),
                            icon = MaterialSymbols.Monitor,
                            selected = state.outputColorSpace,
                            options = ColorSpace.entries.toList(),
                            display = { it.name },
                            onSelect = { onAction(SettingsAction.SetOutputColorSpace(it)) },
                        )
                    }
                    if (filmGroups.isNotEmpty()) add {
                        VoraSettingsGroupedChoiceRow(
                            title = stringResource(R.string.screen_settings_default_film),
                            icon = MaterialSymbols.CameraRoll,
                            selectedId = state.defaultFilm.ifEmpty {
                                filmGroups.firstOrNull()?.options?.firstOrNull()?.id ?: ""
                            },
                            groups = filmGroups,
                            onSelect = { onAction(SettingsAction.SetDefaultFilm(it)) },
                        )
                    }
                    if (printGroups.isNotEmpty()) add {
                        VoraSettingsGroupedChoiceRow(
                            title = stringResource(R.string.screen_settings_default_print),
                            icon = MaterialSymbols.Print,
                            selectedId = state.defaultPrint.ifEmpty {
                                printGroups.firstOrNull()?.options?.firstOrNull()?.id ?: ""
                            },
                            groups = printGroups,
                            onSelect = { onAction(SettingsAction.SetDefaultPrint(it)) },
                        )
                    }
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_preview_auto),
                            icon = MaterialSymbols.AspectRatio,
                            note = stringResource(
                                if (state.previewAuto) R.string.screen_settings_preview_auto_note
                                else R.string.screen_settings_preview_auto_off_note,
                                state.autoEdges.previewEdge,
                            ),
                            checked = state.previewAuto,
                            onCheckedChange = { onAction(SettingsAction.SetPreviewAuto(it)) },
                        )
                    }
                    if (!state.previewAuto) add {
                        VoraTickSliderRow(
                            label = stringResource(R.string.screen_settings_preview_max_size),
                            icon = MaterialSymbols.AspectRatio,
                            value = state.previewMaxSize,
                            range = 128..1024,
                            valueSuffix = " px",
                            onCommit = { onAction(SettingsAction.SetPreviewMaxSize(it)) },
                        )
                    }
                    add {
                        VoraSettingsToggleRow(
                            title = stringResource(R.string.screen_settings_draft_auto),
                            icon = MaterialSymbols.Tune,
                            note = stringResource(
                                if (state.draftAuto) R.string.screen_settings_draft_auto_note
                                else R.string.screen_settings_draft_auto_off_note,
                                state.autoEdges.draftEdge,
                            ),
                            checked = state.draftAuto,
                            onCheckedChange = { onAction(SettingsAction.SetDraftAuto(it)) },
                        )
                    }
                    if (!state.draftAuto) add {
                        VoraTickSliderRow(
                            label = stringResource(R.string.screen_settings_draft_size),
                            icon = MaterialSymbols.Tune,
                            value = state.draftMaxPx,
                            range = 128..512,
                            valueSuffix = " px",
                            onCommit = { onAction(SettingsAction.SetDraftMaxPx(it)) },
                        )
                    }
                },
                note = stringResource(R.string.screen_settings_render_defaults_note),
            )

            // --- 5. Updates & diagnostics (Check + Auto-check merged into one row) ---
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_updates_heading),
                rows = listOf<@Composable () -> Unit>(
                    {
                        VoraUpdateSettingsRow(
                            updateUi = updateUi,
                            onCheckNow = { onUpdateAction(UpdateAction.CheckInline) },
                            onOpenRelease = { onUpdateAction(UpdateAction.OpenReleasePage) },
                            onSetAutoCheck = { onUpdateAction(UpdateAction.SetAutoCheck(it)) },
                        )
                    },
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_diagnostics_logs),
                            icon = MaterialSymbols.BugReport,
                            trailing = MaterialSymbols.ChevronRight,
                            onClick = onOpenDiagnostics,
                            selected = selectedDetail == SettingsDetail.DIAGNOSTICS,
                        )
                    },
                ),
            )

            // --- 6. Help & feedback (6 rows streamlined to 4 rows) ---
            VoraSettingsGroup(
                title = stringResource(R.string.screen_settings_help_heading),
                rows = listOf<@Composable () -> Unit>(
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_how_to_use_app),
                            icon = MaterialSymbols.MenuBook,
                            trailing = MaterialSymbols.ChevronRight,
                            onClick = onOpenHowTo,
                            selected = selectedDetail == SettingsDetail.HOW_TO,
                        )
                    },
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_show_onboarding),
                            icon = MaterialSymbols.RestartAlt,
                            trailing = MaterialSymbols.ChevronRight,
                            onClick = onShowOnboarding,
                        )
                    },
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_settings_feedback_issues),
                            icon = MaterialSymbols.BugReport,
                            trailing = MaterialSymbols.OpenInNew,
                            onClick = { Links.open(ctx, Links.ISSUES) },
                            modifier = linkSemantics,
                        )
                    },
                    {
                        VoraSettingsNavRow(
                            title = stringResource(R.string.screen_about_title),
                            icon = MaterialSymbols.Info,
                            trailing = MaterialSymbols.ChevronRight,
                            supporting = stringResource(
                                R.string.screen_about_version,
                                appVersionName(ctx),
                                appVersionCode(ctx),
                            ),
                            onClick = onOpenAbout,
                            selected = selectedDetail == SettingsDetail.ABOUT,
                        )
                    },
                ),
            )
        }
    }
}

// Preserved for PhotoInfoSheet, StockBrowser, and VersionsPanel which share these tokens.
internal val SEGMENT_GAP = 2.dp
private val SEGMENT_OUTER = 16.dp
private val SEGMENT_INNER = 4.dp

/** Shape of row [index] of [count] in an M3 grouped list (Photo info, Stock browser, Versions). */
internal fun segmentShape(index: Int, count: Int): RoundedCornerShape {
    val top = if (index == 0) SEGMENT_OUTER else SEGMENT_INNER
    val bottom = if (index == count - 1) SEGMENT_OUTER else SEGMENT_INNER
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}
