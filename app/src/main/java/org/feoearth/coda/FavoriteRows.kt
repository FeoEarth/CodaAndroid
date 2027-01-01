// SPDX-License-Identifier: AGPL-3.0-or-later
// Layout follows Coda 0.1.7 NowPlayingAddToPlaylistColumn.swift.
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun PlaylistControl(
    icon: ImageVector, label: String, player: Boolean, enabled: Boolean = true, click: () -> Unit,
) {
    Box(Modifier.size(44.dp).clip(CircleShape).tvControlOutline(CircleShape).clickable(null, pressIndication(PressFeedback.Action),
        enabled = enabled, role = Role.Button, onClick = click), contentAlignment = Alignment.Center) {
        val control = Modifier.size(36.dp).graphicsLayer { alpha = if (enabled) 1f else .38f }
        if (player) {
            Box(control.background(Color.White.copy(alpha = .09f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, label, Modifier.size(22.dp), tint = Color.White)
            }
        } else CompatibleGlassSurface(control, scene = inlineGlassScene, interactive = true) {
            Icon(icon, label, Modifier.align(Alignment.Center).size(22.dp))
        }
    }
}

/** Both local and cloud rows keep their original click/toggle semantics and write guards. */
@Composable
internal fun FavoriteRow(
    title: String, detail: String?, artwork: Track?, included: Boolean?, pending: Boolean, modifier: Modifier,
    local: Boolean = false, queryable: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val mark = animateFloatAsState(if (included == true && !pending) 1f else 0f,
        if (LocalReducedMotion.current) snap() else CodaMotion.press, label = "Playlist membership")
    Column(Modifier.fillMaxWidth()) {
        Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (artwork != null) {
                Artwork(artwork, Modifier.size(48.dp), radius = 9.dp, continuous = true, pixels = 128)
            } else {
                Box(Modifier.size(48.dp).background(CodaRed, ContinuousGlassShape(9.dp)),
                    contentAlignment = Alignment.Center) {
                    Icon(if (local) PlayerIcons.StarFilled else Icons.Default.Favorite, null, Modifier.size(23.dp), Color.White)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!detail.isNullOrBlank()) Text(detail, fontSize = 13.sp, lineHeight = 18.sp,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                when {
                    pending -> CircularProgressIndicator(Modifier.size(19.dp), strokeWidth = 2.dp)
                    queryable -> Text("查询", fontSize = 14.sp, color = colors.primary)
                    else -> SelectionMark(mark, 25.dp, Modifier.size(44.dp))
                }
            }
        }
        HorizontalDivider(Modifier.padding(start = 60.dp), thickness = .5.dp, color = colors.onSurface.copy(alpha = .10f))
    }
}

@Composable
internal fun FavoriteNotice(message: String) {
    Box(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center) {
        Text(message, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun FavoriteLoading() {
    Box(Modifier.fillMaxWidth().height(52.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    }
}
