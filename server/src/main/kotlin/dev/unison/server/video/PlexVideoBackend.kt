package dev.unison.server.video

import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory

/**
 * Stage 1 video backend backed by a local Plex Media Server over HTTP.
 * The Plex URL and token never leave the server; clients talk only to Unison's `/api/video/` routes.
 */
class PlexVideoBackend(
    baseUrl: String,
    private val token: String,
    private val store: VideoStore,
    private val artCacheDir: File,
    private val clientId: String = "unison-server",
    private val clock: () -> Long = System::currentTimeMillis,
) : VideoBackend {
    override val id: String = "plex"
    private val base = baseUrl.trimEnd('/')
    private val log = LoggerFactory.getLogger("PlexVideo")
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private data class ActiveSession(
        val unisonId: String,
        val plexSessionId: String,
        val plexPlatform: String,
        val userId: Long,
        val deviceId: String,
        val plexItemKey: String,
        val canonicalId: String,
        val showCanonical: String?,
        val kind: String,
        val mode: String, // "direct" | "transcode"
        val partId: String,
        val durationMs: Long,
        val transcodeQuery: String,
        val startedMs: Long,
        @Volatile var lastActiveMs: Long,
        @Volatile var lastPositionMs: Long,
        @Volatile var lastTimelinePingMs: Long = 0,
    )

    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val bifCache = ConcurrentHashMap<String, Pair<Long, List<Pair<Long, ByteArray>>>>()
    private val artCacheLock = Any()
    @Volatile private var closed = false

    private val reaper = Thread({
        while (!closed) {
            try {
                Thread.sleep(30_000L)
                reapIdleSessions()
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                log.warn("Plex session reaper error: ${e.message}")
            }
        }
    }, "plex-session-reaper").apply { isDaemon = true; start() }

    init {
        artCacheDir.mkdirs()
    }

    private fun enc(v: String) = URLEncoder.encode(v, Charsets.UTF_8)

    private fun buildUrl(path: String, params: Map<String, String> = emptyMap()): String {
        val clean = if (path.startsWith("/")) path else "/$path"
        if (params.isEmpty()) return base + clean
        val sep = if ('?' in clean) "&" else "?"
        return base + clean + sep + params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    }

    private fun plexReq(
        path: String,
        params: Map<String, String> = emptyMap(),
        acceptJson: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap(),
        timeoutSec: Long = 20,
        platform: String = "Chrome",
        method: String = "GET",
    ): HttpRequest {
        val b = HttpRequest.newBuilder(URI.create(buildUrl(path, params)))
            .timeout(Duration.ofSeconds(timeoutSec))
            .header("X-Plex-Token", token)
            .header("X-Plex-Client-Identifier", clientId)
            .header("X-Plex-Product", "Unison")
            .header("X-Plex-Version", "0.15.2")
            .header("X-Plex-Platform", platform)
            .header("X-Plex-Device", if (platform == "Android") "Android" else "Browser")
        if (acceptJson) b.header("Accept", "application/json")
        extraHeaders.forEach { (k, v) -> b.header(k, v) }
        return when (method) {
            "PUT" -> b.PUT(HttpRequest.BodyPublishers.noBody()).build()
            else -> b.GET().build()
        }
    }

    private fun getJson(path: String, params: Map<String, String> = emptyMap(), platform: String = "Chrome"): JSONObject? {
        val resp = http.send(plexReq(path, params, platform = platform), HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) {
            log.warn("Plex GET $path -> HTTP ${resp.statusCode()}")
            return null
        }
        return JSONObject(resp.body())
    }

    override fun health(): VideoBackendHealth = try {
        val resp = http.send(plexReq("/identity", acceptJson = false, timeoutSec = 5), HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() == 200) VideoBackendHealth(true, "Plex reachable")
        else VideoBackendHealth(false, "Plex HTTP ${resp.statusCode()}")
    } catch (e: Exception) {
        VideoBackendHealth(false, "Plex unreachable: ${e.message}")
    }

    override fun libraries(): List<VideoLibrary> {
        val root = getJson("/library/sections") ?: return emptyList()
        val dirs = root.optJSONObject("MediaContainer")?.optJSONArray("Directory") ?: return emptyList()
        val out = ArrayList<VideoLibrary>(dirs.length())
        for (i in 0 until dirs.length()) {
            val d = dirs.getJSONObject(i)
            val type = d.optString("type")
            if (type != "movie" && type != "show") continue
            val key = d.optString("key")
            val countObj = getJson("/library/sections/$key/all", mapOf("X-Plex-Container-Start" to "0", "X-Plex-Container-Size" to "0"))
            val total = countObj?.optJSONObject("MediaContainer")?.optInt("totalSize", 0) ?: 0
            out.add(VideoLibrary(id = key, title = d.optString("title"), kind = type, count = total))
        }
        return out
    }

    override fun listItems(kind: String, query: VideoListQuery): VideoPage {
        val libs = libraries().filter { it.kind == kind && (query.libraryId == null || it.id == query.libraryId) }
        if (libs.isEmpty()) return VideoPage(emptyList(), 0, query.offset, query.limit)
        val sortParam = when (query.sort) {
            "added" -> "addedAt:desc"
            "year" -> "year:desc"
            "rating" -> "audienceRating:desc"
            else -> "titleSort:asc"
        }
        // Single-library fast path uses Plex's native pagination; multi-library merges cleanly.
        if (libs.size == 1 && query.query.isBlank() && query.genre.isNullOrBlank()) {
            val lib = libs[0]
            val params = linkedMapOf(
                "sort" to sortParam,
                "includeGuids" to "1",
                "X-Plex-Container-Start" to query.offset.coerceAtLeast(0).toString(),
                "X-Plex-Container-Size" to query.limit.coerceIn(1, 200).toString(),
            )
            val root = getJson("/library/sections/${lib.id}/all", params) ?: return VideoPage(emptyList(), 0, query.offset, query.limit)
            val mc = root.optJSONObject("MediaContainer") ?: return VideoPage(emptyList(), 0, query.offset, query.limit)
            val total = mc.optInt("totalSize", 0)
            val arr = mc.optJSONArray("Metadata") ?: JSONArray()
            val items = (0 until arr.length()).map { toSummary(arr.getJSONObject(it), lib.id) }
            return VideoPage(items, total, query.offset, query.limit)
        }
        val all = ArrayList<VideoSummary>()
        for (lib in libs) {
            val params = linkedMapOf("sort" to sortParam, "includeGuids" to "1")
            if (query.query.isNotBlank()) params["title"] = query.query
            val root = getJson("/library/sections/${lib.id}/all", params) ?: continue
            val arr = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (!query.genre.isNullOrBlank()) {
                    val genres = extractTagList(obj, "Genre")
                    if (genres.none { it.equals(query.genre, ignoreCase = true) }) continue
                }
                all.add(toSummary(obj, lib.id))
            }
        }
        val start = query.offset.coerceIn(0, all.size)
        val end = (start + query.limit.coerceIn(1, 200)).coerceAtMost(all.size)
        return VideoPage(all.subList(start, end), all.size, start, query.limit)
    }

    override fun recentlyAdded(limit: Int): List<VideoSummary> {
        val libs = libraries()
        val combined = ArrayList<VideoSummary>()
        for (lib in libs) {
            val root = getJson(
                "/library/sections/${lib.id}/recentlyAdded",
                mapOf("includeGuids" to "1", "X-Plex-Container-Start" to "0", "X-Plex-Container-Size" to limit.coerceIn(1, 40).toString()),
            ) ?: continue
            val arr = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: continue
            for (i in 0 until arr.length()) combined.add(toSummary(arr.getJSONObject(i), lib.id))
        }
        return combined.sortedByDescending { it.addedAt }.take(limit)
    }

    override fun listCollections(libraryId: String?): List<VideoCollection> {
        val libs = libraries().filter { libraryId == null || it.id == libraryId }
        val out = ArrayList<VideoCollection>()
        for (lib in libs) {
            val root = getJson("/library/sections/${lib.id}/collections") ?: continue
            val arr = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: continue
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                out.add(
                    VideoCollection(
                        id = c.optString("ratingKey"),
                        libraryId = lib.id,
                        title = c.optString("title"),
                        count = c.optInt("childCount", 0),
                        poster = artUrl(c.optString("thumb")),
                        backdrop = artUrl(c.optString("art")),
                        summary = c.optString("summary"),
                    ),
                )
            }
        }
        return out
    }

    override fun collectionItems(collectionId: String): VideoCollectionDetail? {
        val safeId = collectionId.filter { it.isDigit() }
        if (safeId.isEmpty()) return null
        val meta = getJson("/library/collections/$safeId")
            ?.optJSONObject("MediaContainer")?.optJSONArray("Metadata")?.optJSONObject(0) ?: return null
        val children = getJson("/library/collections/$safeId/children", mapOf("includeGuids" to "1"))
            ?.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: JSONArray()
        val col = VideoCollection(
            id = safeId,
            libraryId = meta.optString("librarySectionID"),
            title = meta.optString("title"),
            count = meta.optInt("childCount", children.length()),
            poster = artUrl(meta.optString("thumb")),
            backdrop = artUrl(meta.optString("art")),
            summary = meta.optString("summary"),
        )
        val items = (0 until children.length()).map { toSummary(children.getJSONObject(it), col.libraryId) }
        return VideoCollectionDetail(col, items)
    }

    override fun search(query: String, limit: Int): List<VideoSummary> {
        if (query.isBlank()) return emptyList()
        val root = getJson("/hubs/search", mapOf("query" to query, "limit" to limit.coerceIn(1, 50).toString(), "includeGuids" to "1")) ?: return emptyList()
        val hubs = root.optJSONObject("MediaContainer")?.optJSONArray("Hub") ?: return emptyList()
        val out = ArrayList<VideoSummary>()
        for (i in 0 until hubs.length()) {
            val h = hubs.getJSONObject(i)
            val type = h.optString("type")
            if (type != "movie" && type != "show" && type != "episode") continue
            val arr = h.optJSONArray("Metadata") ?: continue
            for (j in 0 until arr.length()) out.add(toSummary(arr.getJSONObject(j), ""))
        }
        return out.take(limit)
    }

    private fun resolvePlexKey(idOrKey: String): String? {
        if (idOrKey.all { it.isDigit() } && idOrKey.isNotEmpty()) return idOrKey
        return store.backendKeyFor(idOrKey)
    }

    override fun itemDetail(idOrBackendKey: String): VideoDetail? {
        val rk = resolvePlexKey(idOrBackendKey) ?: return null
        val root = getJson("/library/metadata/$rk", mapOf("includeMarkers" to "1", "includeChapters" to "1", "includeGuids" to "1")) ?: return null
        val meta = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata")?.optJSONObject(0) ?: return null
        val kind = meta.optString("type")
        val ids = extractExternalIds(meta)
        val canonical = VideoHelpers.canonicalId(kind, ids, "plex:$rk")
        val title = meta.optString("title")
        val showKey = meta.optString("grandparentRatingKey").takeIf { it.isNotBlank() }
        val showCanonical = showKey?.let { store.canonicalForPlexKey(it) ?: "show:ref:${VideoHelpers.shortHash("plex:$it")}" }
        val seasonNum = if (meta.has("parentIndex")) meta.optInt("parentIndex") else null
        val epNum = if (meta.has("index")) meta.optInt("index") else null
        val versions = extractVersions(meta)
        val badge = badgeOf(versions.firstOrNull())
        val images = extractImages(meta)
        val durationMs = meta.optLong("duration", versions.firstOrNull()?.durationMs ?: 0L)

        val subtitle = when (kind) {
            "episode" -> buildString {
                if (seasonNum != null && epNum != null) append("S$seasonNum E$epNum · ")
                append(title)
            }
            else -> listOfNotNull(
                meta.optInt("year", 0).takeIf { it > 0 }?.toString(),
                badge.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
        }
        store.upsertIdentity(
            VideoStore.IdentityRecord(
                canonicalId = canonical,
                kind = kind,
                showCanonical = showCanonical,
                seasonNum = seasonNum,
                episodeNum = epNum,
                externalIds = ids,
                plexKey = rk,
                title = if (kind == "episode") meta.optString("grandparentTitle").ifBlank { title } else title,
                subtitle = subtitle,
                badge = badge,
                artwork = images.still ?: images.backdrop ?: images.poster,
                durationMs = durationMs,
            ),
        )

        val chapters = ArrayList<VideoChapter>()
        meta.optJSONArray("Chapter")?.let { arr ->
            for (i in 0 until arr.length()) {
                val ch = arr.getJSONObject(i)
                chapters.add(VideoChapter(ch.optString("tag").ifBlank { "Chapter ${i + 1}" }, ch.optLong("startTimeOffset"), ch.optLong("endTimeOffset")))
            }
        }
        val markers = ArrayList<VideoMarker>()
        meta.optJSONArray("Marker")?.let { arr ->
            for (i in 0 until arr.length()) {
                val mk = arr.getJSONObject(i)
                markers.add(VideoMarker(mk.optString("type"), mk.optLong("startTimeOffset"), mk.optLong("endTimeOffset"), mk.optBoolean("final", false)))
            }
        }

        val seasons = if (kind == "show") seasons(rk) else emptyList()
        var nextEp: VideoEpisode? = null
        var prevEp: VideoEpisode? = null
        if (kind == "episode" && showKey != null && seasonNum != null && epNum != null) {
            val eps = episodes(showKey, seasonNum)
            val idx = eps.indexOfFirst { it.episodeNum == epNum }
            if (idx > 0) prevEp = eps[idx - 1]
            if (idx >= 0 && idx + 1 < eps.size) nextEp = eps[idx + 1]
            else if (idx == eps.lastIndex) {
                val nextSeasonEps = episodes(showKey, seasonNum + 1)
                if (nextSeasonEps.isNotEmpty()) nextEp = nextSeasonEps.first()
            }
        }

        return VideoDetail(
            id = canonical,
            backendId = rk,
            kind = kind,
            libraryId = meta.optString("librarySectionID"),
            title = title,
            tagline = meta.optString("tagline"),
            summary = meta.optString("summary"),
            year = meta.optInt("year", 0),
            durationMs = durationMs,
            contentRating = meta.optString("contentRating"),
            rating = meta.optDouble("audienceRating", meta.optDouble("rating", 0.0)),
            genres = extractTagList(meta, "Genre"),
            cast = extractTagList(meta, "Role").take(12),
            directors = extractTagList(meta, "Director"),
            edition = meta.optString("editionTitle"),
            externalIds = ids,
            poster = images.poster,
            backdrop = images.backdrop,
            clearLogo = images.clearLogo,
            still = images.still,
            showId = showCanonical,
            showTitle = meta.optString("grandparentTitle").takeIf { it.isNotBlank() },
            seasonNum = seasonNum,
            episodeNum = epNum,
            seasonCount = meta.optInt("childCount", seasons.size),
            episodeCount = meta.optInt("leafCount", 0),
            versions = versions,
            chapters = chapters,
            markers = markers,
            nextEpisode = nextEp,
            prevEpisode = prevEp,
            seasons = seasons,
        )
    }

    override fun seasons(showIdOrKey: String): List<VideoSeason> {
        val rk = resolvePlexKey(showIdOrKey) ?: return emptyList()
        val showCanonical = store.canonicalForPlexKey(rk) ?: showIdOrKey
        val root = getJson("/library/metadata/$rk/children") ?: return emptyList()
        val arr = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: return emptyList()
        val out = ArrayList<VideoSeason>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val sKey = s.optString("ratingKey")
            if (sKey.isBlank() || s.optString("type") != "season") continue
            out.add(
                VideoSeason(
                    id = sKey,
                    showId = showCanonical,
                    seasonNum = s.optInt("index", i + 1),
                    title = s.optString("title").ifBlank { "Season ${s.optInt("index", i + 1)}" },
                    episodeCount = s.optInt("leafCount", 0),
                    poster = artUrl(s.optString("thumb")),
                ),
            )
        }
        return out.sortedBy { if (it.seasonNum == 0) Int.MAX_VALUE else it.seasonNum }
    }

    override fun episodes(showIdOrKey: String, seasonNum: Int): List<VideoEpisode> {
        val rk = resolvePlexKey(showIdOrKey) ?: return emptyList()
        val showCanonical = store.canonicalForPlexKey(rk) ?: showIdOrKey
        val season = seasons(rk).firstOrNull { it.seasonNum == seasonNum } ?: return emptyList()
        val root = getJson("/library/metadata/${season.id}/children", mapOf("includeGuids" to "1")) ?: return emptyList()
        val arr = root.optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: return emptyList()
        val out = ArrayList<VideoEpisode>(arr.length())
        for (i in 0 until arr.length()) {
            val ep = arr.getJSONObject(i)
            val epKey = ep.optString("ratingKey")
            val ids = extractExternalIds(ep)
            val canonical = VideoHelpers.canonicalId("episode", ids, "plex:$epKey")
            val epTitle = ep.optString("title")
            val showTitle = ep.optString("grandparentTitle")
            val epIndex = ep.optInt("index", i + 1)
            val versions = extractVersions(ep)
            val badge = badgeOf(versions.firstOrNull())
            val still = artUrl(ep.optString("thumb"))
            val dur = ep.optLong("duration", 0L)
            store.upsertIdentity(
                VideoStore.IdentityRecord(
                    canonicalId = canonical,
                    kind = "episode",
                    showCanonical = showCanonical,
                    seasonNum = seasonNum,
                    episodeNum = epIndex,
                    externalIds = ids,
                    plexKey = epKey,
                    title = showTitle.ifBlank { epTitle },
                    subtitle = "S$seasonNum E$epIndex · $epTitle",
                    badge = badge,
                    artwork = still,
                    durationMs = dur,
                ),
            )
            out.add(
                VideoEpisode(
                    id = canonical,
                    backendId = epKey,
                    showId = showCanonical,
                    showTitle = showTitle,
                    seasonNum = seasonNum,
                    episodeNum = epIndex,
                    title = epTitle,
                    summary = ep.optString("summary"),
                    durationMs = dur,
                    still = still,
                    badge = badge,
                ),
            )
        }
        return out.sortedBy { it.episodeNum }
    }

    override fun openPlayback(userId: Long, deviceId: String, itemIdOrKey: String, req: VideoPlaybackRequest): VideoPlaybackAnswer {
        val detail = itemDetail(itemIdOrKey) ?: throw IllegalArgumentException("Unknown video item")
        val versionIndex = detail.versions.indexOfFirst { it.id == req.versionId }.takeIf { it >= 0 } ?: 0
        val version = detail.versions.getOrNull(versionIndex) ?: throw IllegalArgumentException("Item has no playable media")

        val videoStream = version.streams.firstOrNull { it.kind == "video" }
        val audioStreams = version.streams.filter { it.kind == "audio" }
        val subStreams = version.streams.filter { it.kind == "subtitle" }

        val selectedAudio = audioStreams.firstOrNull { it.id == req.audioStreamId }
            ?: audioStreams.firstOrNull { it.isSelected }
            ?: audioStreams.firstOrNull { it.isDefault }
            ?: audioStreams.firstOrNull()
        val isWeb = req.caps.platform.equals("web", ignoreCase = true)
        val selectedSub = when (req.subtitleStreamId) {
            "off" -> null
            null -> subStreams.firstOrNull { it.isSelected }
                ?: subStreams.firstOrNull { it.isForced }
                ?: subStreams.firstOrNull { (!isWeb || it.canDirectRenderWeb) && it.language.startsWith("en", true) }
                ?: subStreams.firstOrNull { !isWeb || it.canDirectRenderWeb }
                ?: subStreams.firstOrNull { it.isDefault }
                ?: subStreams.firstOrNull()
            else -> subStreams.firstOrNull { it.id == req.subtitleStreamId }
        }

        // Close any previous active session for this user + device before opening a new one.
        sessions.values.filter { it.userId == userId && it.deviceId == deviceId }.forEach { closeSession(it) }

        val plan = decidePlayback(version, videoStream, selectedAudio, selectedSub, req)
        val plexPlatform = if (isWeb) "Chrome" else "Android"
        val unisonSid = "vs-" + UUID.randomUUID().toString().replace("-", "").take(16)
        val plexSid = "unison-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val now = clock()

        val streamUrl: String
        val mimeType: String
        var transcodeQuery = ""

        if (plan.directPlay) {
            streamUrl = "/api/video/parts/${version.partId}"
            mimeType = containerMime(version.container)
        } else {
            // If the user explicitly changed audio or picked a burned-in subtitle, tell Plex which stream to use on the part.
            val partSelectParams = LinkedHashMap<String, String>()
            if (req.audioStreamId != null && selectedAudio != null) partSelectParams["audioStreamID"] = selectedAudio.id
            if (plan.subtitleMode == "burn" && selectedSub != null) partSelectParams["subtitleStreamID"] = selectedSub.id
            if (partSelectParams.isNotEmpty()) {
                partSelectParams["allParts"] = "1"
                runCatching {
                    http.send(plexReq("/library/parts/${version.partId}", partSelectParams, acceptJson = false, platform = plexPlatform, method = "PUT"), HttpResponse.BodyHandlers.discarding())
                }
            }

            val (maxBitrate, maxRes) = qualityTarget(req.quality, req.caps.maxBitrateKbps)
            val subParam = when (plan.subtitleMode) {
                "burn" -> "burn"
                else -> "none"
            }
            val tParams = linkedMapOf(
                "path" to "/library/metadata/${detail.backendId}",
                "mediaIndex" to versionIndex.toString(),
                "partIndex" to "0",
                "protocol" to "hls",
                "fastSeek" to "1",
                "directPlay" to "0",
                "directStream" to "1",
                "directStreamAudio" to "1",
                "location" to "lan",
                "videoQuality" to "100",
                "subtitles" to subParam,
                "session" to plexSid,
                "X-Plex-Session-Identifier" to plexSid,
            )
            if (maxBitrate > 0) tParams["maxVideoBitrate"] = maxBitrate.toString()
            if (maxRes.isNotBlank()) tParams["videoResolution"] = maxRes
            if (req.startMs > 0) tParams["offset"] = (req.startMs / 1000L).toString()

            // Register the session with Plex's decision endpoint using a recognized Plex platform profile.
            getJson("/video/:/transcode/universal/decision", tParams, platform = plexPlatform)
            transcodeQuery = tParams.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            streamUrl = "/api/video/sessions/$unisonSid/master.m3u8"
            mimeType = "application/vnd.apple.mpegurl"
        }

        val active = ActiveSession(
            unisonId = unisonSid,
            plexSessionId = plexSid,
            plexPlatform = plexPlatform,
            userId = userId,
            deviceId = deviceId,
            plexItemKey = detail.backendId,
            canonicalId = detail.id,
            showCanonical = detail.showId,
            kind = detail.kind,
            mode = if (plan.directPlay) "direct" else "transcode",
            partId = version.partId,
            durationMs = detail.durationMs,
            transcodeQuery = transcodeQuery,
            startedMs = now,
            lastActiveMs = now,
            lastPositionMs = req.startMs,
        )
        sessions[unisonSid] = active

        return VideoPlaybackAnswer(
            sessionId = unisonSid,
            itemId = detail.id,
            mode = active.mode,
            streamUrl = streamUrl,
            mimeType = mimeType,
            versionId = version.id,
            partId = version.partId,
            durationMs = detail.durationMs,
            startMs = req.startMs,
            audioTracks = audioStreams,
            subtitleTracks = subStreams,
            selectedAudioId = selectedAudio?.id,
            selectedSubtitleId = selectedSub?.id,
            chapters = detail.chapters,
            markers = detail.markers,
            trickplayUrl = if (version.hasTrickplay) "/api/video/trickplay/${version.partId}" else null,
            playbackInfo = VideoPlaybackInfo(
                mode = active.mode,
                backend = id,
                reason = plan.reason,
                container = if (plan.directPlay) version.container else "hls",
                videoCodec = videoStream?.codec ?: version.videoCodec,
                resolution = version.resolution,
                hdr = videoStream?.hdr.orEmpty(),
                audioCodec = selectedAudio?.codec ?: version.audioCodec,
                audioChannels = selectedAudio?.channels ?: version.audioChannels,
                subtitleMode = plan.subtitleMode,
                bitrateKbps = version.bitrateKbps,
            ),
            nextEpisode = detail.nextEpisode,
        )
    }

    private data class Plan(val directPlay: Boolean, val subtitleMode: String, val reason: String)

    private fun decidePlayback(
        version: VideoMediaVersion,
        video: VideoStreamTrack?,
        audio: VideoStreamTrack?,
        sub: VideoStreamTrack?,
        req: VideoPlaybackRequest,
    ): Plan {
        val isWeb = req.caps.platform.equals("web", ignoreCase = true)
        val subCodec = sub?.codec?.lowercase().orEmpty()
        val subMode = when {
            sub == null -> "off"
            sub.externalUrl != null && subCodec in setOf("ass", "ssa") -> "ass-client"
            sub.externalUrl != null && subCodec in setOf("srt", "vtt", "webvtt", "subrip") -> "webvtt"
            !isWeb && subCodec in setOf("srt", "vtt", "webvtt", "subrip", "ass", "ssa", "pgs", "hdmv_pgs_subtitle", "vobsub") -> "native"
            isWeb && subCodec in setOf("pgs", "hdmv_pgs_subtitle", "vobsub") -> "burn"
            subCodec in req.caps.nativeSubtitles.map { it.lowercase() } -> "native"
            else -> "burn"
        }
        if (req.quality != "original") {
            return Plan(false, subMode, "Quality capped to ${req.quality}")
        }
        if (req.caps.maxBitrateKbps > 0 && version.bitrateKbps > req.caps.maxBitrateKbps) {
            return Plan(false, subMode, "Bitrate exceeds ${req.caps.maxBitrateKbps} kbps limit")
        }
        if (subMode == "burn") {
            return Plan(false, "burn", "Image subtitle ($subCodec) requires burn-in on web")
        }
        val container = version.container.lowercase()
        val vCodec = (video?.codec ?: version.videoCodec).lowercase()
        val aCodec = (audio?.codec ?: version.audioCodec).lowercase()
        val supportedContainers = req.caps.containers.map { it.lowercase() }.ifEmpty {
            if (isWeb) listOf("mp4", "webm") else listOf("mkv", "mp4", "webm", "mov", "mpegts")
        }
        val supportedVideo = req.caps.videoCodecs.map { it.lowercase() }.ifEmpty {
            if (isWeb) listOf("h264", "vp9", "av1") else listOf("h264", "hevc", "h265", "av1", "vp9")
        }
        val supportedAudio = req.caps.audioCodecs.map { it.lowercase() }.ifEmpty {
            if (isWeb) listOf("aac", "opus", "mp3", "flac") else listOf("aac", "opus", "mp3", "flac", "ac3", "eac3", "dts", "dca", "truehd")
        }
        if (container !in supportedContainers) return Plan(false, subMode, "Container $container not directly playable on ${req.caps.platform}")
        if (vCodec.isNotBlank() && vCodec !in supportedVideo) return Plan(false, subMode, "Video codec $vCodec not supported directly")
        if (aCodec.isNotBlank() && aCodec !in supportedAudio) return Plan(false, subMode, "Audio codec $aCodec requires conversion")
        if (isWeb && (audio?.channels ?: 2) > 2 && aCodec !in listOf("aac", "opus")) return Plan(false, subMode, "Multichannel $aCodec downmixed for browser")
        return Plan(true, subMode, "Direct Play")
    }

    private fun qualityTarget(quality: String, capBitrate: Int): Pair<Int, String> {
        val (qBit, qRes) = when (quality) {
            "1080p" -> 8000 to "1920x1080"
            "720p" -> 4000 to "1280x720"
            "480p" -> 1500 to "854x480"
            else -> 20000 to "1920x1080"
        }
        val effective = if (capBitrate in 1 until qBit) capBitrate else qBit
        return effective to qRes
    }

    override fun heartbeat(sessionId: String, userId: Long, positionMs: Long, state: String) {
        val s = sessions[sessionId] ?: return
        if (s.userId != userId) return
        val now = clock()
        s.lastActiveMs = now
        s.lastPositionMs = positionMs
        // Keep Plex's transcode session alive without scrobbling (at most once every 15 s).
        if (s.mode == "transcode" && now - s.lastTimelinePingMs >= 15_000L) {
            s.lastTimelinePingMs = now
            runCatching {
                val req = plexReq(
                    "/:/timeline",
                    mapOf(
                        "ratingKey" to s.plexItemKey,
                        "key" to "/library/metadata/${s.plexItemKey}",
                        "state" to state,
                        "time" to positionMs.coerceAtLeast(0L).toString(),
                        "duration" to s.durationMs.coerceAtLeast(0L).toString(),
                        "X-Plex-Session-Identifier" to s.plexSessionId,
                    ),
                    acceptJson = false,
                    timeoutSec = 5,
                    platform = s.plexPlatform,
                )
                http.send(req, HttpResponse.BodyHandlers.discarding())
            }.onFailure { log.debug("Plex timeline keepalive failed: ${it.message}") }
        }
    }

    override fun closePlayback(sessionId: String, userId: Long) {
        val s = sessions[sessionId] ?: return
        if (s.userId != userId) return
        closeSession(s)
    }

    private fun closeSession(s: ActiveSession) {
        if (sessions.remove(s.unisonId) == null) return
        if (s.mode == "transcode") {
            runCatching {
                val req = plexReq(
                    "/video/:/transcode/universal/stop",
                    mapOf("session" to s.plexSessionId, "X-Plex-Session-Identifier" to s.plexSessionId),
                    acceptJson = false,
                    timeoutSec = 5,
                    platform = s.plexPlatform,
                )
                http.send(req, HttpResponse.BodyHandlers.discarding())
            }.onFailure { log.warn("Failed to stop Plex transcode ${s.plexSessionId}: ${it.message}") }
        }
    }

    private fun reapIdleSessions() {
        val cutoff = clock() - 90_000L
        sessions.values.filter { it.lastActiveMs < cutoff }.forEach {
            log.info("Reaping idle Plex session ${it.unisonId} (${it.mode})")
            closeSession(it)
        }
    }

    override fun openDirectStream(partId: String, rangeHeader: String?): ProxiedStream? {
        val safePart = partId.filter { it.isDigit() }
        if (safePart.isEmpty()) return null
        val hdrs = if (!rangeHeader.isNullOrBlank()) mapOf("Range" to rangeHeader) else emptyMap()
        val resp = http.send(
            plexReq("/library/parts/$safePart/file", acceptJson = false, extraHeaders = hdrs, timeoutSec = 30),
            HttpResponse.BodyHandlers.ofInputStream(),
        )
        if (resp.statusCode() !in listOf(200, 206)) {
            resp.body().close()
            return null
        }
        return ProxiedStream(
            status = resp.statusCode(),
            contentType = resp.headers().firstValue("Content-Type").orElse("application/octet-stream"),
            contentLength = resp.headers().firstValue("Content-Length").map { it.toLongOrNull() }.orElse(null),
            contentRange = resp.headers().firstValue("Content-Range").orElse(null),
            acceptRanges = resp.headers().firstValue("Accept-Ranges").orElse("bytes"),
            body = resp.body(),
        )
    }

    override fun openHlsAsset(sessionId: String, userId: Long, subpath: String): ProxiedStream? {
        val s = sessions[sessionId] ?: return null
        if (s.userId != userId || s.mode != "transcode") return null
        val clean = subpath.trimStart('/')
        if (clean.isEmpty() || ".." in clean || "://" in clean || clean.startsWith("/") || '\\' in clean) return null
        s.lastActiveMs = clock()
        val targetPath = if (clean == "master.m3u8") {
            "/video/:/transcode/universal/start.m3u8?${s.transcodeQuery}"
        } else {
            "/video/:/transcode/universal/$clean"
        }
        val resp = http.send(
            plexReq(targetPath, acceptJson = false, extraHeaders = mapOf("X-Plex-Session-Identifier" to s.plexSessionId), timeoutSec = 30, platform = s.plexPlatform),
            HttpResponse.BodyHandlers.ofInputStream(),
        )
        if (resp.statusCode() !in 200..299) {
            resp.body().close()
            return null
        }
        val ct = when {
            clean.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            clean.endsWith(".ts") -> "video/mp2t"
            clean.endsWith(".m4s") || clean.endsWith(".mp4") -> "video/mp4"
            clean.endsWith(".vtt") -> "text/vtt; charset=utf-8"
            else -> resp.headers().firstValue("Content-Type").orElse("application/octet-stream")
        }
        return ProxiedStream(
            status = resp.statusCode(),
            contentType = ct,
            contentLength = resp.headers().firstValue("Content-Length").map { it.toLongOrNull() }.orElse(null),
            contentRange = null,
            acceptRanges = null,
            body = resp.body(),
        )
    }

    override fun fetchSubtitle(streamId: String): VideoSubtitlePayload? {
        val safeId = streamId.filter { it.isDigit() }
        if (safeId.isEmpty()) return null
        val resp = http.send(plexReq("/library/streams/$safeId", acceptJson = false), HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() != 200) return null
        val text = resp.body().toString(Charsets.UTF_8)
        return if (text.contains("[Script Info]")) {
            VideoSubtitlePayload("text/x-ssa; charset=utf-8", resp.body())
        } else {
            val vtt = VideoHelpers.srtToVtt(text)
            VideoSubtitlePayload("text/vtt; charset=utf-8", vtt.toByteArray(Charsets.UTF_8))
        }
    }

    override fun fetchArtwork(artRef: String, width: Int): VideoArtworkPayload? {
        val rawPath = decodeArtRef(artRef) ?: return null
        val w = bucketArtWidth(width)
        val h = (w * 3) / 2
        val key = VideoHelpers.shortHash("$rawPath@$w")
        val cached = File(artCacheDir, "$key.jpg")
        val etag = "\"$key\""
        if (cached.isFile && cached.length() > 0) {
            val now = clock()
            if (now - cached.lastModified() > 60_000L) runCatching { cached.setLastModified(now) }
            return VideoArtworkPayload("image/jpeg", cached.readBytes(), etag)
        }
        val params = mapOf(
            "width" to w.toString(),
            "height" to h.toString(),
            "minSize" to "1",
            "upscale" to "1",
            "url" to rawPath,
        )
        val resp = http.send(plexReq("/photo/:/transcode", params, acceptJson = false), HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() != 200 || resp.body().isEmpty()) return null
        val ct = resp.headers().firstValue("Content-Type").orElse("image/jpeg")
        runCatching {
            cached.writeBytes(resp.body())
            evictArtCache()
        }
        return VideoArtworkPayload(ct, resp.body(), etag)
    }

    private fun bucketArtWidth(width: Int): Int = ART_WIDTHS.firstOrNull { it >= width } ?: ART_WIDTHS.last()

    private fun evictArtCache() = synchronized(artCacheLock) {
        val files = artCacheDir.listFiles { f -> f.isFile } ?: return
        var count = files.size
        var totalBytes = files.sumOf { it.length() }
        if (count <= MAX_ART_FILES && totalBytes <= MAX_ART_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (count <= MAX_ART_FILES && totalBytes <= MAX_ART_BYTES) break
            val len = f.length()
            if (f.delete()) {
                count--
                totalBytes -= len
            }
        }
    }

    companion object {
        private val ART_WIDTHS = intArrayOf(240, 480, 720, 1280, 1920)
        private const val MAX_ART_FILES = 2000
        private const val MAX_ART_BYTES = 500L * 1024 * 1024
    }

    override fun trickplayManifest(partId: String): VideoTrickplayManifest? {
        val parsed = loadBif(partId) ?: return null
        val (multMs, frames) = parsed
        val cues = frames.mapIndexed { idx, (ts, _) ->
            val end = frames.getOrNull(idx + 1)?.first ?: (ts + multMs)
            VideoTrickplayCue(idx, ts, end)
        }
        return VideoTrickplayManifest(partId, multMs, frames.size, cues)
    }

    override fun trickplayFrame(partId: String, index: Int): ByteArray? {
        val (_, frames) = loadBif(partId) ?: return null
        return frames.getOrNull(index)?.second
    }

    private fun loadBif(partId: String): Pair<Long, List<Pair<Long, ByteArray>>>? {
        val safePart = partId.filter { it.isDigit() }
        if (safePart.isEmpty()) return null
        bifCache[safePart]?.let { return it }
        val resp = http.send(plexReq("/library/parts/$safePart/indexes/sd", acceptJson = false), HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() != 200) return null
        val parsed = VideoHelpers.parseBif(resp.body()) ?: return null
        if (bifCache.size > 16) bifCache.clear()
        bifCache[safePart] = parsed
        return parsed
    }

    override fun close() {
        closed = true
        reaper.interrupt()
        sessions.values.toList().forEach { closeSession(it) }
    }

    private data class ArtSet(val poster: String?, val backdrop: String?, val clearLogo: String?, val still: String?)

    private fun artUrl(plexPath: String?): String? {
        if (plexPath.isNullOrBlank() || !plexPath.startsWith("/")) return null
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(plexPath.toByteArray(Charsets.UTF_8))
        return "/api/video/art/$encoded"
    }

    private fun decodeArtRef(ref: String): String? = runCatching {
        val path = String(Base64.getUrlDecoder().decode(ref), Charsets.UTF_8)
        if (!path.startsWith("/library/") || ".." in path || "://" in path) null else path
    }.getOrNull()

    private fun extractImages(obj: JSONObject): ArtSet {
        var poster: String? = null
        var backdrop: String? = null
        var clearLogo: String? = null
        var still: String? = null
        obj.optJSONArray("Image")?.let { arr ->
            for (i in 0 until arr.length()) {
                val img = arr.getJSONObject(i)
                val url = artUrl(img.optString("url")) ?: continue
                when (img.optString("type")) {
                    "coverPoster" -> if (poster == null) poster = url
                    "background" -> if (backdrop == null) backdrop = url
                    "clearLogo" -> if (clearLogo == null) clearLogo = url
                    "snapshot" -> if (still == null) still = url
                }
            }
        }
        val kind = obj.optString("type")
        if (kind == "episode") {
            if (still == null) still = artUrl(obj.optString("thumb"))
            if (poster == null) poster = artUrl(obj.optString("grandparentThumb"))
        } else {
            if (poster == null) poster = artUrl(obj.optString("thumb"))
        }
        if (backdrop == null) backdrop = artUrl(obj.optString("art"))
        return ArtSet(poster, backdrop, clearLogo, still)
    }

    private fun extractExternalIds(obj: JSONObject): VideoExternalIds {
        val list = ArrayList<String>()
        obj.optJSONArray("Guid")?.let { arr ->
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i).optString("id"))
        }
        return VideoHelpers.parseGuids(list)
    }

    private fun extractTagList(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.getJSONObject(it).optString("tag").takeIf(String::isNotBlank) }
    }

    private fun extractVersions(obj: JSONObject): List<VideoMediaVersion> {
        val mediaArr = obj.optJSONArray("Media") ?: return emptyList()
        val out = ArrayList<VideoMediaVersion>(mediaArr.length())
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            val part = m.optJSONArray("Part")?.optJSONObject(0) ?: continue
            val partId = part.optString("id")
            val streams = ArrayList<VideoStreamTrack>()
            part.optJSONArray("Stream")?.let { sArr ->
                for (j in 0 until sArr.length()) {
                    val s = sArr.getJSONObject(j)
                    val kind = when (s.optInt("streamType")) {
                        1 -> "video"
                        2 -> "audio"
                        3 -> "subtitle"
                        else -> continue
                    }
                    val sId = s.optString("id")
                    val codec = s.optString("codec").lowercase()
                    val hdr = when {
                        s.optBoolean("DOVIPresent", false) -> "DV"
                        s.optString("colorTrc").equals("smpte2084", true) -> "HDR10"
                        s.optString("colorTrc").equals("arib-std-b67", true) -> "HLG"
                        else -> ""
                    }
                    val hasExternalKey = kind == "subtitle" && s.optString("key").isNotBlank()
                    streams.add(
                        VideoStreamTrack(
                            id = sId,
                            kind = kind,
                            codec = codec,
                            title = s.optString("extendedDisplayTitle").ifBlank { s.optString("displayTitle") },
                            language = s.optString("language").ifBlank { s.optString("languageCode") },
                            profile = s.optString("profile"),
                            bitDepth = s.optInt("bitDepth", 0),
                            hdr = hdr,
                            width = s.optInt("width", 0),
                            height = s.optInt("height", 0),
                            channels = s.optInt("channels", 0),
                            isDefault = s.optBoolean("default", false),
                            isForced = s.optBoolean("forced", false),
                            isSelected = s.optBoolean("selected", false),
                            externalUrl = if (hasExternalKey) "/api/video/subtitles/$sId" else null,
                            canDirectRenderWeb = hasExternalKey && codec in setOf("srt", "vtt", "webvtt", "subrip", "ass", "ssa"),
                        ),
                    )
                }
            }
            val resRaw = m.optString("videoResolution")
            val res = when (resRaw.lowercase()) {
                "4k" -> "4K"
                "1080", "720", "480" -> "${resRaw}p"
                else -> resRaw
            }
            val hdrTag = streams.firstOrNull { it.kind == "video" }?.hdr.orEmpty()
            val label = listOfNotNull(res.takeIf { it.isNotBlank() }, hdrTag.takeIf { it.isNotBlank() }, m.optString("videoCodec").uppercase().takeIf { it.isNotBlank() }).joinToString(" ")
            out.add(
                VideoMediaVersion(
                    id = m.optString("id"),
                    partId = partId,
                    label = label.ifBlank { "Version ${i + 1}" },
                    container = part.optString("container").ifBlank { m.optString("container") },
                    resolution = res,
                    videoCodec = m.optString("videoCodec"),
                    audioCodec = m.optString("audioCodec"),
                    audioChannels = m.optInt("audioChannels", 2),
                    bitrateKbps = m.optInt("bitrate", 0),
                    sizeBytes = part.optLong("size", 0L),
                    durationMs = part.optLong("duration", m.optLong("duration", 0L)),
                    hasTrickplay = part.optString("indexes") == "sd",
                    streams = streams,
                ),
            )
        }
        return out
    }

    private fun badgeOf(v: VideoMediaVersion?): String {
        if (v == null) return ""
        val hdr = v.streams.firstOrNull { it.kind == "video" }?.hdr.orEmpty()
        return listOfNotNull(v.resolution.takeIf { it.isNotBlank() }, hdr.takeIf { it.isNotBlank() }).joinToString(" ")
    }

    private fun toSummary(obj: JSONObject, libraryId: String): VideoSummary {
        val kind = obj.optString("type")
        val rk = obj.optString("ratingKey")
        val ids = extractExternalIds(obj)
        val canonical = VideoHelpers.canonicalId(kind, ids, "plex:$rk")
        val versions = extractVersions(obj)
        val badge = badgeOf(versions.firstOrNull())
        val images = extractImages(obj)
        val title = obj.optString("title")
        val showKey = obj.optString("grandparentRatingKey").takeIf { it.isNotBlank() }
        val showCanonical = showKey?.let { store.canonicalForPlexKey(it) ?: "show:ref:${VideoHelpers.shortHash("plex:$it")}" }
        val seasonNum = if (obj.has("parentIndex")) obj.optInt("parentIndex") else null
        val epNum = if (obj.has("index")) obj.optInt("index") else null
        val durationMs = obj.optLong("duration", versions.firstOrNull()?.durationMs ?: 0L)
        val subtitle = when (kind) {
            "episode" -> if (seasonNum != null && epNum != null) "S$seasonNum E$epNum · $title" else title
            "show" -> "${obj.optInt("childCount", 0)} seasons"
            else -> listOfNotNull(obj.optInt("year", 0).takeIf { it > 0 }?.toString(), badge.takeIf { it.isNotBlank() }).joinToString(" · ")
        }
        store.upsertIdentity(
            VideoStore.IdentityRecord(
                canonicalId = canonical,
                kind = kind,
                showCanonical = showCanonical,
                seasonNum = seasonNum,
                episodeNum = epNum,
                externalIds = ids,
                plexKey = rk,
                title = if (kind == "episode") obj.optString("grandparentTitle").ifBlank { title } else title,
                subtitle = subtitle,
                badge = badge,
                artwork = images.still ?: images.backdrop ?: images.poster,
                durationMs = durationMs,
            ),
        )
        return VideoSummary(
            id = canonical,
            backendId = rk,
            kind = kind,
            libraryId = obj.optString("librarySectionID").ifBlank { libraryId },
            title = title,
            subtitle = subtitle,
            year = obj.optInt("year", 0),
            durationMs = durationMs,
            contentRating = obj.optString("contentRating"),
            badge = badge,
            poster = images.poster,
            backdrop = images.backdrop,
            clearLogo = images.clearLogo,
            still = images.still,
            showId = showCanonical,
            showTitle = obj.optString("grandparentTitle").takeIf { it.isNotBlank() },
            seasonNum = seasonNum,
            episodeNum = epNum,
            seasonCount = obj.optInt("childCount", 0),
            episodeCount = obj.optInt("leafCount", 0),
            addedAt = obj.optLong("addedAt", 0L) * 1000L,
        )
    }

    private fun containerMime(container: String) = when (container.lowercase()) {
        "mp4", "m4v", "mov" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        else -> "application/octet-stream"
    }
}
