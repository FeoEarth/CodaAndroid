// SPDX-License-Identifier: AGPL-3.0-or-later
@file:Suppress("DEPRECATION")

package org.feoearth.coda

import android.app.SearchManager
import android.media.AudioTrack
import android.media.MediaFormat
import android.provider.MediaStore
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.service.media.MediaBrowserService
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaControllerCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.MediaCodecInfoBuilder
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit

private const val host = "com.google.android.projection.gearhead"
private const val hostUid = 42001

// Public X.509 certificate from AOSP samples/Support4Demos/src/main/res/xml/allowed_media_browser_callers.xml
internal fun installAutoHost(context: Context, genuine: Boolean = true) {
    val release = checkNotNull(LegacyAutoTest::class.java.getResourceAsStream("/android-auto-release.pem")).use {
        CertificateFactory.getInstance("X.509").generateCertificate(it).encoded
    }
    listOf(host, "com.google.android.gms").forEachIndexed { index, name ->
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply {
                packageName = name
                uid = hostUid + index
            }
            signatures = arrayOf(Signature(if (genuine && index == 0) release else byteArrayOf(1, 2, 3)))
            if (Build.VERSION.SDK_INT >= 28) {
                signingInfo = android.content.pm.SigningInfo().also { shadowOf(it).setSignatures(signatures) }
            }
        })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [PlatformController::class])
@androidx.annotation.OptIn(UnstableApi::class)
class LegacyAutoTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @org.junit.Before fun loggerReady() {
        RuntimeEnvironment.getApplication()
        runBlocking {
            CodaLogger.awaitReady()
            CodaLogger.clear()
        }
    }

    private fun records() = runBlocking { CodaLogger.read(LogFilter(module = LogModule.AUTO), limit = 500) }
    private val client = object : ContextWrapper(app) {
        override fun getPackageName() = host
    }

    private fun await(stage: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(stage, done())
    }

    private fun MediaBrowserCompat.children(id: String, page: Int? = null): List<MediaBrowserCompat.MediaItem> {
        var items: List<MediaBrowserCompat.MediaItem>? = null
        val callback = object : MediaBrowserCompat.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowserCompat.MediaItem>) {
                items = children
            }
            override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowserCompat.MediaItem>, options: Bundle) {
                items = children
            }
            override fun onError(parentId: String) = fail("load error $parentId")
        }
        if (page == null) subscribe(id, callback) else subscribe(id, Bundle().apply {
            putInt(MediaBrowserCompat.EXTRA_PAGE, page)
            putInt(MediaBrowserCompat.EXTRA_PAGE_SIZE, 1)
        }, callback)
        await("subscribe $id") { items != null }
        unsubscribe(id)
        return requireNotNull(items)
    }

    private fun checkConnection(genuine: Boolean, hints: Bundle? = null, relay: Boolean = false, test: (MediaBrowserCompat) -> Unit) {
        installAutoHost(app, genuine)
        Library(app).preferences.edit().putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true).commit()
        val service = Robolectric.buildService(PlaybackService::class.java)
        if (relay) LegacySessionRelay(hostUid).install(service.get())
        service.create()
        val component = ComponentName(app, PlaybackService::class.java)
        val binder = requireNotNull(service.get().onBind(Intent(MediaBrowserService.SERVICE_INTERFACE)))
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        var rejected = false
        val browser = MediaBrowserCompat(client, component, object : MediaBrowserCompat.ConnectionCallback() {
            override fun onConnectionFailed() { rejected = true }
        }, hints)
        try {
            ShadowBinder.setCallingUid(hostUid)
            browser.connect()
            await("connection result") { rejected || browser.isConnected }
            assertEquals(genuine, browser.isConnected)
            test(browser)
        } finally {
            browser.disconnect()
            ShadowBinder.setCallingUid(android.os.Process.myUid())
            service.destroy()
        }
    }

    @Config(sdk = [26, 35, 37])
    @Test fun signedHostGetsOfflineRootAndBothOfflineFoldersWithoutAnAccount() {
        val hints = Bundle().apply { putBoolean(MediaBrowserService.BrowserRoot.EXTRA_OFFLINE, true) }
        checkConnection(true, hints) { browser ->
            assertEquals(AUTO_OFFLINE, browser.root)
            assertEquals(listOf(CAR_LOCAL, CAR_DOWNLOADS), browser.children(browser.root).map { it.mediaId })
        }
    }

    @Config(sdk = [26, 35])
    @Test fun sameSignerAsPlayServicesDoesNotGrantAutoAccess() {
        checkConnection(false) {
            val entries = records()
            assertTrue(entries.any { it.name == "auth.certificate" && (it.value ?: 0L) < 0 })
            assertTrue(entries.any { it.name == "connect.Denied" })
            assertFalse(AndroidAutoSettings.connected.value)
        }
    }

    @Test fun reportKeepsStackAndCodesButDropsUserInput() {
        val error = java.io.IOException("https://example.invalid?token=private", IllegalStateException("raw credential"))
        CarDiagnostics.record("children", -5, error, parent = "auto/search-private",
            client = androidx.media3.session.MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                host, 13, hostUid, 1, 1, true, Bundle.EMPTY, true))
        val event = records().first { it.name == "children.search" }
        assertEquals(-5L, event.value)
        assertEquals(LogLevel.ERROR, event.level)
        val report = event.text()
        assertTrue(report, "IOException" in report)
        assertTrue(report, "LegacyAutoTest" in report)
        assertFalse("private" in report || "https://" in report || "credential" in report)
    }

    @Test fun signedBrowserConnectsRestoresBrowsesAndControlsThePlatformSession() {
        installAutoHost(app)
        assertTrue(app.verifiedAuto(host, hostUid))
        val library = Library(app)
        library.preferences.edit().clear().putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true).putStringSet("music-guest-platforms-v1", emptySet()).commit()
        val track = Track("local:7", "夜曲", "周杰伦", duration = 123_456,
            artwork = "content://org.feoearth.coda.localart/${QueueSlot.newId()}", localUri = "content://private/audio/7")
        library.update(Library.FAVORITES, listOf(track, track))
        val slots = List(2) { QueueSlot(QueueSlot.newId(), track) }
        PlaybackQueueStore(library.preferences).apply {
            saveFinal(QueueCheckpoint(QueueArrangement(slots, listOf(0, 1), false), slots[1].id, 2345, QueueRepeat.Off))
            awaitPendingWrites()
        }
        val service = Robolectric.buildService(PlaybackService::class.java)
        LegacySessionRelay(hostUid).install(service.get())
        service.create()
        val component = ComponentName(app, PlaybackService::class.java)
        val binder = requireNotNull(service.get().onBind(Intent(MediaBrowserService.SERVICE_INTERFACE)))
        shadowOf(app).setComponentNameAndServiceForBindService(component, binder)
        var failure = false
        val browser = MediaBrowserCompat(client, component, object : MediaBrowserCompat.ConnectionCallback() {
            override fun onConnectionFailed() { failure = true }
        }, null)
        try {
            ShadowBinder.setCallingUid(hostUid)
            browser.connect()
            await("connect") { failure || browser.isConnected }
            assertFalse("onConnectionFailed", failure)
            assertEquals(CAR_ROOT, browser.root)
            assertEquals(carTabs.map { it.id }, browser.children(browser.root).map { it.mediaId })
            assertTrue(browser.children(CAR_HOME).any { it.mediaId == CAR_RECENT })
            val controller = MediaControllerCompat(client, browser.sessionToken)
            await("metadata") { controller.metadata?.description?.title == track.title }
            val art = requireNotNull(controller.metadata!!.description.iconUri)
            assertEquals("org.feoearth.coda.media.artwork", art.authority)
            assertEquals(track.artwork, CarArtwork.lookup(art))
            assertEquals(track.duration, controller.metadata!!.getLong(MediaMetadataCompat.METADATA_KEY_DURATION))
            assertEquals(slots.map { "$CAR_QUEUE/${it.id}" }, controller.queue!!.map { it.description.mediaId })
            val state = requireNotNull(controller.playbackState)
            assertEquals(PlaybackStateCompat.STATE_PAUSED, state.state)
            assertEquals(2345L, state.position)
            assertEquals(1L, state.activeQueueItemId)
            assertTrue(state.actions and PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID != 0L)
            assertTrue(state.actions and PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH != 0L)
            assertTrue(state.actions and PlaybackStateCompat.ACTION_SKIP_TO_QUEUE_ITEM != 0L)
            assertTrue(state.customActions.any { it.action == FAVORITE_ACTION })
            controller.transportControls.skipToQueueItem(0)
            await("skip") { controller.playbackState?.activeQueueItemId == 0L }

            val trackId = requireNotNull(browser.children(CAR_FAVORITES, 2).single().mediaId)
            var loaded: MediaBrowserCompat.MediaItem? = null
            browser.getItem(trackId, object : MediaBrowserCompat.ItemCallback() {
                override fun onItemLoaded(item: MediaBrowserCompat.MediaItem?) { loaded = item }
            })
            await("item") { loaded?.mediaId == trackId }
            var results: List<MediaBrowserCompat.MediaItem>? = null
            browser.search("夜曲", null, object : MediaBrowserCompat.SearchCallback() {
                override fun onSearchResult(query: String, extras: Bundle?, items: MutableList<MediaBrowserCompat.MediaItem>) {
                    results = items
                }
                override fun onError(query: String, extras: Bundle?) = fail("search error")
            })
            await("search") { results != null }
            assertEquals(track.title, results!!.first().description.title)
            var errorReturned = false
            browser.search("   ", null, object : MediaBrowserCompat.SearchCallback() {
                override fun onError(query: String, extras: Bundle?) { errorReturned = true }
            })
            await("failed search completion") { errorReturned }

            controller.transportControls.playFromMediaId(trackId, null)
            await("selection") { controller.playbackState?.activeQueueItemId == 1L &&
                controller.queue?.last()?.description?.mediaId != "$CAR_QUEUE/${slots.last().id}" }
            controller.transportControls.pause()
            controller.transportControls.playFromSearch("夜曲", null)
            await("voice") { controller.queue?.size == 1 }
            controller.transportControls.pause()
            browser.disconnect()
            shadowOf(Looper.getMainLooper()).idle()
            val intent = Intent(MediaBrowserService.SERVICE_INTERFACE)
            service.get().onUnbind(intent)
            assertFalse(AndroidAutoSettings.connected.value)
            shadowOf(app).setComponentNameAndServiceForBindService(component, requireNotNull(service.get().onBind(intent)))
            browser.connect()
            await("reconnect") { failure || browser.isConnected }
            assertFalse(failure)
            assertEquals(4, browser.children(browser.root).size)
            assertTrue(AndroidAutoSettings.connected.value)
            val events = records()
            val report = events.joinToString("\n") { it.text() }
            for (stage in listOf("bind.legacy", "connect.Auto", "root.", "subscribe.", "play.id", "play.voice", "unbind.legacy")) {
                assertTrue("Missing $stage\n$report", events.any { it.name.startsWith(stage) })
            }
            assertFalse(report.contains(track.title) || report.contains(trackId) || report.contains("content://"))
        } finally {
            browser.disconnect()
            ShadowBinder.setCallingUid(android.os.Process.myUid())
            service.destroy()
        }
    }

    // PCM markers distinguish the selected recording from the restored one at the AudioTrack
    // boundary. Robolectric supplies the system service relay and device, never a player callback.
    @Config(shadows = [PlatformController::class, ClockedPcmTrack::class])
    @Test fun playFromSearchReachesAudioTrackWithTheRequestedRecording() {
        val library = Library(app)
        library.preferences.edit().clear().putStringSet("music-guest-platforms-v1", emptySet()).commit()
        val files = mutableListOf<File>()
        fun recording(index: Int, title: String, marker: Int): Track {
            val file = File.createTempFile("recording", ".wav", app.cacheDir)
            files.add(file)
            val bytes = 44100 * 2 * 2 * 6
            val data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
            data.put("RIFF".toByteArray()).putInt(bytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
                .put("data".toByteArray()).putInt(bytes)
            repeat(bytes / 2) { data.putShort((if (it % 100 < 50) marker else -marker).toShort()) }
            file.writeBytes(data.array())
            return Track("local:$index", title, "测试歌手", duration = 6000, localUri = android.net.Uri.fromFile(file).toString())
        }
        val old = recording(7, "上一首", 500)
        val target = recording(8, "下一首歌", 1200)
        library.update(Library.FAVORITES, listOf(old, target))
        val slot = QueueSlot(QueueSlot.newId(), old)
        PlaybackQueueStore(library.preferences).apply {
            saveFinal(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 500, QueueRepeat.Off))
            awaitPendingWrites()
        }
        val output = AtomicInteger()
        val wrong = AtomicInteger()
        val audio = java.util.concurrent.atomic.AtomicReference<AudioTrack>()
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { track, data, _ ->
            // A volume ramp passes through individual intermediate amplitudes. Identify
            // a plateau of the square wave, never a single sample of that amplitude.
            var previous = 0
            var run = 0
            val pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (pcm.hasRemaining()) {
                val sample = kotlin.math.abs(pcm.get().toInt())
                run = if (previous == sample) run + 1 else 1
                previous = sample
                if (run >= 16) when (sample) {
                    1200 -> output.incrementAndGet()
                    500 -> wrong.incrementAndGet()
                }
            }
            audio.set(track)
        }
        ShadowAudioTrack.addAudioDataListener(listener)
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("OMX.google.raw.decoder").setIsEncoder(false)
            .setCapabilities(MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createAudioFormat("audio/raw", 44100, 2)).build()).build())
        MediaCodecUtil.clearDecoderInfoCache()
        try {
            checkConnection(true, relay = true) { browser ->
                val controller = MediaControllerCompat(client, browser.sessionToken)
                val commands = controller.transportControls
                await("restored") { controller.metadata?.description?.title == old.title }
                assertTrue(controller.playbackState!!.actions and PlaybackStateCompat.ACTION_PREPARE_FROM_SEARCH != 0L)
                assertTrue(browser.extras?.getBoolean("android.media.browse.SEARCH_SUPPORTED") == true)
                commands.prepareFromSearch("不存在的曲目", null)
                await("no match") { records().any { it.name == "selection.failed" } }
                assertEquals(old.title, controller.metadata?.description?.title)
                commands.play()
                await("failed prepare suppresses paired play") { records().any { it.name == "command.stale" } }
                assertEquals(0, wrong.get())
                commands.playFromSearch("", Bundle().apply { putString(SearchManager.QUERY, target.title) })
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                var playing = false
                var frames = 0
                while (System.nanoTime() < deadline && (!playing || output.get() <= 1024 || frames < 22050)) {
                    shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
                    if (controller.playbackState?.state == PlaybackStateCompat.STATE_PLAYING) playing = true
                    audio.get()?.takeIf { it.playState == AudioTrack.PLAYSTATE_PLAYING }?.let {
                        frames = maxOf(frames, it.playbackHeadPosition)
                    }
                    Thread.sleep(5)
                }
                val events = runBlocking { CodaLogger.read(limit = 100) }
                val report = "PCM=${output.get()} old=${wrong.get()} head=$frames playing=$playing " +
                    events.joinToString { it.name + "@" + it.traceId.take(6) }
                assertEquals(report, 0, wrong.get())
                assertTrue(report, output.get() > 1024)
                assertTrue(report, playing && frames >= 22050)
                assertEquals(target.title, controller.metadata?.description?.title)
                val trace = events.first { it.name == "play.voice" }.traceId
                val stages = events.filter { it.traceId == trace }.map { it.name }
                assertTrue(report, stages.containsAll(listOf("play.voice.start", "access.Auto", "voice.search.Songs",
                    "selection.match", "queue.commit", "legacy.play", "queue.play", "player.playing", "player.first_audio",
                    "resolve.start", "resolve.complete", "datasource.open")))
                assertTrue(events.none { it.text().contains(target.title) || it.text().contains("file:") })
                commands.prepareFromSearch("", Bundle().apply { putString(MediaStore.EXTRA_MEDIA_TITLE, old.title) })
                await("prepared without implicit play") {
                    controller.metadata?.description?.title == old.title && records().any { it.name == "legacy.prepare" }
                }
                val prepared = records().first { it.name == "legacy.prepare" }.traceId
                val preparedEvents = runBlocking { CodaLogger.read(LogFilter(traceId = prepared)) }
                assertTrue(preparedEvents.none { it.name == "queue.play" || it.name == "player.first_audio" })
                assertNotEquals(PlaybackStateCompat.STATE_PLAYING, controller.playbackState?.state)
                commands.pause()
            }
        } finally {
            ShadowAudioTrack.removeAudioDataListener(listener)
            ShadowMediaCodecList.reset()
            MediaCodecUtil.clearDecoderInfoCache()
            files.forEach(File::delete)
        }
    }
}
