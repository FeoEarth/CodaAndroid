// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private const val PAGE_SIZE = 40

internal enum class LogPeriod(val title: String, val minutes: Long) {
    All("全部", 0), Quarter("最近 15 分钟", 15), Hour("最近 1 小时", 60),
    Day("最近 24 小时", 1440), Week("最近 7 天", 10080)
}

/** Freeze historical pages at one upper bound. A trace expands beyond all search facets. */
internal fun logViewFilter(
    screen: SettingsPage, untilMs: Long, period: LogPeriod, query: String,
    module: LogModule?, level: LogLevel?, focusedTrace: String?,
): LogFilter {
    if (focusedTrace != null) return LogFilter(traceId = focusedTrace, untilMs = untilMs)
    val since = if (period == LogPeriod.All || untilMs == Long.MAX_VALUE) 0L
        else (untilMs - period.minutes * 60_000L).coerceAtLeast(0)
    return LogFilter(query = query.trim(), module = module, level = level, sinceMs = since, untilMs = untilMs,
        errorsOnly = screen == SettingsPage.Errors, performanceOnly = screen == SettingsPage.Performance)
}

private data class LogPage(
    val entries: List<LogEntry>, val hasOlder: Boolean, val failed: Boolean = false,
    val untilMs: Long = Long.MAX_VALUE,
)

@Composable
private fun logPage(
    filter: LogFilter, index: Int, recent: Boolean, live: Boolean, cleared: Long, retry: Int,
): LogPage? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Keep the live window bounded even for a filter with no matches. Re-reading all
    // retained segments on every revision would be expensive for rare errors.
    val source = if (recent) LogFilter() else filter
    var result by remember(source, index, cleared, recent, retry) { mutableStateOf<LogPage?>(null) }
    LaunchedEffect(source, index, live, lifecycle, cleared, recent, retry) {
        if (recent && !live && result != null) return@LaunchedEffect
        CodaLogger.awaitReady()
        if (source.query.isNotEmpty()) delay(250)
        suspend fun load() {
            result = withContext(Dispatchers.IO) {
                runRequest {
                    val request = if (recent) source.copy(untilMs = System.currentTimeMillis()) else source
                    val rows = if (recent) {
                        CodaLogger.readLive(request, PAGE_SIZE)
                    } else {
                        CodaLogger.read(request, PAGE_SIZE + 1, index * PAGE_SIZE)
                    }
                    LogPage(rows.take(PAGE_SIZE), !recent && rows.size > PAGE_SIZE, untilMs = request.untilMs)
                }.getOrElse { LogPage(emptyList(), false, failed = true) }
            }
        }
        if (live) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            CodaLogger.revision.collect {
                load()
                // StateFlow coalesces new batches without starving a busy session.
                delay(800)
            }
        } else load()
    }
    val snapshot = result ?: return null
    if (!recent) return snapshot
    return remember(snapshot, filter) { snapshot.copy(entries = snapshot.entries.filter(filter::matches)) }
}

@Composable
internal fun LogViewer(
    screen: SettingsPage, modifier: Modifier, inset: Dp, bottom: Dp, pluginId: String? = null,
) {
    val config by CodaLogger.config.collectAsStateWithLifecycle()
    val cleared by CodaLogger.cleared.collectAsStateWithLifecycle()
    val tv = LocalTvEnvironment.current.active
    var query by rememberSaveable { mutableStateOf("") }
    var module by rememberSaveable { mutableStateOf<LogModule?>(null) }
    var level by rememberSaveable { mutableStateOf<LogLevel?>(null) }
    var period by rememberSaveable { mutableStateOf(LogPeriod.All) }
    var anchor by rememberSaveable { mutableLongStateOf(System.currentTimeMillis()) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var trace by rememberSaveable { mutableStateOf<String?>(null) }
    var paused by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    val copy = rememberLogCopy()
    var lastClear by rememberSaveable { mutableLongStateOf(cleared) }
    var retry by remember { mutableIntStateOf(0) }
    val recent = screen == SettingsPage.LiveLogs && trace == null
    val live = recent && !paused && config.mode != LogMode.OFF
    val filter = logViewFilter(screen, if (recent) Long.MAX_VALUE else anchor, period, query, module, level, trace)
        .copy(pluginId = pluginId.takeIf { trace == null })
    val result = logPage(filter, page, recent, live, cleared, retry)
    val exporter = rememberLogExporter(if (recent && result != null) filter.copy(untilMs = result.untilMs) else filter)
    val entries = result?.entries.orEmpty()
    val grouped = screen == SettingsPage.Traces && trace == null
    val groups = remember(grouped, entries) { if (grouped) entries.groupBy { it.traceId }.values.toList() else emptyList() }

    fun refresh() {
        page = 0
        anchor = System.currentTimeMillis()
    }
    fun changePage(next: Int) {
        page = next
        scope.launch { scroll.scrollToItem(0) }
    }
    fun focus(id: String?) {
        trace = id
        refresh()
        scope.launch { scroll.scrollToItem(0) }
    }

    LaunchedEffect(cleared) {
        if (lastClear != cleared) {
            lastClear = cleared
            trace = null
            query = ""
            module = null
            level = null
            period = LogPeriod.All
            paused = false
            refresh()
            scroll.scrollToItem(0)
        }
    }

    if (tv && !grouped) {
        TvMasterDetailLogViewer(
            screen = screen,
            modifier = modifier,
            inset = inset,
            bottom = bottom,
            config = config,
            cleared = cleared,
            recent = recent,
            live = live,
            paused = paused,
            onPausedChange = { paused = it },
            query = query,
            onQueryChange = { query = it.take(100); refresh() },
            module = module,
            onModuleChange = { module = it; refresh() },
            level = level,
            onLevelChange = { level = it; refresh() },
            period = period,
            onPeriodChange = { period = it; refresh() },
            trace = trace,
            onFocusTrace = ::focus,
            page = page,
            hasOlder = result?.hasOlder == true,
            onChangePage = ::changePage,
            result = result,
            entries = entries,
            onRetry = { retry++ },
            onRefresh = ::refresh,
        )
        return
    }

    LazyColumn(modifier.fillMaxSize(), state = scroll,
        contentPadding = PaddingValues(start = inset, end = inset, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (screen == SettingsPage.Performance && trace == null) item("performance") {
            PerformanceSummary(config.mode, cleared)
        }
        item("filter") {
            val id = trace
            if (id != null) SettingsSection("完整链路", footer = "已包含同一 Trace ID 的所有模块与级别，按时间从新到旧排列。") {
                SettingsLine("Trace ID", subtitle = id, trailing = {
                    TextButton(onClick = { copy(id) }) { Text("复制") }
                })
                SettingsDivider()
                SettingsLine("返回筛选结果", accent = true) { focus(null) }
            } else SettingsSection(footer = when {
                recent -> "实时视图只筛选最近 $PAGE_SIZE 条。导出包含保留期内的所有匹配记录。"
                grouped -> "按本页的 Trace ID 分组，点击查看完整链路。"
                else -> "按时间从新到旧排列，点击记录查看详情与所属链路。"
            }) {
                if (pluginId != null) SettingsLine("插件", pluginId)
                if (recent) {
                    SettingsToggle("自动刷新", live, { enabled -> paused = !enabled },
                        subtitle = when {
                            config.mode == LogMode.OFF -> "记录已关闭，仍可查看已有日志"
                            paused -> result?.let { "已暂停 · ${logTime(it.untilMs, precise = false)}" }
                            else -> "展开记录时暂停刷新"
                        }, enabled = config.mode != LogMode.OFF)
                } else {
                    SettingsLine("截至", logTime(anchor, precise = false), trailing = {
                        TextButton(onClick = ::refresh) { Text("刷新") }
                    })
                    SettingsDivider()
                    SettingsChoice("时间范围", period, LogPeriod.entries, { it.title }) { period = it; refresh() }
                }
                SettingsDivider()
                SettingsChoice("模块", module, listOf(null) + LogModule.entries, { it?.title ?: "全部模块" }) {
                    module = it
                    refresh()
                }
                SettingsDivider()
                if (screen == SettingsPage.Errors) SettingsLine("级别", LogLevel.ERROR.name)
                else SettingsChoice("级别", level, listOf(null) + LogLevel.entries, { it?.name ?: "全部级别" }) {
                    level = it
                    refresh()
                }
                SettingsInput(query, { query = it.take(100); refresh() }, "搜索插件、错误码、事件或 Trace / Span ID",
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp))
            }
        }
        item("actions") {
            SettingsSection {
                ExportLogLine(exporter, if (trace == null) "导出全部匹配记录" else "导出完整链路", enabled = entries.isNotEmpty())
                if (!tv) {
                    SettingsDivider(withIcon = true)
                    SettingsLine("复制本页", "${entries.size} 条", icon = SettingsIcons.Document, accent = true,
                        enabled = entries.isNotEmpty()) {
                        scope.launch {
                            copy(withContext(Dispatchers.Default) { entries.joinToString("\n") { it.text() } })
                        }
                    }
                }
            }
        }
        if (page > 0 || result?.hasOlder == true) item("pagination") {
            LogPager(page, result?.hasOlder == true, ::changePage)
        }
        if (entries.isEmpty()) item("empty") {
            SettingsSection {
                when {
                    result == null -> SettingsLine("正在读取…")
                    result.failed -> SettingsLine("无法读取日志", "重试") { retry++ }
                    else -> SettingsLine("暂无匹配记录", subtitle = "尝试更改筛选条件或扩大时间范围")
                }
            }
        } else if (grouped) itemsIndexed(groups) { _, group ->
            val newest = group.first()
            SettingsSection {
                SettingsLine("${newest.module.title} · ${newest.name}",
                    subtitle = "${logTime(newest.atMs)} · 本页 ${group.size} 条\n${newest.traceId}",
                    kind = SettingsRowKind.Page) { focus(newest.traceId) }
            }
        } else itemsIndexed(entries) { _, entry ->
            LogEntryCard(entry, copy, if (trace == null) { { focus(entry.traceId) } } else null) {
                if (live) paused = true
            }
        }
        if (page > 0 || result?.hasOlder == true) item("pagination-end") {
            LogPager(page, result?.hasOlder == true, ::changePage)
        }
    }
}

private val tvQuickModules = listOf(
    null,
    LogModule.TV,
    LogModule.PLAYBACK,
    LogModule.SOURCE,
    LogModule.PLUGIN,
    LogModule.NETWORK,
    LogModule.CRASH,
)

@Composable
private fun TvMasterDetailLogViewer(
    screen: SettingsPage,
    modifier: Modifier,
    inset: Dp,
    bottom: Dp,
    config: LogConfig,
    cleared: Long,
    recent: Boolean,
    live: Boolean,
    paused: Boolean,
    onPausedChange: (Boolean) -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    module: LogModule?,
    onModuleChange: (LogModule?) -> Unit,
    level: LogLevel?,
    onLevelChange: (LogLevel?) -> Unit,
    period: LogPeriod,
    onPeriodChange: (LogPeriod) -> Unit,
    trace: String?,
    onFocusTrace: (String?) -> Unit,
    page: Int,
    hasOlder: Boolean,
    onChangePage: (Int) -> Unit,
    result: LogPage?,
    entries: List<LogEntry>,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = true)
    var selectedKey by remember(entries, trace) { mutableStateOf<String?>(entries.firstOrNull()?.let { "${it.atMs}:${it.spanId}" }) }
    val selected = remember(entries, selectedKey) {
        entries.firstOrNull { "${it.atMs}:${it.spanId}" == selectedKey } ?: entries.firstOrNull()
    }
    var showSearch by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxSize().padding(start = inset, end = inset, top = 8.dp, bottom = bottom + 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (screen == SettingsPage.Performance && trace == null) {
            PerformanceSummary(config.mode, cleared)
        }
        // Compact D-pad chip bar for fast filtering without tedious dropdowns.
        androidx.compose.foundation.lazy.LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (trace != null) {
                item("trace-back") {
                    TvGlassPillButton(onClick = { onFocusTrace(null) }, prominent = true) {
                        Text("返回筛选列表", fontSize = 13.sp)
                    }
                }
            } else {
                if (recent) {
                    item("live-toggle") {
                        TvGlassPillButton(
                            onClick = { onPausedChange(!paused) },
                            selected = live,
                            enabled = config.mode != LogMode.OFF,
                        ) {
                            Text(if (live) "自动刷新中" else "已暂停刷新", fontSize = 13.sp)
                        }
                    }
                } else {
                    item("refresh") {
                        TvGlassPillButton(onClick = onRefresh) {
                            Text("刷新", fontSize = 13.sp)
                        }
                    }
                    item("period") {
                        val nextPeriod = LogPeriod.entries[(period.ordinal + 1) % LogPeriod.entries.size]
                        TvGlassPillButton(onClick = { onPeriodChange(nextPeriod) }, selected = period != LogPeriod.All) {
                            Text(period.title, fontSize = 13.sp)
                        }
                    }
                }
                if (screen != SettingsPage.Errors) {
                    item("level-cycle") {
                        val levels = listOf(null, LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO, LogLevel.DEBUG)
                        val next = levels[(levels.indexOf(level) + 1) % levels.size]
                        TvGlassPillButton(onClick = { onLevelChange(next) }, selected = level != null) {
                            Text(level?.name ?: "全部级别", fontSize = 13.sp)
                        }
                    }
                }
                tvQuickModules.forEach { mod ->
                    item("mod-${mod?.name ?: "all"}") {
                        TvGlassPillButton(onClick = { onModuleChange(mod) }, selected = module == mod) {
                            Text(mod?.title ?: "全部模块", fontSize = 13.sp)
                        }
                    }
                }
                item("search-toggle") {
                    TvGlassPillButton(onClick = { showSearch = !showSearch }, selected = showSearch || query.isNotBlank()) {
                        Text(if (query.isBlank()) "关键词搜索" else "搜索：$query", fontSize = 13.sp)
                    }
                }
            }
        }

        if (showSearch && trace == null) {
            SettingsInput(
                value = query,
                onValueChange = onQueryChange,
                label = "搜索插件、事件、错误码或 Trace ID（支持手机实时打字）",
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Master-Detail split panes for 10-foot readability.
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Left: entry list
            androidx.compose.material3.Surface(
                modifier = Modifier.weight(0.46f).fillMaxHeight(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                color = cardColor,
            ) {
                if (entries.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                        when {
                            result == null -> Text("正在读取…", color = colors.onSurfaceVariant, fontSize = 15.sp)
                            result.failed -> TvGlassPillButton(onClick = onRetry) { Text("读取失败，重试", fontSize = 14.sp) }
                            else -> Text("暂无匹配记录", color = colors.onSurfaceVariant, fontSize = 15.sp)
                        }
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            contentPadding = PaddingValues(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            itemsIndexed(entries, key = { idx, e -> "${e.atMs}:${e.spanId}:$idx" }) { _, entry ->
                                val key = "${entry.atMs}:${entry.spanId}"
                                val active = key == "${selected?.atMs}:${selected?.spanId}"
                                val accent = entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN
                                val title = entry.plugin?.let { "${it.id} · ${it.stage.label}" } ?: entry.name
                                val sub = buildString {
                                    append("${logTime(entry.atMs)} · ${entry.module.title} · ${entry.level.name}")
                                    entry.elapsedMs?.let { append(" · ${it}ms") }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .tvFocusableSurface(
                                            shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                                            scaleFocused = 1.015f,
                                            selected = active,
                                            onFocused = {
                                                selectedKey = key
                                                if (live) onPausedChange(true)
                                            },
                                            onClick = {
                                                selectedKey = key
                                                if (trace == null) onFocusTrace(entry.traceId)
                                            },
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = title,
                                            fontSize = 14.sp,
                                            lineHeight = 19.sp,
                                            color = if (accent) colors.primary else colors.onSurface,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = sub,
                                            fontSize = 12.sp,
                                            lineHeight = 16.sp,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                        )
                                    }
                                    entry.value?.let {
                                        Text(it.toString(), fontSize = 12.sp, color = colors.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        if (page > 0 || hasOlder) {
                            SettingsDivider()
                            LogPager(page, hasOlder, onChangePage)
                        }
                    }
                }
            }

            // Right: focused entry inspector
            androidx.compose.material3.Surface(
                modifier = Modifier.weight(0.54f).fillMaxHeight(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                color = cardColor,
            ) {
                if (selected == null) {
                    Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                        Text("移动遥控器焦点浏览左侧日志详情", color = colors.onSurfaceVariant, fontSize = 15.sp)
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = selected.plugin?.let { "${it.id} · ${it.stage.label}" } ?: selected.name,
                            fontSize = 17.sp,
                            lineHeight = 23.sp,
                            color = if (selected.level == LogLevel.ERROR || selected.level == LogLevel.WARN) colors.primary else colors.onSurface,
                        )
                        Text(
                            text = buildString {
                                append("${logTime(selected.atMs)} · ${selected.module.title} · ${selected.level.name}")
                                selected.value?.let { append(" · value=$it") }
                                selected.elapsedMs?.let { append(" · 耗时 $it ms") }
                            },
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant,
                        )
                        SettingsDivider()
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .tvReadableBlock()
                                .padding(8.dp),
                        ) {
                            Text(
                                text = buildString {
                                    if (selected.description.isNotBlank()) appendLine(selected.description)
                                    appendLine("Trace ID  ${selected.traceId}")
                                    appendLine("Span ID   ${selected.spanId}")
                                    selected.parentId?.let { appendLine("Parent    $it") }
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurface,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        ) {
                            if (trace == null) {
                                TvGlassPillButton(onClick = { onFocusTrace(selected.traceId) }, prominent = true) {
                                    Text("查看完整 Trace 链路", fontSize = 13.sp)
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
private fun LogPager(page: Int, hasOlder: Boolean, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { change(page - 1) }, enabled = page > 0) { Text("上一页") }
        Text("第 ${page + 1} 页", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = { change(page + 1) }, enabled = hasOlder) { Text("下一页") }
    }
}

@Composable
private fun LogEntryCard(entry: LogEntry, copy: (String) -> Unit, focus: (() -> Unit)?, onExpand: () -> Unit) {
    var expanded by remember(entry) { mutableStateOf(focus == null) }
    SettingsSection {
        SettingsLine(entry.plugin?.let { "${it.id} · ${it.stage.label}" } ?: entry.name, entry.value?.toString(),
            subtitle = buildString {
                append("${logTime(entry.atMs)} · ${entry.module.title} · ${entry.level.name}")
                entry.elapsedMs?.let { append(" · 耗时 $it ms") }
            }, accent = entry.level == LogLevel.ERROR || entry.level == LogLevel.WARN) {
            if (!expanded) onExpand()
            expanded = !expanded
        }
        if (expanded) {
            Text(buildString {
                if (entry.description.isNotBlank()) appendLine(entry.description)
                if (focus != null) appendLine("Trace ID  ${entry.traceId}")
                append("Span ID   ${entry.spanId}")
                entry.parentId?.let { append("\nParent    $it") }
            }, Modifier.padding(horizontal = 16.dp, vertical = 6.dp).tvReadableBlock(),
                fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
            SettingsDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { copy(entry.text()) }) { Text("复制记录") }
                if (focus != null) TextButton(onClick = focus) { Text("查看完整链路") }
            }
        }
    }
}

private data class Metric(val title: String, val value: String, val subtitle: String? = null)

private fun PlaybackPerformance.Snapshot.metrics(): List<Metric> {
    if (items == 0 && loadsStarted == 0) return emptyList()
    fun ms(value: Long?) = value?.let { "$it ms" } ?: "未测得"
    val rate = rebufferRate?.let { String.format(Locale.ROOT, "%.2f%%", it * 100) } ?: "未测得"
    return listOf(
        Metric("当前曲目首帧音频输出", ms(firstAudioMs), "音源解析 ${ms(sourceResolvedMs)} · 就绪 ${ms(readyMs)}"),
        Metric("首帧音频输出耗时", "${samples.count { it.firstOutputMs != null }} 个样本",
            "P50  ${ms(firstAudioP50Ms)} · P95  ${ms(firstAudioP95Ms)}"),
        Metric("卡顿率", rate, "播放 ${ms(playedMs)} · 再缓冲 $rebufferCount 次，共 ${ms(rebufferMs)}"),
        Metric("网络读取", logSize(networkBytes), "缓存 ${logSize(cacheBytes)} · 本地 ${logSize(localBytes)}"),
    )
}

@Composable
private fun PerformanceSummary(mode: LogMode, cleared: Long) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val enabled = mode == LogMode.STANDARD || mode == LogMode.DETAILED
    val metrics by produceState(emptyList<Metric>(), lifecycle, enabled, cleared) {
        value = emptyList()
        if (enabled) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive && CodaLogger.enabled()) {
                value = withContext(Dispatchers.Default) {
                    // Include the interval still playing or stalled on the Media3 elapsed-realtime clock.
                    if (CodaLogger.enabled()) PlaybackPerformance.snapshot(android.os.SystemClock.elapsedRealtime()).metrics()
                    else emptyList()
                }
                delay(2_000)
            }
        }
    }
    SettingsSection("本次播放会话", footer = "仅统计实际观测到的输出，播放状态变化不会代替音频输出时间。下方为留存的性能日志。") {
        Column(Modifier.fillMaxWidth().tvReadableBlock()) {
            if (!enabled) SettingsLine("当前未记录性能", subtitle = "选择标准或详细诊断模式后采集")
            else if (metrics.isEmpty()) SettingsLine("尚无播放样本")
            else metrics.forEachIndexed { index, metric ->
                if (index > 0) SettingsDivider()
                SettingsLine(metric.title, metric.value, subtitle = metric.subtitle)
            }
        }
    }
}
