package dev.homescreenreader

import kotlin.test.*

class FiguresTest {
    @Test fun `a percent rounds down`() {
        assertEquals(13, Figures.percent(5, 36))
        assertEquals(99, Figures.percent(299, 300))
    }

    @Test fun `a percent is 0 without a total and never leaves 0 to 100`() {
        assertEquals(0, Figures.percent(0, 0))
        assertEquals(0, Figures.percent(5L, -3L))
        assertEquals(100, Figures.percent(400L, 300L))
        assertEquals(0, Figures.percent(-4, 300))
        assertEquals(100, Figures.percent(300, 300))
    }

    @Test fun `a time is rounded to minutes and then split`() {
        assertEquals("1 h 00 min", Figures.duration(59.6))
        assertEquals("3 h 22 min", Figures.duration(201.6))
        assertEquals("12 min", Figures.duration(12.4))
        assertEquals("0 min", Figures.duration(0.0))
    }
}
