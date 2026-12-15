// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetAppearanceTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val playback = WidgetPlayback(Track("7", "远方", "乐队"), true, 2500, 10000,
        MediaButtons(true, true, 0), "蓝牙")
    private fun cover() = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xff1466d2.toInt())
        for (x in 0..85) for (y in 0..85) setPixel(x, y, 0xffefb120.toInt())
    }

    @Test fun eachIdKeepsItsOwnStyleThroughResizeRestoreAndDeletion() {
        val prefs = WidgetPreferences(app)
        val one = WidgetAppearance(WidgetStyle.Tinted, 35, false, setOf(WidgetContent.Title))
        val two = WidgetAppearance(WidgetStyle.Minimal, 90, true, emptySet(), darkInk = true)
        assertTrue(prefs.save(10, one))
        assertTrue(prefs.save(11, two))
        assertEquals(one, WidgetPreferences(app).read(10))
        assertEquals(two, prefs.read(11))
        prefs.restore(intArrayOf(10, 11), intArrayOf(11, 12))
        assertEquals(WidgetAppearance(), prefs.read(10))
        assertEquals(one, prefs.read(11))
        assertEquals(two, prefs.read(12))
        prefs.remove(intArrayOf(11))
        assertEquals(WidgetAppearance(), prefs.read(11))
        assertEquals(two, prefs.read(12))
        assertEquals(100, WidgetAppearance.decode("Retired|123|false|Artist").opacity)
    }

    @Test fun allStylesReapplyAcrossTheThreeSizesAndClearHiddenContent() {
        val art = cover()
        val host = FrameLayout(app)
        for (size in WidgetSize.entries) {
            val tree = widgetViews(app, size, playback, null).apply(app, host)
            for (style in WidgetStyle.entries) {
                val appearance = WidgetAppearance(style, content = setOf(WidgetContent.Title))
                widgetViews(app, size, playback, art, appearance).reapply(app, tree)
                assertEquals(View.GONE, tree.findViewById<View>(R.id.widget_cover).visibility)
                assertEquals(View.VISIBLE, tree.findViewById<View>(R.id.widget_play).visibility)
                assertEquals(app.getString(R.string.media_pause), tree.findViewById<ImageView>(R.id.widget_play).contentDescription)
                val drawable = tree.findViewById<ImageView>(R.id.widget_material).drawable
                if (style == WidgetStyle.Minimal) assertNull(drawable) else assertTrue(drawable is BitmapDrawable)
                if (size != WidgetSize.Compact) {
                    assertEquals("远方", tree.findViewById<TextView>(R.id.widget_title).text)
                    assertEquals(View.GONE, tree.findViewById<View>(R.id.widget_artist).visibility)
                    assertEquals(View.GONE, tree.findViewById<View>(R.id.widget_next).visibility)
                }
                if (size == WidgetSize.Large) {
                    for (id in listOf(R.id.widget_heart, R.id.widget_shuffle, R.id.widget_repeat, R.id.widget_progress, R.id.widget_route)) {
                        assertEquals(View.GONE, tree.findViewById<View>(id).visibility)
                    }
                }
                widgetViews(app, size, playback, art, preview = true).reapply(app, tree)
                assertEquals(View.VISIBLE, tree.findViewById<View>(R.id.widget_cover).visibility)
                if (size == WidgetSize.Large) assertEquals(View.VISIBLE, tree.findViewById<View>(R.id.widget_progress).visibility)
            }
        }
    }

    @Test fun controlsFitAtMinimumHostSizes() {
        val art = cover()
        val density = app.resources.displayMetrics.density
        for ((size, width, height) in listOf(Triple(WidgetSize.Compact, 110, 50),
            Triple(WidgetSize.Standard, 250, 52), Triple(WidgetSize.Large, 250, 170))) {
            val root = widgetViews(app, size, playback, art).apply(app, FrameLayout(app))
            fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).toInt(), View.MeasureSpec.EXACTLY)
            root.measure(spec(width), spec(height))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
            val controls = listOf(R.id.widget_cover, R.id.widget_play, R.id.widget_previous, R.id.widget_next,
                R.id.widget_title, R.id.widget_artist, R.id.widget_route, R.id.widget_heart, R.id.widget_repeat, R.id.widget_shuffle)
            for (id in controls) {
                val child = root.findViewById<View>(id) ?: continue
                val location = IntArray(2)
                child.getLocationInWindow(location)
                assertTrue("$size control $id", child.width > 0 && child.height > 0 &&
                    location[0] >= 0 && location[1] >= 0 && location[0] + child.width <= root.width &&
                    location[1] + child.height <= root.height)
            }
        }
    }

    @Test fun transparentEdgesTexturePaletteAndBitmapCost() {
        val art = cover()
        for (style in WidgetStyle.entries) {
            val material = WidgetMaterial(app, WidgetAppearance(style), art)
            val colors = material.colors
            if (style != WidgetStyle.Minimal) {
                assertTrue(ColorUtils.calculateContrast(colors.ink, colors.base) >= 4.5)
                assertTrue(ColorUtils.calculateContrast(colors.onAccent, colors.accent) >= 3.0)
            }
            if (Build.VERSION.SDK_INT >= 31 && style == WidgetStyle.Expressive) {
                assertEquals(app.getColor(android.R.color.system_accent1_200), colors.accent)
            }
            val backgrounds = WidgetSize.entries.mapNotNull { material.background(it) }
            val bytes = backgrounds.sumOf { it.allocationByteCount } + material.playButton(app, false).allocationByteCount +
                requireNotNull(material.artwork).allocationByteCount
            println("Widget $style bitmap allocation for all sizes = $bytes")
            assertTrue(bytes < 600 * 1024)
            if (style == WidgetStyle.Minimal) assertTrue(backgrounds.isEmpty())
            else for (image in backgrounds) {
                assertEquals(0, Color.alpha(image.getPixel(0, 0)))
                assertTrue(Color.alpha(image.getPixel(image.width / 2, image.height / 2)) in 1..254)
            }
        }
        fun face(style: WidgetStyle, opacity: Int = 80, texture: Boolean = true) =
            WidgetMaterial(app, WidgetAppearance(style, opacity, texture), art).background(WidgetSize.Standard)
        assertNull(face(WidgetStyle.Clear, 0))
        assertTrue(Color.alpha(face(WidgetStyle.Clear, 20)!!.getPixel(100, 15)) <
            Color.alpha(face(WidgetStyle.Clear)!!.getPixel(100, 15)))
        assertFalse(face(WidgetStyle.Tinted)!!.sameAs(face(WidgetStyle.Tinted, texture = false)))
        assertNotEquals(widgetColors(app, WidgetStyle.Artwork, null), widgetColors(app, WidgetStyle.Artwork, art))
    }

    @Test fun transparentStylesCanSwitchInkOnExistingHosts() {
        val parent = FrameLayout(app)
        val tree = widgetViews(app, WidgetSize.Standard, playback, null).apply(app, parent)
        for (style in listOf(WidgetStyle.Clear, WidgetStyle.Minimal)) {
            for (dark in listOf(true, false)) {
                val appearance = WidgetAppearance(style, darkInk = dark)
                widgetViews(app, WidgetSize.Standard, playback, null, appearance).reapply(app, tree)
                val title = tree.findViewById<TextView>(R.id.widget_title)
                val background = if (dark) Color.WHITE else Color.BLACK
                assertTrue(ColorUtils.calculateContrast(title.currentTextColor, background) > 4.5)
            }
        }
    }

    @Test fun responsiveLayoutsCanBeReusedBySeveralHosts() {
        val renderer = WidgetRenderer(app, playback, cover(), WidgetAppearance())
        val options = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 260)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 420)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 55)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 185)
        }
        repeat(3) {
            val tree = renderer.responsive(options).apply(app, FrameLayout(app))
            assertNotNull(tree.findViewById<View>(R.id.widget_play))
        }
    }
}
