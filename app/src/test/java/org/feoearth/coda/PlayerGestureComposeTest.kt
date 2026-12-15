// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
class PlayerGestureComposeTest : CodaSettingsComposeFixture() {
    @Test
    @Config(qualifiers = "w900dp-h720dp-land-mdpi")
    fun interruptSidebarAndRevisitTabsWithoutShowingThePreviousPageOrJumpingToTheDestination() {
        var tab by mutableStateOf(PhoneTab.Home)
        var position: () -> Int? = { null }
        val mounted = mutableSetOf<PhoneTab>()
        render(true, content = {
            CompositionLocalProvider(LocalReducedMotion provides false) {
                val list = rememberLazyListState()
                val move = rememberSidebarIndicator(list, tab.name)
                SideEffect { position = { move.top(list) } }
                Row {
                    LazyColumn(Modifier.width(200.dp), state = list, contentPadding = PaddingValues(top = 4.dp)) {
                        PhoneTab.entries.forEach { entry ->
                            item(key = entry.name) { Text(entry.name, Modifier.height(56.dp)) }
                        }
                    }
                    RetainedPhoneTabs(tab, Modifier.weight(1f), settings = null, slide = false) { page, visible ->
                        SideEffect { if (visible) mounted.add(page) else mounted.remove(page) }
                        Text("Page " + page.name)
                    }
                }
            }
        }) {
            awaitLabel("Page Home") { position() != null }
            fun sample(): Int {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                (getChildAt(0) as RootForTest).measureAndLayoutForTest()
                assertEquals(setOf(tab), mounted)
                assertTrue(nodes().any { "Page " + tab.name in it.labels })
                return requireNotNull(position())
            }
            assertEquals(4, sample())
            tab = PhoneTab.Library
            val forward = List(8) { sample() }
            assertTrue("initial jump $forward", forward.first() < 16)
            assertTrue("no spring $forward", forward.last() in 10..115)
            assertTrue(forward.zipWithNext().all { (a, b) -> b >= a })
            tab = PhoneTab.Home
            val reverse = List(42) { sample() }
            assertTrue("interrupted $forward $reverse", kotlin.math.abs(reverse.first() - forward.last()) < 24)
            assertEquals(4, reverse.last())
            tab = PhoneTab.Explore
            assertEquals(60, List(42) { sample() }.last())
        }
    }

    @Test
    @Config(qualifiers = "w900dp-h720dp-land-mdpi")
    fun widePlayerClipsItsFixedForegroundAtTheMovingShellOrigin() {
        lateinit var shared: PlayerSharedLayout
        render(true, content = {
            val scope = rememberCoroutineScope()
            val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
            shared = remember(window) {
                val motion = PlayerSharedMotion(scope, false)
                motion.dock = PlayerDockAnchor(Rect(180f, 640f, 720f, 704f), window)
                motion.pull(-480f, 640f)
                PlayerSharedLayout(motion, true, true, PlayerMotionStyle.Pad, window)
            }
            Box(Modifier.fillMaxSize().then(shared.shellLayer)) {
                Box(Modifier.fillMaxSize().then(shared.foregroundLayer)
                    .onGloballyPositioned { shared.cover.fullViewport = it }) { Text("Wide") }
            }
        }) {
            awaitLabel("Wide") { shared.cover.fullViewport != null }
            val viewport = requireNotNull(shared.cover.fullViewport)
            assertEquals(Offset(45f, 160f), viewport.localToRoot(Offset.Zero))
            assertEquals(Offset(345f, 360f), viewport.localToRoot(Offset(300f, 200f)))
        }
    }

    @Test fun dockAndFullPlayerCanSeekCancelAndInterruptEachOther() {
        lateinit var motion: PlayerSharedMotion
        render(false, content = {
            val scope = rememberCoroutineScope()
            motion = remember { PlayerSharedMotion(scope, false) }
            val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
            Box(Modifier.fillMaxSize()) {
                val shared = remember(window) { PlayerSharedLayout(motion, false, true, PlayerMotionStyle.PhonePortrait, window) }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    PlayerMiniSurface(shared, 52.dp, true, {}) {
                        Row(Modifier.height(52.dp)) {
                            Text("Mini", Modifier.playerElement(PlayerElement.Title))
                            Box(Modifier.playerElement(PlayerElement.Playback)) { PlaybackGlyph(false, 23.dp, Color.Black) }
                        }
                    }
                    if (motion.showPlayer) {
                        CompositionLocalProvider(LocalPlayerEndpoint provides PlayerEndpoint(shared, mini = false)) {
                            Box(Modifier.fillMaxSize().then(shared.shellLayer)) {
                                Column(Modifier.fillMaxSize().then(shared.foregroundLayer)
                                    .onGloballyPositioned { shared.cover.fullViewport = it }) {
                                    Text("Full", Modifier.playerElement(PlayerElement.Title))
                                    Box(Modifier.playerElement(PlayerElement.Playback)) { PlaybackGlyph(true, 46.dp, Color.White) }
                                }
                            }
                        }
                    }
                    if (motion.moving) PlayerElementOverlay(shared, Modifier.matchParentSize())
                }
            }
        }) {
            fun advance(frames: Int) = repeat(frames) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
            }
            awaitLabel("Mini")
            motion.pull(-150f, 500f)
            assertEquals(.3f, motion.frame.open, .002f)
            advance(10)
            assertEquals(.3f, motion.frame.open, .002f)
            motion.pull(-305f, 500f)
            advance(4)
            assertEquals(.61f, motion.frame.open, .002f)
            motion.cancelPull()
            awaitLabel("Mini") { !motion.moving }
            assertFalse(motion.settledOpen)
            motion.request(true, reduceMotion = false)
            advance(8)
            assertTrue(motion.frame.open in .001f.. .999f)
            motion.request(false, reduceMotion = false)
            advance(5)
            motion.request(true, reduceMotion = false)
            awaitLabel("Full") { !motion.moving }
            assertEquals(1f, motion.frame.open, 0f)
            motion.pull(250f, 500f)
            advance(7)
            assertEquals(.5f, motion.frame.open, .002f)
            motion.release(true, -100f, false)
            awaitLabel("Full") { !motion.moving }
            motion.pull(210f, 500f)
            motion.request(false, reduceMotion = true)
            awaitLabel("Mini") { !motion.moving }
            assertEquals(0f, motion.frame.open, 0f)
        }
    }
}
