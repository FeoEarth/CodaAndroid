// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import android.os.Build
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val PAGE_SIZE = 100

@Composable
internal fun localCoverFlowTracks(active: Boolean): List<Track> {
    if (!active) return emptyList()
    val music = LocalContext.current.localMusic
    val revision by music.revision.collectAsState()
    val tracks by produceState(emptyList<Track>(), revision) {
        value = withContext(Dispatchers.IO) {
            runCatching { music.index.page(LocalQuery(LocalShelf.Recent), limit = 200, playableOnly = true)
                .songs.map { it.track } }.getOrDefault(emptyList())
        }
    }
    return tracks
}

@Composable
internal fun LocalMusicScreen(
    model: CodaModel, bottom: Dp, showBack: Boolean, back: () -> Unit, downloads: () -> Unit,
    libraryHeader: (@Composable (openSources: () -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val music = context.localMusic
    val visible = LocalPhoneTabVisible.current
    val revision by music.revision.collectAsStateWhile(visible)
    val focus = LocalFocusManager.current
    var shelf by rememberSaveable { mutableStateOf(LocalShelf.Songs) }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var groupName by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var parentPage by rememberSaveable { mutableIntStateOf(0) }
    var parentSearch by rememberSaveable { mutableStateOf("") }
    var showSources by rememberSaveable { mutableStateOf(false) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) exportId?.let { music.exportList(it, uri) }
        exportId = null
    }
    val tv = LocalTvEnvironment.current.active
    val searchFocus = remember { FocusRequester() }
    var focusAfterGroupChange by remember { mutableStateOf(false) }
    fun onGroupChanged() {
        if (tv) focusAfterGroupChange = true else focus.clearFocus()
    }
    LaunchedEffect(group) {
        if (focusAfterGroupChange) {
            withFrameNanos { }
            searchFocus.requestFocus()
            focusAfterGroupChange = false
        }
    }
    val query = LocalQuery(shelf, group, search)
    val list = rememberLazyListState()
    var data by remember(query, page) { mutableStateOf<LocalPage?>(null) }
    var failed by remember(query, page) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var skipped by remember { mutableIntStateOf(0) }
    fun leaveGroup() {
        group = null
        page = parentPage
        search = parentSearch
        onGroupChanged()
    }
    if (visible) androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        music.verifyAccess()
    }
    BackHandler(visible && group != null) { leaveGroup() }
    LaunchedEffect(visible, revision, query, page, retry) {
        if (!visible) return@LaunchedEffect
        failed = false
        if (search.isNotEmpty()) delay(200)
        try {
            val (result, lost) = withContext(Dispatchers.IO) {
                music.index.page(query, page * PAGE_SIZE, PAGE_SIZE) to music.index.skippedLegacy()
            }
            skipped = lost
            if (page > 0 && result.songs.isEmpty() && result.groups.isEmpty()) page-- else data = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { failed = true }
    }
    val localRoot = group == null && libraryHeader != null
    var previous by remember { mutableStateOf(query to page) }
    LaunchedEffect(query, page) {
        // The local search field scrolls with the list. Keep it visible while typing.
        val editingSearch = localRoot && previous.first.group == null && previous.first.search != search
        if (!editingSearch && previous != (query to page)) list.requestScrollToItem(0)
        previous = query to page
    }
    if (visible && showSources) LocalSourcesWindow(music, { showSources = false }, downloads)
    if (visible && creating) NewLocalPlaylist(music) { creating = false }
    if (visible && deleting) LiquidGlassAlertDialog({ deleting = false }, "删除本地歌单？", "音频和曲库记录都会保留。",
        listOf(LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { deleting = false },
            LiquidDialogAction("删除", LiquidDialogActionRole.Destructive) {
                group?.let { id -> music.change { deletePlaylist(id) } }
                deleting = false
                leaveGroup()
            }))
    if (visible) detail?.let { id -> LocalSongWindow(model, music, id) { detail = null } }
    Column(Modifier.widthIn(max = 800.dp).fillMaxSize().tvSongListPane(visible)) {
        if (group != null) BackLabel(stringResource(shelf.label), ::leaveGroup)
        else if (showBack) BackLabel(stringResource(R.string.nav_library), back)
        val searchField: @Composable () -> Unit = {
            SearchField(search, { page = 0; search = it.takeSearchText(128) },
                if (shelf == LocalShelf.Playlists && group == null) stringResource(R.string.nav_local_playlist_hint) else stringResource(R.string.nav_local_hint),
                { if (!tv) focus.clearFocus() }, modifier = if (tv) Modifier.focusRequester(searchFocus) else Modifier, capsule = true)
        }
        if (!localRoot) Column(Modifier.padding(horizontal = 20.dp)) {
            PageTitle(if (group == null) stringResource(R.string.nav_local_music) else groupName, root = false) {
                IconButton({ showSources = true }) { Icon(Icons.Default.Add, stringResource(R.string.nav_import_sources)) }
            }
            searchField()
        }
        if (!localRoot && group == null) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(LocalShelf.entries) { option ->
                val active = shelf == option
                Text(stringResource(option.label), Modifier.clip(CircleShape)
                    .background(if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                    .tvControlOutline(CircleShape).selectable(active, role = Role.Tab) { page = 0; shelf = option; if (!tv) focus.clearFocus() }
                    .padding(horizontal = 15.dp, vertical = 12.dp), fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
            }
        }
        if (!localRoot) LocalScanProgress(music)
        val result = data
        val playable = remember(result) { result?.songs.orEmpty().filter { it.available } }
        val tracks = remember(playable) { playable.map { it.track } }
        // Keep the restored scroll position away from the short initial loading list.
        // Once mounted, keep the same list through search updates so the IME stays attached.
        var mounted by remember { mutableStateOf(false) }
        if (localRoot && result != null && !mounted) SideEffect { mounted = true }
        val loadingList = rememberLazyListState()
        val shelfScroll = rememberScrollState()
        val viewport = if (result == null && (!localRoot || !mounted)) loadingList else list
        LazyColumn(Modifier.fillMaxWidth().imePadding().tvListNavigation(viewport), state = viewport,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 20.dp)) {
            if (localRoot) {
                item(key = "local-library-header") {
                    Column(Modifier.fillMaxWidth()) { libraryHeader?.invoke { showSources = true } }
                }
                item(key = "local-library-search") {
                    searchField()
                }
                item(key = "local-library-shelves") {
                    LocalLibraryShelves(shelf, shelfScroll) { page = 0; shelf = it; if (!tv) focus.clearFocus() }
                    LocalScanProgress(music)
                }
            }
            if (skipped > 0) item { MutedText("旧曲库有 $skipped 项无法解析，已保留原始记录") }
            if (shelf == LocalShelf.Playlists) item {
                Row {
                    if (group == null) TextButton({ creating = true }) { Text("新建歌单") }
                    else {
                        listOf("m3u8", "m3u").forEach { ext ->
                            TextButton({
                                exportId = group
                                export.launch(groupName.replace('/', '_') + "." + ext)
                            }) { Text("导出 " + ext.uppercase()) }
                        }
                        TextButton({ deleting = true }) { Text("删除歌单", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
            if (shelf == LocalShelf.Images) item { MutedText("已分轨的原始音频保留在这里，歌曲列表只显示分轨。") }
            if (shelf == LocalShelf.Duplicates) item { MutedText("按 ISRC 或歌名、歌手与相近时长筛选，副本分别保留。") }
            when {
                failed || result == null -> item { FeedStatus(!failed, failed, "") { retry++ } }
                result.groups.isEmpty() && result.songs.isEmpty() -> item {
                    Column(Modifier.padding(vertical = if (localRoot) 20.dp else 32.dp).fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val prompt = localRoot && search.isBlank() && shelf == LocalShelf.Songs
                        MutedText(when {
                            search.isNotBlank() -> stringResource(R.string.nav_no_results)
                            group != null && shelf == LocalShelf.Playlists -> "在歌曲菜单的「歌曲信息与歌单」中添加歌曲"
                            shelf == LocalShelf.Duplicates -> "没有发现可能重复的歌曲"
                            shelf == LocalShelf.Missing -> "没有失效的文件"
                            prompt -> stringResource(R.string.nav_local_start)
                            else -> stringResource(R.string.nav_empty)
                        })
                        if (prompt) CodaAction(onClick = { showSources = true }, prominent = true) {
                            Text(stringResource(R.string.nav_local_import), fontWeight = FontWeight.SemiBold)
                        }
                        if (libraryHeader == null) TextButton({ showSources = true }) { Text("导入音乐或管理来源") }
                    }
                }
                else -> {
                    if (page > 0 || result.more) item {
                        LocalPageButtons(page, result.more) { page = it }
                    }
                    items(result.groups, key = { it.key }) { item ->
                        Row(Modifier.fillMaxWidth().tvControlOutline().clickable {
                            parentPage = page
                            parentSearch = search
                            search = ""
                            page = 0
                            groupName = item.title
                            group = item.key
                            onGroupChanged()
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Artwork(Track(item.key, item.title, "", artwork = item.cover), Modifier.size(52.dp), pixels = 140,
                                circular = shelf == LocalShelf.Artists, continuous = true)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                MutedText(listOf(item.subtitle, "${item.count} 首").filter(String::isNotBlank).joinToString(" · "))
                            }
                            Chevron()
                        }
                    }
                    itemsIndexed(result.songs, key = { _, row -> row.position?.let { "pos:$it" } ?: row.track.id }) { _, row ->
                        val track = row.track
                        val position = row.position
                        val pid = group
                        val number = track.localInfo?.number
                        if (shelf == LocalShelf.Albums && number != null) MutedText("碟 ${track.localInfo.disc ?: 1} · 第 $number 首")
                        if (!row.available) Text("无法访问 · 轻触重新关联", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                        TrackRow(track, model, play = {
                            if (row.available) model.play(tracks, playable.indexOf(row)) else detail = track.id
                        }, localOptions = { detail = track.id },
                            remove = if (position != null && pid != null) ({
                                music.change { removeMember(pid, position) }
                            }) else null, removeLabel = "从歌单移除")
                    }
                    if (page > 0 || result.more) item { LocalPageButtons(page, result.more) { page = it } }
                }
            }
        }
    }
}

@Composable
internal fun LocalPageButtons(page: Int, more: Boolean, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton({ change(page - 1) }, enabled = page > 0) { Text("上一页") }
        MutedText("第 ${page + 1} 页")
        TextButton({ change(page + 1) }, enabled = more) { Text("下一页") }
    }
}

@Composable
private fun LocalScanProgress(music: LocalMusicRepository) {
    val scan by music.status.collectAsStateWhile(LocalPhoneTabVisible.current)
    if (scan.busy || scan.message != null) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (scan.busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(if (scan.count == 0) "正在更新曲库…" else "已扫描 ${scan.count} 首", Modifier.weight(1f))
            TextButton(music::cancel) { Text("停止") }
        } else MutedText(scan.message.orEmpty())
    }
}

@Composable
private fun LocalSourcesWindow(music: LocalMusicRepository, dismiss: () -> Unit, downloads: () -> Unit) {
    val context = LocalContext.current
    val motion = rememberPanelMotion(dismiss)
    val sources by music.sources.collectAsState()
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        music.importAudio(it); motion.close()
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) music.addTree(it)
        motion.close()
    }
    val playlist = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) music.importList(it)
        motion.close()
    }
    val audio = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) music.automatic(true) else music.notice("未授予音频读取权限，仍可手动导入")
        motion.close()
    }
    GlassPlaylistWindow("音乐来源", dismiss, motion = motion) {
        LazyColumn(Modifier.weight(1f, fill = false)) {
            item {
                MutedText("只读取所选音频。移除曲库记录不会删除原始文件。")
                TextButton({ files.launch(arrayOf("audio/*", "application/ogg", "application/flac")) }) { Text("选择音频文件") }
                TextButton({ folder.launch(null) }) { Text("添加或重新授权文件夹") }
                TextButton({ playlist.launch(arrayOf("*/*")) }) { Text("导入 CUE、M3U 或 M3U8") }
                MutedText("请先导入对应音频。扫描文件夹时自动读取同目录 CUE。")
                TextButton({ music.rescan(); motion.close() }) {
                    Icon(Icons.Default.Refresh, null)
                    Spacer(Modifier.width(6.dp))
                    Text("重新扫描全部来源")
                }
                val granted = context.canScanAudio()
                SettingsToggle("自动扫描设备音乐", sources.automatic && granted, change = {
                    if (it && !granted) audio.launch(audioPermission(Build.VERSION.SDK_INT))
                    else { music.automatic(it); motion.close() }
                })
                MutedText("开启后读取系统媒体库中的音乐，在应用启动和媒体库变化时更新。")
                if (sources.automatic && !granted) TextButton({ music.automatic(false); motion.close() }) { Text("权限已失效，停用扫描") }
                TextButton({ dismiss(); downloads() }) { Text("打开我的下载") }
            }
            items(sources.folders) { path ->
                val uri = path.toUri()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(DocumentsContract.getTreeDocumentId(uri), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton({ music.disconnectTree(path) }) { Text("停止扫描") }
                }
            }
        }
    }
}

@Composable
private fun NewLocalPlaylist(music: LocalMusicRepository, dismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    LiquidGlassAlertDialog(dismiss, "新建本地歌单", actions = listOf(
        LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
        LiquidDialogAction("创建", enabled = name.isNotBlank()) {
            music.change { createPlaylist(name) }
            dismiss()
        })) {
        LiquidDialogTextField(name, { name = it.take(120) }, label = "歌单名称")
    }
}

@Composable
private fun LocalSongWindow(model: CodaModel, music: LocalMusicRepository, id: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    val revision by music.revision.collectAsState()
    val details by produceState<LocalDetails?>(null, id, revision) {
        value = withContext(Dispatchers.IO) { music.index.details(id) }
    }
    val song = details ?: return
    var mode by rememberSaveable { mutableStateOf("info") }
    val repair = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) { music.importAudio(listOf(it), id); dismiss() }
    }
    val cover = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) { music.cover(id, it); dismiss() }
    }
    when (mode) {
        "edit" -> {
            val fields = remember(id) { mutableStateMapOf<LocalField, String>() }
            GlassPlaylistWindow("编辑曲库标签", dismiss, actions = { close ->
                TextButton(close) { Text("取消") }
                TextButton(enabled = fields.isNotEmpty() && fields.all { (key, value) -> key.valid(value) }, onClick = {
                    val next = song.fields + fields.mapValues { it.value.trim() }
                    music.change { edit(id, next) }
                    close()
                }) { Text("保存") }
            }) {
                MutedText("标签只保存在 Coda，重新扫描时保留。曲号和碟号支持 1/12 格式。")
                LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(LocalField.entries) { key ->
                        val text = fields[key] ?: song.fields[key].orEmpty()
                        LiquidDialogTextField(text, { fields[key] = it.take(512) }, label = key.label,
                            supportingText = if (key in fields && !key.valid(text)) "请检查格式或数值" else null)
                    }
                }
            }
        }
        "playlist" -> FavoriteSheet(model, song.track, dismiss)
        "hide" -> LiquidGlassAlertDialog(dismiss, "从曲库移除？", "只隐藏此曲目，保留原文件、收藏与历史。再次手动导入可恢复。",
            listOf(LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
                LiquidDialogAction("移除", LiquidDialogActionRole.Destructive) { music.change { hide(id) }; dismiss() }))
        else -> GlassPlaylistWindow("歌曲信息", dismiss) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item {
                    Text(song.track.title, fontWeight = FontWeight.SemiBold, maxLines = 2)
                    MutedText(song.folder + " / " + song.track.localFilename.orEmpty())
                    MutedText(listOfNotNull(song.tags.specification().ifBlank { null },
                        song.bytes.takeIf { it > 0 }?.let { Formatter.formatShortFileSize(context, it) })
                        .joinToString(" · "))
                    if (!song.available) TextButton({ repair.launch(arrayOf("audio/*")) }) { Text("选择移动后的文件") }
                    TextButton({ mode = "playlist" }) {
                        val liked = model.favoriteState(song.track)
                        Icon(favoriteIcon(liked), favoriteDescription(liked, local = true), Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("收藏到歌单")
                    }
                    Row {
                        TextButton({ mode = "edit" }) { Text("编辑标签") }
                        if (song.edited) TextButton({ music.change { edit(id, null) } }) { Text("恢复原始标签") }
                    }
                    Row {
                        TextButton({ cover.launch(arrayOf("image/*")) }) { Text("选择封面") }
                        TextButton({ music.cover(id, null) }) { Text("使用内嵌封面") }
                    }
                }
                items(LocalField.entries.filter { !song.fields[it].isNullOrBlank() }) { field ->
                    Column(Modifier.padding(vertical = 5.dp)) {
                        MutedText(field.label)
                        Text(song.fields[field].orEmpty())
                    }
                }
                item { TextButton({ mode = "hide" }) { Text("从曲库移除", color = MaterialTheme.colorScheme.error) } }
            }
        }
    }
}
