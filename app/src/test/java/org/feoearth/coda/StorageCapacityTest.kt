package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class StorageCapacityTest {
    @Test
    fun dividesTheVolumeIntoAppOtherAndAvailableSpace() {
        val capacity = StorageCapacity(total = 200, available = 100)

        assertEquals(listOf(.25f, .25f, .5f), capacity.fractions(appBytes = 50))
    }

    @Test
    fun reportedAppUsageCannotExceedUsedSpace() {
        val capacity = StorageCapacity(total = 200, available = 150)

        assertEquals(listOf(.25f, 0f, .75f), capacity.fractions(appBytes = 75))
    }

    @Test
    fun unavailableOrInconsistentTotalsKeepTheBarWithinItsBounds() {
        assertEquals(listOf(0f, 0f, 1f), StorageCapacity(0, 100).fractions(50))
        assertEquals(listOf(0f, 0f, 1f), StorageCapacity(100, 200).fractions(50))
        assertEquals(listOf(1f, 0f, 0f), StorageCapacity(100, -1).fractions(100))
    }
}
