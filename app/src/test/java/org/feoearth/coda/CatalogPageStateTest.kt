package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogPageStateTest {
    private val first = CatalogEntry(1, "第一张", "", null, CatalogKind.Albums)
    private val second = CatalogEntry(2, "第二张", "", null, CatalogKind.Albums)

    @Test
    fun pagesKeepOrderAndSkipDuplicateAlbums() {
        val pageOne = CatalogPageState().append(CatalogPage(listOf(first), "20"))
        val pageTwo = pageOne.append(CatalogPage(listOf(first, second), "40"))

        assertEquals(listOf(first, second), pageTwo.entries)
        assertEquals("40", pageTwo.next)
    }

    @Test
    fun repeatingCursorDoesNotAllowAnotherRequest() {
        val pageOne = CatalogPageState().append(CatalogPage(listOf(first), "a"))
        val pageTwo = pageOne.append(CatalogPage(listOf(second), "b"))
        val pageThree = pageTwo.append(CatalogPage(emptyList(), "a"))

        assertEquals(listOf(first, second), pageThree.entries)
        assertNull(pageThree.next)
    }

}
