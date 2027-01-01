// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w320dp-h720dp-port-mdpi")
class TvRemotePadTest : CodaSettingsComposeFixture() {
    @Test fun motionCalibrationAndBufferedClicksUseWebPointerUnits() {
        val motion = TvPhoneMotion()
        val gravity = floatArrayOf(0f, 9.81f, 0f)
        fun sample(n: Int, y: Float) = motion.sample(n * 20_000_000L, 0f, y, 0f, gravity, 0, .8f)
        repeat(30) { assertEquals(Offset.Zero, sample(it, .002f)) }
        assertTrue(motion.calibrated)
        assertEquals(Offset.Zero, sample(30, .01f))
        val turn = sample(31, -.2f)
        assertTrue(turn.x > 40f && turn.y == 0f)
        val sent = mutableListOf<TvPointerEvent>()
        val buffer = TvPointerBuffer { sent.add(it) }
        val options = TvPointerOptions(speed = 150, smooth = 40)
        buffer.move(Offset(12f, -2f), false, options)
        buffer.move(Offset(8f, -8f), false, options)
        buffer.command("click")
        buffer.move(Offset(0f, 900f), true, options)
        buffer.command("hold")
        assertEquals(listOf(TvPointerEvent("move", 30, -15, 40), TvPointerEvent("click"),
            TvPointerEvent("scroll", 0, 800, 40), TvPointerEvent("hold")), sent)
    }

    @Test fun padMatchesWebSpeedDirectionChangesAndFlickCutoff() {
        val speed = TvPadVelocity()
        speed.record(10, Offset.Zero)
        assertEquals(40f, speed.record(60, Offset(5f, 0f)), .01f)
        assertEquals(18f, speed.record(110, Offset(210f, 0f)), .01f)
        assertEquals(3, speed.coast(120, "right").size)
        assertTrue(speed.coast(120, "left").isEmpty())
        assertTrue(speed.coast(200, "right").isEmpty())
        val swipe = TvPadSwipe(8f, 32f)
        assertEquals(TvRemoteKey("down", 1), swipe.move(Offset(0f, 32f)))
        assertEquals(TvRemoteKey("right", 1), swipe.move(Offset(44f, 2f)))
    }

    @Test fun swipeLocksAxisRetainsRemainderAndCapsEachPacket() {
        val swipe = TvPadSwipe(8f, 32f)
        assertNull(swipe.move(Offset(1f, 2f)))
        assertFalse(swipe.dragging)
        assertNull(swipe.move(Offset(24f, 5f)))
        assertTrue(swipe.dragging)
        assertEquals(TvRemoteKey("right", 2), swipe.move(Offset(55f, 70f)))
        assertEquals(TvRemoteKey("right", 1), swipe.move(Offset(17f, 1f)))
        assertNull(swipe.move(Offset(29f, 0f)))
        assertEquals(TvRemoteKey("left", 1), swipe.move(Offset(-32f, 0f)))
        assertEquals(TvRemoteKey("left", 4), swipe.move(Offset(-240f, 0f)))
    }

    @Test fun edgeTapSwipeHoldAndCancellationDoNotEmitExtraSelects() {
        val keys = mutableListOf<TvRemoteKey>()
        render(false, {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TvRemotePad { key, count -> keys += TvRemoteKey(key, count) }
                Spacer(Modifier.height(900.dp))
            }
        }) {
            awaitLabel("轻点确认")
            var start = 0L
            fun touch(action: Int, x: Int, y: Int) {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) start = now
                val event = MotionEvent.obtain(start, now, action, x.toFloat(), y.toFloat(), 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
                shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
            }
            touch(MotionEvent.ACTION_DOWN, 160, 96)
            touch(MotionEvent.ACTION_UP, 160, 96)
            touch(MotionEvent.ACTION_DOWN, 28, 96)
            touch(MotionEvent.ACTION_UP, 28, 96)
            touch(MotionEvent.ACTION_DOWN, 160, 28)
            touch(MotionEvent.ACTION_MOVE, 165, 96)
            touch(MotionEvent.ACTION_UP, 165, 96)
            touch(MotionEvent.ACTION_DOWN, 160, 96)
            touch(MotionEvent.ACTION_CANCEL, 160, 96)
            touch(MotionEvent.ACTION_DOWN, 160, 96)
            shadowOf(Looper.getMainLooper()).idleFor(900, TimeUnit.MILLISECONDS)
            touch(MotionEvent.ACTION_UP, 160, 96)
            assertEquals(listOf(TvRemoteKey("center", 1), TvRemoteKey("left", 1),
                TvRemoteKey("down", 2), TvRemoteKey("long_center", 1)), keys)
        }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun compactRemoteShowsNavigationBeforePlaybackAndReflectsTvState() {
        val client = TvRemoteClient(RuntimeEnvironment.getApplication())
        val tv = SavedTvEndpoint("客厅电视", "192.168.1.8", 41890, "living", "")
        val state = TvRemoteSessionState(activeTv = tv, connected = true, coverFlowAvailable = false, playback =
            TvRemotePlaybackSnapshot(hasTrack = true, title = "测试曲目", playing = true, volume = .42f))
        var opened = false
        render(false, {
            CompositionLocalProvider(LocalReducedMotion provides true) {
                Box(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                    RemoteSurface(client, state, separateTransport = false, sameOutput = false,
                        onFollow = {}, onDevices = { opened = true }) {}
                }
            }
        }) {
            val track = awaitLabel("测试曲目")
            fun control(label: String) = nodes().first { label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertTrue(control("返回").boundsInRoot.bottom <= track.boundsInRoot.top)
            assertTrue("Mini player bounds ${track.boundsInRoot}", track.boundsInRoot.bottom <= height)
            assertTrue(control("电视快捷操作").boundsInRoot.right <= width)
            assertTrue(nodes().any { "暂停" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() })
            awaitLabel("42%")
            track.press()
            awaitLabel("待播队列")
            assertFalse(opened)
        }
    }
}
