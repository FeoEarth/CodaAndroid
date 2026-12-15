// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in. Use a clean, onboarded test install, two recordings and an otherwise idle audio route.
 * The system's active-playback count is an independent signal in addition to our own UI/session. */
class AutoMixDeviceTest {
    @Test fun recordedTracksThroughServiceAndSystemOutput() = runBlocking {
        val mode = InstrumentationRegistry.getArguments().getString("codaAutoMix")
        assumeTrue(mode == "fixed" || mode == "smart")
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val library = Library(app)
        val prefs = library.preferences
        assumeTrue(PlaybackQueueStore(prefs).load().arrangement.slots.isEmpty())
        assumeTrue(library.tracks(Library.HISTORY).isEmpty())
        val files = listOf("1111", "2222").map { File(app.getExternalFilesDir(null), "automix/$it.wav") }
        val queue = files.map {
            require(it.length() == 8467244L) { "Install the fixtures from tools/automix/recordings.sh" }
            Track("local:" + QueueSlot.newId(), it.name, "Coda", duration = 48000,
                localUri = Uri.fromFile(it).toString()).mediaItemFrom(9)
        }
        val audio = requireNotNull(app.getSystemService(AudioManager::class.java))
        fun outputs() = audio.activePlaybackConfigurations.count { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }
        assumeTrue(outputs() == 0)
        val keys = MixOptions.keys + MIX_ENABLED + MIX_NORMALIZE
        assumeTrue(keys.none(prefs::contains))
        val future = withContext(Dispatchers.Main) { app.playbackController() }
        try {
            val controller = requireNotNull(withTimeout(15000) { future.awaitResult() })
            val progress = mutableSetOf<Int>()
            var previous = 0
            var promotions = 0
            var dualMs = 0L
            var last = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main) {
                prefs.edit().putBoolean(MIX_ENABLED, true)
                    .putString(MIX_METHOD, if (mode == "fixed") MixMethod.Crossfade.name else MixMethod.Smart.name)
                    .putInt(MIX_BARS, 4).putInt(MIX_EARLY, 0).putInt(MIX_CONFIDENCE, 36).apply()
                controller.setMediaItems(queue)
                controller.prepare()
                controller.play()
            }
            withTimeout(75000) {
                while (true) {
                    delay(50)
                    val now = SystemClock.elapsedRealtime()
                    val count = outputs()
                    val status = MixMonitor.progress.value
                    if (status != null) {
                        progress.add(status.percent)
                        if (count >= 2) dualMs += (now - last).coerceAtMost(100)
                    }
                    last = now
                    if (withContext(Dispatchers.Main) {
                            assertNull(controller.playerError)
                            if (controller.currentMediaItemIndex != previous) {
                                previous = controller.currentMediaItemIndex
                                promotions++
                                assertEquals(1, previous)
                                assertTrue(controller.currentPosition > 500)
                            }
                            previous == 1 && controller.isPlaying && controller.currentPosition >= 9000 && status == null
                        }) break
                }
            }
            val summary = MixMonitor.summary.value
            val report = "activeOverlapMs=$dualMs promotions=$promotions progress=${progress.size} $summary"
            android.util.Log.i("AutoMixDeviceTest", report)
            assertTrue(report, dualMs >= 2500 && progress.size >= 20)
            assertTrue(report, summary.contains(if (mode == "smart") "智能对拍" else "固定交叉淡化"))
            assertEquals(report, 1, promotions)
            withContext(Dispatchers.Main) {
                assertEquals(2, controller.mediaItemCount)
                assertEquals(files.last().name, controller.currentMediaItem?.mediaMetadata?.title)
                assertEquals(1f, controller.playbackParameters.speed, .001f)
                assertEquals(1f, controller.volume, .001f)
            }
            withTimeout(5000) { while (outputs() != 1) delay(100) }
        } finally {
            withContext(Dispatchers.Main) {
                if (future.isDone) future.awaitResult()?.apply { stop(); clearMediaItems() }
                MediaController.releaseFuture(future)
                prefs.edit().also { edit -> keys.forEach(edit::remove) }.apply()
            }
            library.update(Library.HISTORY, emptyList())
        }
        Unit
    }
}
