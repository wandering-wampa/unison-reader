package dev.unison.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HybridPanelDetectorTest {
    @Test fun cleanGridStaysOnGutterPass() {
        val grid = listOf(PanelRect(.05, .05, .9, .42), PanelRect(.05, .51, .9, .44))
        assertFalse(HybridPanelDetector.needsSecondPass(grid))
        assertTrue(HybridPanelDetector.needsSecondPass(emptyList()))
        assertTrue(HybridPanelDetector.needsSecondPass(grid + PanelRect(.03, .3, .04, .15)))
    }

    @Test fun paddingSliversAndDuplicatesAreDiscardedWhileAnInsetCanSurvive() {
        // A 320px page padded by 160px at each side of the detector's 640px square.
        val rows = arrayOf(
            floatArrayOf(320f, 321f, 300f, 100f, 180f, 280f),
            floatArrayOf(180f, 180f, 200f, 320f, 440f, 500f),
            floatArrayOf(280f, 280f, 60f, 140f, 5f, 80f),
            floatArrayOf(270f, 268f, 70f, 600f, 160f, 90f),
            floatArrayOf(.93f, .85f, .81f, .78f, .75f, .49f),
        )
        val hits = HybridPanelDetector.select(rows, 320, 640, 160, 0)
        assertEquals(listOf(.93f, .81f), hits.map { it.second })
        assertEquals(.0625, hits.first().first.x)
    }
}
