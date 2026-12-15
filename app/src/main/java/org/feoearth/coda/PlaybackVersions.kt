package org.feoearth.coda

/**
 * Search rows can disappear while their queue is playing. Keep only catalog
 * identities here. Session cookies, URLs and grants are resolved at playback time.
 */
internal class PlaybackVersionIndex(private val capacity: Int = 256) {
    private data class Entry(
        val tracks: List<Track>, val aggregate: Boolean,
        // PlaybackAccounts publishes an immutable map. Retain one reference,
        // never resolve sessions for every row in a catalog or queue.
        val generations: Map<MusicProvider, PlaybackAccounts.Version>?,
    )
    private val variants = LinkedHashMap<String, Entry>(32, .75f, true)

    @Synchronized
    fun remember(original: Track, candidates: List<Track>, aggregate: Boolean = false) {
        if (!original.canMatchPlaybackSource()) return
        val known = variants[original.id]
        val versions = (candidates + known?.tracks.orEmpty())
            .filter { PlaybackIdentity.sameRecording(original, it) }.distinctBy(Track::id)
            .groupBy(Track::playbackProvider).values.flatMap { it.take(3) }
        if (versions.isEmpty()) return
        val current = PlaybackAccounts.updates.value
        val generations = current.takeIf { known == null || known.generations === current ||
            versions.all { track -> candidates.any { it === track } } }
        variants[original.id] = Entry(versions, aggregate || known?.aggregate == true, generations)
        while (variants.size > capacity) variants.remove(variants.keys.first())
    }

    @Synchronized
    fun candidates(original: Track, provider: MusicProvider): List<Track> =
        variants[original.id]?.tracks.orEmpty().filter { it.playbackProvider == provider && PlaybackIdentity.sameRecording(original, it) }

    /** A mutation must not borrow a catalog hit from an earlier login or grant. */
    @Synchronized
    fun favoriteCandidates(original: Track, provider: MusicProvider, account: PlaybackAccount): List<Track> {
        val entry = variants[original.id] ?: return emptyList()
        val generations = entry.generations ?: return emptyList()
        if ((generations[provider]?.epoch ?: 0L) != account.epoch ||
            generations[original.playbackProvider] != PlaybackAccounts.updates.value[original.playbackProvider]) return emptyList()
        return entry.tracks.filter { it.playbackProvider == provider }
    }

    fun version(original: Track, provider: MusicProvider): Track? = candidates(original, provider).firstOrNull()

    @Synchronized
    fun aggregateTracks(original: Track): List<Track> =
        variants[original.id]?.takeIf(Entry::aggregate)?.tracks.orEmpty().filter { PlaybackIdentity.sameRecording(original, it) }
}

internal val playbackVersions = PlaybackVersionIndex()

internal object PlaybackIdentity {
    fun matches(original: Track, candidate: Track): Boolean =
        original.playbackProvider != candidate.playbackProvider && sameRecording(original, candidate)

    fun sameRecording(original: Track, candidate: Track): Boolean =
        original.id != candidate.id && original.canMatchPlaybackSource() && candidate.canMatchPlaybackSource() &&
            SearchIdentity.sameRecording(original, candidate)

    fun queries(track: Track): List<String> {
        val title = LyricTitle(track.title).searchTitle
        val artist = LyricMatching.artists(track).firstOrNull()
        return listOf("${track.title} ${artist?.name.orEmpty()}".trim(),
            "$title ${artist?.name.orEmpty()}".trim(), title).filter(String::isNotBlank).distinct()
    }
}
