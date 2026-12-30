package dev.unison.server.video

import java.util.concurrent.Executors
import kotlin.test.*

class PreviewTimelineTest {
    private val src = PreviewSource("mkv", "h264", "yuv420p", "High", 1920, 1080, 5000, 1)
    private val guide = PreviewGuide("p1", 712_055L, src, listOf(VideoMarker("intro", 0, 20000)), null)

    @Test fun cuesAreContiguousAndEndAtDuration() {
        val manifest = guide.manifest()
        assertEquals(72, manifest.count)
        assertEquals(10_000L, manifest.intervalMs)
        assertEquals(0L, manifest.cues.first().startMs)
        assertEquals(guide.duration, manifest.cues.last().endMs)
        assertTrue(manifest.cues.zipWithNext().all { (a,b) -> a.endMs == b.startMs && a.index + 1 == b.index })
        assertTrue(guide.copy(duration = 86_400_000L).manifest().count <= 1000)
    }

    @Test fun deniedRequestsAndNamedMarkersNeverOpenMedia() {
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            PreviewTimeline(timer, { error("Unexpected media access") }, { false }).use { api ->
                assertNull(api.frame(guide, -1) { true })
                assertNull(api.frame(guide, guide.count) { true })
                assertNull(api.frame(guide, 1) { false })
                assertEquals(PreviewMarkers(guide.named, false), api.poll(guide) { true })
                val peer = PreviewPeer("p2", 700_000L)
                assertTrue(api.poll(guide.copy(peer = peer)) { true }.pending)
                assertFalse(api.poll(guide.copy(peer = peer, named = guide.named +
                    VideoMarker("credits", 690000, 712055, true))) { true }.pending)
            }
        } finally { timer.shutdownNow() }
    }
}
