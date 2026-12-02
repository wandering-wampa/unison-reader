package dev.homescreenreader

/**
 * Which books Home offers to carry on with, shared by the server (which answers `GET /api/me/continue`) and the phone (which
 * applies it to its own places and the answer it kept): the book read most recently and the book listened to most recently.
 * The same work in both is one `both` item; a single item becomes `both` when the work has both formats and a place in both.
 */
object ContinueRules {
    /** One begun, unfinished book. `readAt` and `listenAt` are 0 when it was never read or listened to; they count only when the book has that format and a place in it. */
    class Candidate(val id: String, val hasEbook: Boolean, val hasAudio: Boolean, val hasPassage: Boolean, val hasAudioPlace: Boolean, val readAt: Long, val listenAt: Long)

    /** `kind` is `reading`, `listening` or `both`; `updated` is the time that orders it among the cards. */
    class Item(val id: String, val kind: String, val updated: Long)

    /** A candidate's times as the pick counts them. */
    class Times(val id: String, val readAt: Long, val listenAt: Long)

    fun times(candidates: List<Candidate>): List<Times> =
        candidates.map { Times(it.id, if (it.hasPassage && it.hasEbook) it.readAt else 0L, if (it.hasAudioPlace && it.hasAudio) it.listenAt else 0L) }

    fun pick(candidates: List<Candidate>): List<Item> {
        class C(val c: Candidate, val read: Long, val listen: Long)
        val all = candidates.map { C(it, if (it.hasPassage && it.hasEbook) it.readAt else 0L, if (it.hasAudioPlace && it.hasAudio) it.listenAt else 0L) }
        val reading = all.filter { it.read > 0 }.maxByOrNull { it.read }
        val listening = all.filter { it.listen > 0 }.maxByOrNull { it.listen }
        return when {
            reading != null && listening != null && reading.c.id == listening.c.id -> listOf(Item(reading.c.id, "both", maxOf(reading.read, listening.listen)))
            reading != null && listening != null -> listOf(Item(reading.c.id, "reading", reading.read), Item(listening.c.id, "listening", listening.listen))
            else -> listOfNotNull((reading ?: listening)?.let { c ->
                // A paired book keeps both buttons when no other book holds the other card.
                val hasBoth = c.c.hasEbook && c.c.hasPassage && c.c.hasAudio && c.c.hasAudioPlace
                Item(c.c.id, if (hasBoth) "both" else if (reading != null) "reading" else "listening", maxOf(c.read, c.listen))
            })
        }
    }
}
