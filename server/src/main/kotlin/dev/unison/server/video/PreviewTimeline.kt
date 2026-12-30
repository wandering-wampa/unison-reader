package dev.unison.server.video

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable

@Serializable
internal data class PreviewMarkers(val markers: List<VideoMarker>, val pending: Boolean)

internal data class PreviewPeer(val part: String, val duration: Long)
internal data class PreviewGuide(
    val part: String, val duration: Long, val video: PreviewSource,
    val named: List<VideoMarker>, val peer: PreviewPeer?,
) {
    val interval = maxOf(10_000L, ((duration + 999_999) / 1_000_000) * 1000)
    val count = ((duration + interval - 1) / interval).toInt()
    fun manifest() = VideoTrickplayManifest(part, interval, count, List(count) { index ->
        VideoTrickplayCue(index, index * interval, minOf(duration, (index + 1) * interval))
    })
}

/** One low-priority analysis at a time. All preview data stays in bounded memory. */
internal class PreviewTimeline(
    private val timer: ScheduledExecutorService,
    private val resolve: (String) -> File?,
    private val spare: () -> Boolean,
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "preview-themes").apply { isDaemon = true } }
    private val analyzing = AtomicBoolean()
    private val imageSlot = Semaphore(1)
    private val frames = object : LinkedHashMap<Pair<String, Int>, ByteArray>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, Int>, ByteArray>) = size > 120
    }
    private val detected = ConcurrentHashMap<String, List<VideoMarker>>()
    @Volatile private var stopped = false

    fun markers(guide: PreviewGuide) = (guide.named + detected[guide.part].orEmpty()).sortedBy { it.startMs }

    fun poll(guide: PreviewGuide, live: () -> Boolean): PreviewMarkers {
        val peer = guide.peer
        if (peer == null || stopped || detected.containsKey(guide.part) ||
            guide.named.map { it.type }.containsAll(listOf("intro","credits"))) return PreviewMarkers(markers(guide), false)
        if (spare() && analyzing.compareAndSet(false, true)) {
            worker.execute {
                try {
                    val matches = mutableListOf<VideoMarker>()
                    for (ending in listOf(false, true)) {
                        if (guide.named.any { it.type == if (ending) "credits" else "intro" }) continue
                        if (stopped || !live() || !spare()) return@execute
                        val length = if (ending) 90_000L else 180_000L
                        val offset = if (ending) guide.duration - length else 0L
                        val a = fingerprint(guide.part, offset, length)
                        if (stopped || !live() || !spare()) return@execute
                        val b = fingerprint(peer.part, if (ending) peer.duration - length else 0L, length)
                        PreviewMatch.find(a, b, offset, guide.duration, ending)?.let(matches::add)
                    }
                    // Only short marker intervals are retained, never the fingerprints.
                    if (!stopped) detected[guide.part] = matches
                } finally { analyzing.set(false) }
            }
        }
        return PreviewMarkers(markers(guide), true)
    }

    private fun fingerprint(part: String, offset: Long, length: Long): IntArray {
        val bytes = extract(part, offset, emptyList(), listOf(
            "-map", "0:a:0", "-vn", "-sn", "-dn", "-t", (length / 1000).toString(),
            "-ac", "1", "-ar", "11025", "-f", "chromaprint", "-fp_format", "raw",
        ), 6800, 14) ?: return IntArray(0)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        return IntArray(buffer.remaining()).also { buffer.get(it) }
    }

    fun frame(guide: PreviewGuide, index: Int, live: () -> Boolean): ByteArray? {
        if (index !in 0 until guide.count || stopped || !live()) return null
        val key = guide.part to index
        synchronized(frames) { frames[key]?.let { return it } }
        if (!imageSlot.tryAcquire(350, TimeUnit.MILLISECONDS)) return null
        try {
            if (!live()) return null
            synchronized(frames) { frames[key]?.let { return it } }
            var filter = "scale=w=320:h=180:force_original_aspect_ratio=decrease:force_divisible_by=2:flags=fast_bilinear"
            if (PreviewEncoder.toneMap(guide.video)) filter += ",format=yuv420p10le,zscale=t=linear:npl=100,format=gbrpf32le," +
                "zscale=p=bt709,tonemap=tonemap=mobius:desat=2,zscale=t=bt709:m=bt709:r=tv,format=yuv420p"
            filter += ",pad=320:180:(ow-iw)/2:(oh-ih)/2,setsar=1"
            val jpeg = extract(guide.part, index * guide.interval, listOf("-noaccurate_seek", "-skip_frame", "nokey"),
                listOf("-map", "0:V:0", "-an", "-sn", "-dn", "-vf", filter, "-frames:v", "1",
                    "-c:v", "mjpeg", "-threads", "1", "-q:v", "4", "-f", "image2pipe"), 96 * 1024, 5) ?: return null
            if (jpeg.size < 4 || jpeg[0] != (-1).toByte() || jpeg[1] != 0xd8.toByte() || !live()) return null
            synchronized(frames) { frames[key] = jpeg }
            return jpeg
        } finally { imageSlot.release() }
    }

    private fun extract(part: String, at: Long, input: List<String>, output: List<String>, cap: Int, seconds: Long): ByteArray? {
        if (stopped || at < 0) return null
        val file = resolve(part) ?: return null
        val args = listOf("nice", "-n", "15", "ffmpeg", "-hide_banner", "-nostdin", "-loglevel", "error",
            "-protocol_whitelist", "file", "-threads", "1", "-filter_threads", "1", "-ss", (at / 1000.0).toString()) +
            input + listOf("-i", file.absolutePath) + output + "pipe:1"
        return runCatching {
            val child = ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                val timeout = timer.schedule({ child.destroyForcibly() }, seconds, TimeUnit.SECONDS)
                try {
                    val bytes = child.inputStream.use { it.readNBytes(cap + 1) }
                    bytes.takeIf { it.size in 1..cap && child.waitFor(1, TimeUnit.SECONDS) && child.exitValue() == 0 }
                } finally { timeout.cancel(false) }
            } finally { if (child.isAlive) child.destroyForcibly() }
        }.getOrNull()
    }

    override fun close() {
        stopped = true
        worker.shutdownNow()
        synchronized(frames) { frames.clear() }
        detected.clear()
    }
}
