// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.RenderNode
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassLayerReuseTest : CodaSettingsComposeFixture() {
    @Test fun fullResolutionReusesOneRecording() = countLayers(GlassTier.Full, 1)
    @Test fun downsamplingKeepsCroppedLayers() = countLayers(GlassTier.Reduced, 4)
    @Test fun reducedTransparencyReleasesAllLayers() = countLayers(GlassTier.Full, 0, reduce = true)

    @Test fun pendingPopupAndTierChangeKeepTheDockAndBackdropRegistered() {
        var popup by mutableStateOf(false)
        lateinit var current: GlassRecording
        lateinit var dock: GlassSample
        lateinit var controller: GlassController
        render(false, content = {
            val activity = requireNotNull(LocalActivity.current)
            controller = remember(activity) {
                activity.getSharedPreferences("liquid-glass", 0).edit()
                    .putString("stable-backdrop-1-35", GlassTier.Reduced.name).apply()
                GlassController(activity)
            }
            DisposableEffect(controller) {
                controller.start()
                controller.visibility(true, true)
                onDispose { controller.stop() }
            }
            CompositionLocalProvider(LocalGlassController provides controller) {
                val scene = rememberGlassScene()
                val recording = scene.recording ?: return@CompositionLocalProvider
                current = recording
                dock = requireNotNull(rememberGlassSample(recording, 12f))
                Spacer(Modifier.size(48.dp).then(dock.modifier))
                if (popup) {
                    TrackCodaOverlayVisibility()
                    // Window has been created but hasn't reported its screen coordinates yet.
                    rememberGlassSample(recording, 28f)
                }
                Text("${controller.runtime.tier} / $popup")
            }
        }) {
            awaitLabel("Reduced / false")
            val scene = current
            val before = dock
            val revision = current.samplingRevision
            popup = true
            awaitLabel("Reduced / true")
            assertEquals(revision, scene.samplingRevision)
            assertSame(before, dock)
            controller.setMode(GlassMode.On)
            awaitLabel("Full / true")
            assertSame(scene, current)
            assertSame(before, dock)
            popup = false
            awaitLabel("Full / false")
            assertSame(before.backdrop, dock.backdrop)
            assertEquals(true, scene.hasConsumers)
        }
    }

    @Test fun cachedDescendantNeverMakesItsAncestorRecordTheSameSubtreeTwice() {
        var draws = 0
        render(false, content = {
            val activity = requireNotNull(LocalActivity.current)
            val controller = remember(activity) { GlassController(activity) }
            DisposableEffect(controller) {
                controller.start()
                controller.visibility(true, true)
                onDispose { controller.stop() }
            }
            CompositionLocalProvider(LocalGlassController provides controller) {
                val scene = rememberGlassScene()
                val sample = rememberGlassSample(scene.recording, 0f)
                Box(Modifier.size(120.dp).glassSource(scene = scene).drawWithContent {
                    draws++
                    drawContent()
                }) {
                    if (sample != null) Box(Modifier.graphicsLayer {}) {
                        Spacer(Modifier.size(40.dp).then(sample.modifier))
                        Text("placed")
                    }
                }
            }
        }) {
            awaitLabel("placed")
            val node = RenderNode("ancestor")
            node.setPosition(0, 0, width, height)
            draws = 0
            val canvas = node.beginRecording()
            try { draw(canvas) } finally { node.endRecording() }
            assertEquals(1, draws)
        }
    }

    private fun countLayers(tier: GlassTier, expected: Int, reduce: Boolean = false) {
        var created = 0
        var released = 0
        render(false, content = {
            val activity = requireNotNull(LocalActivity.current)
            val controller = remember(activity) {
                activity.getSharedPreferences("liquid-glass", 0).edit()
                    .putString("stable-backdrop-1-35", tier.name).apply()
                GlassController(activity)
            }
            DisposableEffect(controller) {
                controller.start()
                controller.visibility(true, true)
                onDispose { controller.stop() }
            }
            val delegate = LocalGraphicsContext.current
            val counter = remember(delegate) {
                object : GraphicsContext by delegate {
                    override fun createGraphicsLayer(): GraphicsLayer {
                        created++
                        return delegate.createGraphicsLayer()
                    }
                    override fun releaseGraphicsLayer(layer: GraphicsLayer) {
                        released++
                        delegate.releaseGraphicsLayer(layer)
                    }
                }
            }
            CompositionLocalProvider(LocalGlassController provides controller, LocalGraphicsContext provides counter) {
                val scene = rememberGlassScene()
                repeat(3) {
                    val sample = rememberGlassSample(scene.recording, 12f)
                    Spacer(Modifier.size(48.dp).then(sample?.modifier ?: Modifier))
                }
                if (scene.recording != null && reduce) SideEffect { controller.setReduceTransparency(true) }
                val runtime = controller.runtime
                if (runtime.resumed && runtime.reduceTransparency == reduce) Text(runtime.tier.name)
            }
        }) {
            awaitLabel(if (reduce) GlassTier.Translucent.name else tier.name)
            println("Backdrop $tier reduce=$reduce created=$created released=$released")
            assertEquals(expected, created - released)
            assertEquals(if (reduce) 1 else expected, created)
        }
    }
}
