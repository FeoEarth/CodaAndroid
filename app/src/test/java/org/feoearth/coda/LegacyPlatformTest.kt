// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.lifecycle.ViewModelProvider
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java9.util.concurrent.CompletableFuture
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The default runner covers 24/25. Use -Pcoda.testMarshmallow=true to include 23. */
@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, minSdk = 23, maxSdk = 25)
class LegacyPlatformTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Config(qualifiers = "zh-rCN-w960dp-h540dp-land-television-mdpi")
    @Test fun firstDrawConnectsTvToSubsequentPlaybackChanges() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val host = Robolectric.buildActivity(MainActivity::class.java).setup()
        val player = ExoPlayer.Builder(app).build()
        try {
            val activity = host.get()
            val model = ViewModelProvider(activity)[CodaModel::class.java]
            val main = shadowOf(Looper.getMainLooper())
            activity.window.decorView.viewTreeObserver.dispatchOnDraw()
            main.idle()
            PlaybackDeck.attach(player) { null }
            main.idle()
            val track = Track("local:tv", "测试歌曲", "歌手")
            player.setMediaItem(QueueSlot(QueueSlot.newId(), track).toMediaItem())
            main.idle()
            assertEquals(track.id, model.current?.id)
        } finally {
            PlaybackDeck.detach(player)
            player.release()
            host.pause().stop().destroy()
        }
    }

    @Test fun startupAndPlaybackDoNotRequireNougatFrameOrRoutingCallbacks() {
        // PackageManager grants the app its own AndroidX signature permission on install.
        // Robolectric does not grant that manifest permission on pre-O SDKs.
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            assertFalse(activity.inMultiWindowCompat)
            val glass = GlassController(activity)
            glass.start()
            glass.visibility(true, true)
            glass.stop()
            val monitor = PlaybackRouteMonitor(activity, Handler(Looper.getMainLooper()))
            try { monitor.refresh() } finally { monitor.close() }
            val notification = DownloadNotificationManager.buildBootstrapNotification(activity)
            assertNotNull(notification.contentIntent)
            val settings = notificationSettingsIntent(activity)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
            assertEquals(activity.packageName, settings.data?.schemeSpecificPart)
            val widget = activity.layoutInflater.inflate(R.layout.widget_standard, null)
            assertNotNull(widget.findViewById<android.widget.TextView>(R.id.widget_title))
            val manager = activity.getSystemService(ConnectivityManager::class.java)
            val callback = object : ConnectivityManager.NetworkCallback() {}
            manager.observeNetworkChanges(callback)
            manager.unregisterNetworkCallback(callback)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun motionLibraryAndPluginOperationsRetainTheirSemantics() {
        val resolver = context.contentResolver
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        assertFalse(animationsEnabled(resolver))
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        assertTrue(animationsEnabled(resolver))
        val songs = listOf(Track("a", "曲目10", ""), Track("b", "曲目2", ""), Track("c", "曲目2", ""))
        assertEquals(listOf("b", "c", "a"), SongOrder.Title.sort(songs).map { it.id })
        assertEquals("HAN", scriptName(0x20000))
        assertEquals("LATIN", scriptName('é'.code))
        assertEquals("HANGUL", scriptName('한'.code))
        assertNull(LyricRomanization.kana("漢かな"))
        val future = CompletableFuture<String>()
        val subscriber = future.thenApply { it + "!" }
        future.complete("ok")
        assertEquals("ok!", subscriber.before(System.nanoTime() + TimeUnit.SECONDS.toNanos(1)))
        if (Build.VERSION.SDK_INT == 23) assertFalse(PluginLoginPage.supported())
        val secret = TvConnectCrypto.randomBytes(32)
        assertArrayEquals(secret, TvConnectCrypto.decodeBase64Url(TvConnectCrypto.encodeBase64Url(secret)))
    }
}

class StorageFilesTest {
    @Test fun replacementAndLinkChecksIncludeDanglingLinks() {
        val dir = Files.createTempDirectory("storage-files").toFile()
        try {
            val file = File(dir, "file").apply { writeText("old") }
            val tmp = File(dir, "tmp").apply { writeText("new") }
            val link = Files.createSymbolicLink(File(dir, "link").toPath(), file.toPath()).toFile()
            assertTrue(StorageFiles.symbolicLink(link))
            assertFalse(StorageFiles.regularFile(link))
            StorageFiles.move(tmp, file)
            assertFalse(tmp.exists())
            assertTrue(StorageFiles.regularFile(file))
            assertEquals("new", file.readText())
            StorageFiles.deleteIfExists(file)
            assertTrue(StorageFiles.symbolicLink(link))
            StorageFiles.deleteIfExists(link)
            StorageFiles.deleteIfExists(link)
            assertFalse(StorageFiles.symbolicLink(link))
        } finally {
            dir.deleteRecursively()
        }
    }
}
