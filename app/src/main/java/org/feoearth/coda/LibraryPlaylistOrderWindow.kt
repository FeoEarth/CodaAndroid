// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal fun <T> List<T>.movePlaylist(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

private data class PlaylistDrag(val from: Int, val to: Int, val grab: Float, val y: Float)

@Composable
internal fun LibraryPlaylistOrderWindow(
    initial: List<LibraryPlaylist>, dismiss: () -> Unit, save: (List<String>, Boolean) -> Unit,
) {
    var items by remember { mutableStateOf(initial) }
    val keys = items.map { it.key }
    GlassPlaylistWindow("调整歌单顺序", dismiss, actions = {
        TextButton(dismiss) { Text("取消") }
        CodaAction(onClick = { save(keys, false) }, prominent = true) { Text("完成") }
    }) {
        Text("拖动歌单调整顺序，新歌单会排在最前。", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            PlaylistOrderList(items) { from, to -> items = items.movePlaylist(from, to) }
        }
        TextButton({ save(keys, true) }) { Text("恢复默认顺序") }
    }
}

@Composable
private fun PlaylistOrderList(items: List<LibraryPlaylist>, move: (Int, Int) -> Unit) {
    val list = rememberLazyListState()
    val edge = with(LocalDensity.current) { 54.dp.toPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val commit by rememberUpdatedState(move)
    var drag by remember { mutableStateOf<PlaylistDrag?>(null) }
    fun preview(position: PlaylistDrag) {
        val rows = list.layoutInfo.visibleItemsInfo
        val target = rows.firstOrNull { position.y < it.offset + it.size } ?: rows.lastOrNull()
        drag = position.copy(to = target?.index ?: position.to)
    }
    LaunchedEffect(drag != null, edge) {
        if (drag == null) return@LaunchedEffect
        var time = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val seconds = ((now - time) / 1e9f).coerceIn(0f, .05f)
            time = now
            val current = drag ?: break
            val speed = priorityEdgeSpeed(current.y, 0f, list.layoutInfo.viewportSize.height.toFloat(), edge)
            if (speed != 0f && list.scrollBy(edge * speed * seconds * 12f) != 0f) drag?.let(::preview)
        }
    }
    // The viewport owns the gesture so dragging beyond the initial row survives lazy disposal.
    Box(Modifier.fillMaxWidth().clipToBounds().pointerInput(rtl) {
        awaitEachGesture {
            val down = awaitFirstDown(false, PointerEventPass.Initial)
            if ((if (rtl) down.position.x else size.width - down.position.x) > 48.dp.toPx()) return@awaitEachGesture
            val row = list.layoutInfo.visibleItemsInfo.firstOrNull {
                down.position.y >= it.offset && down.position.y < it.offset + it.size
            } ?: return@awaitEachGesture
            val start = PlaylistDrag(row.index, row.index, down.position.y - row.offset, down.position.y)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val touch = event.changes.singleOrNull { it.id == down.id } ?: break
                    if (touch.isConsumed || event.changes.size != 1) break
                    if (!touch.pressed) {
                        drag?.let { touch.consume(); commit(it.from, it.to) }
                        break
                    }
                    if (drag == null && abs(touch.position.y - start.y) <= viewConfiguration.touchSlop) continue
                    touch.consume()
                    preview(start.copy(y = touch.position.y))
                }
            } finally { drag = null }
        }
    }) {
        val active = drag
        val rows = remember(items, active?.from, active?.to) {
            if (active == null) items else items.movePlaylist(active.from, active.to)
        }
        LazyColumn(state = list) {
            // Position keys keep the viewport still when the first visible row is moved.
            itemsIndexed(rows) { index, item ->
                val hidden = active?.to == index
                PlaylistOrderRow(item, Modifier.alpha(if (hidden) 0f else 1f).semantics(mergeDescendants = true) {
                    customActions = buildList {
                        if (index > 0) add(CustomAccessibilityAction("上移") { move(index, index - 1); true })
                        if (index < rows.lastIndex) add(CustomAccessibilityAction("下移") { move(index, index + 1); true })
                    }
                })
            }
        }
        if (active != null) PlaylistOrderRow(items[active.from], Modifier.graphicsLayer {
            translationY = active.y - active.grab
        }.background(MaterialTheme.colorScheme.surfaceContainerHigh, ContinuousGlassShape(12.dp))
            .clearAndSetSemantics {})
    }
}

@Composable
private fun PlaylistOrderRow(item: LibraryPlaylist, modifier: Modifier) {
    val entry = item.entry
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(entry.displayTrack(), Modifier.size(40.dp), 8.dp, pixels = 100)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(entry.title.safeDisplayText().orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(entry.provider.label, maxLines = 1, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Default.Menu, "拖动排序", Modifier.size(48.dp).padding(13.dp))
    }
}
