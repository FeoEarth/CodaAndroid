// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.ensureActive

/** Only confirmed results of an explicit platform selection. No failed or cancelled reads. */
internal class PlatformPageMatches(private val clock: () -> Long = System::nanoTime) {
    private data class Key(
        val origin: String, val kind: CatalogKind, val title: String, val artist: String, val count: Int,
        val target: MusicProvider, val sourceRevision: String, val targetRevision: String,
    )
    data class Match(val page: CatalogEntry?, val timestamp: Long)
    private val matches = LinkedHashMap<Key, Match>(32, .75f, true)
    private fun key(entry: CatalogEntry, target: MusicProvider) = Key(entry.searchKey(), entry.kind, entry.title,
        entry.subtitle, entry.trackCount, target, PluginHub.revision(entry.provider), PluginHub.revision(target))

    @Synchronized
    fun get(entry: CatalogEntry, target: MusicProvider): Match? {
        val key = key(entry, target)
        val match = matches[key] ?: return null
        if (clock() - match.timestamp < 300_000_000_000L) return match
        matches.remove(key)
        return null
    }

    suspend fun find(entry: CatalogEntry, target: MusicProvider, fetch: suspend () -> CatalogEntry?): CatalogEntry? {
        get(entry, target)?.let { return it.page }
        val key = key(entry, target)
        val page = fetch()
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (key == key(entry, target)) {
                matches[key] = Match(page, clock())
                if (matches.size > 96) matches.remove(matches.keys.first())
            }
        }
        return page
    }
}
