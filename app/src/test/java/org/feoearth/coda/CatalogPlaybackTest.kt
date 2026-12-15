// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class CatalogPlaybackTest {
    @Test fun catalogOnlyMatchesOtherAudioAndNeverAsksTheCatalogForMedia() {
        val catalog = MusicProvider.of("catalog-only")
        val provider = MusicProvider.QQ
        val track = Track("catalog-only:123", "晴天", "周杰伦", "叶惠美", duration = 240000, sourceId = catalog.sourceId)
        val match = track.copy(id = "qq:456", sourceId = provider.sourceId)
        var requests = 0
        var searches = 0
        fun route(results: List<Track>, automatic: Boolean = true) = PlaybackRouting(
            platformOrder = { listOf(catalog, provider) }, usable = { true },
            permits = { _, _ -> automatic }, lacksAudio = { it == catalog }, versions = PlaybackVersionIndex(),
            lookup = { source, _ -> assertEquals(provider, source); searches++; results },
        ) { origin, preference, _ ->
            requests++
            assertEquals(match, origin.track)
            val audio = OfficialAudio(URI("https://example.org/full.mp3"), AudioQuality.Standard,
                durationMs = track.duration, verification = AudioVerification.Verified)
            ResolvedPlayback(origin, audio, preference = preference)
        }
        fun select(router: PlaybackRouting) = runBlocking {
            router.resolve(track, PlaybackPreference(AudioQuality.Standard, highest = false), alternates = true)
        }
        val denied = assertThrows(PlaybackResolutionFailure::class.java) { select(route(listOf(match), false)) }
        assertTrue(denied.message.orEmpty().contains("自动选源"))
        assertEquals(PlaybackRouteIssue.ManualOnly, denied.routeIssue)
        assertEquals(0, searches)
        val wrongProvider = assertThrows(PlaybackResolutionFailure::class.java) { select(route(listOf(track))) }
        assertEquals(PlaybackRouteIssue.NoRecording, wrongProvider.routeIssue)
        assertThrows(PlaybackResolutionFailure::class.java) { select(route(listOf(match.copy(album = "")))) }
        assertThrows(PlaybackResolutionFailure::class.java) { select(route(listOf(match.copy(title = "晴天 (Live)")))) }
        assertThrows(PlaybackResolutionFailure::class.java) { select(route(listOf(match.copy(title = "另一首歌")))) }
        assertEquals(0, requests)
        val manual = runBlocking {
            route(listOf(match), false).official(track, provider, PlaybackPreference(AudioQuality.Standard, false))
        }
        assertEquals(provider, manual.origin.track.playbackProvider)
        val resolved = select(route(listOf(match)))
        assertTrue(resolved.previousFailures.isEmpty())
        assertEquals(provider, resolved.origin.track.playbackProvider)
        assertEquals(2, requests)
    }

    @Test fun catalogReportsDisabledAbsentAndRealStreamFailureSeparately() {
        val catalog = MusicProvider.of("catalog-only")
        val track = Track("catalog-only:id", "Song", "Artist", "Album", duration = 240000, sourceId = catalog.sourceId)
        val match = track.copy(id = "qq:456", sourceId = MusicProvider.QQ.sourceId)
        var streams = 0
        fun failure(available: Boolean, alternates: Boolean) = assertThrows(PlaybackResolutionFailure::class.java) {
            val routing = PlaybackRouting({ listOf(MusicProvider.QQ) }, { available }, versions = PlaybackVersionIndex(),
                permits = { _, _ -> true }, lacksAudio = { it == catalog }, lookup = { _, _ -> listOf(match) }) { _, _, _ ->
                streams++
                throw java.net.SocketTimeoutException()
            }
            runBlocking { routing.resolve(track, PlaybackPreference(AudioQuality.Standard, false), alternates) }
        }
        assertEquals(PlaybackRouteIssue.NoProvider, failure(false, true).routeIssue)
        assertEquals(PlaybackRouteIssue.CrossPlatformOff, failure(true, false).routeIssue)
        assertEquals(0, streams)
        val timeout = failure(true, true)
        assertNull(timeout.routeIssue)
        assertTrue(timeout.transient)
        assertEquals(1, streams)
    }

    @Test fun manualActionBelongsOnlyToTheCurrentFailedResource() {
        val id = "failed-occurrence"
        PlaybackFailures.set(id, "message", PlaybackRouteIssue.ManualOnly)
        assertEquals(PlaybackRouteIssue.ManualOnly, PlaybackFailures.issue(id, "message"))
        assertNull(PlaybackFailures.issue("other-occurrence", "message"))
        assertNull(PlaybackFailures.issue(id, "other-message"))
        PlaybackFailures.set(id, "message")
        assertNull(PlaybackFailures.issue(id, "message"))
        PlaybackFailures.clear(id)
    }
}
