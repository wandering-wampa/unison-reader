package dev.unison.server.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PreviewLadderTest {
    private val source = PreviewSource("mp4", "h264", "yuv420p", "High", 1920, 1080, 8000, 1)

    @Test fun bandwidthAndWidthCapsFilterRungs() {
        val selected = PreviewLadder.select(
            source,
            VideoClientCaps(maxWidth = 1280, maxBitrateKbps = 4000),
            gpu = true,
            burn = false,
        )
        assertEquals(listOf(360, 480), selected.map { it.height })
        assertTrue(selected.all { it.width <= 1280 && it.bandwidthKbps <= 4000 })
        assertEquals(4032, PreviewLadder.fixed(720).bandwidthKbps)
    }

    @Test fun cpuHdrAndBurnStayWithin720pWhileEligibleGpuCanUse1080p() {
        assertEquals(listOf(360, 480, 720), PreviewLadder.select(source, VideoClientCaps(), gpu = false, burn = false).map { it.height })
        assertEquals(listOf(360, 480, 720), PreviewLadder.select(source, VideoClientCaps(), gpu = true, burn = true).map { it.height })
        assertEquals(
            listOf(360, 480, 720),
            PreviewLadder.select(source.copy(transfer = "smpte2084"), VideoClientCaps(), gpu = true, burn = false).map { it.height },
        )
        assertEquals(listOf(360, 480, 720, 1080), PreviewLadder.select(source, VideoClientCaps(), gpu = true, burn = false).map { it.height })
    }

    @Test fun smallSourceProducesNoDuplicateOrUpscaledResolutions() {
        val small = source.copy(width = 640, height = 360)
        val selected = PreviewLadder.select(small, VideoClientCaps(), gpu = true, burn = false)
        val dimensions = selected.map { it.dimensions(small) }
        assertEquals(listOf(360), selected.map { it.height })
        assertEquals(dimensions.distinct(), dimensions)
        assertTrue(dimensions.all { (width, height) -> width <= small.width && height <= small.height })
    }

    @Test fun masterPlaylistUsesRungUrlsDimensionsAndBandwidth() {
        val levels = listOf(PreviewLadder.fixed(360), PreviewLadder.fixed(720))
        val master = PreviewLadder.master(source, levels)
        assertTrue(master.contains("#EXT-X-STREAM-INF:BANDWIDTH=4032000,RESOLUTION=1280x720,FRAME-RATE=24.000\nv720/index.m3u8"))
        assertTrue(master.contains("v360/index.m3u8"))
        assertTrue(master.startsWith("#EXTM3U\n#EXT-X-VERSION:6\n"))
    }

    @Test fun shortClipSizedSourceKeepsOnlyItsNativeResolution() {
        val shortClip = source.copy(width = 320, height = 180)
        val selected = PreviewLadder.select(shortClip, VideoClientCaps(), gpu = true, burn = false)
        assertEquals(1, selected.size)
        assertEquals(320 to 180, selected.single().dimensions(shortClip))
    }
}
