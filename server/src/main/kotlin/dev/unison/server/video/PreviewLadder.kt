package dev.unison.server.video

/** The video bitrate is a ceiling. HLS bandwidth includes AAC and transport overhead. */
internal data class PreviewRung(val height: Int, val width: Int, val rate: Int) {
    val bandwidthKbps get() = (rate + 160) * 12 / 10
    fun dimensions(video: PreviewSource): Pair<Int, Int> {
        val factor = minOf(1.0, width.toDouble() / video.width, height.toDouble() / video.height)
        fun even(n: Int) = ((factor * n).toInt() / 2 * 2).coerceAtLeast(2)
        return even(video.width) to even(video.height)
    }
}

internal object PreviewLadder {
    private val levels = listOf(
        PreviewRung(360, 640, 750), PreviewRung(480, 854, 1600),
        PreviewRung(720, 1280, 3200), PreviewRung(1080, 1920, 5500),
    )

    fun fixed(height: Int) = levels.first { it.height == height }

    fun select(src: PreviewSource, caps: VideoClientCaps, gpu: Boolean, burn: Boolean): List<PreviewRung> {
        if (src.width < 2 || src.height < 2) return emptyList()
        // Keep the CPU tone mapper and image subtitle path within the preview's CPU quota.
        val maxHeight = if (gpu && !burn && !PreviewEncoder.toneMap(src)) 1080 else 720
        return levels.filter { level ->
            level.height <= maxHeight &&
                (caps.maxWidth <= 0 || level.dimensions(src).first <= caps.maxWidth) &&
                (caps.maxBitrateKbps <= 0 || level.bandwidthKbps <= caps.maxBitrateKbps)
        }.distinctBy { it.dimensions(src) }.ifEmpty { listOf(levels.first()) }
    }

    fun master(src: PreviewSource, levels: List<PreviewRung>) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:6")
        appendLine("#EXT-X-INDEPENDENT-SEGMENTS")
        for (level in levels) {
            val (w,h) = level.dimensions(src)
            appendLine("#EXT-X-STREAM-INF:BANDWIDTH=" + level.bandwidthKbps * 1000 + ",RESOLUTION=" + w + "x" + h + ",FRAME-RATE=24.000")
            appendLine("v" + level.height + "/index.m3u8")
        }
    }
}
