package dev.homescreenreader

/** Stable within a row, even when a new episode replaces the one just played. */
internal data class TheaterPosition(val id: String, val series: String?, val index: Int) {
    fun resolve(items: List<VideoClient.Summary>): Int {
        val exact = items.indexOfFirst { it.id == id }
        if (exact >= 0) return exact
        if (series != null) {
            val replacement = items.indexOfFirst { it.showId == series }
            if (replacement >= 0) return replacement
        }
        return index.coerceAtMost(items.lastIndex)
    }
}

internal fun watchingQueue(resume: List<VideoClient.Summary>, next: List<VideoClient.Summary>) =
    (resume + next).distinctBy { it.showId ?: it.id }

/** Count only time spent playing final credits or waiting at natural end. */
internal class EpisodeCountdown {
    private var remaining: Long? = null
    private var previous: Long? = null

    fun reset() {
        remaining = null
        previous = null
    }

    fun tick(now: Long, seconds: Int, running: Boolean): Int {
        val elapsed = if (running) (now - (previous ?: now)).coerceAtLeast(0) else 0L
        previous = if (running) now else null
        val left = ((remaining ?: seconds.coerceIn(3, 30) * 1000L) - elapsed).coerceAtLeast(0)
        remaining = left
        return ((left + 999) / 1000).toInt()
    }
}
