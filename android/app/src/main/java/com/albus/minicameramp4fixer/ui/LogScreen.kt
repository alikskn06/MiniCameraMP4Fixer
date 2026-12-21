package com.albus.minicameramp4fixer.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.ConversionSummary
import com.albus.minicameramp4fixer.core.LogEntry
import com.albus.minicameramp4fixer.core.LogLevel
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.UiMessage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val logTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

@Composable
fun LogScreen() {
    val context = LocalContext.current
    val logs = AppState.logs
    val summary = AppState.summary
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { copyLogs(context) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(MkIcons.Copy, contentDescription = null, modifier = Modifier.width(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.btn_copy), maxLines = 1)
            }
            OutlinedButton(
                onClick = { shareLogs(context) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(MkIcons.Share, contentDescription = null, modifier = Modifier.width(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.action_share), maxLines = 1)
            }
            OutlinedButton(
                onClick = { AppState.clearLogs() },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Icon(MkIcons.Delete, contentDescription = null, modifier = Modifier.width(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.btn_clear), maxLines = 1)
            }
        }
        if (summary != null) {
            SummaryCard(summary)
            Spacer(Modifier.height(8.dp))
        }
        if (logs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                contentPadding = PaddingValues(bottom = 16.dp, top = 4.dp)
            ) {
                itemsIndexed(logs, key = { _, item -> item.id }) { _, entry -> LogRow(entry) }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val dark = isSystemInDarkTheme()
    val color = when (entry.level) {
        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
        LogLevel.WARN -> if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
        LogLevel.ERROR -> MaterialTheme.colorScheme.error
    }
    val time = remember(entry.timeMs) {
        Instant.ofEpochMilli(entry.timeMs).atZone(ZoneId.systemDefault()).toLocalTime().format(logTimeFormatter)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
        Text(
            text = time,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(62.dp)
        )
        Text(
            text = entry.message,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SummaryCard(summary: ConversionSummary) {
    val context = LocalContext.current
    val deltaPercent: Int = if (summary.sourceBytes > 0) {
        (((summary.outputBytes - summary.sourceBytes).toDouble() / summary.sourceBytes.toDouble()) * 100.0).toInt()
    } else {
        0
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                text = stringResource(R.string.summary_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MkBadge("${summary.success} ${stringResource(R.string.summary_success)}", BadgeTone.SUCCESS)
                MkBadge("${summary.skipped} ${stringResource(R.string.summary_skipped)}", BadgeTone.NEUTRAL)
                MkBadge("${summary.failed} ${stringResource(R.string.summary_error)}", BadgeTone.ERROR)
                MkBadge("${summary.cancelled} ${stringResource(R.string.summary_cancelled)}", BadgeTone.WARNING)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(
                    R.string.summary_total_size,
                    formatBytes(context, summary.sourceBytes),
                    formatBytes(context, summary.outputBytes),
                    deltaPercent
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = stringResource(R.string.summary_elapsed, MetadataHelper.formatDuration(summary.elapsedMs)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun copyLogs(context: Context) {
    val text = AppState.logsAsText()
    try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        manager?.setPrimaryClip(ClipData.newPlainText("MiniCameraMP4Fixer log", text))
        AppState.showMessage(UiMessage(R.string.msg_log_copied))
    } catch (_: Exception) {
        // pano erişimi yoksa yoksay
    }
}

private fun shareLogs(context: Context) {
    val text = AppState.logsAsText()
    if (text.isBlank()) return
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        // paylaşım yoksa yoksay
    }
}
