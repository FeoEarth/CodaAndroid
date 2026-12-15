// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaybackHandoffTest {
    private val catalog = MusicProvider.of("catalog-test")
    private val audio = MusicProvider.of("music-test")
    private val direct = HandoffProvider(true, true, true, false, true, false, "1")
    private val track = Track("catalog-test:song", "Song", "Artist", duration = 180_000)
    private val slots = List(2) { QueueSlot(QueueSlot.newId(), track) }
    private val saved = QueueCheckpoint(QueueArrangement(slots, listOf(1, 0), true), slots[1].id, 5_000, QueueRepeat.All)

    @Test fun catalogOnlyRequiresAnAllowedMatchingRoute() {
        val providers = mapOf(catalog to direct.copy(audio = false, catalogOnly = true), audio to direct)
        val available = HandoffSources(providers, PlaybackSourceMode.Official, true, emptyList())
        available.validate(saved)
        assertThrows(IOException::class.java) { available.copy(alternates = false).validate(saved) }
        assertThrows(IOException::class.java) { available.copy(mode = PlaybackSourceMode.ThirdParty).validate(saved) }
        assertThrows(IOException::class.java) { available.copy(platforms = providers - catalog).validate(saved) }
        assertThrows(IOException::class.java) {
            available.copy(platforms = providers + (audio to direct.copy(automatic = false))).validate(saved)
        }
    }

    @Test fun invalidNonCurrentOccurrenceMustFailBeforeInstallation() {
        val available = HandoffSources(mapOf(catalog to direct), PlaybackSourceMode.Official, false, emptyList())
        available.validate(saved)
        for (bad in listOf(slots[0].copy(track = track.copy(localUri = "content://other")),
            slots[0].copy(track = track.copy(privateCloud = true)), slots[0].copy(intent = PlaybackIntent.Download),
            slots[1])) {
            assertThrows(IOException::class.java) {
                available.validate(saved.copy(arrangement = saved.arrangement.copy(slots = listOf(bad, slots[1]))))
            }
        }
    }
}
