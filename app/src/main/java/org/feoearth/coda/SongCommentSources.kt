// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.7 SongCommentSources.swift.
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runInterruptible
import org.feoearth.coda.transfer.RecordingMatcher
import org.feoearth.coda.transfer.Resolution
import org.feoearth.coda.transfer.catalogCopy

internal data class SongCommentsSession(
    val provider: MusicProvider,
    val account: PlaybackAccount,
    val accountId: String?,
    val generation: Int,
)

internal fun commentProviders(
    track: Track, directory: PlatformDirectory, enabled: Collection<MusicProvider>,
    comments: (MusicProvider) -> Boolean, search: (MusicProvider) -> Boolean,
): List<MusicProvider> {
    val owner = track.playbackProvider ?: return emptyList()
    return (directory.order + owner).distinct().filter {
        it in enabled && it !in directory.disabled && comments(it) &&
            (it == owner || track.canMatchPlaybackSource() && search(it))
    }
}

private fun searchCommentsSong(session: SongCommentsSession, query: String): List<Track> {
    val provider = session.provider
    val script = provider.requirePlatform()
    check(script.revision == session.account.credentialFingerprint) { "账号或插件授权已变更" }
    val rows = script.call("search@1", "searchSongs", query, 20, 0).libraryRows()
    return (0 until minOf(20, rows.length())).mapNotNull { index ->
        val song = rows.optJSONObject(index) ?: return@mapNotNull null
        val id = song.opt("id")
        if (id !is String && id !is Int && id !is Long || song.string("id") == null) null
        else song.scriptTrack(provider)
    }.also {
        if (rows.length() > 0 && it.isEmpty()) throw PluginFailure("invalid-response", "平台返回的歌曲列表无效")
    }
}

/** Main-thread ownership. Cancelling a page or switching tabs must not discard a running lookup.
 * The entire cache (including definitive misses) expires with the playing song. */
internal class SongCommentSources(
    val track: Track,
    private val scope: CoroutineScope,
    private val versions: PlaybackVersionIndex = playbackVersions,
    private val search: (SongCommentsSession, String) -> List<Track> = ::searchCommentsSong,
) {
    private val lookups = mutableMapOf<SongCommentsSession, Deferred<Track?>>()
    private val missing = mutableStateMapOf<SongCommentsSession, Boolean>()

    fun isMissing(session: SongCommentsSession) = missing[session] == true

    suspend fun resolve(session: SongCommentsSession): Track? {
        if (session.provider == track.playbackProvider) {
            check(track.remoteKey.isNotBlank() && (!track.privateCloud ||
                session.accountId != null && track.cloudAccount == session.accountId)) { "无法访问该歌曲" }
            return track
        }
        if (!track.canMatchPlaybackSource()) return null
        val task = lookups[session]?.takeUnless { it.isCancelled } ?: scope.async {
            val target = runInterruptible(Dispatchers.Default) {
                match(session, versions.favoriteCandidates(track, session.provider, session.account))
            } ?: runInterruptible(Dispatchers.IO) {
                val query = PlaybackIdentity.queries(track).firstOrNull() ?: return@runInterruptible null
                match(session, search(session, query.take(220)))
            }
            if (target == null) missing[session] = true
            target
        }.also { lookups[session] = it }
        return task.await()
    }

    private fun match(session: SongCommentsSession, hits: List<Track>): Track? {
        val ranked = RecordingMatcher.rank(track, hits, session.provider)
        val selected = Resolution(ranked).automatic?.track ?: return null
        // Keep the complete plugin DTO. QQ and Kugou require fields beyond the public handle.
        return hits.firstOrNull { it.id == selected.id && it.catalogCopy() == selected &&
            it.localUri == null && !it.privateCloud }
    }
}

internal class SongCommentThreads(
    track: Track,
    parent: CoroutineScope,
    private val accounts: MusicAccounts,
    private val isPlaying: () -> Boolean,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val sources = SongCommentSources(track, scope)
    private var selected by mutableStateOf(requireNotNull(track.playbackProvider))
    private var thread: SongCommentsStore? = null

    fun matches(track: Track) = track == sources.track
    fun close() = scope.cancel()

    private fun providers() = commentProviders(sources.track, accounts.directory, PluginHub.providers(),
        { PluginHub.supports(it, "coda.comments@1", "getComments") },
        { PluginHub.supports(it, "search@1", "searchSongs") })

    private fun session(provider: MusicProvider): SongCommentsSession {
        val account = PlaybackStreams.accountRevision(provider)
        val id = accounts.requestContext(provider).accountID?.takeIf { it == account.id }
        return SongCommentsSession(provider, account, id, accounts.generation(provider))
    }

    fun store(): SongCommentsStore {
        val available = providers()
        val owner = requireNotNull(sources.track.playbackProvider)
        if (selected !in available) selected = owner.takeIf { it in available } ?: available.firstOrNull() ?: owner
        val key = session(selected)
        val previous = thread
        if (previous?.session == key) return previous
        previous?.close()
        return SongCommentsStore(key, previous?.sort ?: SongCommentSort.Hot, scope,
            available = ::providers,
            missing = { sources.isMissing(session(it)) },
            selectSource = { selected = it },
            locate = { sources.resolve(key) },
            isCurrent = { isPlaying() && selected == key.provider && key.provider in providers() && key == session(key.provider) },
        ).also { thread = it }
    }
}
