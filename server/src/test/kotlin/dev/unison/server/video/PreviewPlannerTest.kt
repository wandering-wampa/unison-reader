package dev.unison.server.video

import kotlin.test.*

class PreviewPlannerTest {
    private val source = PreviewSource("mp4", "h264", "yuv420p", "High", 1920, 1080, 8000, 1)
    private val aac = VideoStreamTrack("a0", "audio", "aac", profile = "LC", channels = 2)
    private val web = VideoClientCaps(platform = "web", containers = listOf("mp4"),
        videoCodecs = listOf("h264"), audioCodecs = listOf("aac"))
    private fun plan(src: PreviewSource = source, audio: VideoStreamTrack? = aac,
                     caps: VideoClientCaps = web, quality: String = "original", burn: Boolean = false) =
        PreviewPlanner.choose(src, audio, VideoPlaybackRequest(quality = quality, caps = caps), burn)

    @Test fun mp4DirectPlayRetainsAacIncludingClientSideSurroundDownmix() {
        assertEquals("direct", plan().mode)
        val surround = plan(audio = aac.copy(channels = 6))
        assertEquals("direct", surround.mode)
        assertEquals(6, surround.channels)
        assertEquals(0, plan(audio = null).channels)
        assertEquals("direct", plan(source.copy(audioCount = 0), audio = null).mode)
    }

    @Test fun webMkvRemuxesButAndroidCanPlayTheOriginalContainer() {
        val mkv = source.copy(container = "mkv")
        val advertisedMkv = web.copy(containers = listOf("mp4", "mkv"))
        assertEquals("remux", plan(mkv, caps = advertisedMkv).mode)
        assertEquals("direct", plan(mkv, caps = advertisedMkv.copy(platform = "android")).mode)
        assertEquals("remux", plan(mkv, audio = null).mode)
        assertEquals("remux", plan(mkv, audio = aac.copy(channels = 6)).mode)
    }

    @Test fun unsupportedMkvAudioConvertsWithoutUpmixing() {
        val mkv = source.copy(container = "mkv")
        val ac3 = aac.copy(codec = "ac3", profile = "", channels = 6)
        assertEquals(PreviewPlan("audio", "AC3 to AAC · original video", 2), plan(mkv, ac3))
        assertEquals(6, plan(mkv, ac3, web.copy(maxAudioChannels = 6)).channels)
        assertEquals(2, plan(mkv, ac3.copy(channels = 2), web.copy(maxAudioChannels = 6)).channels)
        assertEquals(1, plan(mkv, ac3.copy(channels = 1), web.copy(maxAudioChannels = 6)).channels)
    }

    @Test fun androidOriginalSurroundRequiresTheAdvertisedCodecAndOutput() {
        val ac3 = aac.copy(codec = "ac3", profile = "", channels = 6)
        val android = web.copy(platform = "android", audioCodecs = listOf("aac", "ac3"), maxAudioChannels = 6)
        assertEquals("direct", plan(audio = ac3, caps = android).mode)
        assertEquals("transcode", plan(audio = ac3, caps = android.copy(maxAudioChannels = 2)).mode)
        assertEquals("transcode", plan(audio = ac3, caps = web.copy(audioCodecs = listOf("aac", "ac3"))).mode)
    }

    @Test fun tenBitRequiresTheMatchingExplicitCapability() {
        for ((codec, profile, eightKey, tenKey) in listOf(
            listOf("hevc", "Main 10", "hevc", "hevc10"),
            listOf("av1", "Main", "av1", "av1-10"),
        )) {
            val src = source.copy(codec = codec, profile = profile, pixelFormat = "yuv420p10le", tag = "hvc1")
            assertEquals("transcode", plan(src, caps = web.copy(videoCodecs = listOf(eightKey))).mode)
            assertEquals("direct", plan(src, caps = web.copy(videoCodecs = listOf(tenKey))).mode)
        }
        assertEquals("transcode", plan(source.copy(pixelFormat = "yuv420p10le", profile = "High 10")).mode)
    }

    @Test fun hdrNeedsAnExplicitDisplayAndCodecAndRespectsSdr() {
        val video = source.copy(codec = "hevc", profile = "Main 10", pixelFormat = "yuv420p10le",
            transfer = "smpte2084", tag = "hvc1")
        val caps = web.copy(videoCodecs = listOf("hevc10"), hdr = "hdr10")
        assertEquals("direct", plan(video, caps = caps).mode)
        assertEquals("transcode", plan(video, caps = caps.copy(hdr = "hlg")).mode)
        assertEquals("transcode", plan(video, caps = web.copy(hdr = "hdr10")).mode)
        val req = VideoPlaybackRequest(caps = caps)
        assertEquals("transcode", PreviewPlanner.choose(video, aac, req, false, "sdr").mode)
    }

    @Test fun mainProfilesAndHevcSampleEntryMustMatch() {
        val hevc = source.copy(codec = "hevc", profile = "Main", tag = "hvc1")
        val caps = web.copy(videoCodecs = listOf("hevc", "hevc10"))
        assertEquals("direct", plan(hevc, caps = caps).mode)
        assertEquals("transcode", plan(hevc.copy(tag = "hev1"), caps = caps).mode)
        assertEquals("transcode", plan(hevc.copy(profile = "Main 10"), caps = caps).mode)
        assertEquals("transcode", plan(source.copy(pixelFormat = "yuv422p")).mode)
        assertEquals("transcode", plan(source.copy(codec = "vp9")).mode)
    }

    @Test fun explicitQualityBurnHdrAndDeviceBudgetsForceVideoTranscode() {
        for (quality in listOf("1080p", "720p", "480p")) {
            val fallback = plan(quality = quality)
            assertEquals("transcode", fallback.mode)
            assertEquals("Requested $quality", fallback.reason)
            assertEquals(2, fallback.channels)
        }
        assertEquals("transcode", plan(burn = true).mode)
        for (transfer in listOf("smpte2084", "arib-std-b67"))
            assertEquals("transcode", plan(source.copy(transfer = transfer)).mode)
        assertEquals("transcode", plan(caps = web.copy(maxWidth = 1280)).mode)
        assertEquals("transcode", plan(caps = web.copy(maxBitrateKbps = 4000)).mode)
        assertEquals("transcode", plan(source.copy(bitrate = 0), caps = web.copy(maxBitrateKbps = 8000)).mode)
        assertEquals("direct", plan(caps = web.copy(maxWidth = 1920, maxBitrateKbps = 8000)).mode)
    }

    @Test fun nonCopyableOriginalTracksFallBackToVideoEncoding() {
        assertEquals("transcode", plan(audio = aac.copy(codec = "dts", channels = 6)).mode)
        assertEquals("transcode", plan(audio = aac.copy(profile = "HE-AAC")).mode)
        assertEquals("transcode", plan(source.copy(audioCount = 2)).mode)
        assertEquals("audio", plan(source.copy(container = "mkv"), audio = aac.copy(profile = "HE-AAC")).mode)
        assertEquals("transcode", plan(source.copy(container = "mkv", codec = "hevc", profile = "Main"),
            caps = web.copy(videoCodecs = listOf("hevc"))).mode)
    }

    @Test fun timelineUsesRealKeyframesAndRetainsTheFinalPartialSegment() {
        assertEquals(listOf(0L, 4100L, 7800L, 12000L),
            PreviewPlanner.boundaries(listOf(0L, 1000L, 4100L, 7800L, 11500L), 12000, 1200000))
        assertEquals(listOf(0L, 4000L, 8000L, 9000L),
            PreviewPlanner.boundaries(listOf(200L, 4000L, 8000L), 9000, 1000))
    }

    @Test fun unsafeOrMissingKeyframeTimelinesAreRejected() {
        for (cues in listOf(emptyList(), listOf(-1L), listOf(251L), listOf(0L, 5000L, 4000L), listOf(0L, 13000L)))
            assertNull(PreviewPlanner.boundaries(cues, 12000, 1000))
        assertNull(PreviewPlanner.boundaries(listOf(0L), 0, 1000))
        assertNull(PreviewPlanner.boundaries(listOf(0L, 17000L), 18000, 1000))
        assertNull(PreviewPlanner.boundaries(listOf(0L, 4000L), 8000, 100L * 1024 * 1024))
        assertNull(PreviewPlanner.boundaries((0..10000).map { it * 4000L }, 40004000, 1000))
    }
}
