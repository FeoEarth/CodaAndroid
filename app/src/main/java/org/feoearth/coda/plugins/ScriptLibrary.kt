// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

internal fun ScriptPlatformAdapter.library(kind: CatalogKind): List<CatalogEntry> {
    val member = when (kind) {
        CatalogKind.Albums -> "getUserAlbums"
        CatalogKind.Artists -> "getFollowedArtists"
        CatalogKind.Playlists -> "getUserPlaylists"
        else -> unsupportedPlatform()
    }
    val account = PluginHub.accountId(provider)
    val entries = if (has("library@1", member))
        call("library@1", member).libraryRows().scriptEntries(provider, kind).map { entry ->
            if (kind == CatalogKind.Playlists) entry.forLibraryAccount(account) else entry
        }
    else if (kind == CatalogKind.Playlists && !has("library@1", "getLikedSongs")) unsupportedPlatform()
    else emptyList()
    // A platform may expose likes separately and have no playlist handle for them.
    if (kind == CatalogKind.Playlists && entries.none { it.likedList } && has("library@1", "getLikedSongs")) {
        val likes = CatalogEntry(Long.MIN_VALUE, "我喜欢的音乐", "", null,
            kind, provider, remoteKey = "@liked", likedList = true)
        return listOf(likes) + entries
    }
    return entries
}

internal fun ScriptPlatformAdapter.rankPeriods(): List<Pair<String, Int>> =
    metadata("coda.stats@1")?.optJSONArray("periods").objects().mapNotNull { item ->
        val value = item.opt("value") as? Number ?: return@mapNotNull null
        item.text("title")?.let { it to value.toInt() }
    }.distinctBy { it.second }

internal fun ScriptPlatformAdapter.listening(period: ListeningPeriod, rank: Int? = null): List<ListeningEntry> {
    val rows = if (period == ListeningPeriod.Recent) {
        val limit = metadata("library@1")?.optInt("recentPlaysLimit", 100) ?: 100
        call("library@1", "getRecentSongs", limit.coerceIn(1, 1000))
    } else if (has("coda.stats@1", "getListeningRank")) {
        val periods = rankPeriods()
        val week = period == ListeningPeriod.Week
        val selected = if (week) periods.find { "周" in it.first } ?: periods.firstOrNull()
            else periods.lastOrNull()
        call("coda.stats@1", "getListeningRank", rank ?: selected?.second ?: if (week) 2 else 4)
    } else call("coda.stats@1", "getPlayRanking", null, period == ListeningPeriod.Week)
    return rows.scriptItems().mapNotNull { row ->
        val song = row.optJSONObject("song")?.takeIf { it.string("id") != null } ?: return@mapNotNull null
        ListeningEntry(song.scriptTrack(provider), row.commentCount("playCount"), playedAtMillis(row.optDouble("playedAt")))
    }
}

internal fun ScriptPlatformAdapter.statistics(user: String): ListeningStatistics? {
    val info = optional("coda.stats@1", "getProfileStatistics", user) as? JSONObject ?: return null
    return ListeningStatistics(info.commentCount("level"), info.commentCount("listenSongs"), info.commentCount("follows"),
        info.commentCount("followeds"), info.commentCount("playlistCount"))
}

/** Retain a small pool of real song handles alongside the existing membership
 * index. Plugins can require their opaque data for getSimilarSongs. */
internal data class LikedLibrary(val ids: Set<String> = emptySet(), val candidates: List<Track> = emptyList()) {
    fun seeds(previous: Set<String>): List<Track> = candidates.shuffled().sortedBy { it.id in previous }.take(3)

    companion object {
        fun from(tracks: List<Track>) = sample(tracks.size, { tracks[it].id }, tracks::get)

        // Keep indices while sampling so a large library only decodes twelve full tracks.
        fun sample(size: Int, id: (Int) -> String, song: (Int) -> Track): LikedLibrary {
            val ids = HashSet<String>()
            val pool = ArrayList<Int>(12)
            for (row in 0 until size) if (ids.add(id(row))) {
                if (pool.size < 12) pool.add(row)
                else {
                    val index = kotlin.random.Random.nextInt(ids.size)
                    if (index < pool.size) pool[index] = row
                }
            }
            return LikedLibrary(ids, pool.map(song))
        }
    }
}

internal class ScriptLibrary(
    private val scope: CoroutineScope,
    private val accounts: MusicAccounts,
    private val collections: AggregateCollectionsStore,
    private val publish: (MusicProvider, ProviderAccountState) -> Unit,
    private val reload: (CatalogEntry) -> Unit,
    private val notify: (String?) -> Unit,
    private val metadata: CollectionMetadata? = null,
) {
    // The first composition of a star can precede the initial account bind. This
    // lookup must be observable even when there is no membership cache key yet.
    private val sessions = mutableStateMapOf<MusicProvider, LibrarySession>()
    private fun session(provider: MusicProvider): LibrarySession? {
        val account = accounts.requestContext(provider).accountID ?: return null
        if (PluginHub.accountId(provider) != account) return null
        return LibrarySession(provider, account, accounts.generation(provider), PluginHub.revision(provider))
    }

    private fun current(stamp: LibrarySession) = sessions[stamp.provider] === stamp && stamp == session(stamp.provider)

    private fun bind(provider: MusicProvider): LibrarySession? {
        val next = session(provider) ?: return null
        val previous = sessions[provider]
        if (previous == next) return previous
        if (previous != null) invalidate(provider)
        sessions[provider] = next
        return next
    }

    private val nextRead = mutableMapOf<Pair<MusicProvider, CatalogKind>, Long>()
    private val jobs = mutableMapOf<Pair<MusicProvider, CatalogKind>, Job>()
    private val membership = PlaylistMembership(scope, ::current)
    private val saved = mutableStateMapOf<Pair<MusicProvider, CatalogKind>, DiscoveryState>()
    private val writer = LibraryWriter(scope, ::current)
    val busy get() = writer.busy

    fun detailsChanged(entry: CatalogEntry) {
        val provider = entry.provider
        val cache = metadata ?: return
        val stamp = sessions[provider]?.takeIf(::current) ?: return
        val key = provider to entry.kind
        val state = saved[key] ?: return
        val entries = state.entries.map { if (it.matches(entry)) cache.resolve(it) else it }
        if (entries == state.entries) return
        saved[key] = state.copy(entries = entries)
        if (entry.kind == CatalogKind.Playlists) {
            val account = accounts.enabledAccounts.firstOrNull { it.provider == stamp.provider } ?: return
            publish(provider, ProviderAccountState(nickname = account.nickname, avatar = account.avatar, playlists = entries))
        }
    }

    fun invalidate(provider: MusicProvider) {
        metadata?.invalidate(provider)
        sessions.remove(provider)
        nextRead.keys.removeAll { it.first == provider }
        jobs.keys.filter { it.first == provider }.forEach { jobs.remove(it)?.cancel() }
        saved.keys.filter { it.first == provider }.forEach(saved::remove)
        membership.invalidate(provider)
        writer.invalidate(provider)
    }

    private fun target(track: Track): LibrarySession? {
        val provider = track.playbackProvider ?: return null
        if (!track.canSaveToPlatform()) return null
        return sessions[provider]?.takeIf { current(it) && (!track.privateCloud || track.cloudAccount == it.account) }
    }

    fun liked(track: Track): Boolean? = target(track)?.let { membership.read(it, null, track.favoriteHandle) }

    fun contains(entry: CatalogEntry, track: Track): Boolean? {
        val stamp = target(track) ?: return null
        if (stamp.provider != entry.provider || !canEdit(entry)) return null
        return membership.read(stamp, entry.playlistHandle, track.favoriteHandle)
    }

    private suspend fun load(stamp: LibrarySession, entry: CatalogEntry?, force: Boolean = false) {
        val provider = stamp.provider
        val adapter = provider.scriptPlatform() ?: return
        if (!current(stamp) || adapter.revision != stamp.revision) return
        val direct = entry == null && adapter.has("library@1", "getLikedSongs")
        val list = entry ?: if (direct) null else content(provider).entries.find { it.likedList } ?: return
        val capability = if (direct) "library@1" else "catalog@1"
        val member = if (direct) "getLikedSongs" else "getPlaylistDetail"
        if (!adapter.has(capability, member)) return
        membership.load(stamp, entry?.playlistHandle, force) {
            pluginAction(provider.pluginManifest(), PluginStage.Library, "$capability.$member") {
                runInterruptible(Dispatchers.IO) {
                    val response = if (list == null) adapter.call(capability, member)
                        else adapter.call(capability, member, list.scriptItem())
                    membershipSnapshot(provider, response, list)
                }
            }
        }
    }

    suspend fun loadLiked(track: Track, force: Boolean = false): Boolean? {
        val stamp = bind(track.playbackProvider ?: return null) ?: return null
        if (target(track) != stamp) return null
        if (!PluginHub.supports(stamp.provider, "library@1", "getLikedSongs") &&
            content(stamp.provider).entries.none { it.likedList }) refresh(stamp.provider, force = false)?.join()
        if (!current(stamp)) return null
        load(stamp, null, force)
        return liked(track).takeIf { current(stamp) }
    }

    suspend fun likedLibrary(provider: MusicProvider): LikedLibrary? {
        val stamp = bind(provider) ?: return null
        refresh(provider, force = false)?.join()
        if (!current(stamp)) return null
        return membership.likedLibrary(stamp)
    }

    suspend fun loadMembership(entry: CatalogEntry, track: Track, force: Boolean = false): Boolean? {
        val stamp = target(track) ?: return null
        if (entry.provider != stamp.provider || !canEdit(entry)) return null
        load(stamp, entry, force)
        return contains(entry, track).takeIf { current(stamp) }
    }

    fun content(provider: MusicProvider, kind: CatalogKind = CatalogKind.Playlists): DiscoveryState {
        val current = session(provider) ?: return DiscoveryState()
        return saved[provider to kind]?.takeIf { sessions[provider] == current }
            ?: DiscoveryState(loading = kind == CatalogKind.Playlists)
    }

    fun refresh(provider: MusicProvider, kind: CatalogKind = CatalogKind.Playlists, force: Boolean = true,
        refreshLikes: Boolean = true, confirmed: Pair<CatalogEntry, Boolean>? = null): Job? {
        val account = accounts.enabledAccounts.firstOrNull { it.provider == provider } ?: return null
        val adapter = provider.scriptPlatform() ?: return null
        val stamp = bind(provider) ?: return null
        if (adapter.revision != stamp.revision) return null
        val key = provider to kind
        if (!force) {
            jobs[key]?.takeIf { it.isActive }?.let { return it }
            if (android.os.SystemClock.elapsedRealtime() < (nextRead[key] ?: 0L)) return null
        }
        nextRead.remove(key)
        jobs.remove(key)?.cancel()
        val profile = ProviderAccountState(nickname = account.nickname, avatar = account.avatar)
        val previous = content(provider, kind)
        saved[key] = previous.copy(loading = true, error = null)
        return scope.launch(start = CoroutineStart.LAZY) {
            fun valid() = current(stamp) && jobs[key] === coroutineContext[Job]
            try {
                val startedAt = metadata?.revision
                val raw = pluginAction(provider.pluginManifest(), PluginStage.Library) {
                    runInterruptible(Dispatchers.IO) { adapter.library(kind) }
                }
                if (!valid()) return@launch
                val refreshed = metadata?.refreshed(raw, startedAt) ?: raw
                // The first list after a successful write may come from a lagging replica.
                val entries = if (confirmed == null) refreshed else
                    refreshed.withSubscription(confirmed.first, confirmed.second, followsByName(confirmed.first))
                nextRead[key] = android.os.SystemClock.elapsedRealtime() + 300_000L
                saved[key] = DiscoveryState(entries = entries)
                if (kind != CatalogKind.Playlists) {
                    collections.replaceKind(provider, kind, entries)
                    return@launch
                }
                val previousLikes = previous.entries.firstOrNull { it.likedList }?.playlistHandle
                val newLikes = entries.firstOrNull { it.likedList }?.playlistHandle
                val replaced = !adapter.has("library@1", "getLikedSongs") && previousLikes != newLikes
                // The fallback is keyed as likes, not by handle. Retire old
                // detail reads even when a playlist edit skips the usual refresh.
                if (replaced) membership.invalidateLikes(stamp)
                publish(provider, profile.copy(playlists = entries))
                if (refreshLikes || replaced) load(stamp, null, force)
            } catch (cancelled: CancellationException) {
                if (valid() && saved[key]?.loading == true) {
                    saved[key] = (saved[key] ?: previous).copy(loading = false, error = "曲库加载失败")
                }
                throw cancelled
            } catch (_: Exception) {
                if (!valid() || saved[key]?.loading != true) return@launch
                val message = if (kind == CatalogKind.Playlists) "歌单加载失败" else "曲库加载失败"
                nextRead[key] = android.os.SystemClock.elapsedRealtime() + 30_000L
                saved[key] = (saved[key] ?: previous).copy(loading = false, error = message)
                // getLikedSongs is independent of getUserPlaylists. A failed list
                // request must not prevent the account's stars from loading.
                if (kind == CatalogKind.Playlists && refreshLikes && adapter.has("library@1", "getLikedSongs"))
                    load(stamp, null, force)
            } finally {
                if (jobs[key] === coroutineContext[Job]) jobs.remove(key)
            }
        }.also { jobs[key] = it; it.start() }
    }

    fun canReadPlaylist(provider: MusicProvider) = PluginHub.supports(provider, "catalog@1", "getPlaylistDetail")

    fun canReadLikes(provider: MusicProvider) = PluginHub.supports(provider, "library@1", "getLikedSongs") ||
        canReadPlaylist(provider) && content(provider).entries.any { it.likedList }

    fun canLike(provider: MusicProvider) = PluginHub.supports(provider, "mutations@1", "likeSong")

    fun canEdit(provider: MusicProvider) = PluginHub.supports(provider, "mutations@1", "updatePlaylistTracks")

    fun canEdit(entry: CatalogEntry) = entry.editablePlaylist && canEdit(entry.provider) &&
        content(entry.provider).entries.any { it === entry }

    fun canCreate(provider: MusicProvider) = canEdit(provider) &&
        PluginHub.supports(provider, "mutations@1", "createPlaylist")

    suspend fun setLiked(track: Track, liked: Boolean): FavoriteResult = writer.execute(target(track)) { stamp ->
        val previous = this.liked(track) ?: return@execute FavoriteResult(false, "请先确认喜欢状态")
        if (previous == liked) return@execute FavoriteResult(false, "喜欢状态已更新")
        writer.invoke(stamp, "likeSong") {
            checkLibraryMutation(it.call("mutations@1", "likeSong", track.scriptSong(), liked))
        }
        membership.changed(stamp, null, track.favoriteHandle, liked, likedTrack = track)
        content(stamp.provider).entries.filter { it.likedList }.forEach { metadata?.forget(it); reload(it) }
        refresh(stamp.provider, refreshLikes = false)
        FavoriteResult(true, if (liked) "已加入我喜欢的音乐" else "已从我喜欢的音乐移除")
    }

    suspend fun setMembership(entry: CatalogEntry, track: Track, add: Boolean): FavoriteResult =
        changeMembership(entry, track, add, explicit = false)

    private suspend fun changeMembership(entry: CatalogEntry, track: Track, add: Boolean, explicit: Boolean): FavoriteResult =
        writer.execute(target(track)) { stamp ->
            if (entry.provider != stamp.provider || !canEdit(entry))
                return@execute FavoriteResult(false, "该歌单已变更或不可编辑，请刷新")
            val previous = contains(entry, track)
            if (previous == null && !explicit) return@execute FavoriteResult(false, "请先确认歌单收藏状态")
            if (previous == add)
                return@execute FavoriteResult(false, if (add) "歌单已包含此歌曲" else "歌曲已不在歌单中")
            writer.invoke(stamp, "updatePlaylistTracks") { it.changeTracks(entry, track, add) }
            membership.changed(stamp, entry.playlistHandle, track.favoriteHandle, add)
            metadata?.forget(entry)
            reload(entry)
            refresh(stamp.provider, refreshLikes = false)
            FavoriteResult(true, if (add) "已添加到歌单" else "已从歌单移除", entry)
        }

    suspend fun createAndAdd(track: Track, name: String, isPrivate: Boolean): FavoriteResult {
        track.playbackProvider?.let(::bind)
        return writer.execute(target(track)) { stamp ->
            val title = name.trim()
            if (title.length !in 1..100 || title.any(Char::isISOControl))
                return@execute FavoriteResult(false, "请输入有效的歌单名称")
            if (!canCreate(stamp.provider)) return@execute FavoriteResult(false, "该来源不支持创建并添加")
            val before = content(stamp.provider).entries.mapTo(hashSetOf()) { it.playlistHandle }
            try {
                val entry = writer.invoke(stamp, "createPlaylist") {
                    createdPlaylist(it.call("mutations@1", "createPlaylist", title, isPrivate), stamp.provider, stamp.account)
                }
                if (entry == null || !entry.editablePlaylist || entry.playlistHandle in before)
                    return@execute FavoriteResult(false, "未能确认新歌单编号或编辑权限，未添加歌曲，请刷新歌单")
                try {
                    writer.invoke(stamp, "updatePlaylistTracks") { it.changeTracks(entry, track, true) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@execute FavoriteResult(false, "歌单已创建，未能确认歌曲已添加，请刷新歌单", entry)
                }
                membership.changed(stamp, entry.playlistHandle, track.favoriteHandle, true, newList = true)
                reload(entry)
                FavoriteResult(true, "已创建歌单并添加歌曲", entry)
            } finally {
                if (current(stamp)) refresh(stamp.provider, refreshLikes = false)
            }
        }
    }

    fun pendingSubscription(entry: CatalogEntry) = writer.pending(entry)

    private fun write(provider: MusicProvider, member: String, operation: (ScriptPlatformAdapter) -> Unit,
        subscription: CatalogEntry? = null, after: () -> Unit) {
        val stamp = bind(provider) ?: return notify("账号或授权已变更，请重新登录")
        if (busy) return
        notify(null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = writer.execute(stamp, subscription) {
                writer.invoke(it, member, operation)
                after()
                FavoriteResult(true, "已更新曲库")
            }
            if (current(stamp)) notify(result.message)
        }
    }

    private fun followsByName(entry: CatalogEntry) = entry.kind == CatalogKind.Artists &&
        entry.provider.scriptPlatform()?.metadata("library@1")?.optBoolean("followsArtistsByName") == true

    fun subscribed(entry: CatalogEntry): Boolean {
        val byName = followsByName(entry)
        return content(entry.provider, entry.kind).entries.any { it.sameSubscription(entry, byName) }
    }

    // Invoked on the main thread only after LibraryWriter verifies the response and session.
    // Refresh takes this confirmed snapshot as its fallback, even if the list request fails.
    private fun confirmedSubscription(entry: CatalogEntry, add: Boolean) {
        val provider = entry.provider
        val key = provider to entry.kind
        jobs.remove(key)?.cancel()
        val entries = content(provider, entry.kind).entries.withSubscription(entry, add, followsByName(entry))
        saved[key] = DiscoveryState(entries = entries)
        if (entry.kind == CatalogKind.Playlists) {
            val account = accounts.enabledAccounts.firstOrNull { it.provider == provider } ?: return
            publish(provider, ProviderAccountState(nickname = account.nickname, avatar = account.avatar, playlists = entries))
        } else collections.replaceKind(provider, entry.kind, entries)
    }

    fun subscribe(entry: CatalogEntry) {
        val provider = entry.provider
        val album = entry.kind == CatalogKind.Albums
        val check = if (album) "isAlbumSubscribed" else "isArtistFollowed"
        val member = if (album) "subscribeAlbum" else "followArtist"
        val desired = !subscribed(entry)
        write(provider, member, { adapter ->
            val item = entry.scriptItem()
            // A change on another device must never invert the user's intended action.
            if (adapter.optional("mutations@1", check, item) != desired) {
                checkLibraryMutation(adapter.call("mutations@1", member, item, desired))
            }
        }, subscription = entry) {
            confirmedSubscription(entry, desired)
            refresh(provider, entry.kind, confirmed = entry to desired)
        }
    }

    fun create(provider: MusicProvider, name: String, isPrivate: Boolean) {
        val account = session(provider)?.account ?: return
        write(provider, "createPlaylist", {
            checkNotNull(createdPlaylist(it.call("mutations@1", "createPlaylist", name.trim(), isPrivate), provider, account))
        }) { refresh(provider, refreshLikes = false) }
    }

    fun playlist(entry: CatalogEntry, member: String, vararg args: Any?, after: () -> Unit = {}) {
        require(member in setOf("subscribePlaylist", "renamePlaylist", "deletePlaylist"))
        val subscription = if (member == "subscribePlaylist") entry to (args.single() as Boolean) else null
        write(entry.provider, member, {
            checkLibraryMutation(it.call("mutations@1", member, entry.scriptItem(), *args))
        }, subscription = subscription?.first) {
            if (subscription != null) confirmedSubscription(subscription.first, subscription.second)
            if (member != "subscribePlaylist") metadata?.forget(entry)
            refresh(entry.provider, refreshLikes = false, confirmed = subscription)
            if (member != "deletePlaylist") reload(entry)
            after()
        }
    }

    fun change(entry: CatalogEntry, track: Track, add: Boolean) {
        val stamp = target(track) ?: return
        val currentEntry = content(stamp.provider).entries.firstOrNull {
            it.provider == entry.provider && it.playlistHandle == entry.playlistHandle
        } ?: return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = changeMembership(currentEntry, track, add, explicit = true)
            if (current(stamp)) notify(result.message)
        }
    }
}

internal fun CatalogEntry.sameSubscription(entry: CatalogEntry, byName: Boolean): Boolean {
    if (provider != entry.provider || kind != entry.kind) return false
    if (kind == CatalogKind.Playlists) return playlistHandle == entry.playlistHandle
    return (remoteKey ?: id.toString()) == (entry.remoteKey ?: entry.id.toString()) ||
        kind == CatalogKind.Artists && byName && title.equals(entry.title, ignoreCase = true)
}

internal fun List<CatalogEntry>.withSubscription(entry: CatalogEntry, add: Boolean, byName: Boolean): List<CatalogEntry> =
    if (!add) filterNot { it.sameSubscription(entry, byName) }
    else if (any { it.sameSubscription(entry, byName) }) this
    else this + entry
