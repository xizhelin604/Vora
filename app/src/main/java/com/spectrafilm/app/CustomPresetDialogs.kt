/*
 * Vora (Spektrafilm for Android) — Shared darkroom dialogs for Custom Presets. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Shared between Editor (save / apply / long-press manage) and Camera quick strip (long-press
 * rename / delete) so validation rules, built-in name protection, and overwrite/delete
 * confirmations behave identically across the app.
 */
package com.spectrafilm.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Dialog for saving the current editor look as a [CustomPreset].
 * Validates trim, 1..20 length, forbids shadowing the 4 built-in film names (case-insensitive),
 * and presents an explicit "覆盖更新 / 取消换名" prompt on collision with an existing custom preset.
 */
@Composable
internal fun SaveCustomPresetDialog(
    initialName: String = "",
    baseFilmDisplayName: String,
    existingPresets: List<CustomPreset>,
    onConfirmSave: (trimmedName: String, allowOverwrite: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var nameText by remember(initialName) { mutableStateOf(initialName) }
    var conflictPreset by remember { mutableStateOf<CustomPreset?>(null) }

    val validation = remember(nameText) { CustomPresetRules.validateName(nameText) }
    val errorText = when (validation) {
        is CustomPresetNameValidation.Valid -> null
        CustomPresetNameValidation.Empty -> if (nameText.isEmpty()) null else "预设名称不能为空"
        CustomPresetNameValidation.TooLong -> "名称最多 $CUSTOM_PRESET_NAME_MAX_LEN 个字符"
        CustomPresetNameValidation.ReservedBuiltIn -> "不可与内置胶片（Clear / Alpine / Negative / Mono）重名"
    }

    val pendingConflict = conflictPreset
    if (pendingConflict != null) {
        VoraSmokedGlassDialog(
            onDismissRequest = { conflictPreset = null },
            title = {
                Text(
                    text = "覆盖已有预设？",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = "已存在名为「${pendingConflict.name}」的自定义预设。是否使用当前调色参数覆盖更新？已拍摄的照片不会受影响。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = nameText.trim()
                        conflictPreset = null
                        onConfirmSave(trimmed, true)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpektraBrand.cameraAccentAmber,
                        contentColor = SpektraBrand.onCanvasSelected,
                    ),
                ) {
                    Text("覆盖更新", fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { conflictPreset = null }) {
                    Text("取消换名", color = SpektraBrand.onCanvas.copy(alpha = 0.80f))
                }
            },
        )
        return
    }

    VoraSmokedGlassDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "存为自定义预设",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "基底胶片：$baseFilmDisplayName · 仅保存画风与颗粒/暗角参数，不含裁切与导出设置。",
                    fontSize = 12.sp,
                    color = SpektraBrand.onCanvas.copy(alpha = 0.66f),
                    lineHeight = 17.sp,
                )
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { if (it.length <= CUSTOM_PRESET_NAME_MAX_LEN + 4) nameText = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "输入预设名称（1–20字）",
                            color = SpektraBrand.onCanvas.copy(alpha = 0.42f),
                            fontSize = 13.5.sp,
                        )
                    },
                    isError = errorText != null,
                    supportingText = {
                        val msg = errorText ?: "${nameText.trim().length}/$CUSTOM_PRESET_NAME_MAX_LEN"
                        Text(
                            text = msg,
                            color = if (errorText != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                SpektraBrand.onCanvas.copy(alpha = 0.50f)
                            },
                            fontSize = 11.5.sp,
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SpektraBrand.onCanvas,
                        unfocusedTextColor = SpektraBrand.onCanvas,
                        focusedBorderColor = SpektraBrand.cameraAccentAmber,
                        unfocusedBorderColor = SpektraBrand.onCanvas.copy(alpha = 0.28f),
                        cursorColor = SpektraBrand.cameraAccentAmber,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                enabled = validation is CustomPresetNameValidation.Valid,
                onClick = {
                    val valid = validation as? CustomPresetNameValidation.Valid ?: return@Button
                    val existing = existingPresets.firstOrNull {
                        it.name.equals(valid.trimmedName, ignoreCase = true)
                    }
                    if (existing != null) {
                        conflictPreset = existing
                    } else {
                        onConfirmSave(valid.trimmedName, false)
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpektraBrand.cameraAccentAmber,
                    contentColor = SpektraBrand.onCanvasSelected,
                ),
            ) {
                Text("保存", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = SpektraBrand.onCanvas.copy(alpha = 0.78f))
            }
        },
    )
}

/**
 * Long-press management dialog for a user [CustomPreset]: Rename or Delete.
 * Built-in presets never open this dialog.
 */
@Composable
internal fun ManageCustomPresetDialog(
    preset: CustomPreset,
    existingPresets: List<CustomPreset>,
    onRename: (presetId: String, newName: String) -> Unit,
    onDelete: (preset: CustomPreset) -> Unit,
    onDismiss: () -> Unit,
    onEditRecipe: ((preset: CustomPreset) -> Unit)? = null,
) {
    var mode by remember(preset.id) { mutableStateOf(0) } // 0 = menu, 1 = rename, 2 = delete confirm
    var renameText by remember(preset.id) { mutableStateOf(preset.name) }

    when (mode) {
        0 -> {
            val baseName = remember(preset.baseFilmId) {
                GrainFilmLibrary.findQuickPresetById(preset.baseFilmId)?.displayName ?: "Clear"
            }
            VoraSmokedGlassDialog(
                onDismissRequest = onDismiss,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(Color(preset.accentColorArgb)),
                        )
                        Text(
                            text = preset.name,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "基于 $baseName 的自定义预设",
                            fontSize = 12.sp,
                            color = SpektraBrand.onCanvas.copy(alpha = 0.62f),
                        )
                        Spacer(Modifier.height(2.dp))
                        ManageActionRow(
                            title = stringResource(R.string.recipe_share),
                            tint = SpektraBrand.cameraAccentAmber,
                            onClick = { mode = 3 },
                        )
                        if (onEditRecipe != null) {
                            ManageActionRow(
                                title = "编辑配方",
                                tint = SpektraBrand.cameraAccentAmber,
                                onClick = { onEditRecipe(preset) },
                            )
                        }
                        ManageActionRow(
                            title = "重命名预设",
                            tint = SpektraBrand.onCanvas,
                            onClick = {
                                renameText = preset.name
                                mode = 1
                            },
                        )
                        ManageActionRow(
                            title = "删除预设",
                            tint = MaterialTheme.colorScheme.error,
                            onClick = { mode = 2 },
                        )
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text("关闭", color = SpektraBrand.onCanvas.copy(alpha = 0.78f))
                    }
                },
            )
        }
        3 -> RecipeShareDialog(
            initial = FilmRecipe(preset.name, preset.baseFilmId, preset.look, preset.recipeAuthor),
            dismiss = { mode = 0 },
        )
        1 -> {
            val validation = remember(renameText) { CustomPresetRules.validateName(renameText) }
            val duplicateOther = remember(renameText, existingPresets, preset.id) {
                val trimmed = renameText.trim()
                trimmed.isNotEmpty() && existingPresets.any {
                    it.id != preset.id && it.name.equals(trimmed, ignoreCase = true)
                }
            }
            val errorText = when {
                validation is CustomPresetNameValidation.Empty -> "名称不能为空"
                validation is CustomPresetNameValidation.TooLong -> "名称最多 $CUSTOM_PRESET_NAME_MAX_LEN 个字符"
                validation is CustomPresetNameValidation.ReservedBuiltIn -> "不可与内置胶片重名"
                duplicateOther -> "已存在同名自定义预设"
                else -> null
            }
            VoraSmokedGlassDialog(
                onDismissRequest = onDismiss,
                title = {
                    Text("重命名预设", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        OutlinedTextField(
                            value = renameText,
                            onValueChange = { if (it.length <= CUSTOM_PRESET_NAME_MAX_LEN + 4) renameText = it },
                            singleLine = true,
                            isError = errorText != null,
                            supportingText = {
                                val msg = errorText ?: "${renameText.trim().length}/$CUSTOM_PRESET_NAME_MAX_LEN"
                                Text(
                                    text = msg,
                                    color = if (errorText != null) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        SpektraBrand.onCanvas.copy(alpha = 0.50f)
                                    },
                                    fontSize = 11.5.sp,
                                )
                            },
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = SpektraBrand.onCanvas,
                                unfocusedTextColor = SpektraBrand.onCanvas,
                                focusedBorderColor = SpektraBrand.cameraAccentAmber,
                                unfocusedBorderColor = SpektraBrand.onCanvas.copy(alpha = 0.28f),
                                cursorColor = SpektraBrand.cameraAccentAmber,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                },
                confirmButton = {
                    Button(
                        enabled = errorText == null && validation is CustomPresetNameValidation.Valid,
                        onClick = {
                            val valid = validation as? CustomPresetNameValidation.Valid ?: return@Button
                            onRename(preset.id, valid.trimmedName)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpektraBrand.cameraAccentAmber,
                            contentColor = SpektraBrand.onCanvasSelected,
                        ),
                    ) {
                        Text("确定", fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { mode = 0 }) {
                        Text("取消", color = SpektraBrand.onCanvas.copy(alpha = 0.78f))
                    }
                },
            )
        }
        else -> {
            VoraSmokedGlassDialog(
                onDismissRequest = onDismiss,
                title = {
                    Text("删除「${preset.name}」？", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = "删除后将无法恢复该预设配置，但不影响已拍摄或已编辑的照片。",
                            fontSize = 13.5.sp,
                            lineHeight = 20.sp,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { onDelete(preset) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("删除", fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { mode = 0 }) {
                        Text("取消", color = SpektraBrand.onCanvas.copy(alpha = 0.78f))
                    }
                },
            )
        }
    }
}

@Composable
private fun ManageActionRow(
    title: String,
    tint: Color,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .voraSmokedGlass(
                tier = VoraSmokedGlassTier.INSET_CARD,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = tint,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 10.dp),
        )
        Text(
            text = "›",
            color = tint.copy(alpha = 0.65f),
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}
