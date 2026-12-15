package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryLayoutTest {
    @Test fun headerKeepsOriginalSizesAndGrowsShortcutGapsWhenTheRowFits() {
        val wide = libraryAccountHeaderMetrics(840f, behind = 2)
        assertEquals(100f, wide.avatar, 0.01f)
        assertEquals(14f, wide.step, 0.01f)
        assertEquals(16f, wide.columnGap, 0.01f)
        assertEquals(48f, wide.shortcut, 0.01f)
        assertTrue(wide.shortcutGap > 8f)
        assertFits(840f, behind = 2, wide)

        val exact = libraryAccountHeaderMetrics(332f, behind = 0)
        assertEquals(100f, exact.avatar, 0.01f)
        assertEquals(48f, exact.shortcut, 0.01f)
        assertEquals(8f, exact.shortcutGap, 0.05f)
        assertFits(332f, behind = 0, exact)
        assertEquals(libraryAccountHeaderMetrics(400f, 2), libraryAccountHeaderMetrics(400f, 5))
    }

    @Test fun headerScalesAvatarAndShortcutsTogetherOnNarrowWindows() {
        for (behind in 0..2) {
            for (width in 0..1280) {
                val metrics = libraryAccountHeaderMetrics(width.toFloat(), behind)
                assertFits(width.toFloat(), behind, metrics)
                assertTrue(metrics.avatar in 0f..100f)
                assertTrue(metrics.shortcut in 0f..48f)
                assertTrue(metrics.columnGap >= 0f)
                assertTrue(metrics.shortcutGap >= -0.001f)
                if (metrics.avatar > 1f && metrics.shortcut < 47.95f) {
                    assertEquals(0.48f, metrics.shortcut / metrics.avatar, 0.02f)
                    assertEquals(0.14f, metrics.step / metrics.avatar, 0.02f)
                }
            }
        }
        val phone = libraryAccountHeaderMetrics(280f, behind = 2)
        assertTrue(phone.avatar < 100f)
        assertTrue(phone.shortcut < 48f)
        assertEquals(8f, phone.shortcutGap, 0.05f)
        assertFits(280f, behind = 2, phone)
    }

    @Test fun shortcutPixelsStaySquareAndInsideTheMeasuredRow() {
        for (width in 0..1600) {
            for (maxSide in listOf(1, 48, 96, 144)) {
                val row = libraryShortcutRowPixels(width, maxSide, minGap = 8)
                val used = row.side * LibraryShortcutCount + row.gap * (LibraryShortcutCount - 1)
                assertTrue("width=$width side=${row.side} gap=${row.gap}", used <= width)
                assertTrue(row.side in 0..maxSide)
                assertTrue(row.gap >= 0)
                val room = maxSide * LibraryShortcutCount + 8 * (LibraryShortcutCount - 1)
                if (width >= room) assertEquals(maxSide, row.side)
            }
        }
        assertEquals(LibraryShortcutRowPixels(0, 0), libraryShortcutRowPixels(0, 48))
        val tight = libraryShortcutRowPixels(100, 48, minGap = 8)
        assertEquals(19, tight.side)
        assertEquals(8, tight.gap)
        assertEquals(100, tight.side * LibraryShortcutCount + tight.gap * (LibraryShortcutCount - 1))
    }

    @Test fun glassForegroundStaysReadableOnThePanelInBothThemes() {
        assertTrue(contrast(glassContentColor(CodaNight), glassPanelBase(dark = true)) >= 7.0)
        assertTrue(contrast(glassContentColor(CodaDay), glassPanelBase(dark = false)) >= 7.0)
        assertTrue(glassContentColor(CodaNight).luminance() > 0.8f)
        assertTrue(glassContentColor(CodaDay).luminance() < 0.15f)
        assertEquals(CodaNight.onSurface, glassContentColor(CodaNight))
        assertEquals(CodaDay.onSurface, glassContentColor(CodaDay))
    }

    private fun assertFits(width: Float, behind: Int, metrics: LibraryAccountHeaderMetrics) {
        val occupied = metrics.avatar + metrics.step * behind + metrics.columnGap +
            metrics.shortcut * LibraryShortcutCount + metrics.shortcutGap * (LibraryShortcutCount - 1)
        assertTrue("occupied $occupied exceeds $width behind=$behind ($metrics)", occupied <= width + 0.05f)
    }

    private fun contrast(a: Color, b: Color): Double {
        val l1 = maxOf(a.luminance(), b.luminance()).toDouble()
        val l2 = minOf(a.luminance(), b.luminance()).toDouble()
        return (l1 + 0.05) / (l2 + 0.05)
    }
}
