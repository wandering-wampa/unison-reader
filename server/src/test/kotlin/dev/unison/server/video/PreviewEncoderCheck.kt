package dev.unison.server.video

import java.io.File
import java.util.concurrent.*

/** Linux-only integration probe. Supply a read-only /sample.mkv in a disposable container. */
object PreviewEncoderCheck {
    @JvmStatic fun main(args: Array<String>) {
        val executor = Executors.newScheduledThreadPool(3)
        val slots = Semaphore(2)
        val source = PreviewSource("mkv", args[0], args[1], "", args[2].toInt(), args[3].toInt(), 0, 1, args[4])
        try {
            PreviewSession(1, 500000, 720, 0, slots, executor, video = source, engine = PreviewEncoder.Engine.CUDA) {
                File("/sample.mkv")
            }.use { session ->
                for (index in listOf(15, 16, 30)) {
                    val start = System.nanoTime()
                    val bytes = requireNotNull(session.asset("$index.ts")).use { it.body.readBytes() }
                    val p = ProcessBuilder("ffprobe", "-v", "error", "-f", "mpegts", "-select_streams", "v:0",
                        "-show_entries", "stream=codec_name,width,height,start_time,color_transfer,pix_fmt",
                        "-of", "csv=p=0", "pipe:0").start()
                    runCatching { p.outputStream.use { it.write(bytes) } }
                    val meta = p.inputStream.bufferedReader().readLines().first()
                    check(p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0)
                    println("index=$index " + (System.nanoTime()-start)/1000000 + "ms $meta")
                    check("h264" in meta && "yuv420p" in meta)
                    if (PreviewEncoder.toneMap(source)) check("bt709" in meta)
                }
            }
            check(slots.tryAcquire(2, 3, TimeUnit.SECONDS))
        } finally { executor.shutdownNow() }
    }
}
