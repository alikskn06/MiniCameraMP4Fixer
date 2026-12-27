package com.albus.minicameramp4fixer.ui

import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.LocaleHelper
import com.albus.minicameramp4fixer.core.MediaEngine
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.UiMessage
import java.time.LocalDateTime

/** Atölye ayarları: mod, GPU, döndürme, ses, tarih/metadata, dosya/çıktı ve uygulama seçenekleri. */
@Composable
fun SettingsScreen(activity: Activity, onShowModeSheet: () -> Unit, onPickOutputFolder: () -> Unit) {
    val context = LocalContext.current
    val settings = AppState.settingsState
    var dialog by remember { mutableStateOf<String?>(null) }
    var showAbout by remember { mutableStateOf(false) }
    var showDateOffset by remember { mutableStateOf(false) }
    var batteryUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    LaunchedEffect(Unit) { AppState.refreshCacheSize(context) }
    DisposableEffect(activity) {
        val owner = activity as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryUnrestricted = isIgnoringBatteryOptimizations(context)
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }
    val locked = AppState.isRunning

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp)
            .padding(bottom = 24.dp)
    ) {
        SectionCard(stringResource(R.string.settings_section_conversion)) {
            val cpuOnly = MediaEngine.isCpuOnly(settings.mode)
            val modeName = stringResource(MediaEngine.metaFor(settings.mode).nameRes)
            SettingValueRow(
                title = stringResource(R.string.setting_mode),
                description = modeName,
                value = "",
                onClick = { if (!locked) onShowModeSheet() }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_gpu),
                description = if (cpuOnly) {
                    stringResource(R.string.setting_gpu_locked_reason, modeName)
                } else {
                    stringResource(R.string.setting_gpu_desc)
                },
                checked = if (cpuOnly) false else settings.gpuUserPref,
                enabled = !cpuOnly && !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(gpuUserPref = checked) }
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_rotate),
                description = stringResource(R.string.setting_rotate_desc),
                value = "${settings.defaultRotate}°",
                onClick = { if (!locked) dialog = "rotate" }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_audio_level),
                description = stringResource(audioLevelDescRes(settings.audioLevel)),
                value = stringResource(audioLevelNameRes(settings.audioLevel)),
                onClick = { if (!locked) dialog = "audioLevel" }
            )
        }

        SectionCard(stringResource(R.string.settings_section_date)) {
            val dateSourceLabel = stringResource(
                when (settings.dateSource) {
                    ConversionSettings.DATE_FILE -> R.string.date_source_file
                    ConversionSettings.DATE_EMBEDDED -> R.string.date_source_embedded
                    ConversionSettings.DATE_MANUAL -> R.string.date_source_manual
                    else -> R.string.date_source_smart
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_date_source),
                description = null,
                value = dateSourceLabel,
                onClick = { if (!locked) dialog = "dateSource" }
            )
            if (settings.dateSource == ConversionSettings.DATE_MANUAL) {
                val manualLabel = MetadataHelper.formatDate(
                    MetadataHelper.manualDateFor(settings, ConversionSettings.zoneIdFor(settings.timezone))
                ) ?: stringResource(R.string.manual_date_unset)
                SettingValueRow(
                    title = stringResource(R.string.setting_manual_date),
                    description = null,
                    value = manualLabel,
                    onClick = {
                        if (!locked) {
                            val zone = ConversionSettings.zoneIdFor(settings.timezone)
                            val base = MetadataHelper.manualDateFor(settings, zone) ?: LocalDateTime.now(zone)
                            pickManualDate(context, base, zone) { millis ->
                                AppState.updateSettings(context) {
                                    it.copy(manualDateMillis = millis, dateSource = ConversionSettings.DATE_MANUAL)
                                }
                            }
                        }
                    }
                )
            }
            SettingValueRow(
                title = stringResource(R.string.setting_date_offset),
                description = stringResource(R.string.setting_date_offset_desc),
                value = stringResource(R.string.date_offset_value_format, settings.dateOffsetHours),
                onClick = { if (!locked) showDateOffset = true }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_timezone),
                description = null,
                value = timezoneLabel(context, settings.timezone),
                onClick = { if (!locked) dialog = "timezone" }
            )
            val namingLabel = stringResource(
                if (settings.namingScheme == ConversionSettings.NAMING_DATE_PREFIX) R.string.naming_date_prefix
                else R.string.naming_original
            )
            SettingValueRow(
                title = stringResource(R.string.setting_naming),
                description = stringResource(R.string.naming_original_hint),
                value = namingLabel,
                onClick = { if (!locked) dialog = "naming" }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_copy_metadata),
                description = stringResource(R.string.setting_copy_metadata_desc),
                checked = settings.copyMetadata,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(copyMetadata = checked) }
                }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_write_file_date),
                description = stringResource(R.string.setting_write_file_date_desc),
                checked = settings.writeFileDateIfMissing,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(writeFileDateIfMissing = checked) }
                }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_gphotos_fix),
                description = stringResource(R.string.setting_gphotos_fix_desc),
                checked = settings.googlePhotosTzFix,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(googlePhotosTzFix = checked) }
                }
            )
        }

        SectionCard(stringResource(R.string.settings_section_output)) {
            SettingSwitchRow(
                title = stringResource(R.string.setting_scan_subfolders),
                description = null,
                checked = settings.scanSubfolders,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(scanSubfolders = checked) }
                }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_extra_exts),
                description = stringResource(R.string.setting_extra_exts_desc),
                checked = settings.includeExtraExts,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(includeExtraExts = checked) }
                }
            )
            val conflictLabel = stringResource(
                when (settings.conflictPolicy) {
                    ConversionSettings.CONFLICT_SKIP -> R.string.conflict_policy_skip
                    ConversionSettings.CONFLICT_OVERWRITE -> R.string.conflict_policy_overwrite
                    else -> R.string.conflict_policy_rename
                }
            )
            val conflictDesc = stringResource(
                when (settings.conflictPolicy) {
                    ConversionSettings.CONFLICT_SKIP -> R.string.conflict_policy_skip_desc
                    ConversionSettings.CONFLICT_OVERWRITE -> R.string.conflict_policy_overwrite_desc
                    else -> R.string.conflict_policy_rename_desc
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_conflict_policy),
                description = conflictDesc,
                value = conflictLabel,
                onClick = { if (!locked) dialog = "conflictPolicy" }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_verify_output),
                description = null,
                checked = settings.verifyOutput,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(verifyOutput = checked) }
                }
            )
            val customOutput = !settings.outputTreeUri.isNullOrBlank()
            val outputPermissionOk = !customOutput ||
                StorageHelper.hasValidOutputTreePermission(context, settings.outputTreeUri)
            SettingValueRow(
                title = stringResource(R.string.setting_output_folder),
                description = when {
                    !customOutput -> stringResource(R.string.output_folder_default_desc)
                    !outputPermissionOk -> stringResource(R.string.output_folder_permission_missing)
                    else -> stringResource(R.string.output_folder_custom_desc)
                },
                value = settings.outputTreeLabel?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.output_folder_value),
                onClick = { if (!locked) onPickOutputFolder() },
                valueColor = if (!outputPermissionOk) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                }
            )
            if (customOutput) {
                SettingValueRow(
                    title = stringResource(R.string.btn_reset_output_folder),
                    description = stringResource(R.string.output_folder_default_desc),
                    value = stringResource(R.string.output_folder_value),
                    onClick = { if (!locked) AppState.clearOutputTree(context) }
                )
                Text(
                    text = stringResource(R.string.output_folder_sd_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            // Açıklama, geri alınamaz silme davranışını vurgulamak için hata renginde gösterilir.
            DeleteOriginalSwitchRow(
                title = stringResource(R.string.setting_delete_original),
                description = stringResource(R.string.setting_delete_original_desc),
                checked = settings.deleteOriginalAfterVerify,
                enabled = !locked,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(deleteOriginalAfterVerify = checked) }
                }
            )
            if (settings.deleteOriginalAfterVerify) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = MkIcons.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.delete_original_warning_message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            val afterLabel = stringResource(
                when (settings.afterAction) {
                    ConversionSettings.AFTER_SOUND -> R.string.after_sound
                    ConversionSettings.AFTER_OPEN_FOLDER -> R.string.after_open_folder
                    else -> R.string.after_none
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_after_action),
                description = null,
                value = afterLabel,
                onClick = { if (!locked) dialog = "after" }
            )
        }

        SectionCard(stringResource(R.string.settings_section_app)) {
            SettingValueRow(
                title = stringResource(R.string.quick_battery),
                description = stringResource(R.string.battery_opt_message),
                value = stringResource(
                    if (batteryUnrestricted) R.string.battery_status_unrestricted
                    else R.string.battery_status_restricted
                ),
                onClick = { requestIgnoreBatteryOptimization(context) },
                valueColor = if (batteryUnrestricted) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.error
                }
            )
            SettingSwitchRow(
                title = stringResource(R.string.setting_keep_screen_on),
                description = stringResource(R.string.setting_keep_screen_on_desc),
                checked = settings.keepScreenOn,
                enabled = true,
                onCheckedChange = { checked ->
                    AppState.updateSettings(context) { it.copy(keepScreenOn = checked) }
                }
            )
            val langLabel = when (settings.language) {
                LocaleHelper.TURKISH -> stringResource(R.string.lang_tr)
                LocaleHelper.ENGLISH -> stringResource(R.string.lang_en)
                else -> stringResource(R.string.lang_auto)
            }
            SettingValueRow(
                title = stringResource(R.string.setting_language),
                description = null,
                value = langLabel,
                onClick = { dialog = "language" }
            )
            val themeLabel = stringResource(
                when (settings.themeMode) {
                    ConversionSettings.THEME_LIGHT -> R.string.theme_light
                    ConversionSettings.THEME_SYSTEM -> R.string.theme_system
                    else -> R.string.theme_dark
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_theme),
                description = null,
                value = themeLabel,
                onClick = { dialog = "theme" }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_cache),
                description = stringResource(R.string.setting_cache_desc, formatBytes(context, AppState.cacheBytes)),
                value = formatBytes(context, AppState.cacheBytes),
                onClick = {
                    if (!AppState.isRunning) {
                        val freed = AppState.cacheBytes
                        AppState.clearCache(context)
                        AppState.showMessage(
                            UiMessage(R.string.msg_cache_cleared, listOf(formatBytes(context, freed)))
                        )
                    }
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_reset),
                description = null,
                value = "",
                onClick = {
                    if (!AppState.isRunning) {
                        val recreate = LocaleHelper.applyLanguage(activity, LocaleHelper.AUTO)
                        AppState.resetSettings(context)
                        AppState.showMessage(UiMessage(R.string.msg_settings_reset))
                        if (recreate) activity.recreate()
                    }
                }
            )
            SettingValueRow(
                title = stringResource(R.string.setting_about),
                description = null,
                value = "",
                onClick = { showAbout = true }
            )
        }
    }

    when (dialog) {
        "rotate" -> ChoiceDialog(
            title = stringResource(R.string.setting_rotate),
            options = listOf("0", "90", "180", "270").map { ChoiceOption(it, "$it°") },
            selectedValue = settings.defaultRotate.toString(),
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(defaultRotate = value.toInt()) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "audioLevel" -> ChoiceDialog(
            title = stringResource(R.string.setting_audio_level),
            options = AudioRepair.LEVELS.map { ChoiceOption(it, stringResource(audioLevelNameRes(it))) },
            selectedValue = settings.audioLevel,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(audioLevel = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "dateSource" -> ChoiceDialog(
            title = stringResource(R.string.setting_date_source),
            options = listOf(
                ChoiceOption(ConversionSettings.DATE_SMART, stringResource(R.string.date_source_smart)),
                ChoiceOption(ConversionSettings.DATE_FILE, stringResource(R.string.date_source_file)),
                ChoiceOption(ConversionSettings.DATE_EMBEDDED, stringResource(R.string.date_source_embedded)),
                ChoiceOption(ConversionSettings.DATE_MANUAL, stringResource(R.string.date_source_manual))
            ),
            selectedValue = settings.dateSource,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(dateSource = value) }
                dialog = null
                if (value == ConversionSettings.DATE_MANUAL) {
                    val zone = ConversionSettings.zoneIdFor(settings.timezone)
                    val base = MetadataHelper.manualDateFor(settings, zone) ?: LocalDateTime.now(zone)
                    pickManualDate(context, base, zone) { millis ->
                        AppState.updateSettings(context) {
                            it.copy(manualDateMillis = millis, dateSource = ConversionSettings.DATE_MANUAL)
                        }
                    }
                }
            },
            onDismiss = { dialog = null }
        )
        "timezone" -> ChoiceDialog(
            title = stringResource(R.string.setting_timezone),
            options = ConversionSettings.TIMEZONE_VALUES.map { ChoiceOption(it, timezoneLabel(context, it)) },
            selectedValue = settings.timezone,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(timezone = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "naming" -> ChoiceDialog(
            title = stringResource(R.string.setting_naming),
            options = listOf(
                ChoiceOption(ConversionSettings.NAMING_ORIGINAL, stringResource(R.string.naming_original)),
                ChoiceOption(ConversionSettings.NAMING_DATE_PREFIX, stringResource(R.string.naming_date_prefix))
            ),
            selectedValue = settings.namingScheme,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(namingScheme = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "after" -> ChoiceDialog(
            title = stringResource(R.string.setting_after_action),
            options = listOf(
                ChoiceOption(ConversionSettings.AFTER_NONE, stringResource(R.string.after_none)),
                ChoiceOption(ConversionSettings.AFTER_SOUND, stringResource(R.string.after_sound)),
                ChoiceOption(ConversionSettings.AFTER_OPEN_FOLDER, stringResource(R.string.after_open_folder))
            ),
            selectedValue = settings.afterAction,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(afterAction = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "conflictPolicy" -> ChoiceDialog(
            title = stringResource(R.string.setting_conflict_policy),
            options = listOf(
                ChoiceOption(ConversionSettings.CONFLICT_RENAME, stringResource(R.string.conflict_policy_rename)),
                ChoiceOption(ConversionSettings.CONFLICT_SKIP, stringResource(R.string.conflict_policy_skip)),
                ChoiceOption(ConversionSettings.CONFLICT_OVERWRITE, stringResource(R.string.conflict_policy_overwrite))
            ),
            selectedValue = settings.conflictPolicy,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(conflictPolicy = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
        "language" -> ChoiceDialog(
            title = stringResource(R.string.setting_language),
            options = listOf(
                ChoiceOption(LocaleHelper.AUTO, stringResource(R.string.lang_auto)),
                ChoiceOption(LocaleHelper.TURKISH, stringResource(R.string.lang_tr)),
                ChoiceOption(LocaleHelper.ENGLISH, stringResource(R.string.lang_en))
            ),
            selectedValue = settings.language,
            onSelect = { value ->
                val recreate = LocaleHelper.applyLanguage(activity, value)
                AppState.updateSettings(context) { it.copy(language = value) }
                dialog = null
                if (recreate) activity.recreate()
            },
            onDismiss = { dialog = null }
        )
        "theme" -> ChoiceDialog(
            title = stringResource(R.string.setting_theme),
            options = listOf(
                ChoiceOption(ConversionSettings.THEME_SYSTEM, stringResource(R.string.theme_system)),
                ChoiceOption(ConversionSettings.THEME_DARK, stringResource(R.string.theme_dark)),
                ChoiceOption(ConversionSettings.THEME_LIGHT, stringResource(R.string.theme_light))
            ),
            selectedValue = settings.themeMode,
            onSelect = { value ->
                AppState.updateSettings(context) { it.copy(themeMode = value) }
                dialog = null
            },
            onDismiss = { dialog = null }
        )
    }
    if (showAbout) AboutDialog(onDismiss = { showAbout = false })
    if (showDateOffset) {
        DateOffsetDialog(
            current = settings.dateOffsetHours,
            onApply = { value ->
                AppState.updateSettings(context) { it.copy(dateOffsetHours = value) }
                showDateOffset = false
            },
            onReset = {
                AppState.updateSettings(context) { it.copy(dateOffsetHours = 0L) }
                showDateOffset = false
            },
            onDismiss = { showDateOffset = false }
        )
    }
}

/** "Doğrulamadan sonra orijinali sil" satırı: açıklama hata rengiyle vurgulanır. */
@Composable
private fun DeleteOriginalSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f)
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

private fun timezoneLabel(context: Context, value: String): String = when (value) {
    ConversionSettings.TZ_SYSTEM -> context.getString(R.string.tz_system)
    else -> value
}

private fun pickManualDate(
    context: Context,
    current: LocalDateTime,
    zone: java.time.ZoneId,
    onPicked: (Long) -> Unit
) {
    val dateDialog = DatePickerDialog(
        context,
        { _, year, month, day ->
            val date = java.time.LocalDate.of(year, month + 1, day)
            TimePickerDialog(
                context,
                { _, hour, minute ->
                    val picked = LocalDateTime.of(date, java.time.LocalTime.of(hour, minute))
                    onPicked(picked.atZone(zone).toInstant().toEpochMilli())
                },
                current.hour,
                current.minute,
                true
            ).show()
        },
        current.year,
        current.monthValue - 1,
        current.dayOfMonth
    )
    dateDialog.show()
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean = try {
    val manager = context.getSystemService(PowerManager::class.java)
    manager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
} catch (_: Exception) {
    false
}

private fun requestIgnoreBatteryOptimization(context: Context) {
    val packageUri = Uri.parse("package:${context.packageName}")
    val direct = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
    try {
        context.startActivity(direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return
    } catch (_: Exception) {
        // HyperOS/MIUI bazı sürümlerde doğrudan izin isteğini reddedebilir
    }
    try {
        context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return
    } catch (_: Exception) {
        // pil optimizasyonu ayar ekranı yoksa uygulama detayına düş
    }
    try {
        context.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
    }
}

@Composable
private fun OffsetStepButton(delta: Long, modifier: Modifier = Modifier, onClick: (Long) -> Unit) {
    OutlinedButton(
        onClick = { onClick(delta) },
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.date_offset_value_format, delta),
            maxLines = 1
        )
    }
}

@Composable
private fun DateOffsetDialog(
    current: Long,
    onApply: (Long) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    var offset by remember(current) { mutableStateOf(current) }
    val applyDelta: (Long) -> Unit = { delta ->
        offset = ConversionSettings.normalizeOffsetHours(offset + delta)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.setting_date_offset)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.setting_date_offset_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.date_offset_value_format, offset),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OffsetStepButton(-24L, Modifier.weight(1f), applyDelta)
                    OffsetStepButton(-1L, Modifier.weight(1f), applyDelta)
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OffsetStepButton(1L, Modifier.weight(1f), applyDelta)
                    OffsetStepButton(24L, Modifier.weight(1f), applyDelta)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(offset) }) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onReset) {
                Text(stringResource(R.string.btn_reset))
            }
        }
    )
}
