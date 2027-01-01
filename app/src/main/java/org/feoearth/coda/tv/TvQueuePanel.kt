// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKey
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A single D-pad stop keeps the centre card reachable even when the current occurrence is off-screen. */
@Composable
internal fun TvQueuePanel(
    model: CodaModel, queueFocus: FocusRequester, timelineFocus: FocusRequester, modifier: Modifier = Modifier,
) {
    val queue by model.queueControls.state.collectAsState()
    val slots = queue.slots
    val start = queue.currentIndex.coerceAtLeast(0)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = start)
    val reduced = LocalReducedMotion.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var focused by remember { mutableStateOf(false) }
    var preview by remember(queue.currentId) { mutableStateOf<String?>(null) }
    val selected = remember(queue, preview) {
        preview?.let { id -> slots.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: start
    }
    var options by remember(queue.currentId) { mutableStateOf<String?>(null) }

    LaunchedEffect(selected, queue.currentId, focused) {
        if (slots.isNotEmpty()) {
            if (reduced || !focused) state.requestScrollToItem(selected)
            else state.animateScrollToItem(selected)
        }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.tv_queue_title), Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 20.sp)
            if (queue.currentIndex >= 0 && queue.currentIndex < slots.lastIndex) {
                TvControl({
                    model.queueControls.clearUpcoming()
                    model.sync.changed(SyncDomain.Playback)
                }) {
                    Text(stringResource(R.string.tv_queue_clear), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        fontSize = 14.sp)
                }
            }
        }
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f).testTag("tvQueueStrip")
                .focusRequester(queueFocus).focusProperties { down = timelineFocus }
                .onFocusChanged { focused = it.isFocused }
                .tvSelectKeys(
                    click = { slots.getOrNull(selected)?.let { model.queueControls.select(it.id) } },
                    menu = { options = slots.getOrNull(selected)?.id },
                )
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    val code = event.key.nativeKeyCode
                    if (slots.isEmpty()) return@onPreviewKeyEvent false
                    when {
                        code == AndroidKey.KEYCODE_DPAD_LEFT || code == AndroidKey.KEYCODE_DPAD_RIGHT -> {
                            val delta = if ((code == AndroidKey.KEYCODE_DPAD_RIGHT) != rtl) 1 else -1
                            preview = slots[(selected + delta).coerceIn(slots.indices)].id
                        }
                        else -> return@onPreviewKeyEvent false
                    }
                    true
                }.focusable(),
            contentAlignment = Alignment.Center,
        ) {
            if (slots.isEmpty()) {
                Text(stringResource(R.string.tv_queue_empty), color = Color.White.copy(.65f))
                return@BoxWithConstraints
            }
            val side = minOf(maxWidth * .245f, maxHeight - 56.dp).coerceAtLeast(52.dp)
            val padding = (maxWidth - side) / 2
            LazyRow(
                Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(horizontal = padding),
                horizontalArrangement = Arrangement.spacedBy(side * .12f), verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(slots, key = { _, slot -> slot.id }) { index, slot ->
                    val current = slot.id == queue.currentId
                    val highlighted = focused && index == selected
                    val track = slot.track
                    Box {
                        Column(
                            Modifier.width(side).testTag("tvQueueItem-$index")
                                .semantics { this.selected = current }.focusProperties { canFocus = false }
                                .combinedClickable(onLongClick = { options = slot.id }, onClick = { model.queueControls.select(slot.id) }),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val frame = if (highlighted) Modifier.border(3.dp, Color.White, RoundedCornerShape(12.dp)) else Modifier
                            Artwork(track, Modifier.size(side).then(frame).padding(5.dp), radius = 8.dp,
                                pixels = LocalTvEnvironment.current.coverFlowDecodePixels, continuous = true)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (current) PlayingIndicator(model.playing, tint = Color.White)
                                Text(track.title, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Text(track.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp,
                                lineHeight = 18.sp, color = Color.White.copy(.66f))
                        }
                        CodaMenu(options == slot.id, { options = null }, track.title, alignment = Alignment.CenterHorizontally) {
                            fun move(delta: Int) {
                                options = null
                                queue.move(index, index + delta)?.let {
                                    model.queueControls.move(it)
                                    model.sync.changed(SyncDomain.Playback)
                                }
                            }
                            CodaMenuItem(stringResource(R.string.tv_player_move_up), enabled = index > 0) { move(-1) }
                            CodaMenuItem(stringResource(R.string.tv_player_move_down), enabled = index < slots.lastIndex) { move(1) }
                            CodaMenuItem(stringResource(R.string.tv_player_remove), enabled = !current, destructive = true) {
                                options = null
                                model.queueControls.remove(slot.id)
                                model.sync.changed(SyncDomain.Playback)
                            }
                        }
                    }
                }
            }
        }
    }
}
