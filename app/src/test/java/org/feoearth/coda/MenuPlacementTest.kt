package org.feoearth.coda

import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class MenuPlacementTest {
    private val portrait = IntRect(12, 44, 348, 776)

    @Test
    fun qualityMenuIsCenteredAboveItsTrigger() {
        val placement = placeCodaMenu(IntRect(159, 540, 201, 570), portrait, IntSize(210, 380),
            Alignment.CenterHorizontally, LayoutDirection.Ltr, shadow = 8, minHeight = 112, preferAbove = true)

        assertEquals(IntOffset(75, 160), placement.offset)
        assertEquals(.5f, placement.origin.pivotFractionX, .001f)
        assertEquals(1f, placement.origin.pivotFractionY, .001f)
    }

    @Test
    fun aTallMenuScrollsOnTheSideWithMoreRoomInLandscape() {
        val landscape = IntRect(32, 28, 800, 340)
        val placement = placeCodaMenu(IntRect(391, 160, 433, 187), landscape, IntSize(224, 380),
            Alignment.CenterHorizontally, LayoutDirection.Ltr, shadow = 8, minHeight = 112, preferAbove = true)

        assertEquals(153, placement.heightLimit)
        assertEquals(IntOffset(300, 187), placement.offset)
        assertEquals(0f, placement.origin.pivotFractionY, .001f)
    }

    @Test
    fun endAlignmentFollowsLayoutDirection() {
        val anchor = IntRect(170, 220, 210, 260)
        val size = IntSize(128, 152)
        val ltr = placeCodaMenu(anchor, portrait, size, Alignment.End, LayoutDirection.Ltr,
            shadow = 8, minHeight = 112, preferAbove = false)
        val rtl = placeCodaMenu(anchor, portrait, size, Alignment.End, LayoutDirection.Rtl,
            shadow = 8, minHeight = 112, preferAbove = false)

        assertEquals(IntOffset(82, 260), ltr.offset)
        assertEquals(IntOffset(170, 260), rtl.offset)
    }

    @Test
    fun aMenuNearTheBottomEdgeStaysInsideTheVisibleArea() {
        val viewport = IntRect(24, 40, 234, 290)
        val placement = placeCodaMenu(IntRect(215, 250, 237, 282), viewport, IntSize(224, 180),
            Alignment.End, LayoutDirection.Ltr, shadow = 8, minHeight = 112, preferAbove = false)

        assertEquals(IntOffset(24, 70), placement.offset)
        assertEquals(210, placement.widthLimit)
    }

    @Test
    fun aLongerSubmenuKeepsTheOpenSideWithRoomToScroll() {
        val anchor = IntRect(290, 252, 334, 296)
        val first = placeCodaMenu(anchor, portrait, IntSize(252, 180), Alignment.End, LayoutDirection.Ltr,
            shadow = 8, minHeight = 112, preferAbove = true)
        val submenu = placeCodaMenu(anchor, portrait, IntSize(252, 340), Alignment.End, LayoutDirection.Ltr,
            shadow = 8, minHeight = 112, preferAbove = true, previousSide = first.opensAbove)

        assertEquals(IntOffset(82, 44), submenu.offset)
        assertEquals(208, submenu.heightLimit)
        assertEquals(first.opensAbove, submenu.opensAbove)
    }
}
