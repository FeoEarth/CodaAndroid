// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.feoearth.coda.*

private fun Track.metadata() = listOf(artist, album, if (duration > 0) timeText(duration) else "")
    .filter(String::isNotBlank).joinToString(" · ")

private fun Track.details() = listOfNotNull(title, metadata(), "ID · $id", isrc?.takeIf { it.isNotBlank() }?.let { "ISRC · $it" })
    .joinToString("\n")

private fun Track.containsText(query: String) = title.contains(query, true) || artist.contains(query, true) ||
    album.contains(query, true)

private fun TransferRow.status(report: TransferReport?, result: PlaylistResult?): String = when {
    report == null || change != Change.Add -> change.label
    match.choice?.id in result?.added.orEmpty() -> "已核实新增"
    report.results.isEmpty() -> "待核实"
    result == null -> "未处理"
    else -> "未完成"
}

@Composable
private fun TrackCover(track: Track) {
    Artwork(track, Modifier.size(44.dp), pixels = 132) {
        Icon(PlatformMarks[track.playbackProvider], null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Option(title: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).tvControlOutline().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, null, enabled = enabled)
    }
}

@Composable
internal fun SongList(state: TransferController, plan: TransferPlan, report: TransferReport?, filter: TransferFilter) {
    val result = report?.results?.find { it.sourceId == plan.source.id }
    val editable = report == null && !state.busy
    val projected = report == null && filter.projected
    val skipped = state.excluded[plan.source.id].orEmpty()
    val statuses = remember(plan, report) {
        plan.rows.map { it.status(report, result) }.distinct()
    }
    val query = filter.query.trim()
    val visible = remember(plan, report, query, filter.status) {
        plan.rows.indices.filter { index ->
            val row = plan.rows[index]
            (filter.status == "全部" || filter.status == row.status(report, result)) &&
                (query.isEmpty() || row.song.containsText(query) || row.match.choice?.containsText(query) == true)
        }
    }
    fun selectable(row: TransferRow) = report == null &&
        (row.change == Change.Add || row.change == Change.Skipped && row.key in skipped && !row.match.skip)
    val available = remember(plan, visible, skipped, report) {
        visible.mapNotNullTo(linkedSetOf()) { index -> plan.rows[index].takeIf(::selectable)?.key }
    }
    FilterBar(filter, "歌曲、歌手或专辑", if (projected) emptyList() else (statuses + filter.status).distinct().minus("全部"))
    if (!projected && available.isNotEmpty()) {
        val all = available.none { it in skipped }
        Bulk("本次加入 ${plan.additions.size} 首", all, editable) { state.selectSongs(plan, available, !all) }
    }
    val projectedSongs = remember(plan, projected, query) {
        if (projected) plan.projected().withIndex().filter { it.value.containsText(query) } else emptyList()
    }
    val added = remember(plan) { plan.additions.mapTo(hashSetOf(), Track::id) }
    LazyColumn(Modifier.tvListNavigation(filter.scroll), state = filter.scroll) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Heading("目标 · ${plan.name}")
                    Hint(when {
                        report == null -> plan.orderNote
                        report.results.isEmpty() -> "尚待核实"
                        else -> result?.summary(plan) ?: "尚未处理"
                    })
                }
                InfoButton(plan.source.title) {
                    "来源 ID · ${plan.source.id}\n目标 ID · ${result?.targetId ?: plan.destination?.id ?: "尚未创建"}"
                }
            }
            if (report == null) {
                if (plan.canRetry) {
                    Hint("请先到目标平台核对。仅重试回读后仍缺少的歌曲。")
                    Option("重试未确认的歌曲", plan.retry, editable) { state.options(plan, retry = it) }
                }
                if (plan.canRestore) Option("恢复目标中已移除的歌曲", plan.restore, editable) { state.options(plan, restore = it) }
                Option("预览目标顺序", projected, editable) {
                    filter.projected = it
                    filter.scroll.requestScrollToItem(0)
                }
                if (!projected) Hint("勾选仅对本次预览生效。点歌曲可纠正版本或长期跳过。")
            }
        }
        if (projected) {
            if (projectedSongs.isEmpty()) item { Hint("没有符合条件的歌曲") }
            items(projectedSongs, key = { it.index }) { (index, track) ->
                val status = if (track.id in added) "新增" else "保留"
                MusicLine("${index + 1}. ${track.title}", "$status · ${track.metadata()}", leading = { TrackCover(track) }) {
                    InfoButton(track.title) { track.details() }
                }
            }
        } else {
            if (visible.isEmpty()) item { Hint("没有符合条件的歌曲") }
            items(visible, key = { it }) { index ->
                val row = plan.rows[index]
                val song = row.song
                val target = row.match.choice
                val status = row.status(report, result)
                val title = song.title.ifBlank { "不可用曲目" }
                val subtitle = buildString {
                    append(status)
                    if (song.metadata().isNotEmpty()) append(" · ${song.metadata()}")
                    if (target != null) append("\n→ ${target.title} · ${target.artist}")
                }
                MusicLine("${index + 1}. $title", subtitle, editable,
                    action = if (report == null && row.change != Change.Unavailable)
                        ({ state.edit(Correction(plan, row)) }) else null, leading = { TrackCover(song) }) {
                    InfoButton(title) {
                        "来源\n${song.details()}\n\n匹配依据 · ${row.match.label}" +
                            target?.let { "\n\n目标\n${it.details()}" }.orEmpty()
                    }
                    if (selectable(row)) {
                        val checked = row.change == Change.Add
                        Box(Modifier.tvControlOutline().toggleable(checked, editable, Role.Checkbox) { state.selectSongs(plan, setOf(row.key), it) }) {
                            CodaCheck(checked)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CorrectionList(state: TransferController, edit: Correction, query: MutableState<String>) {
    val song = edit.row.song
    SearchField(query.value, { query.value = it.take(180) }, "曲名或歌手", {
        if (!state.busy && query.value.isNotBlank()) state.search(query.value)
    }, capsule = true, enabled = !state.busy)
    val scroll = key(edit.suggestions) { androidx.compose.foundation.lazy.rememberLazyListState() }
    LazyColumn(Modifier.tvListNavigation(scroll), state = scroll) {
        item {
            Heading("来源")
            MusicLine(song.title, song.metadata(), leading = { TrackCover(song) }) {
                InfoButton(song.title) { song.details() + "\n匹配依据 · " + edit.row.match.label }
            }
            TextButton(onClick = { state.pick(null) }, enabled = !state.busy) { Text("跳过这首歌") }
            Heading("目标 · ${edit.plan.route.target.provider.label}")
            Hint("点选版本即可保存。手动选择和跳过仅对当前账号组合下的这张来源歌单生效。")
            if (edit.suggestions.isEmpty()) Hint("没有候选版本，请调整搜索词。")
        }
        items(edit.suggestions, key = { it.track.id }) { hit ->
            val track = hit.track
            val selected = track.id == edit.row.match.choice?.id
            val label = when {
                selected -> "当前版本"
                hit.confidence >= Confidence.Possible -> "请核对版本"
                else -> "推荐"
            }
            MusicLine(track.title, "$label · ${track.metadata()}", !state.busy, { state.pick(track) },
                leading = { TrackCover(track) }) {
                InfoButton(track.title) { track.details() + "\n匹配依据 · " + hit.confidence.label }
                CodaCheck(selected)
            }
        }
    }
}
