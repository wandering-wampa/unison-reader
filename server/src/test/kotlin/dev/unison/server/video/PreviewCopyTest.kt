package dev.unison.server.video

import java.io.File
import java.util.concurrent.*
import kotlin.test.*

class PreviewCopyTest {
    @Test fun vodUsesIndexedTimeAndRejectsBadRequestsBeforeReading() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            PreviewCopyStream(listOf(0, 3962, 8008, 9120), 0, 0, Semaphore(1), executor) {
                error("Unexpected media access")
            }.use {
                assertTrue(it.playlist().contains("#EXT-X-TARGETDURATION:5"))
                assertTrue(it.playlist().contains("#EXTINF:4.046,\n1.ts"))
                assertTrue(it.playlist().endsWith("#EXTINF:1.112,\n2.ts\n#EXT-X-ENDLIST\n"))
                assertNull(it.segment(-1))
                assertNull(it.segment(3))
            }
        } finally { executor.shutdownNow() }
    }
}

/** Optional Linux integration check. Mount one H.264 fixture read-only at /fixture.mkv. */
object PreviewCopyCheck {
    @JvmStatic fun main(args: Array<String>) {
        val file = File("/fixture.mkv")
        val executor = Executors.newScheduledThreadPool(2)
        val slots = Semaphore(1)
        try {
            val duration = args[0].toLong()
            val cues = requireNotNull(MatroskaCues.read(file, duration)) { "Index unavailable" }
            val cuts = requireNotNull(PreviewPlanner.boundaries(cues, duration, file.length())) { "Unsafe timeline" }
            println("keyframes=" + cues.size + " segments=" + (cuts.size - 1))
            PreviewCopyStream(cuts, 0, args[1].toInt(), slots, executor) { file }.use { stream ->
                var offset = 0.0
                for (index in listOf(0, 1, 21, 22, 5, cuts.size - 2)) {
                    val bytes = requireNotNull(stream.segment(index)) { "Failed to serve segment $index" }
                    val p = ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                        "stream=start_time", "-of", "csv=p=0", "-f", "mpegts", "pipe:0").start()
                    runCatching { p.outputStream.use { it.write(bytes) } }
                    val pts = p.inputStream.bufferedReader().readLines().first().toDouble()
                    check(p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0)
                    if (index == 0) offset = pts
                    val delta = pts - offset - cuts[index] / 1000.0
                    println("segment=$index bytes=" + bytes.size + " start=$pts delta=$delta")
                    check(kotlin.math.abs(delta) < 0.25)
                }
            }
            check(slots.tryAcquire(3, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }
}
