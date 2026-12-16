// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.*
import android.media.ImageReader
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import kotlinx.coroutines.runBlocking
import org.robolectric.RuntimeEnvironment
import java.io.File
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import androidx.compose.ui.graphics.Color as Ink

@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "w320dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlayerTransitionRenderTest : CodaSettingsComposeFixture() {
    private fun artwork(): File {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "transition-cover.png")
        val art = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        Canvas(art).drawPaint(Paint().apply {
            shader = LinearGradient(0f, 0f, 336f, 320f, Color.CYAN, Color.MAGENTA, Shader.TileMode.CLAMP)
        })
        file.outputStream().use { art.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return file
    }

    @Test fun frozenShaderMatchesDirectFullResolutionDraw() {
        val app = RuntimeEnvironment.getApplication()
        val shader = AgslFluidRenderer(app)
        val cover = runBlocking { requireNotNull(FluidTexture.load(app, artwork().toURI().toString())) }
        val width = 128
        val height = 256
        val motion = FluidMotion()
        fun direct(canvas: Canvas) {
            shader.draw(canvas, width.toFloat(), height.toFloat(), cover, null, 1f, motion, 0f, false)
        }
        val frame = runBlocking { requireNotNull(FluidFrameCache(this).record(width, height, ::direct)) }
        assertNotNull(frame.bitmap)
        val node = RenderNode("Fluid").apply { setPosition(0, 0, width, height) }
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).use { reader ->
            val renderer = HardwareRenderer()
            try {
                renderer.setSurface(reader.surface)
                renderer.setContentRoot(node)
                fun pixels(draw: (Canvas) -> Unit): List<Int> {
                    val canvas = node.beginRecording()
                    try { draw(canvas) } finally { node.endRecording() }
                    renderer.createRenderRequest().syncAndDraw()
                    return requireNotNull(reader.acquireNextImage()).use { image ->
                        val plane = image.planes.first()
                        val buffer = plane.buffer
                        val result = mutableListOf<Int>()
                        for (y in 4 until height step 9) for (x in 4 until width step 9) {
                            val index = y * plane.rowStride + x * plane.pixelStride
                            repeat(4) { result += buffer.get(index + it).toInt() and 255 }
                        }
                        result
                    }
                }
                val directPixels = pixels(::direct)
                val cached = pixels { assertTrue(frame.draw(it)) }
                assertTrue(directPixels.toSet().size > 12)
                val error = directPixels.indices.maxOf { kotlin.math.abs(directPixels[it] - cached[it]) }
                assertTrue("Largest channel delta $error", error <= 2)
            } finally {
                renderer.destroy()
            }
        }
    }

    @Test fun expandCollapseReverseAndDragFullPlayer() {
        lateinit var motion: PlayerSharedMotion
        lateinit var elements: PlayerElementPositions
        var expanded by mutableStateOf(false)
        var actualTier = GlassTier.Translucent
        render(false, content = {
            val host = LocalActivity.current as ComponentActivity
            val model = remember(host) {
                val model = ViewModelProvider(host, ViewModelProvider.AndroidViewModelFactory(host.application))[CodaModel::class.java]
                val file = artwork()
                val track = Track("local:benchmark", "Song", "Artist", artwork = file.toURI().toString(), duration = 202000)
                // Bind the real player UI without a network request, media session or persisted queue.
                val f = model.javaClass.getDeclaredField("current\$delegate").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                (f.get(model) as MutableState<Track?>).value = track
                model
            }
            val track = requireNotNull(model.current)
            val scope = rememberCoroutineScope()
            motion = remember { PlayerSharedMotion(scope, false) }
            TestGlassScene(GlassTier.Full) {
                actualTier = LocalGlassController.current!!.runtime.tier
                val playerGlass = rememberGlassScene(enabled = expanded || motion.moving)
                val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize
                Box(Modifier.fillMaxSize()) {
                    val shared = remember(window) { PlayerSharedLayout(motion, false, true, PlayerMotionStyle.PhonePortrait, window) }
                    elements = shared.elements
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        Spacer(Modifier.fillMaxSize().graphicsLayer {
                            val amount = motion.frame.open
                            scaleX = 1f - amount * .055f
                            scaleY = scaleX
                            translationY = amount * 9.dp.toPx()
                        }.glassSource().drawBehind {
                            drawRect(Ink(0xFF29254C))
                            for (i in 0..18) drawRect(Ink(0xFFF07436), Offset(30f, i * 40f), Size(90f, 18f))
                        })
                        Text("Ready", Modifier.align(Alignment.TopCenter))
                        PhoneDock(model, WindowInsets(0), PhoneTab.Home, {}, {}, {}, shared)
                    }
                    CompositionLocalProvider(LocalGlassScene provides playerGlass) {
                        PlayerPresentation(model, expanded, shared, false, {}, {}, {})
                    }
                    PlayerCoverOverlay(track, shared.cover,
                        open = { motion.frame.open }, dockOrigin = { motion.dock?.bounds?.topLeft })
                }
            }
        }) {
            awaitLabel("Ready") { motion.dock != null && actualTier == GlassTier.Full }
            val node = RenderNode("Coda")
            node.setPosition(0, 0, width, height)
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).use { reader ->
                val renderer = HardwareRenderer()
                try {
                    renderer.setSurface(reader.surface)
                    renderer.setContentRoot(node)
                    fun frame(samples: MutableList<Pair<Long, Long>>? = null) {
                        val start = System.nanoTime()
                        Snapshot.sendApplyNotifications()
                        shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
                        val canvas = node.beginRecording()
                        try { draw(canvas) } finally { node.endRecording() }
                        val recorded = System.nanoTime()
                        renderer.createRenderRequest().syncAndDraw()
                        requireNotNull(reader.acquireNextImage()).close()
                        val end = System.nanoTime()
                        samples?.add((end - start) to (end - recorded))
                    }
                    fun run(name: String, count: Int, action: (Int) -> Unit) {
                        val before = changeBatches
                        val samples = mutableListOf<Pair<Long, Long>>()
                        repeat(count) { action(it); frame(samples) }
                        val total = samples.map { it.first / 1_000_000.0 }.sorted()
                        val render = samples.map { it.second / 1_000_000.0 }.sorted()
                        val changes = changeBatches - before
                        // Host Skia wall time includes a forced readback, not device GPU duration or vsync.
                        println("PLAYER_STATS $name frames=$count p50=${total[count / 2]} p95=${total[count * 95 / 100]} " +
                            "render50=${render[count / 2]} over16=${total.count { it > 1000.0 / 60 }} batches=$changes")
                        if (name == "drag") assertTrue("Unexpected change batches $changes", changes < count / 3)
                    }
                    repeat(5) { frame() }
                    fun request(open: Boolean) { expanded = open; motion.request(open, false) }
                    // Reference samples taken before each 16 ms tick. Include the
                    // placement frame, then check the first step and the middle of each spring.
                    run("first", 54) {
                        when (it) {
                            0 -> request(true)
                            2 -> assertEquals(0f, motion.frame.open, 0f)
                            3 -> assertEquals(.02757857f, motion.frame.open, .0001f)
                            9 -> assertEquals(.53373164f, motion.frame.open, .0001f)
                        }
                    }
                    assertEquals(1f, motion.frame.open, .001f)
                    assertTrue(elements.dock.isEmpty())
                    run("close", 54) {
                        when (it) {
                            0 -> request(false)
                            2 -> assertEquals(1f, motion.frame.open, 0f)
                            3 -> assertEquals(.97713816f, motion.frame.open, .0001f)
                            9 -> assertEquals(.52000695f, motion.frame.open, .0001f)
                        }
                    }
                    assertEquals(0f, motion.frame.open, .001f)
                    assertTrue(elements.player.isEmpty())
                    run("reverse", 80) {
                        when (it) {
                            0, 20 -> request(true)
                            11 -> request(false)
                        }
                    }
                    assertEquals(1f, motion.frame.open, .001f)
                    run("drag", 48) {
                        // Both directions pass through the same point, with almost invisible
                        // parent content. The matched layers must remain independently visible.
                        if (it == 15 || it == 34) {
                            assertEquals(.5f, motion.frame.open, .00001f)
                            val origin = requireNotNull(motion.dock).bounds.topLeft
                            checkMidpoint(elements, origin, PlayerElement.Title)
                            checkMidpoint(elements, origin, PlayerElement.Playback)
                        }
                        val distance = (if (it < 24) it + 1 else 48 - it) * 20f
                        motion.pull(distance, 600f)
                        assertEquals(1f - distance / 600f, motion.frame.open, .001f)
                    }
                    motion.cancelPull()
                    repeat(50) { frame() }
                    assertTrue(elements.dock.isEmpty())
                    assertTrue(actualTier == GlassTier.Full)
                    assertEquals(1f, motion.frame.open, .001f)
                } finally { renderer.destroy() }
            }
        }
    }

    private fun checkMidpoint(elements: PlayerElementPositions, origin: Offset, element: PlayerElement) {
        val mini = elements.dock.getValue(element)
        val full = elements.player.getValue(element)
        val center = (mini.bounds.center + origin + full.bounds.center) / 2f
        val width = (mini.bounds.width + full.bounds.width) / 2f
        for ((bounds, layer) in listOf(mini, full)) {
            assertFalse(layer.isReleased)
            assertEquals(bounds.width, layer.size.width.toFloat(), .001f)
            assertEquals(.5f, layer.alpha, .001f)
            assertEquals(width, bounds.width * layer.scaleX, .001f)
            assertEquals(layer.scaleX, layer.scaleY, .001f)
            assertEquals(center.x, layer.translationX + bounds.width / 2f, .001f)
            assertEquals(center.y, layer.translationY + bounds.height / 2f, .001f)
        }
    }
}
