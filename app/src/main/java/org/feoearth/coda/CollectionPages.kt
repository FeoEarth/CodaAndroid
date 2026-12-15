package org.feoearth.coda

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun CollectionScreen(
    model: CodaModel, entry: CatalogEntry, section: ArtistSection?, modifier: Modifier, bottom: Dp, wide: Boolean,
    origin: String, back: () -> Unit, onColorScheme: (Boolean) -> Unit, current: Boolean, tabVisible: Boolean,
    onAccount: () -> Unit, onDeleted: (CatalogEntry) -> Unit, openRelated: (CatalogEntry) -> Unit,
    openSection: (ArtistSection) -> Unit, showBack: Boolean = true,
    replacePlatform: (CatalogEntry) -> Unit,
    coverFlowTracks: MutableState<List<Track>?>? = null,
) {
    val content = model.collectionContent(entry)
    val card = model.catalogCard(entry)
    val dark = MaterialTheme.colorScheme.isDarkAppearance()
    if (section != null) {
        LaunchedEffect(current, dark) { if (current) onColorScheme(dark) }
        GlassPage(modifier, MaterialTheme.colorScheme.background, tabVisible) {
            ArtistSectionPage(model, entry, section, Modifier.fillMaxSize(), bottom, wide, origin, back, openRelated)
        }
        return
    }
    val artist = entry.kind == CatalogKind.Artists
    val subscriptionKind = entry.kind.takeIf {
        (entry.provider.scriptPlatform()?.has("mutations@1", if (artist) "followArtist" else "subscribeAlbum")
            == true) &&
            (it == CatalogKind.Albums || it == CatalogKind.Artists)
    }
    LaunchedEffect(current, subscriptionKind, entry.provider, model.subscriptionSessionVersion) {
        if (current && subscriptionKind != null) model.loadSubscriptions(subscriptionKind, entry.provider)
    }
    val artwork = content.details.artwork ?: card.artwork
    val appearance = rememberDetailAppearance(if (wide) null else artwork, dark)
    LaunchedEffect(current, appearance.dark) { if (current) onColorScheme(appearance.dark) }
    val editable = model.canEditPlaylist(entry)
    val inset = catalogInset(wide)
    MaterialTheme(colorScheme = if (appearance.dark) CodaNight else CodaDay) {
        val colors = MaterialTheme.colorScheme
        GlassScene(inline = true, enabled = tabVisible) {
            Surface(modifier, color = colors.background, contentColor = colors.onBackground) {
                Box {
                    val background = Modifier.matchParentSize().glassSource(scene = inlineGlassScene)
                    if (wide) Spacer(background.background(colors.background)) else DetailBackdrop(appearance, background)
                    Column(Modifier.fillMaxSize().statusBarsPadding()) {
                        if (showBack) CatalogBackBar(if (wide) "" else origin, back = back)
                        val remove: ((Track) -> Unit)? = if (editable &&
                            entry.provider.scriptPlatform()?.has("mutations@1", "updatePlaylistTracks") != false)
                            ({ model.changeCloudPlaylist(entry, it, add = false) }) else null
                        if (!wide && !artist) {
                            val album = entry.kind == CatalogKind.Albums
                            val details = content.details
                            val albumArtist = details.albumArtist?.takeIf { it.hasArtistDiscography }
                            LaunchedEffect(albumArtist, current) {
                                if (current && albumArtist != null) model.loadArtistAlbums(albumArtist)
                            }
                            SongCollectionPanel(model, content.tracks, collectionCover(card, content, artwork),
                                remember(card, content) { collectionMetadata(card, content) },
                                if (album) "在专辑中搜索" else "在歌单中搜索", bottom,
                                content.loading, content.error != null, { model.loadCollection(entry, refresh = true) },
                                addedTimes = details.addedTimes, avatar = details.avatar ?: card.creatorAvatarUrl, showAvatar = true, ranks = details.ranks, remove = remove,
                                source = if (album) 0 else entry.id, coverFlowTracks = coverFlowTracks,
                                footer = {
                                    if (albumArtist != null) item("other albums") {
                                        OtherAlbums(model, albumArtist, entry, openRelated)
                                    }
                                }) { displayed, order, change ->
                                CollectionActions(model, entry, content, subscriptionKind, editable, current,
                                    onAccount, onDeleted, replacePlatform, displayed, order, change, openRelated)
                            }
                        } else BoxWithConstraints(Modifier.fillMaxSize()) {
                            val width = maxWidth
                            val list = rememberSongList(content.tracks, content.details.addedTimes, content.loading)
                            val tracks = list.tracks
                            LazyColumn(Modifier.imePadding(), state = list.viewport, contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
                                item(key = "collection header") {
                                    if (!artist) SearchField(list.query, list.search,
                                        if (entry.kind == CatalogKind.Albums) "在专辑中搜索" else "在歌单中搜索",
                                        list.finish, Modifier.padding(horizontal = inset).padding(top = 8.dp),
                                        capsule = true, cancellable = true)
                                    CollectionHero(card, content, artwork, width, wide) {
                                        CollectionActions(model, entry, content, subscriptionKind, editable, current,
                                            onAccount, onDeleted, replacePlatform, tracks,
                                            list.order.takeUnless { artist }, list.sort, openRelated, glass = false)
                                    }
                                }
                                if (content.loading || content.error != null || !list.updating && tracks.isEmpty()) item(key = "track status") {
                                    FeedStatus(content.loading, content.error != null,
                                        if (list.query.isBlank()) "暂无歌曲" else "没有找到相关曲目") {
                                        model.loadCollection(entry, refresh = true)
                                    }
                                }
                                if (artist) artistSections(model, entry, content.tracks, wide, openRelated, openSection)
                                else catalogTrackList(tracks, model, width, wide,
                                    remove = remove,
                                    ranks = content.details.ranks, source = entry.id.takeIf { entry.kind == CatalogKind.Playlists } ?: 0)
                                if (artist && (entry.provider.scriptPlatform()?.has("catalog@1", "getSimilarArtists") == true)) item(key = "similar artists") {
                                    SimilarArtistShelf(entry, content.similarArtists, wide, openRelated) {
                                        openSection(ArtistSection.Similar)
                                    }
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
private fun CollectionHero(
    entry: CatalogEntry, content: CollectionState, artwork: String?, width: Dp, wide: Boolean,
    actions: @Composable () -> Unit,
) {
    val artist = entry.kind == CatalogKind.Artists
    val metadata = remember(entry, content) { collectionMetadata(entry, content) }
    CoverDetailHero(collectionCover(entry, content, artwork), metadata, width, wide, circularArtwork = artist,
        showsAvatar = !artist, avatar = content.details.avatar ?: entry.creatorAvatarUrl, actions = actions)
}

private fun collectionCover(entry: CatalogEntry, content: CollectionState, artwork: String?): Track {
    val artist = entry.kind == CatalogKind.Artists
    val details = content.details
    val title = details.title ?: entry.title
    val subtitle = if (entry.kind == CatalogKind.Playlists && !entry.isChart && !entry.isRadio) {
        details.subtitle.withoutPlatformName(entry.provider)
            ?: entry.creatorName.withoutPlatformName(entry.provider)
            ?: entry.subtitle.withoutPlatformName(entry.provider).orEmpty()
    } else details.subtitle ?: entry.subtitle.ifBlank {
        if (artist) "歌手" else if (entry.kind == CatalogKind.Albums) content.tracks.firstOrNull()?.artist.orEmpty() else ""
    }
    return Track("collection:${entry.id}", title, subtitle, artwork = artwork)
}

@Composable
internal fun CoverDetailHero(
    cover: Track, metadata: String, width: Dp, wide: Boolean,
    circularArtwork: Boolean, showsAvatar: Boolean, avatar: String? = null,
    actions: @Composable () -> Unit,
) {
    val shape = if (circularArtwork) CircleShape else RoundedCornerShape(12.dp)
    if (wide) {
        val size = (width * .30f).coerceIn(168.dp, 240.dp)
        Row(Modifier.fillMaxWidth().padding(horizontal = catalogInset(true)).padding(top = 16.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            DetailCoverArtwork(cover, Modifier.size(size), circularArtwork)
            Column(Modifier.weight(1f).heightIn(min = size)) {
                DetailInformation(cover.title, cover.artist, avatar, metadata, showsAvatar, centered = false)
                Spacer(Modifier.weight(1f).heightIn(min = 16.dp))
                actions()
            }
        }
    } else {
        val size = (width * .68f).coerceAtMost(300.dp)
        Column(Modifier.fillMaxWidth().padding(horizontal = catalogInset(false)).padding(vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            DetailCoverArtwork(cover, Modifier.size(size).shadow(18.dp, shape, clip = false), circularArtwork)
            Spacer(Modifier.height(24.dp))
            DetailInformation(cover.title, cover.artist, avatar, metadata, showsAvatar, centered = true)
            Spacer(Modifier.height(16.dp))
            actions()
        }
    }
}

@Composable
private fun DetailCoverArtwork(cover: Track, modifier: Modifier, circular: Boolean) {
    Artwork(cover, modifier, 12.dp, 1536, circular = circular) {
        Icon(PlayerIcons.Note, null, Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onBackground.copy(alpha = .14f))
    }
}

@Composable
private fun DetailInformation(
    title: String, subtitle: String, avatar: String?, metadata: String, showsAvatar: Boolean, centered: Boolean,
) {
    val alignment = if (centered) Alignment.CenterHorizontally else Alignment.Start
    Column(Modifier.fillMaxWidth(), horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.semantics { heading() }, fontSize = 22.sp, lineHeight = 27.sp,
            fontWeight = FontWeight.Bold, textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (subtitle.isNotBlank()) Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showsAvatar) Artwork(Track("", subtitle, "", artwork = avatar), Modifier.size(24.dp), pixels = 80, circular = true)
            Text(subtitle, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (metadata.isNotBlank()) Text(metadata, Modifier.semantics {
            liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
        }, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (centered) 2 else 1,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start, overflow = TextOverflow.Ellipsis)
    }
}

internal fun collectionMetadata(entry: CatalogEntry, state: CollectionState): String {
    val details = state.details
    val artist = entry.kind == CatalogKind.Artists
    val size = details.confirmedTrackCount ?: entry.knownTrackCount ?: state.tracks.size.takeIf { artist && it > 0 }
    val album = entry.kind == CatalogKind.Albums
    val duration = if (album && details.tracksComplete) state.tracks.sumOf(Track::duration) else 0L
    return listOfNotNull(
        size?.let { if (artist && details.trackCount == null) "$it 首热门歌曲" else "$it 首歌曲" },
        details.albumCount?.let { "$it 张专辑" },
        duration.takeIf { it >= 60_000 }?.let { "${it / 60_000} 分钟" },
        if (album) dateOf(details.releaseTime.takeIf { it > 0 } ?: entry.releaseTime)?.toString() else null,
        (details.playCount.takeIf { it > 0 } ?: entry.playCount).takeIf { it > 0 && entry.kind == CatalogKind.Playlists }
            ?.let { "${playCountText(it)} 次播放" },
    ).joinToString(" · ")
}

@Composable
private fun CollectionActions(
    model: CodaModel, entry: CatalogEntry, content: CollectionState, subscriptionKind: CatalogKind?, editable: Boolean,
    current: Boolean, onAccount: () -> Unit, onDeleted: (CatalogEntry) -> Unit,
    replacePlatform: (CatalogEntry) -> Unit, displayed: List<Track>,
    order: SongOrder? = null, changeOrder: (SongOrder) -> Unit = {}, openRelated: ((CatalogEntry) -> Unit)? = null, glass: Boolean = true,
) {
    val tracks = content.tracks
    val description = content.details.description?.takeIf(String::isNotBlank)
    val descriptionTitle = when (entry.kind) {
        CatalogKind.Albums -> "专辑简介"
        CatalogKind.Artists -> "歌手简介"
        else -> "歌单简介"
    }
    var introduction by rememberSaveable { mutableStateOf(false) }
    if (introduction && description != null && LocalPhoneTabVisible.current) {
        LiquidGlassAlertDialog({ introduction = false }, descriptionTitle, scrollContent = true,
            actions = listOf(LiquidDialogAction("完成") { introduction = false })) {
            Text(description, fontSize = 16.sp, lineHeight = 24.sp)
        }
    }
    val tabVisible = LocalPhoneTabVisible.current
    val collectionActive = current && tabVisible
    val providers = if (entry.kind == CatalogKind.Playlists) emptyList()
        else detailPlatforms(entry, model.musicAccounts.searchProviders)
    val canSwitch = providers.size > 1
    val subscriptions = subscriptionKind?.let { model.subscriptionContent(it, entry.provider) }
    val playlist = model.canSubscribePlaylist(entry)
    val saved = if (playlist) model.isPlaylistSubscribed(entry)
        else subscriptionKind != null && model.scriptLibrary.subscribed(entry)
    val pending = model.scriptLibrary.pendingSubscription(entry)
    val saveLabel = when (entry.kind) {
        CatalogKind.Albums -> "收藏专辑"
        CatalogKind.Artists -> "关注歌手"
        else -> "收藏歌单"
    }
    val downloadable = tracks.any(model::canDownload)
    val collectionId = remember(entry.provider, entry.kind, entry.remoteKey, entry.id) {
        "${entry.provider.name.lowercase()}:${entry.kind.name.lowercase()}:${entry.remoteKey ?: entry.id}"
    }
    val downloadManager = model.downloadManager
    val collectionDownloadedFlow = remember(downloadManager, collectionId) {
        combine(downloadManager.downloaded, downloadManager.tasks) { records, tasks ->
            records.any { collectionId in it.collections } || tasks.any { collectionId in it.retainedBy }
        }.distinctUntilChanged()
    }
    val collectionDownloaded by collectionDownloadedFlow.collectAsStateWhile(collectionActive, false)
    val menu = rememberCodaMenuState()
    var batchDownload by remember { mutableStateOf(false) }
    var confirmRemoveCollection by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    if (tabVisible && batchDownload) {
        BatchDownloadSheet(
            title = entry.title,
            tracks = tracks,
            manager = model.downloadManager,
            collectionId = collectionId,
            collectionKind = entry.kind,
            onDismiss = { batchDownload = false },
        )
    }
    if (tabVisible && confirmRemoveCollection) {
        LiquidGlassAlertDialog(
            onDismissRequest = { confirmRemoveCollection = false },
            title = "移除本集合离线下载？",
            message = "仅会删除只属于「${entry.title}」的离线歌曲；已单独下载或其他已下载集合共享的歌曲将保留。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { confirmRemoveCollection = false },
                LiquidDialogAction("移除下载", LiquidDialogActionRole.Destructive) {
                    confirmRemoveCollection = false
                    model.downloadManager.removeCollectionDownloads(collectionId)
                },
            ),
        )
    }
    if (tabVisible && confirmDelete) DeleteCloudPlaylistDialog(model, entry, onDeleted) { confirmDelete = false }
    if (tabVisible && rename) {
        var title by rememberSaveable(entry.id) { mutableStateOf(entry.title) }
        LiquidGlassAlertDialog(
            onDismissRequest = { rename = false },
            title = "重命名歌单",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { rename = false },
                LiquidDialogAction("保存", LiquidDialogActionRole.Primary, enabled = title.isNotBlank()) {
                    rename = false
                    model.renameCloudPlaylist(entry, title)
                },
            ),
        ) {
            LiquidDialogTextField(
                value = title,
                onValueChange = { if (it.length <= 20) title = it },
                placeholder = "输入歌单名称",
                supportingText = "${title.length}/20",
            )
        }
    }

    DetailActionRow {
        DetailIconButton(
            Icons.Default.Check,
            if (saved) "取消$saveLabel" else saveLabel, glass = glass,
            checked = saved, pending = pending,
            enabled = (subscriptionKind != null || playlist) && !model.cloudLibraryUpdating && subscriptions?.loading != true,
            available = subscriptionKind != null || playlist,
        ) {
            when {
                model.profileNickname(entry.provider) == null -> onAccount()
                subscriptionKind != null && subscriptions?.error != null ->
                    model.loadSubscriptions(subscriptionKind, entry.provider, refresh = true)
                subscriptionKind != null -> model.toggleSubscription(entry)
                else -> model.togglePlaylistSubscription(entry)
            }
        }
        DetailPrimaryButton("播放", PlayerIcons.Play, Modifier.weight(1f), enabled = displayed.isNotEmpty()) {
            model.play(displayed, 0, source = entry.id.takeIf { entry.kind == CatalogKind.Playlists } ?: 0)
        }
        Box {
            val heartbeat = (entry.provider.scriptPlatform()?.has("recommendations@1", "getIntelligenceList") == true) && entry.likedList && tracks.isNotEmpty()
            val hasMenu = description != null || order != null || downloadable || collectionDownloaded || editable || heartbeat || canSwitch
            DetailIconButton(PlayerIcons.More, "更多操作", enabled = hasMenu, glass = glass) { menu.open() }
            SongMoreMenu(menu, order, tracks.isNotEmpty() && content.details.addedTimes.size == tracks.size,
                changeOrder, platforms = if (!canSwitch) null else ({
                    CollectionPlatformOptions(providers, model.catalogSearch, entry, content.details) {
                        menu.dismiss()
                        replacePlatform(it)
                    }
                })) {
                if (description != null) CodaMenuItem(descriptionTitle) { menu.dismiss(); introduction = true }
                val artist = content.details.albumArtist
                if (openRelated != null && artist != null) CodaMenuItem("查看歌手", icon = PlayerIcons.Artist) {
                    menu.dismiss()
                    openRelated(artist)
                }
                if (heartbeat) CodaMenuItem("心动模式", icon = Icons.Default.Favorite) {
                    menu.dismiss()
                    model.playHeartbeat(entry, tracks.first())
                }
                if (downloadable) CodaMenuItem("下载全部", icon = PlayerIcons.Downloads) {
                    menu.dismiss()
                    batchDownload = true
                }
                if (collectionDownloaded) CodaMenuItem("移除本集合下载", destructive = true) {
                    menu.dismiss()
                    confirmRemoveCollection = true
                }
                if (editable) {
                    if (downloadable || collectionDownloaded) CodaMenuDivider()
                    if (entry.provider.scriptPlatform()?.has("mutations@1", "renamePlaylist") == true) CodaMenuItem("重命名歌单", enabled = !model.cloudLibraryUpdating) {
                        menu.dismiss()
                        rename = true
                    }
                    if (entry.provider.scriptPlatform()?.has("mutations@1", "deletePlaylist") == true) CodaMenuItem("删除歌单", destructive = true, enabled = !model.cloudLibraryUpdating) {
                        menu.dismiss()
                        confirmDelete = true
                    }
                }
            }
        }
    }
}

@Composable
internal fun DeleteCloudPlaylistDialog(model: CodaModel, entry: CatalogEntry, onDeleted: (CatalogEntry) -> Unit, dismiss: () -> Unit) {
    LiquidGlassAlertDialog(
        onDismissRequest = dismiss,
        title = "删除网易云歌单？",
        message = entry.title,
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = dismiss),
            LiquidDialogAction(
                label = "删除",
                role = LiquidDialogActionRole.Destructive,
                enabled = !model.cloudLibraryUpdating && model.canEditPlaylist(entry),
            ) {
                dismiss()
                model.deleteCloudPlaylist(entry, onDeleted)
            },
        ),
    )
}

@Composable
internal fun DetailActionRow(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.widthIn(max = 328.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Bottom, content = content)
}

@Composable
internal fun DetailPrimaryButton(
    title: String, icon: ImageVector, modifier: Modifier, enabled: Boolean = true, action: () -> Unit,
) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val foreground = if (dark) Color.Black else Color.White
    val background = if (dark) Color.White else Color.Black
    Row(
        modifier.heightIn(min = 56.dp).clip(CircleShape)
            .background(background.copy(alpha = if (enabled) 1f else .35f))
            .clickable(enabled = enabled, role = Role.Button, onClick = action)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = foreground)
        Text(title, color = foreground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun DetailIconButton(
    icon: ImageVector, label: String, enabled: Boolean = true, glass: Boolean = false,
    checked: Boolean? = null, pending: Boolean = false, available: Boolean = enabled, action: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(if (pressed && !reduced) .94f else 1f,
        if (reduced) snap() else CodaMotion.press, label = "Detail press")
    val target = Modifier.size(56.dp).clip(CircleShape).semantics {
        contentDescription = label
        if (pending) stateDescription = "正在更新"
    }.clickable(interactionSource = interaction, indication = ripple(), enabled = enabled && !pending, role = Role.Button) {
        if (checked != null) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        action()
    }
    val glyph: @Composable BoxScope.() -> Unit = {
        val tint = colors.onBackground.copy(alpha = if (!available) .42f else if (pending) .65f else 1f)
        val size = Modifier.align(Alignment.Center).size(24.dp).graphicsLayer { scaleX = scale; scaleY = scale }
        if (checked == null) Icon(icon, null, size, tint = tint)
        else FavoriteGlyph(checked, tint, size, selectedIcon = icon)
        if (pending) {
            var showProgress by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                kotlinx.coroutines.delay(180)
                showProgress = true
            }
            if (showProgress) CircularProgressIndicator(Modifier.align(Alignment.Center).size(34.dp),
                color = tint, strokeWidth = 1.5.dp)
        }
    }
    if (glass) CompatibleGlassSurface(target, scene = inlineGlassScene, interactive = available, content = glyph)
    else Box(target, content = glyph)
}

private fun LazyListScope.artistSections(
    model: CodaModel, artist: CatalogEntry, tracks: List<Track>, wide: Boolean,
    open: (CatalogEntry) -> Unit, openSection: (ArtistSection) -> Unit,
) {
    val inset = catalogInset(wide)
    if (tracks.isNotEmpty()) {
        item(key = "hot songs title") { CatalogSectionHeader(ArtistSection.Songs.title, Modifier.padding(start = inset)) {
            openSection(ArtistSection.Songs)
        } }
        item(key = "hot songs") { CatalogTrackShelf(tracks, model, wide) }
    }
    if (!artist.hasArtistDiscography) return
    val state = model.artistAlbumContent(artist)
    listOf(ArtistSection.Albums, ArtistSection.Singles).forEach { section ->
        val albums = state.entries.filter { it.isEPOrSingle == (section == ArtistSection.Singles) }
        if (albums.isNotEmpty()) item(key = section.name) {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CatalogSectionHeader(section.title, Modifier.padding(start = inset)) { openSection(section) }
                LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    items(albums, key = { it.remoteKey ?: it.id.toString() }) { album ->
                        CatalogCoverCard(album, Modifier.width(CatalogCoverSize), open, dateOf(album.releaseTime)?.year?.toString())
                    }
                    if (state.next != null || state.loading || state.error) item(key = "more") {
                        Box(Modifier.width(116.dp).height(CatalogCoverSize), contentAlignment = Alignment.Center) {
                            when {
                                state.loading || state.error -> FeedStatus(state.loading, state.error, "") {
                                    model.loadArtistAlbums(artist, more = true)
                                }
                                else -> if (LocalPhoneTabVisible.current) LaunchedEffect(state.next) {
                                    model.loadArtistAlbums(artist, more = true)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (state.entries.isEmpty() && (state.loading || state.error)) item(key = "album status") {
        FeedStatus(state.loading, state.error, "") { model.loadArtistAlbums(artist, more = true) }
    }
}

@Composable
private fun OtherAlbums(model: CodaModel, artist: CatalogEntry, current: CatalogEntry, open: (CatalogEntry) -> Unit) {
    val state = model.artistAlbumContent(artist)
    val albums = remember(state.entries, current) {
        state.entries.filterNot {
            it.matches(current) || current.remoteKey != null && it.remoteKey == current.remoteKey ||
                current.id > 0 && it.id == current.id && it.provider == current.provider
        }
    }
    val visible = LocalPhoneTabVisible.current
    if (albums.isEmpty() && !state.loading && !state.error && state.next == null) return
    val inset = catalogInset(false)
    Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CatalogSectionHeader("该歌手的其他专辑", Modifier.padding(horizontal = inset))
        LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            items(albums, key = CatalogEntry::searchKey) { album ->
                CatalogCoverCard(album, Modifier.width(CatalogCoverSize), open, dateOf(album.releaseTime)?.year?.toString())
            }
            if (state.canLoadMore || state.loading) item("more") {
                Box(Modifier.width(140.dp).height(CatalogCoverSize), contentAlignment = Alignment.Center) {
                    if (state.loading || state.error) FeedStatus(state.loading, state.error, "") {
                        model.loadArtistAlbums(artist, more = true)
                    } else if (visible) LaunchedEffect(state.next) { model.loadArtistAlbums(artist, more = true) }
                }
            }
        }
    }
}

@Composable
private fun ArtistSectionPage(
    model: CodaModel, entry: CatalogEntry, section: ArtistSection, modifier: Modifier, bottom: Dp, wide: Boolean,
    origin: String, back: () -> Unit, open: (CatalogEntry) -> Unit,
) {
    val albumState = model.artistAlbumContent(entry)
    val songs = model.collectionContent(entry)
    val paging = section == ArtistSection.Songs && PluginHub.supports(entry.provider, "catalog@1", "getArtistTracks")
    val generation = model.musicAccounts.generation(entry.provider)
    var page by remember(entry, generation) { mutableStateOf(CatalogResults(nextOffset = 0)) }
    var request by remember(entry, generation) { mutableIntStateOf(0) }
    var loading by remember(entry, generation) { mutableStateOf(false) }
    var error by remember(entry, generation) { mutableStateOf(false) }
    LaunchedEffect(entry, generation, request, paging) {
        if (!paging) return@LaunchedEffect
        val offset = page.nextOffset ?: return@LaunchedEffect
        loading = true
        error = false
        try {
            runRequest {
                kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { ScriptPlatformAdapter(entry.provider).artistTracks(entry, offset) }
            }.onSuccess { page = page.append(it) }.onFailure { error = true }
        } finally { loading = false }
    }
    Column(modifier.statusBarsPadding()) {
        CatalogBackBar(if (wide) "" else origin, section.title, back)
        if (section == ArtistSection.Similar) {
            SimilarArtistsPage(entry, songs.similarArtists, bottom, wide, open)
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth
            LazyColumn(contentPadding = PaddingValues(top = 16.dp, bottom = bottom + 16.dp)) {
                if (section == ArtistSection.Songs) {
                    catalogTrackList(page.tracks.ifEmpty { songs.tracks }, model, width, wide)
                    if (paging && page.nextOffset != null) item {
                        if (loading || error) FeedStatus(loading, error, "") { request++ }
                        else TextButton(onClick = { request++ }, modifier = Modifier.fillMaxWidth()) { Text("加载更多") }
                    } else if (songs.loading || songs.error != null || songs.tracks.isEmpty() && page.tracks.isEmpty()) item {
                        FeedStatus(songs.loading, songs.error != null, "暂无歌曲") { model.loadCollection(entry, refresh = true) }
                    }
                } else {
                    val albums = albumState.entries.filter { it.isEPOrSingle == (section == ArtistSection.Singles) }
                    catalogGrid(albums, width, catalogInset(wide), open) { dateOf(it.releaseTime)?.year?.toString() }
                    item(key = "more") {
                        when {
                            albumState.loading || albumState.error -> FeedStatus(albumState.loading, albumState.error, "") {
                                model.loadArtistAlbums(entry, more = true)
                            }
                            albumState.next != null -> TextButton(onClick = { model.loadArtistAlbums(entry, more = true) },
                                modifier = Modifier.fillMaxWidth()) {
                                Text("加载更多")
                            }
                            albums.isEmpty() -> FeedStatus(false, false, "暂无内容") {}
                        }
                    }
                }
            }
        }
    }
}

internal data class DetailAppearance(val dark: Boolean, val background: Color, val artwork: ImageBitmap? = null)
private val detailAppearanceCache = FastLruCache<String, DetailAppearance>(64)

@Composable
internal fun rememberDetailAppearance(url: String?, systemDark: Boolean): DetailAppearance {
    val context = LocalContext.current
    val neutral = if (systemDark) .16f else .88f
    val fallback = remember(systemDark) { DetailAppearance(systemDark, Color(neutral, neutral, neutral)) }
    val cached = remember(url) { url?.let(detailAppearanceCache::get) }
    val state = produceState(cached ?: fallback, url, systemDark) {
        if (url == null) {
            value = fallback
            return@produceState
        }
        detailAppearanceCache[url]?.let {
            value = it
            return@produceState
        }
        value = fallback
        try {
            val request = ImageRequest.Builder(context).data(coverUrl(url, 128))
                .size(32, 32).precision(Precision.EXACT).allowHardware(false).build()
            val bitmap = context.imageLoader.execute(request).image?.toBitmap() ?: return@produceState
            val sample = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
            val pixels = IntArray(64)
            sample.getPixels(pixels, 0, 8, 0, 0, 8, 8)
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (px in pixels) {
                rSum += (px shr 16) and 255
                gSum += (px shr 8) and 255
                bSum += px and 255
            }
            val scale = 1f / (64f * 255f)
            val red = rSum * scale
            val green = gSum * scale
            val blue = bSum * scale
            val dark = red * .2126f + green * .7152f + blue * .0722f < .52f
            val weight = if (dark) .38f else .30f
            val base = if (dark) .055f * .62f else .94f * .70f
            val resolved = DetailAppearance(dark, Color(red * weight + base, green * weight + base, blue * weight + base),
                sample.asImageBitmap())
            detailAppearanceCache[url] = resolved
            value = resolved
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A failed cover still uses the system-colored detail surface.
        }
    }
    return state.value
}

@Composable
internal fun DetailBackdrop(appearance: DetailAppearance, modifier: Modifier) {
    Crossfade(appearance, modifier, animationSpec = CodaMotion.fade(), label = "Detail artwork") { palette ->
        Box(Modifier.fillMaxSize().background(palette.background)) {
            palette.artwork?.let {
                Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    alpha = .22f, filterQuality = FilterQuality.High)
            }
            val overlay = if (palette.dark) Color.Black else Color.White
            val opacities = if (palette.dark) listOf(.08f, .24f, .40f) else listOf(.06f, .16f, .30f)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(opacities.map { overlay.copy(alpha = it) })))
        }
    }
}
