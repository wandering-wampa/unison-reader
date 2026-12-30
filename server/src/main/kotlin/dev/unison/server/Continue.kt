package dev.unison.server

import dev.homescreenreader.ContinueRules
import dev.homescreenreader.Figures
import kotlinx.serialization.Serializable

/** The book behind a Home card: what it is, what it offers and where this person is in it. `readAt` and `listenAt` are 0 when it was never read or listened to. */
@Serializable
data class ContinueBook(
    val work: String, val title: String, val author: String,
    val series: String, val sequence: String,
    val hasEbook: Boolean, val hasAudio: Boolean, val audioCover: Boolean,
    val sync: String,
    val passage: Int, val passages: Int, val audio: Long, val duration: Long,
    val percent: Int,
    val readAt: Long, val listenAt: Long,
)

/** One Home card. `kind` is `reading`, `listening`, `both`, `comic` or `podcast`. */
@Serializable
data class ContinueItem(val kind: String, val updated: Long, val cover: String, val book: ContinueBook? = null, val comic: ComicContinueItem? = null, val podcast: PodcastContinueItem? = null)

@Serializable
data class ContinueTime(val work: String, val readAt: Long, val listenAt: Long)

/** `times` holds every begun, unfinished book of this person with the times the pick used (0 where a kind does not count), so a phone can pick among the books it holds. `podcast` holds the active or next podcast episode so clients can compare it against local audiobook play times. */
@Serializable
data class ContinueAnswer(val items: List<ContinueItem>, val times: List<ContinueTime> = emptyList(), val podcast: PodcastContinueItem? = null)

/**
 * What Home offers one person to carry on with: the ebook most recently read, the audiobook or podcast most recently
 * listened to (sharing the Listening slot), and the comic issue to go on with, newest first.
 */
object Continue {
    private class Candidate(val work: Work, val place: Position, val readAt: Long, val listenAt: Long)

    fun forUser(user: Long, catalog: Catalog, users: Users, stats: Stats, comics: Comics?, podcasts: Podcasts? = null): ContinueAnswer {
        val sessions = stats.latestSessions(user)
        val open = users.shelf(user).filter { it.state != "finished" }
        val works = catalog.worksByIds(open.map { it.work }).associateBy { it.id }
        val candidates = open.mapNotNull { e ->
            val work = works[e.work] ?: return@mapNotNull null
            val place = catalog.latestPosition(user, e.work)?.takeIf { it.passage > 0 || it.audio > 0 } ?: return@mapNotNull null
            val (sessionRead, sessionListen) = sessions[work.id] ?: (0L to 0L)
            var read = 0L; var listen = 0L
            when {
                work.hasEbook && !work.hasAudio -> read = maxOf(sessionRead, place.updated)
                work.hasAudio && !work.hasEbook -> listen = maxOf(sessionListen, place.updated)
                work.hasEbook && work.hasAudio -> when {
                    sessionRead == 0L && sessionListen == 0L -> { read = place.updated; listen = place.updated }
                    sessionRead >= sessionListen -> { read = maxOf(sessionRead, place.updated); listen = sessionListen }
                    else -> { listen = maxOf(sessionListen, place.updated); read = sessionRead }
                }
            }
            if (!(place.passage > 0 && work.hasEbook)) read = 0
            if (!(place.audio > 0 && work.hasAudio)) listen = 0
            Candidate(work, place, read, listen)
        }
        val byId = candidates.associateBy { it.work.id }
        val items = ContinueRules.pick(candidates.map { ContinueRules.Candidate(it.work.id, it.work.hasEbook, it.work.hasAudio, it.place.passage > 0, it.place.audio > 0, it.readAt, it.listenAt) })
            .map { p -> val c = byId.getValue(p.id); ContinueItem(p.kind, p.updated, cover(c.work, p.kind), book(c, p.kind)) }.toMutableList()
        val podcast = podcasts?.continueFor(user)
        if (podcast != null) {
            val podItem = ContinueItem("podcast", podcast.updated, "/api/podcasts/shows/${podcast.showId}/cover", podcast = podcast)
            val listenIdx = items.indexOfFirst { it.kind == "listening" }
            val bothIdx = items.indexOfFirst { it.kind == "both" }
            when {
                listenIdx >= 0 -> if (podcast.updated > items[listenIdx].updated) items[listenIdx] = podItem
                bothIdx >= 0 -> {
                    val b = items[bothIdx].book!!
                    if (podcast.updated > b.listenAt) {
                        if (b.readAt > 0 && b.hasEbook && b.passage > 0) {
                            val c = byId.getValue(b.work)
                            items[bothIdx] = ContinueItem("reading", b.readAt, cover(c.work, "reading"), book(c, "reading"))
                            items.add(podItem)
                        } else {
                            items[bothIdx] = podItem
                        }
                    }
                }
                else -> items.add(podItem)
            }
        }
        comics?.continueFor(user)?.let { items.add(ContinueItem("comic", it.updated, "/api/comics/issues/${it.issue}/cover", comic = it)) }
        val times = ContinueRules.times(candidates.map { ContinueRules.Candidate(it.work.id, it.work.hasEbook, it.work.hasAudio, it.place.passage > 0, it.place.audio > 0, it.readAt, it.listenAt) }).map { ContinueTime(it.id, it.readAt, it.listenAt) }
        return ContinueAnswer(items.sortedByDescending { it.updated }, times, podcast)
    }

    private fun cover(w: Work, kind: String) = if (kind == "listening" && w.audioCover) "/api/works/${w.id}/cover?kind=audio" else "/api/works/${w.id}/cover"

    private fun book(c: Candidate, kind: String): ContinueBook {
        val w = c.work; val p = c.place
        val byPassage = Figures.percent(p.passage, w.passages)
        val byAudio = Figures.percent(p.audio, w.duration)
        val percent = when (kind) {
            "reading" -> byPassage
            "listening" -> byAudio
            else -> if (w.passages > 0 && p.passage > 0) byPassage else byAudio
        }.coerceIn(0, 100)
        val series = w.series.firstOrNull()
        val sequence = series?.sequence?.let { if (it == Math.floor(it)) it.toLong().toString() else it.toString() } ?: ""
        return ContinueBook(w.id, w.title, w.author, series?.name.orEmpty(), sequence, w.hasEbook, w.hasAudio, w.audioCover, w.status, p.passage, w.passages, p.audio, w.duration, percent, c.readAt, c.listenAt)
    }
}
