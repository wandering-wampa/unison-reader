package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals

class ComicRulesTest {
    private val none: (Int) -> Boolean = { false }
    private fun span(a: Int, n: Int, two: Boolean = true, wide: (Int) -> Boolean = none) = ComicRules.spanAt(a, n, two, wide)

    /** Walks forward from page 0 the way next() does and returns the anchors. */
    private fun walk(n: Int, wide: (Int) -> Boolean = none): List<Int> {
        val out = mutableListOf(0)
        while (true) {
            val next = out.last() + span(out.last(), n, true, wide)
            if (next >= n) break
            out += next
        }
        return out
    }

    @Test fun firstPageAloneThenPairs() {
        assertEquals(listOf(0, 1, 3, 5, 7), walk(9)) // counting from 1: 1, 2-3, 4-5, 6-7, 8-9
        assertEquals(1, span(0, 9)); assertEquals(2, span(1, 9)); assertEquals(2, span(3, 9))
    }

    @Test fun lastPageAloneOrPaired() {
        assertEquals(listOf(0, 1, 3, 5, 7, 9), walk(10)) // ten pages: the last stands alone
        assertEquals(1, span(9, 10))
        assertEquals(2, span(7, 9)) // nine pages: the last is paired
    }

    @Test fun wideStandsAloneAndPairsRestartAfterIt() {
        val wide: (Int) -> Boolean = { it == 4 }
        assertEquals(listOf(0, 1, 3, 4, 5, 7, 9), walk(10, wide))
        assertEquals(1, span(4, 10, true, wide)) // the wide page
        assertEquals(1, span(3, 10, true, wide)) // the page before it is left alone
        assertEquals(2, span(5, 10, true, wide)) // a pair restarts after it
    }

    @Test fun oneAtATimeWhenTwoPagesAreOff() {
        assertEquals(1, span(1, 10, false))
        assertEquals(1, span(5, 10, false))
    }

    @Test fun backAnchor() {
        val n = 10
        assertEquals(3, ComicRules.backAnchor(5, n, true, none))
        assertEquals(1, ComicRules.backAnchor(3, n, true, none))
        assertEquals(0, ComicRules.backAnchor(1, n, true, none))
        assertEquals(4, ComicRules.backAnchor(5, n, true) { it == 3 }) // a wide page two back: one step
        assertEquals(4, ComicRules.backAnchor(5, n, false, none))
    }

    @Test fun snapToDefaultPairing() {
        val n = 10
        assertEquals(0, ComicRules.snap(0, n, true, none))
        assertEquals(1, ComicRules.snap(1, n, true, none))
        assertEquals(1, ComicRules.snap(2, n, true, none)) // an even page pairs with the one before
        assertEquals(3, ComicRules.snap(3, n, true, none)) // an odd page stays
        assertEquals(3, ComicRules.snap(4, n, true, none))
        assertEquals(4, ComicRules.snap(4, n, true) { it == 4 }) // a wide page stays where it is
        assertEquals(4, ComicRules.snap(4, n, false, none))
        assertEquals(9, ComicRules.snap(99, n, true, none))
        assertEquals(0, ComicRules.snap(-3, n, true, none))
    }

    @Test fun turningDirections() {
        assertEquals(1, ComicRules.stepForTap(ComicRules.tapZone(900f, 1000f), false))
        assertEquals(-1, ComicRules.stepForTap(ComicRules.tapZone(100f, 1000f), false))
        assertEquals(0, ComicRules.stepForTap(ComicRules.tapZone(500f, 1000f), false))
        assertEquals(1, ComicRules.stepForTap(ComicRules.tapZone(100f, 1000f), true))
        assertEquals(-1, ComicRules.stepForTap(ComicRules.tapZone(900f, 1000f), true))
        assertEquals(1, ComicRules.stepForSwipe(-300f, false)); assertEquals(-1, ComicRules.stepForSwipe(300f, false))
        assertEquals(1, ComicRules.stepForSwipe(300f, true)); assertEquals(-1, ComicRules.stepForSwipe(-300f, true))
    }

    @Test fun keepsTheNextTwoAndTheOneBefore() {
        assertEquals(listOf(2, 3, 0), ComicRules.keepAround(1, 1, 10))
        assertEquals(listOf(7, 8, 4), ComicRules.keepAround(5, 2, 10)) // a pair at 5-6
        assertEquals(listOf(8), ComicRules.keepAround(9, 1, 10))
        assertEquals(listOf(1, 2), ComicRules.keepAround(0, 1, 3))
    }

    @Test fun sampleSize() {
        assertEquals(1, ComicRules.sampleSize(1940, 2613, 1.5f)) // never above the source
        assertEquals(1, ComicRules.sampleSize(1940, 2613, 0.6f))
        assertEquals(2, ComicRules.sampleSize(1940, 2613, 0.5f)) // exactly half is enough
        assertEquals(2, ComicRules.sampleSize(1940, 2613, 0.45f))
        assertEquals(8, ComicRules.sampleSize(13330, 10801, 1080f / 13330f)) // 12.3 -> 8
        // zoomed in on the huge page: 13330 x 10801 / 2 is 36 MP, / 4 is 9 MP
        assertEquals(4, ComicRules.sampleSize(13330, 10801, 0.9f))
        assertEquals(8, ComicRules.sampleSize(13330, 10801, 0.9f, maxDim = 2000))
    }

    @Test fun panLimits() {
        assertEquals(50f, ComicRules.clampOffset(900f, 1000f, 300f)) // smaller than the view: centred
        assertEquals(0f, ComicRules.clampOffset(2000f, 1000f, 120f))
        assertEquals(-1000f, ComicRules.clampOffset(2000f, 1000f, -4000f))
        assertEquals(-400f, ComicRules.clampOffset(2000f, 1000f, -400f))
        assertEquals(ComicRules.MAX_ZOOM, ComicRules.clampZoom(9f)); assertEquals(1f, ComicRules.clampZoom(.5f))
        assertEquals(0.5f, ComicRules.fitScale(2000f, 1000f, 1000f, 1000f, false))
        assertEquals(0.25f, ComicRules.fitScale(4000f, 1000f, 1000f, 1000f, true))
    }
}
