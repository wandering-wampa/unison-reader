package dev.unison.server.video

/** Compare short, in-memory Chromaprint sequences from two distinct files in one season.
 * Slide a two-second Hamming window across each possible alignment. Only a sustained,
 * varied, nearly identical passage may produce an optional skip button.
 */
internal object PreviewMatch {
    private const val STEP_MS = 1365.0 * 1000 / 11025
    private const val WINDOW = 16
    private const val MIN_SPAN = 82
    private const val MAX_FRAMES = 1700

    fun find(a: IntArray, b: IntArray, offset: Long, duration: Long, ending: Boolean): VideoMarker? {
        if (a.size !in MIN_SPAN..MAX_FRAMES || b.size !in MIN_SPAN..MAX_FRAMES) return null
        val changes = IntArray(a.size + 1)
        for (i in a.indices) changes[i + 1] = changes[i] +
            if (i >= 8 && (a[i] xor a[i - 8]).countOneBits() >= 5) 1 else 0
        var bestStart = 0
        var bestLength = 0
        for (shift in (MIN_SPAN - a.size)..(b.size - MIN_SPAN)) {
            val start = maxOf(0, -shift)
            val stop = minOf(a.size, b.size - shift)
            var sum = 0
            var first = -1
            var last = -10
            var strong = 0
            for (i in start until stop) {
                sum += (a[i] xor b[i + shift]).countOneBits()
                if (i - start >= WINDOW) sum -= (a[i - WINDOW] xor b[i + shift - WINDOW]).countOneBits()
                if (i - start + 1 < WINDOW || sum > 6 * WINDOW) continue
                if (i - last > 5) {
                    first = i - WINDOW + 1
                    strong = 0
                }
                if (sum <= 4 * WINDOW) strong++
                last = i
                val length = i - first + 1
                if (length < MIN_SPAN || length <= bestLength || strong < length / 2) continue
                // Reject silence, static tones, and a logo repeated over long blank frames.
                if (changes[i + 1] - changes[first + 8] < length / 4) continue
                bestStart = first
                bestLength = length
            }
        }
        if (bestLength == 0) return null
        // Favor leaving a little of the theme over skipping story. The first fingerprint
        // describes several seconds of audio, so the last matching point is conservative.
        val from = offset + ((if (bestStart == 0) 0 else bestStart + 6) * STEP_MS).toLong()
        val until = offset + ((bestStart + bestLength) * STEP_MS).toLong() + 1000L
        if (until > duration) return null
        if (until - from !in 9_000L..145_000L) return null
        return if (ending) {
            if (from < duration * 7 / 10 || duration - until > 20_000L) return null
            val final = duration - until <= 2400
            VideoMarker("credits", from, if (final) duration else until, final)
        } else {
            if (from > minOf(duration / 4, 155_000L) || until > duration / 2) return null
            VideoMarker("intro", from, until)
        }
    }
}
