// SPDX-License-Identifier: AGPL-3.0-or-later
// Playback-only matching adapted from Coda Windows 0.1.3 and Coda 0.1.7.
package org.feoearth.coda

import kotlin.math.abs

internal const val PLAYBACK_HITS = 10
private val recordingOrder = compareBy<Pair<Track, LyricMatch>> { it.second.confidence == LyricConfidence.Recording }
    .thenBy { it.second.score }

// Coda 1e8deb6 RecordingMatcher.targetCredits. Even a single structured
// artist can contain an entire duet. Apply the same rules in both directions.
private val creditSeparator = Regex("""[/／、,，;；&＆]|\s+(?:feat(?:uring)?|ft)\.?\s+""", RegexOption.IGNORE_CASE)
private val joinedCredit = Regex("""\S[/／&＆]\S""")
private val featured = Regex("""(?:[（(【\[]\s*|\s)(?:feat(?:uring)?|ft)\.?\s+([^）)】\]]{1,160})""", RegexOption.IGNORE_CASE)
private val soundtrack = Regex("""电视剧|电影|片[头尾]曲|主题曲|插曲|原声带|剧集|电视原声""")
private val plainVersions = setOf("原版", "正式版", "完整版", "专辑版", "albumversion", "originalversion")
private val edition = Regex("""版$|纯音乐|原唱|原曲|翻弹|环绕|重编|改编|remake|rerecorded|^(?:clean|explicit|instrumental|spedup)$""")
private val showEpisode = Regex("""第\s*[0-9一二三四五六七八九十]+\s*期""")
private val unknownArtists = setOf("未知歌手", "未知艺术家", "本地文件", "unknownartist", "variousartists")
private val inlineAlias = Regex("""[（(]([^（）()]+)[）)]""")
private val mixedEdition = Regex("""[+＋&＆、]""")
private val stageName = Regex("""([\p{IsHan}]{2,12})\s*[（(]([\p{IsHan}]{2,24})[）)]""")
private val role = Regex("""主唱|原唱|伴唱|翻唱|合唱|歌手|乐队|组合|作词|作曲|编曲|吉他|键盘|鼓手|贝斯""")

private fun String.searchable(): Boolean {
    if (length !in 1..220 || isBlank() || any(Char::isISOControl) || "://" in this) return false
    val text = trimStart()
    return !text.startsWith('{') && !text.startsWith("//") &&
        !text.startsWith("data:", ignoreCase = true) && !text.startsWith("Bearer ", ignoreCase = true)
}

private fun TrackArtist.stageNames(): List<String> {
    val parts = stageName.matchEntire(name)?.groupValues ?: return emptyList()
    if (role.containsMatchIn(LyricTextIdentity.simplified(parts[2]))) return emptyList()
    return listOf(parts[2], parts[1])
}

private fun Track.withStageNames() = copy(artists = artists.map { person ->
    person.copy(aliases = person.aliases + person.stageNames())
})

private fun titleScripts(text: String): Set<Character.UnicodeScript> = buildSet {
    var index = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        val script = Character.UnicodeScript.of(codePoint)
        if (Character.isLetter(codePoint) && script != Character.UnicodeScript.COMMON &&
            script != Character.UnicodeScript.INHERITED && script != Character.UnicodeScript.UNKNOWN) {
            add(script)
        }
        index += Character.charCount(codePoint)
    }
}

private fun credits(named: List<TrackArtist>, title: String): List<TrackArtist> {
    if (named.isEmpty() || named.size > 64 || named.any { !it.name.searchable() }) return emptyList()
    val guests = featured.find(title)?.groupValues?.get(1)?.let { listOf(TrackArtist(it)) }.orEmpty()
    return (named + guests).flatMap { person ->
        val parts = creditSeparator.split(person.name).map(String::trim).filter(String::isNotEmpty)
        // A group alias does not belong to each of its individual performers.
        if (parts.size < 2) listOf(person) else parts.map(::TrackArtist)
    }.distinctBy { LyricTextIdentity.artist(it.name) }.takeIf { people ->
        people.size <= 64 && people.none { LyricTextIdentity.artist(it.name).let { key -> key.isEmpty() || key in unknownArtists } }
    }.orEmpty()
}

private fun Track.versionedTitle(): String {
    // Some catalogs put "Acoustic" or "Instrumental" only on the single.
    // Never infer this for a different album or a combined release.
    val song = LyricTitle.of(title)
    if (album.isBlank() || song.versions.isNotEmpty()) return title
    val release = LyricTitle.of(album)
    return if (release.base == song.base && release.versions.isNotEmpty() && !mixedEdition.containsMatchIn(album)) album else title
}

/** Playback-only preparation. Library writes and lyric timing have different acceptance rules. */
internal class PlaybackMetadata(private val raw: Track) {
    private val named = if (raw.isPublicRecording()) LyricMatching.artists(raw) else emptyList()
    private val track = raw.copy(artists = credits(named, raw.title), title = raw.versionedTitle())
    private val title = LyricTitle.of(track.title)
    private val editions = title.annotations.filterTo(mutableSetOf()) { it !in plainVersions && edition.containsMatchIn(it) }
    private val combined = named.any { joinedCredit.containsMatchIn(it.name) }

    private fun queryArtist(lead: TrackArtist, bilingual: Boolean): String = when {
        bilingual -> LyricTitle.of(lead.name).searchTitle
        combined && named.first().name.all { it.code < 128 } -> named.first().name
        else -> lead.name
    }

    fun queries(): List<String> {
        val lead = track.artists.firstOrNull() ?: return emptyList()
        if (track.duration <= 0 || title.base.isEmpty() || !track.title.searchable()) return emptyList()
        val plain = title.searchTitle
        val name = if (soundtrack.containsMatchIn(LyricTextIdentity.simplified(track.title)) ||
            featured.containsMatchIn(track.title)) plain else track.title
        val bilingual = LyricMatching.artistForms(lead.name).size > 1
        val artist = queryArtist(lead, bilingual)
        fun query(t: String, a: String) = (t.trim() + " " + a.trim()).takeSearchText(220)
        val primary = query(name, artist)
        // Only public title / performer fields. No provider data or IDs.
        val alternative = sequence {
            if (name != plain) yield(query(plain, artist))
            if (bilingual) inlineAlias.find(lead.name)?.let { yield(query(plain, it.groupValues[1])) }
            lead.stageNames().firstOrNull()?.let { yield(query(plain, it)) }
            for (alias in track.aliases.take(8)) if (alias.searchable()) yield(query(LyricTitle.of(alias).searchTitle, artist))
            for (alias in lead.aliases.take(8)) if (alias.searchable()) yield(query(plain, alias))
            yield(query(LyricTextIdentity.simplified(plain), LyricTextIdentity.chineseArtist(artist)))
            // the previous Android PlaybackIdentity.queries implementation. Some catalogs
            // search titles literally. Credits are still required by match().
            yield(plain)
        }.firstOrNull { !it.equals(primary, ignoreCase = true) && it.searchable() }
        return listOfNotNull(primary, alternative)
    }

    // When the album and song share a name, only the artist broadens the search.
    private fun fallbackQuery(regular: List<String>): String? {
        if (regular.isEmpty() || !track.album.searchable()) return null
        val album = LyricTitle.of(track.album)
        if (album.base.isEmpty()) return null
        val lead = track.artists.first()
        val artist = queryArtist(lead, LyricMatching.artistForms(lead.name).size > 1)
        if (!artist.searchable()) return null
        val query = if (album.base != title.base) {
            (artist.trim() + " " + album.searchTitle.trim()).takeSearchText(220)
        } else {
            artist.trim().takeSearchText(220)
        }
        return query.takeIf { it.searchable() && regular.none { other -> other.equals(it, ignoreCase = true) } }
    }

    private fun canComplete(hit: Track): Boolean {
        val partial = hit.title.isBlank() || hit.artist.isBlank() || hit.duration <= 0
        if (!partial && hit.album.isNotBlank()) return false
        if (!hit.isPublicRecording()) return false
        val isrc = LyricMatching.validIsrc(hit.isrc)
        if (isrc != null && LyricMatching.validIsrc(track.isrc)?.let { it != isrc } == true) return false
        if (hit.title.isBlank() || LyricMatching.titleMatches(track, hit)) return partial
        return translatedTitleCandidate(PlaybackMetadata(hit), allowIncomplete = true)
    }

    /**
     * Further queries are allowed on a miss, never to break a tie or replay a
     * failed request. The broader artist/album fallback runs only after every
     * regular query has missed.
     */
    inline fun find(search: (String) -> List<Track>): Track? {
        val regular = queries()
        for (query in regular) {
            val winners = best(search(query))
            if (winners.isNotEmpty()) return winners.singleOrNull()
        }
        val fallback = fallbackQuery(regular) ?: return null
        return best(search(fallback)).singleOrNull()
    }

    /** Some search results only contain IDs. Complete one bounded page, using the target's own DTOs. */
    fun complete(hits: List<Track>, details: (List<Track>) -> List<Track>): List<Track> {
        val page = hits.take(PLAYBACK_HITS)
        val missing = page.filter(::canComplete).distinctBy(Track::id)
        if (missing.isEmpty()) return page
        val ready = candidates(page)
        if (ready.any { match(it) != null }) return page
        // A partial row could be an exact match or a second translation.
        // Keep the existing translations in the same page for the final decision.
        val translated = ready.filter { translatedTitleCandidate(it) }.map { it.raw }
        val rows = details(missing).groupBy(Track::id)
        return translated + missing.mapNotNull { hit ->
            val row = rows[hit.id]?.singleOrNull() ?: return@mapNotNull null
            if (!row.isPublicRecording() || row.contentIdentity != hit.contentIdentity ||
                hit.title.isNotBlank() && row.title != hit.title || hit.artist.isNotBlank() && row.artist != hit.artist ||
                hit.album.isNotBlank() && row.album != hit.album || hit.duration > 0 && row.duration != hit.duration) return@mapNotNull null
            val before = LyricMatching.validIsrc(hit.isrc)
            val after = LyricMatching.validIsrc(row.isrc)
            when {
                before == null || before == after -> row
                after == null -> row.copy(isrc = hit.isrc)
                else -> null
            }
        }
    }

    private fun candidates(hits: List<Track>): List<PlaybackMetadata> {
        if (track.artists.isEmpty() || !track.canMatchPlaybackSource()) return emptyList()
        return hits.asSequence().take(PLAYBACK_HITS).filter {
            it.playbackProvider != track.playbackProvider && it.canMatchPlaybackSource()
        }.map(::PlaybackMetadata).toList()
    }

    // Empty means a miss. A tie is conclusive and must not be broken by a broader search.
    fun best(hits: List<Track>): List<Track> {
        val page = candidates(hits)
        val scores = page.mapNotNull { hit -> match(hit)?.let { hit.raw to it } }
        val highest = scores.maxWithOrNull(recordingOrder)
        if (highest != null) {
            return scores.filter { recordingOrder.compare(it, highest) == 0 }.map { it.first }.distinctBy(Track::id)
        }
        return page.filter { translatedTitleCandidate(it) }.map { it.raw }.distinctBy(Track::id)
    }

    private fun sharesName(other: PlaybackMetadata) =
        other.title.hasName(title.base, other.track.aliases) || title.hasName(other.title.base, track.aliases)

    private fun sameEpisode(hit: Track): Boolean {
        if ("live" in title.versions && (track.album.isBlank() || hit.album.isBlank())) return true
        return (!showEpisode.containsMatchIn(track.album) && !showEpisode.containsMatchIn(hit.album)) ||
            LyricTextIdentity.key(track.album) == LyricTextIdentity.key(hit.album)
    }

    // Only a detail lookup may tolerate missing fields. Its result is checked again by best().
    private fun translatedTitleCandidate(other: PlaybackMetadata, allowIncomplete: Boolean = false): Boolean {
        val hit = other.track
        if (track.artists.isEmpty() || title.base.isEmpty() || other.title.base.isEmpty()) return false
        if (hit.duration <= 0) {
            if (!allowIncomplete) return false
        } else if (abs(track.duration - hit.duration) > 2_000) return false
        val album = LyricTitle.of(track.album).base
        if (album.isEmpty()) return false
        if (!allowIncomplete || hit.album.isNotBlank()) {
            if (album != LyricTitle.of(hit.album).base || !sameEpisode(hit)) return false
            if (!LyricMatching.compatibleEdition(track, hit, title, other.title, playback = true)) return false
        }
        if (title.versions != other.title.versions || title.variantDetails != other.title.variantDetails ||
            editions != other.editions || sharesName(other)) return false
        // A same-script title mismatch is never evidence of a translation.
        val scripts = titleScripts(title.searchTitle)
        val otherScripts = titleScripts(other.title.searchTitle)
        if (scripts.isEmpty() || otherScripts.isEmpty() || scripts.any { it in otherScripts }) return false
        val isrc = LyricMatching.validIsrc(hit.isrc)
        if (isrc != null && LyricMatching.validIsrc(track.isrc)?.let { it != isrc } == true) return false
        val lead = hit.artists.firstOrNull() ?: return allowIncomplete && hit.artist.isBlank()
        if ((combined || other.combined) && track.artists.size != hit.artists.size) return false
        if (LyricMatching.conflictingCredits(track, hit)) return false
        fun forms(person: TrackArtist) = (listOf(person.name) + person.aliases)
            .flatMap { LyricMatching.artistForms(it) }.filterTo(mutableSetOf()) { it.isNotEmpty() }
        val expected = forms(track.artists.first())
        return expected.isNotEmpty() && forms(lead).any { it in expected }
    }

    private fun match(other: PlaybackMetadata): LyricMatch? {
        val hit = other.track
        if (track.artists.isEmpty() || hit.artists.isEmpty()) return null
        // An annotation shared by two unrelated songs ("2024", "OST", etc.)
        // isn't a translation. At least one actual name must be accounted for.
        if (!sharesName(other)) return null
        if (editions != other.editions && !omittedEdition(other)) return null
        if (!sameEpisode(hit)) return null
        // A slash or ampersand can also be part of a band name (AC/DC).
        // Don't substitute one half of an ambiguous credit.
        if ((combined || other.combined) && track.artists.size != hit.artists.size) return null
        LyricMatching.playback(track, hit)?.let { return it }
        // e.g. 冯沁苑(买辣椒也用券). Same-script parentheses can also
        // indicate a role. Only consider them with corroborating evidence.
        if (title.base != other.title.base || abs(track.duration - hit.duration) > 1_500 ||
            track.album.isBlank() || LyricTextIdentity.key(track.album) != LyricTextIdentity.key(hit.album) ||
            (track.artists + hit.artists).none { stageName.matches(it.name) }) return null
        return LyricMatching.playback(track.withStageNames(), hit.withStageNames())
    }

    private fun omittedEdition(other: PlaybackMetadata): Boolean {
        // Some catalogs omit a re-recording label but identify the exact
        // re-release album. A close duration by itself is not sufficient.
        val only = (editions + other.editions).singleOrNull() ?: return false
        if (!only.endsWith("重生版") && !only.endsWith("重录版")) return false
        val album = LyricTextIdentity.key(track.album)
        return album.isNotEmpty() && album != title.base && album == LyricTextIdentity.key(other.track.album) &&
            abs(track.duration - other.track.duration) <= 2_000
    }
}
