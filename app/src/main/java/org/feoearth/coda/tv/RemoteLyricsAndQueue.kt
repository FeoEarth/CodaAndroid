// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Read the independent TV session without replacing a playing phone queue.
 */
@Composable
internal fun RemoteLyricsAndQueue(
    remote: TvRemoteClient,
    session: TvRemoteSessionState,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    var subTab by remember { mutableIntStateOf(0) } // 0 = Lyrics, 1 = Queue
    val lyricListState = rememberLazyListState()
    var userScrolledUntil by remember { mutableLongStateOf(0L) }

    LaunchedEffect(lyricListState.isScrollInProgress) {
        if (lyricListState.isScrollInProgress) {
            userScrolledUntil = System.currentTimeMillis() + 4_500L
        }
    }

    val activeLyricIndex = remember(session.lyrics, session.playback.positionMs) {
        val pos = session.playback.positionMs
        session.lyrics.indexOfLast { it.timeMs <= pos + 180L }
    }
    LaunchedEffect(activeLyricIndex, subTab) {
        if (subTab == 0 && activeLyricIndex >= 0 && session.lyrics.isNotEmpty() &&
            System.currentTimeMillis() >= userScrolledUntil
        ) {
            lyricListState.animateScrollToItem((activeLyricIndex - 2).coerceAtLeast(0))
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CodaSegmentedControl(listOf("歌词", "待播队列"), subTab, "电视播放内容") { subTab = it }

        if (subTab == 0) {
            if (session.lyrics.isEmpty()) {
                EmptyRemoteBox("当前曲目暂无同步歌词")
            } else {
                LazyColumn(
                    state = lyricListState,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(session.lyrics, key = { idx, line -> "${line.timeMs}:$idx" }) { idx, line ->
                        val active = idx == activeLyricIndex
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (active) colors.primary.copy(alpha = if (dark) 0.20f else 0.12f)
                                    else Color.Transparent,
                                )
                                .clickable {
                                    remote.sendCommand("seek", mapOf("positionMs" to line.timeMs))
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = line.text.ifBlank { "♪" },
                                fontSize = if (active) 16.sp else 14.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                color = if (active) colors.primary else colors.onSurface.copy(alpha = 0.78f),
                            )
                            if (line.translation.isNotBlank()) {
                                Text(
                                    text = line.translation,
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            if (session.queue.isEmpty()) {
                EmptyRemoteBox("电视待播队列为空")
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = { remote.sendCommand("queue_clear") }) {
                        Text("清空待播", fontSize = 12.sp)
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp, max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    itemsIndexed(session.queue, key = { _, item -> item.slotId }) { idx, item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (item.current) colors.primary.copy(alpha = if (dark) 0.18f else 0.11f)
                                    else colors.onSurface.copy(alpha = if (dark) 0.055f else 0.035f),
                                )
                                .clickable { remote.sendCommand("queue_play", mapOf("slotId" to item.slotId)) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Artwork(
                                track = Track("q-${item.slotId}", item.title, item.artist, artwork = item.artwork.ifBlank { null }),
                                modifier = Modifier.size(40.dp),
                                radius = 8.dp,
                                pixels = 120,
                                continuous = true,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    fontSize = 14.sp,
                                    fontWeight = if (item.current) FontWeight.Bold else FontWeight.Medium,
                                    color = if (item.current) colors.primary else colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = item.artist,
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (idx > 0) {
                                IconButton(
                                    onClick = { remote.sendCommand("queue_move", mapOf("slotId" to item.slotId, "from" to item.index, "to" to item.index - 1)) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(Icons.Default.KeyboardArrowUp, "上移", Modifier.size(18.dp))
                                }
                            }
                            if (idx < session.queue.lastIndex) {
                                IconButton(
                                    onClick = { remote.sendCommand("queue_move", mapOf("slotId" to item.slotId, "from" to item.index, "to" to item.index + 1)) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(Icons.Default.KeyboardArrowDown, "下移", Modifier.size(18.dp))
                                }
                            }
                            if (!item.current) {
                                IconButton(
                                    onClick = { remote.sendCommand("queue_remove", mapOf("slotId" to item.slotId)) },
                                    modifier = Modifier.size(30.dp),
                                ) {
                                    Icon(Icons.Default.Close, "移出队列", Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyRemoteBox(message: String) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.onSurface.copy(alpha = if (dark) 0.045f else 0.03f))
            .padding(horizontal = 16.dp, vertical = 26.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(message, fontSize = 13.sp, color = colors.onSurfaceVariant)
    }
}
