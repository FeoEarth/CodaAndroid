package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class CenteredActionToolbarTest {
    @Test
    fun titleCenter_isIndependentOfAsymmetricActionWidths() {
        val width = 360
        val startAction = 128
        val endAction = 64
        val titleWidth = centeredActionTitleMaxWidth(width, startAction, endAction)

        assertEquals(104, titleWidth)
        assertEquals(titleWidth, centeredActionTitleMaxWidth(width, endAction, startAction))
        assertEquals((width - titleWidth) / 2, centeredActionTitleLeft(width, titleWidth))
        assertEquals(width / 2, centeredActionTitleLeft(width, titleWidth) + titleWidth / 2)
    }

    @Test
    fun titleCenter_handlesLargerWindowAndShortTitle() {
        assertEquals(200, centeredActionTitleLeft(400, 0))
        assertEquals(160, centeredActionTitleLeft(400, 80))
        assertEquals(200, centeredActionTitleMaxWidth(400, 80, 100))
    }

    @Test
    fun titleCenter_handlesNarrowWindowsWithoutOverlappingActions() {
        assertEquals(0, centeredActionTitleMaxWidth(120, 70, 65))
        assertEquals(60, centeredActionTitleLeft(120, 0))
        assertEquals(70, centeredActionTitleMaxWidth(180, 55, 40))
        assertEquals(60, centeredActionTitleLeft(180, 60))
    }
}
