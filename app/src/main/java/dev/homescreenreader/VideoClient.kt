package dev.homescreenreader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** HTTP client and lightweight process-wide store for Unison's `/api/video/` routes. */
class VideoClient(baseUrl: String, val token: String, val deviceId: String, internal val current: () -> Boolean = { true }) {
    val base = ServerClient.normalize(baseUrl)

    companion object {
        // Cache the probe, not a JSONObject: each request owns its mutable JSON arrays.
        private data class DecoderCaps(val video: List<String>, val audio: List<String>)
        private val decoderCaps: DecoderCaps by lazy {
            val decoders = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot { it.isEncoder }
            }.getOrDefault(emptyList())
            fun supports(mime: String, vararg profiles: Int): Boolean = decoders.any { decoder ->
                decoder.supportedTypes.any { it.equals(mime, ignoreCase = true) } && runCatching {
                    val caps = decoder.getCapabilitiesForType(mime)
                    profiles.isEmpty() || caps.profileLevels.any { it.profile in profiles }
                }.getOrDefault(false)
            }
            val video = mutableListOf<String>()
            if (supports("video/avc")) video += "h264"
            if (supports("video/hevc", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)) video += "hevc"
            if (supports("video/hevc", MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)) video += "hevc10"
            if (supports("video/av01", MediaCodecInfo.CodecProfileLevel.AV1ProfileMain8)) video += "av1"
            if (supports("video/av01", MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
                    MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10,
                    MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus)) video += "av1-10"
            val audio = listOf(
                "aac" to "audio/mp4a-latm", "mp3" to "audio/mpeg", "opus" to "audio/opus",
                "vorbis" to "audio/vorbis", "flac" to "audio/flac", "ac3" to "audio/ac3",
                "eac3" to "audio/eac3", "dts" to "audio/vnd.dts", "dca" to "audio/vnd.dts",
                "truehd" to "audio/true-hd",
            ).filter { (_, mime) -> supports(mime) }.map { it.first }
            DecoderCaps(video, audio)
        }
    }

    data class LibraryInfo(val id: String, val title: String, val kind: String, val count: Int)
    data class Status(val enabled: Boolean, val backend: String, val libraries: List<LibraryInfo>, val acquisition: Boolean = false)
    data class Discovery(
        val kind: String, val tmdb: String, val title: String, val year: Int, val overview: String,
        val poster: String?, val backdrop: String?, val status: String, val progress: Int, val playId: String,
        val genres: List<String> = emptyList(), val score: Double = 0.0, val rating: String = "",
        val saved: Boolean = false, val following: Boolean = false, val seasons: List<Int> = emptyList(),
        val requestId: String = "",
        val digitalDate: String = "",
    )
    data class DiscoverySeason(val number: Int, val episodeCount: Int, val year: Int, val owned: Boolean, val requested: Boolean)
    data class DiscoveryCast(val name: String, val role: String, val photo: String?)
    data class DiscoveryDetail(val card: Discovery, val cast: List<DiscoveryCast>, val directors: List<String>,
                               val trailer: String?, val seasons: List<DiscoverySeason>, val release: String,
                               val runtime: Int, val similar: List<Discovery>)
    data class DiscoveryNotification(val id: String, val text: String, val card: Discovery, val read: Boolean)
    data class DiscoveryPermissions(
        val movies: Boolean = true,
        val shows: Boolean = true,
        val seasons: Boolean = true,
        val fourK: Boolean = false,
        val approve: Boolean = false,
        val weekly: Int = -1,
        val used: Int = 0,
    )
    data class DiscoveryActivity(
        val admin: Boolean, val saved: List<Discovery>, val fresh: List<Discovery>,
        val following: List<Discovery>, val notifications: List<DiscoveryNotification>,
        val permissions: DiscoveryPermissions = DiscoveryPermissions(),
    )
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
        val summary: String = "",
        val genres: List<String> = emptyList(),
        val rating: String = "",
        val resumeId: String? = null,
        val resumeMs: Long = 0L,
        val resumeLabel: String = "",
        val seasonNum: Int? = null,
        val episodeNum: Int? = null,
    )
    data class Browse(val profileName: String, val featured: List<Summary>, val rails: List<HomeRail>,
                      val myList: List<Summary>, val continueWatching: List<Summary>, val genres: List<String>,
                      val profile: Profile? = null, val nextUp: List<Summary> = emptyList(), val dismissed: List<String> = emptyList())
    data class Profile(val profileName: String, val subtitleMode: String = "off", val subtitleLanguage: String = "en",
                       val spoilerBlur: Boolean = true, val autoSkipIntro: Boolean = false, val autoNextEpisode: Boolean = true,
                       val favoriteGenres: List<String> = emptyList(), val hideWatched: Boolean = false, val genres: List<String> = emptyList(),
                       val avatar: String = "teal", val homeRows: List<String> = emptyList(), val audioLanguage: String = "",
                       val quality: String = "original", val autoSkipRecap: Boolean = false,
                       val subtitleFont: String = "sans", val subtitleSize: Int = 100, val subtitleColor: String = "white",
                       val subtitleBackground: String = "shadow", val subtitlePosition: String = "bottom",
                       val countdownSeconds: Int = 8, val stillWatchingAfter: Int = 0)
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
    data class MarkerStatus(val markers: List<Marker>, val pending: Boolean)
    data class TrickplayCue(val index: Int, val startMs: Long, val endMs: Long)
    data class TrickplayManifest(val cues: List<TrickplayCue>)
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
    data class Diagnostics(
        val engine: String, val rendition: String, val adaptive: Boolean, val bitrateKbps: Int,
        val segmentMs: Int, val speedX: Double, val switches: Int, val fallbacks: Int,
        val gpuEncodePct: Int, val gpuDecodePct: Int, val gpuMemoryMiB: Int, val gpuTotalMiB: Int,
        val gpuTempC: Int,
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
        val quality: String = "original", val autoSkipRecap: Boolean = false,
        val subtitleFont: String = "sans", val subtitleSize: Int = 100, val subtitleColor: String = "white",
        val subtitleBackground: String = "shadow", val subtitlePosition: String = "bottom",
        val countdownSeconds: Int = 8, val stillWatchingAfter: Int = 0,
    )
    sealed class SaveResult {
        class Saved(val place: Place) : SaveResult()
        class Conflict(val remote: Place) : SaveResult()
    }

    private fun open(path: String, method: String = "GET", body: String? = null, timeoutMs: Int = 15_000): HttpURLConnection {
        check(current()) { "Profile changed" }
        val full = if (path.startsWith("http://") || path.startsWith("https://")) path else "$base$path"
        val c = (URL(full).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            if (path.startsWith("/api/household")) { useCaches = false; instanceFollowRedirects = false }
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

    /** Only the active session's relative, traversal-free endpoint may receive credentials. */
    fun previewTrickplayPath(path: String, sessionId: String): String? {
        if (!Regex("[A-Za-z0-9_-]+").matches(sessionId)) return null
        return path.takeIf { it == "/api/video/sessions/$sessionId/timeline" }
    }

    private fun previewBytes(path: String, limit: Int, connection: (HttpURLConnection?) -> Unit): ByteArray {
        val c = open(path, timeoutMs = 5_000)
        c.connectTimeout = 5_000
        c.instanceFollowRedirects = false
        try {
            connection(c)
            check(c.responseCode == 200) { "Preview unavailable" }
            check(c.contentLengthLong <= limit) { "Preview too large" }
            return c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(out.size() + count <= limit) { "Preview too large" }
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
        } finally { c.disconnect(); connection(null) }
    }

    fun trickplayManifest(path: String, sessionId: String, connection: (HttpURLConnection?) -> Unit): TrickplayManifest {
        require(previewTrickplayPath(path, sessionId) == path)
        val o = JSONObject(previewBytes(path, 512 * 1024, connection).toString(Charsets.UTF_8))
        val arr = o.getJSONArray("cues")
        check(arr.length() <= 10_000 && o.optInt("count", arr.length()) == arr.length())
        val cues = (0 until arr.length()).map { i ->
            val c = arr.getJSONObject(i)
            TrickplayCue(c.getInt("index"), c.getLong("startMs"), c.getLong("endMs"))
        }.filter { it.index >= 0 && it.startMs >= 0 && it.endMs > it.startMs }.sortedBy { it.startMs }
        return TrickplayManifest(cues)
    }

    fun trickplayBitmap(path: String, sessionId: String, index: Int, connection: (HttpURLConnection?) -> Unit): Bitmap? {
        require(previewTrickplayPath(path, sessionId) == path && index >= 0)
        val bytes = previewBytes("$path/$index", 1024 * 1024, connection)
        check(bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte())
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        check(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048 && bounds.outWidth.toLong() * bounds.outHeight <= 2_097_152)
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    fun sessionMarkers(sessionId: String): MarkerStatus {
        val path = "/api/video/sessions/${URLEncoder.encode(sessionId, "UTF-8")}/markers"
        val bytes = previewBytes(path, 256 * 1024) {}
        val o = JSONObject(bytes.toString(Charsets.UTF_8))
        return MarkerStatus(parseMarkers(o.optJSONArray("markers")).filter { it.startMs >= 0 && it.endMs > it.startMs }, o.optBoolean("pending", false))
    }

    /** Preview subtitle URLs must stay on this server before receiving our bearer token. */
    fun previewSubtitlePath(externalUrl: String): String? = runCatching {
        val origin = URL(base)
        val url = URL(absoluteUrl(externalUrl))
        if (url.protocol != origin.protocol || url.host != origin.host || url.port != origin.port ||
            !Regex("/api/video/sessions/[^/]+/subs/[^/]+/(full|window)\\.vtt").matches(url.path)) null
        else url.path
    }.getOrNull()

    fun subtitleWindow(path: String, atSeconds: Long, connection: (HttpURLConnection?) -> Unit): String {
        require(previewSubtitlePath(path) == path && path.endsWith("/window.vtt"))
        val at = atSeconds.coerceAtLeast(0L) / 60L * 60L
        val c = open("$path?at=$at", timeoutMs = 19_000)
        // Do not forward credentials through redirects or accept unbounded subtitle responses.
        c.instanceFollowRedirects = false
        connection(c)
        try {
            check(c.responseCode == 200) { "Subtitle window unavailable" }
            val bytes = c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(out.size() + count <= 512 * 1024) { "Subtitle window too large" }
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            return bytes.toString(Charsets.UTF_8)
        } finally { c.disconnect(); connection(null) }
    }

    data class Viewer(val id: Long, val name: String, val locked: Boolean)
    data class Household(
        val activeId: Long,
        val remember: Boolean,
        val profiles: List<Viewer>,
        val accountId: Long = 0L,
        val admin: Boolean = false,
        val ownAccount: Boolean = true,
    )

    fun household(): Household? {
        val c = open("/api/household")
        val view = try {
            val (code, text) = readBody(c, "/api/household")
            if (code == 404) return null // Legacy preview with account-only profiles.
            if (code !in 200..299) throw ServerRefusal.of(code, "/api/household", text)
            JSONObject(text)
        } finally { c.disconnect() }
        val profiles = view.getJSONArray("profiles")
        return Household(
            activeId = view.getLong("activeId"),
            remember = view.optBoolean("remember"),
            profiles = List(profiles.length()) { index ->
                val row = profiles.getJSONObject(index)
                Viewer(row.getLong("id"), row.getString("name"), row.getBoolean("locked"))
            },
            accountId = view.optLong("accountId", 0L),
            admin = view.optBoolean("admin", false),
            ownAccount = view.optBoolean("ownAccount", true),
        )
    }

    fun selectViewer(id: Long, pin: String = "", remember: Boolean = false): Boolean {
        val body = JSONObject().put("id", id).put("pin", pin).put("remember", remember)
        val c = open("/api/household/select", "POST", body.toString())
        return try {
            c.responseCode in 200..299 && c.inputStream.bufferedReader().use {
                JSONObject(it.readText()).getLong("activeId") == id
            }
        } finally { c.disconnect() }
    }

    fun status(): Status {
        val o = getJson("/api/video")
        val libs = ArrayList<LibraryInfo>()
        o.optJSONArray("libraries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val l = arr.getJSONObject(i)
                libs.add(LibraryInfo(l.optString("id"), l.optString("title"), l.optString("kind"), l.optInt("count")))
            }
        }
        return Status(o.optBoolean("enabled", false), o.optString("backend"), libs, o.optBoolean("acquisition", false))
    }

    private fun discovery(o: JSONObject): Discovery {
        // Artwork uses the authenticated server client. Only accept local API paths.
        fun art(key: String) = optStr(o, key)?.takeIf { it.startsWith("/api/") }
        return Discovery(
            o.getString("kind"), o.getString("tmdb"), o.getString("title"), o.optInt("year"),
            optStr(o, "overview").orEmpty(), art("poster"), art("backdrop"), o.getString("status"),
            o.optInt("progress", -1).coerceIn(-1, 100), optStr(o, "playId").orEmpty(),
            stringList(o.optJSONArray("genres")), o.optDouble("score", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 10.0) ?: 0.0,
            o.optString("rating"), o.optBoolean("saved"), o.optBoolean("following"),
            o.optJSONArray("seasons")?.let { arr -> (0 until arr.length()).map { arr.optInt(it) }.filter { it >= 0 } }.orEmpty(),
            o.optString("requestId"),
        )
    }

    fun browse(kind: String, row: String, query: String): List<Discovery> {
        val search = if (query.isBlank()) "" else "&q=${URLEncoder.encode(query, "UTF-8")}"
        return discoveryItems("/api/video/acquisition/browse?kind=$kind&row=$row$search")
    }

    fun myRequests() = discoveryItems("/api/video/acquisition/requests")

    private fun discoveryItems(path: String): List<Discovery> {
        val items = getJson(path).getJSONArray("items")
        return (0 until items.length()).map { discovery(items.getJSONObject(it)) }
    }

    fun universalSearch(query: String, kind: String = "all") = discoveryItems(
        "/api/video/acquisition/universal?q=${URLEncoder.encode(query, "UTF-8")}&kind=${URLEncoder.encode(kind, "UTF-8")}")

    private fun discoveryList(arr: JSONArray?): List<Discovery> = arr?.let {
        (0 until it.length()).map { index -> discovery(it.getJSONObject(index)) }
    }.orEmpty()

    // The gateway only supplies IDs and dates. Resolve each title through the normal
    // authenticated profile endpoint so ratings, request history and local ownership apply.
    fun recentDigital(active: () -> Boolean): List<Discovery> {
        val feed = getJson("/api/video/acquisition/digital")
        require(feed.getString("region") == "US")
        val today = java.time.LocalDate.now(java.time.ZoneId.of(feed.optString("zone",TimeZone.getDefault().id)))
        val updated = java.time.LocalDate.parse(feed.getString("asOf"))
        require(!updated.isAfter(today) && !updated.isBefore(today.minusDays(3)))
        val limits = getJson("/api/video/acquisition/activity").getJSONObject("permissions")
        val weekly = limits.optInt("weekly",-1)
        if (!limits.optBoolean("movies") || (weekly >= 0 && limits.optInt("used") >= weekly)) return emptyList()
        val rows = feed.getJSONArray("items")
        val candidates = (0 until minOf(rows.length(),100)).mapNotNull { i ->
            val entry = rows.optJSONObject(i) ?: return@mapNotNull null
            val id = entry.optLong("id")
            val date = runCatching { java.time.LocalDate.parse(entry.getString("digital")) }.getOrNull()
                ?: return@mapNotNull null
            if (id <= 0 || date.isAfter(today) || !date.isAfter(today.minusDays(90))) null else id to date
        }.sortedByDescending { it.second }.distinctBy { it.first }
        val result = mutableListOf<Discovery>()
        for ((id,date) in candidates.take(30)) {
            if (!active() || !current() || result.size == 16) break
            val item = runCatching {
                discovery(getJson("/api/video/acquisition/details/movie/$id").getJSONObject("card"))
            }.getOrNull() ?: continue
            if (item.kind != "movie" || item.tmdb != id.toString() || item.playId.isNotBlank() ||
                item.requestId.isNotBlank() || item.status != "missing") continue
            result.add(item.copy(digitalDate = date.toString()))
        }
        return result
    }

    fun relatedDiscovery(kind: String, id: String): List<Discovery> {
        require(kind in setOf("movie","show") && id.matches(Regex("[0-9]+")))
        val response = getJson("/api/video/acquisition/details/$kind/$id")
        return discoveryList(response.optJSONArray("similar"))
    }

    fun discoveryDetail(item: Discovery): DiscoveryDetail {
        val o = getJson("/api/video/acquisition/details/${URLEncoder.encode(item.kind, "UTF-8")}/${URLEncoder.encode(item.tmdb, "UTF-8")}")
        val cast = o.optJSONArray("cast")
        val seasons = o.optJSONArray("seasons")
        return DiscoveryDetail(discovery(o.getJSONObject("card")), cast?.let { arr -> (0 until arr.length()).map {
            val c = arr.getJSONObject(it); DiscoveryCast(c.optString("name"), c.optString("role"), optStr(c, "photo"))
        } }.orEmpty(), stringList(o.optJSONArray("directors")), optStr(o, "trailer"), seasons?.let { arr ->
            (0 until arr.length()).map { val season = arr.getJSONObject(it)
                DiscoverySeason(season.optInt("number"), season.optInt("episodeCount"), season.optInt("year"),
                    season.optBoolean("owned"), season.optBoolean("requested")) }
        }.orEmpty(), o.optString("release"), o.optInt("runtime"), discoveryList(o.optJSONArray("similar")))
    }

    fun discoveryActivity(): DiscoveryActivity {
        val o = getJson("/api/video/acquisition/activity")
        val notifications = o.optJSONArray("notifications")
        val perms = o.optJSONObject("permissions")?.let { p ->
            DiscoveryPermissions(
                movies = p.optBoolean("movies", true),
                shows = p.optBoolean("shows", true),
                seasons = p.optBoolean("seasons", true),
                fourK = p.optBoolean("fourK", false),
                approve = p.optBoolean("approve", false),
                weekly = p.optInt("weekly", -1),
                used = p.optInt("used", 0),
            )
        } ?: DiscoveryPermissions()
        return DiscoveryActivity(o.optBoolean("admin"), discoveryList(o.optJSONArray("saved")),
            discoveryList(o.optJSONArray("fresh")), discoveryList(o.optJSONArray("following")), notifications?.let { arr ->
                (0 until arr.length()).map { val n = arr.getJSONObject(it)
                    DiscoveryNotification(n.getString("id"), n.optString("text"), discovery(n.getJSONObject("card")), n.optBoolean("read")) }
            }.orEmpty(), perms)
    }

    private fun acquisitionWrite(path: String, method: String, body: JSONObject): JSONObject {
        val c = open("/api/video/acquisition/$path", method, body.toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally { c.disconnect() }
    }

    fun discoveryInterest(item: Discovery, saved: Boolean? = null, following: Boolean? = null): Discovery {
        val body = JSONObject().put("kind", item.kind).put("tmdb", item.tmdb)
        saved?.let { body.put("saved", it) }; following?.let { body.put("following", it) }
        return discovery(acquisitionWrite("interest", "PUT", body))
    }

    fun readDiscoveryNotification(id: String) {
        acquisitionWrite("notifications/${URLEncoder.encode(id, "UTF-8")}", "PUT", JSONObject())
    }

    fun requestTitle(item: Discovery, seasons: List<Int> = emptyList()): Discovery {
        val path = "/api/video/acquisition/requests"
        val body = JSONObject().put("kind", item.kind).put("tmdb", item.tmdb).put("seasons", JSONArray(seasons))
        val c = open(path, "POST", body.toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return discovery(JSONObject(text))
        } finally { c.disconnect() }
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

    fun theaterBrowse(): Browse {
        val o = getJson("/api/video/browse")
        val rails = o.optJSONArray("rails") ?: JSONArray()
        return Browse(o.optString("profileName"), parseSummaries(o.optJSONArray("featured")),
            (0 until rails.length()).map { i -> rails.getJSONObject(i).let { r ->
                HomeRail(r.optString("id"), r.optString("title"), r.optString("kind"), parseSummaries(r.optJSONArray("items")))
            } }, parseSummaries(o.optJSONArray("myList")), parseSummaries(o.optJSONArray("continueWatching")), stringList(o.optJSONArray("genres")),
            o.optJSONObject("profile")?.let(::parseProfile), parseSummaries(o.optJSONArray("nextUp")), stringList(o.optJSONArray("dismissed")))
    }

    data class CastMember(val name: String, val role: String, val photo: String?)
    data class Cinema(val cast: List<CastMember>, val directors: List<String>, val rating: String, val trailer: String?,
                      val collection: String, val related: List<Summary>, val franchise: List<Summary>, val next: Summary?,
                      val summary: String, val genres: List<String>, val dismissed: Boolean)

    fun cinema(itemId: String): Cinema {
        val o = getJson("/api/video/cinema/${URLEncoder.encode(itemId, "UTF-8")}")
        val cast = o.optJSONArray("cast") ?: JSONArray()
        return Cinema((0 until cast.length()).map { cast.getJSONObject(it).let { c ->
            CastMember(c.optString("name"), c.optString("role"), optStr(c, "photo")?.takeIf { it.startsWith("/api/") })
        } }, stringList(o.optJSONArray("directors")), o.optString("rating"), optStr(o, "trailer"),
            o.optString("collection"), parseSummaries(o.optJSONArray("related")), parseSummaries(o.optJSONArray("franchise")),
            o.optJSONObject("next")?.let { parseSummaries(JSONArray().put(it)).firstOrNull() },
            o.optString("summary"), stringList(o.optJSONArray("genres")), o.optBoolean("dismissed"))
    }

    fun setDismissed(itemId: String, dismissed: Boolean) {
        val path = "/api/video/dismissed/${URLEncoder.encode(itemId, "UTF-8")}"
        val c = open(path, "PUT", JSONObject().put("dismissed", dismissed).toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
        } finally { c.disconnect() }
    }

    fun setMyList(itemId: String, saved: Boolean): Boolean {
        val path = "/api/video/my-list/${URLEncoder.encode(itemId, "UTF-8")}"
        val c = open(path, "PUT", JSONObject().put("saved", saved).toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return JSONObject(text).getBoolean("saved")
        } finally { c.disconnect() }
    }

    private fun parseProfile(o: JSONObject) = Profile(o.optString("profileName"), o.optString("subtitleMode", "off"),
        o.optString("subtitleLanguage", "en"), o.optBoolean("spoilerBlur", true), o.optBoolean("autoSkipIntro", false),
        o.optBoolean("autoNextEpisode", true), stringList(o.optJSONArray("favoriteGenres")), o.optBoolean("hideWatched", false), stringList(o.optJSONArray("genres")),
        avatar = o.optString("avatar", "teal"), homeRows = stringList(o.optJSONArray("homeRows")),
        audioLanguage = o.optString("audioLanguage"), quality = o.optString("quality", "original"),
        autoSkipRecap = o.optBoolean("autoSkipRecap"), subtitleFont = o.optString("subtitleFont", "sans"),
        subtitleSize = o.optInt("subtitleSize", 100).coerceIn(75, 175), subtitleColor = o.optString("subtitleColor", "white"),
        subtitleBackground = o.optString("subtitleBackground", "shadow"), subtitlePosition = o.optString("subtitlePosition", "bottom"),
        countdownSeconds = o.optInt("countdownSeconds", 8).coerceIn(3, 30), stillWatchingAfter = o.optInt("stillWatchingAfter", 0))

    fun profile(): Profile = parseProfile(getJson("/api/video/profile"))

    fun saveProfile(body: JSONObject): Profile {
        val path = "/api/video/profile"
        val c = open(path, "PUT", body.toString())
        try {
            val (code, text) = readBody(c, path)
            if (code !in 200..299) throw ServerRefusal.of(code, path, text)
            return parseProfile(JSONObject(text))
        } finally { c.disconnect() }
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
                put("containers", JSONArray(listOf("mp4", "mkv")))
                put("videoCodecs", JSONArray(decoderCaps.video))
                put("audioCodecs", JSONArray(decoderCaps.audio))
                // A decoder's channel count does not verify the device's output route.
                put("maxAudioChannels", 2)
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

    fun diagnostics(sessionId: String): Diagnostics {
        val o = getJson("/api/video/sessions/${URLEncoder.encode(sessionId, "UTF-8")}/diagnostics")
        return Diagnostics(o.optString("engine"), o.optString("rendition"), o.optBoolean("adaptive"),
            o.optInt("bitrateKbps", -1), o.optInt("segmentMs", -1), o.optDouble("speedX", -1.0),
            o.optInt("switches"), o.optInt("fallbacks"), o.optInt("gpuEncodePct", -1),
            o.optInt("gpuDecodePct", -1), o.optInt("gpuMemoryMiB", -1), o.optInt("gpuTotalMiB", -1),
            o.optInt("gpuTempC", -1))
    }

    fun closeSession(sessionId: String) {
        val path = "/api/video/sessions/${URLEncoder.encode(sessionId, "UTF-8")}"
        val c = open(path, "DELETE", timeoutMs = 6_000)
        try { c.responseCode } finally { c.disconnect() }
    }

    fun savePosition(itemId: String, positionMs: Long, durationMs: Long, baseMs: Long? = null, finished: Boolean? = null): SaveResult {
        val q = PositionQuery.baseQuery(baseMs)
        val path = "/api/video/items/${URLEncoder.encode(itemId, "UTF-8")}/position$q"
        val body = JSONObject().apply {
            put("positionMs", positionMs)
            put("durationMs", durationMs)
            if (finished != null) put("finished", finished)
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
                summary = o.optString("summary"), genres = stringList(o.optJSONArray("genres")),
                seasonNum = if (o.isNull("seasonNum")) null else o.optInt("seasonNum"),
                episodeNum = if (o.isNull("episodeNum")) null else o.optInt("episodeNum"),
                rating = o.optString("rating"), resumeId = optStr(o, "resumeId"), resumeMs = o.optLong("resumeMs"), resumeLabel = o.optString("resumeLabel"),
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
    @Volatile var userPrefs: VideoClient.UserPrefs = VideoClient.UserPrefs()
        private set
    @Volatile private var account = ""
    @Volatile private var generation = 0L

    private val selectionLock = Any()
    @Volatile private var checkedSelection = false
    val hasCheckedSelection: Boolean get() = checkedSelection

    // Only the first preview request of the process resets a temporary device choice.
    fun household(c: VideoClient, onBeforeLock: (() -> Unit)? = null): VideoClient.Household? = synchronized(selectionLock) {
        val view = c.household()
        if (!checkedSelection && view != null && view.activeId != 0L && !view.remember && (view.profiles.size > 1 || view.profiles.any { it.locked })) {
            onBeforeLock?.invoke()
            check(c.selectViewer(0))
            userPrefs = VideoClient.UserPrefs()
            checkedSelection = true
            view.copy(activeId = 0L)
        } else {
            checkedSelection = true
            view
        }
    }

    @Synchronized fun clearProfile(client: VideoClient) {
        if (!isCurrent(client)) return
        generation++
        userPrefs = VideoClient.UserPrefs()
    }

    // Paired devices retain their scoped video session on the unified service.
    // Only the enrolled Reader account can use this installation's private link.
    private val link by lazy { context.getSharedPreferences("household-link", Context.MODE_PRIVATE) }

    /** Clears and revokes any paired `household-link` token on both Phone and Fire TV. Returns true if one was cleared. */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun unlinkHousehold(deviceId: String): Boolean {
        val old = link.getString("session", null)
        val endpoint = link.getString("endpoint", null).orEmpty()
            .ifBlank { if (BuildConfig.TV_BUILD) TV_GATEWAY else BuildConfig.PHONE_GATEWAY }
        val hadLink = !old.isNullOrBlank() || link.all.isNotEmpty()
        if (hadLink) {
            link.edit().clear().commit()
            synchronized(this) {
                generation++
                account = ""
                checkedSelection = false
                userPrefs = VideoClient.UserPrefs()
            }
        }
        if (!old.isNullOrBlank() && endpoint.isNotBlank()) {
            kotlin.concurrent.thread {
                runCatching { ServerClient(endpoint, old, deviceId).signOutDevice(old.take(8)) }
            }
        }
        return hadLink
    }

    /**
     * Handles a Theater 401 response: if `client` was using a paired `household-link` token, clears and revokes it
     * so Phone falls back to `unifiedPhone(state)` and Fire TV prompts to reconnect. Returns true if a paired link
     * was cleared.
     */
    fun handleUnauthorized(state: ReadingState, client: VideoClient): Boolean {
        val pairedToken = link.getString("session", null)
        if (!pairedToken.isNullOrBlank() && client.token == pairedToken) {
            unlinkHousehold(state.deviceId)
            return true
        }
        return false
    }
    private fun linked(state: ReadingState): Boolean =
        BuildConfig.HOUSEHOLD_LINK && state.serverToken.isNotBlank() && state.serverUrl.isNotBlank() &&
            state.serverUser.isNotBlank() && state.serverUser.equals(link.getString("username", null), ignoreCase = true) &&
            link.getString("session", null)?.length == 64 &&
            link.getString("origin", null) == state.serverUrl

    // A different phone login uses its own Reader session at the canonical HTTPS
    // origin. Never reuse the original owner's scoped token for another account.
    private fun unifiedPhone(state: ReadingState): Boolean =
        BuildConfig.HOUSEHOLD_LINK && !BuildConfig.TV_BUILD &&
            BuildConfig.DEFAULT_SERVER.startsWith("https://") &&
            state.serverUser.isNotBlank() && state.serverToken.isNotBlank() &&
            ServerClient.normalize(state.serverUrl) == BuildConfig.DEFAULT_SERVER.trimEnd('/')

    fun available(state: ReadingState) =
        if (BuildConfig.HOUSEHOLD_LINK) linked(state) || unifiedPhone(state) else enabled

    @Synchronized fun client(state: ReadingState): VideoClient? {
        val paired = linked(state)
        if (BuildConfig.HOUSEHOLD_LINK && !paired && !unifiedPhone(state)) {
            if (account.isNotBlank()) {
                account = ""
                checkedSelection = false
                generation++
                userPrefs = VideoClient.UserPrefs()
            }
            return null
        }
        val url = if (paired) link.getString("endpoint", "").orEmpty() else state.serverUrl
        if (paired && (url.isBlank() || url != (if (BuildConfig.TV_BUILD) TV_GATEWAY else BuildConfig.PHONE_GATEWAY))) return null
        val token = if (paired) link.getString("session", "").orEmpty() else state.serverToken
        val next = if (url.isNotBlank() && token.isNotBlank()) ServerClient.normalize(url) + "\n" + token else ""
        if (account != next) {
            generation++
            checkedSelection = false
            account = next
            userPrefs = VideoClient.UserPrefs()
        }
        val snapshot = generation
        return if (next.isBlank()) null else VideoClient(url, token, state.deviceId) {
            snapshot == generation && next == account
        }
    }

    fun isCurrent(c: VideoClient): Boolean = c.current() && account == c.base + "\n" + c.token

    @Synchronized fun updateProfile(c: VideoClient, p: VideoClient.Profile) {
        if (!isCurrent(c)) return
        userPrefs = userPrefs.copy(spoilerBlur = p.spoilerBlur, autoSkipIntro = p.autoSkipIntro, autoNextEpisode = p.autoNextEpisode,
            homeRows = p.homeRows, quality = p.quality, autoSkipRecap = p.autoSkipRecap, subtitleFont = p.subtitleFont,
            subtitleSize = p.subtitleSize, subtitleColor = p.subtitleColor, subtitleBackground = p.subtitleBackground,
            subtitlePosition = p.subtitlePosition, countdownSeconds = p.countdownSeconds, stillWatchingAfter = p.stillWatchingAfter)
    }

    fun refresh(state: ReadingState): Boolean {
        val c = client(state) ?: return false
        val st = runCatching { c.status() }.getOrNull() ?: return false
        if (!isCurrent(c)) return false
        val changed = st.enabled != enabled || st.backend != backend
        enabled = st.enabled
        backend = st.backend
        prefs.edit().putBoolean("enabled", enabled).putString("backend", backend).apply()
        if (enabled) {
            if (st.backend == "preview" && !checkedSelection) {
                val ready = runCatching { household(c)?.activeId != 0L }.getOrDefault(false)
                if (!ready) return changed
            }
            runCatching { c.prefs() }.getOrNull()?.let { up ->
                updateUserPrefs(up, c)
            }
            if (st.backend == "preview") runCatching { c.profile() }.getOrNull()?.let { updateProfile(c, it) }
        }
        return changed
    }

    @Synchronized fun updateUserPrefs(up: VideoClient.UserPrefs, c: VideoClient) {
        if (!isCurrent(c)) return
        userPrefs = up
    }

    fun artFile(artPath: String, widthPx: Int): File {
        val key = artPath.hashCode().toUInt().toString(16) + "_$widthPx"
        return File(context.cacheDir, "video-art/$key.jpg")
    }

    fun loadArtBitmap(state: ReadingState, artPath: String, widthPx: Int): Bitmap? {
        if (BuildConfig.HOUSEHOLD_LINK || backend == "preview" || artPath.startsWith("/api/video/acquisition/image/")) {
            // Reauthorize even previously viewed posters after a PIN or rating change.
            val c = client(state) ?: return null
            return runCatching {
                val image = File.createTempFile("video-art-", ".jpg", context.cacheDir)
                try {
                    if (c.downloadArtwork(artPath, widthPx, image) && isCurrent(c)) coverBitmap(image.path, widthPx, cache = false) else null
                } finally {
                    image.delete()
                    File(image.path + ".part").delete()
                }
            }.getOrNull()
        }
        val f = artFile(artPath, widthPx)
        if (!f.isFile || f.length() == 0L) {
            val c = client(state) ?: return null
            runCatching { c.downloadArtwork(artPath, widthPx, f) }
        }
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { coverBitmap(f.path, widthPx) }.getOrNull()
    }

    @Synchronized fun forget() {
        generation++
        checkedSelection = false
        enabled = false
        backend = ""
        account = ""
        userPrefs = VideoClient.UserPrefs()
        prefs.edit().clear().commit()
    }

    companion object {
        @Volatile private var instance: VideoStore? = null
        fun of(context: Context): VideoStore = instance ?: synchronized(this) {
            instance ?: VideoStore(context.applicationContext).also { instance = it }
        }
    }
}
