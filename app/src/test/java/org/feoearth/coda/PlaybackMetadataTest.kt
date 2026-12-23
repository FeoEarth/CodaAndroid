// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackMetadataTest {
    private val song = Track("123", "离岸", "甲 / 乙", "海", duration = 180_000)
    private val other = song.copy(id = "qq:42", album = "", duration = 180_300)

    @Test fun onlySafeNamesCanBeSearchedAndOneMissCanUseAnAlias() {
        val metadata = PlaybackMetadata(song.copy(title = "离岸（电视剧《海》片尾曲）", artist = "甲&乙",
            aliases = listOf("https://private/track", "Bearer secret", "data:text/plain,test", "Offshore")))
        val searches = mutableListOf<String>()
        val match = metadata.find { query ->
            searches += query
            if (searches.size == 1) listOf(other.copy(title = "离岸 (Live)")) else listOf(other)
        }
        assertEquals(other, match)
        assertEquals(listOf("离岸 甲", "Offshore 甲"), searches)
        assertTrue(PlaybackMetadata(song.copy(artist = "未知歌手")).queries().isEmpty())
        assertTrue(PlaybackMetadata(song.copy(privateCloud = true)).queries().isEmpty())
        assertTrue(PlaybackMetadata(song.copy(title = "https://private/track")).queries().isEmpty())
        assertEquals(listOf("离岸 久石譲", "离岸 Joe Hisaishi"),
            PlaybackMetadata(song.copy(artist = "久石譲 (Joe Hisaishi)")).queries())
        assertEquals("离岸 AC/DC", PlaybackMetadata(song.copy(artist = "AC/DC")).queries().first())
    }

    @Test fun tiesAreFinalAndBatchCompletionCannotReplaceKnownFields() {
        val metadata = PlaybackMetadata(song)
        var attempts = 0
        assertNull(metadata.find {
            attempts++
            listOf(other, other.copy(id = "qq:43"))
        })
        assertEquals(1, attempts)
        val partial = other.copy(duration = 0, isrc = "CNABC2400001")
        val unrelated = other.copy(id = "qq:other", title = "别的歌", artist = "")
        val private = other.copy(id = "qq:private", privateCloud = true, duration = 0)
        assertEquals(listOf(other.copy(isrc = partial.isrc)), metadata.complete(listOf(partial, unrelated, private)) { requested ->
            assertEquals(listOf(partial), requested)
            listOf(other, unrelated)
        })
        for (replies in listOf(listOf(other, other), listOf(other.copy(artist = "甲 / 丙")),
            listOf(other.copy(isrc = "CNABC2400002")), listOf(other.copy(privateCloud = true)),
            listOf(other.copy(id = "qq:another")))) {
            assertTrue(metadata.complete(listOf(partial)) { replies }.isEmpty())
        }
        val complete = listOf(other, partial.copy(id = "qq:43"))
        assertEquals(complete, metadata.complete(complete) { error("already identified") })
    }

    @Test fun albumEvidenceAndCreditsAreComparedIndependentlyOfSearchOrder() {
        val album = other.copy(id = "qq:release", album = "海 (专辑版)", duration = 181_000)
        val guest = other.copy(id = "qq:wrong", artist = "甲 / 丙", album = "海")
        val hits = listOf(other, guest, album)
        assertEquals(album, TrackMatch.findCrossPlatform(song, hits))
        assertEquals(album, TrackMatch.findCrossPlatform(song, hits.reversed()))
        val translated = JSONObject("""{"id":"7","title":"离岸","artists":[{"name":"Alpha","aliases":["甲"]},"乙"],
            "durationMs":181000}""").scriptTrack(MusicProvider.QQ)
        assertEquals(translated, TrackMatch.findCrossPlatform(song, listOf(guest, translated)))
        assertNull(TrackMatch.findCrossPlatform(song.copy(title = "离岸 (Live in Berlin)"),
            listOf(other.copy(title = "离岸 - Live in Paris"))))
        assertNull(TrackMatch.findCrossPlatform(song.copy(title = "离岸 (Live)"),
            listOf(other.copy(duration = 182_001))))
    }

    @Test fun titleInAnotherLanguageMatchesOnlyAsTheUniqueAlbumCandidate() {
        // Spotify lists IU's song in English; NetEase registers only the Korean title.
        val target = Track("spotify:unknown-planet", "Unknown Planet", "IU", "Unknown Planet", duration = 225_000)
        val korean = Track("456", "이 별로부터", "IU", "Unknown Planet", duration = 225_800)
        assertEquals(korean, TrackMatch.findCrossPlatform(target, listOf(korean)))
        // Two candidates agreeing on artist, album and duration stay ambiguous.
        assertNull(TrackMatch.findCrossPlatform(target, listOf(korean, korean.copy(id = "457"))))
        // A different album or a duration more than two seconds away is not evidence enough.
        assertNull(TrackMatch.findCrossPlatform(target, listOf(korean.copy(album = "The Winning"))))
        assertNull(TrackMatch.findCrossPlatform(target, listOf(korean.copy(duration = 227_001))))
        // Version labels still have to agree.
        assertNull(TrackMatch.findCrossPlatform(target, listOf(korean.copy(title = "이 별로부터 (Live)"))))
        assertNull(TrackMatch.findCrossPlatform(target, listOf(korean.copy(artist = "태연"))))
        // A conflicting featured performer is a different recording; an
        // omitted credit is still tolerated.
        val duet = target.copy(artist = "IU / Crush")
        assertNull(TrackMatch.findCrossPlatform(duet, listOf(korean.copy(artist = "IU / Zion.T"))))
        assertEquals(korean, TrackMatch.findCrossPlatform(duet, listOf(korean)))
        // Both marked live is not enough: different venues are different
        // performances, the same venue still matches.
        val live = target.copy(title = "Unknown Planet (Live in Berlin)")
        assertNull(TrackMatch.findCrossPlatform(live,
            listOf(korean.copy(title = "이 별로부터 (Live in Paris)"))))
        val berlin = korean.copy(title = "이 별로부터 (Live in Berlin)")
        assertEquals(berlin, TrackMatch.findCrossPlatform(live, listOf(berlin)))
        // A different title in the same script is a different song, not a translation.
        val chinese = Track("123", "晴天", "周杰伦", "叶惠美", duration = 269_000)
        val otherSong = Track("qq:other", "七里香", "周杰伦", "叶惠美", duration = 269_000)
        assertNull(TrackMatch.findCrossPlatform(chinese, listOf(otherSong)))
    }

    @Test fun translatedTitlesMustReferToTheSameMaster() {
        val original = song.copy(title = "Offshore (2011 Remaster)")
        val same = other.copy(title = "离岸 (2011 Remaster)", album = song.album)
        assertEquals(same, TrackMatch.findCrossPlatform(original, listOf(same)))
        for (title in listOf("离岸 (2020 Remaster)", "离岸 (Remastered)", "离岸")) {
            assertNull(title, TrackMatch.findCrossPlatform(original, listOf(same.copy(title = title))))
        }
    }

    @Test fun translatedTitlesCannotTurnStudioTracksIntoLivePerformances() {
        val original = song.copy(title = "Offshore", album = "Harbor")
        val live = other.copy(album = "Harbor (Live)")
        assertNull(TrackMatch.findCrossPlatform(original, listOf(live)))
        assertNull(TrackMatch.findCrossPlatform(live, listOf(original)))
    }

    @Test fun translatedTitlesCannotSwitchBetweenShowEpisodes() {
        val original = song.copy(title = "Offshore", album = "Show (第1期)")
        val same = other.copy(album = original.album)
        assertEquals(same, TrackMatch.findCrossPlatform(original, listOf(same)))
        assertNull(TrackMatch.findCrossPlatform(original, listOf(same.copy(album = "Show (第2期)"))))
    }

    @Test fun completingThePageMustNotHideABetterMatchOrATranslatedTie() {
        val translated = other.copy(album = song.album, title = "Offshore")
        val exact = other.copy(id = "qq:other", album = song.album)
        val metadata = PlaybackMetadata(song)
        fun page(candidate: Track) = metadata.complete(listOf(translated, candidate.copy(duration = 0))) {
            listOf(candidate)
        }
        assertEquals(exact, metadata.best(page(exact)).singleOrNull())
        val another = translated.copy(id = "qq:another")
        assertEquals(setOf(translated, another), metadata.best(page(another)).toSet())
        assertEquals(translated, metadata.best(page(another.copy(duration = 200_000))).singleOrNull())
    }

    @Test fun translatedDetailsMustConfirmTheAlbumAndRecordingCode() {
        val metadata = PlaybackMetadata(song.copy(isrc = "CNABC2400001"))
        val translated = other.copy(title = "Offshore", album = song.album)
        val partial = translated.copy(album = "")
        assertTrue(metadata.best(listOf(partial)).isEmpty())
        assertEquals(listOf(translated), metadata.best(metadata.complete(listOf(partial)) { listOf(translated) }))
        for (hit in listOf(translated.copy(album = "Other"), translated.copy(isrc = "CNABC2400002"),
            translated.copy(opaqueData = """{"cloudId":"private"}"""))) {
            assertTrue(metadata.best(metadata.complete(listOf(partial)) { listOf(hit) }).isEmpty())
        }
        assertEquals(listOf(translated), metadata.best(listOf(translated, translated)))
    }

    @Test fun fallbackSearchNeverSendsPrivateOrUnsafeMetadata() {
        for (album in listOf("", "https://private/track", "Bearer secret", """{"id":"hidden"}""")) {
            val metadata = PlaybackMetadata(song.copy(album = album))
            val queries = mutableListOf<String>()
            assertNull(metadata.find { queries += it; emptyList() })
            assertEquals(metadata.queries(), queries)
        }
        assertNull(PlaybackMetadata(song.copy(privateCloud = true)).find { error("private search") })
    }

    @Test fun artistAlbumFallbackRunsOnlyAfterRegularQueriesMiss() {
        val target = Track("spotify:unknown-planet", "Unknown Planet", "IU", "Unknown Planet", duration = 225_000)
        val korean = Track("456", "이 별로부터", "IU", "Unknown Planet", duration = 225_800)
        val searches = mutableListOf<String>()
        val match = PlaybackMetadata(target).find { query ->
            searches += query
            // The album shares the song title, so the fallback searches the artist alone.
            if (query == "IU") listOf(korean) else emptyList()
        }
        assertEquals(korean, match)
        assertEquals(listOf("Unknown Planet IU", "Unknown Planet", "IU"), searches)

        val albumTarget = target.copy(title = "Dear my crazy soulmate", duration = 156_000)
        val albumHit = korean.copy(title = "친애하는 나의 미친 소울메이트", duration = 156_500)
        searches.clear()
        assertEquals(albumHit, PlaybackMetadata(albumTarget).find { query ->
            searches += query
            if (query == "IU Unknown Planet") listOf(albumHit) else emptyList()
        })
        assertEquals(listOf("Dear my crazy soulmate IU", "Dear my crazy soulmate", "IU Unknown Planet"), searches)

        // A tie on a regular query is final: the broader fallback must not break it.
        searches.clear()
        assertNull(PlaybackMetadata(song).find { query ->
            searches += query
            listOf(other, other.copy(id = "qq:43"))
        })
        assertEquals(1, searches.size)

        // The same holds for translated-title candidates: two of them on a
        // regular query are a tie, so a later page must not eliminate one.
        searches.clear()
        assertNull(PlaybackMetadata(target).find { query ->
            searches += query
            if (query == "Unknown Planet IU") listOf(korean, korean.copy(id = "457"))
            else listOf(korean)
        })
        assertEquals(listOf("Unknown Planet IU"), searches)
    }

    @Test fun privateFieldsCannotBeHiddenByASecondKindOrAnOpaqueWrapper() {
        for (data in listOf("""{"_kind":"song","kind":"local"}""", """{"data":{"cloudId":"private"}}""",
            """{"pluginData":{"_drive":"private"}}""", """{"pc":{"id":"private"}}""", "bad-json")) {
            val hidden = song.copy(opaqueData = data)
            assertFalse(hidden.isPublicRecording())
            assertFalse(hidden.foreignSong().has("data"))
            assertNull(CustomSourceScript.musicInfo(hidden, "wy"))
            assertTrue(PlaybackMetadata(hidden).queries().isEmpty())
            assertNull(TrackMatch.findCrossPlatform(hidden, listOf(other)))
        }
    }

    @Test fun inactiveCatalogCanSupplyOnlyAnUnambiguousSavedPublicId() {
        var library = listOf(other, other.copy(id = "qq:private", privateCloud = true),
            other.copy(id = "qq:file", localUri = "file:///private"), other.copy(id = "qq:https://private/track"))
        val matches = LxCatalogMatches(PlaybackVersionIndex()) { library }
        val target = LxCatalogTarget(song, MusicProvider.QQ)
        assertEquals(other, matches.find(target))
        library = listOf(other, other.copy(id = "qq:second"))
        assertNull(matches.find(target))
        library = emptyList()
        assertNull(matches.find(target))
        assertNull(matches.find(LxCatalogTarget(song.copy(privateCloud = true), MusicProvider.Netease)))
    }

    @Test fun staleSavedIdsAreDiscardedAndTargetErrorsNeverExposePluginText() {
        val provider = MusicProvider.of("catalog-stale")
        val target = LxCatalogTarget(song, provider)
        val matches = LxCatalogMatches(PlaybackVersionIndex()) {
            PlaybackAccounts.accessChanged(provider)
            listOf(other.copy(id = "catalog-stale:id"))
        }
        val stale = assertThrows(LxCatalogFailure::class.java) { matches.find(target) }
        assertEquals(PlaybackFailureKind.Authorization, classifyPlaybackFailure(stale))
        assertTrue(playbackFailureMessage(stale).contains(provider.label))
        val denied = LxCatalogFailure(provider, PluginFailure("permission", "private value"))
        assertFalse(playbackFailureMessage(denied).contains("private"))
        assertTrue(playbackFailureMessage(denied).contains(provider.label))
        val timeout = LxCatalogFailure(provider, PluginFailure("timeout", "untrusted"))
        assertEquals(PlaybackFailureKind.Timeout, classifyPlaybackFailure(timeout))
        assertSame(timeout, assertThrows(LxCatalogFailure::class.java) { runPlatformMatchSearch<Track> { throw timeout } })
    }
}
