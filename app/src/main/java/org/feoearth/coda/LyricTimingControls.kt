// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

private const val LyricStepMs = 200L
private const val MaxOffsetMs = 15_000L

@Composable
internal fun LyricTimingControls(
    document: LyricDocument?, active: Boolean, offset: () -> Long, change: (Long) -> Unit,
) {
    // Line-synced lyrics have timestamps even without syllables. Fusion can publish them while loading.
    val timed = remember(document) { document?.lines?.any { !it.isInterlude } == true }
    val enabled = active && timed
    val current = offset()
    val description = remember(current) { String.format(Locale.ROOT, "当前偏移 %+.1f 秒", current / 1000.0) }
    if (timed) {
        Text(description, Modifier.padding(horizontal = 10.dp, vertical = 1.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
    }
    // A single control group. Read the latest persisted offset on each tick so even
    // several taps between recompositions accumulate, including legacy 100 ms offsets.
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TimingButton(PlayerIcons.TimingEarlier, "-0.2s", "歌词快了，延后零点二秒", description,
            enabled && current > -MaxOffsetMs) { change((offset() - LyricStepMs).coerceAtLeast(-MaxOffsetMs)) }
        TimingDivider()
        TimingButton(PlayerIcons.TimingReset, "还原", "还原歌词时间", description,
            enabled, repeatable = false) { change(0L) }
        TimingDivider()
        TimingButton(PlayerIcons.TimingLater, "+0.2s", "歌词慢了，提前零点二秒", description,
            enabled && current < MaxOffsetMs) { change((offset() + LyricStepMs).coerceAtMost(MaxOffsetMs)) }
    }
}

@Composable
private fun TimingDivider() {
    Spacer(Modifier.width(with(LocalDensity.current) { 1.toDp() }).height(22.dp)
        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .15f)))
}

@Composable
private fun RowScope.TimingButton(
    icon: ImageVector, title: String, action: String, description: String,
    enabled: Boolean, repeatable: Boolean = true, click: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    var repeating by remember { mutableStateOf(false) }
    val step by rememberUpdatedState(click)
    LaunchedEffect(repeating, pressed, enabled) {
        if (repeating && pressed && enabled) {
            while (true) {
                delay(135)
                step()
            }
        } else repeating = false
    }
    val ink = MaterialTheme.colorScheme.onSurface
    val tint = ink.copy(alpha = if (enabled) 1f else .43f)
    Column(
        Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(9.dp))
            .semantics { stateDescription = description }
            .combinedClickable(
                interactionSource = interaction, indication = ripple(), role = Role.Button,
                enabled = enabled, onClickLabel = action, onClick = click,
                onLongClick = if (repeatable) ({ click(); repeating = true }) else null,
            ).padding(vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = tint)
        Text(title, color = tint, fontSize = 12.sp, lineHeight = 15.sp)
    }
}
