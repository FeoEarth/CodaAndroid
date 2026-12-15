// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.RenderNode
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSourceSceneTest : CodaSettingsComposeFixture() {
    @Test fun scrollSourcesOnBackdrop() = exercise(GlassTier.Full)
    @Test fun scrollSourcesOnHaze() = exercise(GlassTier.Haze)

    private fun exercise(expected: GlassTier) {
        var mode by mutableStateOf(PlaybackSourceMode.Automatic)
        var parent: GlassScene? = null
        var tier = GlassTier.Translucent
        render(false, content = {
            val host = requireNotNull(LocalActivity.current)
            val controller = remember(host) {
                host.getSharedPreferences("liquid-glass", 0).edit()
                    .putString("stable-backdrop-1-35", expected.name).apply()
                GlassController(host)
            }
            DisposableEffect(controller) {
                controller.start()
                controller.visibility(true, true)
                onDispose { controller.stop() }
            }
            tier = controller.runtime.tier
            CompositionLocalProvider(LocalGlassController provides controller) {
                CodaMenuHost(Modifier, captureContents = false, isolateScene = true) {
                    parent = LocalGlassScene.current
                    SettingsList(Modifier.glassSource(), 20.dp, 0.dp) {
                        items(12) { SettingsLine("前面的项目$it") }
                        item("sources") {
                            SettingsSection("音源", footer = playbackSourceNote(mode)) {
                                PlaybackSourcePreferenceRows(mode) { mode = it }
                                SettingsLine("第三方音源")
                            }
                        }
                        items(12) { SettingsLine("后面的项目$it") }
                    }
                }
            }
        }) {
            awaitLabel("前面的项目0") { tier == expected }
            assertEquals(expected, tier)
            val node = RenderNode("settings")
            node.setPosition(0, 0, width, height)
            fun record() {
                val canvas = node.beginRecording()
                try {
                    assertTrue(canvas.isHardwareAccelerated)
                    draw(canvas)
                } finally {
                    node.endRecording()
                }
            }
            for (option in PlaybackSourceMode.entries) {
                record()
                scrollTo(12)
                awaitLabel(option.label).press()
                repeat(3) {
                    awaitLabel(option.label)
                    record()
                }
                val window = requireNotNull(parent)
                if (expected.usesBackdrop) {
                    assertFalse("The selector must not sample its parent LazyColumn",
                        requireNotNull(window.recording).hasConsumers)
                }
                assertEquals(option, mode)
                scrollTo(24)
                record()
                scrollTo(0)
            }
        }
    }
}
