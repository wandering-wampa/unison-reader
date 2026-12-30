package dev.unison.server

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import kotlin.math.roundToInt

/** Independent, permission-checked member sessions. No owner credentials or downloader controls. */
internal class HolyArrs(private val base: String, private val credentials: File, private val reviewer: Boolean = false) : AcquisitionBackend {
    private val approvals by lazy {
        check(!reviewer && URI(base).host in setOf("localhost", "127.0.0.1", "[::1]"))
        HolyArrs(base, File(credentials.parentFile, "approvals.json"), true)
    }
    init {
        val origin = URI(base)
        require(origin.host != null && origin.userInfo == null && origin.path.isEmpty() &&
            origin.query == null && origin.fragment == null &&
            (origin.scheme == "https" || origin.scheme == "http" && origin.host in setOf("localhost", "127.0.0.1", "[::1]")))
    }

    private data class Session(val cookie: String, val csrf: String)
    private class Unauthorized : Exception()
    private class NotFound : Exception()
    @Volatile private var active: Session? = null

    private fun fetch(path: String, session: Session?, body: String? = null, onLogin: (String) -> Unit = {}): ByteArray {
        if (AccountMovies.configured || System.getenv("UNISON_HOUSEHOLD_SANDBOX") == "1" || System.getenv("UNISON_SEERR_PILOT") != null) {
            check(!reviewer && (body == null || path == "auth/login")) { "Household metadata is read-only" }
        }
        if (reviewer) check(path in setOf("auth/login", "auth/me") || Regex("asks/[0-9]+/(approve|turn-down)").matches(path))
        val c = URI("$base/api/v1/$path").toURL().openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 4000
            c.readTimeout = 16000
            session?.let {
                c.setRequestProperty("Cookie", it.cookie)
                if (body != null) c.setRequestProperty("X-CSRF-Token", it.csrf)
            }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(body.toByteArray().size)
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            if (c.responseCode == 401) throw Unauthorized()
            if (c.responseCode == 404) throw NotFound()
            if (c.responseCode == 204) return ByteArray(0)
            check(c.responseCode in 200..299)
            onLogin(c.headerFields.filterKeys { it.equals("Set-Cookie", true) }.values.flatten()
                .joinToString("; ") { it.substringBefore(';') })
            val limit = if (path == "titles") 32_000_000 else 8_000_000
            return c.inputStream.use { it.readNBytes(limit + 1) }.also { check(it.size <= limit) }
        } finally {
            c.disconnect()
        }
    }

    @Synchronized private fun login(previous: Session?): Session {
        active?.let { if (it !== previous) return it }
        var cookie = ""
        val info = JSONObject(fetch("auth/login", null, credentials.readText()) { cookie = it }.decodeToString())
        check(cookie.isNotBlank())
        val session = Session(cookie, info.getString("csrf"))
        val me = JSONObject(fetch("auth/me", session).decodeToString())
        check(me.getString("role") == "member" && me.getJSONArray("perms").toList() == listOf(if (reviewer) "approve" else "ask"))
        active = session
        return session
    }

    private fun bytes(path: String, body: String? = null): ByteArray {
        val session = active ?: login(null)
        return try { fetch(path, session, body) } catch (_: Unauthorized) { fetch(path, login(session), body) }
    }

    private fun api(path: String, body: JSONObject? = null) = JSONObject(bytes(path, body?.toString()).decodeToString())

    private val cached = Regex("[a-f0-9]{32}[.]jpg")
    private val filename = Regex("[a-zA-Z0-9_-]{1,80}[.]jpg")
    private fun art(url: String, size: String): String {
        val name = url.substringAfterLast('/')
        val local = "/api/video/acquisition/image"
        return when {
            url.startsWith("/api/v1/artwork/") && cached.matches(name) -> "$local/cached/$name"
            url.startsWith("https://image.tmdb.org/t/p/") && filename.matches(name) -> "$local/$size/$name"
            else -> ""
        }
    }

    override fun image(size: String, file: String): ByteArray {
        val path = when {
            size == "cached" && cached.matches(file) -> "artwork/$file"
            size in listOf("w342", "w1280") && filename.matches(file) -> "artwork/tmdb/$size/$file"
            else -> throw IllegalArgumentException()
        }
        return bytes(path).also { artworkType(it) }
    }

    private fun cards(path: String, key: String, kind: String = ""): List<DiscoveryCard> {
        val response = api(path)
        if (response.isNull(key)) return emptyList()
        return parseCards(response.getJSONArray(key), kind)
    }

    private fun parseCards(items: org.json.JSONArray, kind: String = ""): List<DiscoveryCard> {
        return (0 until items.length()).mapNotNull { i ->
            val o = items.getJSONObject(i)
            val type = kind.ifEmpty { o.optString("kind") }
            val id = o.optJSONObject("ids")?.optString("tmdb")?.ifBlank { null } ?: o.optString("tmdb_id")
            if (type !in listOf("movie", "show") || id.toLongOrNull()?.let { it > 0 } != true) return@mapNotNull null
            val poster = o.optJSONArray("artwork")?.optString(0).orEmpty().ifEmpty { o.optString("poster") }
            DiscoveryCard(type, id, o.optString("name"), o.optInt("year"), o.optString("overview"),
                art(poster, "w342"), art(o.optString("backdrop"), "w1280"),
                if (o.optLong("size_bytes") > 0) "available" else "missing",
                genres = o.optJSONArray("genres")?.toList()?.filterIsInstance<String>().orEmpty(),
                score = o.optDouble("score", 0.0).takeIf { it in 0.0..10.0 } ?: 0.0, rating = o.optString("rating"))
        }
    }

    override fun library() = cards("titles", "titles")

    override fun discover(kind: String, row: String, q: String): List<DiscoveryCard> {
        val query = URLEncoder.encode(q, Charsets.UTF_8)
        return when {
            q.isBlank() -> cards("discover?kind=$kind&row=$row", "items", kind)
            kind == "movie" -> cards("metadata/search?q=$query", "movies", kind)
            else -> cards("shows/lookup?source=tmdb&term=$query", "shows", kind)
        }
    }

    override fun genre(kind: String, genre: String) =
        cards("discover?kind=$kind&row=genre&g=" + URLEncoder.encode(genre, Charsets.UTF_8), "items", kind)

    override fun details(kind: String, tmdb: String): DiscoveryDetails {
        require(kind in setOf("movie", "show") && tmdb.toLongOrNull()?.let { it > 0 } == true)
        val o = api("metadata/$kind/$tmdb")
        val card = parseCards(org.json.JSONArray().put(o), kind).single()
        require(card.tmdb == tmdb && o.optString("kind") == kind)
        fun list(key: String): List<JSONObject> = o.optJSONArray(key)?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }
        }.orEmpty()
        val people = list("people")
        val actors = people.filter { it.optString("role") == "actor" }.take(12).map {
            dev.unison.server.video.PreviewActor(it.optString("name"), it.optString("character"),
                art(it.optString("profile"), "w342").ifBlank { null })
        }
        val directors = people.filter { it.optString("role") == "director" }.map { it.optString("name") }
        val seasons = list("seasons").filter { it.optInt("number") > 0 }.map {
            DiscoverySeason(it.optInt("number"), it.optInt("episode_count"), it.optInt("year"))
        }
        val trailer = list("videos").filter { it.optString("type") in setOf("Trailer", "Teaser") }
            .sortedByDescending { it.optString("type") == "Trailer" }.map { it.optString("key") }
            .firstOrNull { it.matches(Regex("[A-Za-z0-9_-]{11}")) }?.let { "https://www.youtube.com/watch?v=$it" }
        val release = o.optJSONObject("dates")?.optString(if (kind == "movie") "theaters" else "first_air").orEmpty()
        val similar = o.optJSONArray("similar")?.let { parseCards(it).take(12) }.orEmpty()
        return DiscoveryDetails(card, actors, directors, trailer, seasons, release, o.optInt("runtime_minutes"), similar)
    }

    override fun season(tmdb: String, number: Int): List<DiscoveryEpisode> {
        require(tmdb.toLongOrNull()?.let { it > 0 } == true && number in 0..99)
        val response = api("metadata/show/$tmdb/seasons/$number")
        require(response.optString("tmdb_id") == tmdb && response.optInt("season", -1) == number)
        val episodes = response.optJSONArray("episodes") ?: return emptyList()
        return (0 until episodes.length()).mapNotNull { index ->
            val episode = episodes.optJSONObject(index) ?: return@mapNotNull null
            val episodeNumber = episode.optInt("number")
            if (episodeNumber <= 0) return@mapNotNull null
            DiscoveryEpisode(number, episodeNumber, episode.optString("name"), episode.optString("overview"),
                art(episode.optString("still"), "w1280"), episode.optString("air_day"))
        }
    }

    override fun submit(kind: String, tmdb: String) = submit(kind, tmdb, emptyList())
    override fun submit(kind: String, tmdb: String, seasons: List<Int>): Long {
        val body = JSONObject().put("kind", kind).put("id", "tmdb:$tmdb")
        if (seasons.isNotEmpty()) body.put("seasons", org.json.JSONArray(seasons))
        return api("asks", body).getJSONObject("ask").getLong("id")
    }
    override fun decide(id: Long, approve: Boolean) {
        require(id > 0)
        approvals.bytes("asks/$id/" + if (approve) "approve" else "turn-down", "{}")
    }

    override fun status(id: Long): RequestStatus {
        val response = try { api("asks/$id") } catch (_: NotFound) { return RequestStatus("withdrawn") }
        return parseStatus(response.optJSONObject("ask") ?: response)
    }

    companion object {
        internal fun parseStatus(ask: JSONObject): RequestStatus {
            val download = ask.optJSONObject("download")
            val progress = download?.optDouble("progress")?.takeIf { it.isFinite() && it >= 0 }
                ?.let { (it.coerceAtMost(1.0) * 100).roundToInt() } ?: -1
            val state = when (ask.getString("state")) {
                "asked", "pending" -> "pending"
                "turned_down", "declined" -> "declined"
                "available", "done" -> "ready"
                "approved", "processing" -> when (download?.optString("phase")) {
                    "downloading", "stalled", "paused" -> "downloading"
                    "importing", "waiting_to_import" -> "processing"
                    "needs_a_decision" -> "review"
                    "import_refused", "failed" -> "failed"
                    "searching", "looking" -> "searching"
                    else -> if (ask.getString("state") == "processing") "processing" else "approved"
                }
                else -> "failed"
            }
            return RequestStatus(state, if (state == "downloading") progress else -1)
        }
    }
}
