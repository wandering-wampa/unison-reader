package dev.unison.server

import dev.unison.server.video.PreviewActor
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.request.receive
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable

@Serializable internal data class DiscoveryEpisode(
    val season: Int, val episode: Int, val title: String = "", val summary: String = "",
    val still: String = "", val airDay: String = "",
)
@Serializable internal data class DiscoverySeason(
    val number: Int, val episodeCount: Int, val year: Int,
    val owned: Boolean = false, val requested: Boolean = false,
)
@Serializable internal data class DiscoveryDetails(
    val card: DiscoveryCard, val cast: List<PreviewActor> = emptyList(),
    val directors: List<String> = emptyList(), val trailer: String? = null,
    val seasons: List<DiscoverySeason> = emptyList(), val release: String = "",
    val runtime: Int = 0, val similar: List<DiscoveryCard> = emptyList(),
)
@Serializable internal data class DiscoveryNotice(val id: String, val text: String, val card: DiscoveryCard, val read: Boolean = false)
@Serializable internal data class DiscoveryActivity(
    val admin: Boolean, val saved: List<DiscoveryCard>, val fresh: List<DiscoveryCard>,
    val following: List<DiscoveryCard>, val notifications: List<DiscoveryNotice>,
    val revision: Long = 0,
    val lab: Boolean = false,
    val permissions: RequestPermissions,
    val seerrPilot: Boolean = false,
)
@Serializable internal data class ApprovalRow(
    val id: String, val card: DiscoveryCard, val requesters: List<String>, val created: Long,
)
@Serializable internal data class RequestPermissions(
    val movies: Boolean, val shows: Boolean, val seasons: Boolean, val fourK: Boolean,
    val approve: Boolean, val weekly: Int, val used: Int,
)
@Serializable internal data class RequestDecision(val actor: Long, val id: String, val approve: Boolean, val at: Long)
@Serializable internal data class QueueResponse(val items: List<ApprovalRow>, val decisions: List<RequestDecision>)
@Serializable internal data class TitleInterest(
    val kind: String, val tmdb: String, val saved: Boolean? = null, val following: Boolean? = null,
)
@Serializable private data class AskTitle(val kind: String, val tmdb: String, val seasons: List<Int> = emptyList(), val fourK: Boolean = false)
@Serializable private data class Decision(val approve: Boolean, val sendToSeerr: Boolean = false)

internal fun Route.previewDeskRoutes(desk: PreviewDesk) {
    suspend fun ApplicationCall.personal(block: suspend () -> Unit) {
        response.header(HttpHeaders.CacheControl, "private, no-store")
        acquisitionResponse(block)
    }
    for (endpoint in listOf("browse", "universal")) get("/$endpoint") {
        val p = call.request.queryParameters
        val universal = endpoint == "universal"
        val query = p["q"].orEmpty().trim()
        call.personal {
            if (universal) require(query.isNotBlank())
            call.respond(Results(desk.browse(call.user.id, p["kind"] ?: if (universal) "all" else "movie",
                if (universal) "trending" else p["row"] ?: "trending", query, call.policy)))
        }
    }
    get("/details/{kind}/{tmdb}") {
        call.personal { call.respond(desk.details(call.user.id, call.parameters["kind"].orEmpty(), call.parameters["tmdb"].orEmpty(), call.policy)) }
    }
    get("/requests") {
        call.personal { call.respond(Results(desk.requests(call.user.id, call.policy))) }
    }
    post("/requests") {
        val item = call.receive<AskTitle>()
        call.personal { call.respond(desk.request(call.user.id, call.user.name, item.kind, item.tmdb, item.seasons, call.policy, item.fourK)) }
    }
    put("/interest") {
        val item = call.receive<TitleInterest>()
        call.personal { call.respond(desk.interest(call.user.id, item, call.policy)) }
    }
    get("/activity") {
        call.personal { call.respond(desk.activity(call.user.id, call.policy)) }
    }
    put("/notifications/{id}") {
        call.personal { call.respond(desk.markRead(call.user.id, call.parameters["id"].orEmpty(), call.policy)) }
    }
    get("/admin") {
        call.personal { call.respond(desk.review(call.policy)) }
    }
    post("/admin/{id}") {
        val decision = call.receive<Decision>()
        call.personal { call.respond(desk.decide(call.parameters["id"].orEmpty(), decision.approve, call.user.id, call.policy, decision.sendToSeerr)) }
    }
}
