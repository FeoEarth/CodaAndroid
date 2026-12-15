// SPDX-License-Identifier: AGPL-3.0-or-later
// Library browsing and collection controls follow Coda's DownloadedMusicView.
package org.feoearth.coda

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DownloadsScreen(model: CodaModel, route: DownloadLibraryRoute?, bottom: Dp, showBack: Boolean,
    back: () -> Unit, open: (DownloadLibraryRoute) -> Unit,
) {
    val manager = model.downloadManager
    val tabVisible = LocalPhoneTabVisible.current
    if (route == DownloadLibraryRoute.Tasks) {
        DownloadTasksScreen(manager, bottom, back)
        return
    }
    val scopes by manager.activeScopes.collectAsStateWhile(tabVisible)
    val indexed by manager.offlineLibrary.collectAsStateWhile(tabVisible)
    val library = indexed?.takeIf { it.scopes == scopes }?.library
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        if (showBack) CatalogBackBar(when (route) {
            null -> "音乐库"
            is DownloadLibraryRoute.Collection -> route.category.title
            else -> "我的下载"
        }, back = back)
        if (library == null) {
            CenterMessage { CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.dp) }
        } else when (route) {
            null -> DownloadLibraryHome(manager, library, bottom, open)
            is DownloadLibraryRoute.Category -> if (route.category == DownloadCategory.Songs) {
                DownloadSongList(model, route.category, library.songs, null, bottom)
            } else DownloadCollections(library.groups(route.category), route.category, bottom) { group ->
                open(DownloadLibraryRoute.Collection(route.category, group.key))
            }
            is DownloadLibraryRoute.Collection -> {
                val collection = library.groups(route.category).firstOrNull { it.key == route.key }
                if (collection == null) CenterMessage { MutedText("此集合暂无已下载歌曲") }
                else DownloadSongList(model, route.category, collection.records, collection, bottom)
            }
            DownloadLibraryRoute.Tasks -> Unit
        }
    }
}

@Composable
private fun DownloadLibraryHome(manager: DownloadManager, library: DownloadedLibrary, bottom: Dp,
    open: (DownloadLibraryRoute) -> Unit,
) {
    val tabVisible = LocalPhoneTabVisible.current
    val countFlow = remember(manager) {
        manager.tasks.map { tasks -> tasks.count { it.status.isActiveOrPending } }.distinctUntilChanged()
    }
    val count by countFlow.collectAsStateWhile(tabVisible, 0)
    val context = LocalContext.current
    LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            PageTitle("我的下载", root = false)
            MutedText("已下载 ${library.songs.size} 首 · ${Formatter.formatShortFileSize(context, library.bytes)}")
        }
        item {
            SettingsSection {
                DownloadCategory.entries.forEachIndexed { index, category ->
                    if (index > 0) SettingsDivider()
                    SettingsLine(category.title, value = library.count(category).toString(), icon = category.icon,
                        kind = SettingsRowKind.Page, action = { open(DownloadLibraryRoute.Category(category)) })
                }
            }
        }
        item {
            SettingsSection {
                SettingsLine("下载任务", value = count.takeIf { it > 0 }?.toString(), icon = PlayerIcons.Downloads,
                    kind = SettingsRowKind.Page, action = { open(DownloadLibraryRoute.Tasks) })
            }
        }
    }
}

@Composable
private fun DownloadCollections(groups: List<DownloadLibraryCollection>, category: DownloadCategory,
    bottom: Dp, open: (DownloadLibraryCollection) -> Unit,
) {
    val saved = remember(groups) { groups.filter { it.savedId != null } }
    val grouped = remember(groups) { groups.filter { it.savedId == null } }
    val padding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 16.dp)
    if (category == DownloadCategory.Albums || category == DownloadCategory.Playlists) {
        LazyVerticalGrid(GridCells.Adaptive(144.dp), contentPadding = padding,
            horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }, contentType = "page-title") { PageTitle(category.title, root = false) }
            if (groups.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }, contentType = "empty") { MutedText("暂无离线${category.title}") }
            for ((label, rows) in listOf("主动下载" to saved, "自动归类" to grouped)) {
                if (rows.isEmpty()) continue
                if (category != DownloadCategory.Playlists) item(span = { GridItemSpan(maxLineSpan) }, contentType = "section-title") { SectionTitle(label) }
                items(rows, key = DownloadLibraryCollection::key, contentType = { "collection-card" }) { group ->
                    Column(Modifier.fillMaxWidth().clip(ContinuousArtworkShape(12.dp))
                        .clickable(role = Role.Button) { open(group) }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        DownloadCollectionCover(group, category, Modifier.fillMaxWidth().aspectRatio(1f))
                        DownloadCollectionLabel(group)
                    }
                }
            }
        }
    } else LazyColumn(contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item(contentType = "page-title") { PageTitle(category.title, root = false) }
        if (groups.isEmpty()) item(contentType = "empty") { MutedText("暂无离线${category.title}") }
        for ((label, rows) in listOf("主动下载" to saved, "自动归类" to grouped)) {
            if (rows.isEmpty()) continue
            if (category == DownloadCategory.Artists) item(contentType = "section-title") { SectionTitle(label) }
            items(rows, key = DownloadLibraryCollection::key, contentType = { "collection-row" }) { group ->
                Row(Modifier.fillMaxWidth().clip(ContinuousArtworkShape(12.dp))
                    .clickable(role = Role.Button) { open(group) }.padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    DownloadCollectionCover(group, category, Modifier.size(56.dp))
                    Column(Modifier.weight(1f)) { DownloadCollectionLabel(group) }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun DownloadCollectionLabel(group: DownloadLibraryCollection) {
    Text(group.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(listOfNotNull(group.subtitle, "${group.records.size} 首").joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis,
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
}

@Composable
private fun DownloadCollectionCover(group: DownloadLibraryCollection, category: DownloadCategory, modifier: Modifier) {
    val context = LocalContext.current
    val shape = if (category == DownloadCategory.Artists) CircleShape else ContinuousArtworkShape(12.dp)
    val local by produceState<List<Track>>(emptyList(), group.coverTracks) {
        value = withContext(Dispatchers.IO) {
            val metadata = OfflineMetadataStore.obtain(context)
            group.coverTracks.mapNotNull { track -> metadata.artworkFile(track.artwork)?.let { track.copy(artwork = it.toURI().toString()) } }
        }
    }
    Box(modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .6f)), contentAlignment = Alignment.Center) {
        when {
            category == DownloadCategory.Platforms -> Icon(PlatformMarks[group.records.first().downloadPlatform], null,
                Modifier.fillMaxSize(.48f), tint = MaterialTheme.colorScheme.primary)
            category == DownloadCategory.Playlists && local.size == 4 -> Column(Modifier.fillMaxSize()) {
                for (offset in listOf(0, 2)) Row(Modifier.weight(1f)) {
                    for (index in offset until offset + 2) Artwork(local[index], Modifier.weight(1f).fillMaxHeight(), radius = 0.dp, pixels = 256)
                }
            }
            local.isNotEmpty() -> Artwork(local.first(), Modifier.matchParentSize(), radius = 0.dp, pixels = 384)
            else -> Icon(category.icon, null, Modifier.fillMaxSize(.38f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun DownloadSongList(model: CodaModel, category: DownloadCategory, records: List<OfflineAudioRecord>,
    collection: DownloadLibraryCollection?, bottom: Dp,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val manager = model.downloadManager
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    val title = collection?.title ?: category.title
    val saved = collection?.savedId
    val savedScope = collection?.records?.firstOrNull()?.scope
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(DownloadSort.Original) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Pair<String, String>>>(emptySet()) }
    val sortMenu = rememberCodaMenuState()
    val actions = rememberCodaMenuState()
    var remove by remember { mutableStateOf<Set<Pair<String, String>>?>(null) }
    var removeCollection by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf<OfflineAudioRecord?>(null) }
    val visible = remember(records, query, sort) { sort.tracks(records, query) }
    val visibleKeys = remember(visible) { visible.mapTo(mutableSetOf()) { it.downloadKey } }
    val selection = selected.intersect(visibleKeys)
    val bytes = remember(records) { records.sumOf { it.meta.bytes } }
    val summary = "${records.size} 首 · ${Formatter.formatShortFileSize(context, bytes)}"
    val deleteLabel = if (saved == null) "从设备移除下载" else "从此集合移除下载"
    LaunchedEffect(visibleKeys) { selected = selection }
    if (selecting) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.Center) {
            Text("已选择 ${selection.size} 首", Modifier.align(Alignment.CenterVertically).padding(end = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            val all = visibleKeys.isNotEmpty() && visibleKeys == selection
            TextButton(enabled = visibleKeys.isNotEmpty() && !removing,
                onClick = { selected = if (all) emptySet() else visibleKeys }) { Text(if (all) "取消全选" else "全选") }
            TextButton(enabled = selection.isNotEmpty() && !removing, onClick = { remove = selection },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("移除") }
            TextButton(enabled = !removing, onClick = { selecting = false; selected = emptySet() }) { Text("完成") }
        }
    }
    LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "header") {
            if (collection == null) {
                PageTitle(title, root = false)
                MutedText(summary)
            } else Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DownloadCollectionCover(collection, category, Modifier.widthIn(max = 216.dp).fillMaxWidth().aspectRatio(1f))
                Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val origin = if (saved != null) "主动下载" else if (category == DownloadCategory.Platforms) null else "自动归类"
                Text(listOfNotNull(origin, collection.subtitle, summary).joinToString(" · "),
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            }
        }
        item(key = "search") {
            SearchField(query, { query = it.take(120) }, if (collection == null) "搜索下载歌曲" else "在此集合中搜索",
                submit = { focus.clearFocus() }, capsule = true)
        }
        if (!selecting) item(key = "actions") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                DetailPrimaryButton("播放全部", PlayerIcons.Play, Modifier.weight(1f), enabled = visible.isNotEmpty()) {
                    focus.clearFocus()
                    model.playDownloads(visible, 0)
                }
                Box {
                    DetailIconButton(PlayerIcons.SourceSliders, "排序：${sort.title}") { sortMenu.open() }
                    CodaMenu(sortMenu, "排序", width = 182.dp) {
                        DownloadSort.entries.forEach { option ->
                            CodaMenuItem(option.title, icon = Icons.Default.Check.takeIf { sort == option }) {
                                sort = option
                                sortMenu.dismiss()
                            }
                        }
                    }
                }
                Box {
                    DetailIconButton(PlayerIcons.More, "管理下载", enabled = records.isNotEmpty()) { actions.open() }
                    CodaMenu(actions, "管理下载", width = 196.dp) {
                        CodaMenuItem("选择歌曲", icon = Icons.Default.Check, enabled = visible.isNotEmpty()) {
                            actions.dismiss()
                            selecting = true
                        }
                        if (saved != null) CodaMenuItem("移除集合下载", icon = Icons.Default.Delete, destructive = true) {
                            actions.dismiss()
                            removeCollection = true
                        }
                    }
                }
            }
        }
        if (visible.isEmpty()) item(key = "empty", contentType = "empty") {
            MutedText(if (query.isBlank()) "还没有下载歌曲" else "没有匹配的歌曲")
        }
        itemsIndexed(
            visible,
            key = { _, record -> DownloadTaskRecord.taskId(record.scope, record.trackId) },
            contentType = { _, _ -> "downloaded-track" },
        ) { index, record ->
            DownloadedTrackRow(record, model.current?.id == record.trackId, selecting, record.downloadKey in selection,
                onToggleSelect = { selected = if (record.downloadKey in selection) selected - record.downloadKey else selected + record.downloadKey },
                onPlay = { model.playDownloads(visible, index) }, onChangeQuality = { quality = record },
                onPlayNext = { model.queueControls.insert(record.track, PlaybackIntent.Download, next = true, offlineScope = record.scope) },
                deleteLabel = deleteLabel, onDelete = { remove = setOf(record.downloadKey) })
        }
    }
    quality?.let { record -> DownloadQualitySheet(record.track, manager, existingRecord = record, onDismiss = { quality = null }) }

    if (remove != null || removeCollection) {
        val keys = remove
        val all = removeCollection
        val dismiss = { remove = null; removeCollection = false }
        LiquidGlassAlertDialog(
            onDismissRequest = dismiss,
            title = if (all) "移除「$title」的集合下载？" else "移除 ${keys.orEmpty().size} 首下载？",
            message = if (saved != null) "释放此集合的引用。已单独下载或仍被其他集合引用的歌曲会保留。"
                else "所选音频会从本机及引用它的离线集合中移除，线上歌单会保留。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
                LiquidDialogAction("移除下载", LiquidDialogActionRole.Destructive, enabled = !removing) {
                    dismiss()
                    removing = true
                    scope.launch {
                        try {
                            if (saved != null && savedScope != null) manager.removeCollectionEntries(saved, savedScope,
                                keys?.mapTo(mutableSetOf()) { it.second })
                            else manager.removeDeviceDownloads(keys.orEmpty())
                            selected = emptySet()
                            selecting = false
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            toast(if (error is AccountScopeChangedException) "下载账号已切换，请重新选择" else "无法移除下载，请重试")
                        } finally {
                            removing = false
                        }
                    }
                },
            ),
        )
    }
}

@get:Composable
private val DownloadCategory.icon get() = when (this) {
    DownloadCategory.Songs -> PlayerIcons.Note
    DownloadCategory.Playlists -> PlayerIcons.Folder
    DownloadCategory.Albums -> CodaNavigationIcons.Library
    DownloadCategory.Artists -> PlayerIcons.Artist
    DownloadCategory.Platforms -> PlayerIcons.OutputPlatform
}
