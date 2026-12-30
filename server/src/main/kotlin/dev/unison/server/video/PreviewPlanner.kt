package dev.unison.server.video

internal data class PreviewSource(
    val container: String, val codec: String, val pixelFormat: String, val profile: String,
    val width: Int, val height: Int, val bitrate: Int, val audioCount: Int,
    val transfer: String = "", val tag: String = "",
)

internal data class PreviewPlan(val mode: String, val reason: String, val channels: Int)

internal object PreviewPlanner {
    fun choose(src: PreviewSource, audio: VideoStreamTrack?, req: VideoPlaybackRequest, burn: Boolean, hdrMode: String = "auto"): PreviewPlan {
        val caps = req.caps
        fun encode(reason: String) = PreviewPlan("transcode", reason, if (audio == null) 0 else 2)
        if (burn) return encode("Image subtitles need to be drawn onto the video")
        if (req.quality != "original") return encode("Requested " + req.quality)
        if (caps.maxWidth > 0 && src.width > caps.maxWidth) return encode("Video exceeds the device width limit")
        if (caps.maxBitrateKbps > 0 && src.bitrate !in 1..caps.maxBitrateKbps) return encode("Original exceeds the bitrate budget")
        val hdr = when (src.transfer) {
            "smpte2084" -> "hdr10"
            "arib-std-b67" -> "hlg"
            else -> null
        }
        if (hdr != null && (hdrMode == "sdr" || caps.hdr != hdr)) return encode("HDR needs SDR output")
        val eight = src.pixelFormat in setOf("yuv420p", "yuvj420p")
        val ten = src.pixelFormat == "yuv420p10le"
        val key = when (src.codec) {
            "h264" -> "h264".takeIf { eight && src.profile in setOf("Baseline", "Constrained Baseline", "Main", "High") }
            "hevc" -> when {
                ten && src.profile == "Main 10" -> "hevc10"
                eight && src.profile == "Main" -> "hevc"
                else -> null
            }
            "av1" -> if (src.profile != "Main") null else if (ten) "av1-10" else if (eight) "av1" else null
            else -> null
        }
        val video = caps.videoCodecs.ifEmpty { listOf("h264") }
        if (key == null || key !in video) return encode(src.codec.uppercase() + " profile unavailable on this device")
        val android = caps.platform == "android"
        val original = src.container in caps.containers.ifEmpty { listOf("mp4") } &&
            (src.container == "mp4" || android && src.container == "mkv") &&
            (android || key !in setOf("hevc", "hevc10") || src.tag == "hvc1")
        val channels = audio?.channels ?: 0
        val aac = audio?.codec == "aac" && audio.profile in setOf("", "LC") && channels in 1..6
        val codecs = caps.audioCodecs.ifEmpty { listOf("aac") }
        // AAC decoders can downmix the original track locally. Do not upmix converted tracks.
        val supportedAudio = audio == null || (audio.codec in codecs && (aac ||
            android && audio.codec in setOf("ac3", "eac3", "opus", "flac", "mp3") &&
            channels in 1..caps.maxAudioChannels))
        if (original && supportedAudio && src.audioCount <= 1)
            return PreviewPlan("direct", "Original " + src.container.uppercase() + " supported by this device", channels)
        if (hdr != null) return encode("HDR requires direct play")
        if (key != "h264" || src.container != "mkv") return encode("Original tracks need a compatible stream")
        if (audio == null || aac && "aac" in codecs)
            return PreviewPlan("remux", "Repackaging MKV with original tracks", channels)
        val output = if (channels >= 6 && caps.maxAudioChannels >= 6) 6 else if (channels == 1) 1 else 2
        return PreviewPlan("audio", audio.codec.uppercase() + " to AAC · original video", output)
    }

    // MPEG-TS cuts must land on real keyframes, including after a seek.
    fun boundaries(cues: List<Long>, duration: Long, bytes: Long): List<Long>? {
        if (duration <= 0 || cues.firstOrNull() !in 0L..250L) return null
        val starts = mutableListOf(0L)
        var previous = -1L
        for (ms in cues) {
            if (ms < previous || ms > duration) return null
            previous = ms
            if (ms - starts.last() >= 3500 && duration - ms >= 900) starts.add(ms)
        }
        starts.add(duration)
        if (starts.size > 10000 || starts.zipWithNext().any { (a,b) ->
            b - a > 16000 || bytes.toDouble() * (b - a) / duration > 40 * 1024 * 1024
        }) return null
        return starts
    }
}
