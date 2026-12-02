package dev.unison.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** The panel rectangles of a comic's pages (signed-in), and what a reader may ask: see ComicPanels. */
internal fun Route.comicPanelRoutes(lib: ComicLibrary) {
    val comics = lib.comics
    val panels = lib.panels

    get("/comics/panels") { call.respond(panels.status()) }

    get("/comics/issues/{id}/panels") {
        val i = call.parameters["id"]?.let { comics.issue(it) }?.takeIf { it.missingSince == null } ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown issue"))
        if (!i.ready) return@get call.respond(HttpStatusCode.NotFound, Message("No pages"))
        val answer = panels.answer(i)
        if (!answer.complete) {
            panels.request(i, call.request.queryParameters["from"]?.toIntOrNull() ?: 0)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            return@get call.respond(answer)
        }
        val etag = "\"${i.stamp}-panels-${panels.version}\""
        call.response.header(HttpHeaders.ETag, etag)
        call.response.header(HttpHeaders.CacheControl, "private, no-cache")
        val sent = call.request.header(HttpHeaders.IfNoneMatch)
        if (sent != null && (sent == "*" || sent.split(',').any { it.trim() == etag })) return@get call.respond(HttpStatusCode.NotModified)
        call.respond(answer)
    }
}

/** The preview page for the panels, on the local server only: `UNISON_DEV_PREVIEW=1`. Without it the path is not there and answers 404. */
internal fun Route.devPanelsRoutes(enabled: Boolean = System.getenv("UNISON_DEV_PREVIEW") == "1") {
    if (!enabled) return
    suspend fun send(call: ApplicationCall, resource: String, type: ContentType) {
        val bytes = ComicLibrary::class.java.getResourceAsStream("/dev/$resource")?.use { it.readBytes() } ?: return call.respond(HttpStatusCode.NotFound, Message("Not found"))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondBytes(bytes, type)
    }
    get("/dev/panels") { send(call, "panels.html", ContentType.Text.Html) }
    // The page's script is a file of its own: the server's content policy allows scripts from here only, none inline.
    get("/dev/panels.js") { send(call, "panels.js", ContentType.Application.JavaScript) }
}
