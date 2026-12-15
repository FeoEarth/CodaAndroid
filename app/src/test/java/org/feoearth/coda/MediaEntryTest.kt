// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.SearchManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaEntryTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test fun onlySinglePlayPressCanResumeColdService() {
        fun key(code: Int, action: Int = KeyEvent.ACTION_DOWN, count: Int = 0) =
            Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(1, 1, action, code, count))
        fun hardwarePlay(event: Intent) = hardwareCommand(event) == "play"
        assertEquals("previous", hardwareCommand(key(KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD)))
        assertEquals("next", hardwareCommand(key(KeyEvent.KEYCODE_MEDIA_NEXT)))
        assertNull(hardwareCommand(key(KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD, count = 2)))
        assertTrue(hardwarePlay(key(KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertTrue(hardwarePlay(key(KeyEvent.KEYCODE_HEADSETHOOK)))
        assertFalse(hardwarePlay(key(KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertFalse(hardwarePlay(key(KeyEvent.KEYCODE_MEDIA_NEXT)))
        assertFalse(hardwarePlay(key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, count = 1)))
        assertFalse(hardwarePlay(key(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.ACTION_UP)))
        assertFalse(hardwarePlay(Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, "not a key")))
        assertFalse(hardwarePlay(Intent(Intent.ACTION_BOOT_COMPLETED)))
        assertFalse(hardwarePlay(Intent("android.bluetooth.device.action.ACL_CONNECTED")))
    }

    @Test fun publicLinksOnlyNavigateAndEntryPermissionsAreDeclared() {
        assertEquals(PLAYER_LINK, mediaDestination(app.playerIntent()))
        assertNull(mediaDestination(Intent(Intent.ACTION_VIEW, Uri.parse("coda://player?play=true"))))
        assertNull(mediaDestination(Intent(Intent.ACTION_VIEW, Uri.parse("coda://player/other"))))
        assertNull(mediaDestination(Intent("play", Uri.parse(PLAYER_LINK))))
        val pm = app.packageManager
        val buttons = pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(app.packageName), 0)
        assertEquals(PlaybackButtonReceiver::class.java.name, buttons.single().activityInfo.name)
        val receiver = pm.getReceiverInfo(ComponentName(app, PlaybackButtonReceiver::class.java), 0)
        assertEquals("android.permission.MEDIA_CONTENT_CONTROL", receiver.permission)
        assertFalse(pm.getReceiverInfo(ComponentName(app, WidgetControlReceiver::class.java), 0).exported)
        val alias = pm.getActivityInfo(ComponentName(app, app.packageName + ".PlayFromSearch"), 0)
        assertEquals("android.permission.MEDIA_CONTENT_CONTROL", alias.permission)
        listOf(CompactMusicWidget::class.java, StandardMusicWidget::class.java, LargeMusicWidget::class.java).forEach {
            val provider = pm.getReceiverInfo(ComponentName(app, it), android.content.pm.PackageManager.GET_META_DATA)
            assertFalse(provider.exported)
            assertNotEquals(0, provider.metaData.getInt(AppWidgetManager.META_DATA_APPWIDGET_PROVIDER))
        }
    }

    @Test @Config(sdk = [26, 35])
    fun allWidgetLayoutsInflateAndExposeConsistentState() {
        val playing = WidgetPlayback(Track("7", "远方", "乐队"), true, 7000, 10000,
            MediaButtons(true, true, Player.REPEAT_MODE_ONE), "蓝牙耳机")
        for (size in WidgetSize.entries) {
            val views = widgetViews(app, size, playing, null)
            val tree = views.apply(app, FrameLayout(app))
            assertEquals(app.getString(R.string.media_pause), tree.findViewById<ImageView>(R.id.widget_play).contentDescription)
            if (size != WidgetSize.Compact) assertEquals("远方", tree.findViewById<TextView>(R.id.widget_title).text.toString())
            if (size == WidgetSize.Large) {
                assertEquals(700, tree.findViewById<ProgressBar>(R.id.widget_progress).progress)
                assertEquals("取消本地收藏", tree.findViewById<ImageView>(R.id.widget_heart).contentDescription)
                assertTrue(tree.findViewById<TextView>(R.id.widget_route).text.contains("蓝牙耳机"))
            }
            widgetViews(app, size, playing.copy(pauseButton = false, track = null), null).reapply(app, tree)
            assertEquals(app.getString(R.string.media_play), tree.findViewById<ImageView>(R.id.widget_play).contentDescription)
        }
        assertEquals(WidgetSize.Compact, widgetSize(120, 200))
        assertEquals(WidgetSize.Standard, widgetSize(300, 65))
        assertEquals(WidgetSize.Large, widgetSize(300, 180))
    }

    @Test fun structuredQueriesAreBoundedAndDoNotPromoteInvalidRequestsToPlay() {
        val extras = Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_ARTIST, "  歌手 ")
            putString(MediaStore.EXTRA_MEDIA_TITLE, " 好 听 ")
            putString(MediaStore.EXTRA_MEDIA_ALBUM, " 专辑 ")
            putString(SearchManager.QUERY, "用 Coda 播放")
        }
        val query = requireNotNull(MediaQuery.parse(null, extras))
        assertEquals("好 听 歌手 专辑", query.keyword)
        assertEquals(CatalogKind.Songs, query.kind)
        assertEquals(query, MediaQuery.parse(null, query.bundle()))
        assertNull(MediaQuery.parse(null, Bundle.EMPTY))
        assertNull(MediaQuery.parse("x".repeat(251), extras))
        assertNull(MediaQuery.parse("x\u0000y", null))
        assertTrue(MediaQuery.parse("", null)!!.resume)
        assertEquals(CatalogKind.Artists, MediaQuery.parse(null, Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_ARTIST, "歌手")
        })!!.kind)
        assertEquals(CatalogKind.Albums, MediaQuery.parse("专辑", Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/album")
        })!!.kind)
        assertEquals(CatalogKind.Playlists, MediaQuery.parse("", Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_PLAYLIST, "我的收藏")
        })!!.kind)
        assertNull(MediaQuery.parse("   ", null))
        val genre = MediaQuery.parse("听点爵士", Bundle().apply { putString(MediaStore.EXTRA_MEDIA_GENRE, "爵士") })!!
        assertEquals(CatalogKind.Playlists, genre.kind)
        assertEquals("爵士", genre.keyword)
        val artist = MediaQuery.parse("播放", Bundle(extras).apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
        })!!
        assertEquals(CatalogKind.Artists, artist.kind)
        assertEquals("歌手", artist.keyword)
        assertTrue(listOf(1).mediaPage(Int.MAX_VALUE, Int.MAX_VALUE).isEmpty())
        assertEquals(100, (1..1000).toList().mediaPage(0, Int.MAX_VALUE).size)
    }

    @Test fun queryFallbackAndCommandsNeverTurnInvalidSearchTextIntoResume() {
        val extras = Bundle().apply { putCharSequence(SearchManager.QUERY, "Play track by artist") }
        val request = requireNotNull(MediaQuery.parse("", extras))
        assertFalse(request.resume)
        assertEquals("track", request.title)
        assertEquals("artist", request.artist)
        assertTrue(request.matches(Track("1", "Track", "Artist")))
        assertFalse(request.matches(Track("2", "irrelevant", "Artist")))
        assertNull(MediaQuery.parse("", Bundle().apply { putInt(SearchManager.QUERY, 123) }))
        assertNull(MediaQuery.parse("", Bundle().apply { putString(SearchManager.QUERY, "   ") }))
        assertNull(MediaQuery.parse("", Bundle().apply { putString(MediaStore.EXTRA_MEDIA_ARTIST, "x".repeat(251)) }))
        assertTrue(requireNotNull(MediaQuery.parse("shuffle playlist favorites", null)).favorites)
        assertFalse(requireNotNull(MediaQuery.parse("继续播放", Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_TITLE, "继续播放")
        })).resume)
    }

    @Test fun catalogUsesLocalMatchesFirstAndHonorsDisabledPlatformsAndPrivateCloud() = runBlocking {
        val library = Library(app)
        library.preferences.edit().putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true)
            .putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putStringSet("music-disabled-platforms-v1", MusicProvider.entries.filter { it != MusicProvider.Netease }
                .mapTo(hashSetOf()) { it.name }).commit()
        val local = Track("local:1", "夜空", "甲", localUri = "content://local")
        library.update(Library.FAVORITES, listOf(local, Track("1", "秘密", "甲", privateCloud = true)))
        val remote = Track("2", "晴天", "乙")
        var calls = 0
        val catalog = SystemMediaCatalog(library, {}, { provider, query, _, _ ->
            calls++
            assertEquals(MusicProvider.Netease, provider)
            assertEquals("晴天", query)
            CatalogResults(listOf(remote))
        })
        assertEquals(listOf(local), catalog.libraryTracks())
        assertEquals(listOf(local), catalog.find(MediaQuery.parse("夜空", null)!!))
        assertEquals(0, calls)
        assertEquals(listOf(remote), catalog.find(MediaQuery.parse("晴天", null)!!))
        assertEquals(1, calls)
        library.preferences.edit().putString("music-platform-order-v1", MusicProvider.entries.joinToString(",") { it.name })
            .putStringSet("music-guest-platforms-v1", emptySet()).commit()
        assertTrue(catalog.find(MediaQuery.parse("晴天", null)!!).isEmpty())
        assertEquals(1, calls)
        library.preferences.edit().remove(Disclaimer.ACCEPTED_VERSION_KEY).commit()
        assertTrue(catalog.find(MediaQuery.parse("晴天", null)!!).isEmpty())
        assertEquals(1, calls)
    }
}
