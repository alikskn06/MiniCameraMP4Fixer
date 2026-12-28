package com.albus.minicameramp4fixer.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.CameraImport
import com.albus.minicameramp4fixer.core.ImportError
import com.albus.minicameramp4fixer.core.ImportResult
import com.albus.minicameramp4fixer.core.ImportStep
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.UiMessage

/** Kameradan aktar: birim seç → klasörü onayla → seçenekler → kopyala / doğrula / sil → bitti. */
@Composable
fun CameraImportScreen(onClose: () -> Unit, onStartConversion: () -> Unit) {
    val context = LocalContext.current
    val step = CameraImport.step
    var confirmDelete by remember { mutableStateOf(false) }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) CameraImport.onFolderPicked(context, uri)
    }
    val destPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) CameraImport.setDestination(context, uri)
    }
    val openPicker: (Uri?) -> Unit = { initial ->
        try {
            folderPicker.launch(initial)
        } catch (_: Exception) {
            AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
        }
    }
    val eject: () -> Unit = {
        if (!CameraImport.openEject(context)) AppState.showMessage(UiMessage(R.string.import_eject_failed))
    }
    // Aktarım sürerken geri tuşu ekranı kapatır; iş arka planda devam eder.
    BackHandler(onBack = onClose)
    LaunchedEffect(CameraImport.ejectRequested) { if (CameraImport.ejectRequested) eject() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(MkIcons.ArrowBack, contentDescription = stringResource(R.string.import_back))
            }
            Text(
                text = stringResource(R.string.import_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(8.dp))
        CameraImport.message?.let {
            Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(8.dp))
        }
        when (step) {
            ImportStep.VOLUMES -> VolumeList(onManual = { openPicker(null) })
            ImportStep.ACCESS -> {
                Body(R.string.import_access_text)
                PrimaryButton(R.string.import_open_dcim, MkIcons.Folder) { openPicker(CameraImport.initialFolderUri()) }
                SecondaryButton(R.string.import_other_volume) { CameraImport.reset() }
            }
            ImportStep.SCANNING -> Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.msg_scanning))
            }
            ImportStep.CONFIRM -> {
                FolderCard()
                if (CameraImport.folder?.files.isNullOrEmpty()) {
                    Body(R.string.import_folder_empty)
                } else {
                    Text(
                        text = stringResource(R.string.import_folder_question),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(8.dp)
                    )
                    PrimaryButton(R.string.import_folder_yes, MkIcons.Check) { CameraImport.confirmFolder(context) }
                }
                SecondaryButton(R.string.import_folder_other) { openPicker(CameraImport.folder?.treeUri) }
            }
            ImportStep.OPTIONS -> {
                FolderCard()
                DestinationCard(onPick = {
                    try {
                        destPicker.launch(CameraImport.options.destTree)
                    } catch (_: Exception) {
                        AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
                    }
                })
                PrimaryButton(
                    R.string.import_copy, MkIcons.Copy,
                    enabled = !AppState.isRunning && CameraImport.filesToCopy().isNotEmpty()
                ) {
                    if (CameraImport.options.deleteAfter) confirmDelete = true else CameraImport.start(context)
                }
                OptionsCard()
                SecondaryButton(R.string.import_folder_other) { openPicker(CameraImport.folder?.treeUri) }
            }
            ImportStep.COPYING, ImportStep.VERIFYING, ImportStep.DELETING -> ProgressCard(step)
            ImportStep.DONE -> CameraImport.result?.let { result ->
                ResultCard(result)
                val canConvert = AppState.hasWork() && !AppState.isRunning
                if (canConvert) PrimaryButton(R.string.import_convert_now, MkIcons.Play) {
                    onClose()
                    onStartConversion()
                }
                if (CameraImport.isConnected(result.volumeId)) {
                    SecondaryButton(R.string.import_eject, onClick = eject)
                    Body(R.string.import_eject_hint)
                }
                SecondaryButton(R.string.import_new) { CameraImport.reset() }
            }
        }
    }

    if (confirmDelete) {
        val count = CameraImport.filesToCopy().size
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.import_delete_title)) },
            text = { Text(stringResource(R.string.import_delete_text, count)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    CameraImport.start(context)
                }) {
                    Text(stringResource(R.string.import_delete_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}

@Composable
private fun VolumeList(onManual: () -> Unit) {
    val context = LocalContext.current
    val volumes = CameraImport.volumes
    Body(if (volumes.isEmpty()) R.string.import_no_volume else R.string.import_pick_volume)
    volumes.forEach { volume ->
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
                .clickable { CameraImport.selectVolume(context, volume) }
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(MkIcons.Usb, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(volume.label, style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = volume.id,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(MkIcons.ChevronRight, contentDescription = null)
            }
        }
    }
    SecondaryButton(R.string.import_manual, onClick = onManual)
}

@Composable
private fun FolderCard() {
    val context = LocalContext.current
    val folder = CameraImport.folder ?: return
    val videos = folder.files.filterNot { it.isPhoto }
    InfoCard {
        Text(folder.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(
                R.string.import_folder_summary, videos.size, formatBytes(context, videos.sumOf { it.sizeBytes })
            )
        )
        val photos = folder.files.size - videos.size
        if (photos > 0) Text(stringResource(R.string.import_folder_photos, photos))
        videos.take(3).forEach {
            val date = MetadataHelper.formatDate(StorageHelper.localDateTimeFromMillis(it.lastModifiedMs))
            Text(
                text = listOfNotNull(it.name, formatBytes(context, it.sizeBytes), date).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (videos.size > 3) Text("…", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DestinationCard(onPick: () -> Unit) {
    val context = LocalContext.current
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
    ) {
        SettingValueRow(
            stringResource(R.string.import_opt_dest), CameraImport.destinationLabel(context), "", onClick = onPick
        )
        if (CameraImport.options.destTree != null) {
            TextButton(onClick = { CameraImport.setDestination(context, null) }) {
                Text(stringResource(R.string.import_opt_dest_reset))
            }
        }
    }
}

@Composable
private fun OptionsCard() {
    val context = LocalContext.current
    val options = CameraImport.options
    val canDelete = CameraImport.canDelete(context)
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
    ) {
        SettingSwitchRow(
            stringResource(R.string.import_opt_queue), stringResource(R.string.import_opt_queue_desc),
            options.queueVideos
        ) { CameraImport.updateOptions(context, options.copy(queueVideos = it)) }
        SettingSwitchRow(
            stringResource(R.string.import_opt_delete),
            stringResource(if (canDelete) R.string.import_opt_delete_desc else R.string.import_opt_delete_readonly),
            options.deleteAfter, enabled = canDelete
        ) { CameraImport.updateOptions(context, options.copy(deleteAfter = it)) }
        SettingSwitchRow(
            stringResource(R.string.import_opt_convert),
            if (AppState.settingsState.deleteOriginalAfterVerify) stringResource(R.string.import_opt_convert_manual) else null,
            options.convertAfter && options.queueVideos,
            enabled = options.queueVideos && !AppState.settingsState.deleteOriginalAfterVerify
        ) { CameraImport.updateOptions(context, options.copy(convertAfter = it)) }
        SettingSwitchRow(
            stringResource(R.string.import_opt_eject), stringResource(R.string.import_opt_eject_desc),
            options.ejectAfter
        ) { CameraImport.updateOptions(context, options.copy(ejectAfter = it)) }
    }
}

@Composable
private fun ProgressCard(step: ImportStep) {
    val context = LocalContext.current
    InfoCard {
        Text(
            text = stringResource(
                when (step) {
                    ImportStep.VERIFYING -> R.string.import_verifying
                    ImportStep.DELETING -> R.string.import_deleting
                    else -> R.string.import_copying
                }
            ) + " ${CameraImport.progressIndex}/${CameraImport.progressCount}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(CameraImport.progressFile, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(progress = { CameraImport.progress }, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        val percent = "%${(CameraImport.progress * 100).toInt()}"
        Text(
            text = if (step == ImportStep.DELETING || CameraImport.speedBytes <= 0) percent else stringResource(
                R.string.import_progress, percent, formatBytes(context, CameraImport.speedBytes),
                MetadataHelper.formatDuration(CameraImport.etaSeconds * 1000)
            ),
            style = MaterialTheme.typography.bodySmall
        )
    }
    Body(R.string.import_keep_plugged)
    SecondaryButton(R.string.cancel) { CameraImport.cancel() }
}

@Composable
private fun ResultCard(result: ImportResult) {
    val context = LocalContext.current
    val ok = result.error == null && !result.cancelled && result.failed == 0
    InfoCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (ok) MkIcons.CheckCircle else MkIcons.Warning, contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(
                    when {
                        result.error == ImportError.NO_SPACE -> R.string.import_err_space
                        result.error == ImportError.DISCONNECTED -> R.string.import_err_disconnected
                        result.error != null -> R.string.import_err_unreadable
                        result.cancelled -> R.string.import_cancelled
                        ok -> R.string.import_done_ok
                        else -> R.string.import_done_problem
                    }
                ),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.import_done_counts, result.copied, result.alreadyThere, result.failed) +
                if (result.bytes > 0) " · ${formatBytes(context, result.bytes)}" else ""
        )
        if (result.deleteRequested) {
            Text(
                if (result.deleted > 0) stringResource(R.string.import_done_deleted, result.deleted)
                else stringResource(R.string.import_done_not_deleted)
            )
        }
        if (result.volumeId.isNotEmpty() && !CameraImport.isConnected(result.volumeId)) {
            Text(stringResource(R.string.import_unplug_ok), color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun InfoCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), content = content)
    }
}

@Composable
private fun Body(@StringRes text: Int) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(8.dp)
    )
}

@Composable
private fun PrimaryButton(@StringRes text: Int, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(54.dp)) {
        Icon(icon, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(text))
    }
}

@Composable
private fun SecondaryButton(@StringRes text: Int, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp)) {
        Text(stringResource(text))
    }
}
