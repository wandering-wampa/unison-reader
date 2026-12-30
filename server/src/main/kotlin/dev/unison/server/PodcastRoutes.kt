package dev.unison.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import java.io.File
import kotlinx.serialization.Serializable

@Serializable
data class PodcastNextBrief(
    val id: String,
    val title: String,
    val season: String,
    val position: Long,
    val duration: Long,
    val finished: Boolean,
)

@Serializable
data class PodcastShowRow(
    val id: String,
    val title: String,
    val author: String,
    val description: String,
    val genres: List<String>,
    val episodeCount: Int,
    val playedCount: Int,
    val inProgressCount: Int,
    val seasonCount: Int,
    val hasCover: Boolean,
    val sortOrder: String,
    val totalDuration: Long,
    val lastPlayedAt: Long,
    val nextEpisode: PodcastNextBrief? = null,
)

@Serializable
data class PodcastListAnswer(
    val enabled: Boolean,
    val shows: List<PodcastShowRow>,
)

@Serializable
data class PodcastEpisodeRow(
    val id: String,
    val showId: String,
    val season: String,
    val seasonNum: Int,
    val episodeNumber: Double? = null,
    val title: String,
    val description: String,
    val published: String,
    val duration: Long,
    val size: Long,
    val sortIndex: Int,
    val position: Long,
    val finished: Boolean,
    val updated: Long,
)

@Serializable
data class PodcastShowDetail(
    val show: PodcastShowRow,
    val seasons: List<String>,
    val episodes: List<PodcastEpisodeRow>,
)

@Serializable
data class PodcastEpisodeDetail(
    val episode: PodcastEpisodeRow,
    val showTitle: String,
    val showAuthor: String,
    val hasCover: Boolean,
    val previous: String?,
    val next: String?,
    val place: PodcastPlace,
)

@Serializable
data class PodcastContinueAnswer(val item: PodcastContinueItem?)

@Serializable
data class PodcastPositionIn(
    val position: Long,
    val finished: Boolean? = null,
    val device: String = "",
    val name: String = "",
)

@Serializable
data class PodcastSortIn(val sortOrder: String)

private val EMPTY_PLACE = PodcastPlace(0L, false, 0L)
private const val MAX_DEVICE_NAME = 60

/** Podcast routes under `/api`. When `UNISON_PODCASTS` is unset, only `GET /api/podcasts` answers `{enabled: false}`. */
fun Route.podcastRoutes(lib: PodcastLibrary?, users: Users, clock: () -> Long = System::currentTimeMillis) {
    get("/podcasts") {
        if (lib == null) return@get call.respond(PodcastListAnswer(false, emptyList()))
        val places = lib.podcasts.places(call.user.id)
        val byShow = lib.podcasts.episodesByShow()
        call.respond(PodcastListAnswer(true, lib.podcasts.visibleShows().map { showRow(it, byShow[it.id].orEmpty(), places) }))
    }
    if (lib == null) return
    val podcasts = lib.podcasts

    fun epOf(call: ApplicationCall): PodcastEpisode? =
        call.parameters["id"]?.let { podcasts.episode(it) }?.takeIf { it.missingSince == null }

    fun showOf(call: ApplicationCall): PodcastShow? =
        call.parameters["id"]?.let { podcasts.show(it) }?.takeIf { it.missingSince == null }

    fun deviceNameOf(call: ApplicationCall) = users.deviceName(call.attributes[TokenKey]).orEmpty()

    get("/podcasts/continue") {
        call.respond(PodcastContinueAnswer(podcasts.continueFor(call.user.id)))
    }

    get("/podcasts/shows/{id}") {
        val show = showOf(call) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown show"))
        val eps = podcasts.episodes(show.id)
        if (eps.isEmpty()) return@get call.respond(HttpStatusCode.NotFound, Message("Unknown show"))
        val places = podcasts.places(call.user.id)
        val seasons = eps.map { it.season }.filter { it.isNotBlank() }.distinct()
        call.respond(PodcastShowDetail(showRow(show, eps, places), seasons, eps.map { epRow(it, places[it.id]) }))
    }

    get("/podcasts/shows/{id}/cover") {
        val show = showOf(call) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown show"))
        val file = show.coverPath?.let(::File)?.takeIf { it.isFile }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("No cover"))
        val type = when (file.extension.lowercase()) {
            "png" -> ContentType.Image.PNG
            "webp" -> ContentType("image", "webp")
            else -> ContentType.Image.JPEG
        }
        serve(call, file, type)
    }

    put("/podcasts/shows/{id}/sort") {
        requireAdmin(call)
        val show = showOf(call) ?: return@put call.respond(HttpStatusCode.NotFound, Message("Unknown show"))
        val order = call.receive<PodcastSortIn>().sortOrder
        require(order == "asc" || order == "desc") { "sortOrder must be asc or desc" }
        podcasts.setSortOrder(show.id, order, clock())
        val updated = podcasts.show(show.id)!!
        val eps = podcasts.episodes(show.id)
        val places = podcasts.places(call.user.id)
        call.respond(showRow(updated, eps, places))
    }

    get("/podcasts/episodes/{id}") {
        val ep = epOf(call) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown episode"))
        val show = podcasts.show(ep.showId) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown show"))
        val all = podcasts.episodes(show.id)
        val idx = all.indexOfFirst { it.id == ep.id }
        val place = podcasts.place(call.user.id, ep.id) ?: EMPTY_PLACE
        call.respond(
            PodcastEpisodeDetail(
                episode = epRow(ep, place.takeIf { it.updated > 0 || it.position > 0 || it.finished }),
                showTitle = show.title,
                showAuthor = show.author,
                hasCover = !show.coverPath.isNullOrBlank(),
                previous = all.getOrNull(idx - 1)?.id,
                next = all.getOrNull(idx + 1)?.id,
                place = place,
            ),
        )
    }

    get("/podcasts/episodes/{id}/audio") {
        val ep = epOf(call) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown episode"))
        val file = File(ep.path).takeIf { it.isFile } ?: return@get call.respond(HttpStatusCode.NotFound, Message("Episode file missing"))
        serve(call, file, audioType(file))
    }

    get("/podcasts/episodes/{id}/position") {
        val ep = epOf(call) ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown episode"))
        call.respond(podcasts.place(call.user.id, ep.id) ?: EMPTY_PLACE)
    }

    suspend fun savePosition(c: ApplicationCall) {
        val ep = epOf(c) ?: run { c.respond(HttpStatusCode.NotFound, Message("Unknown episode")); return }
        val body = c.receive<PodcastPositionIn>()
        require(body.position >= 0L) { "Position must not be negative" }
        val base = c.request.queryParameters["base"]?.toLongOrNull()
        val dev = body.device.take(MAX_DEVICE_NAME).ifBlank { device(c) }
        val name = body.name.take(MAX_DEVICE_NAME).ifBlank { deviceNameOf(c) }
        val (saved, place) = podcasts.savePlace(c.user.id, ep, dev, name, body.position, body.finished, base, clock())
        c.respond(if (saved) HttpStatusCode.OK else HttpStatusCode.Conflict, place)
    }
    put("/podcasts/episodes/{id}/position") { savePosition(call) }
    post("/podcasts/episodes/{id}/position") { savePosition(call) }

    put("/podcasts/episodes/{id}/played") {
        val ep = epOf(call) ?: return@put call.respond(HttpStatusCode.NotFound, Message("Unknown episode"))
        call.respond(podcasts.markPlayed(call.user.id, ep, device(call), deviceNameOf(call), clock()))
    }

    delete("/podcasts/episodes/{id}/played") {
        val ep = epOf(call) ?: return@delete call.respond(HttpStatusCode.NotFound, Message("Unknown episode"))
        call.respond(podcasts.markUnplayed(call.user.id, ep))
    }
}

private fun epRow(ep: PodcastEpisode, place: PodcastPlace?) = PodcastEpisodeRow(
    id = ep.id,
    showId = ep.showId,
    season = ep.season,
    seasonNum = ep.seasonNum,
    episodeNumber = ep.epNum,
    title = ep.title,
    description = ep.description,
    published = ep.published,
    duration = ep.duration,
    size = ep.size,
    sortIndex = ep.sortIndex,
    position = place?.position ?: 0L,
    finished = place?.finished ?: false,
    updated = place?.updated ?: 0L,
)

private fun showRow(show: PodcastShow, eps: List<PodcastEpisode>, places: Map<String, PodcastPlace>): PodcastShowRow {
    var played = 0
    var inProgress = 0
    var lastPlayedAt = 0L
    var lastEp: PodcastEpisode? = null
    for (e in eps) {
        val p = places[e.id]
        if (p != null) {
            if (p.finished) played++
            else if (p.position > 0L) inProgress++
            if (p.updated > lastPlayedAt && (p.finished || p.position > 0L)) {
                lastPlayedAt = p.updated
                lastEp = e
            }
        }
    }
    // Next episode to play/resume: most recent in-progress episode, else the next unplayed after the latest finished, else first unplayed, else first episode.
    val nextEp = run {
        val active = lastEp?.takeIf { places[it.id]?.finished != true && (places[it.id]?.position ?: 0L) > 0L }
        if (active != null) active
        else if (lastEp != null) eps.firstOrNull { it.sortIndex > lastEp.sortIndex && places[it.id]?.finished != true } ?: eps.firstOrNull { places[it.id]?.finished != true } ?: eps.firstOrNull()
        else eps.firstOrNull { places[it.id]?.finished != true } ?: eps.firstOrNull()
    }
    val nextBrief = nextEp?.let { e ->
        val p = places[e.id]
        PodcastNextBrief(e.id, e.title, e.season, p?.position ?: 0L, e.duration, p?.finished ?: false)
    }
    val seasons = eps.map { it.season }.filter { it.isNotBlank() }.distinct().size
    return PodcastShowRow(
        id = show.id,
        title = show.title,
        author = show.author,
        description = show.description,
        genres = show.genres,
        episodeCount = eps.size,
        playedCount = played,
        inProgressCount = inProgress,
        seasonCount = seasons,
        hasCover = !show.coverPath.isNullOrBlank(),
        sortOrder = show.sortOrder,
        totalDuration = eps.sumOf { it.duration },
        lastPlayedAt = lastPlayedAt,
        nextEpisode = nextBrief,
    )
}
