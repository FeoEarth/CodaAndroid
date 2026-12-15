package org.feoearth.coda

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodaMenuStateTest {
    @Test
    fun stateSupportsImmediateRepeatedOpenAndDismissWithoutLeakingAcrossMenus() {
        val first = CodaMenuState()
        val second = CodaMenuState()

        assertFalse(first.expanded)
        assertFalse(second.expanded)

        first.open()
        assertTrue(first.expanded)
        assertFalse(second.expanded)

        first.dismiss()
        first.dismiss()
        assertFalse(first.expanded)

        first.open()
        assertTrue(first.expanded)
        assertFalse(second.expanded)
    }
}
