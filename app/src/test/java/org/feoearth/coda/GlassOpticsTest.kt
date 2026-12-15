// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.graphics.*
import android.media.ImageReader
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color as Ink
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Render Compose display lists and runtime shaders on Robolectric's native Skia backend. */
internal fun renderGlassFrame(width: Int, height: Int, draw: (Canvas) -> Unit): Bitmap {
    val node = RenderNode("glass-test")
    node.setPosition(0, 0, width, height)
    val canvas = node.beginRecording()
    try { draw(canvas) } finally { node.endRecording() }
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1).use { reader ->
        val renderer = HardwareRenderer()
        try {
            renderer.setSurface(reader.surface)
            renderer.setContentRoot(node)
            renderer.createRenderRequest().syncAndDraw()
            requireNotNull(reader.acquireNextImage()).use { result.copyPixelsFromBuffer(it.planes[0].buffer) }
        } finally { renderer.destroy() }
    }
    return result
}

@Composable
internal fun TestGlassScene(tier: GlassTier, content: @Composable () -> Unit) {
    val host = requireNotNull(LocalActivity.current)
    val controller = remember(host) {
        host.getSharedPreferences("liquid-glass", 0).edit()
            .putString("stable-backdrop-1-35", tier.name).apply()
        GlassController(host)
    }
    DisposableEffect(controller) {
        controller.start()
        controller.visibility(true, true)
        onDispose { controller.stop() }
    }
    CompositionLocalProvider(LocalGlassController provides controller) { GlassScene(content = content) }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlassOpticsTest : CodaSettingsComposeFixture() {
    @Test fun restingControlsRefractAndUpdateTheirActualSource() {
        var swapped by mutableStateOf(false)
        var tier = GlassTier.Translucent
        var parent: GlassRecording? = null
        render(false, content = {
            TestGlassScene(GlassTier.Full) {
                tier = requireNotNull(LocalGlassController.current).runtime.tier
                Box(Modifier.fillMaxSize()) {
                    Spacer(Modifier.matchParentSize().glassSource().drawBehind {
                        val red = Ink(0xffda1414)
                        val blue = Ink(0xff1414da)
                        drawRect(if (swapped) red else blue)
                        drawRect(if (swapped) blue else red, Offset(7f, 0f), Size(size.width - 7f, size.height))
                    })
                    Column(Modifier.width(160.dp)) {
                        CompatibleGlassSurface(Modifier.size(160.dp, 44.dp), interactive = true)
                        SearchField("", {}, "", {})
                        FloatingGlassSurface(Modifier.size(160.dp, 60.dp), sampleSurface = true) {
                            parent = inlineGlassScene?.recording
                            CompatibleGlassSurface(Modifier.size(80.dp, 52.dp),
                                role = GlassRole.Selection, scene = inlineGlassScene)
                        }
                        Text("Ready")
                    }
                }
            }
        }) {
            fun capture(): Bitmap {
                repeat(2) {
                    awaitLabel("Ready") { tier == GlassTier.Full }
                    renderGlassFrame(width, height, ::draw)
                }
                return renderGlassFrame(width, height, ::draw)
            }
            val first = capture()
            assertTrue(requireNotNull(parent).hasConsumers)
            swapped = true
            val next = capture()
            // Search is a flat tint. Unlike the other controls it must preserve
            // the boundary of the source stripe even when full glass is available.
            for ((image, direction) in listOf(first to 1, next to -1)) {
                val edge = image.getPixel(2, 66)
                val inside = image.getPixel(45, 66)
                assertTrue((Color.blue(edge) - Color.red(edge)) * direction > 140)
                assertTrue((Color.red(inside) - Color.blue(inside)) * direction > 140)
            }
            // x=2 is blue in the unmodified texture. Refraction across the seven-pixel
            // stripe must sample red from the interior, even before any focus or press.
            for (y in listOf(22, 116)) {
                fun contrast(frame: Bitmap, x: Int): Int {
                    val pixel = frame.getPixel(x, y)
                    return Color.red(pixel) - Color.blue(pixel)
                }
                assertTrue("Resting surface at y=$y", contrast(first, 2) > 100)
                assertTrue("Changed source at y=$y", contrast(next, 2) < -100)
                assertTrue("Tint must not hide the source", contrast(first, 45) > 100)
            }
        }
    }

    // Pixel coordinates are encoded in the texture. Run the dependency's actual AGSL through
    // Skia, independent of our sampling layer, to catch reversed, missing or over-wide lenses.
    private fun refract(role: GlassRole, tier: GlassTier, height: Int, lift: Float): Bitmap {
        val width = 160
        val texture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        for (y in 0 until height) for (x in 0 until width) texture.setPixel(x, y, Color.rgb(x, y, 96))
        val optics = role.optics(height / 2f, tier, lift)
        val shaders = Class.forName("com.kyant.backdrop.ShadersKt")
        val agsl = if (optics.disperse) shaders.getMethod("getRoundedRectRefractionWithDispersionShaderString").invoke(null)
            else shaders.getField("RoundedRectRefractionShaderString").get(null)
        val effect = RuntimeShader(agsl as String).apply {
            setInputShader("content", BitmapShader(texture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
            setFloatUniform("size", width.toFloat(), height.toFloat())
            setFloatUniform("offset", 0f, 0f)
            setFloatUniform("cornerRadii", FloatArray(4) { height / 2f })
            setFloatUniform("refractionHeight", optics.height * 2f)
            setFloatUniform("refractionAmount", -optics.amount * 2f)
            setFloatUniform("depthEffect", if (tier == GlassTier.Full && !role.movable) 1f else 0f)
            if (optics.disperse) setFloatUniform("chromaticAberration", 1f)
        }
        return renderGlassFrame(width, height) { canvas ->
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { shader = effect })
        }
    }

    @Test fun bothEdgesBendInwardsAndLeaveTheCenterIntact() {
        for ((role, dp) in listOf(GlassRole.Floating to 64, GlassRole.Control to 44,
            GlassRole.Selection to 48, GlassRole.PlayerThumb to 19, GlassRole.Handle to 24)) {
            val height = dp * 2
            fun edge(image: Bitmap) = Color.red(image.getPixel(0, height / 2))
            val rest = refract(role, GlassTier.Full, height, 0f)
            val pressed = refract(role, GlassTier.Full, height, 1f)
            val reduced = refract(role, GlassTier.Reduced, height, 0f)
            println("$role edge displacement in xhdpi pixels: full=${edge(rest)} press=${edge(pressed)} reduced=${edge(reduced)}")
            assertTrue(role.name, edge(rest) >= 5)
            assertTrue(role.name, Color.red(rest.getPixel(159, height / 2)) <= 154)
            assertTrue(role.name, edge(reduced) in 2 until edge(rest))
            assertTrue(role.name, edge(pressed) > edge(rest))
            assertEquals(role.name, Color.rgb(80, height / 2, 96), pressed.getPixel(80, height / 2))
        }
    }
}
