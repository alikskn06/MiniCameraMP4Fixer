package com.albus.minicameramp4fixer.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.CameraImport
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.ItemStatus
import com.albus.minicameramp4fixer.core.MediaEngine
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.QueueItem
import com.albus.minicameramp4fixer.core.QueueSort
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.ThumbnailCache
import com.albus.minicameramp4fixer.core.UiMessage

/** Motor rozeti için kısa etiket: MediaCodec / CPU / FFmpeg Bağlı Değil. */
fun engineShortLabelRes(settings: ConversionSettings): Int = when {
    !AppState.engineAvailable -> R.string.engine_missing
    MediaEngine.isCpuOnly(settings.mode) -> R.string.engine_cpu
    settings.gpuUserPref && MediaEngine.hardwareAvcCached() -> R.string.engine_mediacodec
    else -> R.string.engine_cpu
}

fun dateSourceShortRes(dateSource: String): Int = when (dateSource) {
    ConversionSettings.DATE_FILE -> R.string.date_source_short_file
    ConversionSettings.DATE_EMBEDDED -> R.string.date_source_short_embedded
    ConversionSettings.DATE_MANUAL -> R.string.date_source_short_manual
    else -> R.string.date_source_short_smart
}

fun sortLabelRes(sort: QueueSort): Int = when (sort) {
    QueueSort.ADDED -> R.string.queue_sort_added
    QueueSort.NAME_ASC -> R.string.queue_sort_name_asc
    QueueSort.NAME_DESC -> R.string.queue_sort_name_desc
    QueueSort.DATE_ASC -> R.string.queue_sort_date_asc
    QueueSort.DATE_DESC -> R.string.queue_sort_date_desc
    QueueSort.SIZE_DESC -> R.string.queue_sort_size_desc
}

@Composable
fun QueueScreen(
    onPickVideos: () -> Unit,
    onPickFolder: () -> Unit,
    onImportCamera: () -> Unit,
    onShowModeSheet: () -> Unit,
    onPickOutputFolder: () -> Unit,
    onInspect: (Long) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val context = LocalContext.current
    val settings = AppState.settingsState
    val queue = AppState.queue
    val isRunning = AppState.isRunning
    var showSortDialog by remember { mutableStateOf(false) }
    val sortedQueue = AppState.sortedItems(queue.toList())
    val recoverableCount = AppState.recoverable.size
    Column(Modifier.fillMaxSize()) {
        QuickSettingsCard(
            settings = settings,
            isRunning = isRunning,
            queueEmpty = queue.isEmpty(),
            onShowModeSheet = onShowModeSheet,
            onPickOutputFolder = onPickOutputFolder
        )
        // Uygulama yeniden açıldığında kuyruk boştur; şerit o durumda da görünmeli.
        if (recoverableCount > 0 && !isRunning) RecoveryBanner(recoverableCount)
        val busy = CameraImport.isBusy
        if (busy) {
            ImportBanner(stringResource(R.string.import_banner_running, (CameraImport.progress * 100).toInt()), onImportCamera)
        } else if (!isRunning) {
            CameraImport.knownCamera?.let { ImportBanner(stringResource(R.string.import_banner_known, it.label), onImportCamera) }
        }
        if (queue.isEmpty()) {
            EmptyQueue(
                modifier = Modifier.weight(1f),
                onPickVideos = onPickVideos,
                onPickFolder = onPickFolder,
                onImportCamera = onImportCamera
            )
        } else {
            QueueHeaderRow(onPickVideos = onPickVideos, onImportCamera = onImportCamera, onShowSort = { if (!isRunning) showSortDialog = true })
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(sortedQueue, key = { it.id }) { item ->
                    QueueItemCard(item = item, isRunning = isRunning, onInspect = { onInspect(item.id) })
                }
            }
        }
        BottomControlBar(onStart = onStart, onStop = onStop)
    }
    if (showSortDialog) {
        ChoiceDialog(
            title = stringResource(R.string.setting_queue_sort),
            options = QueueSort.entries.map { sort ->
                ChoiceOption(sort.name, stringResource(sortLabelRes(sort)))
            },
            selectedValue = AppState.sortMode.name,
            onSelect = { value ->
                QueueSort.entries.firstOrNull { it.name == value }?.let { AppState.applySort(it) }
                showSortDialog = false
            },
            onDismiss = { showSortDialog = false }
        )
    }
}

/** Tanınan kamera takılıyken ya da aktarım sürerken aktarma ekranına götürür. */
@Composable
private fun ImportBanner(text: String, onClick: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).clickable(onClick = onClick)
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(MkIcons.Usb, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Icon(MkIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun RecoveryBanner(count: Int) {
    val context = LocalContext.current
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .clickable {
                val restored = AppState.restoreRecoveredQueue(context)
                if (restored > 0) {
                    AppState.showMessage(UiMessage(R.string.msg_recovered_queue, listOf(restored)))
                } else {
                    AppState.showMessage(UiMessage(R.string.queue_recovery_none))
                }
            }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(MkIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.queue_recover_banner_format, count),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.btn_recover_queue),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun QuickSettingsCard(
    settings: ConversionSettings,
    isRunning: Boolean,
    queueEmpty: Boolean,
    onShowModeSheet: () -> Unit,
    onPickOutputFolder: () -> Unit
) {
    val context = LocalContext.current
    // Kuyruk boşken kart açık, doluyken varsayılan kapalı; kullanıcı oktan açıp kapatabilir.
    var expanded by remember(queueEmpty) { mutableStateOf(queueEmpty) }
    val customOutput = !settings.outputTreeUri.isNullOrBlank()
    val outputLabel = settings.outputTreeLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.output_folder_value)
    val modeName = stringResource(MediaEngine.metaFor(settings.mode).nameRes)
    val cpuOnly = MediaEngine.isCpuOnly(settings.mode)
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .padding(bottom = 8.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { expanded = !expanded }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_section_quick),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = MkIcons.ChevronRight,
                    contentDescription = stringResource(R.string.quick_toggle_expand),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(if (expanded) 90f else 0f)
                )
            }
            if (!expanded) return@Column
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !isRunning) { onShowModeSheet() }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = MkIcons.Tune,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.setting_mode),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = modeName,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = MkIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !isRunning) { onPickOutputFolder() }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = MkIcons.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.setting_output_folder),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = outputLabel,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (customOutput) {
                    IconButton(
                        onClick = { if (!isRunning) AppState.clearOutputTree(context) },
                        enabled = !isRunning,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = MkIcons.Refresh,
                            contentDescription = stringResource(R.string.btn_reset_output_folder),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Icon(
                    imageVector = MkIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(Modifier.height(4.dp))

            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.setting_rotate),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(0, 90, 180, 270).forEach { deg ->
                    QuickChoiceChip(
                        label = stringResource(R.string.badge_rotate_format, deg),
                        selected = settings.defaultRotate == deg,
                        enabled = !isRunning,
                        modifier = Modifier.weight(1f),
                        onClick = { AppState.updateSettings(context) { it.copy(defaultRotate = deg) } }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.setting_date_source),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    ConversionSettings.DATE_SMART,
                    ConversionSettings.DATE_FILE,
                    ConversionSettings.DATE_EMBEDDED,
                    ConversionSettings.DATE_MANUAL
                ).forEach { source ->
                    QuickChoiceChip(
                        label = stringResource(dateSourceShortRes(source)),
                        selected = settings.dateSource == source,
                        enabled = !isRunning,
                        modifier = Modifier.weight(1f),
                        onClick = { AppState.updateSettings(context) { it.copy(dateSource = source) } }
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.quick_gpu_label),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (cpuOnly) {
                    MkBadge(stringResource(R.string.mode_cpu_locked), BadgeTone.WARNING)
                    Spacer(Modifier.width(8.dp))
                }
                Switch(
                    checked = !cpuOnly && settings.gpuUserPref,
                    onCheckedChange = { checked ->
                        AppState.updateSettings(context) { it.copy(gpuUserPref = checked) }
                    },
                    enabled = !cpuOnly && !isRunning
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.setting_audio_level),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AudioRepair.LEVELS.forEach { level ->
                    QuickChoiceChip(
                        label = stringResource(audioLevelNameRes(level)),
                        selected = settings.audioLevel == level,
                        enabled = !isRunning,
                        modifier = Modifier.weight(1f),
                        onClick = { AppState.updateSettings(context) { it.copy(audioLevel = level) } }
                    )
                }
            }
        }
    }
}

/** Hızlı Ayarlar kartındaki eşit genişlikli, tek satır etiketli seçim çipi. */
@Composable
private fun QuickChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) scheme.primaryContainer else scheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = (if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant)
                .copy(alpha = if (enabled) 1f else 0.5f),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun EmptyQueue(
    modifier: Modifier,
    onPickVideos: () -> Unit,
    onPickFolder: () -> Unit,
    onImportCamera: () -> Unit
) {
    val context = LocalContext.current
    val lastTreeUri = AppState.settingsState.lastSourceTreeUri
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = MkIcons.Film,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(44.dp)
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.queue_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onPickVideos,
            enabled = !AppState.isRunning && !AppState.scanning,
            modifier = Modifier.fillMaxWidth().height(54.dp)
        ) {
            Icon(MkIcons.Add, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.btn_pick_videos))
        }
        Spacer(Modifier.height(10.dp))
        FilledTonalButton(
            onClick = onImportCamera,
            enabled = !AppState.isRunning,
            modifier = Modifier.fillMaxWidth().height(54.dp)
        ) {
            Icon(MkIcons.Usb, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.import_title))
        }
        Spacer(Modifier.height(10.dp))
        FilledTonalButton(
            onClick = onPickFolder,
            enabled = !AppState.isRunning && !AppState.scanning,
            modifier = Modifier.fillMaxWidth().height(54.dp)
        ) {
            Icon(MkIcons.Folder, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.btn_pick_folder))
        }
        if (!lastTreeUri.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    val uri = runCatching { Uri.parse(lastTreeUri) }.getOrNull()
                    if (uri != null) {
                        AppState.addFromTree(context, uri)
                    } else {
                        AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
                    }
                },
                enabled = !AppState.isRunning && !AppState.scanning,
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) {
                Icon(MkIcons.Search, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_scan_last_folder))
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.hint_share_from_gallery),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.sd_card_picker_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (AppState.scanning) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.msg_scanning), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun QueueHeaderRow(onPickVideos: () -> Unit, onImportCamera: () -> Unit, onShowSort: () -> Unit) {
    val context = LocalContext.current
    val queue = AppState.queue
    val totalBytes = queue.sumOf { it.sizeBytes }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.queue_summary_format, queue.size, formatBytes(context, totalBytes)),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (AppState.scanning) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        }
        IconButton(onClick = onShowSort, enabled = !AppState.isRunning && queue.size > 1) {
            Icon(
                imageVector = MkIcons.Sort,
                contentDescription = stringResource(R.string.setting_queue_sort)
            )
        }
        IconButton(onClick = onImportCamera, enabled = !AppState.isRunning) {
            Icon(MkIcons.Usb, contentDescription = stringResource(R.string.import_title))
        }
        TextButton(onClick = onPickVideos, enabled = !AppState.isRunning) {
            Icon(MkIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.btn_add))
        }
        TextButton(
            onClick = {
                ThumbnailCache.evictAll()
                AppState.clearQueue()
            },
            enabled = !AppState.isRunning && queue.isNotEmpty()
        ) {
            Text(stringResource(R.string.btn_clear))
        }
    }
}

@Composable
private fun QueueItemCard(item: QueueItem, isRunning: Boolean, onInspect: () -> Unit) {
    val context = LocalContext.current
    val runningThis = item.status == ItemStatus.RUNNING
    val thumbnail = item.thumbnail ?: ThumbnailCache.get(item.uri.toString())?.asImageBitmap()
    val outputSummary = when {
        item.outputName.isNullOrBlank() && item.outputFilePath.isNullOrBlank() -> null
        item.outputFilePath.isNullOrBlank() -> item.outputName
        item.outputName.isNullOrBlank() -> item.outputFilePath
        else -> "${item.outputName} · ${item.outputFilePath}"
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .width(132.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    if (thumbnail != null) {
                        Image(
                            bitmap = thumbnail,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = MkIcons.Film,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(
                            R.string.item_duration_size_format,
                            MetadataHelper.formatDuration(item.durationMs),
                            formatBytes(context, item.sizeBytes)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(5.dp))
                    StatusBadge(item.status, item.isTestResult)
                }
            }
            Spacer(Modifier.height(8.dp))
            ItemBadges(item, Modifier.fillMaxWidth())
            if (runningThis) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { item.progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        text = stringResource(R.string.item_progress_percent_format, (item.progress * 100f).toInt()),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = stringResource(
                            R.string.item_speed_eta_format,
                            item.speedText.ifBlank { "—" },
                            item.etaText.ifBlank { "—" }
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            item.errorMessage?.let { message ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if ((item.status == ItemStatus.DONE || item.status == ItemStatus.SKIPPED) && outputSummary != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = outputSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = onInspect,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(MkIcons.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_inspect))
                }
                if (item.status != ItemStatus.RUNNING && !isRunning) {
                    TextButton(
                        onClick = {
                            ThumbnailCache.remove(item.uri.toString())
                            AppState.removeItem(item.id)
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(MkIcons.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_remove))
                    }
                }
                Spacer(Modifier.weight(1f))
                val outputRef = item.outputRef()
                if (item.status == ItemStatus.DONE && outputRef != null) {
                    TextButton(
                        onClick = { StorageHelper.openVideo(context, outputRef) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(MkIcons.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_open))
                    }
                    TextButton(
                        onClick = { StorageHelper.shareOutputs(context, listOf(outputRef)) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(MkIcons.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_share))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: ItemStatus, isTestResult: Boolean) {
    val res: Int
    val tone: BadgeTone
    when (status) {
        ItemStatus.PENDING -> {
            res = R.string.status_pending
            tone = BadgeTone.NEUTRAL
        }
        ItemStatus.RUNNING -> {
            res = R.string.status_running
            tone = BadgeTone.PRIMARY
        }
        ItemStatus.DONE -> {
            res = if (isTestResult) R.string.status_test_done else R.string.status_done
            tone = if (isTestResult) BadgeTone.PRIMARY else BadgeTone.SUCCESS
        }
        ItemStatus.SKIPPED -> {
            res = R.string.status_skipped
            tone = BadgeTone.NEUTRAL
        }
        ItemStatus.ERROR -> {
            res = R.string.status_error
            tone = BadgeTone.ERROR
        }
        ItemStatus.CANCELLED -> {
            res = R.string.status_cancelled
            tone = BadgeTone.WARNING
        }
    }
    MkBadge(stringResource(res), tone)
}

@Composable
private fun BottomControlBar(onStart: () -> Unit, onStop: () -> Unit) {
    val queue = AppState.queue
    val isRunning = AppState.isRunning
    val total = queue.size
    val doneCount = queue.count { it.isFinished }
    val progress = if (isRunning) {
        AppState.totalProgress
    } else if (total > 0) {
        doneCount.toFloat() / total.toFloat()
    } else {
        0f
    }
    val activeItem = queue.firstOrNull { it.status == ItemStatus.RUNNING }
    val showProgress = isRunning || progress > 0f
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp,
        shadowElevation = 8.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            if (isRunning || total > 0) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (total > 0) {
                            stringResource(R.string.bottom_progress_format, doneCount, total, (progress * 100f).toInt())
                        } else {
                            ""
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    if (activeItem != null && isRunning) {
                        Text(
                            text = stringResource(
                                R.string.item_speed_eta_format,
                                activeItem.speedText.ifBlank { "—" },
                                activeItem.etaText.ifBlank { "—" }
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
            if (showProgress) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
            } else {
                Spacer(Modifier.height(4.dp))
            }
            if (isRunning) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Icon(MkIcons.Stop, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.btn_stop), style = MaterialTheme.typography.titleMedium)
                }
            } else {
                Button(
                    onClick = onStart,
                    enabled = AppState.hasWork() && !AppState.scanning,
                    modifier = Modifier.fillMaxWidth().height(52.dp)
                ) {
                    Icon(MkIcons.Play, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.btn_start), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}


