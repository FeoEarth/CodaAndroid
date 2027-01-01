// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.feoearth.coda.*

internal class TransferFilter {
    var query by mutableStateOf("")
    var status by mutableStateOf("全部")
    var projected by mutableStateOf(false)
    val scroll = LazyListState()
}

@Composable
internal fun FilterBar(filter: TransferFilter, hint: String, statuses: List<String>) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SearchField(filter.query, {
            filter.query = it
            filter.scroll.requestScrollToItem(0)
        }, hint, {}, Modifier.weight(1f), capsule = true)
        if (statuses.isNotEmpty()) Box {
            val menu = rememberCodaMenuState(filter)
            TextButton(onClick = { menu.open() }) { Text("${filter.status} ▾") }
            CodaMenu(menu, "筛选状态") {
                for (label in listOf("全部") + statuses) {
                    CodaMenuItem(label, selected = filter.status == label) {
                        filter.status = label
                        filter.scroll.requestScrollToItem(0)
                        menu.dismiss()
                    }
                }
            }
        }
    }
}

@Composable
internal fun Hint(message: String) {
    Text(message, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Heading(label: String) {
    Text(label, Modifier.padding(top = 16.dp, bottom = 6.dp), style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold)
}

@Composable
internal fun MusicLine(
    title: String, subtitle: String, enabled: Boolean = true, action: (() -> Unit)? = null,
    checked: Boolean? = null, leading: @Composable () -> Unit, trailing: @Composable () -> Unit = {},
) {
    val click = when {
        action == null -> Modifier
        checked != null -> Modifier.tvControlOutline().toggleable(checked, enabled, Role.Checkbox) { action() }
        else -> Modifier.tvControlOutline().clickable(enabled = enabled, onClick = action)
    }
    Row(Modifier.fillMaxWidth().then(click).heightIn(min = 64.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        leading()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
internal fun InfoButton(title: String, body: () -> String) {
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }, contentPadding = PaddingValues(4.dp), modifier = Modifier.widthIn(min = 48.dp)) {
        Text("详情")
    }
    if (show) LiquidGlassAlertDialog({ show = false }, title, body(),
        actions = listOf(LiquidDialogAction("完成") { show = false }), scrollContent = true)
}

@Composable
internal fun Bulk(label: String, all: Boolean, enabled: Boolean, action: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = action, enabled = enabled) { Text(if (all) "取消全选" else "全选当前") }
    }
}

@Composable
private fun Cover(entry: CatalogEntry) {
    Artwork(remember(entry) { entry.displayTrack() }, Modifier.size(48.dp), pixels = 144)
}

private fun CatalogEntry.countLabel() = knownTrackCount?.let { "$it 首" } ?: "歌单"

@Composable
internal fun PlaylistList(state: TransferController, lists: TransferCatalog, direction: String, filter: TransferFilter, bind: (CatalogEntry) -> Unit) {
    val selected = state.selected
    val targets = remember(lists) { lists.destinations.associateBy { it.id } }
    val visible = remember(lists, selected, filter.query, filter.status) {
        lists.sources.filter { entry ->
            entry.title.contains(filter.query.trim(), ignoreCase = true) && when (filter.status) {
                "已选" -> entry.id in selected
                "未选" -> entry.id !in selected
                "已关联" -> lists.links[entry.id]?.targetId != null
                else -> true
            }
        }
    }
    FilterBar(filter, "搜索来源歌单", listOf("已选", "未选", "已关联"))
    val all = remember(visible, selected) { visible.isNotEmpty() && visible.all { it.id in selected } }
    Bulk("显示 ${visible.size} · 已选 ${selected.size}", all, visible.isNotEmpty() && !state.busy) {
        state.selectVisible(visible, !all)
    }
    LazyColumn(Modifier.tvListNavigation(filter.scroll), state = filter.scroll) {
        item { Hint(direction + "\n同名歌单不会自动合并。已关联的歌单默认增量同步。") }
        if (visible.isEmpty()) item { Hint(if (lists.sources.isEmpty()) "此账号没有可读取的歌单" else "没有符合条件的歌单") }
        items(visible, key = { it.id }) { entry ->
            val link = lists.links[entry.id]
            val checked = entry.id in selected
            val target = selected[entry.id]
            MusicLine(entry.title, entry.countLabel(), !state.busy, { state.select(entry, !checked) }, checked,
                leading = { Cover(entry) }) {
                InfoButton(entry.title) {
                    listOfNotNull("来源 ID · ${entry.id}", target?.takeIf { it > 0 }?.let { "目标 ID · $it" },
                        link?.report?.let { "上次同步\n$it" }).joinToString("\n")
                }
                CodaCheck(checked)
            }
            if (checked) {
                val label = when {
                    target == 0L -> "另建私密副本"
                    target != null -> targets[target]?.title ?: "目标不可用，请重新选择"
                    link?.creating != null -> "请核对「${link.creating}」的创建结果"
                    else -> "新建私密歌单"
                }
                TextButton(onClick = { bind(entry) }, enabled = !state.busy, modifier = Modifier.padding(start = 48.dp)) {
                    Text("迁移到 · $label  ›", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun TargetList(lists: TransferCatalog, source: CatalogEntry, bind: (Long) -> Unit) {
    val filter = remember { TransferFilter() }
    val attempted = lists.links[source.id]?.creating
    FilterBar(filter, "搜索目标歌单", emptyList())
    val entries = remember(filter.query) { lists.destinations.filter { it.title.contains(filter.query.trim(), true) } }
    LazyColumn(Modifier.tvListNavigation(filter.scroll), state = filter.scroll) {
        item {
            Hint("《${source.title}》仅可迁移到可编辑的自建歌单。")
            if (attempted != null) Hint("上次创建「$attempted」未确认。若已创建，请从下方选择，避免重复。")
            TextButton(onClick = { bind(0) }) { Text(if (attempted == null) "＋ 新建私密歌单" else "已核对目标平台，另建私密副本") }
        }
        if (entries.isEmpty()) item { Hint("没有符合条件的自建歌单") }
        items(entries, key = { it.id }) { entry ->
            MusicLine(entry.title, entry.countLabel(), action = { bind(entry.id) }, leading = { Cover(entry) }) {
                InfoButton(entry.title) { "目标 ID · ${entry.id}" }
            }
        }
    }
}

@Composable
internal fun PlanList(
    state: TransferController, direction: String, preview: TransferPreview, report: TransferReport?,
    filter: TransferFilter, show: (Long) -> Unit,
) {
    val results = remember(report) { report?.results?.associateBy { it.sourceId }.orEmpty() }
    val pending = report != null && results.isEmpty()
    val plans = remember(preview, report, filter.query, filter.status) {
        preview.plans.filter { plan ->
            val result = results[plan.source.id]
            (plan.source.title.contains(filter.query.trim(), true) || plan.name.contains(filter.query.trim(), true)) &&
                when (filter.status) {
                    "待核对" -> listOf(Change.Review, Change.Missing, Change.Uncertain).any { it in plan.counts }
                    "待加入" -> plan.additions.isNotEmpty()
                    "未完成" -> result == null || result.problem != null
                    "已完成" -> result != null && result.problem == null
                    else -> true
                }
        }
    }
    FilterBar(filter, "搜索歌单", if (report == null) listOf("待加入", "待核对") else listOf("未完成", "已完成"))
    LazyColumn(Modifier.tvListNavigation(filter.scroll), state = filter.scroll) {
        item {
            Hint(direction)
            val present = preview.plans.sumOf { it.counts[Change.Present] ?: 0 }
            when {
                report == null -> {
                    Heading("待加入 ${preview.total} 首 · 新建 ${preview.newLists} 个歌单")
                    Hint("已有 $present · 跳过 ${preview.skipped}。点歌单查看歌曲、调整选择或纠正版本。")
                }
                pending -> Hint(if (state.busy) "正在核对写入结果" else "暂无完整回执，请刷新后重新预览，避免重复写入。")
                else -> {
                    Heading("已核实新增 ${report.added} 首")
                    Hint("已完成 ${results.values.count { it.problem == null }} 个歌单 · 失败 ${results.values.count { it.problem != null }} · 未处理 ${preview.plans.size - results.size}")
                    report.problem?.let { Hint("$it\n刷新后重新预览，仅补充仍缺少的歌曲。") }
                }
            }
        }
        if (plans.isEmpty()) item { Hint("没有符合条件的歌单") }
        items(plans, key = { it.source.id }) { plan ->
            val result = results[plan.source.id]
            val summary = when {
                report == null -> plan.breakdown
                pending -> "等待核对"
                else -> result?.summary(plan) ?: "尚未处理"
            }
            MusicLine(plan.source.title, "→ ${plan.name} · ${if (plan.newList) "私密副本" else "增量同步"}\n$summary",
                !state.busy, { show(plan.source.id) }, leading = { Cover(plan.source) }) {
                Text("查看 ›", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
