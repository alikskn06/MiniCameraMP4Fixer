package com.albus.minicameramp4fixer.ui

import android.content.Context
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.AudioRepair
import com.albus.minicameramp4fixer.core.MetadataHelper
import com.albus.minicameramp4fixer.core.QueueItem

fun formatBytes(context: Context, bytes: Long): String =
    Formatter.formatShortFileSize(context, bytes.coerceAtLeast(0L))

enum class BadgeTone { NEUTRAL, PRIMARY, SUCCESS, WARNING, ERROR }

@Composable
fun MkBadge(text: String, tone: BadgeTone = BadgeTone.NEUTRAL) {
    val scheme = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val bg: Color
    val fg: Color
    when (tone) {
        BadgeTone.NEUTRAL -> {
            bg = scheme.surfaceVariant
            fg = scheme.onSurfaceVariant
        }
        BadgeTone.PRIMARY -> {
            bg = scheme.primaryContainer
            fg = scheme.onPrimaryContainer
        }
        BadgeTone.SUCCESS -> {
            bg = scheme.tertiary.copy(alpha = 0.20f)
            fg = if (dark) scheme.tertiary else Color(0xFF047857)
        }
        BadgeTone.WARNING -> {
            bg = Color(0xFFF59E0B).copy(alpha = 0.20f)
            fg = if (dark) Color(0xFFFBBF24) else Color(0xFFB45309)
        }
        BadgeTone.ERROR -> {
            bg = scheme.error.copy(alpha = 0.18f)
            fg = scheme.error
        }
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(7.dp)) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun QueueItem.isFullRangeItem(): Boolean =
    colorRange.equals("pc", ignoreCase = true) || pixFmt.startsWith("yuvj", ignoreCase = true)

/** Dosya kartındaki renkli kompakt teknik rozetler. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ItemBadges(item: QueueItem, modifier: Modifier = Modifier) {
    val settings = AppState.settingsState
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (item.videoCodec.isNotBlank() || item.width > 0) {
            val label = buildString {
                if (item.videoCodec.isNotBlank()) append(item.shortVideoCodec)
                if (item.width > 0 && item.height > 0) {
                    if (isNotEmpty()) append(" ")
                    append("${item.width}x${item.height}")
                }
            }
            MkBadge(label, BadgeTone.PRIMARY)
        }
        if (item.hasAudio) {
            val audio = buildString {
                append(item.shortAudioCodec.ifBlank { "AUDIO" })
                if (item.sampleRate > 0) append(" ${item.sampleRate} Hz")
            }
            MkBadge(audio)
        }
        if (item.isFullRangeItem()) {
            MkBadge(stringResource(R.string.badge_range_full), BadgeTone.WARNING)
        } else if (item.colorRange.equals("tv", ignoreCase = true)) {
            MkBadge(stringResource(R.string.badge_range_limited))
        }
        val resolved = AppState.resolvedDateFor(item, settings)
        val dateText = MetadataHelper.formatDate(resolved?.local)
        if (dateText != null && resolved != null) {
            val sourceText = stringResource(
                if (resolved.fromEmbedded) R.string.badge_date_source_embedded else R.string.badge_date_source_file
            )
            MkBadge(stringResource(R.string.badge_date_format, dateText, sourceText))
        }
        item.rotateOverride?.let { rotate ->
            if (rotate != 0) MkBadge(stringResource(R.string.badge_rotate_format, rotate), BadgeTone.PRIMARY)
        }
        if (item.verified) MkBadge(stringResource(R.string.badge_exif_ok), BadgeTone.SUCCESS)
    }
}

@Composable
fun SectionCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 8.dp, bottom = 6.dp, top = 10.dp)
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
fun SettingSwitchRow(
    title: String,
    description: String?,
    checked: Boolean,
    enabled: Boolean = true,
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
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
fun SettingValueRow(
    title: String,
    description: String?,
    value: String,
    onClick: (() -> Unit)? = null,
    trailingIcon: ImageVector? = null,
    valueColor: Color = MaterialTheme.colorScheme.primary
) {
    val base = Modifier.fillMaxWidth()
    val clickableModifier = if (onClick != null) base.clickable(onClick = onClick) else base
    Row(
        modifier = clickableModifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (!description.isNullOrBlank()) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 190.dp)
        )
        if (trailingIcon != null) {
            Spacer(Modifier.width(6.dp))
            Icon(imageVector = trailingIcon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (onClick != null) {
            Spacer(Modifier.width(2.dp))
            Icon(imageVector = MkIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@StringRes
fun audioLevelNameRes(level: String): Int = when (level) {
    AudioRepair.LEVEL_LIGHT -> R.string.audio_level_light
    AudioRepair.LEVEL_STRONG -> R.string.audio_level_strong
    else -> R.string.audio_level_off
}

@StringRes
fun audioLevelDescRes(level: String): Int = when (level) {
    AudioRepair.LEVEL_LIGHT -> R.string.audio_level_light_desc
    AudioRepair.LEVEL_STRONG -> R.string.audio_level_strong_desc
    else -> R.string.audio_level_off_desc
}

data class ChoiceOption(val value: String, val label: String)

@Composable
fun ChoiceDialog(
    title: String,
    options: List<ChoiceOption>,
    selectedValue: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(option.value) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = option.value == selectedValue, onClick = { onSelect(option.value) })
                        Spacer(Modifier.width(8.dp))
                        Text(text = option.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
