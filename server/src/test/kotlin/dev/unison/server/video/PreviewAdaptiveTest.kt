package dev.unison.server.video

import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.test.*

class PreviewAdaptiveTest {
    @Test fun manifestsAreAlignedAndDoNotStartAnEncoder() {
        val pool = Executors.newScheduledThreadPool(1)
        val slots = Semaphore(2)
        val source = PreviewSource("mkv", "av1", "yuv420p10le", "Main", 1920, 1080, 8000, 1)
        val levels = PreviewLadder.select(source, VideoClientCaps(), gpu = true, burn = false)
        try {
            val session = PreviewSession(42, 26321, 720, 0, slots, pool, video = source, levels = levels) {
                error("Playlist and invalid requests may not start an encoder")
            }
            session.use {
                fun text(path: String) = assertNotNull(it.asset(path)).use { stream -> stream.body.readBytes().decodeToString() }
                val master = text("master.m3u8")
                val urls = master.lines().filter { url -> url.endsWith("m3u8") }
                assertEquals(4, urls.size)
                val variants = urls.map { path -> text(path) }
                assertEquals(1, variants.distinct().size)
                assertTrue(variants[0].contains("#EXTINF:2.321,\n6.ts"))
                for (bad in listOf("v360/7.ts", "v999/1.ts", "v360/../1.ts", "1.ts", "index.m3u8", "v720/v480/0.ts"))
                    assertNull(it.asset(bad))
                assertEquals(2, slots.availablePermits())
                assertTrue(assertNotNull(it.diagnostics()).adaptive)
                assertEquals(0, it.diagnostics()?.switches)
            }
            assertNull(session.diagnostics())
        } finally { pool.shutdownNow() }
    }

    @Test fun speedUsesFrameDeltasAndGoesStaleWhenPaused() {
        val sample = PreviewProgress()
        sample.update(2400, 1_000_000_000)
        sample.update(2424, 1_500_000_000)
        assertEquals(2.0, sample.speedAt(1_600_000_000))
        assertEquals(0.0, sample.speedAt(5_000_000_000))
    }

    @Test fun explicitAdaptiveCanOverrideAnOriginalFile() {
        val src = PreviewSource("mp4", "h264", "yuv420p", "High", 1920, 1080, 8000, 1)
        val audio = VideoStreamTrack("a0", "audio", "aac", channels = 2)
        assertEquals("direct", PreviewPlanner.choose(src, audio, VideoPlaybackRequest(), false).mode)
        assertEquals("transcode", PreviewPlanner.choose(src, audio, VideoPlaybackRequest(quality = "adaptive"), false).mode)
    }
}
