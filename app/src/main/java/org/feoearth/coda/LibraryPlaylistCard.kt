// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class PlaylistChange(val title: String) {
    Rename("重命名"), Delete("删除歌单"), Unsubscribe("取消收藏")
}

internal fun LibraryPlaylist.allowedChanges(
    activeAccount: String?, canEdit: Boolean, subscribed: Boolean, supports: (String) -> Boolean,
): List<PlaylistChange> {
    if (activeAccount != account || entry.likedList || entry.playlistHandle == "@liked" ||
        entry.kind != CatalogKind.Playlists || entry.isChart || entry.isRadio) return emptyList()
    return buildList {
        if (entry.owned) {
            if (!entry.editablePlaylist || !canEdit || entry.ownerId?.let { it != account } == true) return@buildList
            if (supports("renamePlaylist")) add(PlaylistChange.Rename)
            if (supports("deletePlaylist")) add(PlaylistChange.Delete)
        } else if (subscribed && supports("subscribePlaylist")) add(PlaylistChange.Unsubscribe)
    }
}

private fun LibraryPlaylist.current(model: CodaModel): Boolean =
    model.musicAccounts.requestContext(entry.provider).accountID == account &&
        model.profilePlaylists(entry.provider).contains(entry)

private fun LibraryPlaylist.changes(model: CodaModel): List<PlaylistChange> {
    if (!current(model) || model.musicAccounts.busy) return emptyList()
    return allowedChanges(model.musicAccounts.requestContext(entry.provider).accountID,
        entry.owned && model.canEditPlaylist(entry),
        !entry.owned && model.canSubscribePlaylist(entry) && model.isPlaylistSubscribed(entry)) {
        PluginHub.supports(entry.provider, "mutations@1", it)
    }
}

@Composable
internal fun LibraryPlaylistCard(
    item: LibraryPlaylist, model: CodaModel, modifier: Modifier, open: (CatalogEntry) -> Unit,
) = key(item.key) {
    val entry = item.entry
    val menu = rememberCodaMenuState()
    var change by remember(entry) { mutableStateOf<PlaylistChange?>(null) }
    val visible = LocalPhoneTabVisible.current
    val title = entry.title.safeDisplayText().orEmpty()
    val show = { if (item.current(model)) open(entry) }
    Box(modifier) {
        Column(Modifier.fillMaxWidth().clip(ContinuousGlassShape(10.dp))
            .combinedClickable(onClick = show, onLongClickLabel = "歌单操作", onLongClick = { menu.open() })) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                Artwork(entry.displayTrack(), Modifier.fillMaxSize(), CatalogCoverRadius, continuous = true)
                Row(Modifier.align(Alignment.TopStart).padding(6.dp).background(Color.Black.copy(alpha = .58f), CircleShape)
                    .padding(horizontal = 7.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(PlatformMarks[entry.provider], entry.provider.label, Modifier.size(14.dp), tint = Color.White)
                    entry.knownTrackCount?.let {
                        Text("$it 首", color = Color.White, fontSize = 11.sp, lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Text(title, Modifier.padding(top = 7.dp), fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium,
                minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        CodaMenu(menu, title, anchorVisible = visible, alignment = Alignment.Start) {
            CodaMenuItem("播放", PlayerIcons.Play) {
                menu.dismiss()
                if (item.current(model)) model.playSidebarPlaylist(entry)
            }
            CodaMenuItem("打开歌单", PlayerIcons.Note) { menu.dismiss(); show() }
            val actions = item.changes(model)
            if (actions.isNotEmpty()) CodaMenuDivider()
            actions.forEach { action ->
                val rename = action == PlaylistChange.Rename
                CodaMenuItem(action.title, if (rename) Icons.Default.Edit else Icons.Default.Delete,
                    destructive = !rename, enabled = !model.cloudLibraryUpdating) {
                    menu.dismiss()
                    change = action
                }
            }
        }
    }
    if (visible) change?.let { action ->
        var name by remember { mutableStateOf(title) }
        val rename = action == PlaylistChange.Rename
        val dismiss = { change = null }
        LiquidGlassAlertDialog(onDismissRequest = dismiss,
            title = if (rename) "重命名歌单" else if (action == PlaylistChange.Delete) "删除歌单？" else "取消收藏歌单？",
            message = if (rename) entry.provider.label else "${entry.provider.label} · $title",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
                LiquidDialogAction(if (rename) "保存" else action.title,
                    if (rename) LiquidDialogActionRole.Primary else LiquidDialogActionRole.Destructive,
                    enabled = (!rename || name.isNotBlank() && name.trim() != title && name.length <= 100) &&
                        !model.cloudLibraryUpdating && action in item.changes(model)) {
                    dismiss()
                    if (!model.cloudLibraryUpdating && action in item.changes(model)) when (action) {
                        PlaylistChange.Rename -> model.renameCloudPlaylist(entry, name.trim())
                        PlaylistChange.Delete -> model.deleteCloudPlaylist(entry) {}
                        PlaylistChange.Unsubscribe -> model.togglePlaylistSubscription(entry)
                    }
                }
            )) {
            if (rename) LiquidDialogTextField(name, { if (it.length <= 100) name = it }, label = "歌单名称")
        }
    }
}

internal fun androidx.compose.foundation.lazy.LazyListScope.libraryPlaylistGrid(
    items: List<LibraryPlaylist>, width: androidx.compose.ui.unit.Dp, inset: androidx.compose.ui.unit.Dp,
    model: CodaModel, open: (CatalogEntry) -> Unit,
) {
    val byEntry = items.associateBy { it.entry.provider to it.entry.playlistHandle }
    catalogGrid(items.map { it.entry }, width, inset, open, card = { entry, modifier ->
        LibraryPlaylistCard(byEntry.getValue(entry.provider to entry.playlistHandle), model, modifier, open)
    })
}
