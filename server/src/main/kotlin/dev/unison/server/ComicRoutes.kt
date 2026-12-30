package dev.unison.server

import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable class ComicSeriesRow(val id: String, val name: String, val year: String, val publisher: String, val direction: String, val issues: Int, val read: Int, val reading: Int, val cover: String?)
@Serializable class ComicList(val enabled: Boolean, val series: List<ComicSeriesRow>)
@Serializable class ComicIssueRow(val id: String, val grp: String, val number: Double?, val numberLabel: String, val title: String, val year: Int, val month: Int, val pages: Int, val status: String, val page: Int, val done: Boolean, val updated: Long, val size: Long)
@Serializable class ComicSeriesDetail(val series: ComicSeriesRow, val issues: List<ComicIssueRow>)
@Serializable class ComicIssueDetail(val issue: ComicIssueRow, val summary: String, val writers: String, val error: String, val series: String, val seriesName: String, val direction: String, val previous: String?, val next: String?, val position: ComicPlace)
@Serializable class ComicContinueItem(val issue: String, val series: String, val seriesName: String, val numberLabel: String, val title: String, val writers: String, val page: Int, val pages: Int, val updated: Long)
@Serializable class ComicContinue(val item: ComicContinueItem?)
@Serializable class ComicDirectionIn(val direction: String)
@Serializable class ComicPositionIn(val page: Int, val device: String = "", val name: String = "")

private val log = LoggerFactory.getLogger("Comics")
private val NONE = ComicPlace(0, false, 0)

/** The comics routes, under /api. With no comics folder only the list answers, and says the feature is off. */
fun Route.comicRoutes(lib: ComicLibrary?, users: Users, clock: () -> Long = System::currentTimeMillis) {
    get("/comics") {
        if (lib == null) return@get call.respond(ComicList(false, emptyList()))
        val places = lib.comics.places(call.user.id)
        val byseries = lib.comics.issuesBySeries()
        call.respond(ComicList(true, lib.comics.visibleSeries().map { seriesRow(it, byseries[it.id].orEmpty(), places) }))
    }
    if (lib == null) return
    val comics = lib.comics

    fun row(i: ComicIssue, places: Map<String, ComicPlace>) = places[i.id].let { ComicIssueRow(i.id, i.grp, i.number, i.numberLabel, i.title, i.year, i.month, i.pages, i.status, it?.page ?: 0, it?.done ?: false, it?.updated ?: 0, i.size) }
    fun issueOf(call: ApplicationCall): ComicIssue? = call.parameters["id"]?.let { comics.issue(it) }?.takeIf { it.missingSince == null }
    suspend fun unknown(call: ApplicationCall) = call.respond(HttpStatusCode.NotFound, Message("Unknown issue"))
    fun deviceNameOf(call: ApplicationCall) = users.deviceName(call.attributes[TokenKey]).orEmpty()

    // What Home may offer: the place to go on from, or none.
    get("/comics/continue") { call.respond(ComicContinue(comics.continueFor(call.user.id))) }

    // The reading direction is a fact about the series, one value for the household; blank follows the files again.
    put("/comics/series/{id}/direction") {
        requireAdmin(call)
        val series = call.parameters["id"]?.let { comics.series(it) }?.takeIf { comics.issues(it.id).isNotEmpty() } ?: return@put call.respond(HttpStatusCode.NotFound, Message("Unknown series"))
        val direction = call.receive<ComicDirectionIn>().direction
        require(direction in setOf("", "ltr", "rtl")) { "Direction is ltr, rtl or empty" }
        comics.setDirection(series.id, direction)
        users.audit(call.user.name, "comic direction set", clientAddress(call), "${series.name}: ${direction.ifEmpty { "follows the files" }}")
        val now = comics.series(series.id)!!
        call.respond(seriesRow(now, comics.issues(series.id), comics.places(call.user.id)))
    }

    get("/comics/series/{id}") {
        val series = call.parameters["id"]?.let { comics.series(it) } ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown series"))
        val issues = comics.issues(series.id)
        if (issues.isEmpty()) return@get call.respond(HttpStatusCode.NotFound, Message("Unknown series"))
        val places = comics.places(call.user.id)
        call.respond(ComicSeriesDetail(seriesRow(series, issues, places), issues.map { row(it, places) }))
    }

    get("/comics/issues/{id}") {
        val i = issueOf(call) ?: return@get unknown(call)
        val series = comics.series(i.series)
        val order = comics.issues(i.series).filter { it.ready || it.id == i.id }
        val at = order.indexOfFirst { it.id == i.id }
        val places = comics.places(call.user.id)
        call.respond(ComicIssueDetail(row(i, places), i.summary, i.writers, i.error, i.series, series?.name.orEmpty(), series?.direction ?: "ltr", order.getOrNull(at - 1)?.id, order.getOrNull(at + 1)?.id, places[i.id] ?: NONE))
    }

    get("/comics/issues/{id}/pages/{n}") {
        val i = issueOf(call) ?: return@get unknown(call)
        val n = call.parameters["n"]?.toIntOrNull()
        if (!i.ready || n == null || n !in 0 until i.pages) return@get call.respond(HttpStatusCode.NotFound, Message("No such page"))
        sendPage(call, lib, i, n, "${i.stamp}-$n")
    }

    comicPanelRoutes(lib)

    // The whole issue as one stored zip of its pages (0000.jpg, 0001.png, ...), streamed one page at a time.
    get("/comics/issues/{id}/download") {
        val i = issueOf(call) ?: return@get unknown(call)
        if (!i.ready) return@get call.respond(HttpStatusCode.NotFound, Message("No pages"))
        val withPanels = call.request.queryParameters["panels"] == "1" && lib.panels.enabled
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "issue-${i.id}.zip").toString())
        try {
            call.respondOutputStream(ContentType.Application.Zip, HttpStatusCode.OK) {
                withContext(Dispatchers.IO) {
                    // With ?panels=1 every page is also detected here from the bytes already in hand, and panels.json closes the zip.
                    val panels = if (withPanels) lib.panels.collector(i) else null
                    lib.archives.repack(i, this@respondOutputStream, panels?.let { c -> c::page }, panels?.let { c -> c::finish })
                }
            }
        } catch (e: Throwable) {
            log.warn("Issue ${java.io.File(i.path).name} could not be sent as a download: ${e.message}")
            throw e
        }
    }

    get("/comics/issues/{id}/cover") {
        val i = issueOf(call) ?: return@get unknown(call)
        if (!i.ready) return@get call.respond(HttpStatusCode.NotFound, Message("No cover"))
        val etag = "\"${i.stamp}-cover\""
        if (notModified(call, etag)) return@get
        val file = withContext(Dispatchers.IO) { lib.covers.cover(i) }
        if (file == null) return@get sendPage(call, lib, i, 0, "${i.stamp}-original")
        call.response.header(HttpHeaders.ETag, etag)
        call.response.header(HttpHeaders.CacheControl, CACHE)
        call.respond(LocalFileContent(file, io.ktor.http.ContentType.Image.JPEG))
    }

    get("/comics/issues/{id}/position") {
        val i = issueOf(call) ?: return@get unknown(call)
        call.respond(comics.place(call.user.id, i.id) ?: NONE)
    }

    // PUT from the clients. `?base=` is the server time of the place the client last had: when another device saved since, the answer is 409 with that place.
    put("/comics/issues/{id}/position") {
        val i = issueOf(call) ?: return@put unknown(call)
        val body = call.receive<ComicPositionIn>()
        require(body.page >= 0) { "Page must not be negative" }
        val base = call.request.queryParameters["base"]?.toLongOrNull()
        val (saved, place) = comics.savePlace(call.user.id, i, body.device.take(MAX_NAME).ifBlank { device(call) }, body.name.take(MAX_NAME).ifBlank { deviceNameOf(call) }, body.page, base, clock())
        call.respond(if (saved) HttpStatusCode.OK else HttpStatusCode.Conflict, place)
    }

    put("/comics/issues/{id}/read") {
        val i = issueOf(call) ?: return@put unknown(call)
        call.respond(comics.markRead(call.user.id, i, device(call), deviceNameOf(call), clock()))
    }
    delete("/comics/issues/{id}/read") {
        val i = issueOf(call) ?: return@delete unknown(call)
        call.respond(comics.markUnread(call.user.id, i, device(call), deviceNameOf(call), clock()))
    }
}

private const val CACHE = "private, max-age=86400"

/** A device id or name sent by a client is cut to the length the token list keeps device names at. */
private const val MAX_NAME = 60

private fun seriesRow(s: ComicSeries, issues: List<ComicIssue>, places: Map<String, ComicPlace>): ComicSeriesRow {
    val cover = issues.firstOrNull { it.grp == "" && it.ready } ?: issues.firstOrNull { it.ready }
    return ComicSeriesRow(
        s.id, s.name, s.year, s.publisher, s.direction, issues.size,
        issues.count { places[it.id]?.done == true }, issues.count { places[it.id]?.let { p -> !p.done && p.page > 0 } == true }, cover?.id,
    )
}

private suspend fun notModified(call: ApplicationCall, etag: String): Boolean {
    val sent = call.request.header(HttpHeaders.IfNoneMatch) ?: return false
    if (sent != "*" && sent.split(',').none { it.trim() == etag }) return false
    call.response.header(HttpHeaders.ETag, etag)
    call.response.header(HttpHeaders.CacheControl, CACHE)
    call.respond(HttpStatusCode.NotModified)
    return true
}

/** The original bytes of one page, streamed; a page in the cache goes through the file response. */
private suspend fun sendPage(call: ApplicationCall, lib: ComicLibrary, issue: ComicIssue, n: Int, tag: String) {
    val etag = "\"$tag\""
    if (notModified(call, etag)) return
    val page = try { withContext(Dispatchers.IO) { lib.archives.open(issue, n) } }
    catch (e: ComicArchives.PageTooLarge) { return call.respond(HttpStatusCode.PayloadTooLarge, Message(e.message.orEmpty())) }
    catch (e: Throwable) { log.warn("Page $n of ${java.io.File(issue.path).name} could not be read: ${e.message}"); return call.respond(HttpStatusCode.InternalServerError, Message("This page could not be read")) }
    call.response.header(HttpHeaders.ETag, etag)
    call.response.header(HttpHeaders.CacheControl, CACHE)
    // The archive stays open until the bytes are written, whenever the engine writes them; the stream's own producer closes it.
    try {
        if (page.file != null) call.respond(LocalFileContent(page.file, page.type))
        else call.respondOutputStream(page.type, HttpStatusCode.OK) { page.use { copyLimited(page.input!!, this) } }
    } catch (t: Throwable) { page.close(); throw t }
    if (page.file != null) page.close()
}

private fun copyLimited(from: InputStream, to: OutputStream) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = from.read(buffer)
        if (n < 0) break
        total += n
        if (total > ComicFiles.MAX_PAGE_BYTES) throw IllegalStateException("The page is larger than 64 MB")
        to.write(buffer, 0, n)
    }
}
