package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals

class TheaterNavigationTest {
    private fun episode(id: String, show: String) = VideoClient.Summary(
        id, "episode", id, "", 0, 1000L, "", null, null, null, show, show, false, 0L, 0
    )

    @Test fun oneEntryPerSeriesPrefersUnfinishedEpisode() {
        val a = episode("1", "a")
        val b = episode("2", "b")
        assertEquals(listOf(a, b), watchingQueue(listOf(a), listOf(episode("3", "a"), b)))
    }

    @Test fun returnAfterReorderAdvanceAndRemoval() {
        val a = episode("1", "a")
        val b = episode("2", "b")
        val target = TheaterPosition(a.id, a.showId, 4)
        assertEquals(1, target.resolve(listOf(b, a)))
        assertEquals(0, target.resolve(listOf(episode("3", "a"), b)))
        assertEquals(0, target.resolve(listOf(b)))
        assertEquals(-1, target.resolve(emptyList()))
    }

    @Test fun oneClockAcrossCreditsPauseAndEnd() {
        val timer = EpisodeCountdown()
        assertEquals(8, timer.tick(0, 8, true))
        assertEquals(5, timer.tick(3100, 8, true))
        assertEquals(5, timer.tick(3300, 8, false))
        assertEquals(5, timer.tick(40000, 8, true))
        assertEquals(0, timer.tick(44900, 8, true))
        timer.reset()
        assertEquals(8, timer.tick(46000, 8, true))
    }
}
