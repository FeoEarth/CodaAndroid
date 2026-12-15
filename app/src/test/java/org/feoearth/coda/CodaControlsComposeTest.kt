// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CodaControlsComposeTest : CodaSettingsComposeFixture() {
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [26], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
    fun compactDayPillIsVisibleInLazyList() = assertPill(wide = false)

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [35], qualifiers = "w900dp-h720dp-land-night-mdpi")
    fun wideNightPillIsVisibleInLazyList() = assertPill(wide = true)

    private fun assertPill(wide: Boolean) {
        var mode by mutableStateOf(PlaybackSourceMode.Automatic)
        render(wide, content = {
            SettingsList(Modifier, 16.dp, 0.dp) {
                item {
                    SettingsSection {
                        PlaybackSourcePreferenceRows(mode) { mode = it }
                    }
                }
            }
        }) {
            awaitLabel("自动")
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                for (option in PlaybackSourceMode.entries) {
                    awaitLabel(option.label).press()
                    // Paused vsync needs snapshot notifications between spring frames.
                    // A single 800ms jump can leave the previous pill under the new label.
                    repeat(50) {
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                    }
                    assertEquals(option, mode)
                    draw(Canvas(bitmap))
                    val segments = nodes().filter { it.config.getOrNull(SemanticsProperties.Selected) != null }
                    assertEquals(3, segments.size)
                    val selected = segments.single { it.config[SemanticsProperties.Selected] }
                    assertTrue(option.label in selected.labels)
                    // The regression had accessible labels and a zero-height pill. Sample above
                    // the glyphs to check the actual composited face, not just radio state.
                    fun brightness(index: Int): Int {
                        val bounds = segments[index].boundsInRoot
                        assertTrue(bounds.height >= 48f)
                        return Color.red(bitmap.getPixel(bounds.center.x.toInt(), bounds.top.toInt() + 10))
                    }
                    val active = brightness(option.ordinal)
                    val inactive = brightness((option.ordinal + 1) % segments.size)
                    assertTrue("Invisible $option ($active vs $inactive)", active > inactive + 8)
                }
            } finally { bitmap.recycle() }
        }
    }

    private fun ComposeView.sliders() = nodes().filter { it.config.getOrNull(SemanticsActions.SetProgress) != null }

    @Test @Config(sdk = [35], qualifiers = "w320dp-h720dp-port-night-mdpi")
    fun exactMenuAndSliderKeepNetworkTargetAndPreciseQuality() {
        var settings by mutableStateOf(PlaybackPreferenceSettings(
            wifi = PlaybackQualityTarget(AudioQuality.Higher),
            cellular = PlaybackQualityTarget(AudioQuality.Standard, highest = true),
            activeNetwork = PlaybackNetwork.Wifi,
        ))
        val changes = mutableListOf<PlaybackQualityTarget>()
        render(wide = false, content = {
            SettingsList(Modifier, 16.dp, 0.dp) {
                item {
                    PlaybackQualitySection(settings, {}) { network, current, next ->
                        assertEquals(PlaybackNetwork.Wifi, network)
                        assertEquals(settings.wifi, current)
                        changes.add(next)
                        settings = settings.copy(wifi = next)
                    }
                }
            }
        }) {
            awaitLabel("192 kbps")
            assertEquals(listOf(1f, 6f), sliders().map { it.config[SemanticsProperties.ProgressBarRangeInfo].current })
            val wifi = sliders().first().config
            assertEquals(5, wifi[SemanticsProperties.ProgressBarRangeInfo].steps)
            assertTrue(wifi[SemanticsProperties.StateDescription].contains("192 kbps"))
            val adjust = requireNotNull(wifi[SemanticsActions.SetProgress].action)
            assertFalse(adjust(1.1f))
            assertTrue(adjust(3.3f))
            awaitLabel("无损")
            assertEquals(listOf(PlaybackQualityTarget(AudioQuality.Lossless)), changes)
            choose("Wi-Fi", "沉浸环绕声")
            awaitLabel("沉浸环绕声")
            assertEquals(AudioQuality.Spatial, settings.wifi.quality)
            assertEquals(1, sliders().size)
            choose("Wi-Fi", "高品质 · 320 kbps")
            awaitLabel("320 kbps")
            assertEquals(2, sliders().size)
            assertEquals(AudioQuality.Extra, settings.wifi.quality)
            assertEquals(PlaybackQualityTarget(AudioQuality.Standard, highest = true), settings.cellular)
        }
    }

    @Test @Config(sdk = [26], qualifiers = "w320dp-h720dp-port-notnight-mdpi")
    fun draggingPreviewsThenCommitsOnceAndCancellationRestoresOriginalStop() {
        var value by mutableIntStateOf(0)
        val changes = mutableListOf<Int>()
        render(wide = false, content = {
            SettingsList(Modifier, 16.dp, 0.dp) {
                item {
                    SettingsHeading("音质")
                    CodaSlider(value, playbackQualityStops.indices, "期望音质", value.toString(), { value = it }, changes::add,
                        tickLabels = playbackQualityStops.map { it.label })
                }
            }
        }) {
            awaitLabel("音质")
            val bounds = sliders().single().boundsInRoot
            val now = SystemClock.uptimeMillis()
            fun touch(action: Int, fraction: Float) {
                val x = bounds.left + bounds.width * fraction
                val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, x, bounds.top + 18f, 0)
                try { dispatchTouchEvent(event) } finally { event.recycle() }
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
            }
            touch(MotionEvent.ACTION_DOWN, .08f)
            touch(MotionEvent.ACTION_MOVE, .99f)
            assertEquals(6, value)
            assertTrue(changes.isEmpty())
            touch(MotionEvent.ACTION_CANCEL, .99f)
            assertEquals(0, value)
            assertTrue(changes.isEmpty())
            touch(MotionEvent.ACTION_DOWN, .08f)
            touch(MotionEvent.ACTION_MOVE, .5f)
            touch(MotionEvent.ACTION_UP, .5f)
            assertEquals(listOf(3), changes)
        }
    }
}
