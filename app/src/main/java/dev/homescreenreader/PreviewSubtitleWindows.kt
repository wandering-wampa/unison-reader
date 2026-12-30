package dev.homescreenreader

import android.os.Handler
import android.os.Looper
import android.text.Html
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.net.HttpURLConnection

/** Only the selected embedded preview text track is fetched. All cue times are absolute. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PreviewSubtitleWindows(
    private val client: VideoClient,
    private val path: String,
    private val view: SubtitleView,
    private val durationMs: Long,
    private val position: () -> Long,
) {
    private data class TimedCue(val start: Long, val end: Long, val cue: Cue)
    private val handler = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "preview-subtitles").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var fetchTask: Future<*>? = null
    private val windows = mutableMapOf<Long, List<TimedCue>>()
    @Volatile private var stopped = false
    @Volatile private var requestId = 0L
    @Volatile private var connection: HttpURLConnection? = null
    private var fetching: Long? = null
    private var retryAt = 0L
    private var lastCues = emptyList<Cue>()
    private val tick = object : Runnable {
        override fun run() {
            if (stopped) return
            val pos = position().coerceAtLeast(0L)
            val minute = pos / 60_000L
            windows.keys.retainAll(setOf(minute, minute + 1))
            if (fetching != null && fetching != minute && fetching != minute + 1) {
                requestId++
                fetchTask?.cancel(true)
                connection?.disconnect()
                fetching = null
                retryAt = 0L
            }
            val hasDuration = durationMs > 0L
            val wanted = when {
                hasDuration && pos >= durationMs -> null
                minute !in windows -> minute
                pos % 60_000L >= 40_000L && (!hasDuration || (minute + 1) * 60_000L < durationMs) && minute + 1 !in windows -> minute + 1
                else -> null
            }
            if (wanted != null && fetching == null && android.os.SystemClock.elapsedRealtime() >= retryAt) fetch(wanted)
            val cues = windows.values.flatten().filter { pos >= it.start && pos < it.end }
                .distinctBy { Triple(it.start, it.end, it.cue.text.toString()) }.map { it.cue }
            if (cues != lastCues) { view.setCues(cues); lastCues = cues }
            handler.postDelayed(this, 100L)
        }
    }

    fun start() { handler.post(tick) }

    fun stop() {
        stopped = true
        requestId++
        fetchTask?.cancel(true)
        connection?.disconnect()
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        windows.clear()
        view.setCues(emptyList())
    }

    private fun fetch(minute: Long) {
        fetching = minute
        val id = ++requestId
        fetchTask = worker.submit {
            val result = runCatching {
                parse(client.subtitleWindow(path, minute * 60L) { active ->
                    if (stopped || requestId != id) active?.disconnect() else connection = active
                })
            }
            handler.post {
                if (!stopped && id == requestId) {
                    fetching = null
                    val nowMinute = position().coerceAtLeast(0L) / 60_000L
                    if (minute == nowMinute || minute == nowMinute + 1) {
                        result.onSuccess { windows[minute] = it }
                            .onFailure { retryAt = android.os.SystemClock.elapsedRealtime() + 3_000L }
                    }
                }
            }
        }
    }

    private fun parse(vtt: String): List<TimedCue> {
        val timing = Regex("^(\\d{2,}:\\d{2}(?::\\d{2})?\\.\\d{3})\\s+-->\\s+(\\d{2,}:\\d{2}(?::\\d{2})?\\.\\d{3})(?:\\s.*)?$")
        return vtt.replace("\r", "").split(Regex("\n[ \t]*\n")).mapNotNull { block ->
            val lines = block.lines()
            val index = lines.indexOfFirst { timing.matches(it.trim()) }
            if (index < 0) return@mapNotNull null
            val match = timing.matchEntire(lines[index].trim()) ?: return@mapNotNull null
            val start = timestamp(match.groupValues[1])
            val end = timestamp(match.groupValues[2])
            if (end <= start) return@mapNotNull null
            val text = lines.drop(index + 1).joinToString("<br>")
                .replace(Regex("</?(?:c(?:\\.[^ >]+)?|v|lang)(?: [^>]*)?>"), "")
            TimedCue(start, end, Cue.Builder().setText(Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY)).build())
        }
    }

    private fun timestamp(value: String): Long {
        val parts = value.split(':')
        val seconds = parts.last().split('.')
        val minutes = parts.dropLast(1).fold(0L) { total, part -> total * 60L + part.toLong() }
        return (minutes * 60L + seconds[0].toLong()) * 1000L + seconds[1].toLong()
    }
}
