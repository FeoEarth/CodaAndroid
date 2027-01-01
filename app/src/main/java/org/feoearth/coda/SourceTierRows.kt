// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SourceLabelRow(
    provider: MusicProvider?, modifier: Modifier = Modifier, selected: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(PlatformMarks[provider], null, Modifier.size(16.dp),
            tint = if (selected) colors.primary else colors.onSurfaceVariant)
        content()
    }
}

@Composable
internal fun SourceTierRows(
    rows: List<PlaybackSourceOption>, best: PlaybackSourceOption?, selected: (PlaybackSourceOption) -> Boolean,
    enabled: Boolean, choosing: PlaybackSelection? = null, download: Boolean = false,
    preferred: PlaybackQualityTarget? = null, cached: Set<AudioQuality> = emptySet(),
    onClick: (PlaybackSourceOption) -> Unit,
) {
    val context = LocalContext.current
    rows.forEachIndexed { index, option ->
        key(option.localKey, option.requestedQuality, (option.selection as? PlaybackSelection.Script)?.token,
            selectionPlatform(option)) {
            if (index > 0) SettingsDivider()
            val facts = option.facts
            val current = selected(option)
            val actual = facts?.verifiedQuality
            val nominal = facts?.declaredQuality ?: option.requestedQuality
            val spec = facts?.quality
            val status = when {
                current -> if (download) "已下载" else "播放中"
                choosing == option.selection -> "切换中"
                !download && option.directPlatformChoice() -> "切换播放"
                else -> option.statusLabel()
            }
            val detail = listOfNotNull(
                if (option.localKey != null) option.title else null,
                if (preferred != null && !preferred.highest && preferred.quality == (actual ?: option.requestedQuality))
                    "期望音质" else null,
                if ((actual ?: option.requestedQuality) in cached) "已缓存" else null,
                if (actual != null && nominal != null && nominal != actual) "标称 ${nominal.label}" else null,
                option.offeredQuality?.takeIf { actual == null && it != option.requestedQuality }
                    ?.let { "平台声明可供 ${it.label}" },
                audioFormatLabel(facts?.mime ?: spec?.mime),
                formatSampleRate(facts?.sampleRate ?: spec?.sampleRate),
                (facts?.bitDepth ?: spec?.bitDepth)?.let { "$it bit" },
                (facts?.channels ?: spec?.channels)?.let { "$it 声道" },
                spec?.bitrate?.takeIf { it > 0 }?.let { (if (spec.estimated) "约 " else "") + "${it / 1000} kbps" },
                facts?.bytes?.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) },
                option.error?.takeIf { option.state != PlaybackSourceState.Loading }?.let { redactSecrets(it.take(120)) },
            ).joinToString(" · ")
            val manual = option.state == PlaybackSourceState.AuthorizationRequired &&
                option.selection is PlaybackSelection.Platform && option.requestedQuality == null && !download
            val playable = option.state == PlaybackSourceState.Available && facts != null &&
                !facts.preview && option.error == null
            SourceActionRow(option.qualityTitle(), detail, status, best == option,
                loading = option.state == PlaybackSourceState.Loading || choosing == option.selection,
                enabled = enabled && (option.canQuery || manual || playable && (!current || preferred != null)),
                highlighted = current || option.canQuery, onClick = { onClick(option) })
        }
    }
}

@Composable
internal fun SourceActionRow(
    title: String, detail: String, status: String = "", best: Boolean = false,
    loading: Boolean = false, enabled: Boolean, highlighted: Boolean = false, icon: Painter? = null, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tv = LocalTvEnvironment.current.active
    val action = if (tv) Modifier.tvFocusableSurface(
        shape = ContinuousGlassShape(14.dp), scaleFocused = 1f, enabled = enabled, onClick = onClick,
    ) else Modifier.clickable(enabled, role = Role.Button, onClick = onClick)
    Row(Modifier.fillMaxWidth().heightIn(min = if (tv) 60.dp else 50.dp).then(action)
        .padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp),
            tint = if (highlighted) colors.primary else colors.onSurfaceVariant)
        Column(Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = if (tv) 17.sp else 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, fontSize = 12.sp, lineHeight = 16.sp,
                color = colors.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (loading) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.5.dp)
        val label = if (best) "最佳 · $status" else status
        if (label.isNotBlank()) {
            androidx.compose.animation.Crossfade(label, animationSpec = CodaMotion.fade(), label = "音源状态") {
                Text(it, color = if (best || highlighted) colors.primary else colors.onSurfaceVariant,
                    fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
    }
}
