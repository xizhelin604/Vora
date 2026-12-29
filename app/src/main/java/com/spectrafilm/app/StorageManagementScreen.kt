/*
 * Spektrafilm for Android — Storage Management screen under Settings. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Displays an accurate breakdown of original negatives (+ Sidecar recipes) vs. rebuildable
 * preview caches & temporary files, and provides one-tap preview cache cleanup that 100%
 * preserves every original negative and Sidecar recipe while reporting exact freed space.
 */
package com.spectrafilm.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StorageManagementScreen() {
    val ctx = LocalContext.current
    val appCtx = ctx.applicationContext
    val scope = rememberCoroutineScope()
    val cacheRevision by StorageManager.cacheRevision.collectAsStateWithLifecycle()

    var usage by remember { mutableStateOf<StorageUsageBreakdown?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var lastClearResult by remember { mutableStateOf<CacheClearResult?>(null) }

    LaunchedEffect(appCtx, cacheRevision) {
        val measured = withContext(Dispatchers.IO) { StorageManager.inspectUsage(appCtx) }
        usage = measured
    }

    val originalsColor = SpektraBrand.cameraAccentAmber
    val cacheColor = MaterialTheme.colorScheme.secondary

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.screen_settings_storage_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        val current = usage
        if (current == null) {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.screen_settings_storage_loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            // 1. High-level Originals vs. Preview Cache card
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Column {
                            Text(
                                text = stringResource(R.string.screen_settings_storage_total_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = StorageManager.formatBytes(current.totalManagedBytes),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Text(
                            text = stringResource(
                                R.string.screen_settings_storage_lru_cap_badge,
                                StorageManager.formatBytes(StorageManager.PREVIEW_CACHE_MAX_BYTES),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    // Proportional usage bar
                    val total = current.totalManagedBytes.coerceAtLeast(1L).toFloat()
                    val origFraction = (current.originalsBytes / total).coerceIn(0f, 1f)
                    val cacheFraction = (current.previewCacheBytes / total).coerceIn(0f, 1f - origFraction)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(5.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    ) {
                        Row(Modifier.fillMaxSize()) {
                            if (origFraction > 0.002f) {
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .weight(origFraction)
                                        .background(originalsColor),
                                )
                            }
                            if (cacheFraction > 0.002f) {
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .weight(cacheFraction)
                                        .background(cacheColor),
                                )
                            }
                            val rest = (1f - origFraction - cacheFraction).coerceAtLeast(0f)
                            if (rest > 0.002f) {
                                Spacer(Modifier.weight(rest))
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    // Row 1: Original Negatives + Sidecars
                    StorageCategorySummaryRow(
                        dotColor = originalsColor,
                        title = stringResource(R.string.screen_settings_storage_originals),
                        sizeText = StorageManager.formatBytes(current.originalsBytes),
                        subtitle = stringResource(
                            R.string.screen_settings_storage_originals_note,
                            current.trackedRollCount,
                            current.recipesCount,
                        ),
                    )

                    // Row 2: Preview Cache + Temp Files
                    StorageCategorySummaryRow(
                        dotColor = cacheColor,
                        title = stringResource(R.string.screen_settings_storage_preview_cache),
                        sizeText = StorageManager.formatBytes(current.previewCacheBytes),
                        subtitle = stringResource(R.string.screen_settings_storage_preview_cache_note),
                    )
                }
            }

            // 2. Feedback banner after clearing
            val cleared = lastClearResult
            if (cleared != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Text(
                        text = if (cleared.freedBytes > 0L) {
                            stringResource(
                                R.string.screen_settings_storage_cleared_banner,
                                StorageManager.formatBytes(cleared.freedBytes),
                                cleared.deletedFiles,
                            )
                        } else {
                            stringResource(R.string.screen_settings_storage_already_clean)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }

            // 3. One-tap clear button + safety guarantee (visible above the fold)
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        onClick = {
                            if (clearing) return@Button
                            GrainHaptics.detentTick(ctx)
                            clearing = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    StorageManager.clearPreviewCaches(appCtx)
                                }
                                usage = result.after
                                lastClearResult = result
                                clearing = false
                            }
                        },
                        enabled = !clearing && current.previewCacheBytes > 0L,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpektraBrand.cameraAccentAmber,
                            contentColor = SpektraBrand.onAccentAmber,
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        if (clearing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = SpektraBrand.onAccentAmber,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.screen_settings_storage_clearing),
                                fontWeight = FontWeight.SemiBold,
                            )
                        } else {
                            Icon(
                                imageVector = MaterialSymbols.Delete,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (current.previewCacheBytes > 0L) {
                                    stringResource(
                                        R.string.screen_settings_storage_clear_button_with_size,
                                        StorageManager.formatBytes(current.previewCacheBytes),
                                    )
                                } else {
                                    stringResource(R.string.screen_settings_storage_clear_button)
                                },
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.screen_settings_storage_safety_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 4. Preview Cache Breakdown card
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.screen_settings_storage_cache_details_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    StorageDetailLine(
                        label = stringResource(R.string.screen_settings_storage_detail_renders),
                        value = StorageManager.formatBytes(current.previewRendersBytes),
                    )
                    StorageDetailLine(
                        label = stringResource(R.string.screen_settings_storage_detail_thumbs),
                        value = StorageManager.formatBytes(current.thumbnailsBytes),
                    )
                    StorageDetailLine(
                        label = stringResource(R.string.screen_settings_storage_detail_proxy),
                        value = StorageManager.formatBytes(current.proxyCacheBytes),
                    )
                    StorageDetailLine(
                        label = stringResource(R.string.screen_settings_storage_detail_export_prerender),
                        value = StorageManager.formatBytes(current.exportCacheBytes + current.prerenderCacheBytes),
                    )
                    StorageDetailLine(
                        label = stringResource(R.string.screen_settings_storage_detail_temp),
                        value = StorageManager.formatBytes(current.tempFilesBytes),
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun StorageCategorySummaryRow(
    dotColor: Color,
    title: String,
    sizeText: String,
    subtitle: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = sizeText,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 18.dp),
        )
    }
}

@Composable
private fun StorageDetailLine(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
