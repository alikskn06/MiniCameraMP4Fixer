package com.albus.minicameramp4fixer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.ConversionSummary
import com.albus.minicameramp4fixer.core.MediaEngine
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.QueueItem
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.UiMessage
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModePickerSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settings = AppState.settingsState
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Text(
                text = stringResource(R.string.mode_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(12.dp))
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        text = stringResource(R.string.mode_sheet_compare_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.mode_sheet_compare_text),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            MediaEngine.MODE_METAS.forEach { meta ->
                val selected = meta.id == settings.mode
                val select = {
                    AppState.updateSettings(context) { it.copy(mode = meta.id) }
                    onDismiss()
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { select() }
                        .padding(vertical = 10.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    RadioButton(selected = selected, onClick = { select() })
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = stringResource(meta.nameRes),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium
                            )
                            if (meta.cpuOnly) {
                                Spacer(Modifier.width(6.dp))
                                MkBadge(stringResource(R.string.mode_cpu_locked), BadgeTone.WARNING)
                            }
                        }
                        Text(
                            text = stringResource(meta.descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private val outputDateFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm", Locale.US)

/**
 * Inspector çıktı sütunundaki ISO-8601 tarih metnini (...Z veya +03:00) yerel saat
 * diliminde "dd.MM.yyyy HH:mm" biçimine çevirir. Parse edilemezse ham metni korur.
 * Yalnızca görünüm içindir; metadata/FFmpeg mantığına dokunmaz.
 */
private fun formatOutputDate(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty()) return ""
    val normalized = text.replace(' ', 'T')
    return try {
        OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
            .atZoneSameInstant(ZoneId.systemDefault())
            .format(outputDateFormatter)
    } catch (e: DateTimeParseException) {
        try {
            LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .format(outputDateFormatter)
        } catch (e2: DateTimeParseException) {
            text
        }
    }
}

@Composable
private fun CompareRow(label: String, source: String, output: String, singleLine: Boolean = false) {
    val unknown = stringResource(R.string.value_unknown)
    val maxLines = if (singleLine) 1 else Int.MAX_VALUE
    val overflow = if (singleLine) TextOverflow.Ellipsis else TextOverflow.Clip
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(
            text = label,
            modifier = Modifier.weight(0.34f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = source.ifBlank { unknown },
            modifier = Modifier.weight(0.33f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = maxLines,
            overflow = overflow
        )
        Text(
            text = output.ifBlank { unknown },
            modifier = Modifier.weight(0.33f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = maxLines,
            overflow = overflow
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InspectorDialog(item: QueueItem, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val settings = AppState.settingsState
    val out = item.outputInfo
    val resolved = AppState.resolvedDateFor(item, settings)
    var showCommand by remember { mutableStateOf(false) }
    var showQuickTest by remember { mutableStateOf(false) }
    val preview = remember(item, settings, resolved) {
        MediaEngine.formatCommandPreview(settings, item, resolved)
    }
    val targetName = remember(preview.outputName, settings.conflictPolicy, settings.outputTreeUri) {
        if (settings.conflictPolicy == ConversionSettings.CONFLICT_RENAME &&
            StorageHelper.outputExistsIn(context, preview.outputName, settings.outputTreeUri)
        ) {
            StorageHelper.renameCandidate(preview.outputName, 1)
        } else {
            preview.outputName
        }
    }
    val fullRange = stringResource(R.string.range_full)
    val limitedRange = stringResource(R.string.range_limited)

    val codecSrc = listOf(item.shortVideoCodec, item.pixFmt).filter { it.isNotBlank() }.joinToString(" · ")
    val codecOut = out?.let { o ->
        listOf(MetadataHelper.shortCodecName(o.videoCodec), o.pixFmt).filter { it.isNotBlank() }.joinToString(" · ")
    }
    val resSrc = if (item.width > 0 && item.height > 0) "${item.width}x${item.height}" else ""
    val resOut = out?.let { if (it.width > 0 && it.height > 0) "${it.width}x${it.height}" else "" }
    val rangeSrc = when {
        item.colorRange.equals("pc", true) || item.pixFmt.startsWith("yuvj", true) -> fullRange
        item.colorRange.equals("tv", true) -> limitedRange
        else -> ""
    }
    val rangeOut = out?.let { o ->
        when {
            o.colorRange.equals("pc", true) -> fullRange
            o.colorRange.equals("tv", true) -> limitedRange
            else -> ""
        }
    }
    val fpsSrc = if (item.fps > 0.0) String.format(Locale.US, "%.2f", item.fps) else ""
    val fpsOut = out?.let { if (it.fps > 0.0) String.format(Locale.US, "%.2f", it.fps) else "" }
    val audioSrc = if (item.hasAudio) item.shortAudioCodec.ifBlank { "AUDIO" } else ""
    val audioOut = out?.let { o -> if (o.hasAudio) MetadataHelper.shortCodecName(o.audioCodec).ifBlank { "AUDIO" } else "" }
    val rateSrc = if (item.sampleRate > 0) "${item.sampleRate} Hz" else ""
    val rateOut = out?.let { o -> if (o.sampleRate > 0) "${o.sampleRate} Hz" else "" }
    val durSrc = MetadataHelper.formatDuration(item.durationMs)
    val durOut = out?.let { MetadataHelper.formatDuration(it.durationMs) }
    val sizeSrc = formatBytes(context, item.sizeBytes)
    val sizeOut = if (item.outputSizeBytes > 0) formatBytes(context, item.outputSizeBytes) else ""
    val dateSrc = MetadataHelper.formatDate(resolved?.local) ?: ""
    val dateOut = out?.let { o ->
        formatOutputDate(MetadataHelper.pickTag(o.formatTags, "creation_time") ?: "")
    } ?: ""
    val dateSourceSrc = resolved?.let {
        stringResource(if (it.fromEmbedded) R.string.date_source_embedded else R.string.date_source_file)
    } ?: ""
    val dateSourceOut = if (out != null && MetadataHelper.pickTag(out.formatTags, "creation_time") != null) {
        stringResource(R.string.badge_date_source_embedded)
    } else ""
    val cameraSrc = listOfNotNull(
        MetadataHelper.pickTag(item.tags, "make"),
        MetadataHelper.pickTag(item.tags, "model")
    ).joinToString(" ")
    val cameraOut = out?.let { o ->
        listOfNotNull(
            MetadataHelper.pickTag(o.formatTags, "make"),
            MetadataHelper.pickTag(o.formatTags, "model")
        ).joinToString(" ")
    } ?: ""
    val artistSrc = MetadataHelper.pickTag(item.tags, "artist") ?: ""
    val artistOut = out?.let { MetadataHelper.pickTag(it.formatTags, "artist") } ?: ""
    val locSrc = MetadataHelper.pickTag(item.tags, "location") ?: ""
    val locOut = out?.let { MetadataHelper.pickTag(it.formatTags, "location") } ?: ""
    val rotateSrc = "${AppState.effectiveRotateFor(item, settings)}°"
    val rotateOut = out?.let { if (it.rotationTag != 0) "${it.rotationTag}°" else "0°" } ?: ""

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.inspector_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(MkIcons.Close, contentDescription = stringResource(R.string.close))
                    }
                }
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (out == null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.inspector_output_missing),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    Spacer(Modifier.weight(0.34f))
                    Text(
                        text = stringResource(R.string.inspector_source),
                        modifier = Modifier.weight(0.33f),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.inspector_output),
                        modifier = Modifier.weight(0.33f),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                HorizontalDivider()
                CompareRow(stringResource(R.string.field_codec), codecSrc, codecOut ?: "")
                CompareRow(stringResource(R.string.field_resolution), resSrc, resOut ?: "")
                CompareRow(stringResource(R.string.field_color_range), rangeSrc, rangeOut ?: "")
                CompareRow(stringResource(R.string.field_fps), fpsSrc, fpsOut ?: "")
                CompareRow(stringResource(R.string.field_audio), audioSrc, audioOut ?: "")
                CompareRow(stringResource(R.string.field_audio_rate), rateSrc, rateOut ?: "")
                CompareRow(stringResource(R.string.field_duration), durSrc, durOut ?: "")
                CompareRow(stringResource(R.string.field_size), sizeSrc, sizeOut)
                CompareRow(stringResource(R.string.field_date), dateSrc, dateOut, singleLine = true)
                CompareRow(
                    stringResource(R.string.field_date_source),
                    dateSourceSrc,
                    dateSourceOut,
                    singleLine = true
                )
                CompareRow(stringResource(R.string.field_camera), cameraSrc, cameraOut)
                CompareRow(stringResource(R.string.field_artist), artistSrc, artistOut)
                CompareRow(stringResource(R.string.field_location), locSrc, locOut)
                CompareRow(stringResource(R.string.field_rotation), rotateSrc, rotateOut)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(
                    text = stringResource(R.string.inspector_rotate_override),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val options: List<Int?> = listOf(null, 0, 90, 180, 270)
                    options.forEach { opt ->
                        val label = if (opt == null) {
                            stringResource(R.string.rotate_default_option, settings.defaultRotate)
                        } else {
                            "${opt}°"
                        }
                        FilterChip(
                            selected = item.rotateOverride == opt,
                            onClick = { AppState.setRotateOverride(item.id, opt) },
                            enabled = !AppState.isRunning,
                            label = { Text(label) }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showCommand = !showCommand },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(MkIcons.Console, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.btn_preview_command), maxLines = 1)
                }
                if (showCommand) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.command_preview_output, targetName),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.command_preview_note),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        SelectionContainer {
                            Text(
                                text = preview.commandLine,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.fillMaxWidth().padding(10.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = {
                        if (copyToClipboard(context, "ffmpeg", preview.commandLine)) {
                            AppState.showMessage(UiMessage(R.string.msg_command_copied))
                        }
                    }) {
                        Icon(MkIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.btn_copy))
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { showQuickTest = true },
                    enabled = !AppState.isRunning,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(MkIcons.Play, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.btn_quick_test), maxLines = 1)
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    val outputRef = item.outputRef()
                    if (outputRef != null) {
                        OutlinedButton(onClick = { StorageHelper.openVideo(context, outputRef) }) {
                            Text(stringResource(R.string.action_open))
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { StorageHelper.shareOutputs(context, listOf(outputRef)) }) {
                            Text(stringResource(R.string.action_share))
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                }
            }
        }
    }

    if (showQuickTest) {
        AlertDialog(
            onDismissRequest = { showQuickTest = false },
            title = { Text(stringResource(R.string.quick_test_title)) },
            text = { Text(stringResource(R.string.quick_test_message, AppState.DEFAULT_TEST_SECONDS)) },
            confirmButton = {
                TextButton(onClick = {
                    val started = AppState.startQuickTest(context, item.id, AppState.DEFAULT_TEST_SECONDS)
                    showQuickTest = false
                    if (started) onDismiss()
                }) {
                    Text(stringResource(R.string.quick_test_start))
                }
            },
            dismissButton = {
                TextButton(onClick = { showQuickTest = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun SummaryStat(labelRes: Int, count: Int, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** "Toplam: 31 MB → 49 MB (+%59)"; yüzde biçimi dile göre (TR "-%18", EN "-18%"). */
@Composable
fun totalSizeText(summary: ConversionSummary): String {
    val context = LocalContext.current
    val deltaPercent: Int = if (summary.sourceBytes > 0) {
        (((summary.outputBytes - summary.sourceBytes).toDouble() / summary.sourceBytes.toDouble()) * 100.0).toInt()
    } else {
        0
    }
    val deltaText: String = when {
        deltaPercent > 0 -> stringResource(R.string.summary_size_delta_plus, deltaPercent)
        deltaPercent < 0 -> stringResource(R.string.summary_size_delta_minus, -deltaPercent)
        else -> stringResource(R.string.summary_size_delta_zero)
    }
    return stringResource(
        R.string.summary_total_size,
        formatBytes(context, summary.sourceBytes),
        formatBytes(context, summary.outputBytes),
        deltaText
    )
}

@Composable
fun CompletionSummaryDialog(
    summary: ConversionSummary,
    onOpenFolder: () -> Unit,
    onShareAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.summary_title)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SummaryStat(R.string.summary_success, summary.success, Modifier.weight(1f))
                    SummaryStat(R.string.summary_skipped, summary.skipped, Modifier.weight(1f))
                    SummaryStat(R.string.summary_error, summary.failed, Modifier.weight(1f))
                    SummaryStat(R.string.summary_cancelled, summary.cancelled, Modifier.weight(1f))
                }
                Spacer(Modifier.height(12.dp))
                if (summary.success > 0) {
                    Text(text = totalSizeText(summary), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(4.dp))
                }
                Text(
                    text = stringResource(R.string.summary_elapsed, MetadataHelper.formatDuration(summary.elapsedMs)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                // Butonlar alt alta: yan yana sıkışıp yazının kesilmesini önler.
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (summary.outputRefs.isNotEmpty()) {
                        Button(
                            onClick = onShareAll,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.btn_share_all), maxLines = 1) }
                    }
                    OutlinedButton(
                        onClick = onOpenFolder,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.btn_open_folder), maxLines = 1) }
                    if (summary.failed > 0) {
                        OutlinedButton(
                            onClick = {
                                val count = AppState.retryFailed()
                                AppState.showMessage(
                                    if (count > 0) UiMessage(R.string.msg_retry_count, listOf(count))
                                    else UiMessage(R.string.msg_retry_none)
                                )
                                onDismiss()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.btn_retry_failed), maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                val report = AppState.formatErrorReport(context)
                                if (report.isBlank()) {
                                    AppState.showMessage(UiMessage(R.string.msg_error_report_empty))
                                } else if (copyToClipboard(context, "error-report", report)) {
                                    AppState.showMessage(UiMessage(R.string.msg_error_report_copied))
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.btn_error_report), maxLines = 1) }
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(stringResource(R.string.btn_done), maxLines = 1) }
                }
            }
        },
        confirmButton = {}
    )
}

@Composable
fun AboutDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val version = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }
    val engineState = stringResource(
        if (AppState.engineAvailable) R.string.about_engine_connected else R.string.about_engine_missing
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.about_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.about_version, version),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.about_license),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.about_engine, engineState),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(10.dp))
                TextButton(
                    onClick = {
                        try {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://github.com/alikskn06/MiniCameraMP4Fixer")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(intent)
                        } catch (_: Exception) {
                            // tarayıcı yoksa yoksay
                        }
                    }
                ) {
                    Text(stringResource(R.string.about_github))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    )
}

private fun copyToClipboard(context: Context, label: String, text: String): Boolean = try {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (manager == null) {
        false
    } else {
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    }
} catch (_: Exception) {
    false
}

