// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import android.graphics.Color as Pixel

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassPlayerSliderTest : CodaSettingsComposeFixture() {
    private fun advance(ms: Long = 32) {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    }

    private fun ComposeView.frame(): Bitmap = renderGlassFrame(width, height, ::draw)

    @Test fun fingerOwnsPreviewUntilRelease() = exercise(GlassTier.Full, LayoutDirection.Ltr)
    @Test fun mirroredCroppedInput() = exercise(GlassTier.Reduced, LayoutDirection.Rtl)

    private fun exercise(tier: GlassTier, direction: LayoutDirection) {
        var reducedMotion by mutableStateOf(false)
        var external by mutableFloatStateOf(.25f)
        var track by mutableIntStateOf(0)
        var state = PlayerSliderState()
        var source: GlassRecording? = null
        var commits = 0
        var cancellations = 0
        var swap by mutableStateOf(false)
        var actualTier = GlassTier.Translucent
        render(false, content = {
            CompositionLocalProvider(LocalLayoutDirection provides direction, LocalReducedMotion provides reducedMotion) {
                TestGlassScene(tier) {
                    actualTier = requireNotNull(LocalGlassController.current).runtime.tier
                    source = LocalGlassScene.current?.recording
                    Box(Modifier.fillMaxSize()) {
                        Spacer(Modifier.matchParentSize().graphicsLayer {}.glassSource().drawBehind {
                            val red = Color(0xffb52020)
                            val blue = Color(0xff2020b5)
                            drawRect(if (swap) red else blue)
                            drawRect(if (swap) blue else red, Offset.Zero, Size(size.width / 2, size.height))
                        })
                        Column {
                            key(track) {
                                state = remember { PlayerSliderState() }
                                PlayerSlider(state, external, "slider", 5.dp,
                                    cancel = { cancellations++ }) { external = it; commits++ }
                            }
                            Text("Ready")
                        }
                    }
                }
            }
        }) {
            awaitLabel("Ready") { tier == actualTier }
            val background = requireNotNull(source)
            assertFalse(background.hasConsumers)
            var down = 0L
            fun send(action: Int, x: Int, y: Int = 15) {
                if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
            }
            fun expect(x: Int) {
                val fraction = (if (direction == LayoutDirection.Ltr) x else width - x).toFloat() / width
                assertTrue(state.touching)
                assertEquals(fraction, state.position(external), .0001f)
                assertEquals((fraction * 32000).toLong(), state.elapsed(0, 32000))
                val range = nodes().firstNotNullOf { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }
                assertEquals(fraction, range.current, .0001f)
            }
            frame()
            send(MotionEvent.ACTION_DOWN, 48)
            repeat(16) { advance() }
            expect(48)
            assertTrue(background.hasConsumers)
            frame()
            advance()
            val a = frame()
            assertTrue(Pixel.red(a.getPixel(48, 10)) > Pixel.blue(a.getPixel(48, 10)))
            val start = background.samplingRevision
            var prior = 48
            for (x in listOf(248, 62, 271, width, 0, 240)) {
                send(MotionEvent.ACTION_MOVE, x)
                external = if (x > 160) .02f else .97f
                advance()
                expect(x)
                val b = frame()
                val cx = x.coerceIn(0, width - 1)
                // At y=10 there is no track. The only moving material is the glass handle.
                val pixel = b.getPixel(cx, 10)
                assertTrue(Pixel.green(pixel) > 38)
                assertEquals(cx < width / 2, Pixel.red(pixel) > Pixel.blue(pixel))
                assertTrue(Pixel.green(b.getPixel(prior, 10)) <= 34)
                prior = cx
                if (x in 25 until width - 25) {
                    val left = Pixel.green(b.getPixel(x - 24, 15))
                    val right = Pixel.green(b.getPixel(x + 24, 15))
                    assertEquals(direction == LayoutDirection.Ltr, left > right)
                    assertTrue(maxOf(left, right) >= 245)
                }
            }
            val requests = background.samplingRevision - start
            println("Background capture invalidations for six moves at $tier: $requests")
            if (tier == GlassTier.Full) assertEquals(0L, requests) else assertTrue(requests >= 6L)
            swap = true
            advance()
            frame()
            advance()
            val changed = frame()
            assertTrue(Pixel.red(changed.getPixel(240, 10)) > Pixel.blue(changed.getPixel(240, 10)))
            send(MotionEvent.ACTION_UP, 240)
            assertFalse(state.touching)
            assertEquals(1, commits)
            val committed = external
            external = .42f
            advance(48)
            assertEquals(committed, state.position(external), 0f)
            // Re-grab during the shrink, then cancel. The old release must not clear
            // the new preview and the external clock must win after cancellation.
            send(MotionEvent.ACTION_DOWN, 180)
            send(MotionEvent.ACTION_MOVE, 200)
            advance(220)
            expect(200)
            send(MotionEvent.ACTION_CANCEL, 200)
            advance(400)
            assertFalse(background.hasConsumers)
            assertFalse(state.touching)
            assertEquals(1, cancellations)
            assertEquals(external, state.position(external), 0f)
            send(MotionEvent.ACTION_DOWN, 40)
            send(MotionEvent.ACTION_MOVE, 46, 100)
            send(MotionEvent.ACTION_UP, 46, 100)
            advance()
            assertFalse(state.touching)
            assertEquals(2, cancellations)
            send(MotionEvent.ACTION_DOWN, 40)
            send(MotionEvent.ACTION_MOVE, 180)
            track++
            advance()
            send(MotionEvent.ACTION_UP, 210)
            advance()
            assertFalse(state.touching)
            assertEquals(1, commits)
            reducedMotion = true
            advance()
            send(MotionEvent.ACTION_DOWN, 160)
            advance(64)
            expect(160)
            assertTrue(background.hasConsumers)
            send(MotionEvent.ACTION_UP, 160)
            advance(64)
            assertFalse(background.hasConsumers)
            assertEquals(.5f, external, 0f)
            assertEquals(2, commits)
            assertEquals(tier, actualTier)
        }
    }
}
