package dev.unison.server.video

import java.util.Locale
import org.json.JSONArray

/** Converts untrusted ffprobe chapter metadata into a small, ordered playback timeline. */
internal object PreviewChapters {
    private const val MAX_CHAPTERS = 200
    private const val MIN_DURATION_MS = 1_000L
    private val controls = Regex("[\\p{Cc}\\p{Cf}]")

    fun parse(raw: JSONArray?, durationMs: Long): List<VideoChapter> {
        if (durationMs <= 0L) return emptyList()
        val duration = durationMs.coerceAtMost(MAX_DURATION_MS)
        val candidates = mutableListOf<VideoChapter>()
        if (raw != null) for (i in 0 until minOf(raw.length(), MAX_CHAPTERS * 2)) {
            val entry = raw.optJSONObject(i) ?: continue
            val start = seconds(entry.opt("start_time")) ?: continue
            val end = seconds(entry.opt("end_time"))
            val startMs = start.coerceIn(0L, duration)
            if (startMs >= duration) continue
            val title = cleanTitle(entry.optJSONObject("tags")?.optString("title").orEmpty())
            candidates += VideoChapter(title, startMs, end?.coerceIn(startMs, duration) ?: 0L)
        }

        val sorted = candidates.sortedBy { it.startMs }
        val merged = mutableListOf<VideoChapter>()
        for (chapter in sorted) {
            val previous = merged.lastOrNull()
            if (previous != null && chapter.startMs - previous.startMs < 1_000L) {
                if (previous.title.isBlank() && chapter.title.isNotBlank()) merged[merged.lastIndex] = chapter.copy(startMs = previous.startMs)
            } else merged += chapter
        }
        if (merged.isEmpty() || merged.size == 1 && merged.first().title.isBlank()) return fallback(duration)

        val result = mutableListOf<VideoChapter>()
        if (merged.first().startMs > 0L) result += VideoChapter("Beginning", 0L, merged.first().startMs)
        for (i in merged.indices) {
            val item = merged[i]
            val nextStart = merged.getOrNull(i + 1)?.startMs ?: duration
            val explicitEnd = item.endMs.takeIf { it > item.startMs } ?: nextStart
            val end = minOf(explicitEnd, nextStart, duration)
            if (end - item.startMs < MIN_DURATION_MS) continue
            result += item.copy(title = item.title.ifBlank { "Chapter at ${formatTime(item.startMs)}" }, endMs = end)
        }
        return result.take(MAX_CHAPTERS).ifEmpty { fallback(duration) }
    }

    fun markers(chapters: List<VideoChapter>, durationMs: Long): List<VideoMarker> {
        if (durationMs <= 0L) return emptyList()
        val duration = durationMs.coerceAtMost(MAX_DURATION_MS)
        return chapters.mapNotNull { chapter ->
            val name = chapter.title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), " ").trim()
            val opening = name in setOf("opening", "intro", "opening theme", "op", "opening credits", "title sequence", "opening titles", "main titles")
            val recap = name in setOf("recap", "previously", "previously on", "last time", "last time on", "previous episode recap") ||
                name.startsWith("previously on ") || name.startsWith("last time on ")
            val ending = name in setOf("end credits", "ending credits", "closing credits", "credits", "ending", "ending theme", "ed", "outro")
            val start = chapter.startMs
            val end = chapter.endMs
            if (start < 0L || end <= start || start >= duration || end > duration) return@mapNotNull null
            val length = end - start
            when {
                recap && start <= minOf(90_000L, duration / 8) && length in 3_000L..minOf(180_000L, duration / 5) ->
                    VideoMarker("recap", start, end)
                opening && start <= minOf(5 * 60_000L, duration / 4) && length in 4_000L..minOf(180_000L, duration / 5) -> VideoMarker("intro", start, end)
                ending && start >= duration * 7 / 10 && length in 4_000L..(duration / 3) -> VideoMarker("credits", start, end, final = duration - end < 1_000)
                else -> null
            }
        }.distinctBy { it.type to it.startMs }.sortedBy { it.startMs }
    }

    private fun fallback(duration: Long): List<VideoChapter> {
        val step = when {
            duration < 12 * 60_000L -> 2 * 60_000L
            duration < 60 * 60_000L -> 5 * 60_000L
            else -> 10 * 60_000L
        }
        val starts = mutableListOf(0L)
        var at = step
        while (at < duration && starts.size < MAX_CHAPTERS) {
            // Do not make a last seek point for a very short remaining tail.
            if (duration - at >= minOf(2 * 60_000L, step / 2)) starts += at
            at += step
        }
        return starts.mapIndexed { index, start ->
            VideoChapter("${if (start == 0L) "Beginning" else "At ${formatTime(start)}"}", start, starts.getOrNull(index + 1) ?: duration)
        }
    }

    private fun seconds(value: Any?): Long? {
        val number = when (value) {
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        } ?: return null
        if (!number.isFinite() || number < 0.0 || number > MAX_DURATION_MS / 1000.0) return null
        return (number * 1000.0).toLong()
    }

    private fun cleanTitle(raw: String): String = raw.replace(controls, " ").replace(Regex("\\s+"), " ").trim().take(100)

    private fun formatTime(ms: Long): String {
        val totalMinutes = ms / 60_000L
        return if (totalMinutes >= 60) "%d:%02d:%02d".format(Locale.ROOT, totalMinutes / 60L, totalMinutes % 60L, ms / 1000 % 60)
        else "%d:%02d".format(Locale.ROOT, totalMinutes, ms / 1000 % 60)
    }

    private const val MAX_DURATION_MS = 7L * 24 * 60 * 60 * 1000
}
