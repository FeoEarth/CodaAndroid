// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlatformRetirementTest {
    @Test fun legacyDecodersAndLxAreIndependentOfPlatformRegistration() {
        val directory = PlatformDirectory()
        assertTrue(directory.order.isEmpty())
        assertTrue(directory.searchProviders.isEmpty())
        for ((platform, id) in mapOf("netease" to "42", "qq" to "qq:x", "bodian" to "bodian:42",
            "qishui" to "qishui:42", "kugou" to "kugou:hash", "extra" to "extra:007")) {
            val provider = MusicProvider.of(platform)
            assertEquals(provider, Track(id, "Song", "Singer").playbackProvider)
            assertTrue(PlatformRegistry.adapter(provider) is PlaceholderPlatformAdapter)
            assertTrue(PlatformCapability.entries.none { MusicPlatformCapabilities.supports(provider, it) })
            assertNull(OfflineScope.activeFor(provider))
            assertFalse(directory.hasLibrary(listOf(SavedMusicAccount(provider, "42", "user", null, true))))
        }
        assertEquals(setOf("wy", "tx", "kg"), CustomSourceScript.platformProviders.map(CustomSourceScript::platform).toSet())
    }

    @Test fun missingOwnerCannotBeReplacedByAnUnrelatedPlatform() = runBlocking {
        val song = Track("missing:007", "Song", "Singer", duration = 200000)
        val routing = fixtureRouting({ listOf(MusicProvider.QQ) }, { it == MusicProvider.QQ },
            lookup = { _, _ -> error("unexpected cross-platform lookup") }) { _, _, _ -> error("unexpected resolution") }
        for (mode in PlaybackSourceMode.entries) {
            val failure = runCatching {
                routing.resolve(song, PlaybackPreference(AudioQuality.Standard, false, sourceMode = mode), alternates = true)
            }.exceptionOrNull()
            assertTrue(failure is TrackUnavailable || failure is PlaybackResolutionFailure)
        }
    }

    @Test fun detachedIdentityKeepsOpaqueDataAndCompletedFilesWithoutGivingNetworkAuthority() {
        val provider = MusicProvider.of("extra")
        val song = JSONObject("""{"id":"00000018446744073709551617","title":"Song","data":{"items":[1,{"a":"b"}]}}""")
            .scriptTrack(provider)
        val restored = Track.fromJson(JSONObject(song.toJson().toString()))
        assertEquals("00000018446744073709551617", restored.contentIdentity.remoteId)
        assertEquals("b", restored.scriptSong().getJSONObject("data").getJSONArray("items").getJSONObject(1).getString("a"))
        for (scope in listOf("42", "qq-42", "kugou-42", "qishui-42", "bodian-42", OfflineScope.forAccount(provider, "42")))
            assertTrue(OfflineScope.isPlatformFile(scope))
        assertFalse(OfflineScope.isPlatformFile("qq-../42"))
        assertNull(OfflineScope.activeFor(provider))
    }
}
