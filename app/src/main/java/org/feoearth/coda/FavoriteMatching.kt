// SPDX-License-Identifier: AGPL-3.0-or-later
// One explicit target per expansion, as in Coda's NowPlayingAddToPlaylistColumn.
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.feoearth.coda.transfer.Resolution
import org.feoearth.coda.transfer.RecordingMatcher
import org.feoearth.coda.transfer.catalogCopy
import org.json.JSONArray
import java.util.concurrent.TimeUnit

internal sealed interface FavoriteMatch {
    data class Found(val track: Track, val account: PlaybackAccount, val crossPlatform: Boolean = false) : FavoriteMatch
    data object NotFound : FavoriteMatch
    data class Failed(val message: String) : FavoriteMatch
}

internal fun Track.canSaveToPlatform(): Boolean {
    // Imported queues can predate sourceId/remoteId and still contain e.g. netease:123.
    val legacy = sourceId == null && remoteId == null && !privateCloud
    return playbackProvider != null && remoteKey.isNotBlank() && (legacy || favoriteHandle == id)
}

private const val HIT_LIMIT = 10
private val accountChanged = FavoriteMatch.Failed("账号或授权已变化，请重新匹配")
private val searchDenied = FavoriteMatch.Failed("当前平台不支持搜索或未授权搜索")

/** The caller supplies the original queue or catalog track. A serving URL,
 * playback selection, or LX platform is never a song identifier for a write. */
internal object FavoriteMatching {
    private val matcher = FavoriteMatcher(
        session = { provider ->
            PlaybackStreams.accountRevision(provider).takeIf {
                !it.id.isNullOrBlank() && !PlaybackAccounts.version(provider).expired &&
                    provider in PluginHub.providers() && PluginHub.allowed(provider, "mutations")
            }
        },
        canSearch = { PluginHub.supports(it, "search@1", "searchSongs") },
        search = { provider, query, account ->
            runInterruptible(Dispatchers.IO) {
                val rows = PluginHub.call(provider, "search@1", "searchSongs",
                    JSONArray().put(query).put(HIT_LIMIT).put(0), account.credentialFingerprint).libraryRows()
                (0 until minOf(HIT_LIMIT, rows.length())).mapNotNull { index ->
                    val item = rows.optJSONObject(index) ?: return@mapNotNull null
                    val id = item.opt("id")
                    if (id !is String && id !is Long && id !is Int || item.string("id").isNullOrBlank()) null
                    else item.scriptTrack(provider)
                }
            }
        },
    )

    suspend fun resolve(track: Track, provider: MusicProvider, refresh: Boolean = false): FavoriteMatch =
        matcher.resolve(track, provider, refresh)

    fun current(provider: MusicProvider, found: FavoriteMatch.Found) = matcher.current(provider, found)
}

/** Transfer and favorites share the strict recording policy, including refusal
 * to pick among equal-confidence IDs. Return the original target DTO, since a
 * plugin may need its own opaque metadata for a playlist mutation. */
internal fun favoriteRecording(original: Track, provider: MusicProvider, hits: List<Track>): Track? {
    val window = hits.take(HIT_LIMIT)
    val match = Resolution(RecordingMatcher.rank(original, window, provider)).automatic ?: return null
    return window.firstOrNull { it.id == match.track.id && it.catalogCopy() == match.track &&
        it.localUri == null && !it.privateCloud }
}

internal class FavoriteMatcher(
    private val session: (MusicProvider) -> PlaybackAccount?,
    private val canSearch: (MusicProvider) -> Boolean,
    private val search: suspend (MusicProvider, String, PlaybackAccount) -> List<Track>,
    private val versions: PlaybackVersionIndex = playbackVersions,
    private val now: () -> Long = System::nanoTime,
) {
    private data class Key(val original: Track, val provider: MusicProvider, val account: PlaybackAccount)
    private data class Hit(val value: FavoriteMatch.Found, val at: Long)
    private class Flight(val result: Deferred<FavoriteMatch>, var users: Int = 0)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val permits = Semaphore(3)
    private val flights = mutableMapOf<Key, Flight>()
    private val cache = LinkedHashMap<Key, Hit>(32, .75f, true)

    fun current(provider: MusicProvider, found: FavoriteMatch.Found): Boolean =
        found.track.playbackProvider == provider && found.account == session(provider) &&
            (!found.crossPlatform || canSearch(provider))

    suspend fun resolve(track: Track, provider: MusicProvider, refresh: Boolean = false): FavoriteMatch {
        currentCoroutineContext().ensureActive()
        val owner = track.playbackProvider
        if (!track.canSaveToPlatform())
            return FavoriteMatch.Failed("此歌曲没有可收藏的平台标识")
        val account = session(provider)?.takeIf { !it.id.isNullOrBlank() } ?: return accountChanged
        if (track.privateCloud && (provider != owner || track.cloudAccount != account.id))
            return FavoriteMatch.Failed("云盘歌曲只能收藏到原平台的所属账号")
        if (provider == owner) return FavoriteMatch.Found(track, account)
        if (!track.canMatchPlaybackSource() || track.album.isBlank() && LyricMatching.validIsrc(track.isrc) == null)
            return FavoriteMatch.NotFound
        if (!canSearch(provider)) return searchDenied

        val key = Key(track.catalogCopy(), provider, account)
        val flight = synchronized(flights) {
            val hit = cache[key]
            if (!refresh && hit != null && now() - hit.at in 0 until TimeUnit.MINUTES.toNanos(2)) return hit.value
            cache.remove(key)
            flights.getOrPut(key) {
                Flight(scope.async(start = CoroutineStart.LAZY) { lookup(key, refresh) })
            }.also { it.users++ }
        }
        return try {
            val answer = flight.result.await()
            when {
                session(provider) != account -> accountChanged
                !canSearch(provider) -> searchDenied
                else -> answer
            }
        } finally {
            synchronized(flights) {
                if (--flight.users == 0) {
                    flights.remove(key)
                    flight.result.cancel()
                }
            }
        }
    }

    private suspend fun lookup(key: Key, refresh: Boolean): FavoriteMatch {
        val (track, provider, account) = key
        return try {
            val known = if (refresh) null else favoriteRecording(track, provider,
                versions.favoriteCandidates(track, provider, account))
            val target = known ?: permits.withPermit {
                if (session(provider) != account) return accountChanged
                if (!canSearch(provider)) return searchDenied
                val query = PlaybackIdentity.queries(track).firstOrNull() ?: return FavoriteMatch.NotFound
                favoriteRecording(track, provider, search(provider, query.take(220), account))
            } ?: return FavoriteMatch.NotFound
            currentCoroutineContext().ensureActive()
            if (session(provider) != account) return accountChanged
            val result = FavoriteMatch.Found(target, account, crossPlatform = true)
            val job = currentCoroutineContext()[Job]
            synchronized(flights) {
                if (flights[key]?.result !== job) return result
                cache[key] = Hit(result, now())
                if (cache.size > 64) cache.remove(cache.keys.first())
            }
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            when {
                error is SecurityException || error is PluginFailure &&
                    error.code in setOf("permission", "permission-denied", "auth-required", "unsupported") -> searchDenied
                error is PluginFailure && error.code == "invalid-response" -> FavoriteMatch.Failed("平台返回的歌曲列表无效，请重试")
                else -> FavoriteMatch.Failed("匹配失败，请检查网络后重试")
            }
        }
    }
}
