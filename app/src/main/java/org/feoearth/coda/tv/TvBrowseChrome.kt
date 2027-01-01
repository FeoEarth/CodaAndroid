// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class TvPlayerInitialTab { Lyrics, Queue, Comments, Favorite, Info, Artwork }

@Composable
internal fun TvTopBar(
    title: String,
    tab: PhoneTab,
    canGoBack: Boolean,
    coverFlowAvailable: Boolean,
    showingCoverFlow: Boolean,
    connectEnabled: Boolean,
    connectOnlineCount: Int,
    topBarFocusRequester: FocusRequester?,
    onAccounts: () -> Unit,
    onBack: () -> Unit,
    onToggleCoverFlow: () -> Unit,
    onTab: (PhoneTab) -> Unit,
    playing: Boolean,
    onNowPlaying: (() -> Unit)?,
    nowPlayingFocus: FocusRequester?,
    onQueue: (() -> Unit)?,
    onOpenConnect: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth().focusGroup()) {
        val compact = maxWidth < 700.dp
        // Keep Now Playing reachable even when four trailing actions share a short row.
        val iconsOnly = maxWidth < 480.dp
        val button = when {
            iconsOnly -> 30.dp
            compact -> 34.dp
            else -> 42.dp
        }
        val showPlayingTitle = maxWidth >= 360.dp
        val reserveActionWidth = iconsOnly || (onNowPlaying != null && maxWidth < 580.dp)
        val padding = when {
            maxWidth < 580.dp -> 5.dp
            compact -> 10.dp
            onNowPlaying != null -> 15.dp
            else -> 22.dp
        }
        Row(Modifier.fillMaxWidth().height(if (compact) 44.dp else 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                if (canGoBack) {
                    TvGlassIconButton(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.nav_back), onBack,
                        size = button, iconSize = 26.dp,
                    )
                    if (!iconsOnly) Text(
                        title, Modifier.padding(end = 10.dp), fontSize = if (compact) 15.sp else 18.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                } else if (!iconsOnly) {
                    Text("Coda", fontWeight = FontWeight.Bold, letterSpacing = (-.8).sp, fontSize = if (compact) 19.sp else 23.sp)
                }
            }
            Row(
                Modifier.background(colors.onSurface.copy(alpha = .08f), CircleShape).padding(3.dp).focusGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PhoneTab.entries.forEach { destination ->
                    val current = destination == tab
                    TvControl(
                        onClick = { onTab(destination) },
                        label = if (iconsOnly) destination.title else null,
                        selected = current,
                        focusRequester = topBarFocusRequester.takeIf { current },
                        tint = colors.onSurface.copy(alpha = .78f),
                    ) {
                        if (iconsOnly) {
                            Icon(destination.icon, null, Modifier.size(32.dp).padding(7.dp))
                        } else Text(
                            destination.title, Modifier.padding(horizontal = padding, vertical = if (compact) 6.dp else 8.dp),
                            fontSize = if (compact) 14.sp else 17.sp, lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1,
                        )
                    }
                }
                if (onNowPlaying != null) {
                    TvControl(
                        onNowPlaying, label = stringResource(R.string.tv_now_playing),
                        focusRequester = nowPlayingFocus, onMenuAction = onQueue,
                    ) {
                        Row(
                            Modifier.height(if (compact) 32.dp else 36.dp).padding(horizontal = if (compact) 10.dp else 15.dp),
                            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (playing) PlayingIndicator(true, tint = LocalContentColor.current)
                            else PlaybackGlyph(playing = true, size = 15.dp, tint = LocalContentColor.current, announce = false)
                            if (showPlayingTitle) Text(stringResource(R.string.tv_now_playing),
                                fontSize = if (compact) 14.sp else 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
            }
            Row(
                if (reserveActionWidth) Modifier else Modifier.weight(1f),
                horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically,
            ) {
                if (coverFlowAvailable) {
                    TvGlassIconButton(
                        if (showingCoverFlow) PlayerIcons.Grid else PlayerIcons.CoverFlow,
                        stringResource(if (showingCoverFlow) R.string.nav_standard_style else R.string.nav_cover_flow),
                        onToggleCoverFlow, size = button,
                    )
                }
                TvBrowseActions(connectEnabled, connectOnlineCount, onOpenConnect, onAccounts, onSettings, button)
            }
        }
    }
}

@Composable
private fun TvBrowseActions(
    connectEnabled: Boolean,
    onlineCount: Int,
    onOpenConnect: () -> Unit,
    onAccounts: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    size: Dp,
) {
    val colors = MaterialTheme.colorScheme
    TvGlassIconButton(
        TvIcons.Wifi,
        if (onlineCount > 0) stringResource(R.string.tv_connected_devices, onlineCount)
        else stringResource(R.string.tv_connect_title),
        onOpenConnect, size = size,
        tint = when {
            onlineCount > 0 -> Color(0xFF30B968)
            connectEnabled -> colors.onSurface
            else -> colors.onSurfaceVariant
        },
    )
    TvGlassIconButton(Icons.Default.AccountCircle, stringResource(R.string.nav_accounts), onAccounts, size = size)
    TvControl(
        onClick = { onSettings(SettingsPage.Overview) }, modifier = Modifier.size(size),
        label = stringResource(R.string.nav_settings),
        onMenuAction = { onSettings(SettingsPage.Diagnostics) },
    ) {
        Icon(Icons.Outlined.Settings, null, Modifier.size(20.dp))
    }
}
