package dev.unison.server

import dev.unison.server.video.FolderVideoBackend
import dev.unison.server.video.PlexVideoBackend
import dev.unison.server.video.PreviewProfile
import dev.unison.server.video.PreviewVideoBackend
import dev.unison.server.video.PreviewProfileUpdate
import dev.unison.server.video.PreviewSaved
import dev.unison.server.video.PreviewDismissed
import dev.unison.server.video.PreviewBusy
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

class VideoService(
    val store: VideoStore,
    val backend: VideoBackend,
    val acquisition: AcquisitionService? = null,
) : AutoCloseable {
    override fun close() {
        runCatching { acquisition?.scanner?.close() }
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
                "preview" -> {
                    val folder = requireNotNull(config.videoFolder)
                    require(folder.isDirectory)
                    val manifest = File(requireNotNull(System.getenv("UNISON_VIDEO_MANIFEST")))
                    PreviewVideoBackend(folder, manifest, store)
                }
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
            return VideoService(store, backend, AcquisitionService.open(config.data, backend))
        }
    }
}

private val videoLog = LoggerFactory.getLogger("VideoRoutes")

/** The video routes, under /api. When video is off only GET /api/video answers `{ enabled: false }`. */
fun Route.videoRoutes(video: VideoService?, users: Users, stats: Stats) {
    val playbackFormat = Json { ignoreUnknownKeys = true }
    fun ApplicationCall.view() = (video?.backend as? PreviewVideoBackend)?.catalog?.visible(policy)

    get("/video") {
        if (video == null) return@get call.respond(VideoStatus(false))
        val libs = withContext(Dispatchers.IO) { call.view()?.libraries() ?: video.backend.libraries() }
        call.respond(VideoStatus(true, video.backend.id, libs, video.acquisition != null))
    }
    if (video == null) return
    video.acquisition?.let { acquisitionRoutes(it) }

    val store = video.store
    val backend = video.backend

    fun ApplicationCall.checkItem(id: String) {
        if (backend is PreviewVideoBackend && !backend.catalog.allowed(id, policy)) throw Forbidden("Title unavailable")
    }

    fun ApplicationCall.checkPlayback(sid: String) {
        if (backend is PreviewVideoBackend && !backend.authorized(sid, user.id, playbackKey, policy))
            throw Forbidden("Session unavailable")
    }

    fun ApplicationCall.resumeCards(): VideoContinueAnswer {
        val cards = store.continueCards(user.id)
        if (backend !is PreviewVideoBackend || !policy.restricted) return cards
        val catalog = backend.catalog
        return VideoContinueAnswer(cards.tv?.takeIf { catalog.allowed(it.id, policy) },
            cards.movie?.takeIf { catalog.allowed(it.id, policy) })
    }

    if (backend is PreviewVideoBackend) {
        fun ApplicationCall.profiles() = backend.profilesFor(policy)
        fun ApplicationCall.display(profile: PreviewProfile) = profile.copy(profileName = user.name, avatar = profileAvatar)
        fun ApplicationCall.privateResponse() = response.header(HttpHeaders.CacheControl, "private, no-store")
        get("/video/cinema/{id}") {
            call.privateResponse()
            val id = call.parameters["id"].orEmpty()
            call.checkItem(id)
            call.respond(withContext(Dispatchers.IO) { call.profiles().cinema(call.user.id, call.user.name, id) })
        }
        put("/video/dismissed/{id}") {
            call.privateResponse()
            call.checkItem(call.parameters["id"].orEmpty())
            call.respond(call.profiles().dismiss(call.user.id, call.parameters["id"].orEmpty(), call.receive<PreviewDismissed>()))
        }
        get("/video/browse") {
            call.privateResponse()
            call.respond(withContext(Dispatchers.IO) { call.profiles().browse(call.user.id, call.user.name, call.profileAvatar) })
        }
        get("/video/profile") {
            call.privateResponse()
            call.respond(call.display(call.profiles().get(call.user.id, call.user.name)))
        }
        put("/video/profile") {
            call.privateResponse()
            val patch = call.receive<PreviewProfileUpdate>().copy(profileName = null, avatar = null)
            call.respond(call.display(call.profiles().update(call.user.id, call.user.name, patch)))
        }
        get("/video/my-list/{id}") {
            call.privateResponse()
            call.checkItem(call.parameters["id"].orEmpty())
            call.respond(call.profiles().saved(call.user.id, call.parameters["id"].orEmpty()))
        }
        put("/video/my-list/{id}") {
            call.privateResponse()
            call.checkItem(call.parameters["id"].orEmpty())
            call.respond(call.profiles().saved(call.user.id, call.parameters["id"].orEmpty(), call.receive<PreviewSaved>()))
        }
    }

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
        call.respond(call.resumeCards())
    }

    fun ApplicationCall.filterAllowed(items: List<VideoSummary>): List<VideoSummary> {
        val p = policy
        if (!p.restricted) return items
        if (backend is PreviewVideoBackend) return items.filter { backend.catalog.allowed(it.id, p) }
        return items.filter { item ->
            val tmdb = item.id.substringAfterLast(':')
            p.allows(item.kind, tmdb, item.contentRating.ifBlank { null })
        }
    }

    get("/video/home") {
        val uid = call.user.id
        val tz = zone(call, stats)
        val cont: VideoContinueAnswer = call.resumeCards()
        val libs = withContext(Dispatchers.IO) { call.view()?.libraries() ?: backend.libraries() }
        val recent = enrich(uid, withContext(Dispatchers.IO) { call.view()?.recentlyAdded(12) ?: backend.recentlyAdded(12) })
        val cols = withContext(Dispatchers.IO) {
            val raw = backend.listCollections(null)
            if (!call.policy.restricted) raw else raw.filter { c ->
                backend.collectionItems(c.id)?.items?.let { call.filterAllowed(it) }?.isNotEmpty() == true
            }
        }
        val prefs = store.userPrefs(uid)
        val pinnedRails = prefs.homeRows.take(6).mapNotNull { colId ->
            val detail = withContext(Dispatchers.IO) { runCatching { backend.collectionItems(colId) }.getOrNull() } ?: return@mapNotNull null
            val allowed = call.filterAllowed(detail.items)
            if (call.policy.restricted && allowed.isEmpty()) return@mapNotNull null
            VideoHomeRail(detail.collection.id, detail.collection.title, "collection", enrich(uid, allowed.take(15)))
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
        val report = store.watchStatsReport(call.user.id, zone(call, stats))
        call.respond(if (backend is PreviewVideoBackend && call.policy.restricted)
            report.copy(topTitles = report.topTitles.filter { backend.catalog.allowed(it.id, call.policy) }) else report)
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
        val page = withContext(Dispatchers.IO) { call.view()?.listItems(kind, q) ?: backend.listItems(kind, q) }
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
        val found = withContext(Dispatchers.IO) { call.view()?.search(q, limit) ?: backend.search(q, limit) }
        call.respond(enrich(call.user.id, found))
    }

    get("/video/collections") {
        val lib = call.request.queryParameters["library"]?.takeIf { it.isNotBlank() }
        val cols = withContext(Dispatchers.IO) { backend.listCollections(lib) }
        val filtered = if (!call.policy.restricted) cols else withContext(Dispatchers.IO) {
            cols.mapNotNull { c ->
                val allowed = backend.collectionItems(c.id)?.items?.let { call.filterAllowed(it) } ?: return@mapNotNull null
                if (allowed.isEmpty()) null else c.copy(count = allowed.size)
            }
        }
        call.respond(filtered)
    }

    get("/video/collections/{id}") {
        val cid = call.parameters["id"] ?: throw IllegalArgumentException("Collection id required")
        val col = withContext(Dispatchers.IO) { backend.collectionItems(cid) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Unknown collection"))
        val visible = call.filterAllowed(col.items)
        if (call.policy.restricted && visible.isEmpty()) {
            return@get call.respond(HttpStatusCode.NotFound, Message("Unknown collection"))
        }
        call.respond(col.copy(collection = col.collection.copy(count = visible.size), items = enrich(call.user.id, visible)))
    }

    get("/video/items/{id}") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Item id required")
        call.checkItem(id)
        val detail = withContext(Dispatchers.IO) { if (backend is PreviewVideoBackend) backend.catalog.visible(call.policy).itemDetail(id) else backend.itemDetail(id) }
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
        call.checkItem(id)
        call.respond(withContext(Dispatchers.IO) { call.view()?.seasons(id) ?: backend.seasons(id) })
    }

    get("/video/shows/{id}/seasons/{season}") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Show id required")
        call.checkItem(id)
        val sNum = call.parameters["season"]?.toIntOrNull() ?: throw IllegalArgumentException("Season number required")
        val eps = withContext(Dispatchers.IO) { call.view()?.episodes(id, sNum) ?: backend.episodes(id, sNum) }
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
        call.checkItem(id)
        val req = if (backend is PreviewVideoBackend) {
            val body = call.receive<JsonObject>()
            val parsed = playbackFormat.decodeFromJsonElement(VideoPlaybackRequest.serializer(), body)
            if ("quality" in body) parsed else parsed.copy(quality = backend.profiles.get(call.user.id, "").quality)
        } else call.receive<VideoPlaybackRequest>()
        val ans = withContext(Dispatchers.IO) {
            if (backend is PreviewVideoBackend) {
                val started = backend.openForDevice(call.user.id, call.deviceKey, call.playbackKey, id, req, call.policy)
                // The selected profile may change while ffprobe or subtitle detection is running.
                if (!call.stillSelected() || !backend.authorized(started.sessionId, call.user.id, call.playbackKey, call.policy)) {
                    backend.closePlayback(started.sessionId, call.user.id)
                    throw Forbidden("Session unavailable")
                }
                started
            } else backend.openPlayback(call.user.id, device(call), id, req)
        }
        call.respond(ans)
    }

    post("/video/sessions/{sid}/heartbeat") {
        val sid = call.parameters["sid"] ?: throw IllegalArgumentException("Session id required")
        call.checkPlayback(sid)
        val body = call.receive<VideoHeartbeatIn>()
        withContext(Dispatchers.IO) { backend.heartbeat(sid, call.user.id, body.positionMs, body.state) }
        call.respond(Message("OK"))
    }

    delete("/video/sessions/{sid}") {
        val sid = call.parameters["sid"] ?: throw IllegalArgumentException("Session id required")
        call.checkPlayback(sid)
        withContext(Dispatchers.IO) { backend.closePlayback(sid, call.user.id) }
        call.respond(Message("Closed"))
    }

    get("/video/parts/{partId}") {
        val partId = call.parameters["partId"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing part"))
        call.checkPlayback(partId)
        val range = call.request.header(HttpHeaders.Range)
        val proxied = withContext(Dispatchers.IO) { backend.openDirectStream(partId, range) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Stream unavailable"))
        streamOut(call, proxied)
    }

    if (backend is PreviewVideoBackend) get("/video/sessions/{sid}/subs/{track}/{file}") {
        call.checkPlayback(call.parameters["sid"].orEmpty())
        val params = call.parameters
        val uid = call.user.id
        val at = call.request.queryParameters["at"]?.let { it.toIntOrNull() ?: -1 }
        val bytes = withContext(Dispatchers.IO) {
            backend.captions(params["sid"].orEmpty(), uid, params["track"].orEmpty(), params["file"].orEmpty(), at)
        } ?: return@get call.respond(HttpStatusCode.NotFound, Message("Subtitle unavailable"))
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        call.respondBytes(bytes, ContentType.parse("text/vtt; charset=utf-8"))
    }

    if (backend is PreviewVideoBackend) {
        get("/video/sessions/{sid}/markers") {
            call.checkPlayback(call.parameters["sid"].orEmpty())
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val result = backend.markers(call.parameters["sid"].orEmpty(), call.user.id)
                ?: return@get call.respond(HttpStatusCode.NotFound, Message("Session unavailable"))
            call.respond(result)
        }
        get("/video/sessions/{sid}/timeline") {
            call.checkPlayback(call.parameters["sid"].orEmpty())
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val result = backend.timeline(call.parameters["sid"].orEmpty(), call.user.id)
                ?: return@get call.respond(HttpStatusCode.NotFound, Message("Session unavailable"))
            call.respond(result)
        }
        get("/video/sessions/{sid}/timeline/{index}") {
            val sid = call.parameters["sid"].orEmpty()
            call.checkPlayback(sid)
            val uid = call.user.id
            val index = call.parameters["index"]?.toIntOrNull() ?: -1
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            val result = withContext(Dispatchers.IO) { backend.thumbnail(sid, uid, index) }
                ?: return@get call.respond(HttpStatusCode.NotFound, Message("Thumbnail unavailable"))
            call.respondBytes(result, ContentType.Image.JPEG)
        }
    }
    if (backend is PreviewVideoBackend) get("/video/sessions/{sid}/diagnostics") {
        val sid = call.parameters["sid"].orEmpty()
        call.checkPlayback(sid)
        val uid = call.user.id
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        val stats = withContext(Dispatchers.IO) { backend.diagnostics(sid, uid) }
            ?: return@get call.respond(HttpStatusCode.NotFound, Message("Session unavailable"))
        call.respond(stats)
    }

    get("/video/sessions/{sid}/{path...}") {
        val sid = call.parameters["sid"] ?: return@get call.respond(HttpStatusCode.NotFound, Message("Missing session"))
        call.checkPlayback(sid)
        val subpath = call.parameters.getAll("path")?.joinToString("/").orEmpty()
        val proxied = try {
            withContext(Dispatchers.IO) { backend.openHlsAsset(sid, call.user.id, subpath) }
        } catch (_: PreviewBusy) {
            call.response.header(HttpHeaders.RetryAfter, "3")
            return@get call.respond(HttpStatusCode.ServiceUnavailable, Message("Both preview workers are busy. Retry shortly."))
        } ?: return@get call.respond(HttpStatusCode.NotFound, Message("Session asset unavailable"))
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
        call.checkItem(id)
        val body = call.receive<VideoPositionIn>()
        val base = call.request.queryParameters["base"]?.toLongOrNull()
        val dev = body.device.ifBlank { device(call) }
        val devName = body.name.ifBlank { deviceNameOf(call) }
        val existing = store.identity(id)
        val cid = existing?.canonicalId ?: id
        when (val outcome = store.savePosition(call.user.id, cid, dev, devName, body.positionMs, body.durationMs, body.finished, baseMs = base)) {
            is VideoStore.SaveOutcome.Conflict -> {
                call.respond(HttpStatusCode.Conflict, VideoPositionConflict("Another device saved a newer place", outcome.newer))
            }
            is VideoStore.SaveOutcome.Saved -> {
                val delta = (outcome.place.positionMs - outcome.prior.positionMs).coerceIn(0L, 120_000L)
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
        call.checkItem(id)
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
        call.checkItem(id)
        call.respond(store.trackPrefs(call.user.id, id) ?: VideoTrackPrefs(scopeId = id))
    }

    put("/video/items/{id}/tracks") {
        val id = call.parameters["id"] ?: throw IllegalArgumentException("Scope id required")
        call.checkItem(id)
        val body = call.receive<VideoTrackPrefs>().copy(scopeId = id)
        call.respond(store.saveTrackPrefs(call.user.id, body))
    }
}
