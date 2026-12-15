// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

/** Fictional tracks encoded by Coda 575e364's Swift Codable models. */
class HandoffInteropTest {
    private val device = "E764532D-350C-4526-B3C7-F30BB0388942"
    private fun fixture(key: String) = requireNotNull(javaClass.getResource("/handoff/$key.json")).readText()

    @Test fun swiftCheckpointAndPlatformHandlesRoundTrip() {
        val offer = requireNotNull(HandoffCodec.parseOffer(JSONObject(fixture("offer")), device, 65241))
        assertEquals(1763123456125L, offer.updatedAt)
        assertEquals("sample.audio:ABC-700:old", offer.track.id)
        assertEquals("A72", offer.track.artists.single().mid)
        assertEquals("R71", offer.track.albumMid)
        val checkpoint = HandoffCodec.decodeQueue(JSONObject(fixture("queue")), offer)
        val arrangement = checkpoint.arrangement
        val played = arrangement.order.map(arrangement.slots::get)
        assertTrue(arrangement.shuffled)
        assertEquals(QueueRepeat.One, checkpoint.repeat)
        assertEquals(29087L, checkpoint.position)
        assertEquals(listOf("sample.audio:ABC-700:old", "sample.audio:ABC-700:old", "qishui:475", "qq:Mid0001"),
            played.map { it.track.id })
        assertNotEquals(played[0].id, played[1].id)
        assertEquals(played[1].id, checkpoint.currentId)
        assertEquals("Media0001", played.last().track.mediaMid)
        val extra = JSONArray(fixture("songs")).objects().map { requireNotNull(HandoffCodec.readTrack(it)) }
        assertEquals(listOf("149", "kugou:abcdef123", "bodian:783", "qq:m0000007"), extra.map { it.id })
        val records = JSONArray(extra.map(HandoffCodec::trackRecord))
        val encodedQueue = HandoffCodec.encodeQueue(arrangement, offer.account)
        val encodedOffer = HandoffCodec.encodeOffer(offer)
        assertEquals(-40981045517441538L, encodedOffer.getJSONObject("payload").getJSONObject("currentTrack").getLong("id"))
        assertEquals(offer, HandoffCodec.parseOffer(encodedOffer, device, 65241))
        assertEquals(checkpoint, HandoffCodec.decodeQueue(encodedQueue, offer))

        // Optional byte-for-byte artifacts for an independent Swift decoder.
        System.getenv("CODA_HANDOFF_INTEROP_DIR")?.let { directory ->
            val target = File(directory).apply { mkdirs() }
            target.resolve("offer.json").writeText(encodedOffer.toString())
            target.resolve("queue.json").writeText(encodedQueue.toString())
            target.resolve("songs.json").writeText(records.toString())
        }
    }

    @Test fun differentAccountsCannotUseTheSameNumericIdWithoutMatchingBindings() {
        val a = requireNotNull(handoffIdentity(MusicProvider.of("sample.audio"), "user"))
        val b = requireNotNull(handoffIdentity(MusicProvider.of("other.audio"), "user"))
        assertNotEquals(a.binding, b.binding)
        assertEquals(HandoffIdentity(65241, null), handoffIdentity(MusicProvider.Netease, "65241"))
        val raw = JSONObject(fixture("offer"))
        val offer = requireNotNull(HandoffCodec.parseOffer(raw, device, 65241))
        raw.getJSONObject("payload").put("androidAccountBinding", a.binding)
        assertNull(HandoffCodec.parseOffer(raw, device, 65241))
        val queue = JSONObject(fixture("queue")).put("androidAccountBinding", b.binding)
        assertThrows(IOException::class.java) { HandoffCodec.decodeQueue(queue, offer) }
    }

    @Test fun noPrivateResourcesOrArbitraryPluginFieldsCrossTheFolder() {
        val track = Track("sample.audio:public", "Title", "Artist", artwork = "https://example.org/cover?auth=private",
            opaqueData = """{"streamUrl":"https://example.org/private","cookie":"private"}""",
            providerToken = "private", localFilename = "private.mp3")
        assertFalse(HandoffCodec.trackRecord(track).toString().contains("private"))
        for (invalid in listOf(track.copy(localUri = "file:///private"), track.copy(privateCloud = true),
            track.copy(remoteId = "content://private"), track.copy(opaqueData = """{"_kind":"cloud"}"""))) {
            assertThrows(IOException::class.java) { HandoffCodec.trackRecord(invalid) }
        }
        val raw = HandoffCodec.trackRecord(track)
        raw.getJSONObject("platformSong").getJSONObject("pluginData").put("_kind", "cloud")
        assertNull(HandoffCodec.readTrack(raw))
        assertNull(HandoffCodec.readTrack(JSONObject("""{"id":777,"name":"private","pc":{}}""")))
    }

    @Test fun legacyAndMalformedInputs() {
        val raw = JSONObject("""{"id":7,"name":"old","artists":[{"name":"A"}],"album":{"name":"B"},"duration":3578}""")
        assertEquals(Track("7", "old", "A", "B", duration = 3578, artists = listOf(TrackArtist("A"))),
            HandoffCodec.readTrack(raw))
        val offer = requireNotNull(HandoffCodec.parseOffer(JSONObject(fixture("offer")), device, 65241))
        val queue = JSONObject(fixture("queue"))
        queue.getJSONArray("queue").put(0, 0.5)
        assertThrows(IOException::class.java) { HandoffCodec.decodeQueue(queue, offer) }
    }
}
