// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opt-in on a clean, onboarded test install. Requires real focus and real output.
 * This runs through the app's Media3 transport. Legacy caller identity is tested separately. */
class VoiceAudioDeviceTest {
    @Test fun selectionMustAdvanceTheAudioHead() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codaVoiceAudio") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val library = Library(app)
        CodaLogger.awaitReady()
        assumeTrue(CodaLogger.enabled() && SystemMediaCatalog(library, {}).enabled())
        assumeTrue(library.tracks(Library.FAVORITES).isEmpty() && library.tracks(Library.HISTORY).isEmpty())
        assumeTrue(PlaybackQueueStore(library.preferences).load().arrangement.slots.isEmpty())
        val file = File.createTempFile("voice", ".wav", app.cacheDir)
        val bytes = 44100 * 4 * 8
        val data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(bytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        repeat(bytes / 2) { data.putShort((if (it % 200 < 100) 600 else -600).toShort()) }
        file.writeBytes(data.array())
        val target = Track("local:" + QueueSlot.newId(), "Voice device fixture", "Coda", duration = 8000,
            localUri = Uri.fromFile(file).toString())
        library.update(Library.FAVORITES, listOf(target))
        val start = System.currentTimeMillis()
        val future = withContext(Dispatchers.Main) { app.playbackController() }
        try {
            val client = requireNotNull(withTimeout(15_000) { future.awaitResult() })
            val spoken = MediaItem.RequestMetadata.Builder().setSearchQuery("").setExtras(Bundle().apply {
                putString(MediaStore.EXTRA_MEDIA_TITLE, target.title)
                putString(MediaStore.EXTRA_MEDIA_ARTIST, target.artist)
            }).build()
            withContext(Dispatchers.Main) {
                client.setMediaItem(MediaItem.Builder().setRequestMetadata(spoken).build())
                client.prepare()
                client.play()
            }
            withTimeout(20_000) {
                while (!withContext(Dispatchers.Main) {
                        client.isPlaying && client.mediaMetadata.title == target.title && client.currentPosition > 500
                    }) delay(50)
            }
            val events = CodaLogger.read(LogFilter(sinceMs = start), limit = 500)
            val trace = events.single { it.name == "play.voice" }.traceId
            val stages = events.filter { it.traceId == trace }.map { it.name }
            assertTrue(stages.toString(), stages.containsAll(listOf("play.voice.start", "access.App", "selection.match",
                "queue.commit", "queue.play", "player.first_audio")))
            assertEquals(1, stages.count { it == "player.first_audio" })
        } finally {
            withContext(Dispatchers.Main) {
                if (future.isDone) future.awaitResult()?.apply { stop(); clearMediaItems() }
                MediaController.releaseFuture(future)
            }
            library.update(Library.FAVORITES, emptyList())
            library.update(Library.HISTORY, emptyList())
            file.delete()
        }
        Unit
    }
}
