// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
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
@Config(application = Application::class, sdk = [26, 35], qualifiers = "w320dp-h720dp-port-mdpi")
class PriorityDragSettingsTest : CodaSettingsComposeFixture() {
    @Test fun groupFollowsTouchBeforeOneCommitAndScrollsWhileHeldAtEdge() {
        val reduced = Build.VERSION.SDK_INT == 26
        var order by mutableStateOf(listOf("A", "B", "C", "D", "E", "F", "G"))
        val moves = mutableListOf<Pair<String, Int>>()
        var rowCompositions = 0
        val apply: (String, Int) -> Unit = { id, delta ->
            moves += id to delta
            val from = order.indexOf(id)
            order = order.toMutableList().apply { add(from + delta, removeAt(from)) }
        }
        render(false, content = {
            @Composable fun Cards() {
                PriorityColumn(order, true, apply, gap = 10.dp) { _, id ->
                    SideEffect { rowCompositions++ }
                    Box(Modifier.height(if (id == "B") 56.dp else 50.dp)) { Text("平台$id") }
                    if (id == "A") Box(Modifier.height(42.dp)) { Text("第二个账号") }
                }
            }
            CompositionLocalProvider(LocalReducedMotion provides reduced) {
                Box {
                    if (reduced) AccountScrollColumn(320.dp, 0.dp) { Cards() }
                    else SettingsList(Modifier.height(320.dp), 16.dp, 0.dp) { item { Cards() } }
                }
            }
        }) {
            fun settle(ms: Long) {
                // Traversals are paused in this fixture. Deliver frames while the finger is stationary.
                var remaining = ms
                while (remaining > 0L) {
                    Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(minOf(16L, remaining), TimeUnit.MILLISECONDS)
                    (getChildAt(0) as RootForTest).measureAndLayoutForTest()
                    remaining -= 16L
                }
            }
            var down = 0L
            fun touch(action: Int, y: Float) {
                if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 120f, y, 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
                settle(24)
            }
            val start = awaitLabel("平台A").boundsInRoot.top
            val second = awaitLabel("第二个账号").boundsInRoot.top
            val neighbour = awaitLabel("平台B").boundsInRoot.top
            touch(MotionEvent.ACTION_DOWN, second + 10)
            touch(MotionEvent.ACTION_MOVE, second + 35)
            settle(48)
            val before = rowCompositions
            for (i in 1..12) touch(MotionEvent.ACTION_MOVE, second + 34 + 4 * i)
            settle(170)
            assertEquals(before, rowCompositions)
            val shift = awaitLabel("平台A").boundsInRoot.top - start
            assertEquals(72f, shift, 2f)
            assertEquals(shift, awaitLabel("第二个账号").boundsInRoot.top - second, 2f)
            assertTrue(awaitLabel("平台B").boundsInRoot.top < neighbour - 50)
            assertTrue(moves.isEmpty())
            touch(MotionEvent.ACTION_UP, second + 82)
            settle(720)
            assertEquals(listOf("A" to 1), moves)
            assertEquals(start, awaitLabel("平台B").boundsInRoot.top, 1f)
            assertEquals(start + 66f, awaitLabel("平台A").boundsInRoot.top, 1f)

            touch(MotionEvent.ACTION_DOWN, start + 12)
            touch(MotionEvent.ACTION_MOVE, start + 50)
            touch(MotionEvent.ACTION_MOVE, start + 195)
            touch(MotionEvent.ACTION_CANCEL, start + 195)
            settle(640)
            assertEquals(1, moves.size)
            assertEquals(start, awaitLabel("平台B").boundsInRoot.top, 1f)

            touch(MotionEvent.ACTION_DOWN, start + 12)
            touch(MotionEvent.ACTION_MOVE, start + 48)
            touch(MotionEvent.ACTION_MOVE, 315f)
            settle(800)
            assertEquals(1, moves.size)
            touch(MotionEvent.ACTION_UP, 315f)
            settle(720)
            assertEquals(2, moves.size)
            assertEquals("B" to 6, moves.last())
            assertTrue(awaitLabel("平台B").boundsInRoot.height > 0f)
        }
    }
}
