package dev.homescreenreader

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Where a comic's pages come from. Called on a background thread; may block on the network or the disk. */
interface ComicPageSource {
    val count: Int
    /** A file holding page [n]'s bytes as the archive stored them (JPEG, PNG, WebP, GIF). Throws IOException when it cannot be had (no connection and not kept). */
    fun file(n: Int): File
}

/**
 * Fetches page files and decodes them off the main thread, nearest page first. Results are handed back on the main
 * thread, and only for tickets that were not cancelled; a bitmap nobody will take is recycled here, where nothing draws it.
 * A page is only ever decoded reduced (see [ComicRules.sampleSize]): the size comes from the header, inside the decode.
 */
internal class ComicPageLoader(private val source: ComicPageSource) {
    class Ticket internal constructor(val page: Int) {
        @Volatile var cancelled = false
            private set
        fun cancel() { cancelled = true }
    }

    class Decoded(val bitmap: Bitmap, val srcW: Int, val srcH: Int, val sample: Int)

    private class Stop : RuntimeException(null, null, false, false)

    private class Job(val urgent: Boolean, val seq: Long, val body: () -> Unit) : Runnable, Comparable<Job> {
        override fun run() = body()
        override fun compareTo(other: Job): Int = if (urgent != other.urgent) (if (urgent) -1 else 1) else seq.compareTo(other.seq)
    }

    private val main = Handler(Looper.getMainLooper())
    private val seq = AtomicLong()
    @Volatile private var closed = false
    private val pool = ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS, PriorityBlockingQueue<Runnable>(), ThreadFactory { r ->
        Thread(r, "comic-pages").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }

    private fun submit(urgent: Boolean, body: () -> Unit) {
        try { pool.execute(Job(urgent, seq.incrementAndGet(), body)) } catch (_: RejectedExecutionException) { /* closed */ }
    }

    /**
     * Decodes [page] reduced so that it has at least the pixels it occupies at the scale [scaleFor] gives for its size
     * (screen pixels per source pixel). [onDone] runs on the main thread with the picture or the reason it failed.
     */
    fun decode(page: Int, urgent: Boolean, maxDim: Int, hardware: Boolean, scaleFor: (Int, Int) -> Float, onDone: (Decoded?, Throwable?) -> Unit): Ticket {
        val ticket = Ticket(page)
        submit(urgent) {
            if (ticket.cancelled || closed) return@submit
            var result: Decoded? = null
            var error: Throwable? = null
            try {
                val file = source.file(page)
                if (ticket.cancelled || closed) return@submit
                var w = 0; var h = 0; var sample = 1
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    if (ticket.cancelled || closed) throw Stop()
                    w = info.size.width; h = info.size.height
                    sample = ComicRules.sampleSize(w, h, scaleFor(w, h), ComicRules.MAX_DECODE_PIXELS, maxDim)
                    decoder.setTargetSampleSize(sample)
                    decoder.allocator = if (hardware) ImageDecoder.ALLOCATOR_HARDWARE else ImageDecoder.ALLOCATOR_SOFTWARE
                }
                result = Decoded(bitmap, w, h, sample)
            } catch (_: Stop) {
                return@submit
            } catch (t: Throwable) {
                error = t
            }
            main.post {
                if (ticket.cancelled || closed) { result?.bitmap?.recycle(); return@post }
                onDone(result, error ?: if (result == null) IOException("no picture") else null)
            }
        }
        return ticket
    }

    /** Reads only the size of [page] (after its file is had). [onDone] gets 0 x 0 when it cannot be had. */
    fun shape(page: Int, urgent: Boolean, onDone: (Int, Int) -> Unit): Ticket {
        val ticket = Ticket(page)
        submit(urgent) {
            if (ticket.cancelled || closed) return@submit
            var w = 0; var h = 0
            try {
                val file = source.file(page)
                if (ticket.cancelled || closed) return@submit
                try {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { _, info, _ -> w = info.size.width; h = info.size.height; throw Stop() }
                } catch (_: Stop) { /* the header was all that was wanted */ }
            } catch (_: Throwable) { /* w x h stays 0 x 0 unless the header was read before the failure */ }
            main.post { if (!ticket.cancelled && !closed) onDone(w, h) }
        }
        return ticket
    }

    /** Stops the work: nothing queued runs, nothing running is delivered. */
    fun close() {
        closed = true
        pool.shutdownNow()
    }
}
