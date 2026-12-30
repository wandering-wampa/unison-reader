package dev.homescreenreader

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/**
 * An HTTP answer that was not a success. `status` is the code; `ownJson` is true when the body was this server's own error
 * (a JSON object with a "message"), false for an empty body or a page from something in front of it (a reverse proxy), so a
 * 404 can be told from "this server has no such thing". `what` is the path or the thing asked for. Still an
 * [IllegalStateException] with the "Server answered N for what: message" text, for the places that only show it.
 */
class ServerRefusal(val status: Int, val what: String, val ownJson: Boolean, val detail: String = "") :
    IllegalStateException("Server answered $status for $what" + if (detail.isNotBlank()) ": $detail" else "") {
    companion object {
        /** The refusal for an answer with this body; `detail` is the server's own message when it sent one. */
        fun of(status: Int, what: String, body: String): ServerRefusal {
            val own = runCatching { JSONObject(body).takeIf { it.has("message") }?.getString("message") }.getOrNull()
            return ServerRefusal(status, what, own != null, own?.take(120) ?: "")
        }
    }
}

/** Talks to UnisonServer: the library it holds, the files it serves, and the reading position it keeps. */

class ServerClient(base: String, private val token: String, private val device: String) {
    val base = normalize(base)

    class SeriesRef(val name: String, val sequence: Double?) {
        val label get() = if (sequence == null) name else "$name #${if (sequence == Math.floor(sequence)) sequence.toLong().toString() else sequence.toString()}"
    }
    class SeriesSummary(val name: String, val works: Int, val ready: Int, val duration: Long, val authors: List<String>, val cover: String?)
    class PersonSummary(val name: String, val works: Int, val ready: Int)
    class GenreSummary(val name: String, val works: Int, val main: Boolean)
    class Work(
        val id: String, val title: String, val author: String, val narrator: String, val hasEbook: Boolean, val hasAudio: Boolean, val ebookFormat: String,
        val duration: Long, val passages: Int, val status: String, val syncedPercent: Int, val shelf: String, val cover: Boolean,
        val subtitle: String = "", val description: String = "", val publishedYear: String = "", val publisher: String = "", val rating: Double = 0.0,
        val genres: List<String> = emptyList(), val series: List<SeriesRef> = emptyList(), val authors: List<String> = emptyList(), val narrators: List<String> = emptyList(),
        /** Not 0 when an admin chose the cover on the server: part of the name the cover is kept under, so a new choice is fetched. */
        val coverVersion: Long = 0,
        /** The server has the audiobook's own picture (`/cover?kind=audio`). */
        val audioCover: Boolean = false,
        /** Marked audio-only by an admin (no ebook to pair with). */
        val audioOnly: Boolean = false,
    )
    class TrackInfo(val index: Int, val name: String, val duration: Long)
    class Detail(val work: Work, val tracks: List<TrackInfo>, val chapters: List<Chapter>, val sentencesAligned: Int, val position: Position?, val pendingRequest: Wanted? = null)
    /** `by`: the name of the device that saved it, empty when the server does not say. */
    class Position(val passage: Int, val audio: Long, val updated: Long, val by: String = "")

    fun health(): JSONObject = JSONObject(text("/api/health"))

    /** `format` ("ebook" or "audio") limits a list to the works that have that format; null means every work. */
    private fun formatParam(format: String?) = format?.let { "format=" + encode(it) }
    private fun path(base: String, vararg params: String?): String = params.filterNotNull().joinToString("&").let { if (it.isBlank()) base else "$base?$it" }
    private fun named(base: String, name: String) = base + "/" + encode(name).replace("+", "%20")

    fun works(query: String = "", shelf: String? = null, format: String? = null): List<Work> =
        rows(text(path("/api/works", query.takeIf { it.isNotBlank() }?.let { "q=" + encode(it) }, shelf?.let { "shelf=" + encode(it) }, formatParam(format))))
    fun series(format: String? = null): List<SeriesSummary> {
        val a = JSONArray(text(path("/api/series", formatParam(format))))
        return List(a.length()) { i -> val s = a.getJSONObject(i); SeriesSummary(s.getString("name"), s.getInt("works"), s.getInt("ready"), s.getLong("duration"), strings(s.optJSONArray("authors")), s.optString("cover").takeIf { it.isNotBlank() && it != "null" }) }
    }
    fun seriesWorks(name: String, format: String? = null): List<Work> = rows(text(path(named("/api/series", name), formatParam(format))))
    fun authors(format: String? = null): List<PersonSummary> = people(text(path("/api/authors", formatParam(format))))
    fun authorWorks(name: String, format: String? = null): List<Work> = rows(text(path(named("/api/authors", name), formatParam(format))))
    fun narrators(format: String? = null): List<PersonSummary> = people(text(path("/api/narrators", formatParam(format))))
    /** Genres with how many works carry each, largest first; `main` marks the ones worth listing first. */
    fun genres(format: String): List<GenreSummary> {
        val a = JSONArray(text(path("/api/genres", formatParam(format))))
        return List(a.length()) { i -> val g = a.getJSONObject(i); GenreSummary(g.getString("name"), g.getInt("works"), g.optBoolean("main")) }
    }
    fun genreWorks(name: String, format: String): List<Work> = rows(text(path(named("/api/genres", name), formatParam(format))))

    private fun rows(json: String): List<Work> {
        val rows = JSONArray(json)
        return List(rows.length()) { i -> val row = rows.getJSONObject(i); work(row.getJSONObject("work"), row.getString("shelf")) }
    }
    private fun people(json: String): List<PersonSummary> {
        val a = JSONArray(json)
        return List(a.length()) { i -> val p = a.getJSONObject(i); PersonSummary(p.getString("name"), p.getInt("works"), p.getInt("ready")) }
    }
    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }

    fun detail(id: String): Detail {
        val o = JSONObject(text("/api/works/$id"))
        val tracks = o.getJSONArray("tracks").let { a -> List(a.length()) { i -> val t = a.getJSONObject(i); TrackInfo(t.getInt("index"), t.getString("name"), t.getLong("duration")) } }
        val chapters = o.getJSONArray("chapters").let { a -> List(a.length()) { i -> val c = a.getJSONObject(i); Chapter(c.getString("title"), c.getLong("start")) } }
        return Detail(work(o.getJSONObject("work"), o.getString("shelf")), tracks, chapters, o.optInt("sentencesAligned"), o.optJSONObject("position")?.let(::position), o.optJSONObject("pendingRequest")?.let(::wanted))
    }

    /** The server's parse of the ebook: its sentences and table of contents, which its alignment indexes. */
    fun passages(id: String): Pair<List<Passage>, List<Pair<String, Int>>> {
        val o = JSONObject(text("/api/works/$id/passages"))
        val p = o.getJSONArray("passages"); val t = o.getJSONArray("toc")
        return List(p.length()) { i -> val x = p.getJSONObject(i); Passage(x.getString("text"), x.optString("html"), x.getInt("section"), x.optInt("offset"), x.optInt("block", -1)) } to
            List(t.length()) { i -> val x = t.getJSONObject(i); x.getString("title") to x.getInt("passage") }
    }

    fun alignment(id: String): List<Anchor> {
        val a = JSONArray(text("/api/works/$id/alignment"))
        return List(a.length()) { i -> val x = a.getJSONObject(i); Anchor(x.getInt("passage"), x.getLong("start"), x.getLong("end"), x.getDouble("confidence")) }
    }

    fun position(id: String): Position? = runCatching { position(JSONObject(text("/api/works/$id/position"))) }.getOrNull()?.takeIf { it.updated > 0 }

    class UserInfo(val id: Long, val name: String, val role: String)
    class UserAppearance(val uiTheme: String, val colorMode: String)
    class ShelfEntry(val work: String, val state: String, val added: Long, val finishedAt: Long?, val position: Position?)
    /** A series in which this person has finished a book: how many of how many, and the work that comes next (if any). */
    class SeriesProgress(val name: String, val total: Int, val finished: Int, val current: String?, val next: String?, val lastFinished: Long)

    /** Name and password for a device token; the client's own token is not needed for this call. */
    fun login(name: String, password: String, deviceName: String): Pair<String, UserInfo> {
        val o = JSONObject(text("/api/login", "POST", JSONObject().put("name", name).put("password", password).put("device", deviceName).toString()))
        return o.getString("token") to userInfo(o.getJSONObject("user"))
    }
    fun me(): UserInfo = userInfo(JSONObject(text("/api/me")).getJSONObject("user"))
    fun appearance(): UserAppearance? = try {
        val o = JSONObject(text("/api/me/appearance"))
        UserAppearance(o.optString("uiTheme", "default"), o.optString("colorMode", "system"))
    } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    fun putAppearance(uiTheme: String? = null, colorMode: String? = null): UserAppearance {
        val body = JSONObject().apply {
            if (uiTheme != null) put("uiTheme", uiTheme)
            if (colorMode != null) put("colorMode", colorMode)
        }
        val o = JSONObject(text("/api/me/appearance", "PUT", body.toString()))
        return UserAppearance(o.optString("uiTheme", "default"), o.optString("colorMode", "system"))
    }

    class Device(val token: String, val device: String, val created: Long, val lastSeen: Long)
    fun devices(): List<Device> { val a = JSONObject(text("/api/me")).getJSONArray("devices"); return List(a.length()) { i -> val d = a.getJSONObject(i); Device(d.getString("token"), d.getString("device"), d.getLong("created"), d.getLong("lastSeen")) } }
    fun signOutDevice(tokenPrefix: String) { text("/api/me/tokens/" + encode(tokenPrefix.removeSuffix("…")), "DELETE") }
    fun changePassword(current: String, password: String) { text("/api/me/password", "POST", JSONObject().put("current", current).put("password", password).toString()) }
    fun shelf(): List<ShelfEntry> {
        val a = JSONArray(text("/api/me/shelf"))
        return List(a.length()) { i -> val e = a.getJSONObject(i); ShelfEntry(e.getString("work"), e.getString("state"), e.getLong("added"), if (e.isNull("finishedAt")) null else e.getLong("finishedAt"), e.optJSONObject("position")?.let(::position)) }
    }
    fun seriesProgress(): List<SeriesProgress> {
        val a = JSONArray(text("/api/me/series"))
        return List(a.length()) { i -> val p = a.getJSONObject(i); SeriesProgress(p.getString("name"), p.getInt("total"), p.getInt("finished"), p.optString("current").takeIf { it.isNotBlank() && it != "null" }, p.optString("next").takeIf { it.isNotBlank() && it != "null" }, p.optLong("lastFinished")) }
    }
    /** The book's speed for this person, or null when they never set one. */
    fun speed(work: String): Float? = JSONObject(text("/api/works/$work/speed")).let { if (it.optLong("updated") > 0) it.getDouble("speed").toFloat() else null }
    fun putSpeed(work: String, speed: Float) { text("/api/works/$work/speed", "PUT", JSONObject().put("speed", speed.toDouble()).toString()) }
    fun shelve(work: String, state: String, finishedAt: Long?) { text("/api/me/shelf/$work", "PUT", JSONObject().put("state", state).apply { if (finishedAt != null) put("finishedAt", finishedAt) }.toString()) }
    fun unshelve(work: String) { text("/api/me/shelf/$work", "DELETE") }
    fun users(): List<UserInfo> { val a = JSONArray(text("/api/users")); return List(a.length()) { userInfo(a.getJSONObject(it)) } }
    fun createUser(name: String, password: String, role: String = "member"): UserInfo = userInfo(JSONObject(text("/api/users", "POST", JSONObject().put("name", name).put("password", password).put("role", role).toString())))
    fun deleteUser(id: Long) { text("/api/users/$id", "DELETE") }
    /** An admin gives someone a new password (their own goes through changePassword, which asks for the current one). */
    fun setUserPassword(id: Long, password: String) { text("/api/users/$id/password", "POST", JSONObject().put("password", password).toString()) }
    private fun userInfo(o: JSONObject) = UserInfo(o.getLong("id"), o.getString("name"), o.getString("role"))

    /** One of the person's lists: Want to read (`kind` "want") or a collection made by hand ("list"), with its books' work ids. */
    class ListInfo(val id: Long, val name: String, val kind: String, val works: List<String>) {
        /** How the server's routes name it. */
        val key get() = if (kind == "want") "want" else id.toString()
        fun with(work: String) = ListInfo(id, name, kind, listOf(work) + works.filter { it != work })
        fun without(work: String) = ListInfo(id, name, kind, works.filter { it != work })
    }
    private fun listInfo(o: JSONObject) = ListInfo(o.getLong("id"), o.getString("name"), o.getString("kind"), strings(o.optJSONArray("works")))
    fun collections(): List<ListInfo> { val a = JSONArray(text("/api/me/collections")); return List(a.length()) { listInfo(a.getJSONObject(it)) } }
    fun createCollection(name: String): ListInfo = listInfo(JSONObject(text("/api/me/collections", "POST", JSONObject().put("name", name).toString())))
    fun renameCollection(key: String, name: String): ListInfo = listInfo(JSONObject(text("/api/me/collections/$key", "PUT", JSONObject().put("name", name).toString())))
    fun deleteCollection(key: String) { text("/api/me/collections/$key", "DELETE") }
    /** Puts a work in a list or takes it out. */
    fun collect(key: String, work: String, on: Boolean) { text("/api/me/collections/$key/works/$work", if (on) "PUT" else "DELETE") }

    /** A book somebody asked the library to get. */
    class Wanted(val id: Long, val title: String, val author: String, val note: String, val kind: String, val status: String, val source: String, val requester: String, val mine: Boolean, val created: Long, val work: String?)
    private fun wanted(o: JSONObject) = Wanted(o.getLong("id"), o.getString("title"), o.optString("author"), o.optString("note"), o.optString("kind", "both"), o.optString("status", "wanted"), o.optString("source"), o.optString("requester"), o.optBoolean("mine"), o.optLong("created"), o.optString("work").takeIf { it.isNotBlank() && it != "null" })
    fun requests(): List<Wanted> { val a = JSONObject(text("/api/requests")).getJSONArray("requests"); return List(a.length()) { wanted(a.getJSONObject(it)) } }
    fun ask(title: String, author: String, kind: String, note: String): Wanted = wanted(JSONObject(text("/api/requests", "POST", JSONObject().put("title", title).put("author", author).put("kind", kind).put("note", note).toString())))
    fun removeRequest(id: Long) { text("/api/requests/$id", "DELETE") }
    /** Asks the server to scan the libraries now (admin only). */
    fun scan() { text("/api/scan", "POST", "{}") }

    /** A book a catalogue outside the house knows, with what the library already has of it (`work`, in which forms) and whether it is already wanted. */
    class Found(
        val source: String, val title: String, val subtitle: String, val authors: List<String>, val narrators: List<String>, val series: List<SeriesRef>,
        val description: String, val year: String, val publisher: String, val genres: List<String>, val cover: String,
        val work: String?, val hasEbook: Boolean, val hasAudio: Boolean, val wanted: Boolean,
    )
    /** Looks the typed words up in the server's catalogues; the second part names a catalogue that could not be reached. */
    fun lookup(words: String): Pair<List<Found>, List<String>> {
        val o = JSONObject(text("/api/lookup?q=" + encode(words)))
        val a = o.getJSONArray("found")
        return List(a.length()) { i ->
            val h = a.getJSONObject(i); val b = h.getJSONObject("book")
            Found(
                b.optString("source"), b.getString("title"), b.optString("subtitle"), strings(b.optJSONArray("authors")), strings(b.optJSONArray("narrators")),
                b.optJSONArray("series")?.let { s -> List(s.length()) { val x = s.getJSONObject(it); SeriesRef(x.getString("name"), if (x.isNull("sequence")) null else x.getDouble("sequence")) } } ?: emptyList(),
                b.optString("description"), b.optString("publishedYear"), b.optString("publisher"), strings(b.optJSONArray("genres")), b.optString("cover"),
                h.optString("work").takeIf { it.isNotBlank() && it != "null" }, h.optBoolean("hasEbook"), h.optBoolean("hasAudio"), h.optBoolean("wanted"),
            )
        } to strings(o.optJSONArray("errors"))
    }
    fun lookupCover(url: String, dest: File) { download("/api/lookup/image?url=" + encode(url), dest) }

    fun marks(work: String): JSONArray = JSONArray(text("/api/me/marks/$work"))
    /** Everything this person marked: one object per work (work, title, author, passages, marks). */
    fun allMarks(): JSONArray = JSONArray(text("/api/me/marks"))
    fun putMark(work: String, m: JSONObject) { text("/api/me/marks/$work", "PUT", m.toString()) }
    fun deleteMark(work: String, kind: String, passage: Int) { text("/api/me/marks/$work/$kind/$passage", "DELETE") }

    fun postSessions(sessions: JSONArray) { text("/api/me/sessions", "POST", sessions.toString()) }
    fun stats(): JSONObject = JSONObject(text("/api/me/stats"))
    /** The year in review; null is this year. */
    fun year(year: Int?): JSONObject = JSONObject(text("/api/me/year" + (year?.let { "/$it" } ?: "")))

    fun putPosition(id: String, passage: Int, audio: Long): Position =
        position(JSONObject(text("/api/works/$id/position", "PUT", JSONObject().put("passage", passage).put("audio", audio).toString())))

    /** A place saved, or refused because another device moved the book after `base`; either way, the place the server answered with. */
    class Saved(val saved: Boolean, val position: Position)

    /** Saves a place unless another device moved the book after `base` (the server time of the place this device last had). */
    fun putPosition(id: String, passage: Int, audio: Long, base: Long): Saved {
        val c = open("/api/works/$id/position?base=$base", "PUT")
        try {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("passage", passage).put("audio", audio).toString().toByteArray()) }
            val code = c.responseCode
            val answer = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && code != 409) throw ServerRefusal.of(code, "the position", answer)
            return Saved(code != 409, position(JSONObject(answer)))
        } finally { c.disconnect() }
    }

    // ---- Comics (routes under /api/comics; the field names are those of ComicRoutes.kt on the server)

    class ComicSeriesRow(val id: String, val name: String, val year: String, val publisher: String, val direction: String, val issues: Int, val read: Int, val reading: Int, val cover: String?)
    /** `enabled` false (or a server that answers 404 for `/api/comics`) means the server has no comics. */
    class ComicLibrary(val enabled: Boolean, val series: List<ComicSeriesRow>)
    /** `page` counts from 0; `updated` is the server's clock for this person's place; `status` is "ready" for an issue that can be read. */
    class ComicIssueRow(val id: String, val grp: String, val number: Double?, val numberLabel: String, val title: String, val year: Int, val month: Int, val pages: Int, val status: String, val page: Int, val done: Boolean, val updated: Long, val size: Long = 0)
    class ComicSeriesDetail(val series: ComicSeriesRow, val issues: List<ComicIssueRow>)
    /** A person's place in an issue as the server holds it: `page` from 0, `done` when finished on any device, `updated` its server time, `by` the device's name. */
    class ComicPlace(val page: Int, val done: Boolean, val updated: Long, val by: String = "")
    class ComicIssueDetail(val issue: ComicIssueRow, val summary: String, val writers: String, val error: String, val series: String, val seriesName: String, val direction: String, val previous: String?, val next: String?, val position: ComicPlace)
    /** What Home may offer: `page` from 0, `updated` the server time of the place. */
    data class ComicContinueItem(val issue: String, val series: String, val seriesName: String, val numberLabel: String, val title: String, val writers: String, val page: Int, val pages: Int, val updated: Long)
    /** A book Home may offer from `GET /api/me/continue`, even when not kept on this device yet. */
    data class BookContinueItem(
        val work: String, val title: String, val author: String,
        val hasEbook: Boolean, val hasAudio: Boolean, val audioCover: Boolean,
        val passage: Int, val passages: Int, val audio: Long, val duration: Long,
        val percent: Int, val readAt: Long, val listenAt: Long,
    )
    /**
     * One comic on My shelf, as `GET /api/me/comics/shelf` gives it (see ComicShelf.kt on the server): `kind` is "series", "issue" or "issues" (a folder of two or more shelved issues of a series, with `members`), `id` that series' or issue's id,
     * `state` "queued", "reading" or "finished", `cover` the issue whose cover to draw; a series has `issues` (readable), `read`, `next` and `nextIndex` (from 1, 0 when
     * none), an issue its `issueLabel`, `title`, `page` (from 0) and `pages`.
     */
    data class ComicShelfEntry(
        val kind: String, val id: String, val series: String, val seriesName: String, val issueLabel: String, val title: String, val cover: String?,
        val state: String, val added: Long, val finishedAt: Long?, val issues: Int, val read: Int, val next: String?, val nextIndex: Int, val page: Int, val pages: Int,
        val members: List<ComicShelfMember> = emptyList(),
    )
    /** One shelved issue inside a folder (`kind` "issues": two or more shelved issues of one series, `id` the series' id, `issues` the count), in issue order. */
    data class ComicShelfMember(val id: String, val issueLabel: String, val title: String, val cover: String?, val state: String, val page: Int, val pages: Int)
    /** A comic place saved, or refused (409) because another device saved after `base`; either way the place the server answered with. */
    class ComicSaved(val saved: Boolean, val place: ComicPlace)

    // ---- Podcasts (optional library; null/disabled when UNISON_PODCASTS is unset on the server)
    data class PodcastNextBrief(val id: String, val title: String, val season: String, val position: Long, val duration: Long, val finished: Boolean)
    data class PodcastShowRow(
        val id: String, val title: String, val author: String, val description: String, val genres: List<String>,
        val episodeCount: Int, val playedCount: Int, val inProgressCount: Int, val seasonCount: Int,
        val hasCover: Boolean, val sortOrder: String, val totalDuration: Long, val lastPlayedAt: Long, val nextEpisode: PodcastNextBrief?,
    )
    data class PodcastLibrary(val enabled: Boolean, val shows: List<PodcastShowRow>)
    data class PodcastEpisodeRow(
        val id: String, val showId: String, val season: String, val seasonNum: Int, val episodeNumber: Double?,
        val title: String, val description: String, val published: String, val duration: Long, val size: Long,
        val sortIndex: Int, val position: Long, val finished: Boolean, val updated: Long,
    )
    data class PodcastShowDetail(val show: PodcastShowRow, val seasons: List<String>, val episodes: List<PodcastEpisodeRow>)
    data class PodcastPlace(val position: Long, val finished: Boolean, val updated: Long, val by: String = "")
    /** A podcast place saved, or refused (409) because another device saved after `base`; either way, the place the server answered with. */
    class PodcastSaved(val saved: Boolean, val place: PodcastPlace)
    data class PodcastEpisodeDetail(
        val episode: PodcastEpisodeRow, val showTitle: String, val showAuthor: String, val hasCover: Boolean,
        val previous: String?, val next: String?, val place: PodcastPlace,
    )
    data class PodcastContinueItem(
        val showId: String, val showTitle: String, val showAuthor: String,
        val episodeId: String, val episodeTitle: String, val season: String,
        val position: Long, val duration: Long, val percent: Int, val upNext: Boolean,
        val hasCover: Boolean, val updated: Long,
    )

    fun podcastsJson(): String? = try { text("/api/podcasts") } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    fun podcastShowJson(id: String): String = text("/api/podcasts/shows/$id")
    fun podcastContinueJson(): String? = try { text("/api/podcasts/continue") } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    fun podcastEpisode(id: String): PodcastEpisodeDetail = podcastEpisodeDetail(JSONObject(text("/api/podcasts/episodes/$id")))
    fun podcastAudioUrl(episodeId: String): String = "$base/api/podcasts/episodes/$episodeId/audio"
    fun podcastCoverPath(showId: String): String = "/api/podcasts/shows/$showId/cover"
    fun putPodcastPosition(episodeId: String, position: Long, finished: Boolean? = null, base: Long? = null): PodcastPlace {
        val body = JSONObject().put("position", position).apply { if (finished != null) put("finished", finished) }
        val path = "/api/podcasts/episodes/$episodeId/position" + (base?.let { "?base=$it" } ?: "")
        return podcastPlace(JSONObject(text(path, "PUT", body.toString())))
    }
    /** Saves a podcast episode place unless another device saved after `base`; handles 409 conflicts explicitly. */
    fun savePodcastPosition(episodeId: String, position: Long, finished: Boolean? = null, base: Long? = null): PodcastSaved {
        val body = JSONObject().put("position", position).apply { if (finished != null) put("finished", finished) }
        val path = "/api/podcasts/episodes/$episodeId/position" + PositionQuery.baseQuery(base)
        val c = open(path, "PUT")
        try {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val answer = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && code != 409) throw ServerRefusal.of(code, "the podcast position", answer)
            return PodcastSaved(code != 409, podcastPlace(JSONObject(answer)))
        } finally { c.disconnect() }
    }
    fun setPodcastPlayed(episodeId: String, played: Boolean): PodcastPlace =
        podcastPlace(JSONObject(text("/api/podcasts/episodes/$episodeId/played", if (played) "PUT" else "DELETE")))
    fun setPodcastSort(showId: String, sortOrder: String): PodcastShowRow =
        podcastShowRow(JSONObject(text("/api/podcasts/shows/$showId/sort", "PUT", JSONObject().put("sortOrder", sortOrder).toString())))

    /** The raw answer of `GET /api/comics`, or null when the server has no such route (an older server: no comics). */
    fun comicsJson(): String? = try { text("/api/comics") } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    fun comicSeriesJson(id: String): String = text("/api/comics/series/$id")
    fun comicContinueJson(): String = text("/api/comics/continue")

    /** The raw answer of GET /api/me/continue, or null when the server has no such route (an older server). */
    fun continueJson(): String? = try { text("/api/me/continue") } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    fun comicIssue(id: String): ComicIssueDetail = comicIssueDetail(JSONObject(text("/api/comics/issues/$id")))
    fun comicPosition(id: String): ComicPlace = comicPlace(JSONObject(text("/api/comics/issues/$id/position")))

    /** Saves a page. With `base` (the server time of the place this device last had) another device's newer place refuses it; null forces it. */
    fun putComicPosition(id: String, page: Int, base: Long?): ComicSaved {
        val c = open("/api/comics/issues/$id/position" + (base?.let { "?base=$it" } ?: ""), "PUT")
        try {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("page", page).toString().toByteArray()) }
            val code = c.responseCode
            val answer = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 && code != 409) throw ServerRefusal.of(code, "the place", answer)
            return ComicSaved(code != 409, comicPlace(JSONObject(answer)))
        } finally { c.disconnect() }
    }
    /** Marks an issue read or unread for this person; answers the place that results. */
    fun setComicRead(id: String, read: Boolean): ComicPlace = comicPlace(JSONObject(text("/api/comics/issues/$id/read", if (read) "PUT" else "DELETE")))
    /** The raw answer of `GET /api/me/comics/shelf`, or null when the server has no such route (an older server). */
    fun comicShelfJson(): String? = try { text("/api/me/comics/shelf") } catch (e: ServerRefusal) { if (e.status == 404) null else throw e }
    /** Puts a series (`kind` "series") or an issue ("issues") on My shelf, or takes it off; answers the whole shelf as text. A 404 means it is gone from the server. */
    fun setComicShelved(kind: String, id: String, on: Boolean): String = text("/api/me/comics/shelf/${if (kind == "series") "series" else "issues"}/$id", if (on) "PUT" else "DELETE")
    /** `direction` is "ltr", "rtl" or "" (follow the files); answers the series row with the direction now in effect. */
    fun setComicDirection(series: String, direction: String): ComicSeriesRow = comicSeriesRow(JSONObject(text("/api/comics/series/$series/direction", "PUT", JSONObject().put("direction", direction).toString())))
    /** The panels answer of an issue as text (see `ComicPanelRules.parse`); `from` is the page on screen, which the server works out first. */
    fun comicPanelsJson(id: String, from: Int = 0): String = text("/api/comics/issues/$id/panels?from=$from")
    /** Whether the server finds panels at all, as text: `{enabled, mode, version, pages, done, running}`. */
    fun comicPanelsOverviewJson(): String = text("/api/comics/panels")
    fun downloadComicCover(issue: String, dest: File) { download("/api/comics/issues/$issue/cover", dest) }
    /** Page `n` (from 0) exactly as the archive stores it. */
    fun downloadComicPage(issue: String, n: Int, dest: File) { download("/api/comics/issues/$issue/pages/$n", dest) }

    /**
     * Opens the whole issue as one zip (`/api/comics/issues/{id}/download`: stored entries named by page number, no length known
     * up front) and hands the response stream to `read`, which runs on the calling thread; the connection is closed afterwards.
     * `opened` is given a function that cancels the transfer from any thread (a read blocked on the network then fails at once).
     * A refusal is the same "Server answered N for path" as every other download.
     */
    fun <T> streamComicIssue(issue: String, opened: (cancel: () -> Unit) -> Unit = {}, panels: Boolean = false, read: (java.io.InputStream) -> T): T {
        val path = "/api/comics/issues/$issue/download" + if (panels) "?panels=1" else ""
        val c = open(path, "GET")
        c.setRequestProperty("Accept", "application/zip")
        try {
            opened { runCatching { c.disconnect() } }
            if (c.responseCode !in 200..299) throw refusal(c, path)
            return c.inputStream.use(read)
        } finally { c.disconnect() }
    }

    fun audioUrl(id: String, index: Int) = "$base/api/works/$id/audio/$index"

    /** Streams a served file to disk. */
    fun download(path: String, dest: File, progress: (Long, Long) -> Unit = { _, _ -> }) {
        dest.parentFile?.mkdirs()
        val c = open(path, "GET")
        try {
            if (c.responseCode !in 200..299) throw refusal(c, path)
            val total = c.contentLengthLong
            val tmp = File(dest.path + ".part")
            c.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); done += n
                        progress(done, total)
                    }
                    out.fd.sync()
                }
            }
            check(tmp.renameTo(dest) || (dest.delete() && tmp.renameTo(dest))) { "Could not place ${dest.name}" }
        } finally { c.disconnect() }
    }

    private fun work(w: JSONObject, shelf: String): Work = Work(
        w.getString("id"), w.getString("title"), w.getString("author"), w.optString("narrator", ""),
        !w.isNull("ebookPath"), !w.isNull("audioDir"), w.optString("ebookFormat", "epub").ifBlank { "epub" }, w.optLong("duration"), w.optInt("passages"),
        w.optString("status", ""), w.optInt("syncedPercent"), shelf, w.optBoolean("cover"),
        subtitle = w.optString("subtitle", ""), description = w.optString("description", ""), publishedYear = w.optString("publishedYear", ""),
        publisher = w.optString("publisher", ""), rating = w.optDouble("rating", 0.0), genres = strings(w.optJSONArray("genres")),
        series = w.optJSONArray("series")?.let { a -> List(a.length()) { i -> val s = a.getJSONObject(i); SeriesRef(s.getString("name"), if (s.isNull("sequence")) null else s.getDouble("sequence")) } } ?: emptyList(),
        authors = strings(w.optJSONArray("authors")), narrators = strings(w.optJSONArray("narrators")), coverVersion = w.optLong("coverVersion"), audioCover = w.optBoolean("audioCover"), audioOnly = w.optBoolean("audioOnly"),
    )

    private fun position(o: JSONObject) = Position(o.getInt("passage"), o.getLong("audio"), o.optLong("updated"), o.optString("by"))

    private fun text(path: String, method: String = "GET", body: String? = null): String {
        val c = open(path, method)
        try {
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val answer = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ServerRefusal.of(code, path, answer)
            return answer
        } finally { c.disconnect() }
    }

    private fun refusal(c: HttpURLConnection, path: String) =
        ServerRefusal.of(c.responseCode, path, runCatching { c.errorStream?.bufferedReader()?.use { it.readText(); }.orEmpty() }.getOrDefault(""))

    private fun open(path: String, method: String): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000; readTimeout = 60_000
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("X-Device", device)
            // Days and hours in the statistics are counted where the reader is, not where the server is.
            setRequestProperty("X-Timezone", java.util.TimeZone.getDefault().id)
            setRequestProperty("Accept", "application/json")
        }

    companion object {
        /** From the answer of GET /api/me/continue: for each book it names, the server's work id and when it was last read and last listened to (0 for never). */
        fun continueTimes(json: String): Map<String, Pair<Long, Long>> = JSONObject(json).let { o ->
            // `times` names every begun book; an older answer has only the books of its items.
            val a = o.optJSONArray("times") ?: org.json.JSONArray().also { r -> o.optJSONArray("items")?.let { items -> for (i in 0 until items.length()) items.getJSONObject(i).optJSONObject("book")?.let { r.put(it) } } }
            (0 until a.length()).associate { i -> a.getJSONObject(i).let { b -> b.getString("work") to (b.optLong("readAt") to b.optLong("listenAt")) } }
        }
        /** From the answer of GET /api/me/continue: the book items the server offers for Home, including works not yet on this device. */
        fun continueBooks(json: String): List<BookContinueItem> {
            val a = JSONObject(json).optJSONArray("items") ?: return emptyList()
            val out = ArrayList<BookContinueItem>()
            for (i in 0 until a.length()) {
                val b = a.getJSONObject(i).optJSONObject("book") ?: continue
                out.add(BookContinueItem(
                    b.getString("work"), b.optString("title"), b.optString("author"),
                    b.optBoolean("hasEbook"), b.optBoolean("hasAudio"), b.optBoolean("audioCover"),
                    b.optInt("passage"), b.optInt("passages"), b.optLong("audio"), b.optLong("duration"),
                    b.optInt("percent"), b.optLong("readAt"), b.optLong("listenAt"),
                ))
            }
            return out
        }
        fun comicLibrary(json: String): ComicLibrary = JSONObject(json).let { o -> o.getJSONArray("series").let { a -> ComicLibrary(o.optBoolean("enabled"), List(a.length()) { comicSeriesRow(a.getJSONObject(it)) }) } }
        fun comicSeriesDetail(json: String): ComicSeriesDetail = JSONObject(json).let { o -> o.getJSONArray("issues").let { a -> ComicSeriesDetail(comicSeriesRow(o.getJSONObject("series")), List(a.length()) { comicIssueRow(a.getJSONObject(it)) }) } }
        /** The item Home may offer, or null when the server offers none. */
        fun comicContinue(json: String): ComicContinueItem? = JSONObject(json).optJSONObject("item")?.let { o ->
            ComicContinueItem(o.getString("issue"), o.getString("series"), o.optString("seriesName"), o.optString("numberLabel"), o.optString("title"), o.optString("writers"), o.getInt("page"), o.getInt("pages"), o.optLong("updated"))
        }
        fun comicShelf(json: String): List<ComicShelfEntry> = JSONObject(json).optJSONArray("entries")?.let { a -> List(a.length()) { comicShelfEntry(a.getJSONObject(it)) } } ?: emptyList()
        fun comicShelfEntry(o: JSONObject) = ComicShelfEntry(
            o.getString("kind"), o.getString("id"), o.optString("series"), o.optString("seriesName"), o.optString("issueLabel"), o.optString("title"), if (o.isNull("cover")) null else o.optString("cover").takeIf { it.isNotBlank() },
            o.optString("state"), o.optLong("added"), if (o.isNull("finishedAt")) null else o.optLong("finishedAt"), o.optInt("issues"), o.optInt("read"), if (o.isNull("next")) null else o.optString("next").takeIf { it.isNotBlank() }, o.optInt("nextIndex"), o.optInt("page"), o.optInt("pages"),
            o.optJSONArray("members")?.let { a -> List(a.length()) { a.getJSONObject(it).let { m -> ComicShelfMember(m.getString("id"), m.optString("issueLabel"), m.optString("title"), if (m.isNull("cover")) null else m.optString("cover").takeIf { c -> c.isNotBlank() }, m.optString("state"), m.optInt("page"), m.optInt("pages")) } } } ?: emptyList(),
        )
        fun comicSeriesRow(o: JSONObject) = ComicSeriesRow(o.getString("id"), o.getString("name"), o.optString("year"), o.optString("publisher"), o.optString("direction"), o.getInt("issues"), o.optInt("read"), o.optInt("reading"), if (o.isNull("cover")) null else o.optString("cover").takeIf { it.isNotBlank() })
        fun comicIssueRow(o: JSONObject) = ComicIssueRow(o.getString("id"), o.optString("grp"), if (o.isNull("number")) null else o.optDouble("number"), o.optString("numberLabel"), o.optString("title"), o.optInt("year"), o.optInt("month"), o.optInt("pages"), o.optString("status"), o.optInt("page"), o.optBoolean("done"), o.optLong("updated"), o.optLong("size"))
        fun comicPlace(o: JSONObject) = ComicPlace(o.optInt("page"), o.optBoolean("done"), o.optLong("updated"), o.optString("by"))
        fun comicIssueDetail(o: JSONObject) = ComicIssueDetail(
            comicIssueRow(o.getJSONObject("issue")), o.optString("summary"), o.optString("writers"), o.optString("error"), o.optString("series"), o.optString("seriesName"), o.optString("direction", "ltr"),
            if (o.isNull("previous")) null else o.optString("previous"), if (o.isNull("next")) null else o.optString("next"), comicPlace(o.getJSONObject("position")),
        )
        fun continuePodcast(json: String): PodcastContinueItem? = JSONObject(json).optJSONObject("podcast")?.let(::podcastContinueItem)
        fun podcastContinue(json: String): PodcastContinueItem? = JSONObject(json).optJSONObject("item")?.let(::podcastContinueItem)
        fun podcastLibrary(json: String): PodcastLibrary = JSONObject(json).let { o ->
            val a = o.optJSONArray("shows")
            PodcastLibrary(o.optBoolean("enabled"), if (a == null) emptyList() else List(a.length()) { podcastShowRow(a.getJSONObject(it)) })
        }
        fun podcastShowDetail(json: String): PodcastShowDetail = JSONObject(json).let { o ->
            val sArr = o.optJSONArray("seasons")
            val eArr = o.optJSONArray("episodes")
            PodcastShowDetail(
                podcastShowRow(o.getJSONObject("show")),
                if (sArr == null) emptyList() else List(sArr.length()) { sArr.optString(it) }.filter { it.isNotBlank() },
                if (eArr == null) emptyList() else List(eArr.length()) { podcastEpisodeRow(eArr.getJSONObject(it)) },
            )
        }
        fun podcastShowRow(o: JSONObject): PodcastShowRow {
            val gArr = o.optJSONArray("genres")
            val genres = if (gArr == null) emptyList() else List(gArr.length()) { gArr.optString(it) }.filter { it.isNotBlank() }
            val next = o.optJSONObject("nextEpisode")?.let { n ->
                PodcastNextBrief(n.getString("id"), n.optString("title"), n.optString("season"), n.optLong("position"), n.optLong("duration"), n.optBoolean("finished"))
            }
            return PodcastShowRow(
                o.getString("id"), o.optString("title"), o.optString("author"), o.optString("description"), genres,
                o.optInt("episodeCount"), o.optInt("playedCount"), o.optInt("inProgressCount"), o.optInt("seasonCount"),
                o.optBoolean("hasCover"), o.optString("sortOrder", "asc"), o.optLong("totalDuration"), o.optLong("lastPlayedAt"), next,
            )
        }
        fun podcastEpisodeRow(o: JSONObject) = PodcastEpisodeRow(
            o.getString("id"), o.optString("showId"), o.optString("season"), o.optInt("seasonNum"),
            if (o.isNull("episodeNumber")) null else o.optDouble("episodeNumber"),
            o.optString("title"), o.optString("description"), o.optString("published"),
            o.optLong("duration"), o.optLong("size"), o.optInt("sortIndex"),
            o.optLong("position"), o.optBoolean("finished"), o.optLong("updated"),
        )
        fun podcastPlace(o: JSONObject) = PodcastPlace(o.optLong("position"), o.optBoolean("finished"), o.optLong("updated"), o.optString("by"))
        fun podcastEpisodeDetail(o: JSONObject) = PodcastEpisodeDetail(
            podcastEpisodeRow(o.getJSONObject("episode")),
            o.optString("showTitle"), o.optString("showAuthor"), o.optBoolean("hasCover"),
            if (o.isNull("previous")) null else o.optString("previous").takeIf { it.isNotBlank() },
            if (o.isNull("next")) null else o.optString("next").takeIf { it.isNotBlank() },
            podcastPlace(o.getJSONObject("place")),
        )
        fun podcastContinueItem(o: JSONObject) = PodcastContinueItem(
            o.getString("showId"), o.optString("showTitle"), o.optString("showAuthor"),
            o.getString("episodeId"), o.optString("episodeTitle"), o.optString("season"),
            o.optLong("position"), o.optLong("duration"), o.optInt("percent"), o.optBoolean("upNext"),
            o.optBoolean("hasCover"), o.optLong("updated"),
        )
        /** "unison.example.org" → "https://unison.example.org"; trailing slashes go. */
        fun normalize(url: String): String {
            val t = url.trim().trimEnd('/')
            return if (t.startsWith("http://") || t.startsWith("https://")) t else "https://$t"
        }
        fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
    }
}
