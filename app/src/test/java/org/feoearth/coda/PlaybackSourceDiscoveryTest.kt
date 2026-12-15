package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSourceDiscoveryTest {
    private fun available(
        request: AudioQuality? = AudioQuality.Lossless,
        actual: AudioQuality = request ?: AudioQuality.Lossless,
    ): PlaybackSourceOption {
        val token = when (request) {
            AudioQuality.Standard -> "128k"
            AudioQuality.Higher, AudioQuality.Extra -> "320k"
            AudioQuality.Lossless -> "flac"
            AudioQuality.HiRes -> "flac24bit"
            else -> null
        }
        return PlaybackSourceOption(
            "音源 A", PlaybackSelection.Script("source-a", MusicProvider.QQ, request, token),
            facts = PlaybackResourceFacts(
                platform = MusicProvider.QQ,
                scriptId = "source-a",
                quality = DetectedQuality(actual),
                mime = "audio/flac",
                bytes = 1_000L,
                responseMs = 4L,
                sourceId = "source-a",
                sourcePlatform = "tx",
                requestedQuality = request,
                requestedToken = token,
                verifiedQuality = actual,
            ),
            requestedQuality = request,
        )
    }

    @Test fun perTierProbeIdentitySeparatesTokensAndPickerGenerations() {
        fun key(token: String, generation: Long = 7L) = playbackSourceProbeKey("item-1", false,
            PlaybackSelection.Script("source-a", MusicProvider.QQ, token = token),
            false, null, generation)
        assertNotEquals(key("tier-0"), key("tier-16"))
        assertNotEquals(key("tier-16"), key("tier-16", 8L))
        assertEquals(key("tier-16"), key("tier-16"))
    }

    @Test fun everyDeclaredTokenIsAddressableWithoutPagingOrQuerying() {
        val tokens = CustomSourceScript.declaredTokens(List(37) { "service-tier-$it" })
        val source = CustomAudioSource("source-a", "Custom", null, enabled = true,
            capabilities = mapOf("tx" to tokens))
        val rows = customTierRows(Track("qq:1", "title", "artist"), listOf(source), listOf(MusicProvider.QQ))
        assertEquals(37, rows.size)
        assertEquals(tokens, rows.map { (it.selection as PlaybackSelection.Script).token })
        assertTrue(rows.all { it.canQuery && it.facts == null })
        assertNull(bestPlaybackSource(rows))
    }

    @Test fun mergingAContinuationPageKeepsEarlierVerifiedResources() {
        val generation = PlaybackSourceGeneration("track-a", 12)
        val firstPage = PlaybackSourceQueryTree.seed(generation,
            listOf(available(request = AudioQuality.Lossless)), listOf(MusicProvider.QQ))

        val merged = firstPage.mergeRows(generation, "source-a", MusicProvider.QQ,
            listOf(available(request = AudioQuality.HiRes)))
        val rows = merged.platform("source-a", MusicProvider.QQ)!!.rows
        assertEquals(setOf(AudioQuality.Lossless, AudioQuality.HiRes),
            rows.mapNotNull { it.option.facts?.verifiedQuality }.toSet())
        assertTrue(rows.all { it.option.state == PlaybackSourceState.Available })
    }

    @Test fun unavailableTierRemainsVisibleAndCanBeRetriedExplicitly() {
        val generation = PlaybackSourceGeneration("track-a", 13)
        val failure = PlaybackSourceOption(
            "音源 A", PlaybackSelection.Script("source-a", MusicProvider.QQ),
            error = "暂无可核验的自定义整曲", state = PlaybackSourceState.NoMatch,
        )
        val tree = PlaybackSourceQueryTree.seed(generation, listOf(failure), listOf(MusicProvider.QQ))
        assertEquals("不可用", tree.options().single().statusLabel())
        assertTrue(tree.options().single().canQuery)
        assertFalse(tree.canQueryRemaining())
        assertNull(bestPlaybackSource(tree.options()))
    }

    @Test fun unknownDiscoveryTokenKeepsRequestQualityNullAndParsedActualQuality() {
        val token = "future-format-9"
        val requestQuality = CustomSourceScript.qualityOf(token)
        assertNull(requestQuality)

        val lowerLayerFacts = requireNotNull(available(AudioQuality.Standard, AudioQuality.HiRes).facts)
            .copy(requestedQuality = AudioQuality.Standard, requestedToken = token,
                verifiedQuality = AudioQuality.Standard)
        val option = playbackSourceDiscoveryOption(
            title = "音源 A", scriptId = "source-a", provider = MusicProvider.QQ,
            requestedToken = token, requestedQuality = requestQuality, actualQuality = AudioQuality.HiRes,
            facts = lowerLayerFacts,
        )
        val selection = option.selection as PlaybackSelection.Script

        assertEquals(token, selection.token)
        assertEquals(AudioQuality.HiRes, selection.quality)
        assertTrue(selection.resourceDiscovery)
        assertNull(option.requestedQuality)
        assertNull(option.facts?.requestedQuality)
        assertEquals(AudioQuality.HiRes, option.facts?.verifiedQuality)
        assertEquals(AudioQuality.HiRes, option.facts?.quality?.quality)
    }

    @Test fun bestResourceAtTheSameVerifiedQualityFollowsActualSpecificationOrder() {
        fun resource(mime: String, sampleRate: Int, bitDepth: Int, channels: Int, bitrate: Int): PlaybackSourceOption {
            val option = available()
            val facts = requireNotNull(option.facts)
            return option.copy(facts = facts.copy(
                mime = mime,
                quality = requireNotNull(facts.quality).copy(
                    mime = mime, sampleRate = sampleRate, bitDepth = bitDepth, channels = channels, bitrate = bitrate,
                ),
                sampleRate = sampleRate, bitDepth = bitDepth, channels = channels,
            ))
        }

        val highSampleRate = resource("audio/flac", 192_000, 16, 2, 4_608)
        val highBitDepth = resource("audio/flac", 96_000, 24, 2, 4_608)
        val lowerBitDepth = resource("audio/flac", 96_000, 16, 8, 9_216)
        val highChannels = resource("audio/flac", 96_000, 24, 8, 4_608)
        val highBitrate = resource("audio/flac", 96_000, 24, 2, 9_216)
        val earlierMime = resource("audio/alac", 48_000, 16, 2, 1_411)
        val sameSpecFlac = resource("audio/flac", 48_000, 16, 2, 1_411)

        assertSame(highSampleRate, bestPlaybackSource(listOf(highSampleRate, earlierMime)))
        assertSame(highSampleRate, bestPlaybackSource(listOf(highSampleRate, highBitDepth)))
        assertSame(highBitDepth, bestPlaybackSource(listOf(highBitDepth, lowerBitDepth)))
        assertSame(highChannels, bestPlaybackSource(listOf(highChannels, highBitrate)))
        assertSame(highBitrate, bestPlaybackSource(listOf(highBitrate,
            resource("audio/flac", 96_000, 24, 2, 4_608))))
        assertSame(earlierMime, bestPlaybackSource(listOf(sameSpecFlac, earlierMime)))
    }

}
