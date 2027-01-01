// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.view.descendants
import androidx.lifecycle.ViewModelProvider
import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w900dp-h720dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvScreenComposeTest : CodaSettingsComposeFixture() {
    private val environment = TvEnvironment(active = true, horizontalOverscan = 20.dp, verticalOverscan = 14.dp)

    @Composable
    private fun model(): CodaModel {
        val host = LocalActivity.current as ComponentActivity
        return remember(host) {
            ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(host.application))[CodaModel::class.java]
                .apply {
                    acceptFirstLaunchDisclaimer()
                    completeFirstLaunch()
                }
        }
    }

    private fun ComposeView.settle() {
        repeat(8) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            (getChildAt(0) as RootForTest).measureAndLayoutForTest()
        }
    }

    private fun ComposeView.control(title: String) = nodes().firstOrNull {
        title in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun ComposeView.send(code: Int) {
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        settle()
    }

    private fun ComposeView.focused() = nodes().single {
        it.config.getOrNull(SemanticsProperties.Focused) == true
    }

    private fun ComposeView.moveTo(label: String, code: Int = KeyEvent.KEYCODE_DPAD_DOWN) {
        repeat(22) {
            if (label in focused().labels) return
            send(code)
        }
        fail("Could not reach $label, focus at ${focused().labels}")
    }

    @Test fun artworkFocusSurvivesKeyRepeatAndShelfReplacement() {
        val start = FocusRequester()
        val motion = TvFocusMotionState()
        val provider = MusicProvider.of("missing")
        val tracks = List(18) { Track("track-$it", "歌曲$it", "歌手") }
        val pane = TvSongListFocus()
        var generation by mutableIntStateOf(0)
        var selected: CatalogEntry? = null
        render(true, content = {
            val player = model()
            val mode = rememberTvInputMode()
            CompositionLocalProvider(
                LocalTvEnvironment provides environment, LocalReducedMotion provides false,
                LocalTvFocusMotion provides motion, LocalTvSongListFocus provides pane,
                androidx.compose.ui.platform.LocalInputModeManager provides mode,
            ) {
                Column(Modifier.wrapContentSize(Alignment.TopStart).size(670.dp, 416.dp)) {
                    TvControl({}, focusRequester = start) { Text("顶部") }
                    TvBrowseViewport(Modifier.fillMaxSize()) {
                        val list = rememberLazyListState()
                        LazyColumn(
                            Modifier.fillMaxSize().tvBrowsePane(true, start, false).tvListNavigation(list), state = list,
                            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            item { TvLibraryShortcuts(true, true, true, true, {}, {}) }
                            item {
                                Column {
                                    TvShelfTitle("最近", onClick = {})
                                    TvSongCardShelf(tracks, player) {}
                                }
                            }
                            items(8, key = { "shelf$it" }) { i ->
                                Column {
                                    TvShelfTitle("标题$i", onClick = if (i % 2 == 0) ({}) else null)
                                    val entries = List(21) {
                                        CatalogEntry(it + 1L + generation * 100, "$i-歌单$it", "", null, CatalogKind.Playlists, provider)
                                    }
                                    TvArtworkEntryShelf(entries, false, 96, { selected = it }, {})
                                }
                            }
                        }
                    }
                }
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    start.requestFocus()
                }
            }
        }) {
            awaitLabel("顶部")
            settle()
            assertTrue(pane.enter())
            settle()
            repeat(7) { send(KeyEvent.KEYCODE_DPAD_RIGHT) }
            repeat(7) { send(KeyEvent.KEYCODE_DPAD_DOWN) }
            assertTrue(focused().labels.any { "歌单" in it })
            repeat(10) {
                send(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertNotNull(motion.target)
                assertFalse(focused().boundsInRoot.isEmpty)
            }
            for (code in List(5) { KeyEvent.KEYCODE_DPAD_DOWN } + List(3) { KeyEvent.KEYCODE_DPAD_UP }) {
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                (getChildAt(0) as RootForTest).measureAndLayoutForTest()
            }
            settle()
            if (focused().labels.none { "歌单" in it }) send(KeyEvent.KEYCODE_DPAD_DOWN)
            val shelf = focused().labels.first().substringBefore("-歌单")
            generation++
            settle()
            assertTrue(focused().labels.first().startsWith("$shelf-歌单"))
            assertNotNull(motion.target)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(focused().labels.first(), selected?.title)
            assertTrue(requireNotNull(selected).id > 100)
        }
    }

    @Test fun exploreEditorAndLibraryShortcutsCanBeTraversedWithKeysAlone() {
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides false) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("在电视上听音乐")
            settle()
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel("搜索歌曲")
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("连接手机" in focused().labels)
            send(KeyEvent.KEYCODE_MENU)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel("我的音乐")
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("最近播放" in focused().labels)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("我的下载" in focused().labels)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("本地音乐" in focused().labels)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel("歌曲、歌手、专辑或文件名")
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            moveTo("专辑", KeyEvent.KEYCODE_DPAD_LEFT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue("专辑" in focused().labels)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("歌手" in focused().labels)
        }
    }

    @Test fun settingsChangePaneAfterTransitionAndReturnToSelectedCategory() = settingsNavigation(900)
    @Test fun compactSettingsReturnToTheOpeningRowAfterNestedTransitions() = settingsNavigation(640)

    private fun settingsNavigation(widthDp: Int) {
        lateinit var activity: ComponentActivity
        render(true, content = {
            val host = requireNotNull(LocalActivity.current)
            activity = host as ComponentActivity
            val prefs = remember(host) { TvPreferences(host) }
            DisposableEffect(prefs) { onDispose { prefs.close() } }
            CompositionLocalProvider(
                LocalTvPreferences provides prefs, LocalTvEnvironment provides environment, LocalReducedMotion provides false,
            ) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(widthDp.dp, 506.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("在电视上听音乐")
            settle()
            repeat(8) {
                if (control("设置")?.config?.getOrNull(SemanticsProperties.Focused) != true) send(KeyEvent.KEYCODE_DPAD_RIGHT)
            }
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel("电视显示与遥控")
            moveTo("日志与诊断")
            val sidebarRight = focused().boundsInRoot.right
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            val split = widthDp == 900
            if (split) assertTrue(focused().boundsInRoot.left > sidebarRight)
            fun back() {
                activity.onBackPressedDispatcher.onBackPressed()
                settle()
            }
            fun checkSubpage(link: String) {
                moveTo(link)
                send(KeyEvent.KEYCODE_DPAD_CENTER)
                settle()
                assertTrue(nodes().any { it.config.getOrNull(SemanticsProperties.PaneTitle) == link })
                val first = focused()
                assertFalse(first.boundsInRoot.isEmpty)
                if (split) assertTrue(first.boundsInRoot.left > sidebarRight)
                send(KeyEvent.KEYCODE_DPAD_DOWN)
                assertNotEquals(first.id, focused().id)
                back()
                assertTrue(link in focused().labels)
            }
            checkSubpage("实时日志")
            if (split) send(KeyEvent.KEYCODE_DPAD_LEFT) else back()
            assertTrue("日志与诊断" in focused().labels)
            if (!split) return@render
            moveTo("设备与连接", KeyEvent.KEYCODE_DPAD_UP)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertTrue("电视互联与遥控" in focused().labels)
            checkSubpage("电视互联与遥控")
            back()
            moveTo("网络", KeyEvent.KEYCODE_DPAD_UP)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            checkSubpage("网络诊断")
            back()
            moveTo("关于")
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            checkSubpage("开源许可与致谢")
        }
    }

    @Test fun sceneShelfSupportsBothAxesConfirmationAndExitIntoScrollingList() {
        val start = FocusRequester()
        val scenes = List(18) { ListeningScene("模式$it", "mode_$it") }
        val selections = mutableListOf<String>()
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                val scroll = rememberLazyListState()
                LazyColumn(
                    Modifier.wrapContentSize(Alignment.TopStart).size(440.dp, 350.dp).tvListNavigation(scroll), state = scroll,
                ) {
                    item {
                        Text("顶部", Modifier.focusRequester(start).tvFocusableSurface {}.size(100.dp, 48.dp))
                    }
                    item {
                        ListeningScenesModule(scenes, false, null, null, { false }, 0.dp) { selections.add(it.title) }
                    }
                    items(14) { index ->
                        Text("曲目$index", Modifier.fillMaxWidth().height(60.dp).tvFocusableSurface {})
                    }
                }
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    start.requestFocus()
                }
            }
        }) {
            awaitLabel("模式0")
            settle()
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("模式0" in focused().labels)
            repeat(6) { send(KeyEvent.KEYCODE_DPAD_RIGHT) }
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf("模式13"), selections)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("曲目0" in focused().labels)
            moveTo("曲目13")
            moveTo("曲目0", KeyEvent.KEYCODE_DPAD_UP)
        }
    }

    @Test fun remoteScrollsPastReadOnlySettingsAndTrailingNotes() {
        val start = FocusRequester()
        lateinit var state: LazyListState
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                state = rememberLazyListState()
                LazyColumn(
                    Modifier.wrapContentSize(Alignment.TopStart).size(440.dp, 180.dp).tvListNavigation(state), state = state,
                ) {
                    item { Box(Modifier.focusRequester(start)) { SettingsLine("状态", "正常") } }
                    item { SettingsLine("版本", "1.0") }
                    item { Text("说明", Modifier.height(420.dp)) }
                }
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    start.requestFocus()
                }
            }
        }) {
            awaitLabel("状态")
            settle()
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("版本" in focused().labels)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(state.canScrollBackward)
            send(KeyEvent.KEYCODE_DPAD_UP)
            assertTrue("状态" in focused().labels)
        }
    }

    @Test fun topTabsOpenSearchAndLibraryWithDirectionalKeys() {
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("在电视上听音乐")
            settle()
            assertEquals(true, awaitLabel("推荐").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals(true, awaitLabel("探索").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel("搜索歌曲")
            assertNotNull(control("连接手机输入"))
            awaitLabel("音乐库").press()
            awaitLabel("我的音乐")
            awaitLabel("本地音乐")
            awaitLabel("推荐").press()
            awaitLabel("在电视上听音乐")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h720dp-land-mdpi")
    fun englishWelcomeFitsCompactTvAndLinksToSearch() {
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(576.dp, 344.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("Music on your TV")
            assertTrue(awaitLabel("Local Music").boundsInRoot.right <= 576f)
            assertTrue(awaitLabel("Connect Phone").boundsInRoot.bottom <= 344f)
            awaitLabel("Explore").press()
            awaitLabel("Songs, artists, albums or playlists")
            assertNotNull(control("Type from Phone"))
        }
    }

    @Test fun topNavigationStaysAboveLibraryAndMenuReturnsFocus() {
        render(true, content = {
            val host = requireNotNull(LocalActivity.current)
            val prefs = remember(host) { TvPreferences(host) }
            DisposableEffect(prefs) { onDispose { prefs.close() } }
            CompositionLocalProvider(
                LocalTvPreferences provides prefs, LocalTvEnvironment provides environment, LocalReducedMotion provides true,
            ) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("在电视上听音乐")
            assertEquals(1, nodes().count { "音乐库" in it.labels })
            awaitLabel("音乐库").press()
            val heading = awaitLabel("我的音乐")
            assertTrue(heading.boundsInRoot.top > awaitLabel("音乐库").boundsInRoot.bottom)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            send(KeyEvent.KEYCODE_MENU)
            assertEquals(true, awaitLabel("音乐库").config.getOrNull(SemanticsProperties.Focused))
            assertNotNull(control("账号与平台"))
            assertNotNull(control("设置"))
        }
    }

    @Test fun populatedCoverFlowTakesFocusAndOpensTheCenteredCover() {
        val stage = FocusRequester()
        val tracks = List(5) { Track("local:$it", "歌曲$it", "艺人") }
        val items = tracks.mapIndexed { index, track ->
            CoverFlowItem(track.id, null, track.title, "", emptyList(), CoverFlowTarget.TrackItem(track, tracks, index))
        }
        val opened = mutableListOf<String>()
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.size(900.dp, 506.dp).focusRequester(stage).focusGroup()) {
                    CoverFlowView(items, items.first().id, rememberCoverFlowPlayback(model()), false,
                        onFocus = {}, onPlay = {}, onOpen = { opened.add(it.id) })
                }
            }
        }) {
            awaitLabel("歌曲0")
            settle()
            assertTrue(stage.requestFocus())
            settle()
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_LEFT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(items[1].id), opened)
        }
    }

    @Test fun coverFlowNavigationAndRapidInputKeepTheRowInPlace() {
        val stage = FocusRequester()
        val bar = FocusRequester()
        val tracks = List(7) { Track("local:$it", "歌曲$it", "艺人") }
        val items = tracks.mapIndexed { i, song ->
            CoverFlowItem(song.id, null, song.title, song.artist, emptyList(), CoverFlowTarget.TrackItem(song, tracks, i))
        }
        val opened = mutableListOf<String>()
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides false) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(640.dp, 360.dp)) {
                    TvCoverFlowStage(stage, bar, true, true, 20.dp, 14.dp, navigation = {
                        TvControl({}, focusRequester = bar) { Text("顶栏") }
                    }) {
                        Box(Modifier.fillMaxSize().focusRequester(stage).focusGroup()) {
                            CoverFlowView(items, items.first().id, rememberCoverFlowPlayback(model()), false, bottomInset = 26.dp,
                                onFocus = {}, onPlay = {}, onOpen = { opened.add(it.id) })
                        }
                    }
                }
            }
        }) {
            awaitLabel("歌曲0")
            settle()
            assertTrue(stage.requestFocus())
            settle()
            fun cover() = requireNotNull(control("歌曲0, 艺人")).boundsInRoot
            val initial = cover()
            assertFalse(initial.isEmpty)
            assertTrue(awaitLabel("歌曲0").boundsInRoot.top > initial.bottom)
            val artist = awaitLabel("艺人").boundsInRoot
            assertTrue("Cover $initial, artist $artist", artist.bottom < 360f - 14f)
            send(KeyEvent.KEYCODE_DPAD_UP)
            settle()
            assertTrue("顶栏" in focused().labels)
            assertTrue(focused().boundsInRoot.bottom < initial.top)
            assertEquals(initial, cover())
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            settle()
            assertTrue(nodes().none { "顶栏" in it.labels })
            assertEquals(initial, cover())
            fun mouse(action: Int, y: Float, wheel: Float = 0f) {
                val now = android.os.SystemClock.uptimeMillis()
                val properties = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
                val point = MotionEvent.PointerCoords().apply {
                    this.x = 320f
                    this.y = y
                    setAxisValue(MotionEvent.AXIS_VSCROLL, wheel)
                }
                val event = MotionEvent.obtain(now, now, action, 1, arrayOf(properties), arrayOf(point),
                    0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
                try { dispatchGenericMotionEvent(event) } finally { event.recycle() }
            }
            mouse(MotionEvent.ACTION_HOVER_ENTER, 140f)
            mouse(MotionEvent.ACTION_HOVER_MOVE, 4f)
            settle()
            assertTrue(nodes().any { "顶栏" in it.labels })
            assertEquals(initial, cover())
            mouse(MotionEvent.ACTION_HOVER_MOVE, 150f)
            repeat(8) { settle() }
            assertTrue(nodes().none { "顶栏" in it.labels })
            assertEquals(initial, cover())
            // Four remote steps before the first animation frame, then reverse once.
            repeat(4) {
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
                dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
            }
            shadowOf(Looper.getMainLooper()).idleFor(96, TimeUnit.MILLISECONDS)
            (getChildAt(0) as RootForTest).measureAndLayoutForTest()
            assertTrue("The row should move before settling", cover().center.x < initial.center.x)
            send(KeyEvent.KEYCODE_DPAD_LEFT)
            send(KeyEvent.KEYCODE_DPAD_UP)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            repeat(5) { settle() }
            assertEquals(initial, requireNotNull(control("歌曲3, 艺人")).boundsInRoot)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(items[3].id), opened)
            mouse(MotionEvent.ACTION_SCROLL, 150f, -1f)
            repeat(5) { settle() }
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(items[3].id, items[4].id), opened)
        }
    }

    @Test fun coverFlowBackPopsOnlyOnceWithReducedMotion() = checkCoverFlowExit(reduced = true)

    @Test fun coverFlowExitKeepsOnlyOneBrowsePageDuringAnimation() = checkCoverFlowExit(reduced = false)

    private fun checkCoverFlowExit(reduced: Boolean) {
        lateinit var host: ComponentActivity
        render(true, content = {
            host = LocalActivity.current as ComponentActivity
            val prefs = remember(host) { TvPreferences(host) }
            DisposableEffect(prefs) { onDispose { prefs.close() } }
            CompositionLocalProvider(
                LocalTvPreferences provides prefs, LocalTvEnvironment provides environment, LocalReducedMotion provides reduced,
            ) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) { TvRootScreen(model(), null, {}) }
            }
        }) {
            awaitLabel("音乐库").press()
            awaitLabel("最近播放").press()
            repeat(2) { settle() }
            fun toggle(label: String) {
                requireNotNull(control(label)) { "Missing $label" }.press()
                repeat(2) { settle() }
                if (label == "切换到封面流") {
                    assertNull(control("切换到一般样式"))
                    send(KeyEvent.KEYCODE_DPAD_UP)
                    settle()
                }
                assertTrue("音乐库" in focused().labels)
            }
            toggle("切换到封面流")
            toggle("切换到一般样式")
            assertNotNull(control("切换到封面流"))
            toggle("切换到封面流")
            assertNotNull(control("切换到一般样式"))
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            settle()
            assertNull(control("切换到一般样式"))
            host.onBackPressedDispatcher.onBackPressed()
            awaitLabel("我的音乐")
            repeat(2) { settle() }
            assertEquals(true, awaitLabel("音乐库").config.getOrNull(SemanticsProperties.Focused))
            assertFalse(host.isFinishing)
        }
    }

    @Test fun tvPlaylistStartsLoadingOnEntryAndReleasesOnPop() {
        val entry = CatalogEntry(42, "测试歌单", "", null, CatalogKind.Playlists, MusicProvider.of("missing"))
        var navigation by mutableStateOf(PhoneNavigation().replace(PhoneDestination(PhoneTab.Home, collection = entry)))
        lateinit var player: CodaModel
        render(true, content = {
            player = model()
            rememberTvRouteTransition(player, navigation)
            // No adapter is installed. A completed failed read is distinguishable from the initial skeleton.
            val content = player.collectionContent(entry)
            Text(if (content.error != null && !content.loading) "可重试" else "未载入")
        }) {
            awaitLabel("可重试")
            navigation = navigation.openTvTab(PhoneTab.Home)
            awaitLabel("未载入")
            assertTrue(player.collectionContent(entry).loading)
        }
    }

    @Test fun downFromTvNavigationEntersSongsWithoutActivatingTheSearchField() {
        lateinit var host: ComponentActivity
        lateinit var player: CodaModel
        render(true, content = {
            host = LocalActivity.current as ComponentActivity
            player = model()
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) { TvRootScreen(player, null, {}) }
            }
        }) {
            awaitLabel("音乐库").press()
            awaitLabel("本地收藏").press()
            awaitLabel("在本地收藏中搜索") { player.localLibraryLoaded }
            val songs = List(18) { Track("local:$it", "曲目-$it", "艺人") }
            setState(player.references, "saved", songs)
            awaitLabel("曲目-0")
            settle()
            assertEquals(true, awaitLabel("音乐库").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(true, awaitLabel("曲目-0").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(true, awaitLabel("曲目-1").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_UP)
            assertEquals(true, awaitLabel("曲目-0").config.getOrNull(SemanticsProperties.Focused))
            host.onBackPressedDispatcher.onBackPressed()
            awaitLabel("我的音乐")
            settle()
            assertEquals(true, awaitLabel("音乐库").config.getOrNull(SemanticsProperties.Focused))
        }
    }

    @Test fun directionalSelectionActivatesTheFocusedTvSong() {
        val initial = FocusRequester()
        var played: String? = null
        render(true, content = {
            val player = model()
            val mode = rememberTvInputMode()
            CompositionLocalProvider(
                LocalTvEnvironment provides environment, LocalReducedMotion provides true,
                androidx.compose.ui.platform.LocalInputModeManager provides mode,
            ) {
                Column(Modifier.width(540.dp)) {
                    TvControl({}, focusRequester = initial) { Text("返回") }
                    for (name in listOf("第一首", "第二首")) {
                        TrackRow(Track("local:$name", name, "测试"), player, { played = name }, libraryStyle = true)
                    }
                }
            }
        }) {
            awaitLabel("第一首")
            assertTrue(initial.requestFocus())
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals("第二首", played)
        }
    }

    @Test fun verticalKeysMoveAwayFromTheSliderInsteadOfChangingPlayback() {
        val focus = FocusRequester()
        var commits = 0
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment) {
                Column {
                    PlayerSlider(remember { PlayerSliderState() }, .5f, "seek", 4.dp,
                        modifier = Modifier.focusRequester(focus)) { commits++ }
                    TvControl({}) { Text("Next row") }
                }
            }
        }) {
            awaitLabel("Next row")
            assertTrue(focus.requestFocus())
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertEquals(1, commits)
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(1, commits)
            assertEquals(true, awaitLabel("Next row").config.getOrNull(SemanticsProperties.Focused))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> setState(target: Any, name: String, value: T) {
        val field = target.javaClass.getDeclaredField(name + "\$delegate").apply { isAccessible = true }
        (field.get(target) as MutableState<T>).value = value
    }

    @Test fun exitChoiceIsSavedOnThisTv() {
        lateinit var prefs: TvPreferences
        render(true, content = {
            val host = requireNotNull(LocalActivity.current)
            prefs = remember { TvPreferences(host) }
            DisposableEffect(prefs) { onDispose { prefs.close() } }
            CompositionLocalProvider(LocalTvPreferences provides prefs, LocalTvEnvironment provides environment) {
                TvDisplaySettingsPage {}
            }
        }) {
            awaitLabel("每次询问")
            choose("播放时退出", "停止播放并退出")
            assertEquals(TvExitMode.Stop, prefs.exitMode)
            val reopened = TvPreferences(context)
            try {
                assertEquals(TvExitMode.Stop, reopened.exitMode)
                reopened.selectExitMode(TvExitMode.Background)
                settle()
                assertEquals(TvExitMode.Background, prefs.exitMode)
            } finally {
                reopened.close()
            }
        }
    }

    @Test fun exitAsksAndCancelKeepsPlaybackThenRemoteCanStop() = checkExit(TvExitMode.Ask)

    @Config(minSdk = 23, maxSdk = 24)
    @Test fun exitOnLegacyTv() {
        grantLegacyReceiverPermission()
        checkExit(TvExitMode.Ask)
    }

    @Test fun exitInBackgroundKeepsPlayback() = checkExit(TvExitMode.Background)
    @Test fun exitStopsWithoutPrompt() = checkExit(TvExitMode.Stop)

    private fun checkExit(mode: TvExitMode) {
        lateinit var host: ComponentActivity
        lateinit var model: CodaModel
        render(true, content = {
            host = LocalActivity.current as ComponentActivity
            model = model()
            val prefs = remember { TvPreferences(host).apply { selectExitMode(mode) } }
            DisposableEffect(prefs) { onDispose { prefs.close() } }
            CompositionLocalProvider(
                LocalTvPreferences provides prefs, LocalTvEnvironment provides environment, LocalReducedMotion provides true,
            ) {
                TvRootScreen(model, null, {})
            }
        }) {
            awaitLabel("在电视上听音乐")
            shadowOf(host).setIsTaskRoot(true)
            val deck = ExoPlayer.Builder(context).build()
            try {
                deck.playWhenReady = true
                PlaybackDeck.attach(deck) { null }
                model.clock.setForeground(true)
                settle()
                assertTrue(model.playbackRequested)
                fun back() {
                    host.onBackPressedDispatcher.onBackPressed()
                    settle()
                }
                awaitLabel("音乐库").press()
                awaitLabel("我的音乐")
                settle()
                back()
                awaitLabel("在电视上听音乐")
                assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                assertTrue(deck.playWhenReady)
                assertFalse(host.isFinishing)
                back()
                if (mode == TvExitMode.Ask) {
                    val decor = ShadowDialog.getLatestDialog().window!!.decorView as ViewGroup
                    val dialog = decor.descendants.filterIsInstance<RootForTest>().single()
                    dialog.measureAndLayoutForTest()
                    val buttons = dialog.semanticsOwner.rootSemanticsNode.walk()
                    assertTrue(buttons.any { "回到桌面继续播放" in it.labels })
                    assertTrue(buttons.any { "停止播放并退出" in it.labels })
                    assertTrue(buttons.any { "取消" in it.labels && it.config.getOrNull(SemanticsProperties.Focused) == true })
                    fun key(code: Int) {
                        val window = ShadowDialog.getLatestDialog()
                        assertTrue(window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
                        window.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                        settle()
                    }
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                    assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                    assertTrue(deck.playWhenReady)
                    assertFalse(host.isFinishing)
                    back()
                    key(KeyEvent.KEYCODE_DPAD_UP)
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                }
                assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
                assertEquals(mode == TvExitMode.Background, shadowOf(host).isTaskMovedToBack)
                assertEquals(mode == TvExitMode.Background, deck.playWhenReady)
                assertEquals(mode != TvExitMode.Background, host.isFinishing)
            } finally {
                model.clock.setForeground(false)
                PlaybackDeck.detach(deck)
                deck.release()
            }
        }
    }

    @Test fun nowPlayingIsReachableInTheTopRowAtEveryWidthWithoutASecondPlayer() = checkNowPlaying(environment)

    @Config(minSdk = 23, maxSdk = 24)
    @Test fun nowPlayingOnLegacyTv() {
        grantLegacyReceiverPermission()
        checkNowPlaying(environment.copy(lowEndTv = true, glassCap = GlassTier.Translucent))
    }

    private fun grantLegacyReceiverPermission() {
        // Robolectric on pre-O skips the install-time AndroidX signature permission.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }

    private fun checkNowPlaying(environment: TvEnvironment) {
        lateinit var host: ComponentActivity
        lateinit var player: CodaModel
        var screenWidth by mutableStateOf(900)
        val track = Track("local:top", "新歌测试", "演唱者", duration = 120_000L)
        render(true, content = {
            host = LocalActivity.current as ComponentActivity
            player = model()
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.wrapContentSize(Alignment.TopStart).size(screenWidth.dp, 506.dp)) {
                    TvRootScreen(player, null, {})
                }
            }
        }) {
            awaitLabel("在电视上听音乐")
            assertNull(control("播放中"))
            setState(player, "current", track)
            setState(player.clock, "transport", PlaybackTransport.Playing)
            for (width in listOf(900, 720, 576, 450, 400, 900)) {
                screenWidth = width
                settle()
                val now = requireNotNull(control("播放中")).boundsInRoot
                assertTrue("Missing visible title at ${width}dp", nodes().any { "播放中" in it.labels && it.boundsInRoot.width > 0f })
                assertTrue(now.width > 24f && now.top < 80f && now.right < width)
                assertNull(control("播放进度"))
                assertNull(control("上一首"))
                assertTrue(nodes().none { track.title in it.labels })
            }
            repeat(3) { send(KeyEvent.KEYCODE_DPAD_RIGHT) }
            assertEquals(true, control("播放中")?.config?.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitLabel(track.title)
            settle()
            val cover = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "tvPlayerCover" }
            assertEquals(450f, cover.boundsInRoot.center.x, 1.5f)
            assertTrue(cover.boundsInRoot.width > 285f)
            if (control("播放进度") == null) send(KeyEvent.KEYCODE_DPAD_UP)
            assertNotNull(control("播放进度"))
            assertNull(control("歌词"))
            assertNull(control("全屏歌词"))
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(true, control("待播")?.config?.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_MENU)
            assertNull(control("播放进度"))
            host.onBackPressedDispatcher.onBackPressed()
            settle()
            assertTrue(nodes().none { track.title in it.labels })
            assertEquals(true, control("播放中")?.config?.getOrNull(SemanticsProperties.Focused))
        }
    }

    @Test fun timelineTracksThePlayheadAndProtectsTheRemainingTimeAtBothEdges() {
        var fraction by mutableStateOf(0f)
        render(true, content = {
            Box(Modifier.wrapContentSize(Alignment.TopStart).width(540.dp)) {
                TvTimelineLabels("12:35", "−01:20", androidx.compose.ui.graphics.Color.White) { fraction }
            }
        }) {
            for (value in listOf(0f, .5f, 1f)) {
                fraction = value
                settle()
                val elapsed = awaitLabel("12:35").boundsInRoot
                val remaining = awaitLabel("−01:20").boundsInRoot
                assertEquals(540f, remaining.right, 1f)
                assertTrue(elapsed.left >= 0 && elapsed.right + 12 <= remaining.left)
                if (value == .5f) assertEquals(270f, elapsed.center.x, 1f)
            }
        }
    }

    @Test fun immersivePlaybackFocusLyricsInfoAndCollapse() {
        lateinit var host: ComponentActivity
        val track = Track("local:tv", "海岸线", "测试歌手", duration = 120_000L)
        lateinit var store: LyricsStore
        val doc = LyricDocument(List(12) { LyricLine(it * 5000L, "第${it + 1}行歌词") })
        val selection = LyricSelection(LyricSource.Embedded, null, doc, LyricMatch(100.0, LyricConfidence.Direct),
            LyricQuality.evaluate(doc, track.duration))
        var compact by mutableStateOf(false)
        var tab by mutableStateOf(TvPlayerInitialTab.Lyrics)
        var full by mutableStateOf(false)
        render(true, content = {
            host = LocalActivity.current as ComponentActivity
            val player = model()
            remember(player) {
                setState(player, "current", track)
                setState(player.clock, "transport", PlaybackTransport.Playing)
                store = player.lyricsStore
                setState(store, "snapshot", LyricsState(track.id, status = LyricStatus.Ready, selection = selection))
                true
            }
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                val viewport = if (compact) Modifier.size(576.dp, 344.dp) else Modifier.size(900.dp, 506.dp)
                Box(Modifier.wrapContentSize(Alignment.TopStart).then(viewport)) {
                    CodaMenuHost(Modifier.fillMaxSize()) {
                        TvNowPlayingScreen(
                            player, tab, full, { full = it },
                            remember { FocusRequester() }, {}, {}, onTabChange = { tab = it },
                        )
                    }
                }
            }
        }) {
            awaitLabel("海岸线")
            for (small in listOf(false, true)) {
                compact = small
                settle()
                val width = if (small) 576f else 900f
                fun cover() = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "tvPlayerCover" }.boundsInRoot
                val resting = cover()
                assertEquals(resting.width, resting.height, 1f)
                assertTrue(resting.width in (width * .27f)..(width * .30f))
                val lyrics = nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "syncedLyricsScroll" }
                assertTrue(lyrics.boundsInRoot.left in (width * .42f)..(width * .46f))
                assertNull(control("播放进度"))
                send(KeyEvent.KEYCODE_DPAD_DOWN)
                assertNotNull(awaitLabel("0:05"))
                assertNull(control("播放进度"))
                host.onBackPressedDispatcher.onBackPressed()
                settle()
                assertTrue(nodes().none { "0:05" in it.labels })
                send(KeyEvent.KEYCODE_DPAD_UP)
                val rail = requireNotNull(control("播放进度"))
                assertEquals("Focus after opening controls at width $width", true,
                    rail.config.getOrNull(SemanticsProperties.Focused))
                assertEquals(width / 2, rail.boundsInRoot.center.x, 1f)
                assertTrue(rail.boundsInRoot.width >= width * .9f)
                assertTrue(cover().top < resting.top)
                assertEquals(cover().width, resting.width, 0f)
                send(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(true, control("收藏")?.config?.getOrNull(SemanticsProperties.Focused))
                send(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(true, control("播放进度")?.config?.getOrNull(SemanticsProperties.Focused))
                send(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(true, control("歌词")?.config?.getOrNull(SemanticsProperties.Focused))
                send(KeyEvent.KEYCODE_DPAD_UP)
                assertEquals(true, control("播放进度")?.config?.getOrNull(SemanticsProperties.Focused))
                assertNotNull(control("全屏歌词"))
                assertNotNull(control("待播"))
                assertNull(control("上一首"))
                awaitLabel("信息").press()
                settle()
                assertEquals(TvPlayerInitialTab.Info, tab)
                assertNotNull(control("媒体音量"))
                assertNotNull(control("音源优选；当前实际音质"))
                assertNull(control("上一首"))
                shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
                settle()
                assertNotNull(control("播放进度"))
                host.onBackPressedDispatcher.onBackPressed()
                settle()
                assertEquals(TvPlayerInitialTab.Lyrics, tab)
                shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
                settle()
                assertNull(control("全屏歌词"))
                assertNull(control("播放进度"))
                assertTrue(nodes().none { "信息" in it.labels })
                assertEquals(resting, cover())
            }
            send(KeyEvent.KEYCODE_DPAD_UP)
            control("全屏歌词")!!.press()
            settle()
            assertTrue(full)
            assertNotNull(control("分栏视图"))
            shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
            settle()
            assertNull(control("分栏视图"))
            send(KeyEvent.KEYCODE_DPAD_UP)
            control("分栏视图")!!.press()
            settle()
            assertFalse(full)
            assertNull(control("发音和翻译"))
            val annotated = doc.copy(lines = doc.lines.map { it.copy(translation = "Translation") })
            setState(store, "snapshot", LyricsState(track.id, status = LyricStatus.Ready,
                selection = selection.copy(document = annotated)))
            settle()
            assertNotNull(control("发音和翻译"))
            setState(store, "snapshot", LyricsState(track.id, status = LyricStatus.Instrumental))
            settle()
            assertNull(control("发音和翻译"))
            assertNull(control("歌词"))
            assertNull(control("全屏歌词"))
            setState(store, "snapshot", LyricsState(track.id, status = LyricStatus.Ready, selection = selection))
            settle()
            assertNotNull(control("歌词"))
            assertEquals(TvPlayerInitialTab.Lyrics, tab)
            host.onBackPressedDispatcher.onBackPressed()
            settle()
            assertNull(control("播放进度"))
        }
    }

    @Test fun horizontalQueueCentersTheCurrentOccurrenceAndBrowsesWithoutPlaying() {
        val original = PlayerQueue.state.value
        val slots = (0..6).map { QueueSlot("slot-$it", Track("local:$it", "歌曲 $it", "歌手", duration = 60000)) }
        PlayerQueue.publish(slots, slots[3].id)
        try {
            render(true, content = {
                val player = model()
                remember(player) {
                    setState(player, "current", slots[3].track)
                    true
                }
                CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                    Box(Modifier.wrapContentSize(Alignment.TopStart).size(900.dp, 506.dp)) {
                        CodaMenuHost(Modifier.fillMaxSize()) {
                            TvNowPlayingScreen(player, TvPlayerInitialTab.Queue, false, {}, remember { FocusRequester() },
                                {}, {}, onTabChange = {})
                        }
                    }
                }
            }) {
                awaitLabel("待播队列")
                settle()
                fun item(index: Int) = nodes().single {
                    it.config.getOrNull(SemanticsProperties.TestTag) == "tvQueueItem-$index"
                }.boundsInRoot
                assertEquals(450f, item(3).center.x, 2f)
                assertTrue(item(2).right < item(3).left)
                send(KeyEvent.KEYCODE_DPAD_RIGHT)
                assertEquals(450f, item(4).center.x, 2f)
                assertEquals(slots[3].id, PlayerQueue.state.value.currentId)
                send(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(true, control("播放进度")?.config?.getOrNull(SemanticsProperties.Focused))
                assertNotNull(control("随机播放"))
            }
        } finally {
            PlayerQueue.publish(original.slots, original.currentId)
        }
    }

    @Test fun sourcePickerMovesBetweenPreferencesAndPlayableTiers() {
        val actions = mutableListOf<String>()
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                TvSourcePicker(rememberLazyListState(), close = { actions.add("close") },
                    preferences = {
                        item { SettingsLine("期望音质", "无损") { actions.add("preference") } }
                    },
                    sources = {
                        item { SourceActionRow("不可用", "", enabled = false) { actions.add("disabled") } }
                        item { SourceActionRow("本地无损", "已下载", enabled = true) { actions.add("local") } }
                    })
            }
        }) {
            val preference = awaitLabel("期望音质")
            val tier = awaitLabel("本地无损")
            assertTrue(preference.boundsInRoot.right < tier.boundsInRoot.left)
            settle()
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            send(KeyEvent.KEYCODE_DPAD_RIGHT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            send(KeyEvent.KEYCODE_DPAD_LEFT)
            send(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf("preference", "local", "preference"), actions)
        }
    }

    @Test fun heldConfirmTransfersFocusWithoutActivatingTheFirstMenuItem() {
        val anchor = FocusRequester()
        val option = FocusRequester()
        var opened = 0
        var clicked = 0
        var selected = 0
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Column(Modifier.width(420.dp)) {
                    TvControl({ clicked++ }, focusRequester = anchor, onMenuAction = {
                        opened++
                        option.requestFocus()
                    }) { Text("长按歌曲") }
                    Box(Modifier.focusRequester(option)) {
                        CodaMenuItem("下一首播放") { selected++ }
                    }
                }
            }
        }) {
            awaitLabel("长按歌曲")
            assertTrue(anchor.requestFocus())
            val center = KeyEvent.KEYCODE_DPAD_CENTER
            dispatchKeyEvent(KeyEvent(100L, 100L, KeyEvent.ACTION_DOWN, center, 0))
            shadowOf(Looper.getMainLooper()).idleFor(1200, TimeUnit.MILLISECONDS)
            dispatchKeyEvent(KeyEvent(100L, 1300L, KeyEvent.ACTION_UP, center, 0))
            settle()
            assertEquals(1, opened)
            assertEquals(0, selected)
            assertEquals(0, clicked)
            send(center)
            assertEquals(1, selected)
            assertTrue(anchor.requestFocus())
            send(center)
            assertEquals(1, clicked)
        }
    }

    @Test fun tvFocusBlockedPreventsFocusLeakageIntoBlockedSubtree() {
        val activeFocus = FocusRequester()
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Column(Modifier.size(400.dp, 300.dp)) {
                    TvControl({}, focusRequester = activeFocus) { Text("Active Control") }
                    Box(Modifier.tvFocusBlocked(true)) {
                        TvControl({}) { Text("Blocked Control") }
                    }
                }
            }
        }) {
            awaitLabel("Active Control")
            assertTrue(activeFocus.requestFocus())
            settle()
            assertEquals(true, awaitLabel("Active Control").config.getOrNull(SemanticsProperties.Focused))
            send(KeyEvent.KEYCODE_DPAD_DOWN)
            assertNotEquals(true, awaitLabel("Blocked Control").config.getOrNull(SemanticsProperties.Focused))
            assertEquals(true, awaitLabel("Active Control").config.getOrNull(SemanticsProperties.Focused))
        }
    }

    @Test fun tvTimelineKeyRepeatPreviewsAndCommitsOnceOnRelease() {
        val focus = FocusRequester()
        var commits = 0
        var lastCommit = -1f
        render(true, content = {
            CompositionLocalProvider(LocalTvEnvironment provides environment, LocalReducedMotion provides true) {
                Box(Modifier.size(500.dp, 80.dp)) {
                    PlayerSlider(
                        state = remember { PlayerSliderState() },
                        value = { 0.5f },
                        label = "tv-seek",
                        thickness = 6.dp,
                        modifier = Modifier.focusRequester(focus),
                        tvTimeline = true,
                    ) { target ->
                        commits++
                        lastCommit = target
                    }
                }
            }
        }) {
            settle()
            assertTrue(focus.requestFocus())
            settle()
            // Simulate holding DPAD_RIGHT with repeat counts 0, 1, 5 (0.02 + 0.03 + 0.05 = +0.10).
            dispatchKeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
            dispatchKeyEvent(KeyEvent(0L, 100L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 1))
            dispatchKeyEvent(KeyEvent(0L, 300L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, 5))
            settle()
            assertEquals("Key repeats should preview without spamming ExoPlayer seeks", 0, commits)
            dispatchKeyEvent(KeyEvent(0L, 350L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT, 0))
            settle()
            assertEquals(1, commits)
            assertEquals(0.60f, lastCommit, 0.005f)
        }
    }
}
