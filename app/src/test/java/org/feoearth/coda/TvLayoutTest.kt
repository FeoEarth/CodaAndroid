// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLayoutTest {
    @Test fun coverAndControlsFitTheSafeAreaTogether() {
        for ((width, height) in listOf(544 to 316, 640 to 360, 872 to 492, 1192 to 672, 1360 to 820)) {
            for (text in listOf(44, 60, 77)) {
                val plan = TvPlayerLayout(width.dp, height.dp, text.dp)
                assertTrue(plan.cover > 0.dp)
                assertTrue(plan.coverStart > 0.dp)
                assertTrue(plan.coverStart + plan.cover < plan.stageStart)
                assertTrue(plan.coverTop + plan.cover + plan.metadata + plan.footer <= height.dp)
                for (available in listOf(height.dp, height.dp - plan.footer)) {
                    val zoom = plan.artworkScale(available)
                    assertTrue(zoom in 1f..1.22f)
                    assertTrue((plan.cover + plan.metadata) * zoom <= available)
                }
                assertTrue(height.dp - plan.stageBottom >= height.dp * .6f)
                if (height == 492 && text == 44) assertTrue(plan.cover in 260.dp..268.dp)
            }
        }
    }

    @Test fun wideScreensKeepAnAlbumSizedByHeightAndRoomForWrappedLyrics() {
        for ((width, height) in listOf(1280 to 573, 1280 to 720, 1920 to 1080, 852 to 382)) {
            val safe = width.dp * .916f
            val plan = TvPlayerLayout(safe, height.dp * .93f, 45.dp)
            val center = width.dp * .042f + plan.coverStart + plan.cover / 2
            assertTrue(center in width.dp * .19f..width.dp * .225f)
            assertTrue(plan.cover in height.dp * .48f..height.dp * .51f)
            assertTrue(plan.idleTop > plan.coverTop)
            assertTrue(plan.coverTop + plan.cover + plan.metadata + plan.footer < height.dp * .93f)
            assertTrue(plan.stageStart - plan.coverStart - plan.cover in width.dp * .065f..width.dp * .115f)
        }
    }

    @Test fun shelvesAdaptToViewportWithoutChangingTheFeaturedAspectRatio() {
        for (width in listOf(330, 560, 614, 872, 1120, 1440)) {
            val layout = TvShelfLayout(width.dp, 384.dp)
            assertEquals(334f / 250, layout.featureHeight / layout.featureWidth, .001f)
            assertTrue(layout.featureHeight + 56.dp <= 384.dp)
            assertTrue(layout.cover * 2 + layout.gap + TvShelfInset * 2 <= width.dp)
            val inner = width.dp - TvShelfInset * 2
            val columns = (inner + layout.gap) / (layout.songWidth + layout.gap)
            assertEquals(columns.toInt().toFloat(), columns, .001f)
        }
        assertEquals(2, TvShelfLayout(544.dp, 226.dp).songRows)
        assertEquals(3, TvShelfLayout(872.dp, 384.dp).songRows)
    }
}
