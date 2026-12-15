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
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [26, 35])
class LyricFrameContinuityTest {
    private val measurer by lazy {
        TextMeasurer(createFontFamilyResolver(RuntimeEnvironment.getApplication()), Density(1f), LayoutDirection.Ltr)
    }

    private val row = LyricLine(1000, "灯光 office 唱到黎明", syllables = listOf(
        LyricSyllable(1000, 140, "灯"), LyricSyllable(1140, 170, "光 "),
        LyricSyllable(1310, 620, "office "), LyricSyllable(1930, 1550, "唱"),
        LyricSyllable(3480, 220, "到"), LyricSyllable(3700, 230, "黎"), LyricSyllable(3930, 250, "明"),
    ))
    private val timings = KaraokeTiming.glyphs(row)

    @Test fun fullMotionWipesAndReleaseHaveNoWholeRowFlashesAtPhoneWidths() {
        val landscape = PhoneLandscapePlayerPlan(780.dp, 360.dp)
        val portrait = PortraitPlayerPlan(360.dp, 780.dp, false, 56.dp)
        for (width in listOf(165, portrait.controlsWidth.value.toInt(), landscape.panelWidth.value.toInt(), 468)) {
            val layout = measurer.measureLyric(row.text, 32, TextAlign.Start, Constraints.fixedWidth(width))
            val renderer = requireNotNull(KaraokeRenderer.create(layout, timings, 32f))
            val bitmap = Bitmap.createBitmap(width, layout.size.height + 32, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap).apply { translate(0f, 16f) }
            val pixels = IntArray(width * bitmap.height)
            fun mass(at: Double, reduced: Boolean = false, strength: Float = 1f, base: Float = RestingLyricAlpha): Long {
                bitmap.eraseColor(0)
                renderer.draw(canvas, at, reduced, strength, base)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, bitmap.height)
                var sum = 0L
                for (pixel in pixels) sum += pixel ushr 24
                return sum
            }
            val resting = mass(.99)
            val full = mass(5.0, true)
            assertTrue(full > resting * 3)
            var previous = full
            for (i in 0..34) {
                val upgraded = mass(1.75, reduced = true, base = 1f - (1f - RestingLyricAlpha) * i / 34)
                assertTrue("timing upgrade $width/$i", abs(upgraded - previous) < full * .05)
                previous = upgraded
            }
            assertTrue(previous in resting + 1 until full)
            for (reduced in listOf(false, true)) {
                var last = resting
                var peakDelta = 0L
                for (i in 0..468) {
                    val now = mass(.95 + i / 120.0, reduced)
                    peakDelta = maxOf(peakDelta, abs(now - last))
                    if (reduced) assertTrue("reversed $width/$i $now < $last", now >= last - 5)
                    last = now
                }
                assertTrue("flash $width/$reduced: $peakDelta / $full", peakDelta < full * .09)
            }
            val held = mass(2.65)
            assertTrue(held in (resting + 1) until full)
            val during = bitmap.copy(bitmap.config!!, false)
            mass(3.22)
            mass(2.65)
            assertTrue(during.sameAs(bitmap))
            var prior = held
            for (i in 0..34) {
                val level = mass(Double.NaN, strength = 1f - i / 34f)
                assertTrue("release jump $width/$i", abs(level - prior) < full * .05)
                prior = level
            }
            assertEquals(resting, prior)
        }
    }

    @Test fun longWrappedParagraphKeepsTimedInkUnderTheAllocationLimit() {
        val words = List(72) { i -> LyricSyllable(1000L + i * 230, 230, "Motion ") }
        val line = LyricLine(1000, words.joinToString("") { it.text }, syllables = words)
        val layout = measurer.measureLyric(line.text, 104, TextAlign.Start, Constraints.fixedWidth(460))
        assertFalse(canRasterizeLyrics(layout.size.width, layout.size.height))
        val renderer = requireNotNull(KaraokeRenderer.create(layout, KaraokeTiming.glyphs(line), 104f))
        val bitmap = Bitmap.createBitmap(460, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        renderer.draw(canvas, .9, false)
        val start = bitmap.copy(bitmap.config!!, false)
        bitmap.eraseColor(0)
        renderer.draw(canvas, 1.24, false)
        assertFalse(bitmap.sameAs(start))
    }

    @Test fun emptyVisualLineDoesNotStopFollowingAndSeekingBack() {
        val notes = listOf(LyricSyllable(1000, 500, "A\n\n"), LyricSyllable(1700, 500, "B"))
        val line = LyricLine(1000, "A\n\nB", syllables = notes)
        val layout = measurer.measureLyric(line.text, 36, TextAlign.Start, Constraints.fixedWidth(210))
        assertEquals(3, layout.lineCount)
        val anchor = LyricRowAnchor(layout, 0, KaraokeTiming.glyphs(line), 80)
        assertTrue(anchor.offset(1.75) > layout.getLineTop(2))
        assertTrue(anchor.offset(1.1) < layout.getLineTop(1))
    }

    @Test fun visualLineAnchorTracksWrappedWordsAndKeepsReadingAboveTheMainText() {
        val layout = measurer.measureLyric(row.text, 36, TextAlign.Start, Constraints.fixedWidth(150))
        assertTrue(layout.lineCount > 1)
        val lead = LyricRowAnchor(layout, 0, timings, 80)
        val translated = LyricRowAnchor(layout, 32, timings, 80)
        assertTrue(lead.followsTime)
        var last = 0
        for (frame in 0..270) {
            val time = frame / 60.0
            val offset = lead.offset(time)
            assertTrue(offset >= last)
            assertEquals(offset + 32, translated.offset(time))
            last = offset
        }
        assertTrue(last > lead.offset(.5))
        assertEquals(lead.offset(.5), lead.offset(1.0))
    }
}
