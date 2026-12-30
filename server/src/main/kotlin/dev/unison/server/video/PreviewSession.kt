package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.*

/**
 * Full VOD timeline with a bounded, seekable window of H.264/AAC transport streams.
 * FFmpeg publishes complete segments by rename. Keep the encoder running continuously
 * across adjacent segments so AAC priming only happens at startup or after a seek.
 * All scratch files are private to this session on the Linux preview's tmpfs.
 */
internal class PreviewSession(
    val user: Long, private val duration: Long, private var height: Int, private val audio: Int,
    private val encoders: Semaphore, private val cleanup: ScheduledExecutorService,
    private val subtitles: List<VideoStreamTrack> = emptyList(),
    private val burn: Int? = null, private val direct: Boolean = false,
    private val copy: PreviewCopyStream? = null,
    private val video: PreviewSource? = null,
    @Volatile private var engine: PreviewEncoder.Engine = PreviewEncoder.Engine.CPU,
    private val levels: List<PreviewRung> = emptyList(),
    private val mode: String = if (direct) "direct" else "transcode",
    val guide: PreviewGuide? = null,
    val displayTitle: String = "",
    val audioFormat: String = "",
    val deviceKey: String = "",
    val playbackKey: String = "",
    val itemId: String = "",
    private val source: () -> File?,
) : AutoCloseable {
    val started = System.currentTimeMillis()
    @Volatile var touched = System.currentTimeMillis()
    private val segmentMs = 4000L
    private val count = ((duration + segmentMs - 1) / segmentMs).toInt()
    @Volatile private var encoder: Encoder? = null
    private var work: File? = null
    @Volatile private var closed = false
    fun isOpen() = !closed
    fun directPart() = guide?.part?.takeIf { direct && !closed }
    private data class Segment(val height: Int, val kbps: Int, val elapsed: Long, val switches: Int)
    @Volatile private var latest: Segment? = null
    @Volatile private var fallbacks = 0

    // Polling must not lock out a segment request, or extend session lifetime.
    fun diagnostics(): PreviewDiagnostics? {
        if (closed) return null
        val gpu = if (mode == "transcode") PreviewGpu.snapshot() else PreviewGpuStats()
        val worker = encoder
        val last = latest
        val name = when {
            direct -> "Direct play"
            mode == "remux" -> "Stream copy"
            mode == "audio" -> "Video copy + AAC"
            worker == null && last == null -> "Waiting for playback"
            engine == PreviewEncoder.Engine.CUDA -> "NVDEC + NVENC"
            engine == PreviewEncoder.Engine.NVENC -> "CPU decode + NVENC"
            else -> "CPU · H.264"
        }
        val output = when {
            mode != "transcode" -> "Original"
            last != null -> last.height.toString() + "p"
            levels.isNotEmpty() -> "Adaptive"
            else -> height.toString() + "p"
        }
        return PreviewDiagnostics(mode, levels.isNotEmpty(), name, output,
            worker?.working() == true || copy?.running == true,
            last?.kbps ?: (if (mode == "transcode") 0 else video?.bitrate ?: 0),
            last?.elapsed ?: 0, worker?.speed() ?: 0.0, last?.switches ?: 0, fallbacks,
            gpu.encodePct, gpu.decodePct, gpu.memoryMiB, gpu.totalMiB, gpu.tempC).takeUnless { closed }
    }

    // Subtitle I/O must not hold the segment lock while the NAS serves a seek.
    fun captions(id: String, name: String, at: Int?): ByteArray? {
        if (closed) return null
        val track = subtitles.firstOrNull { it.id == id && it.canDirectRenderWeb } ?: return null
        if (track.externalUrl?.substringAfterLast('/') != name) return null
        touched = System.currentTimeMillis()
        val video = source() ?: return null
        val data = when {
            name == "full.vtt" && at == null -> SidecarSubtitles.read(video, track.id)
            name == "window.vtt" && at != null && at >= 0 && at % 60 == 0 && at * 1000L < duration ->
                PreviewSubtitles.window(video, track.id.removePrefix("emb").toIntOrNull() ?: return null, at, cleanup)
            else -> null
        }
        return data?.takeUnless { closed }
    }

    private fun playlist() = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        appendLine("#EXT-X-TARGETDURATION:4")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        for (n in 0 until count) {
            val len = minOf(segmentMs, duration - n * segmentMs) / 1000.0
            appendLine("#EXTINF:" + String.format(Locale.ROOT, "%.3f", len) + ",")
            appendLine("$n.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    // FFmpeg 4.4 has no configurable read-ahead rate. Apply backpressure to our own
    // child inside the private PID namespace. The muxer also enforces a file count cap.
    private inner class Encoder(val child: Process, val dir: File, start: Int) {
        @Volatile var requested = start
        @Volatile var lastRead = System.nanoTime()
        @Volatile private var paused = false
        private val progress = PreviewProgress()
        fun working() = child.isAlive && !paused
        fun speed() = if (working()) progress.speedAt(System.nanoTime()) else 0.0
        private var stopped = false
        private val timer = cleanup.scheduleWithFixedDelay({ regulate() }, 250, 250, TimeUnit.MILLISECONDS)

        init {
            child.onExit().thenRun { timer.cancel(false); encoders.release() }
            kotlin.concurrent.thread(isDaemon = true, name = "preview-progress") {
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        for (line in lines) if (line.startsWith("frame=")) {
                            line.substringAfter('=').trim().toIntOrNull()?.let { progress.update(it, System.nanoTime()) }
                        }
                    }
                } catch (_: java.io.IOException) { /* window ended */ }
            }
        }

        @Synchronized private fun regulate() {
            if (stopped || !child.isAlive) return
            if (System.nanoTime() - lastRead > TimeUnit.SECONDS.toNanos(45)) return stop()
            val full = File(dir, (requested + 3).toString() + ".ts").isFile
            if (paused == full) return
            val signal = if (full) "-STOP" else "-CONT"
            val ok = runCatching {
                val command = ProcessBuilder("/bin/kill", signal, child.pid().toString()).start()
                command.waitFor(1, TimeUnit.SECONDS) && command.exitValue() == 0
            }.getOrDefault(false)
            if (ok) paused = full else stop()
        }

        @Synchronized fun stop() {
            stopped = true
            timer.cancel(false)
            if (child.isAlive) child.destroyForcibly()
        }
    }

    private fun stopWindow() {
        encoder?.let {
            it.stop()
            it.child.waitFor(2, TimeUnit.SECONDS)
        }
        encoder = null
        work?.let { dir ->
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
        work = null
    }

    private fun start(index: Int) {
        stopWindow()
        val input = requireNotNull(source()) { "Video is unavailable" }
        val dir = Files.createTempDirectory("theater-").toFile()
        work = dir
        val level = PreviewLadder.fixed(height)
        val width = level.width
        val rate = level.rate
        val filter = PreviewEncoder.filter(engine, video, width, height)
        // Linear-light tone mapping runs on the CPU, even when decode and encode use NVIDIA.
        val filterThreads = if (PreviewEncoder.toneMap(video)) "2" else "1"
        val mapping = if (burn == null) listOf("-map", "0:V:0", "-vf", filter) else listOf(
            "-filter_complex_threads", filterThreads, "-filter_complex",
            // Convert HDR before overlay so white subtitle glyphs stay in SDR.
            "[0:V:0]$filter[base];[0:$burn][base]scale2ref[sub][video];[video][sub]overlay=eof_action=pass[out]",
            "-map", "[out]",
        )
        val args = listOf(
            "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file",
            "-progress", "pipe:1", "-nostats",
            "-threads", "2", "-filter_threads", filterThreads,
        ) + PreviewEncoder.inputArgs(engine, video) + listOf(
            "-ss", (index * 4).toString(), "-i", input.absolutePath,
        ) + mapping + listOf(
            "-map", "0:a:$audio?",
            "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn",
        ) + PreviewEncoder.videoArgs(engine != PreviewEncoder.Engine.CPU, rate) + PreviewEncoder.colorArgs(video) + listOf(
            "-c:a", "aac", "-b:a", "160k", "-ac", "2", "-ar", "48000",
            // Keep the same timestamps when the player jumps to a new position.
            "-output_ts_offset", (index * 4).toString(), "-avoid_negative_ts", "disabled",
            "-f", "hls", "-hls_time", "4", "-hls_flags", "temp_file+delete_segments", "-hls_list_size", "6",
            "-start_number", index.toString(), "-hls_segment_filename", "%d.ts", "batch.m3u8",
        )
        if (!encoders.tryAcquire(3, TimeUnit.SECONDS)) {
            stopWindow()
            throw PreviewBusy()
        }
        val child = try {
            ProcessBuilder(args).directory(dir)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: Exception) {
            encoders.release()
            throw IllegalStateException("Could not start encoder")
        }
        encoder = Encoder(child, dir, index)
    }

    @Synchronized fun asset(name: String): ProxiedStream? {
        if (closed || direct) return null
        touched = System.currentTimeMillis()
        fun reply(type: String, bytes: ByteArray) = ProxiedStream(200, type, bytes.size.toLong(), null, null, bytes.inputStream())
        fun manifest(text: String) = reply("application/vnd.apple.mpegurl", text.encodeToByteArray())
        if (levels.isNotEmpty() && name == "master.m3u8")
            return manifest(PreviewLadder.master(requireNotNull(video), levels))
        val level = if (levels.isEmpty()) null else
            levels.firstOrNull { name.startsWith("v" + it.height + "/") } ?: return null
        val path = if (level == null) name else name.substringAfter('/')
        if (path == "index.m3u8") return manifest(copy?.playlist() ?: playlist())
        val match = Regex("([0-9]{1,6})[.]ts").matchEntire(path) ?: return null
        val index = match.groupValues[1].toInt()
        val started = System.nanoTime()
        fun segment(bytes: ByteArray, len: Long): ProxiedStream {
            val prior = latest
            val changes = (prior?.switches ?: 0) + if (prior != null && prior.height != height) 1 else 0
            latest = Segment(height, (bytes.size * 8L / len.coerceAtLeast(1)).toInt(),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), changes)
            return reply("video/mp2t", bytes)
        }
        if (copy != null) return copy.segment(index)?.let { segment(it, copy.lengthMs(index)) }
        if (index !in 0 until count) return null
        // Variant probes are free. Only a real segment switches the single active window.
        if (level != null && level.height != height) {
            stopWindow()
            height = level.height
        }
        while (!closed) {
            val bytes = encodedSegment(index)
            if (bytes != null) return segment(bytes, minOf(segmentMs, duration - index * segmentMs))
            val next = PreviewEncoder.fallback(engine) ?: return null
            fallbacks++
            System.err.println("Preview encoder failed: $engine, retrying with $next")
            engine = next
        }
        return null
    }

    private fun encodedSegment(index: Int): ByteArray? {
        val running = encoder
        val cached = work?.let { File(it, "$index.ts").isFile } == true
        if (!cached && (running == null || !running.child.isAlive || index !in running.requested..running.requested + 1)) start(index)
        val active = requireNotNull(encoder)
        active.requested = maxOf(active.requested, index)
        active.lastRead = System.nanoTime()
        val file = File(work, "$index.ts")
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(22)
        while (!file.isFile && active.child.isAlive && System.nanoTime() < limit) Thread.sleep(40)
        if (!file.isFile || file.length() !in 188L..8_000_000L) {
            stopWindow()
            return null
        }
        return file.readBytes()
    }

    @Synchronized override fun close() {
        closed = true
        copy?.close()
        stopWindow()
    }
}
