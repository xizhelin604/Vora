/*
 * Spektrafilm for Android — per-lens micro-calibration settings screen. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Dynamically probes all physical/logical lenses available on the current Android device
 * ([CameraCapabilityProber]) and allows independent exposure (-1.0..+1.0 EV), temperature
 * (-30..+30), and tint (-30..+30) calibration per lens with per-lens and global one-tap reset.
 * Changes persist immediately via [SettingsAction] and take effect live in both the Camera2
 * 3D LUT viewfinder and the film-developing pipeline.
 */
package com.spectrafilm.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.spectrafilm.app.camera.CameraCapabilityProber
import com.spectrafilm.app.camera.CameraLensInfo
import java.util.Locale
import kotlin.math.abs

@Composable
internal fun LensCalibrationScreen(
    profiles: LensCalibrationProfileSet,
    onAction: (SettingsAction) -> Unit,
) {
    val ctx = LocalContext.current
    val catalog = remember(ctx) {
        runCatching { CameraCapabilityProber.probe(ctx.applicationContext) }.getOrNull()
    }
    val allLenses = remember(catalog) {
        buildList {
            catalog?.rearLenses?.let { addAll(it) }
            catalog?.frontLens?.let { add(it) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.screen_settings_lens_calibration_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        if (profiles.nonZeroCount > 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(
                    onClick = {
                        GrainHaptics.detentTick(ctx)
                        onAction(SettingsAction.ResetAllLensCalibrations)
                    },
                ) {
                    Text(stringResource(R.string.screen_settings_lens_calibration_reset_all))
                }
            }
        }

        if (allLenses.isEmpty()) {
            VoraSmokedGlassSurface(
                tier = VoraSmokedGlassTier.PANEL,
                shape = RoundedCornerShape(16.dp),
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.screen_settings_lens_calibration_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            allLenses.forEach { lens ->
                val currentOffset = profiles.resolve(
                    isFront = lens.isFront,
                    cameraId = lens.cameraId,
                    equivFocalMm = lens.equiv35mmInt,
                )
                LensCalibrationCard(
                    lens = lens,
                    offset = currentOffset,
                    onUpdate = { next ->
                        onAction(
                            SettingsAction.SetLensCalibrationOffset(
                                isFront = lens.isFront,
                                cameraId = lens.cameraId,
                                equivFocalMm = lens.equiv35mmInt,
                                offset = next,
                            ),
                        )
                    },
                    onReset = {
                        GrainHaptics.detentTick(ctx)
                        onAction(
                            SettingsAction.ResetLensCalibration(
                                isFront = lens.isFront,
                                cameraId = lens.cameraId,
                                equivFocalMm = lens.equiv35mmInt,
                            ),
                        )
                    },
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun LensCalibrationCard(
    lens: CameraLensInfo,
    offset: LensCalibrationOffset,
    onUpdate: (LensCalibrationOffset) -> Unit,
    onReset: () -> Unit,
) {
    val facingLabel = if (lens.isFront) {
        stringResource(R.string.screen_settings_lens_front)
    } else {
        stringResource(R.string.screen_settings_lens_rear)
    }
    val formatLabel = if (lens.isRaw) "RAW" else "JPG"
    val apertureText = String.format(Locale.US, "f/%.1f", lens.aperture)
    val title = "$facingLabel · ${lens.focalLabel} (${lens.zoomLabel})"
    val subtitle = "$apertureText · $formatLabel · ID ${lens.cameraId}"

    VoraSmokedGlassSurface(
        tier = VoraSmokedGlassTier.PANEL,
        shape = RoundedCornerShape(16.dp),
        accentRimColor = if (!offset.isNeutral) SpektraBrand.cameraAccentAmber else null,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!offset.isNeutral) {
                    TextButton(onClick = onReset) {
                        Text(stringResource(R.string.screen_settings_lens_calibration_reset_one))
                    }
                }
            }

            CalibrationSliderRow(
                label = stringResource(R.string.screen_settings_lens_cal_exposure),
                valueText = formatEv(offset.exposureOffsetEv),
                value = offset.exposureOffsetEv,
                valueRange = LensCalibrationOffset.EXPOSURE_RANGE,
                steps = 39,
                onValueChange = { v ->
                    onUpdate(offset.copy(exposureOffsetEv = LensCalibrationOffset.snapExposure(v)))
                },
            )
            CalibrationSliderRow(
                label = stringResource(R.string.screen_settings_lens_cal_temp),
                valueText = formatSignedInt(offset.tempOffset),
                value = offset.tempOffset,
                valueRange = LensCalibrationOffset.TEMP_RANGE,
                steps = 59,
                onValueChange = { v ->
                    onUpdate(offset.copy(tempOffset = LensCalibrationOffset.snapWb(v)))
                },
            )
            CalibrationSliderRow(
                label = stringResource(R.string.screen_settings_lens_cal_tint),
                valueText = formatSignedInt(offset.tintOffset),
                value = offset.tintOffset,
                valueRange = LensCalibrationOffset.TINT_RANGE,
                steps = 59,
                onValueChange = { v ->
                    onUpdate(offset.copy(tintOffset = LensCalibrationOffset.snapWb(v)))
                },
            )
        }
    }
}

@Composable
private fun CalibrationSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = if (abs(value) > 0.01f) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
            ),
        )
    }
}

private fun formatEv(ev: Float): String {
    val clean = if (abs(ev) < 0.005f) 0f else ev
    return if (clean == 0f) "0.00 EV" else String.format(Locale.US, "%+.2f EV", clean)
}

private fun formatSignedInt(v: Float): String {
    val iv = v.toInt()
    return if (iv == 0) "0" else String.format(Locale.US, "%+d", iv)
}
