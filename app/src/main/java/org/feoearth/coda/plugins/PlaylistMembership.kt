// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class LibrarySession(
    val provider: MusicProvider, val account: String, val generation: Int, val revision: String,
)

/** Main-thread state. One read per list, shared by consumers even if one of them leaves
 * the panel. A null list is reserved for likes, independent of a plugin's playlist id. */
internal class PlaylistMembership(
    private val scope: CoroutineScope,
    private val current: (LibrarySession) -> Boolean,
) {
    private data class Key(val session: LibrarySession, val list: String?)
    private data class Cached(val snapshot: MembershipSnapshot, val time: Long = System.nanoTime())
    private val cache = mutableStateMapOf<Key, Cached>()
    private val pending = mutableMapOf<Key, Deferred<Unit>>()
    private val permits = Semaphore(3)
    private companion object { const val TTL = 300_000_000_000L }

    fun read(session: LibrarySession, list: String?, song: String): Boolean? {
        if (!current(session)) return null
        val stored = cache[Key(session, list)] ?: return null
        return stored.snapshot.contains(song).takeIf { list == null || System.nanoTime() - stored.time < TTL }
    }

    fun likedLibrary(session: LibrarySession): LikedLibrary? {
        if (!current(session)) return null
        val snapshot = cache[Key(session, null)]?.snapshot ?: return null
        return LikedLibrary(snapshot.ids, snapshot.candidates)
    }

    fun invalidateLikes(session: LibrarySession) {
        val key = Key(session, null)
        pending.remove(key)?.cancel()
        cache.remove(key)
    }

    fun invalidate(provider: MusicProvider) {
        cache.keys.filter { it.session.provider == provider }.forEach(cache::remove)
        pending.keys.filter { it.session.provider == provider }.forEach { pending.remove(it)?.cancel() }
    }

    private fun store(key: Key, snapshot: MembershipSnapshot) {
        if (key.list != null && key !in cache && cache.size >= 32) cache.entries.filter { it.key.list != null }
            .minByOrNull { it.value.time }?.let { cache.remove(it.key) }
        cache[key] = Cached(snapshot)
    }

    fun changed(session: LibrarySession, list: String?, song: String, add: Boolean,
        newList: Boolean = false, likedTrack: Track? = null) {
        if (!current(session)) return
        val key = Key(session, list)
        pending.remove(key)?.cancel()
        val previous = cache[key]?.snapshot ?: MembershipSnapshot(emptySet(), newList)
        val updated = previous.change(song, add)
        if (list != null) return store(key, updated)
        val pool = previous.candidates.filterNot { it.favoriteHandle == song }
        val candidates = if (add && likedTrack != null) (pool + likedTrack).takeLast(12) else pool
        store(key, updated.copy(candidates = candidates))
    }

    suspend fun load(session: LibrarySession, list: String?, force: Boolean = false, fetch: suspend () -> MembershipSnapshot) {
        if (!current(session)) return
        val key = Key(session, list)
        if (!force && cache[key]?.let { System.nanoTime() - it.time < TTL } == true) return
        val task = pending[key] ?: scope.async(start = CoroutineStart.LAZY) {
            try {
                val result = permits.withPermit { fetch() }
                if (current(session) && pending[key] === coroutineContext[Job]) {
                    store(key, result)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An invalid response is unknown, never evidence that the song is absent.
                if (pending[key] === coroutineContext[Job]) cache.remove(key)
            } finally {
                if (pending[key] === coroutineContext[Job]) pending.remove(key)
            }
        }.also { pending[key] = it }
        try {
            task.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
    }
}
