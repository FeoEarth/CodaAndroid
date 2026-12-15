package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.zIndex
import kotlin.math.abs

private val QueueShape = RoundedCornerShape(14.dp)
private val HandleWidth = 48.dp

private data class QueueDrag(
    val snapshot: PlaybackQueue,
    val from: Int,
    val to: Int,
    val touchY: Float,
    val grabOffset: Float,
    val rowHeight: Int,
) {
    val rowTop: Float get() = touchY - grabOffset
}

private fun LazyListState.target(drag: QueueDrag): Int {
    val layout = layoutInfo
    val center = drag.rowTop + drag.rowHeight / 2f + layout.viewportStartOffset
    val visible = layout.visibleItemsInfo
    val destination = visible.firstOrNull { center >= it.offset && center < it.offset + it.size }?.index
        ?: if (center < (visible.firstOrNull()?.offset ?: 0)) visible.firstOrNull()?.index ?: drag.to
        else visible.lastOrNull()?.index ?: drag.to
    // Remote sessions trail the queue and can never become a reorder destination.
    return destination.coerceAtMost(drag.snapshot.slots.lastIndex)
}

@Composable
internal fun PhoneQueue(queue: PlaybackQueue, controls: PlaybackQueueControls, playing: Boolean, sync: DeviceSync) {
    val index = remember(queue) { queue.currentIndex }
    val sections = rememberSaveableStateHolder()
    var historyFor by rememberSaveable { mutableStateOf<String?>(null) }
    val played = historyFor == queue.currentId && index > 0
    LaunchedEffect(queue.currentId) { if (!played) historyFor = null }
    val section = remember(queue, played) { queue.section(played) }
    val current = queue.slots.getOrNull(index)
    Column(Modifier.fillMaxSize()) {
        if (current != null) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlayingIndicator(playing, tint = Color.White)
                Text("正在播放", fontSize = 13.sp, color = Color.White.copy(.72f))
                Text(current.track.title, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                val menu = rememberCodaMenuState(current.id)
                Box {
                    IconButton({ menu.open() }, Modifier.size(48.dp)) { Icon(PlayerIcons.More, "正在播放的歌曲操作") }
                    CodaMenu(menu, "正在播放的歌曲操作") {
                        CodaMenuItem("移出队列", destructive = true) { menu.dismiss(); controls.remove(current.id) }
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth.value < 260f * LocalDensity.current.fontScale
            val count = "${section.slots.size} 首"
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(if (played) "已播放" else "待播清单", fontSize = 20.sp,
                        lineHeight = 24.sp, fontWeight = FontWeight.Bold)
                    if (compact) Text(count, color = Color.White.copy(.66f), fontSize = 13.sp, lineHeight = 17.sp)
                }
                if (!compact) Text(count, color = Color.White.copy(.66f), fontSize = 13.sp)
                if (index > 0) TextButton({ historyFor = if (played) null else queue.currentId }) {
                    Text(if (played) "返回待播" else if (compact) "已播放" else "已播放 $index", color = Color.White)
                }
            }
        }
        if (current != null && section.slots.isEmpty() && sync.offers.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { Text("没有待播歌曲") }
        } else sections.SaveableStateProvider(played) {
            Box(Modifier.weight(1f)) { QueuePanel(section, controls, sync, original = queue) }
        }
    }
}

// A song can occur repeatedly. Restore the occurrence, and keep the exact
// pixel offset even near the top unless playback has advanced since leaving.
internal fun PlaybackQueue.restoreViewport(
    section: Boolean, previousCurrent: String?, anchor: String?, offset: Int, nearTop: Boolean,
): Pair<Int, Int> {
    if (previousCurrent == currentId || (section && !nearTop)) {
        val index = slots.indexOfFirst { it.id == anchor }
        if (index >= 0) return index to offset
    }
    return (if (section) 0 else currentIndex.coerceAtLeast(0)) to 0
}

@Composable
private fun rememberQueueList(queue: PlaybackQueue, section: Boolean): LazyListState {
    val saver = listSaver<LazyListState, Any?>(
        save = { list ->
            val index = list.firstVisibleItemIndex
            listOf(queue.currentId, queue.slots.getOrNull(index)?.id, list.firstVisibleItemScrollOffset, index <= 1)
        },
        restore = {
            val (index, offset) = queue.restoreViewport(section, it[0] as String?, it[1] as String?, it[2] as Int, it[3] as Boolean)
            LazyListState(index, offset)
        },
    )
    return rememberSaveable(saver = saver) {
        LazyListState(if (section) 0 else queue.currentIndex.coerceAtLeast(0))
    }
}

@Composable
internal fun QueuePanel(queue: PlaybackQueue, controls: PlaybackQueueControls, sync: DeviceSync, original: PlaybackQueue? = null) {
    if (queue.slots.isEmpty()) {
        LazyColumn {
            item {
                Box(Modifier.fillMaxWidth().height(140.dp), contentAlignment = Alignment.Center) {
                    Text(if (original?.currentId != null) "没有待播歌曲" else "播放队列是空的")
                }
            }
            playbackHandoffList(sync)
        }
        return
    }
    val list = rememberQueueList(queue, section = original != null)
    var previousCurrent by remember { mutableStateOf(queue.currentId) }
    LaunchedEffect(queue.currentId) {
        if (previousCurrent == queue.currentId) return@LaunchedEffect
        previousCurrent = queue.currentId
        if (original == null) list.scrollToItem(queue.currentIndex.coerceAtLeast(0))
        else if (list.firstVisibleItemIndex <= 1) list.scrollToItem(0)
    }
    val latestQueue by rememberUpdatedState(queue)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val edge = with(LocalDensity.current) { 56.dp.toPx() }
    var drag by remember { mutableStateOf<QueueDrag?>(null) }
    val active = drag?.takeIf { it.snapshot.generation == queue.generation && it.snapshot.currentId == queue.currentId }
    val rows = remember(queue, active?.from, active?.to) {
        if (active == null) queue.slots else queue.preview(active.from, active.to)
    }
    fun commitMove(move: QueueMove) {
        // Advancing playback changes section boundaries without changing queue generation.
        controls.move(if (original != null) move.copy(expectedCurrent = queue.currentId) else move)
    }
    fun keepViewport() = list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)

    fun preview(gesture: QueueDrag) {
        val destination = list.target(gesture)
        if (destination != (drag?.to ?: gesture.from)) {
            // During a preview, keep the viewport anchored to its position rather than to a moved row's key.
            keepViewport()
        }
        drag = gesture.copy(to = destination)
    }

    LaunchedEffect(active != null, queue.generation, edge) {
        if (active == null) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val elapsed = ((now - lastFrame) / 1_000_000_000f).coerceIn(0f, .05f)
            lastFrame = now
            val current = drag ?: break
            val height = list.layoutInfo.viewportSize.height
            val band = minOf(edge, height / 3f)
            if (band <= 0f) continue
            val top = ((band - current.touchY) / band).coerceIn(0f, 1f)
            val bottom = ((current.touchY - (height - band)) / band).coerceIn(0f, 1f)
            val step = (bottom - top) * band * 12f * elapsed
            if (step != 0f && list.scrollBy(step) != 0f) {
                drag?.let(::preview)
            }
        }
    }

    Box(Modifier.fillMaxSize().clipToBounds().pointerInput(rtl, queue.currentId) {
        if (size.width < HandleWidth.toPx()) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val snapshot = latestQueue
            val distanceFromEnd = if (rtl) down.position.x else size.width - down.position.x
            if (snapshot.slots.size < 2 || distanceFromEnd > HandleWidth.toPx()) return@awaitEachGesture
            val layout = list.layoutInfo
            val startY = down.position.y + layout.viewportStartOffset
            val row = layout.visibleItemsInfo.firstOrNull { startY >= it.offset && startY < it.offset + it.size }
                ?: return@awaitEachGesture
            if (row.index !in snapshot.slots.indices) return@awaitEachGesture
            val gesture = QueueDrag(snapshot, row.index, row.index, down.position.y, startY - row.offset, row.size)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val touch = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (touch.isConsumed || event.changes.count { it.pressed } > 1 ||
                        latestQueue.generation != snapshot.generation || latestQueue.currentId != snapshot.currentId) break
                    if (!touch.pressed) {
                        drag?.let { finished ->
                            touch.consume()
                            val destination = list.target(finished.copy(touchY = touch.position.y))
                            if (destination != finished.from) {
                                keepViewport()
                                snapshot.move(finished.from, destination)?.let(::commitMove)
                            }
                        }
                        break
                    }
                    val delta = touch.position - down.position
                    if (drag == null && abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) break
                    if (drag == null && abs(delta.y) <= viewConfiguration.touchSlop) continue
                    touch.consume()
                    preview((drag ?: gesture).copy(touchY = touch.position.y))
                }
            } finally {
                drag = null
            }
        }
    }) {
        LazyColumn(
            Modifier.fillMaxSize(), state = list,
            contentPadding = PaddingValues(vertical = 4.dp),
        ) {
            itemsIndexed(rows, key = { _, slot -> slot.id }) { index, slot ->
                val picked = active?.snapshot?.slots?.get(active.from) == slot
                val menu = rememberCodaMenuState()
                QueueRow(slot.track, queue.currentId == slot.id,
                    Modifier.codaPlacement(this)
                        .then(if (picked) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier),
                    moving = active != null, canReorder = rows.size > 1,
                    onPlay = { controls.select(slot.id) },
                    actions = {
                        Box {
                            IconButton(onClick = { menu.open() }, enabled = active == null) {
                                Icon(if (original == null) Icons.Default.MoreVert else PlayerIcons.More, "待播操作")
                            }
                            CodaMenu(menu, "待播操作", anchorVisible = active == null, width = 178.dp) {
                                if (original != null) {
                                    val next = original.nextMove(slot.id)
                                    CodaMenuItem("下一首播放", icon = PlayerIcons.Next, enabled = next != null) {
                                        menu.dismiss()
                                        next?.let(::commitMove)
                                    }
                                }
                                CodaMenuItem("上移", icon = Icons.Default.KeyboardArrowUp, enabled = index > 0) {
                                    menu.dismiss()
                                    queue.move(index, index - 1)?.let(::commitMove)
                                }
                                CodaMenuItem("下移", icon = Icons.Default.KeyboardArrowDown, enabled = index < rows.lastIndex) {
                                    menu.dismiss()
                                    queue.move(index, index + 1)?.let(::commitMove)
                                }
                                CodaMenuDivider()
                                CodaMenuItem(if (original == null) "移出待播" else "移出队列", icon = Icons.Default.Close, destructive = true) {
                                    menu.dismiss()
                                    controls.remove(slot.id)
                                }
                            }
                        }
                    },
                )
            }
            playbackHandoffList(sync)
        }
        if (active != null) {
            val slot = active.snapshot.slots[active.from]
            QueueRow(slot.track, queue.currentId == slot.id,
                Modifier.zIndex(1f).graphicsLayer { translationY = active.rowTop }
                    .shadow(5.dp, QueueShape).clearAndSetSemantics {},
                moving = true, canReorder = true, onPlay = {},
                actions = { Spacer(Modifier.width(48.dp)) }, lifted = true)
        }
    }
}

@Composable
private fun QueueRow(
    track: Track,
    current: Boolean,
    modifier: Modifier,
    moving: Boolean,
    canReorder: Boolean,
    onPlay: () -> Unit,
    actions: @Composable () -> Unit,
    lifted: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val background = when {
        lifted -> colors.surfaceContainerHigh
        current -> colors.surfaceVariant
        else -> Color.Transparent
    }
    Row(
        modifier.fillMaxWidth().clip(QueueShape).background(background).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).clickable(enabled = !moving, onClick = onPlay)
                .padding(start = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Artwork(track, Modifier.size(40.dp), radius = 5.dp, pixels = 128)
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(track.title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                val artist = track.artist.ifBlank { track.album }
                if (artist.isNotBlank()) Text(artist, fontSize = 13.sp, lineHeight = 18.sp,
                    color = LocalContentColor.current.copy(alpha = .66f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        actions()
        if (canReorder) Box(Modifier.width(HandleWidth).height(48.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Menu, "拖动排序", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
        }
    }
}
