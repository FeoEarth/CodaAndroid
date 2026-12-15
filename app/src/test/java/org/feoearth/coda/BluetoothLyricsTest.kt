// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.AudioDeviceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BluetoothLyricsTest {
    @get:Rule val folder = TemporaryFolder()

    private val profile = BluetoothLyricProfile()
    private val lyrics = LyricDocument(listOf(
        LyricLine(1000, "原文", "译文", "reading", duration = 1500,
            syllables = listOf(LyricSyllable(1000, 500, "原"), LyricSyllable(1500, 1000, "文"))),
        LyricLine(2500, "第二行", duration = 1000),
        LyricLine(3500, "……", duration = 4000),
        LyricLine(7500, "末行", duration = 500),
    ))
    private val timeline = BluetoothLyricTimeline(lyrics)
    private val track = Track("123", "歌名", "歌手", duration = 9000)
    private val selected = LyricSelection(LyricSource.Netease, track, lyrics,
        LyricMatch(100.0, LyricConfidence.Direct), LyricQuality.evaluate(lyrics, track.duration))

    @Test fun profilesUseSaltedDeviceKeysAndGlobalOffWins() {
        fun device(address: String?, salt: String = "instance", id: Int = 17) =
            requireNotNull(bluetoothLyricDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, id, "private device", address, salt))
        val hardware = "AB:CD:01:02:03:AF"
        val a = device(hardware)
        val b = device("AB:CD:01:02:03:AE")
        assertEquals(a.key, device(hardware.lowercase(), id = 23).key)
        assertNotEquals(a.key, device(hardware, "other-phone").key)
        assertNotEquals(a.key, b.key)
        assertTrue(a.persistent)
        val temporary = device("02:00:00:00:00:00")
        assertFalse(temporary.persistent)
        assertFalse(device(null).persistent)
        assertNotEquals(temporary.key, device(null, id = 18).key)
        assertNull(bluetoothLyricDevice(AudioDeviceInfo.TYPE_USB_HEADSET, 3, "same", hardware, "instance"))
        assertNull(bluetoothLyricDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 3, "same", hardware, "instance"))
        val configured = profile.copy(display = BluetoothLyricDisplay.Artist,
            content = BluetoothLyricContent.OriginalTranslation, offsetMs = -550)
        val prefs = BluetoothLyricSettings(defaults = profile.copy(offsetMs = 100),
            devices = mapOf(a.key to configured, b.key to profile.copy(enabled = false), temporary.key to profile))
        assertNull(prefs.active(a))
        val enabled = prefs.copy(enabled = true)
        assertNull(enabled.active(null))
        assertEquals(configured, enabled.active(a))
        assertNull(enabled.active(b))
        assertEquals(profile.copy(offsetMs = 100), enabled.active(device("AB:CD:01:02:03:FF")))
        val encoded = BluetoothLyricCodec.encode(enabled)
        assertFalse(encoded.contains(hardware) || encoded.contains("private device") || encoded.contains(temporary.key))
        assertEquals(enabled.copy(devices = enabled.devices - temporary.key), BluetoothLyricCodec.decode(encoded))
        assertEquals(BluetoothLyricSettings(), BluetoothLyricCodec.decode("broken"))
    }

    @Test fun wordsAreNotUpdatesAndAuthoredEndRestoresNormalMetadata() {
        fun frame(at: Long, speed: Float = 1f) = timeline.frame("a", at, speed, 0, profile)
        assertNull(frame(0).overlay)
        assertEquals(500L, frame(0, 2f).nextMs)
        assertEquals(1500L, frame(1000).nextMs)
        assertEquals(frame(1000).overlay, frame(1999).overlay)
        assertEquals("第二行", frame(2500).overlay?.first)
        assertEquals("…", frame(3500).overlay?.first)
        assertEquals("…", frame(7499).overlay?.first)
        assertEquals("末行", frame(7500).overlay?.first)
        assertEquals(BluetoothLyricFrame(null, null), frame(8000))
        assertEquals(BluetoothLyricFrame(null, null), frame(1100, 0f))
        assertNull(BluetoothLyricTimeline(lyrics.copy(instrumental = true)).frame("a", 1200, 1f, 0, profile).overlay)
        assertNull(BluetoothLyricTimeline(LyricDocument(plain = "无时间轴")).frame("a", 1200, 1f, 0, profile).overlay)
    }

    @Test fun offsetsAddToThePhoneClockAndSeekingRecomputesBothLines() {
        val device = profile.copy(offsetMs = 400)
        fun overlay(content: BluetoothLyricContent, at: Long = 750) =
            timeline.frame("a", at, 1f, -150, device.copy(content = content)).overlay
        assertEquals("译文", overlay(BluetoothLyricContent.Translation)?.first)
        assertEquals("reading", overlay(BluetoothLyricContent.Romanization)?.first)
        assertEquals("reading", overlay(BluetoothLyricContent.OriginalRomanization)?.second)
        assertEquals("译文", overlay(BluetoothLyricContent.OriginalTranslation)?.second)
        assertEquals("第二行", overlay(BluetoothLyricContent.OriginalNext)?.second)
        assertEquals("第二行", overlay(BluetoothLyricContent.Translation, 2600)?.first)
        assertNull(overlay(BluetoothLyricContent.OriginalNext, 2600)?.second)
        assertNull(overlay(BluetoothLyricContent.Original, 749))
        val plain = BluetoothLyricTimeline(LyricDocument(listOf(LyricLine(1000, "普通行"))))
        assertEquals("普通行", plain.frame("a", 800, 1f, 0, profile).overlay?.first)
    }

    @Test fun deduplicationRateLimitAndRestoreDoNotReplayOldFrames() {
        val changes = mutableListOf<BluetoothLyricOverlay?>()
        val publisher = BluetoothLyricPublisher { changes.add(it) }
        val first = timeline.frame("a", 1100, 1f, 0, profile)
        val second = timeline.frame("a", 2700, 1f, 0, profile)
        val last = timeline.frame("a", 7600, 1f, 0, profile)
        publisher.update(first, 1000)
        publisher.update(first, 1080)
        assertEquals(150L, publisher.update(second, 1100))
        publisher.update(last, 1250)
        publisher.update(second, 1350)
        publisher.reset()
        publisher.reset()
        assertEquals(listOf("原文", "末行", null), changes.map { it?.first })
        val next = timeline.frame("b", 1100, 1f, 0, profile)
        publisher.update(next, 1351)
        assertEquals("b", changes.last()?.resource)
    }

    @Test fun displayBoundsDoNotSplitSurrogatesOrIncludeNullCharacters() {
        val row = LyricLine(0, "x\u0000y" + "a".repeat(124) + "🌙")
        val timeline = BluetoothLyricTimeline(LyricDocument(listOf(row)))
        val text = "x y" + "a".repeat(124)
        assertEquals(text + "🌙", timeline.frame("a", 0, 1f, 0, profile).overlay?.first)
        assertEquals(text, timeline.frame("a", 0, 1f, 0, profile.copy(lyricLimit = 127)).overlay?.first)
    }

    @Test fun passiveReaderDoesNotWriteTouchEvictOrRepairCaches() {
        val root = folder.newFolder()
        val writable = LyricCache(root)
        val reader = LyricCache(root, readOnly = true)
        writable.write("k", selected, 1L)
        val file = File(root, "matches-v3").listFiles()!!.single()
        file.setLastModified(1000)
        val timestamp = file.lastModified()
        assertEquals(lyrics, reader.read("k")?.selection?.document)
        assertEquals(timestamp, file.lastModified())
        reader.write("k", selected, 2L)
        reader.keepImport("id", lyrics)
        reader.clearOnlineMatches()
        assertEquals(1L, reader.read("k")?.savedAt)
        assertNull(reader.imported("id"))
        file.writeText("bad")
        assertNull(reader.read("k"))
        assertTrue(file.exists())
        val offline = OfflineMetadataStore(folder.newFolder())
        offline.saveLyrics(track.id, selected)
        val cached = File(offline.rootDir, "lyrics").listFiles()!!.single()
        cached.writeText("bad")
        assertNull(offline.peekLyrics(track.id))
        assertTrue(cached.exists())
        assertNull(offline.readLyrics(track.id))
        assertFalse(cached.exists())
    }

    @Test fun foregroundChoiceCancelsFallbackAndWrongRecordingCannotPublish() = runBlocking {
        val owner = Any()
        val request = LyricRequest(track)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val fallback = object : LyricResolver {
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        try {
            withTimeout(5000L) {
                val result = async { bluetoothLyricDocuments(request) { fallback }.first() }
                val wrong = LyricRequest(track.copy(id = "qq:other"))
                PlaybackLyricDocuments.publish(owner, wrong, LyricsState(selection = selected.copy(document = LyricDocument())))
                started.await()
                PlaybackLyricDocuments.publish(owner, request, LyricsState(selection = selected))
                assertSame(lyrics, result.await())
                cancelled.await()
            }
            Unit
        } finally {
            PlaybackLyricDocuments.release(owner)
        }
    }
}
