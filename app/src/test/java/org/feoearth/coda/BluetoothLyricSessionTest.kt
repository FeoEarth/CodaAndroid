// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaMetadata
import android.media.session.MediaController
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [PlatformController::class])
@androidx.annotation.OptIn(UnstableApi::class)
class BluetoothLyricSessionTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun output(type: Int, id: Int, address: String = ""): AudioDeviceInfo {
        val device = AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        val port = ReflectionHelpers.getField<Any>(device, "mPort")
        ReflectionHelpers.setField(port, "mRole", 2) // AudioPort.ROLE_SINK
        ReflectionHelpers.setField(port, "mAddress", address)
        ReflectionHelpers.setField(port, "mName", "Device")
        ReflectionHelpers.setField(port, "mChannelMasks", intArrayOf(AudioFormat.CHANNEL_OUT_STEREO))
        ReflectionHelpers.setField(port, "mChannelIndexMasks", intArrayOf())
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(port, "mHandle"), "mId", id)
        return device
    }

    @Test
    @Config(sdk = [26, 35])
    fun onlyThePrimaryTrackAndItsCurrentSingleRouteCanEnableLyrics() {
        BluetoothLyrics.attach(app)
        idleUntil { BluetoothLyrics.loaded.value }
        val bt = output(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 1, "12:34:56:78:AB:CD")
        val wired = output(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, 2)
        val main = shadowOf(Looper.getMainLooper())
        val manager = shadowOf(app.getSystemService(AudioManager::class.java))
        val monitor = PlaybackRouteMonitor(app, Handler(Looper.getMainLooper()))
        val audio = AudioTrack.Builder().setAudioFormat(AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setSampleRate(44100)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()).setBufferSizeInBytes(8192).build()
        val bus = MixBus().apply { primary = false }
        try {
            manager.addOutputDevice(bt, true)
            ShadowAudioTrack.setRoutedDevice(bt)
            monitor.observe(audio, bus)
            main.idle()
            assertNull(BluetoothLyrics.route.value)
            bus.primary = true
            monitor.promote(bus)
            main.idle()
            val first = requireNotNull(BluetoothLyrics.route.value)
            assertEquals(Build.VERSION.SDK_INT >= 28, first.persistent)
            manager.removeOutputDevice(bt, true)
            main.idle()
            monitor.refresh()
            assertNull("stale AudioTrack route after device removal", BluetoothLyrics.route.value)
            manager.addOutputDevice(bt, true)
            main.idle()
            assertEquals(first, BluetoothLyrics.route.value)
            ShadowAudioTrack.setRoutedDevice(null)
            main.idle()
            // PlaybackOutput can still report the last known device for the picker.
            assertNull(BluetoothLyrics.route.value)
            ShadowAudioTrack.setRoutedDevice(bt)
            main.idle()
            assertEquals(first, BluetoothLyrics.route.value)
            ShadowAudioTrack.setRoutedDevice(wired)
            main.idle()
            assertNull(BluetoothLyrics.route.value)
        } finally {
            monitor.close()
            manager.removeOutputDevice(bt, false)
            audio.release()
            ShadowAudioTrack.setRoutedDevice(null)
        }
    }

    @Test fun actualPlatformSessionRestoresOnPauseRouteLossSettingsAndTrackChange() {
        LegacySessionRelay(Process.SYSTEM_UID).install(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val prefs = app.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE)
        val player = ExoPlayer.Builder(app).build()
        val store = PlaybackQueueStore(prefs)
        val queue = PlaybackQueueController(player, store)
        val session = MediaSession.Builder(app, queue.sessionPlayer).setId(UUID.randomUUID().toString()).build()
        val controller = MediaController(app, session.platformToken)
        val track = Track("local:7", "真实歌名", "歌手", localUri = "content://local/7", duration = 30_000L)
        val slots = listOf(track, track.copy(id = "local:8", title = "下一首", localUri = "content://local/8"))
            .map { QueueSlot(QueueSlot.newId(), it) }
        val saved = QueueCheckpoint(QueueArrangement(slots, listOf(0, 1), false), slots[0].id, 1500L, QueueRepeat.Off)
        val items = slots.map { it.toMediaItem() }
        val doc = LyricDocument(listOf(LyricLine(0, "…"), LyricLine(1000, "第一行", "first", duration = 1200),
            LyricLine(4000, "第二行", "second"),
            LyricLine(9000, "……"), LyricLine(15000, "第三行")))
        val selected = LyricSelection(LyricSource.Embedded, null, doc,
            LyricMatch(100.0, LyricConfidence.Direct), LyricQuality.evaluate(doc, track.duration))
        val owner = Any()
        val autoOwner = Any()
        val bt = output(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 12, "12:34:56:78:AB:CD")
        val newBt = output(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 15)
        val speaker = output(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 16)
        val main = shadowOf(Looper.getMainLooper())
        // No audio hardware in Robolectric. Supply just the sink position and playing flag,
        // retaining the real Media3 current item, timeline, queue and platform session.
        val source = object : ForwardingPlayer(player) {
            var playing = true
            var at = 1500L
            override fun isPlaying() = playing
            override fun getContentPosition() = at
        }
        val bridge = BluetoothLyricController(app, prefs, scope, { source }, queue::displayBluetoothLyric)
        fun notify(event: Int) = bridge.onEvents(Player.Events(FlagSet.Builder().add(event).build()))
        fun title() = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        fun artist() = controller.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        fun waitTitle(expected: String) = idleUntil { title() == expected }
        try {
            queue.applyPreparedRestore(PreparedPlaybackQueueRestore(saved, items))
            PlaybackLyricDocuments.publish(owner, LyricRequest(track), LyricsState(selection = selected))
            idleUntil { BluetoothLyrics.loaded.value }
            BluetoothLyrics.update { BluetoothLyricSettings() }
            BluetoothLyrics.routedTo(listOf(bt))
            waitTitle(track.title)
            val firstKey = requireNotNull(BluetoothLyrics.route.value).key
            val profile = BluetoothLyricProfile(content = BluetoothLyricContent.OriginalTranslation,
                display = BluetoothLyricDisplay.TitleArtist)
            BluetoothLyrics.update { it.copy(enabled = true, devices = mapOf(firstKey to profile)) }
            waitTitle("第一行")
            assertEquals("first", artist())
            source.at = 100
            notify(Player.EVENT_POSITION_DISCONTINUITY)
            main.idleFor(260, TimeUnit.MILLISECONDS)
            assertEquals(track.title, title())
            assertEquals(track.artist, artist())
            source.at = 1500
            notify(Player.EVENT_POSITION_DISCONTINUITY)
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("第一行")
            assertEquals("first", artist())
            assertEquals(track.title, player.currentMediaItem?.mediaMetadata?.title)
            assertEquals(track.title, session.player.currentMediaItem?.mediaMetadata?.title)
            assertEquals(items.first().playbackResourceId(), session.player.currentMediaItem?.playbackResourceId())
            assertEquals(saved, queue.capture())
            assertSame(items.first(), player.currentMediaItem)
            val limited = profile.copy(display = BluetoothLyricDisplay.Artist,
                content = BluetoothLyricContent.Original, titleLimit = 2, artistLimit = 1, lyricLimit = 2)
            BluetoothLyrics.update { it.copy(devices = mapOf(firstKey to limited)) }
            main.idleFor(260, TimeUnit.MILLISECONDS)
            idleUntil { title() == "真实" && artist() == "第一" }
            AndroidAutoSettings.updateConnection(autoOwner, true)
            idleUntil { title() == track.title && artist() == track.artist }
            BluetoothLyrics.update { it.copy(devices = mapOf(firstKey to profile)) }
            main.idleFor(500, TimeUnit.MILLISECONDS)
            assertEquals(track.title, title())
            assertEquals(track.artist, artist())
            AndroidAutoSettings.updateConnection(autoOwner, false)
            idleUntil { title() == "第一行" && artist() == "first" }
            assertEquals(saved, queue.capture())
            source.at = 2750
            notify(Player.EVENT_POSITION_DISCONTINUITY)
            main.idleFor(300, TimeUnit.MILLISECONDS)
            assertEquals("第一行", title())
            assertEquals("first", artist())
            source.at = 4100
            notify(Player.EVENT_POSITION_DISCONTINUITY)
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("第二行")
            assertEquals("second", artist())
            source.playing = false
            notify(Player.EVENT_IS_PLAYING_CHANGED)
            waitTitle(track.title)
            assertEquals(track.artist, artist())
            source.playing = true
            notify(Player.EVENT_IS_PLAYING_CHANGED)
            waitTitle("第二行")
            prefs.edit().putLong("lyric-offset:${track.id}", 5500L).apply()
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("…")
            assertEquals(track.artist, artist())
            BluetoothLyrics.update { it.copy(devices = mapOf(firstKey to profile.copy(artistLimit = 1))) }
            main.idleFor(260, TimeUnit.MILLISECONDS)
            assertEquals("…", title())
            assertEquals("歌", artist())
            BluetoothLyrics.update { it.copy(devices = mapOf(firstKey to
                profile.copy(interlude = BluetoothLyricInterlude.PreviousLine))) }
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("第二行")
            assertEquals("second", artist())
            assertEquals(saved, queue.capture())
            BluetoothLyrics.update { it.copy(devices = mapOf(firstKey to profile)) }
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("…")
            assertEquals(track.artist, artist())
            prefs.edit().remove("lyric-offset:${track.id}").apply()
            main.idleFor(260, TimeUnit.MILLISECONDS)
            waitTitle("第二行")
            BluetoothLyrics.routedTo(listOf(newBt))
            idleUntil { title() == "第二行" && artist() == track.artist }
            BluetoothLyrics.update { it.copy(devices = it.devices +
                (requireNotNull(BluetoothLyrics.route.value).key to BluetoothLyricProfile(enabled = false))) }
            waitTitle(track.title)
            BluetoothLyrics.routedTo(listOf(bt))
            waitTitle("第二行")
            BluetoothLyrics.routedTo(listOf(bt, speaker))
            waitTitle(track.title)
            BluetoothLyrics.routedTo(listOf(bt))
            waitTitle("第二行")
            BluetoothLyrics.removed(setOf(bt.id))
            waitTitle(track.title)
            BluetoothLyrics.routedTo(listOf(bt))
            waitTitle("第二行")
            BluetoothLyrics.update { it.copy(enabled = false) }
            waitTitle(track.title)
            assertEquals(saved, queue.capture())
            BluetoothLyrics.update { it.copy(enabled = true) }
            waitTitle("第二行")
            player.seekTo(1, 0L)
            notify(Player.EVENT_MEDIA_ITEM_TRANSITION)
            waitTitle("下一首")
            assertEquals(slots[1].id, session.player.currentMediaItem?.queueSlotId())
            assertEquals(slots, queue.capture().arrangement.slots)
        } finally {
            bridge.close()
            AndroidAutoSettings.updateConnection(autoOwner, false)
            scope.cancel()
            BluetoothLyrics.resetRoute()
            BluetoothLyrics.update { BluetoothLyricSettings() }
            PlaybackLyricDocuments.release(owner)
            session.release()
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }
}
