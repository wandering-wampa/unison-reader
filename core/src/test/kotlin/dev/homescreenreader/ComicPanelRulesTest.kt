package dev.homescreenreader

import dev.homescreenreader.ComicPanelRules.PageData
import dev.homescreenreader.ComicPanelRules.Rect
import dev.homescreenreader.ComicPanelRules.TURN
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComicPanelRulesTest {
    private val r = { x: Float -> Rect(x, 0f, 0.2f, 0.5f) }
    // Three panels: index 0 left, 1 middle, 2 right; right to left reads 2, 1, 0.
    private val three = PageData(5, "ready", listOf(r(0f), r(0.4f), r(0.8f)), listOf(2, 1, 0))
    private fun data(vararg d: PageData): (Int) -> PageData? = { p -> d.firstOrNull { it.page == p } }
    private fun ids(s: List<ComicPanelRules.Stop>) = s.map { it.page to it.index }

    @Test fun leftToRightFollowsPanelsOrder() { assertEquals(listOf(5 to 0, 5 to 1, 5 to 2), ids(ComicPanelRules.stops(listOf(5), false, data(three)))) }
    @Test fun rightToLeftFollowsRtlList() { assertEquals(listOf(5 to 2, 5 to 1, 5 to 0), ids(ComicPanelRules.stops(listOf(5), true, data(three)))) }
    @Test fun brokenRtlListIsIgnored() {
        for (bad in listOf(listOf(2, 1), listOf(0, 0, 1), listOf(0, 1, 7), emptyList())) {
            val d = PageData(5, "ready", three.panels, bad)
            assertEquals(listOf(5 to 0, 5 to 1, 5 to 2), ids(ComicPanelRules.stops(listOf(5), true, data(d))))
        }
    }
    @Test fun pagesWithNoneOrPendingHaveNoStops() {
        assertTrue(ComicPanelRules.stops(listOf(0), false, data(PageData(0, "none", emptyList(), emptyList()))).isEmpty())
        assertTrue(ComicPanelRules.stops(listOf(0), false, data(PageData(0, "pending", emptyList(), emptyList()))).isEmpty())
        assertTrue(ComicPanelRules.stops(listOf(0), false, data()).isEmpty())
        assertTrue(ComicPanelRules.stops(listOf(0, 1), false, data()).isEmpty())
    }
    @Test fun spreadWithOnePageLackingGetsAWholePageStop() {
        val none = PageData(4, "none", emptyList(), emptyList())
        assertEquals(listOf(4 to -1, 5 to 0, 5 to 1, 5 to 2), ids(ComicPanelRules.stops(listOf(4, 5), false, data(none, three))))
        assertEquals(listOf(5 to 0, 5 to 1, 5 to 2, 6 to -1), ids(ComicPanelRules.stops(listOf(5, 6), false, data(three))))
        val w = ComicPanelRules.stops(listOf(4, 5), false, data(three))
        assertEquals(1f, w[0].rect.w); assertEquals(1f, w[0].rect.h)
    }
    @Test fun spreadOfTwoPagesWithPanelsAnchorFirst() {
        val b = PageData(6, "ready", listOf(r(0f), r(0.5f)), listOf(1, 0))
        assertEquals(listOf(5 to 0, 5 to 1, 5 to 2, 6 to 0, 6 to 1), ids(ComicPanelRules.stops(listOf(5, 6), false, data(three, b))))
        assertEquals(listOf(5 to 2, 5 to 1, 5 to 0, 6 to 1, 6 to 0), ids(ComicPanelRules.stops(listOf(5, 6), true, data(three, b))))
    }
    @Test fun widePageIsOnePageWithItsOwnOrder() {
        val wide = PageData(3, "ready", listOf(Rect(0.05f, 0f, 0.9f, 0.4f), Rect(0f, 0.5f, 1f, 0.5f)), listOf(0, 1))
        assertEquals(listOf(3 to 0, 3 to 1), ids(ComicPanelRules.stops(listOf(3), true, data(wide))))
    }
    @Test fun badRectanglesAreDroppedKeepingIndices() {
        val d = PageData(1, "ready", listOf(Rect(0f, 0f, 0f, 0.5f), Rect(0f, 0f, 0.5f, 0.5f), Rect(0.9f, 0f, 0.5f, 0.5f), Rect(-0.1f, 0f, 0.5f, 0.5f)), listOf(3, 2, 1, 0))
        assertEquals(listOf(1 to 1), ids(ComicPanelRules.stops(listOf(1), false, data(d))))
        assertTrue(ComicPanelRules.stops(listOf(1), false, data(PageData(1, "ready", listOf(Rect(0f, 0f, 0f, 0f)), emptyList()))).isEmpty())
    }
    @Test fun stepWithinTheSceneAndAcrossIt() {
        assertEquals(1, ComicPanelRules.step(3, 0, 1)); assertEquals(0, ComicPanelRules.step(3, 1, -1))
        assertEquals(TURN, ComicPanelRules.step(3, 2, 1)); assertEquals(TURN, ComicPanelRules.step(3, 0, -1))
        assertEquals(TURN, ComicPanelRules.step(3, -1, 1)); assertEquals(TURN, ComicPanelRules.step(0, -1, -1)); assertEquals(TURN, ComicPanelRules.step(1, 0, 1))
    }
    @Test fun arriveFirstLastRememberedOrWhole() {
        assertEquals(0, ComicPanelRules.arrive(4, true, 1, -1)); assertEquals(0, ComicPanelRules.arrive(4, true, 0, -1))
        assertEquals(3, ComicPanelRules.arrive(4, true, -1, -1))
        assertEquals(2, ComicPanelRules.arrive(4, true, 1, 2)); assertEquals(1, ComicPanelRules.arrive(4, true, -1, 1))
        assertEquals(0, ComicPanelRules.arrive(4, true, 1, 9)) // a remembered stop not in the list
        assertEquals(-1, ComicPanelRules.arrive(4, false, 1, 2)); assertEquals(-1, ComicPanelRules.arrive(0, true, 1, -1))
    }
    @Test fun findByIdentityNotPosition() {
        val ltr = ComicPanelRules.stops(listOf(5), false, data(three)); val rl = ComicPanelRules.stops(listOf(5), true, data(three))
        assertEquals(0, ComicPanelRules.find(ltr, 5, 0)); assertEquals(2, ComicPanelRules.find(rl, 5, 0))
        assertEquals(-1, ComicPanelRules.find(ltr, 5, 9)); assertEquals(-1, ComicPanelRules.find(ltr, 4, 0))
    }
    @Test fun nearestStopToAPoint() {
        val s = ComicPanelRules.stops(listOf(5), false, data(three))
        assertEquals(1, ComicPanelRules.nearest(s, 5, 0.5f, 0.2f)) // inside the middle one
        assertEquals(2, ComicPanelRules.nearest(s, 5, 0.75f, 0.9f)) // below, nearest the right one
        assertEquals(-1, ComicPanelRules.nearest(emptyList(), 5, 0f, 0f))
        assertEquals(0, ComicPanelRules.nearest(s, 9, 0.5f, 0.5f))
    }
    @Test fun fitCentresWithMarginAndCap() {
        val f = ComicPanelRules.fit(100f, 200f, 300f, 200f, 1000f, 500f, 1f) // margin 20: 960/300 = 3.2, 460/200 = 2.3
        assertEquals(2.3f, f.scale, 1e-4f); assertEquals(500f - 250f * 2.3f, f.tx, 1e-3f); assertEquals(250f - 300f * 2.3f, f.ty, 1e-3f)
        assertEquals(8f, ComicPanelRules.fit(0f, 0f, 10f, 10f, 1000f, 1000f, 1f).scale) // a tiny rectangle is capped at 8 times the whole fit
    }
    @Test fun parsesTheServersAnswer() {
        val p = ComicPanelRules.parse("""{"issue":"a","version":2,"stamp":9,"enabled":true,"complete":false,"pages":[
            {"page":0,"state":"none","width":10,"height":10,"panels":[],"rtl":[],"note":"cover"},
            {"page":1,"state":"ready","width":10,"height":10,"panels":[[0,0,0.5,0.5],[0.5,0,0.5,0.5]],"rtl":[1,0]},
            {"page":2,"state":"pending","width":0,"height":0,"panels":[],"rtl":[]}]}""")
        assertTrue(p.enabled); assertEquals(false, p.complete); assertEquals(2, p.version); assertEquals(9L, p.stamp); assertEquals(3, p.pages.size)
        assertEquals(listOf(1 to 1, 1 to 0), ids(ComicPanelRules.stops(listOf(1), true, p.lookup())))
    }
}
