package dev.unison.server.video

import dev.unison.server.HouseholdPolicy
import java.io.*
import java.nio.file.Files
import java.util.UUID
import java.util.Locale
import java.util.concurrent.*
import org.json.JSONObject

/** Standalone test player. A single volatile swap publishes catalog and profile views together. */
internal class PreviewVideoBackend(val root: File, val manifest: File, private val store: VideoStore) : VideoBackend {
    override val id = "preview"
    private inner class Generation(val catalog: PreviewCatalog, val revision: Long) {
        val profiles = PreviewProfiles(store, catalog, revision)
        fun profilesFor(policy: HouseholdPolicy) = if (!policy.restricted) profiles
            else PreviewProfiles(store, catalog.visible(policy), revision, initialize = false)
    }
    @Volatile private var current = Generation(PreviewCatalog(manifest, root, store), 0)
    val catalog get() = current.catalog
    val profiles get() = current.profiles
    val revision get() = current.revision
    fun profilesFor(policy: HouseholdPolicy) = current.profilesFor(policy)
    fun prepare(input: org.json.JSONArray, time: Long): () -> Unit {
        val next = Generation(PreviewCatalog(input, root, store), time)
        check(next.catalog.titles.isNotEmpty() || input.length() == 0)
        return { current = next }
    }
    override fun health() = VideoBackendHealth(true, "Read-only catalog")
    override fun libraries() = catalog.libraries()
    override fun listItems(kind: String, query: VideoListQuery) = catalog.listItems(kind, query)
    override fun recentlyAdded(limit: Int) = catalog.recentlyAdded(limit)
    override fun search(query: String, limit: Int) = catalog.search(query, limit)
    override fun itemDetail(idOrBackendKey: String) = catalog.itemDetail(idOrBackendKey)
    override fun seasons(showIdOrKey: String) = catalog.seasons(showIdOrKey)
    override fun episodes(showIdOrKey: String, seasonNum: Int) = catalog.episodes(showIdOrKey, seasonNum)
    override fun listCollections(libraryId: String?) = emptyList<VideoCollection>()
    override fun collectionItems(collectionId: String): VideoCollectionDetail? = null
    override fun fetchSubtitle(streamId: String): VideoSubtitlePayload? = null
    override fun fetchArtwork(artRef: String, width: Int): VideoArtworkPayload? = null
    override fun trickplayManifest(partId: String): VideoTrickplayManifest? = null
    override fun trickplayFrame(partId: String, index: Int): ByteArray? = null

    private data class Probe(val duration: Long, val video: PreviewSource, val audio: List<VideoStreamTrack>, val subtitles: List<VideoStreamTrack>, val chapters: org.json.JSONArray?)
    private val probeLimit = Semaphore(2)
    private fun probe(file: File): Probe {
        check(probeLimit.tryAcquire(8, TimeUnit.SECONDS)) { "Player busy" }
        try {
            val p = ProcessBuilder("ffprobe", "-v", "error", "-protocol_whitelist", "file",
                "-show_entries", "format=duration,bit_rate:stream=index,codec_type,codec_name,channels,profile,pix_fmt,width,height,color_transfer,codec_tag_string:stream_tags=language,title:stream_disposition=default,forced,hearing_impaired,attached_pic:chapter=start_time,end_time:chapter_tags=title",
                "-of", "json", file.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val timeout = cleanup.schedule({ p.destroyForcibly() }, 15, TimeUnit.SECONDS)
            val data = try {
                p.inputStream.use { it.readNBytes(1024 * 1024) }.also {
                    check(p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0) { "Could not read this video" }
                }
            } finally {
                timeout.cancel(false)
                if (p.isAlive) p.destroyForcibly()
            }
            val obj = JSONObject(data.decodeToString())
            val streams = obj.getJSONArray("streams")
            val audio = mutableListOf<VideoStreamTrack>()
            val subs = mutableListOf<VideoStreamTrack>()
            var picture: JSONObject? = null
            for (i in 0 until streams.length()) {
                val stream = streams.getJSONObject(i)
                val name = stream.optString("codec_name")
                when (stream.optString("codec_type")) {
                    "subtitle" -> PreviewSubtitles.embedded(stream)?.let(subs::add)
                    "video" -> if (picture == null && stream.optJSONObject("disposition")?.optInt("attached_pic") != 1) picture = stream
                    "audio" -> {
                        val lang = stream.optJSONObject("tags")?.optString("language").orEmpty()
                        val channels = stream.optInt("channels")
                        val default = stream.optJSONObject("disposition")?.optInt("default") == 1
                        audio += VideoStreamTrack("a" + audio.size, "audio", name, "$lang $name · $channels ch".trim(),
                            lang, profile = stream.optString("profile"), channels = channels, isDefault = default)
                    }
                }
            }
            val v = requireNotNull(picture) { "No video track" }
            val format = obj.getJSONObject("format")
            val video = PreviewSource(file.extension.lowercase().let { if (it == "m4v") "mp4" else it },
                v.optString("codec_name"), v.optString("pix_fmt"), v.optString("profile"), v.optInt("width"),
                v.optInt("height"), (format.optLong("bit_rate") / 1000).toInt(), audio.size,
                v.optString("color_transfer"), v.optString("codec_tag_string"))
            return Probe((format.optDouble("duration", 0.0) * 1000).toLong(), video, audio, subs, obj.optJSONArray("chapters"))
        } finally { probeLimit.release() }
    }

    private val sessions = ConcurrentHashMap<String, PreviewSession>()
    fun activeSessions() = org.json.JSONArray().also { list ->
        sessions.values.forEach { session ->
            val diag = session.diagnostics() ?: return@forEach
            list.put(JSONObject().put("title", session.displayTitle).put("mode", diag.mode)
                .put("video", diag.rendition).put("audio", session.audioFormat).put("encoder", diag.engine)
                .put("ageSeconds", (System.currentTimeMillis() - session.started).coerceAtLeast(0) / 1000))
        }
    }

    /** Inspect only regular files from the read-only inventory. Leave probe slots for viewers. */
    fun inspect(path: String): JSONObject {
        require(path.startsWith("TV/") || path.startsWith("Movies/"))
        require(path.split('/').none { it == "." || it == ".." || it.isBlank() || '\\' in it })
        val base = root.toPath().toAbsolutePath().normalize()
        val file = base.resolve(path).normalize()
        require(file.startsWith(base) && Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        var cursor = file.root
        for (part in file) {
            cursor = cursor.resolve(part)
            require(!Files.isSymbolicLink(cursor))
        }
        require(file.toRealPath() == file && probeLimit.availablePermits() == 2)
        val media = probe(file.toFile())
        require(media.duration in 1..86_400_000)
        val v = media.video
        val a = media.audio.firstOrNull()
        return JSONObject().put("durationMs", media.duration).put("video", v.codec)
            .put("width", v.width).put("height", v.height).put("bitrateKbps", v.bitrate)
            .put("audio", a?.codec.orEmpty()).put("channels", a?.channels ?: 0)
            .put("hdr", v.transfer in setOf("smpte2084", "arib-std-b67"))
    }
    private val encoders = Semaphore(2, true)
    private val cleanup = Executors.newScheduledThreadPool(3) { r -> Thread(r, "preview-reaper").apply { isDaemon = true } }
    private val timeline = PreviewTimeline(cleanup, { catalog.file(it) }) { encoders.availablePermits() > 0 }
    init {
        cleanup.scheduleWithFixedDelay({
            for ((key, session) in sessions) {
                if (System.currentTimeMillis() - session.touched > 600_000 && sessions.remove(key, session)) session.close()
            }
        }, 30, 30, TimeUnit.SECONDS)
    }

    override fun openPlayback(userId: Long, deviceId: String, itemIdOrKey: String, req: VideoPlaybackRequest): VideoPlaybackAnswer {
        return openForDevice(userId, deviceId, deviceId, itemIdOrKey, req, null)
    }

    fun openForDevice(userId: Long, deviceKey: String, playbackKey: String, itemIdOrKey: String,
                      req: VideoPlaybackRequest, policy: HouseholdPolicy?): VideoPlaybackAnswer {
        val generation = current
        val catalog = if (policy == null) generation.catalog else generation.catalog.visible(policy)
        val item = requireNotNull(catalog.itemDetail(itemIdOrKey)) { "Select a movie or episode" }
        val version = requireNotNull(PreviewVersions.select(item.versions, req)) { "Version unavailable" }
        val file = requireNotNull(catalog.file(version.partId)) { "File is no longer available" }
        val probe = probe(file)
        val duration = probe.duration.takeIf { it in 1..86_400_000 } ?: version.durationMs
        require(duration in 1..86_400_000)
        val profile = generation.profiles.get(userId, "")
        val audio = profile.chooseAudio(probe.audio, req.audioStreamId)
        val index = probe.audio.indexOf(audio).coerceAtLeast(0)
        val sid = UUID.randomUUID().toString()
        val subs = (SidecarSubtitles.tracks(file) + probe.subtitles).map { PreviewSubtitles.link(sid, it) }
        val selected = if (!req.subtitleStreamId.isNullOrBlank()) {
            subs.firstOrNull { it.id == req.subtitleStreamId }
        } else profile.chooseSubtitle(subs) { SidecarSubtitles.read(file, it) != null }
        val burn = selected?.takeUnless { it.canDirectRenderWeb }?.id?.removePrefix("emb")?.toIntOrNull()
        val src = probe.video
        var plan = PreviewPlanner.choose(src, audio, req, burn != null, profile.hdrMode)
        val copy = if (plan.mode in setOf("remux", "audio")) {
            val cuts = MatroskaCues.read(file, duration)?.let { PreviewPlanner.boundaries(it, duration, file.length()) }
            if (cuts == null) {
                plan = PreviewPlan("transcode", "No usable keyframe index for seeking", if (audio == null) 0 else 2)
                null
            } else PreviewCopyStream(cuts, index, if (plan.mode == "audio") plan.channels else 0, encoders, cleanup) {
                catalog.file(version.partId)
            }
        } else null
        val direct = plan.mode == "direct"
        val mode = if (direct) "direct" else "transcode"
        val height = when (req.quality) { "480p" -> 480; "1080p" -> 1080; else -> 720 }
        // Close any older playback session for this user on the same device before enforcing the global cap.
        sessions.forEach { (existingId, existing) ->
            if (existing.user == userId && existing.deviceKey == deviceKey && sessions.remove(existingId, existing)) {
                existing.close()
            }
        }
        check(sessions.size < 24) { "Close an existing playback session first" }
        val gpu = plan.mode == "transcode" && System.getenv("UNISON_PREVIEW_NVENC") == "1"
        val engine = PreviewEncoder.engine(gpu, src, burn != null)
        val levels = if (plan.mode == "transcode" && req.quality in setOf("original", "adaptive"))
            PreviewLadder.select(src, req.caps, gpu, burn != null) else emptyList()
        val reason = buildList {
            if (levels.isNotEmpty()) add("Adaptive up to " + levels.last().height + "p")
            if (gpu) add(if (engine == PreviewEncoder.Engine.CUDA) "NVIDIA auto" else "NVENC auto")
            if (plan.mode == "transcode" && PreviewEncoder.toneMap(src)) add("HDR to SDR")
            if (burn != null || (req.quality != "adaptive" && (!PreviewEncoder.toneMap(src) || req.quality != "original")))
                add(plan.reason)
        }.joinToString(" · ")
        val chapters = PreviewChapters.parse(probe.chapters, duration)
        val guide = PreviewGuide(version.partId, duration, src, PreviewChapters.markers(chapters, duration), catalog.peer(version.partId))
        val session = PreviewSession(userId, duration, height, index, encoders, cleanup, subs, burn, direct, copy, src, engine, levels, plan.mode, guide,
            deviceKey = deviceKey, playbackKey = playbackKey, itemId = item.id,
            displayTitle = listOfNotNull(item.showTitle, item.title).joinToString(" · "), audioFormat = audio?.codec.orEmpty()) {
            catalog.file(version.partId)
        }
        sessions[sid] = session
        val info = VideoPlaybackInfo(plan.mode, id, reason,
            if (direct) src.container else "mpegts", if (direct) src.codec else "h264",
            if (levels.isNotEmpty()) "Adaptive" else if (plan.mode == "transcode") "$height" + "p" else src.height.toString() + "p",
            hdr = if (direct && PreviewEncoder.toneMap(src)) req.caps.hdr else "",
            audioCodec = if (audio == null) "" else if (direct) audio.codec else "aac", audioChannels = plan.channels,
            subtitleMode = when { burn != null -> "burn"; selected != null -> "webvtt"; else -> "off" },
            bitrateKbps = if (plan.mode == "transcode") 0 else src.bitrate)
        return VideoPlaybackAnswer(sid, item.id, mode,
            if (direct) "/api/video/parts/$sid" else "/api/video/sessions/$sid/" +
                (if (levels.isNotEmpty()) "master.m3u8" else "index.m3u8"),
            if (direct) videoMime(file) else "application/vnd.apple.mpegurl", version.id, version.partId,
            duration, req.startMs.coerceIn(0L, duration - 1), probe.audio, subs, audio?.id, selected?.id,
            chapters, timeline.markers(guide), "/api/video/sessions/$sid/timeline", info, item.nextEpisode)
    }

    fun revokeDevice(key: String) {
        sessions.forEach { (sid, session) ->
            if (session.deviceKey == key && sessions.remove(sid, session)) session.close()
        }
    }

    fun deviceStreams(key: String) = sessions.values.count { it.deviceKey == key && it.isOpen() }

    fun authorized(sid: String, uid: Long, playbackKey: String, policy: HouseholdPolicy): Boolean {
        val session = owned(sid, uid) ?: return false
        val view = catalog
        return session.playbackKey == playbackKey && view.allowed(session.itemId, policy) &&
            session.guide?.let { guide ->
                view.allowedPart(guide.part, policy) && (guide.peer?.let { view.allowedPart(it.part, policy) } ?: true)
            } == true
    }

    // A catalog part is a shared identity, so direct URLs carry the playback grant instead.
    override fun openDirectStream(partId: String, rangeHeader: String?): ProxiedStream? {
        val session = sessions[partId] ?: return null
        val part = session.directPart() ?: return null
        val file = catalog.file(part) ?: return null
        if (file.extension.lowercase() !in setOf("mp4", "m4v", "mkv")) return null
        session.touched = System.currentTimeMillis()
        val stream = rangedVideo(file, rangeHeader)
        return stream.copy(body = object : FilterInputStream(stream.body) {
            override fun read(): Int = if (session.isOpen()) super.read() else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!session.isOpen()) return -1
                session.touched = System.currentTimeMillis()
                return super.read(b, off, len)
            }
        })
    }

    override fun openHlsAsset(sessionId: String, userId: Long, subpath: String): ProxiedStream? =
        sessions[sessionId]?.takeIf { it.user == userId }?.asset(subpath)

    fun diagnostics(sessionId: String, userId: Long): PreviewDiagnostics? =
        sessions[sessionId]?.takeIf { it.user == userId }?.diagnostics()

    private fun owned(sid: String, user: Long) = sessions[sid]?.takeIf { it.user == user && it.isOpen() }

    fun timeline(sid: String, user: Long) = owned(sid, user)?.guide?.manifest()

    fun thumbnail(sid: String, user: Long, index: Int): ByteArray? {
        val session = owned(sid, user) ?: return null
        return timeline.frame(session.guide ?: return null, index, session::isOpen)
    }

    fun markers(sid: String, user: Long): PreviewMarkers? {
        val session = owned(sid, user) ?: return null
        return timeline.poll(session.guide ?: return null, session::isOpen)
    }

    fun captions(sessionId: String, userId: Long, trackId: String, file: String, at: Int?): ByteArray? =
        sessions[sessionId]?.takeIf { it.user == userId }?.captions(trackId, file, at)

    override fun heartbeat(sessionId: String, userId: Long, positionMs: Long, state: String) {
        sessions[sessionId]?.takeIf { it.user == userId }?.touched = System.currentTimeMillis()
    }

    override fun closePlayback(sessionId: String, userId: Long) {
        val session = sessions[sessionId] ?: return
        if (session.user == userId && sessions.remove(sessionId, session)) session.close()
    }

    override fun close() {
        sessions.values.forEach { it.close() }
        sessions.clear()
        timeline.close()
        cleanup.shutdownNow()
    }
}

private fun videoMime(file: File) = if (file.extension.equals("mkv", true)) "video/x-matroska" else "video/mp4"

internal fun rangedVideo(file: File, range: String?): ProxiedStream {
    val size = file.length()
    val type = videoMime(file)
    if (range == null) return ProxiedStream(200, type, size, null, "bytes", file.inputStream())
    fun invalid() = ProxiedStream(416, type, 0, "bytes */$size", "bytes", InputStream.nullInputStream())
    val match = Regex("bytes=([0-9]*)-([0-9]*)").matchEntire(range.trim()) ?: return invalid()
    val (a,b) = match.destructured
    val start = if (a.isEmpty()) (size - (b.toLongOrNull() ?: return invalid())).coerceAtLeast(0)
                else a.toLongOrNull() ?: return invalid()
    val end = if (b.isEmpty() || a.isEmpty()) size - 1 else (b.toLongOrNull() ?: return invalid()).coerceAtMost(size - 1)
    if (start !in 0..end) return invalid()
    val count = end - start + 1
    val input = file.inputStream()
    input.channel.position(start)
    val body = object : FilterInputStream(input) {
        var left = count
        override fun read(): Int = if (left == 0L) -1 else super.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left == 0L) return -1
            return super.read(b, off, minOf(left, len.toLong()).toInt()).also { if (it > 0) left -= it }
        }
    }
    return ProxiedStream(206, type, count, "bytes $start-$end/$size", "bytes", body)
}
