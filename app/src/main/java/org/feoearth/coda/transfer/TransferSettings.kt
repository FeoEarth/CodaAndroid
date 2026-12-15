// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import org.feoearth.coda.*

internal val LocalTransferBack = staticCompositionLocalOf<MutableState<(() -> Unit)?>?> { null }

@Composable
internal fun TransferSettings(
    accounts: MusicAccounts, modifier: Modifier, inset: Dp, bottom: Dp,
    libraryBusy: () -> Boolean, refreshLibrary: (MusicProvider) -> Unit,
) {
    val active = accounts.enabledAccounts.filter { it.provider.transferReadable }
    var source by remember { mutableStateOf(active.firstOrNull()) }
    val from = active.find { it.provider == source?.provider && it.id == source?.id } ?: active.firstOrNull()
    val destinations = active.filter { it.provider.writable && it.provider != from?.provider }
    var target by remember(from?.provider, from?.id) { mutableStateOf(destinations.firstOrNull()) }
    val to = destinations.find { it.provider == target?.provider && it.id == target?.id } ?: destinations.firstOrNull()
    var opened by remember(from?.provider, from?.id, to?.provider, to?.id) { mutableStateOf(false) }
    Column(modifier.fillMaxSize().padding(horizontal = inset).padding(bottom = bottom + 10.dp)) {
        if (!opened || from == null || to == null) {
            Stages(0)
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                item { Heading("来源账号") }
                if (active.isEmpty()) item { Hint("请先登录并启用支持读取歌单的账号。") }
                items(active) { account -> AccountChoice(account, account == from) { source = account } }
                item { Heading("迁移到") }
                if (destinations.isEmpty() && from != null) item { Hint("请启用另一个支持搜索、新建歌单和添加歌曲的平台。") }
                items(destinations) { account -> AccountChoice(account, account == to) { target = account } }
                item {
                    Hint("预览时会向目标平台查询曲名和歌手。确认前不会写入。仅补充缺少的歌曲，保留双方原有内容。")
                    Hint("离开页面将暂停。再次选择相同账号可读取已保存的进度和报告。")
                }
            }
            Primary("读取歌单和同步进度", from != null && to != null) { opened = true }
        } else {
            val route = TransferRoute(MusicRequestContext(from.provider, from.id), MusicRequestContext(to.provider, to.id))
            key(route, route.revisions, accounts.generation(from.provider), accounts.generation(to.provider)) {
                val context = LocalContext.current.applicationContext
                val scope = rememberCoroutineScope()
                val state = remember {
                    TransferController(scope, context.noBackupFilesDir, PlatformTransferRemote(route, accounts, libraryBusy)) {
                        refreshLibrary(to.provider)
                    }
                }
                LaunchedEffect(state) { state.load() }
                val direction = "${from.provider.label} · ${from.nickname} → ${to.provider.label} · ${to.nickname}"
                Workspace(state, direction) { opened = false }
            }
        }
    }
}

@Composable
private fun AccountChoice(account: SavedMusicAccount, selected: Boolean, action: () -> Unit) {
    MusicLine(account.nickname.ifBlank { account.provider.label }, account.provider.label, action = action,
        leading = {
            Box {
                AccountAvatar(account, Modifier.size(44.dp))
                Icon(PlatformMarks[account.provider], null, Modifier.size(19.dp).align(Alignment.BottomEnd),
                    tint = MaterialTheme.colorScheme.primary)
            }
        }) { CodaCheck(selected) }
}

@Composable
private fun Stages(current: Int) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("账号", "歌单", "匹配", "报告").forEachIndexed { index, label ->
            val color = if (current == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            Column(Modifier.weight(1f)) {
                HorizontalDivider(thickness = 2.dp, color = if (index <= current) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant)
                Text("${index + 1} $label", Modifier.padding(top = 5.dp), color = color, style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (current == index) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun ColumnScope.Workspace(state: TransferController, direction: String, changeAccounts: () -> Unit) {
    val catalog = state.catalog
    val preview = state.preview
    val report = state.report
    val editing = state.correction
    var details by remember { mutableStateOf<Long?>(null) }
    val detail = preview?.plans?.find { it.source.id == details }
    var binding by remember(catalog) { mutableStateOf<CatalogEntry?>(null) }
    val selecting = binding
    var confirm by remember { mutableStateOf<TransferPreview?>(null) }
    val back: () -> Unit = {
        when {
            state.busy -> state.pause()
            editing != null -> state.edit(null)
            detail != null -> details = null
            selecting != null -> binding = null
            preview != null && report == null -> state.editSelection()
            else -> changeAccounts()
        }
    }
    val latest by rememberUpdatedState(back)
    val host = LocalTransferBack.current
    DisposableEffect(host) {
        val handler = { latest() }
        host?.value = handler
        onDispose { if (host?.value === handler) host.value = null }
    }
    BackHandler(onBack = back)
    Stages(if (report != null) 3 else if (preview != null) 2 else 1)
    val stage = when {
        editing != null -> "手动纠正"
        detail != null -> detail.source.title
        selecting != null -> "选择目标歌单"
        report != null && state.busy -> "正在同步"
        report != null -> "迁移报告"
        preview != null -> "匹配预览"
        else -> "选择歌单"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stage, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (catalog != null && preview == null && selecting == null) TextButton(onClick = state::load, enabled = !state.busy) {
            Text("刷新")
        }
        TextButton(onClick = back, enabled = !state.busy) {
            Text(if (selecting == null && detail == null && (preview == null || report != null)) "更换账号" else "上一步")
        }
    }
    Progress(state)
    val playlists = remember(catalog) { TransferFilter() }
    val plans = remember(catalog, report != null) { TransferFilter() }
    val songs = remember(details) { TransferFilter() }
    val correctionQuery = remember(editing?.row?.key) {
        mutableStateOf(editing?.row?.song?.let { PlaybackIdentity.queries(it).firstOrNull()?.take(180) }.orEmpty())
    }
    key(editing != null, details, selecting?.id, preview != null, report != null) {
        val reduced = LocalReducedMotion.current
        val opacity = remember { Animatable(if (reduced) 1f else 0f) }
        val fade = CodaMotion.fade<Float>()
        LaunchedEffect(Unit) { opacity.animateTo(1f, fade) }
        Column(Modifier.weight(1f).fillMaxWidth().graphicsLayer { alpha = opacity.value }) {
            when {
                editing != null -> CorrectionList(state, editing, correctionQuery)
                detail != null -> SongList(state, detail, report, songs)
                preview != null -> PlanList(state, direction, preview, report, plans) { details = it }
                catalog != null && selecting != null -> TargetList(catalog, selecting) {
                    state.bind(selecting, it)
                    binding = null
                }
                catalog != null -> PlaylistList(state, catalog, direction, playlists) { binding = it }
                else -> Hint(direction)
            }
        }
    }
    when {
        state.busy -> Primary(if (state.stopping) "正在暂停…" else "暂停", !state.stopping, state::pause)
        editing != null -> Primary("搜索其他版本", correctionQuery.value.isNotBlank()) { state.search(correctionQuery.value) }
        detail != null -> Primary(if (report == null) "返回预览 · 待加入 ${detail.additions.size} 首" else "返回报告", true, back)
        selecting != null -> Primary("取消更改", true, back)
        report != null -> Primary(if (report.problem != null || report.results.isEmpty()) "刷新并重新核对" else "继续增量同步", true, state::load)
        preview != null -> {
            val label = when {
                preview.total > 0 -> "确认加入 ${preview.total} 首"
                preview.canSave -> "保存同步关联"
                else -> "暂无可加入的歌曲"
            }
            Primary(label, preview.total > 0 || preview.canSave) { confirm = preview }
        }
        catalog != null -> Primary(if (state.message == null) "预览 ${state.selected.size} 个歌单" else "继续匹配 · ${state.selected.size} 个歌单",
            state.selected.isNotEmpty(), state::prepare)
        else -> Primary("重新读取", true, state::load)
    }
    confirm?.let { value ->
        LiquidGlassAlertDialog(
            onDismissRequest = { confirm = null }, title = if (value.total > 0) "确认写入目标账号？" else "保存歌单关联？",
            message = if (value.total == 0) "仅在本机记住已选歌单的关联，方便下次同步。不会修改平台歌单。"
            else "$direction\n新建 ${value.newLists} 个私密歌单，加入 ${value.total} 首，跳过 ${value.skipped} 首。仅添加歌曲，保留目标原有内容和顺序。已有歌单沿用其当前公开范围。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { confirm = null },
                LiquidDialogAction(if (value.total > 0) "开始同步" else "保存") { confirm = null; state.commit(value) },
            ),
        )
    }
}

@Composable
private fun Progress(state: TransferController) {
    state.progress?.let {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Hint(it)
    }
    state.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun Primary(label: String, enabled: Boolean, click: () -> Unit) {
    CodaAction(click, Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 48.dp), enabled, prominent = true) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}
