// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import org.junit.Assert.*
import org.junit.Test

class RecordingMatchTest {
    private val source = Track("101", "晴天", "周杰伦", "叶惠美", duration = 269_000)
    private val target = source.copy(id = "qq:abc", sourceId = "qq", remoteId = "abc", duration = 269_500)
    private val isrc = "TWABC2300123"
    private fun resolve(vararg hits: Track, original: Track = source) =
        Resolution(RecordingMatcher.rank(original, hits.toList(), MusicProvider.QQ))

    @Test fun recordingEvidenceBeatsSearchOrderAndNeverBreaksATieByRank() {
        val live = target.copy(id = "qq:live", title = "晴天 (Live)")
        assertEquals(target, resolve(live, target).choice)
        assertNull(resolve(live).choice)
        assertNull(resolve(target.copy(album = "精选")).choice)
        assertNull(resolve(target, target.copy(id = "qq:xyz", remoteId = "xyz")).choice)
        assertEquals(Confidence.Recording, resolve(target, target).automatic?.confidence)
    }

    @Test fun isrcDoesNotOverrideAnIncompatibleRecording() {
        val original = source.copy(isrc = isrc)
        val hit = target.copy(album = "精选", isrc = "TW-ABC-23-00123")
        assertEquals(Confidence.Isrc, resolve(hit, original = original).automatic?.confidence)
        for (wrong in listOf(hit.copy(isrc = "TWABC2300124"), hit.copy(title = "晴天 (伴奏)"),
            hit.copy(artist = "其他歌手"), hit.copy(duration = 0), hit.copy(duration = 280_000))) {
            assertNull(resolve(wrong, original = original).choice)
        }
    }

    @Test fun rejectsWrongProvidersPrivateMediaWeakMetadataAndMissingWriteIdentifiers() {
        assertTrue(resolve(source, target.copy(id = "qishui:5"), target.copy(privateCloud = true),
            target.copy(localUri = "file://secret"), target.copy(remoteId = null)).suggestions.isEmpty())
        assertNull(resolve(target.copy(artist = "周杰伦 / 另一位歌手")).choice)
        assertNull(resolve(target.copy(title = "晴天 (Remix)")).choice)
        assertNull(resolve(target.copy(duration = 0)).choice)
    }

    @Test fun rateLimitSurvivesAnotherActionAndDoesNotBlockUnrelatedPlatforms() {
        var time = 0L
        val pacer = TransferPacer({ time }, { time += it })
        pacer.await(MusicProvider.QQ)
        pacer.await(MusicProvider.QQ, write = true)
        assertEquals(700L, time)
        pacer.await(MusicProvider.QQ)
        assertEquals(2200L, time)
        assertEquals(60_000L, MusicRateLimit(null).waitMs)
        assertEquals(120_000L, MusicRateLimit("Thu, 01 Jan 1970 00:02:00 GMT", now = 0).waitMs)
        pacer.limit(MusicProvider.QQ, MusicRateLimit("120").waitMs)
        pacer.limit(MusicProvider.QQ)
        assertThrows(TransferProblem::class.java) { pacer.await(MusicProvider.QQ) }
        pacer.await(MusicProvider.Netease)
        time += 60_000
        assertThrows(TransferProblem::class.java) { pacer.await(MusicProvider.QQ) }
        time += 60_000
        pacer.await(MusicProvider.QQ)
    }
}
