package dev.unison.server.video

import kotlin.random.Random
import kotlin.test.*

class PreviewMatchTest {
    private fun noise(size: Int, seed: Int): IntArray {
        val random = Random(seed)
        return IntArray(size) { random.nextInt() }
    }

    private fun aligned(seed: Int = 17): Pair<IntArray, IntArray> {
        val a = noise(220, seed)
        val b = noise(230, seed + 1)
        val shared = noise(120, seed + 2)
        shared.copyInto(a, destinationOffset = 20)
        shared.copyInto(b, destinationOffset = 75)
        return a to b
    }

    @Test fun findsSustainedIntroAtItsOffset() {
        val (a, b) = aligned()
        val offset = 5_000L
        val marker = assertNotNull(PreviewMatch.find(a, b, offset, 600_000L, ending = false))
        assertEquals("intro", marker.type)
        assertTrue(marker.startMs in offset + 2_000L..offset + 5_000L, "start was ${marker.startMs}")
        assertTrue(marker.endMs - marker.startMs >= 9_000L)
        assertFalse(marker.final)
    }

    @Test fun rejectsSilenceUnrelatedAndTooShortFingerprints() {
        val silence = IntArray(200)
        assertNull(PreviewMatch.find(silence, silence.copyOf(), 0, 600_000L, ending = false))

        val (a, b) = aligned()
        assertNull(PreviewMatch.find(a, noise(b.size, 901), 0, 600_000L, ending = false))
        assertNull(PreviewMatch.find(a.copyOf(81), b.copyOf(81), 0, 600_000L, ending = false))
    }

    @Test fun creditsNeedToBeNearTheEnd() {
        val (a, b) = aligned(31)
        assertNull(PreviewMatch.find(a, b, 300_000L, 600_000L, ending = true))

        assertNull(PreviewMatch.find(a, b, 440_000L, 450_000L, ending = true))
        val marker = assertNotNull(PreviewMatch.find(a, b, 430_000L, 450_000L, ending = true))
        assertEquals("credits", marker.type)
        assertTrue(marker.final)
        assertEquals(450_000L, marker.endMs)
    }
}
