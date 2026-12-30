package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import java.util.concurrent.*

/**
 * A single muxer per active window keeps the original video timestamps and continuous audio.
 * Two alternating Linux FIFOs provide backpressure at segment boundaries, even on fast storage.
 * The muxer waits for the next reader and cannot accumulate segments on the preview tmpfs.
 */
internal class PreviewCopyStream(
    private val cuts: List<Long>, private val audio: Int, private val convertChannels: Int,
    private val slots: Semaphore, private val cleanup: ScheduledExecutorService,
    private val source: () -> File?,
) : AutoCloseable {
    private var dir: File? = null
    @Volatile private var process: Process? = null
    val running get() = process?.isAlive == true
    fun lengthMs(index: Int) = cuts[index + 1] - cuts[index]
    private var idle: ScheduledFuture<*>? = null
    private var next = -1
    private var pipe = 0

    fun playlist() = buildString {
        val lengths = cuts.zipWithNext { a,b -> b-a }
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        appendLine("#EXT-X-TARGETDURATION:" + (lengths.max() + 999) / 1000)
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        lengths.forEachIndexed { i, len ->
            appendLine("#EXTINF:" + len / 1000.0 + ",")
            appendLine("$i.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    private fun start(index: Int) {
        close()
        val file = requireNotNull(source())
        val work = Files.createTempDirectory("theater-copy-").toFile()
        dir = work
        val fifo = ProcessBuilder("mkfifo", "0.ts", "1.ts").directory(work).start()
        try { check(fifo.waitFor(2, TimeUnit.SECONDS) && fifo.exitValue() == 0) }
        finally { if (fifo.isAlive) fifo.destroyForcibly() }

        val splits = cuts.subList(index + 1, cuts.lastIndex).joinToString(",") { (it / 1000.0).toString() }
        val args = mutableListOf("ffmpeg", "-nostdin", "-y", "-hide_banner", "-loglevel", "error",
            "-protocol_whitelist", "file", "-threads", "1", "-copyts")
        // FFmpeg 4.4 seeks about 130ms earlier for reordered input. Compensate only
        // on the input seek. The segment boundaries remain on the original timeline.
        if (index > 0) args += listOf("-seek_timestamp", "1", "-ss", ((cuts[index] + 131) / 1000.0).toString(), "-noaccurate_seek")
        args += listOf("-i", file.absolutePath, "-map", "0:V:0", "-map", "0:a:$audio?",
            "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn", "-c:v", "copy",
            // Put SPS/PPS before buffering-period SEI for decoders starting on a random segment.
            "-bsf:v", "h264_mp4toannexb,dump_extra=freq=keyframe")
        args += if (convertChannels == 0) listOf("-c:a", "copy") else listOf(
            "-c:a", "aac", "-ac", convertChannels.toString(), "-ar", "48000", "-b:a", if (convertChannels == 6) "384k" else "192k")
        args += listOf("-avoid_negative_ts", "disabled", "-f", "segment", "-segment_format", "mpegts",
            "-segment_format_options", "avoid_negative_ts=disabled", "-segment_wrap", "2", "-segment_time_delta", "0.001")
        args += if (splits.isEmpty()) listOf("-segment_time", "86400") else listOf("-segment_times", splits)
        args += "%d.ts"
        if (!slots.tryAcquire(3, TimeUnit.SECONDS)) throw PreviewBusy()
        val child = try {
            ProcessBuilder(args).directory(work).redirectError(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: Exception) {
            slots.release()
            throw e
        }
        process = child
        child.onExit().thenRun { slots.release() }
        pipe = 0
        next = index
    }

    // Serialized by PreviewSession. Bound the reader even if ffmpeg dies before opening the FIFO.
    fun segment(index: Int): ByteArray? {
        if (index !in 0 until cuts.lastIndex) return null
        idle?.cancel(false)
        return try {
            if (index != next || process?.isAlive != true) start(index)
            val child = requireNotNull(process)
            val reader = ProcessBuilder("cat", "$pipe.ts").directory(dir).start()
            val timeout = cleanup.schedule({ reader.destroyForcibly() }, 16, TimeUnit.SECONDS)
            val max = 48 * 1024 * 1024
            val bytes = try {
                reader.inputStream.use { it.readNBytes(max + 1) }.also {
                    check(it.size in 188..max && it.size % 188 == 0 && reader.waitFor(2, TimeUnit.SECONDS) && reader.exitValue() == 0)
                }
            } finally {
                timeout.cancel(false)
                if (reader.isAlive) reader.destroyForcibly()
            }
            next++
            pipe = 1 - pipe
            if (next == cuts.lastIndex) close()
            else idle = cleanup.schedule({ child.destroyForcibly() }, 45, TimeUnit.SECONDS)
            bytes
        } catch (e: PreviewBusy) {
            close()
            throw e
        } catch (_: Exception) {
            close()
            null
        }
    }

    override fun close() {
        idle?.cancel(false)
        process?.let { if (it.isAlive) it.destroyForcibly().waitFor(2, TimeUnit.SECONDS) }
        process = null
        dir?.let { work ->
            work.listFiles()?.forEach { it.delete() }
            work.delete()
        }
        dir = null
    }
}
