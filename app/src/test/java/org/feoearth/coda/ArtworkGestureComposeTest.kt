// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
class ArtworkGestureComposeTest : CodaSettingsComposeFixture() {
    @Test fun tapHorizontalDragVerticalDismissAndCancellationAreExclusive() {
        val motion = ArtworkSwipeMotion(260f)
        val plan = ArtworkSwipePlan(260f, 1f, ArtworkNeighbors("b", "a", "c"))
        val events = mutableListOf<String>()
        render(false, content = {
            Box(Modifier.fillMaxSize().playerVerticalDrag(true, direction = 1,
                onEnd = { _, _ -> events.add("dismiss") }), contentAlignment = Alignment.Center) {
                Box(Modifier.size(260.dp).clickable { events.add("album") }.artworkDrag(plan, motion) {
                    if (it != null) events.add(it.label)
                    motion.offset = 0f
                }, contentAlignment = Alignment.Center) { Text("Artwork") }
            }
        }) {
            val center = awaitLabel("Artwork").boundsInRoot.center
            fun gesture(dx: Float, dy: Float, cancel: Boolean = false) {
                val down = SystemClock.uptimeMillis()
                fun send(action: Int, x: Float, y: Float) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, center.x + x, center.y + y, 0)
                    try { dispatchTouchEvent(event) } finally { event.recycle() }
                }
                send(MotionEvent.ACTION_DOWN, 0f, 0f)
                if (dx != 0f || dy != 0f) send(MotionEvent.ACTION_MOVE, dx, dy)
                if (dx != 0f) assertEquals(dx, motion.offset, .01f)
                send(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP, dx, dy)
                assertEquals(0f, motion.offset, .01f)
            }
            gesture(0f, 0f)
            gesture(-100f, 6f)
            gesture(100f, 4f)
            gesture(0f, 100f)
            gesture(-100f, 0f, cancel = true)
            assertEquals(listOf("album", "下一首", "上一首", "dismiss"), events)
        }
    }
}
