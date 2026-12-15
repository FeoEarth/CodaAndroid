// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [26, 35])
class LyricRendererTest {
    @Test fun multiscriptInkHasOneOwnerAndKeepsOriginalShapingAcrossWrapsAndRewinds() {
        val measurer = TextMeasurer(createFontFamilyResolver(RuntimeEnvironment.getApplication()),
            Density(1f), LayoutDirection.Ltr)
        val samples = listOf("灯光，落在海上", "你喺邊度呀？", "office affinity ffi fi fl", "きょうは、がんばろう",
            "한글이 들려요", "A👩🏽‍🎤 é中・かな 한\n唱 together")
        for (raw in samples) {
            val parts = raw.chunked(2)
            val line = LyricLine(1000, raw, syllables = parts.mapIndexed { index, value ->
                LyricSyllable(1000L + index * 1350, 1350, value)
            })
            val timings = KaraokeTiming.glyphs(line)
            assertTrue(raw, timings.isNotEmpty())
            val layout = measurer.measureLyric(raw, 33, TextAlign.Center, Constraints.fixedWidth(133))
            fun image() = Bitmap.createBitmap(layout.size.width, layout.size.height, Bitmap.Config.ARGB_8888)
            val expected = image()
            layout.multiParagraph.paint(androidx.compose.ui.graphics.Canvas(Canvas(expected)),
                color = androidx.compose.ui.graphics.Color.White)
            val owned = image()
            val canvas = Canvas(owned)
            val runs = KaraokeLayout.shape(layout, expected, 0, timings)
            assertTrue(raw, runs.isNotEmpty())
            for ((i, run) in runs.withIndex()) {
                for (j in 0 until i) assertFalse(raw, android.graphics.Rect.intersects(run.crop, runs[j].crop))
                canvas.drawBitmap(expected, run.crop, run.crop, null)
            }
            assertTrue(raw, expected.sameAs(owned))
            val renderer = requireNotNull(KaraokeRenderer.create(layout, timings, 33f))
            fun render(t: Double, reduce: Boolean) = image().also { renderer.draw(Canvas(it), t, reduce) }
            assertTrue(raw, expected.sameAs(render(100.0, true)))
            val sustained = render(1.4, false)
            assertFalse(raw, sustained.sameAs(render(.5, false)))
            assertTrue(raw, sustained.sameAs(render(1.4, false)))
        }
    }

    @Test fun wrappedAndBidiLyricsRenderAndRewindExactlyAtDifferentWidths() {
        val measurer = TextMeasurer(createFontFamilyResolver(RuntimeEnvironment.getApplication()),
            Density(1f), LayoutDirection.Ltr)
        val line = Lyrics.parse("", timed =
            "[1000,5100](1000,1000,0)Listen (2000,1500,0)世界 (3500,1600,0)مرحبا (5100,1000,0)きっと").single()
        val timings = KaraokeTiming.glyphs(line)
        for (width in listOf(160, 380, 720)) {
            val layout = measurer.measureLyric(line.text, 32, TextAlign.End, Constraints.fixedWidth(width))
            if (width == 160) assertTrue(layout.lineCount > 1)
            assertEquals(line.text, layout.layoutInput.text.text)
            assertTrue(layout.getBoundingBox(0).left >= -1f)
            val renderer = requireNotNull(KaraokeRenderer.create(layout, timings, 32f))
            fun paint(time: Double, reduced: Boolean = false): Bitmap {
                val bitmap = Bitmap.createBitmap(width, layout.size.height, Bitmap.Config.ARGB_8888)
                renderer.draw(Canvas(bitmap), time, reduced)
                return bitmap
            }
            val resting = paint(.5)
            val first = paint(1.5)
            val rtl = paint(4.0)
            val complete = paint(7.0)
            assertFalse(resting.sameAs(first))
            assertFalse(first.sameAs(rtl))
            assertFalse(rtl.sameAs(complete))
            assertTrue(first.sameAs(paint(1.5)))
            assertTrue(resting.sameAs(paint(.5)))
            assertFalse(first.sameAs(paint(1.5, reduced = true)))
        }
        assertFalse(canRasterizeLyrics(8192, 8192))
    }
}
