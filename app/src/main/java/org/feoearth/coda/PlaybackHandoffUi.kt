// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.*
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun SyncDeviceMark(name: String) {
    val tint = MaterialTheme.colorScheme.primary
    Box(Modifier.size(28.dp).background(tint.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
        val icon = Modifier.size(16.dp)
        when {
            name.contains("phone", true) -> PlaybackDeviceGlyph(PlaybackDeviceKind.Local, false, tint, icon)
            name.contains("pad", true) || name.contains("tablet", true) ->
                PlaybackDeviceGlyph(PlaybackDeviceKind.Local, true, tint, icon)
            name.contains("mac", true) || name.contains("desktop", true) ->
                PlaybackDeviceGlyph(PlaybackDeviceKind.Display, false, tint, icon)
            else -> Icon(SettingsIcons.Devices, null, icon, tint)
        }
    }
}

@Composable
internal fun PlaybackHandoffBanner(sync: DeviceSync, available: Boolean) {
    val offer = if (available && sync.connected && sync.enabled(SyncDomain.Playback)) sync.offer else null
    val reduced = LocalReducedMotion.current
    AnimatedContent(offer, contentKey = { it?.deviceID }, label = "Playback handoff",
        transitionSpec = {
            if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
            else ((slideInVertically(spring(dampingRatio = .8f)) { -it } + fadeIn()) togetherWith
                (slideOutVertically { -it } + fadeOut())).using(null)
        }) { item ->
        if (item != null) {
            CompatibleGlassSurface(Modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp).fillMaxWidth()
                .semantics { liveRegion = LiveRegionMode.Polite },
                role = GlassRole.Toast, blocksTouches = true) {
                HandoffRow(sync, item, Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), banner = true)
            }
        }
    }
}

internal fun LazyListScope.playbackHandoffList(sync: DeviceSync) {
    if (!sync.connected || !sync.enabled(SyncDomain.Playback)) return
    items(sync.offers, key = { "handoff:${it.deviceID}" }) { offer ->
        HandoffRow(sync, offer, Modifier.padding(vertical = 4.dp)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = .04f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp))
    }
}

@Composable
internal fun HandoffRow(sync: DeviceSync, offer: PlaybackOffer, modifier: Modifier, banner: Boolean = false) {
    val name = offer.device.ifBlank { stringResource(R.string.device_sync_device_unknown) }
    val colors = MaterialTheme.colorScheme
    val toast = rememberCodaToast()
    var requested by remember(offer.deviceID) { mutableStateOf(false) }
    val working = sync.working
    LaunchedEffect(working, requested) {
        if (requested && !working) {
            requested = false
            sync.status?.takeIf { it.failed }?.let { toast(it.message) }
        }
    }
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        SyncDeviceMark(name)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(if (banner) stringResource(R.string.device_sync_from, name) else name,
                color = colors.onSurface, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(offer.track.title, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 17.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!banner) {
                val date = if (offer.updatedAt > 0L) " · ${syncDate(offer.updatedAt)}" else ""
                Text(timeText(offer.position) + date, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        TextButton(onClick = {
            requested = true
            sync.resume(offer)
        }, enabled = !working && !requested, contentPadding = PaddingValues(0.dp)) {
            val tint = if (banner) CodaRed else colors.primary.copy(alpha = .12f)
            val ink = if (banner) Color.White else colors.primary
            Box(Modifier.background(tint, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.device_sync_resume), color = if (requested) Color.Transparent
                    else if (working) ink.copy(alpha = .5f) else ink, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold)
                if (requested) CircularProgressIndicator(Modifier.size(15.dp), color = ink, strokeWidth = 2.dp)
            }
        }
        if (banner) IconButton(onClick = { sync.dismiss(offer) }) {
            Icon(Icons.Default.Close, stringResource(R.string.device_sync_dismiss),
                Modifier.size(22.dp).background(colors.onSurface.copy(alpha = .06f), CircleShape).padding(4.dp),
                tint = colors.onSurfaceVariant)
        }
    }
}
