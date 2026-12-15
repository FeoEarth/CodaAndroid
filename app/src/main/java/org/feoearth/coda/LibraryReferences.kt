// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Favorites and history may mix provider and local tracks. Keep their existing wire format,
 * resolving local references on IO without rewriting account data when a file moves. */
internal class LibraryReferences(
    private val scope: CoroutineScope, private val library: Library, private val music: LocalMusicRepository,
) {
    private var saved by mutableStateOf<List<Track>>(emptyList())
    private var ids by mutableStateOf<Set<String>>(emptySet())
    private var recent by mutableStateOf<List<Track>>(emptyList())
    val favorites get() = saved.also { load() }
    val favoriteIds get() = ids.also { load() }
    val history get() = recent.also { load() }
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var loading: Job? = null
    private var historyReader: Job? = null
    private var changedWhileLoading = false

    private fun load(): Job {
        loading?.let { return it }
        return scope.launch {
            try {
                val (favorites, history) = withContext(Dispatchers.IO) {
                    library.tracks(Library.FAVORITES) to library.tracks(Library.HISTORY)
                }
                saved = favorites
                ids = saved.mapTo(mutableSetOf(), Track::id)
                recent = history
                loaded = true
                if (changedWhileLoading) { historyChanged(); favoritesChanged() }
                scope.launch {
                    music.revision.collectLatest {
                        val oldFavorites = saved
                        val oldHistory = recent
                        val (next, played) = withContext(Dispatchers.IO) {
                            music.resolve(oldFavorites) to music.resolve(oldHistory)
                        }
                        if (saved === oldFavorites) saved = next
                        if (recent === oldHistory) recent = played
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                loaded = true
            }
        }.also { loading = it }
    }

    fun retry() {
        if (!failed) return
        failed = false
        loaded = false
        loading = null
        load()
    }

    fun historyChanged() {
        if (!loaded) { changedWhileLoading = true; return }
        historyReader?.cancel()
        historyReader = scope.launch {
            recent = withContext(Dispatchers.IO) { music.resolve(library.tracks(Library.HISTORY)) }
        }
    }

    var favoriteReadFailed by mutableStateOf(false)
        private set

    fun retryFavorites() {
        if (failed) {
            loading = null
            failed = false
            loaded = false
            load()
        } else favoritesChanged()
    }

    suspend fun setLocalFavorite(track: Track, desired: Boolean) {
        load().join()
        check(!failed && !favoriteReadFailed)
        library.setFavorite(track, desired)
        // A no-op write doesn't notify the preference observer.
        favoritesChanged()
        favoritesReader?.join()
    }

    private var favoritesReader: Job? = null
    fun favoritesChanged() {
        if (!loaded) { changedWhileLoading = true; return }
        favoritesReader?.cancel()
        favoritesReader = scope.launch {
            try {
                saved = withContext(Dispatchers.IO) { music.resolve(library.tracks(Library.FAVORITES)) }
                ids = saved.mapTo(mutableSetOf(), Track::id)
                favoriteReadFailed = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                favoriteReadFailed = true
                CodaLogger.event(LogModule.LIBRARY, "favorites.read", LogLevel.WARN)
            }
        }
    }

    fun clearHistory() {
        scope.launch {
            load().join()
            if (failed) return@launch
            historyReader?.cancel()
            recent = emptyList()
            withContext(Dispatchers.IO) { library.update(Library.HISTORY, emptyList()) }
        }
    }
}
