// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class PlaybackGoalTest {
    @Test fun firstAnswerAtGoalSurvivesDrainingLaterBetterAnswers() = runBlocking {
        val result = racePlaybackBest(
            listOf("first", "later"), 100, 500,
            comparator = compareByDescending<Int> { it },
            acceptable = { it >= 2 },
            settleOnFirstAcceptable = true,
        ) { if (it == "first") 2 else 3 }
        assertEquals("first" to 2, result.choice)
    }

    @Test fun explicitMasterHighestAndSpatialHaveDistinctGoals() {
        val master = PlaybackPreference(AudioQuality.Master, highest = false)
        val highest = master.copy(highest = true)
        val spatial = highest.copy(preferSpatialAudio = true)
        assertEquals(6_000L, master.comparisonWindowMs(700))
        assertEquals(6_000L, highest.comparisonWindowMs(700))
        assertEquals(3_000L, spatial.comparisonWindowMs(700))
        assertFalse(playbackQualityTargetSatisfied(master, AudioQuality.HiRes))
        assertTrue(playbackQualityTargetSatisfied(master, AudioQuality.Master))
        assertFalse(playbackQualityTargetSatisfied(highest, AudioQuality.Lossless))
        assertTrue(playbackQualityTargetSatisfied(highest, AudioQuality.HiRes))
        assertFalse(playbackQualityTargetSatisfied(spatial, AudioQuality.Master))
        assertTrue(playbackQualityTargetSatisfied(spatial, AudioQuality.Spatial))
    }

    @Test fun accountOrderCannotOverrideOwnPlatformOrSpendQuotaAfterGoal() = runBlocking {
        val song = Track("qq:one", "晴天", "周杰伦", duration = 240_000)
        val other = song.copy(id = "123")
        val index = PlaybackVersionIndex().apply { remember(song, listOf(other)) }
        val platforms = listOf(MusicProvider.Netease, MusicProvider.QQ)
        val custom = CustomAudioSource("charged", "收费", null, enabled = true,
            capabilities = mapOf("tx" to listOf("flac")))
        for (order in listOf(platforms, platforms.reversed())) {
            val attempts = mutableListOf<PlaybackOrigin>()
            val routing = fixtureRouting({ order }, { true }, customSources = { listOf(custom) },
                versions = index, io = Dispatchers.Unconfined) { origin, preference, _ ->
                attempts.add(origin)
                ResolvedPlayback(origin, OfficialAudio(URI("https://audio.example/test.flac"), AudioQuality.HiRes,
                    verification = AudioVerification.Verified, durationMs = song.duration), preference = preference)
            }
            val result = routing.resolve(song, PlaybackPreference(AudioQuality.Standard, highest = true), alternates = true)
            assertEquals(song.id, result.origin.track.id)
            assertTrue(attempts.none { it.scriptId != null })
        }
    }

    @Test fun platformTiersAllowDirectSelectionButCustomTiersRemainQueryFirst() {
        val platform = PlaybackSourceOption("QQ", PlaybackSelection.Platform(MusicProvider.QQ, AudioQuality.Lossless),
            state = PlaybackSourceState.Unqueried, requestedQuality = AudioQuality.Lossless)
        assertTrue(platform.directPlatformChoice())
        assertFalse(platform.copy(state = PlaybackSourceState.AuthorizationRequired).directPlatformChoice())
        assertFalse(platform.copy(selection = PlaybackSelection.Script("metered", MusicProvider.QQ,
            AudioQuality.Lossless, "flac")).directPlatformChoice())
    }
}
