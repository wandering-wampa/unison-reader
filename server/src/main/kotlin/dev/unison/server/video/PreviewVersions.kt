package dev.unison.server.video

internal object PreviewVersions {
    private val cuts = listOf(
        Regex("""\bdirector'?s\s+cut\b""") to "Director’s cut",
        Regex("""\bextended(?:\s+(?:cut|edition))?\b""") to "Extended",
        Regex("""\btheatrical(?:\s+cut)?\b""") to "Theatrical",
        Regex("""\bunrated\b""") to "Unrated",
        Regex("""\bfinal\s+cut\b""") to "Final cut",
        Regex("""\bremastered\b""") to "Remastered"
    )
    fun edition(name: String): String {
        val words = name.lowercase().replace(Regex("[._-]+"), " ")
        return cuts.firstOrNull { it.first.containsMatchIn(words) }?.second.orEmpty()
    }

    /** Explicit selection wins. Prefer a standard cut when the same movie has several edits. */
    fun select(versions: List<VideoMediaVersion>, req: VideoPlaybackRequest): VideoMediaVersion? {
        if (!req.versionId.isNullOrBlank()) return versions.find { it.id == req.versionId }
        if (versions.size < 2) return versions.firstOrNull()
        val c = req.caps
        val target = minOf(when (req.quality) {
            "480p" -> 480; "720p" -> 720; "1080p" -> 1080; else -> 4320
        }, if (c.maxWidth > 0) c.maxWidth * 9 / 16 else 4320)
        fun height(v: VideoMediaVersion) = if (v.resolution == "4K") 2160 else v.resolution.removeSuffix("p").toIntOrNull() ?: 0
        fun fits(v: VideoMediaVersion) = height(v) in 1..target &&
            (c.maxBitrateKbps <= 0 || v.bitrateKbps in 1..c.maxBitrateKbps)
        return versions.maxWithOrNull(compareBy<VideoMediaVersion>(
            { cuts.none { (_, label) -> label != "Theatrical" && it.label.startsWith(label) } },
            { fits(it) },
            { c.videoCodecs.isEmpty() || it.videoCodec in c.videoCodecs },
            { "HDR" !in it.label || c.platform != "web" },
            { if (fits(it)) height(it) else -kotlin.math.abs(height(it) - target) },
            { c.containers.isEmpty() || it.container in c.containers },
            { c.audioCodecs.isEmpty() || it.audioCodec in c.audioCodecs },
            { if (fits(it)) it.bitrateKbps else -it.bitrateKbps }
        ))
    }
}
