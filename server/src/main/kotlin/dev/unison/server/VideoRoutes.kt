package dev.unison.server

import dev.unison.server.video.FolderVideoBackend
import dev.unison.server.video.PlexVideoBackend
import dev.unison.server.video.ProxiedStream
import dev.unison.server.video.VideoBackend
import dev.unison.server.video.VideoContinueAnswer
import dev.unison.server.video.VideoHeartbeatIn
import dev.unison.server.video.VideoHelpers
import dev.unison.server.video.VideoHomeAnswer
import dev.unison.server.video.VideoHomeRail
import dev.unison.server.video.VideoListQuery
import dev.unison.server.video.VideoPlaybackRequest
import dev.unison.server.video.VideoPositionConflict
import dev.unison.server.video.VideoPositionIn
import dev.unison.server.video.VideoStatus
import dev.unison.server.video.VideoStore
import dev.unison.server.video.VideoSummary
import dev.unison.server.video.VideoTrackPrefs
import dev.unison.server.video.VideoUserPrefs
import dev.unison.server.video.VideoWatchedIn
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class VideoService(
    val store: VideoStore,
    val backend: VideoBackend,
) : AutoCloseable {
    override fun close() {
        runCatching { backend.close() }
        runCatching { store.close() }
    }

    companion object {
        private val log = LoggerFactory.getLogger("Video")

        /** Opens the configured video backend, or returns null when video is left off. */
        fun open(config: Config): VideoService? {
            val mode = config.videoBackend?.lowercase()?.trim().orEmpty()
            val chosen = when {
                mode.isNotEmpty() -> mode
                !config.plexUrl.isNullOrBlank() && !config.plexToken.isNullOrBlank() -> "plex"
                config.videoFolder != null -> "folder"
                else -> return null
            }
            val store = VideoStore(File(config.data, "video.db"))
            val backend: VideoBackend = when (chosen) {
                "plex" -> {
                    val url = config.plexUrl?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("UNISON_PLEX_URL is required for plex video backend")
                    val tok = config.plexToken?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("UNISON_PLEX_TOKEN is required for plex video backend")
                    log.info("Video enabled: backend=plex url=$url")
                    PlexVideoBackend(url, tok, store, File(config.data, "video-art"))
                }
                "folder" -> {
                    val dir = config.videoFolder ?: throw IllegalArgumentException("UNISON_VIDEO_FOLDER is required for folder video backend")
                    require(dir.isDirectory) { "Video folder not found at $dir" }
                    log.info("Video enabled: backend=folder dir=$dir")
                    FolderVideoBackend(dir, store)
                }
                else -> throw IllegalArgumentException("Unknown UNISON_VIDEO_BACKEND: $chosen")
            }
            return VideoService(store, backend)
        }
    }
}

private val videoLog = LoggerFactory.getLogger("VideoRoutes")

/** The video routes, under /api. When video is off only GET /api/video answers `{ enabled: false }`. */
fun Route.videoRoutes(video: VideoService?, users: Users, stats: Stats) {
    get("/video") {
        if (video == null) return@get call.respond(VideoStatus(false))
        val libs = withContext(Dispatchers.IO) { video.backend.libraries() }
        call.respond(VideoStatus(true, video.backend.id, libs))
    }
    if (video == null) return

    val store = video.store
    val backend = video.backend

    fun deviceNameOf(call: ApplicationCall) = users.deviceName(call.attributes[TokenKey]).orEmpty()

    fun enrich(userId: Long, list: List<VideoSummary>): List<VideoSummary> {
        val places = store.placesForUser(userId, list.map { it.id })
        return list.map { s ->
            val p = places[s.id] ?: return@map s
            val dur = if (p.durationMs > 0) p.durationMs else s.durationMs
            s.copy(
                watched = p.watched,
                positionMs = p.positionMs,
                percent = VideoHelpers.percent(p.positionMs, dur, p.watched),
            )
        }
    }

    suspend fun streamOut(call: ApplicationCall, proxied: ProxiedStream) {
        val code = HttpStatusCode.fromValue(proxied.status)
        val ct = runCatching { ContentType.parse(proxied.contentType) }.getOrDefault(ContentType.Application.OctetStream)
        val extraHeaders = Headers.build {
            append(HttpHeaders.CacheControl, "private, no-store")
            proxied.acceptRanges?.let { append(HttpHeaders.AcceptRanges, it) }
            proxied.contentRange?.let { append(HttpHeaders.ContentRange, it) }
        }
        call.respond(
            object : OutgoingContent.WriteChannelContent() {
                override val status: HttpStatusCode = code
                override val contentType: ContentType = ct
                override val contentLength: Long? = proxied.contentLength
                override val headers: Headers = extraHeaders
                override suspend fun writeTo(channel: ByteWriteChannel) {
                    withContext(Dispatchers.IO) {
                        proxied.use { stream ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = stream.body.read(buf)
                                if (n < 0) break
                                if (n > 0) channel.writeFully(buf, 0, n)
                            }
                        }
                    }
                }
            },
        )
    }

    get("/video/continue") {
        call.respond(store.continueCards(call.user.id))
    }

    get("/video/home") {
        val uid = call.user.id
        val tz = zone(call, stats)
        val cont: VideoContinueAnswer = store.continueCards(uid)
        val libs = withContext(Dispatchers.IO) { backend.libraries() }
        val recent = enrich(uid, withContext(Dispatchers.IO) { backend.recentlyAdded(12) })
        val cols = withContext(Dispatchers.IO) { backend.listCollections(null) }
        val prefs = store.userPrefs(uid)
        val pinnedRails = prefs.homeRows.take(6).mapNotNull { colId ->
            val detail = withContext(Dispatchers.IO) { runCatching { backend.collectionItems(colId) }.getOrNull() } ?: return@mapNotNull null
            VideoHomeRail(detail.collection.id, detail.collection.title, "collection", enrich(uid, detail.items.take(15)))
        }
        val movieCount = libs.filter { it.kind == "movie" }.sumOf { it.count }
        val showCount = libs.filter { it.kind == "show" }.sumOf { it.count }
        val weekly = store.weeklyWatchStats(uid, tz)
        call.respond(
            VideoHomeAnswer(
                continueTv = cont.tv,
                continueMovie = cont.movie,
                recentlyAdded = recent,
                rails = pinnedRails,
                weekly = weekly,
                movieCount = movieCount,
                showCount = showCount,
                collectionCount = cols.size,
            ),
        )
    }

    get("/video/stats") {
        call.respond(store.watchStatsReport(call.user.id, zone(call, stats)))
    }

    suspend fun handleList(call: ApplicationCall, kind: String) {
        val qp = call.request.queryParameters
        val q = VideoListQuery(
            libraryId = qp["library"]?.takeIf { it.isNotBlank() },
            genre = qp["genre"]?.takeIf { it.isNotBlank() },
            sort = qp["sort"]?.takeIf { it.isNotBlank() } ?: "title",
            query = qp["q"].orEmpty(),
            unwatchedOnly = qp["unwatched"] == "1" || qp["unwatched"] == "true",
            offset = qp["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            limit = qp["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 60,
        )
        val page = withContext(Dispatchers.IO) { backend.listItems(kind, q) }
        val enriched = enrich(call.user.id, page.items).let { items ->
            if (q.unwatchedOnly) items.filterNot { it.watched } else items
        }
        call.respond(page.copy(items = enriched))
    }

    get("/video/movies") { handleList(call, "movie") }
    get("/video/shows") { handleList(call, "show") }

    get("/video/search") {
        val q = call.request.queryParameters["q"].orEmpty().trim()
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 30
        val found = withContext(Dispatchers.IO) { backend.search(q, limit) }
        call.respond(enrich(call.user.id, found))
    }

    get("/video/collections") {
        val lib = call.request.queryParameters["library"]?.takeIf { it.isNotBlank() }
        call.respond(withContext(Dispatchers.IO) { backend.listCollections(lib) })
    }

    get("/video/collections/{id}") {
        val cid = call.parameters["id"] ?: throw IllegalArgumentException("Collection id required")
        val col = withContext(Dispatchers.IO) { backend.collectionItems(cid) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown collection"))
        call.respond(col.copy(items = enrich(call.user.id, col.items)))
    }

    get("/video/items/{id}") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Item id required")
        val detail = withContext(Dispatchers.IO) { backend.itemDetail(id) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown video item"))
        val uid = call.user.id
        val place = store.latestPlace(uid, detail.id)
        val nextEp = detail.nextEpisode?.let { ep ->
            val p = store.latestPlace(uid, ep.id)
            ep.copy(watched = p.watched, positionMs = p.positionMs, percent = VideoHelpers.percent(p.positionMs, ep.durationMs, p.watched))
        }
        val prevEp = detail.prevEpisode?.let { ep ->
            val p = store.latestPlace(uid, ep.id)
            ep.copy(watched = p.watched, positionMs = p.positionMs, percent = VideoHelpers.percent(p.positionMs, ep.durationMs, p.watched))
        }
        call.respond(detail.copy(place = place, nextEpisode = nextEp, prevEpisode = prevEp))
    }

    get("/video/shows/{id}/seasons") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Show id required")
        call.respond(withContext(Dispatchers.IO) { backend.seasons(id) })
    }

    get("/video/shows/{id}/seasons/{season}") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Show id required")
        val sNum = call.parameters["season"]?.toIntOrNull() ?: throw IllegalArgumentException("Season number required")
        val eps = withContext(Dispatchers.IO) { backend.episodes(id, sNum) }
        val places = store.placesForUser(call.user.id, eps.map { it.id })
        call.respond(
            eps.map { ep ->
                val p = places[ep.id]
                if (p == null) ep else ep.copy(
                    watched = p.watched,
                    positionMs = p.positionMs,
                    percent = VideoHelpers.percent(p.positionMs, ep.durationMs, p.watched),
                )
            },
        )
    }

    post("/video/items/{id}/play") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Item id required")
        val req = call.receive<VideoPlaybackRequest>()
        val ans = withContext(Dispatchers.IO) { backend.openPlayback(call.user.id, device(call), id, req) }
        call.respond(ans)
    }

    post("/video/sessions/{sid}/heartbeat") {
        val sid = call.parameters["sid"] ?: throw IllegalArgumentException("Session id required")
        val body = call.receive<VideoHeartbeatIn>()
        withContext(Dispatchers.IO) { backend.heartbeat(sid, call.user.id, body.positionMs, body.state) }
        call.respond(Message("OK"))
    }

    delete("/video/sessions/{sid}") {
        val sid = call.parameters["sid"] ?: throw IllegalArgumentException("Session id required")
        withContext(Dispatchers.IO) { backend.closePlayback(sid, call.user.id) }
        call.respond(Message("Closed"))
    }

    get("/video/parts/{partId}") {
        val partId = call.parameters["partId"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing part"))
        val range = call.request.header(HttpHeaders.Range)
        val proxied = withContext(Dispatchers.IO) { backend.openDirectStream(partId, range) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Stream unavailable"))
        streamOut(call, proxied)
    }

    get("/video/sessions/{sid}/{path...}") {
        val sid = call.parameters["sid"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing session"))
        val subpath = call.parameters.getAll("path")?.joinToString("/").orEmpty()
        val proxied = withContext(Dispatchers.IO) { backend.openHlsAsset(sid, call.user.id, subpath) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Session asset unavailable"))
        streamOut(call, proxied)
    }

    get("/video/subtitles/{streamId}") {
        val sid = call.parameters["streamId"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing subtitle"))
        val payload = withContext(Dispatchers.IO) { backend.fetchSubtitle(sid) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Subtitle not found"))
        call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
        call.respondBytes(payload.bytes, ContentType.parse(payload.contentType))
    }

    get("/video/art/{ref}") {
        val ref = call.parameters["ref"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing art ref"))
        val width = call.request.queryParameters["w"]?.toIntOrNull()?.coerceIn(120, 1920) ?: 600
        val art = withContext(Dispatchers.IO) { backend.fetchArtwork(ref, width) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Artwork not found"))
        if (call.request.header(HttpHeaders.IfNoneMatch) == art.etag) {
            return@get call.respond(HttpStatusCode.NotModified)
        }
        call.response.header(HttpHeaders.ETag, art.etag)
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondBytes(art.bytes, ContentType.parse(art.contentType))
    }

    get("/video/trickplay/{partId}") {
        val partId = call.parameters["partId"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing part"))
        val manifest = withContext(Dispatchers.IO) { backend.trickplayManifest(partId) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Trickplay unavailable"))
        call.respond(manifest)
    }

    get("/video/trickplay/{partId}/{index}") {
        val partId = call.parameters["partId"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing part"))
        val idx = call.parameters["index"]?.toIntOrNull() ?: return@get call.respond(HttpStatusCode.BadRequest, Message("Invalid index"))
        val frame = withContext(Dispatchers.IO) { backend.trickplayFrame(partId, idx) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Frame unavailable"))
        call.response.header(HttpHeaders.CacheControl, "private, max-age=86400")
        call.respondBytes(frame, ContentType.Image.JPEG)
    }

    suspend fun handleSavePosition(call: ApplicationCall) {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Item id required")
        val body = call.receive<VideoPositionIn>()
        val base = call.request.queryParameters["base"]?.toLongOrNull()
        val dev = body.device.ifBlank { device(call) }
        val devName = body.name.ifBlank { deviceNameOf(call) }
        val existing = store.identity(id)
        val cid = existing?.canonicalId ?: id
        val prior = store.latestPlace(call.user.id, cid)
        when (val outcome = store.savePosition(call.user.id, cid, dev, devName, body.positionMs, body.durationMs, body.finished, baseMs = base)) {
            is VideoStore.SaveOutcome.Conflict -> {
                call.respond(HttpStatusCode.Conflict, VideoPositionConflict("Another device saved a newer place", outcome.newer))
            }
            is VideoStore.SaveOutcome.Saved -> {
                val delta = (outcome.place.positionMs - prior.positionMs).coerceIn(0L, 120_000L)
                if (delta >= 3_000L && existing != null) {
                    val now = System.currentTimeMillis()
                    store.recordSession(call.user.id, cid, existing.showCanonical, existing.kind, now - delta, now, delta, outcome.place.finished)
                }
                call.respond(outcome.place)
            }
        }
    }

    put("/video/items/{id}/position") { handleSavePosition(call) }
    post("/video/items/{id}/position") { handleSavePosition(call) }

    put("/video/items/{id}/watched") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Item id required")
        val body = call.receive<VideoWatchedIn>()
        val place = store.setWatched(call.user.id, id, body.watched)
        call.respond(place)
    }

    get("/video/prefs") {
        call.respond(store.userPrefs(call.user.id))
    }

    put("/video/prefs") {
        val prefs = call.receive<VideoUserPrefs>()
        call.respond(store.saveUserPrefs(call.user.id, prefs))
    }

    get("/video/items/{id}/tracks") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Scope id required")
        call.respond(store.trackPrefs(call.user.id, id) ?: VideoTrackPrefs(scopeId = id))
    }

    put("/video/items/{id}/tracks") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Scope id required")
        val body = call.receive<VideoTrackPrefs>().copy(scopeId = id)
        call.respond(store.saveTrackPrefs(call.user.id, body))
    }
}
