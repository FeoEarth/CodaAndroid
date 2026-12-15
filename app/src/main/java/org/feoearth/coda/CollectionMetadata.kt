// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal val CollectionDetails.confirmedTrackCount: Int?
    get() = trackCount?.takeIf { it >= 0 } ?: tracks.size.takeIf { tracksComplete }

internal val CatalogEntry.songCountLabel: String?
    get() = knownTrackCount?.let { "$it 首歌曲" }

internal fun CatalogEntry.withDetails(details: CollectionDetails, account: String?): CatalogEntry {
    val playlist = kind == CatalogKind.Playlists
    if (!playlist && kind != CatalogKind.Albums || isChart || isRadio) return this
    val owner = details.ownerId ?: ownerId
    val changedOwner = ownerId != null && ownerId != owner
    val creator = if (playlist) details.subtitle.withoutPlatformName(provider)?.takeIf(String::isNotBlank)
        ?: creatorName.withoutPlatformName(provider)?.takeUnless { changedOwner } else null
    val avatar = details.avatar ?: creatorAvatarUrl?.takeUnless { changedOwner }
    val updated = copy(
        title = details.title?.takeIf(String::isNotBlank) ?: title,
        artwork = details.artwork ?: artwork,
        subtitle = if (playlist) creator ?: subtitle.withoutPlatformName(provider)?.takeUnless { changedOwner }.orEmpty()
            else details.subtitle?.takeIf(String::isNotBlank) ?: subtitle,
        trackCount = details.confirmedTrackCount ?: trackCount,
        playCount = details.playCount.takeIf { it > 0 } ?: playCount,
        releaseTime = details.releaseTime.takeIf { it > 0 } ?: releaseTime,
        ownerId = owner,
        creatorName = creator,
        creatorAvatarUrl = avatar,
        owned = details.owned ?: owned,
    )
    return if (playlist) updated.forLibraryAccount(account, details.owned) else updated
}

/** Model-scoped detail metadata only. Keep the originating card's opaque plugin handle,
 * never retain song lists, and reject reads that predate a mutation or account switch. */
internal class CollectionMetadata(private val account: (MusicProvider) -> String?) {
    private data class Key(val provider: MusicProvider, val kind: CatalogKind, val handle: String)
    private fun CatalogEntry.key() = Key(provider, kind, playlistHandle)
    private var values by mutableStateOf<Map<Key, CollectionDetails>>(emptyMap())
    private val pending = mutableMapOf<Key, Long>()
    private var serial = 0L
    var revision = 0L
        private set

    fun begin(entry: CatalogEntry): Long = (++serial).also { pending[entry.key()] = it }

    fun finish(entry: CatalogEntry, token: Long, details: CollectionDetails?): Boolean {
        val key = entry.key()
        if (pending[key] != token) return false
        pending.remove(key)
        if (details == null || entry.isChart || entry.isRadio ||
            entry.kind !in listOf(CatalogKind.Playlists, CatalogKind.Albums)) return false
        val metadata = details.copy(tracks = emptyList(), addedTimes = emptyList(), ranks = emptyMap(), albumArtist = null,
            description = null, trackCount = details.confirmedTrackCount, tracksComplete = false)
        val next = (values - key) + (key to metadata)
        values = if (next.size > 256) next - next.keys.first() else next
        revision++
        return true
    }

    fun resolveAll(entries: List<CatalogEntry>): List<CatalogEntry> =
        if (values.isEmpty()) entries else entries.map(::resolve)

    fun resolve(entry: CatalogEntry): CatalogEntry {
        val facts = values[entry.key()] ?: return entry
        return entry.withDetails(facts, account(entry.provider))
    }

    /** A later library refresh can report a changed count. A refresh already in
     * progress when the detail arrived must not overwrite that newer response. */
    fun refreshed(entries: List<CatalogEntry>, startedAt: Long?): List<CatalogEntry> {
        if (values.isEmpty()) return entries
        if (startedAt == revision) {
            val next = values.toMutableMap()
            for (card in entries) {
                val old = next[card.key()] ?: continue
                if (card.ownerId != null && old.ownerId != null && old.ownerId != card.ownerId) {
                    next.remove(card.key())
                } else next[card.key()] = old.copy(
                    trackCount = card.knownTrackCount ?: old.trackCount,
                    title = card.title.takeIf(String::isNotBlank) ?: old.title,
                    subtitle = card.creatorName ?: old.subtitle,
                    artwork = card.artwork ?: old.artwork,
                    avatar = card.creatorAvatarUrl ?: old.avatar,
                    ownerId = card.ownerId ?: old.ownerId,
                    owned = if (card.ownerId != null || card.owned) card.owned else old.owned,
                )
            }
            values = next
        }
        return entries.map(::resolve)
    }

    fun forget(entry: CatalogEntry) {
        pending.remove(entry.key())
        values = values - entry.key()
        revision++
    }

    fun invalidate(provider: MusicProvider) {
        pending.keys.removeAll { it.provider == provider }
        values = values.filterKeys { it.provider != provider }
        revision++
    }
}
