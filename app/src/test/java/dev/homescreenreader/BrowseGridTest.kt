package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrowseGridTest {
    @Test fun letterTargetsSurvivePageBoundariesAndPartialRows() {
        val names = listOf("  2001", "A", "a second", "Apple", "Delta", "Zebra", "雪")
        val index = TitleIndex()
        index.extend(3) { names[it] }
        index.extend(names.size) { names[it] }
        assertEquals(mapOf("#" to 0, "A" to 1, "D" to 4, "Z" to 5, "雪" to 6), index.starts)
        assertEquals(4, index.adjacent(1, true))
        assertEquals(1, index.adjacent(3, false))
        assertEquals(1, index.adjacent(4, false))
        assertNull(index.adjacent(0, false))
        assertNull(index.adjacent(6, true))
    }

    @Test fun scrollingMountsOnlyNearbyRowsAndCanReachEveryItem() {
        for (count in listOf(25, 308, 1000, 10001)) for (columns in listOf(1, 3, 7)) {
            for (i in 0 until count) {
                val row = i / columns
                val window = browseWindow(count, columns, 120, row * 120 - 10, 600)
                assertTrue(row in window)
                assertTrue(window.first >= 0 && window.last <= (count - 1) / columns)
                assertTrue(window.count() <= 10)
            }
        }
        assertTrue(browseWindow(1000, 3, 120, -2000, 600).isEmpty())
        assertTrue(browseWindow(1000, 3, 120, 50000, 600).isEmpty())
    }
}
