package dev.homescreenreader

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** HTTP client and lightweight process-wide store for Unison's `/api/video/` routes. */
class VideoClient(baseUrl: String, val token: String, val deviceId: String) {
    val base = ServerClient.normalize(baseUrl)

    data class LibraryInfo(val id: String, val title: String, val kind: String, val count: Int)
    data class Status(val enabled: Boolean, val backend: String, val libraries: List<LibraryInfo>)
    data class Summary(
        val id: String,
        val kind: String,
        val title: String,
        val subtitle: String,
        val year: Int,
        val durationMs: Long,
        val badge: String,
        val poster: String?,
        val backdrop: String?,
        val still: String?,
        val showId: String?,
        val showTitle: String?,
        val watched: Boolean,
        val positionMs: Long,
        val percent: Int,
    )
    data class Page(val items: List<Summary>, val total: Int, val offset: Int, val limit: Int)
    data class Collection(val id: String, val title: String, val count: Int, val poster: String?, val backdrop: String?, val summary: String)
    data class CollectionDetail(val collection: Collection, val items: List<Summary>)
    data class ContinueCard(
        val kind: String,
        val id: String,
        val showId: String?,
        val title: String,
        val subtitle: String,
        val badge: String,
        val artwork: String?,
        val positionMs: Long,
        val durationMs: Long,
        val percent: Int,
        val remainingMs: Long,
        val updated: Long,
    )
    data class WeeklyStats(val watchMs: Long, val episodesFinished: Int, val moviesFinished: Int)
    data class HomeRail(val id: String, val title: String, val kind: String, val items: List<Summary>)
    data class TopTitle(val id: String, val kind: String, val title: String, val watchMs: Long, val episodes: Int)
    data class StatsReport(
        val totalWatchMs: Long,
        val weekWatchMs: Long,
        val moviesFinished: Int,
        val episodesFinished: Int,
        val activeDays: Int,
        val topTitles: List<TopTitle>,
    )
    data class Home(
        val continueTv: ContinueCard?,
        val continueMovie: ContinueCard?,
        val recentlyAdded: List<Summary>,
        val rails: List<HomeRail>,
        val weekly: WeeklyStats,
        val movieCount: Int,
        val showCount: Int,
        val collectionCount: Int,
    )
    data class Track(
        val id: String,
        val kind: String,
        val codec: String,
        val title: String,
        val language: String,
        val hdr: String,
        val channels: Int,
        val isDefault: Boolean,
        val isForced: Boolean,
        val externalUrl: String?,
    )
    data class Version(
        val id: String,
        val partId: String,
        val label: String,
        val container: String,
        val resolution: String,
        val videoCodec: String,
        val audioCodec: String,
        val audioChannels: Int,
        val bitrateKbps: Int,
        val durationMs: Long,
        val hasTrickplay: Boolean,
    )
    data class Chapter(val title: String, val startMs: Long, val endMs: Long)
    data class Marker(val type: String, val startMs: Long, val endMs: Long, val final: Boolean)
    data class Place(val positionMs: Long, val durationMs: Long, val finished: Boolean, val watched: Boolean, val device: String, val deviceName: String, val updated: Long)
    data class Season(val id: String, val seasonNum: Int, val title: String, val episodeCount: Int, val poster: String?)
    data class Episode(
        val id: String,
        val showId: String,
        val showTitle: String,
        val seasonNum: Int,
        val episodeNum: Int,
        val title: String,
        val summary: String,
        val durationMs: Long,
        val still: String?,
        val badge: String,
        val watched: Boolean,
        val positionMs: Long,
        val percent: Int,
    )
    data class Detail(
        val id: String,
        val kind: String,
        val title: String,
        val tagline: String,
        val summary: String,
        val year: Int,
        val durationMs: Long,
        val contentRating: String,
        val genres: List<String>,
        val cast: List<String>,
        val edition: String,
        val poster: String?,
        val backdrop: String?,
        val clearLogo: String?,
        val still: String?,
        val showId: String?,
        val showTitle: String?,
        val seasonNum: Int?,
        val episodeNum: Int?,
        val seasonCount: Int,
        val versions: List<Version>,
        val chapters: List<Chapter>,
        val markers: List<Marker>,
        val place: Place,
        val nextEpisode: Episode?,
        val seasons: List<Season>,
    )
    data class PlaybackInfo(
        val mode: String,
        val backend: String,
        val reason: String,
        val container: String,
        val videoCodec: String,
        val resolution: String,
        val hdr: String,
        val audioCodec: String,
        val audioChannels: Int,
        val subtitleMode: String,
        val bitrateKbps: Int,
    )
    data class Playback(
        val sessionId: String,
        val itemId: String,
        val mode: String,
        val streamUrl: String,
        val mimeType: String,
        val versionId: String,
        val partId: String,
        val durationMs: Long,
        val startMs: Long,
        val audioTracks: List<Track>,
        val subtitleTracks: List<Track>,
        val selectedAudioId: String?,
        val selectedSubtitleId: String?,
        val chapters: List<Chapter>,
        val markers: List<Marker>,
        val trickplayUrl: String?,
        val info: PlaybackInfo,
        val nextEpisode: Episode?,
    )
    data class UserPrefs(
        val spoilerBlur: Boolean = true,
        val autoSkipIntro: Boolean = false,
        val autoNextEpisode: Boolean = true,
        val homeRows: List<String> = emptyList(),
    )
    sealed class SaveResult {
        class Saved(val place: Place) : SaveResult()
        class Conflict(val remote: Place) : SaveResult()
    }

    private fun open(path: String, method: String = "GET", body: String? = null, timeoutMs: Int = 15_000): HttpURLConnection {
        val full = if (path.startsWith("http://") || path.startsWith("https://")) path else "$base$path"
        val c = (URL(full).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = timeoutMs
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("X-Device", deviceId)
            setRequestProperty("X-Timezone", TimeZone.getDefault().id)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        if (body != null) c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return c
    }

    private fun readBody(c: HttpURLConnection, path: String): Pair<Int, String> {
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        return code to text
    }

    private fun getJson(path: String): JSONObject {
        val c = open(path)
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return JSONObject(text)
        } finally { c.disconnect() }
    }

    private fun getJsonArray(path: String): JSONArray {
        val c = open(path)
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return JSONArray(text)
        } finally { c.disconnect() }
    }

    fun absoluteUrl(path: String): String = if (path.startsWith("http")) path else "$base$path"

    fun status(): Status {
        val o = getJson("/api/video")
        val libs = ArrayList<LibraryInfo>()
        o.optJSONArray("libraries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val l = arr.getJSONObject(i)
                libs.add(LibraryInfo(l.optString("id"), l.optString("title"), l.optString("kind"), l.optInt("count")))
            }
        }
        return Status(o.optBoolean("enabled", false), o.optString("backend"), libs)
    }

    fun home(): Home {
        val o = getJson("/api/video/home")
        val w = o.optJSONObject("weekly")
        val rails = ArrayList<HomeRail>()
        o.optJSONArray("rails")?.let { arr ->
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                rails.add(HomeRail(r.optString("id"), r.optString("title"), r.optString("kind"), parseSummaries(r.optJSONArray("items"))))
            }
        }
        return Home(
            continueTv = o.optJSONObject("continueTv")?.let(::parseContinue),
            continueMovie = o.optJSONObject("continueMovie")?.let(::parseContinue),
            recentlyAdded = parseSummaries(o.optJSONArray("recentlyAdded")),
            rails = rails,
            weekly = WeeklyStats(w?.optLong("watchMs") ?: 0L, w?.optInt("episodesFinished") ?: 0, w?.optInt("moviesFinished") ?: 0),
            movieCount = o.optInt("movieCount"),
            showCount = o.optInt("showCount"),
            collectionCount = o.optInt("collectionCount"),
        )
    }

    fun stats(): StatsReport {
        val o = getJson("/api/video/stats")
        val top = ArrayList<TopTitle>()
        o.optJSONArray("topTitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                top.add(TopTitle(t.optString("id"), t.optString("kind"), t.optString("title"), t.optLong("watchMs"), t.optInt("episodes")))
            }
        }
        return StatsReport(
            totalWatchMs = o.optLong("totalWatchMs"),
            weekWatchMs = o.optLong("weekWatchMs"),
            moviesFinished = o.optInt("moviesFinished"),
            episodesFinished = o.optInt("episodesFinished"),
            activeDays = o.optInt("activeDays"),
            topTitles = top,
        )
    }

    fun movies(query: String = "", sort: String = "title", unwatched: Boolean = false, offset: Int = 0, limit: Int = 60): Page =
        listPage("/api/video/movies", query, sort, unwatched, offset, limit)

    fun shows(query: String = "", sort: String = "title", unwatched: Boolean = false, offset: Int = 0, limit: Int = 60): Page =
        listPage("/api/video/shows", query, sort, unwatched, offset, limit)

    private fun listPage(path: String, query: String, sort: String, unwatched: Boolean, offset: Int, limit: Int): Page {
        val params = ArrayList<String>()
        params.add("sort=${URLEncoder.encode(sort, "UTF-8")}")
        params.add("offset=$offset")
        params.add("limit=$limit")
        if (query.isNotBlank()) params.add("q=${URLEncoder.encode(query, "UTF-8")}")
        if (unwatched) params.add("unwatched=1")
        val o = getJson("$path?${params.joinToString("&")}")
        return Page(parseSummaries(o.optJSONArray("items")), o.optInt("total"), o.optInt("offset"), o.optInt("limit"))
    }

    fun collections(): List<Collection> {
        val arr = getJsonArray("/api/video/collections")
        return (0 until arr.length()).map { parseCollection(arr.getJSONObject(it)) }
    }

    fun collectionDetail(id: String): CollectionDetail {
        val o = getJson("/api/video/collections/${URLEncoder.encode(id, "UTF-8")}")
        return CollectionDetail(parseCollection(o.getJSONObject("collection")), parseSummaries(o.optJSONArray("items")))
    }

    fun detail(id: String): Detail {
        val o = getJson("/api/video/items/${URLEncoder.encode(id, "UTF-8")}")
        val versions = ArrayList<Version>()
        o.optJSONArray("versions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                versions.add(
                    Version(
                        v.optString("id"), v.optString("partId"), v.optString("label"), v.optString("container"),
                        v.optString("resolution"), v.optString("videoCodec"), v.optString("audioCodec"),
                        v.optInt("audioChannels", 2), v.optInt("bitrateKbps"), v.optLong("durationMs"), v.optBoolean("hasTrickplay"),
                    ),
                )
            }
        }
        val seasons = ArrayList<Season>()
        o.optJSONArray("seasons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                seasons.add(Season(s.optString("id"), s.optInt("seasonNum"), s.optString("title"), s.optInt("episodeCount"), s.optString("poster").takeIf { it.isNotBlank() && it != "null" }))
            }
        }
        return Detail(
            id = o.optString("id"),
            kind = o.optString("kind"),
            title = o.optString("title"),
            tagline = o.optString("tagline"),
            summary = o.optString("summary"),
            year = o.optInt("year"),
            durationMs = o.optLong("durationMs"),
            contentRating = o.optString("contentRating"),
            genres = stringList(o.optJSONArray("genres")),
            cast = stringList(o.optJSONArray("cast")),
            edition = o.optString("edition"),
            poster = optStr(o, "poster"),
            backdrop = optStr(o, "backdrop"),
            clearLogo = optStr(o, "clearLogo"),
            still = optStr(o, "still"),
            showId = optStr(o, "showId"),
            showTitle = optStr(o, "showTitle"),
            seasonNum = if (o.isNull("seasonNum")) null else o.optInt("seasonNum"),
            episodeNum = if (o.isNull("episodeNum")) null else o.optInt("episodeNum"),
            seasonCount = o.optInt("seasonCount"),
            versions = versions,
            chapters = parseChapters(o.optJSONArray("chapters")),
            markers = parseMarkers(o.optJSONArray("markers")),
            place = o.optJSONObject("place")?.let(::parsePlace) ?: Place(0, 0, false, false, "", "", 0),
            nextEpisode = o.optJSONObject("nextEpisode")?.let(::parseEpisode),
            seasons = seasons,
        )
    }

    fun episodes(showId: String, seasonNum: Int): List<Episode> {
        val arr = getJsonArray("/api/video/shows/${URLEncoder.encode(showId, "UTF-8")}/seasons/$seasonNum")
        return (0 until arr.length()).map { parseEpisode(arr.getJSONObject(it)) }
    }

    fun openPlayback(
        itemId: String,
        versionId: String? = null,
        audioStreamId: String? = null,
        subtitleStreamId: String? = null,
        quality: String = "original",
        startMs: Long = 0,
    ): Playback {
        val body = JSONObject().apply {
            if (versionId != null) put("versionId", versionId)
            if (audioStreamId != null) put("audioStreamId", audioStreamId)
            if (subtitleStreamId != null) put("subtitleStreamId", subtitleStreamId)
            put("quality", quality)
            put("startMs", startMs)
            put("caps", JSONObject().apply {
                put("platform", "android")
                put("containers", JSONArray(listOf("mkv", "mp4", "webm", "mov", "mpegts")))
                put("videoCodecs", JSONArray(listOf("h264", "hevc", "h265", "av1", "vp9")))
                put("audioCodecs", JSONArray(listOf("aac", "opus", "mp3", "flac", "ac3", "eac3", "dts", "dca", "truehd")))
                put("nativeSubtitles", JSONArray(listOf("srt", "vtt", "webvtt", "subrip", "ass", "ssa", "pgs", "hdmv_pgs_subtitle")))
            })
        }
        val path = "/api/video/items/${URLEncoder.encode(itemId, "UTF-8")}/play"
        val c = open(path, "POST", body.toString(), timeoutMs = 25_000)
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            val o = JSONObject(text)
            val infoObj = o.getJSONObject("playbackInfo")
            val info = PlaybackInfo(
                infoObj.optString("mode"), infoObj.optString("backend"), infoObj.optString("reason"),
                infoObj.optString("container"), infoObj.optString("videoCodec"), infoObj.optString("resolution"),
                infoObj.optString("hdr"), infoObj.optString("audioCodec"), infoObj.optInt("audioChannels", 2),
                infoObj.optString("subtitleMode"), infoObj.optInt("bitrateKbps"),
            )
            return Playback(
                sessionId = o.optString("sessionId"),
                itemId = o.optString("itemId"),
                mode = o.optString("mode"),
                streamUrl = o.optString("streamUrl"),
                mimeType = o.optString("mimeType"),
                versionId = o.optString("versionId"),
                partId = o.optString("partId"),
                durationMs = o.optLong("durationMs"),
                startMs = o.optLong("startMs"),
                audioTracks = parseTracks(o.optJSONArray("audioTracks")),
                subtitleTracks = parseTracks(o.optJSONArray("subtitleTracks")),
                selectedAudioId = optStr(o, "selectedAudioId"),
                selectedSubtitleId = optStr(o, "selectedSubtitleId"),
                chapters = parseChapters(o.optJSONArray("chapters")),
                markers = parseMarkers(o.optJSONArray("markers")),
                trickplayUrl = optStr(o, "trickplayUrl"),
                info = info,
                nextEpisode = o.optJSONObject("nextEpisode")?.let(::parseEpisode),
            )
        } finally { c.disconnect() }
    }

    fun heartbeat(sessionId: String, positionMs: Long, durationMs: Long, state: String) {
        val body = JSONObject().apply {
            put("positionMs", positionMs)
            put("durationMs", durationMs)
            put("state", state)
        }
        val path = "/api/video/sessions/${URLEncoder.encode(sessionId, "UTF-8")}/heartbeat"
        val c = open(path, "POST", body.toString(), timeoutMs = 8_000)
        try { c.responseCode } finally { c.disconnect() }
    }

    fun closeSession(sessionId: String) {
        val path = "/api/video/sessions/${URLEncoder.encode(sessionId, "UTF-8")}"
        val c = open(path, "DELETE", timeoutMs = 6_000)
        try { c.responseCode } finally { c.disconnect() }
    }

    fun savePosition(itemId: String, positionMs: Long, durationMs: Long, baseMs: Long? = null): SaveResult {
        val q = if (baseMs != null && baseMs > 0) "?base=$baseMs" else ""
        val path = "/api/video/items/${URLEncoder.encode(itemId, "UTF-8")}/position$q"
        val body = JSONObject().apply {
            put("positionMs", positionMs)
            put("durationMs", durationMs)
            put("device", deviceId)
            put("name", Build.MODEL.orEmpty())
        }
        val c = open(path, "PUT", body.toString(), timeoutMs = 10_000)
        try {
            val (code, text) = readBody(c, path)
            if (code == 409) {
                val p = JSONObject(text).getJSONObject("place")
                return SaveResult.Conflict(parsePlace(p))
            }
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return SaveResult.Saved(parsePlace(JSONObject(text)))
        } finally { c.disconnect() }
    }

    fun setWatched(itemId: String, watched: Boolean): Place {
        val path = "/api/video/items/${URLEncoder.encode(itemId, "UTF-8")}/watched"
        val c = open(path, "PUT", JSONObject().put("watched", watched).toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return parsePlace(JSONObject(text))
        } finally { c.disconnect() }
    }

    fun prefs(): UserPrefs {
        val o = getJson("/api/video/prefs")
        return UserPrefs(
            spoilerBlur = o.optBoolean("spoilerBlur", true),
            autoSkipIntro = o.optBoolean("autoSkipIntro", false),
            autoNextEpisode = o.optBoolean("autoNextEpisode", true),
            homeRows = stringList(o.optJSONArray("homeRows")),
        )
    }

    fun savePrefs(p: UserPrefs): UserPrefs {
        val body = JSONObject().apply {
            put("spoilerBlur", p.spoilerBlur)
            put("autoSkipIntro", p.autoSkipIntro)
            put("autoNextEpisode", p.autoNextEpisode)
            put("homeRows", JSONArray(p.homeRows))
        }
        val c = open("/api/video/prefs", "PUT", body.toString())
        try {
            val (code, text) = readBody(c, "/api/video/prefs")
            if (code !in 200..299) throw ServerRefusal.of(code, "/api/video/prefs", text)
            val o = JSONObject(text)
            return UserPrefs(
                spoilerBlur = o.optBoolean("spoilerBlur", true),
                autoSkipIntro = o.optBoolean("autoSkipIntro", false),
                autoNextEpisode = o.optBoolean("autoNextEpisode", true),
                homeRows = stringList(o.optJSONArray("homeRows")),
            )
        } finally { c.disconnect() }
    }

    fun downloadArtwork(artPath: String, widthPx: Int, dest: File): Boolean {
        val sep = if ('?' in artPath) '&' else '?'
        val c = open("$artPath${sep}w=${widthPx.coerceIn(160, 1280)}", timeoutMs = 15_000)
        try {
            if (c.responseCode != 200) return false
            dest.parentFile?.mkdirs()
            val part = File(dest.path + ".part")
            c.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            return part.length() > 0 && part.renameTo(dest)
        } finally { c.disconnect() }
    }

    private fun optStr(o: JSONObject, k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() }
    private fun stringList(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }

    private fun parseContinue(o: JSONObject) = ContinueCard(
        kind = o.optString("kind"), id = o.optString("id"), showId = optStr(o, "showId"),
        title = o.optString("title"), subtitle = o.optString("subtitle"), badge = o.optString("badge"),
        artwork = optStr(o, "artwork"), positionMs = o.optLong("positionMs"), durationMs = o.optLong("durationMs"),
        percent = o.optInt("percent"), remainingMs = o.optLong("remainingMs"), updated = o.optLong("updated"),
    )

    private fun parseSummaries(arr: JSONArray?): List<Summary> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Summary(
                id = o.optString("id"), kind = o.optString("kind"), title = o.optString("title"),
                subtitle = o.optString("subtitle"), year = o.optInt("year"), durationMs = o.optLong("durationMs"),
                badge = o.optString("badge"), poster = optStr(o, "poster"), backdrop = optStr(o, "backdrop"),
                still = optStr(o, "still"), showId = optStr(o, "showId"), showTitle = optStr(o, "showTitle"),
                watched = o.optBoolean("watched"), positionMs = o.optLong("positionMs"), percent = o.optInt("percent"),
            )
        }
    }

    private fun parseCollection(o: JSONObject) = Collection(
        o.optString("id"), o.optString("title"), o.optInt("count"),
        optStr(o, "poster"), optStr(o, "backdrop"), o.optString("summary"),
    )

    private fun parseTracks(arr: JSONArray?): List<Track> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map {
            val t = arr.getJSONObject(it)
            Track(
                t.optString("id"), t.optString("kind"), t.optString("codec"), t.optString("title"),
                t.optString("language"), t.optString("hdr"), t.optInt("channels"),
                t.optBoolean("isDefault"), t.optBoolean("isForced"), optStr(t, "externalUrl"),
            )
        }
    }

    private fun parseChapters(arr: JSONArray?): List<Chapter> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map {
            val c = arr.getJSONObject(it)
            Chapter(c.optString("title"), c.optLong("startMs"), c.optLong("endMs"))
        }
    }

    private fun parseMarkers(arr: JSONArray?): List<Marker> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map {
            val m = arr.getJSONObject(it)
            Marker(m.optString("type"), m.optLong("startMs"), m.optLong("endMs"), m.optBoolean("final"))
        }
    }

    private fun parsePlace(o: JSONObject) = Place(
        o.optLong("positionMs"), o.optLong("durationMs"), o.optBoolean("finished"),
        o.optBoolean("watched"), o.optString("device"), o.optString("deviceName"), o.optLong("updated"),
    )

    private fun parseEpisode(o: JSONObject) = Episode(
        id = o.optString("id"), showId = o.optString("showId"), showTitle = o.optString("showTitle"),
        seasonNum = o.optInt("seasonNum"), episodeNum = o.optInt("episodeNum"), title = o.optString("title"),
        summary = o.optString("summary"), durationMs = o.optLong("durationMs"), still = optStr(o, "still"),
        badge = o.optString("badge"), watched = o.optBoolean("watched"), positionMs = o.optLong("positionMs"),
        percent = o.optInt("percent"),
    )
}

/** Process-wide lightweight store for video capability, preferences and subsampled artwork disk cache. */
class VideoStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("unison-video", 0)
    @Volatile var enabled: Boolean = prefs.getBoolean("enabled", false)
        private set
    @Volatile var backend: String = prefs.getString("backend", "").orEmpty()
        private set
    @Volatile var userPrefs: VideoClient.UserPrefs = VideoClient.UserPrefs(
        spoilerBlur = prefs.getBoolean("spoilerBlur", true),
        autoSkipIntro = prefs.getBoolean("autoSkipIntro", false),
        autoNextEpisode = prefs.getBoolean("autoNextEpisode", true),
        homeRows = prefs.getString("homeRows", "").orEmpty().split(',').filter { it.isNotBlank() },
    )

    fun client(state: ReadingState): VideoClient? =
        state.serverUrl.takeIf { it.isNotBlank() && state.serverToken.isNotBlank() }?.let { VideoClient(it, state.serverToken, state.deviceId) }

    fun refresh(state: ReadingState): Boolean {
        val c = client(state) ?: return false
        val st = runCatching { c.status() }.getOrNull() ?: return false
        val changed = st.enabled != enabled || st.backend != backend
        enabled = st.enabled
        backend = st.backend
        prefs.edit().putBoolean("enabled", enabled).putString("backend", backend).apply()
        if (enabled) {
            runCatching { c.prefs() }.getOrNull()?.let { up ->
                userPrefs = up
                prefs.edit()
                    .putBoolean("spoilerBlur", up.spoilerBlur)
                    .putBoolean("autoSkipIntro", up.autoSkipIntro)
                    .putBoolean("autoNextEpisode", up.autoNextEpisode)
                    .putString("homeRows", up.homeRows.joinToString(","))
                    .apply()
            }
        }
        return changed
    }

    fun updateUserPrefs(up: VideoClient.UserPrefs) {
        userPrefs = up
        prefs.edit()
            .putBoolean("spoilerBlur", up.spoilerBlur)
            .putBoolean("autoSkipIntro", up.autoSkipIntro)
            .putBoolean("autoNextEpisode", up.autoNextEpisode)
            .putString("homeRows", up.homeRows.joinToString(","))
            .apply()
    }

    fun artFile(artPath: String, widthPx: Int): File {
        val key = artPath.hashCode().toUInt().toString(16) + "_$widthPx"
        return File(context.cacheDir, "video-art/$key.jpg")
    }

    fun loadArtBitmap(state: ReadingState, artPath: String, widthPx: Int): Bitmap? {
        val f = artFile(artPath, widthPx)
        if (!f.isFile || f.length() == 0L) {
            val c = client(state) ?: return null
            runCatching { c.downloadArtwork(artPath, widthPx, f) }
        }
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { coverBitmap(f.path, widthPx) }.getOrNull()
    }

    fun forget() {
        enabled = false
        backend = ""
        prefs.edit().clear().commit()
    }

    companion object {
        @Volatile private var instance: VideoStore? = null
        fun of(context: Context): VideoStore = instance ?: synchronized(this) {
            instance ?: VideoStore(context.applicationContext).also { instance = it }
        }
    }
}
