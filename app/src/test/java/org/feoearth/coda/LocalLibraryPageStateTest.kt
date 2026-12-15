package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalLibraryPageStateTest {
    @Test
    fun emptyStateIsShownOnlyAfterLoadCompletes() {
        assertEquals(LocalLibraryPageState.Loading, localLibraryPageState(loaded = false, failed = false, itemCount = 0))
        assertEquals(LocalLibraryPageState.Empty, localLibraryPageState(loaded = true, failed = false, itemCount = 0))
        assertEquals(LocalLibraryPageState.Content, localLibraryPageState(loaded = true, failed = false, itemCount = 2))
        assertEquals(LocalLibraryPageState.Failed, localLibraryPageState(loaded = true, failed = true, itemCount = 0))
    }
}
