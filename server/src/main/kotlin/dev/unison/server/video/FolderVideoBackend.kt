package dev.unison.server.video

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID

/**
 * Lightweight read-only folder video backend (`UNISON_VIDEO_FOLDER`) for automated tests,
 * local demo libraries (`Start-LocalServer.ps1 -Demo`) and public screenshots without touching Plex.
 *
 * Layout:
 *   `<root>/Movies/<Title> (2024).mp4` (or videos directly in `<root>/`)
 *   `<root>/TV/<Show Name>/Season 01/<Show Name> - S01E01 - <Episode Title>.mp4`
 * Sidecar `.srt`/`.vtt` subtitles and `.jpg`/`.png` posters with matching basenames are picked up automatically.
 */
class FolderVideoBackend(
    private val root: File,
    private val store: VideoStore,
) : VideoBackend {
    override val id: String = "folder"

    private val videoExts = setOf("mp4", "m4v", "mkv", "webm")
    private val epRegex = Regex("""(?i)(?:S(\d{1,2})E(\d{1,3}))(?:\s*[-.]\s*(.+))?$""")
    private val yearRegex = Regex("""\((\d{4})\)\s*$""")

    private data class LocalItem(
        val canonicalId: String,
        val kind: String,
        val title: String,
        val year: Int,
        val file: File,
        val showId: String? = null,
        val showTitle: String? = null,
        val seasonNum: Int? = null,
        val episodeNum: Int? = null,
        val posterFile: File? = null,
        val subtitles: List<Pair<String, File>> = emptyList(),
    )

    private fun scan(): Triple<List<LocalItem>, Map<String, List<LocalItem>>, Map<String, File>> {
        val movies = ArrayList<LocalItem>()
        val tvByShow = LinkedHashMap<String, MutableList<LocalItem>>()
        val filesById = HashMap<String, File>()

        fun sidecars(f: File): Pair<File?, List<Pair<String, File>>> {
            val base = f.nameWithoutExtension
            val dir = f.parentFile ?: return null to emptyList()
            val poster = listOf("$base.jpg", "$base.png", "poster.jpg", "poster.png")
                .map { File(dir, it) }.firstOrNull { it.isFile }
            val subs = dir.listFiles { c ->
                c.isFile && c.nameWithoutExtension.startsWith(base) && c.extension.lowercase() in setOf("srt", "vtt", "ass")
            }?.sortedBy { it.name }?.map { VideoHelpers.shortHash(it.absolutePath) to it }.orEmpty()
            return poster to subs
        }

        val movieDir = File(root, "Movies").takeIf { it.isDirectory } ?: root
        movieDir.listFiles()?.filter { it.isFile && it.extension.lowercase() in videoExts }?.sortedBy { it.name }?.forEach { f ->
            val raw = f.nameWithoutExtension
            val year = yearRegex.find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val title = yearRegex.replace(raw, "").trim()
            val cid = "movie:file:${VideoHelpers.shortHash(f.relativeTo(root).path.replace('\\', '/'))}"
            val (poster, subs) = sidecars(f)
            val partId = VideoHelpers.shortHash("part:${f.absolutePath}")
            filesById[partId] = f
            subs.forEach { (sid, sf) -> filesById[sid] = sf }
            poster?.let { filesById[VideoHelpers.shortHash("art:${it.absolutePath}")] = it }
            store.upsertIdentity(VideoStore.IdentityRecord(cid, "movie", title = title, subtitle = if (year > 0) year.toString() else "", artwork = poster?.let { "/api/video/art/${VideoHelpers.shortHash("art:${it.absolutePath}")}" }))
            movies.add(LocalItem(cid, "movie", title, year, f, posterFile = poster, subtitles = subs))
        }

        val tvRoot = File(root, "TV").takeIf { it.isDirectory }
        tvRoot?.listFiles { d -> d.isDirectory }?.sortedBy { it.name }?.forEach { showDir ->
            val showTitle = yearRegex.replace(showDir.name, "").trim()
            val showId = "show:file:${VideoHelpers.shortHash(showDir.name.lowercase())}"
            val showPoster = listOf("poster.jpg", "poster.png").map { File(showDir, it) }.firstOrNull { it.isFile }
            showPoster?.let { filesById[VideoHelpers.shortHash("art:${it.absolutePath}")] = it }
            store.upsertIdentity(VideoStore.IdentityRecord(showId, "show", title = showTitle))
            val eps = tvByShow.getOrPut(showId) { ArrayList() }
            showDir.walkTopDown().filter { it.isFile && it.extension.lowercase() in videoExts }.sortedBy { it.name }.forEach { f ->
                val m = epRegex.find(f.nameWithoutExtension)
                val sNum = m?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val eNum = m?.groupValues?.get(2)?.toIntOrNull() ?: (eps.size + 1)
                val eTitle = m?.groupValues?.get(3)?.trim().takeUnless { it.isNullOrBlank() } ?: "Episode $eNum"
                val cid = "ep:file:${VideoHelpers.shortHash("${showDir.name}/s${sNum}e${eNum}")}"
                val (poster, subs) = sidecars(f)
                val partId = VideoHelpers.shortHash("part:${f.absolutePath}")
                filesById[partId] = f
                subs.forEach { (sid, sf) -> filesById[sid] = sf }
                (poster ?: showPoster)?.let { filesById[VideoHelpers.shortHash("art:${it.absolutePath}")] = it }
                store.upsertIdentity(VideoStore.IdentityRecord(cid, "episode", showCanonical = showId, seasonNum = sNum, episodeNum = eNum, title = showTitle, subtitle = "S$sNum E$eNum · $eTitle"))
                eps.add(LocalItem(cid, "episode", eTitle, 0, f, showId = showId, showTitle = showTitle, seasonNum = sNum, episodeNum = eNum, posterFile = poster ?: showPoster, subtitles = subs))
            }
        }
        return Triple(movies, tvByShow, filesById)
    }

    override fun health() = if (root.isDirectory) VideoBackendHealth(true, "Folder ready") else VideoBackendHealth(false, "Folder missing")

    override fun libraries(): List<VideoLibrary> {
        val (movies, tv, _) = scan()
        val libs = ArrayList<VideoLibrary>()
        if (movies.isNotEmpty() || File(root, "Movies").isDirectory) libs.add(VideoLibrary("movies", "Movies", "movie", movies.size))
        if (tv.isNotEmpty() || File(root, "TV").isDirectory) libs.add(VideoLibrary("tv", "TV Shows", "show", tv.size))
        return libs
    }

    override fun listItems(kind: String, query: VideoListQuery): VideoPage {
        val (movies, tv, _) = scan()
        val list = if (kind == "movie") {
            movies.map { toSummary(it) }
        } else {
            tv.entries.map { (showId, eps) ->
                val first = eps.firstOrNull()
                VideoSummary(
                    id = showId,
                    backendId = showId,
                    kind = "show",
                    libraryId = "tv",
                    title = first?.showTitle ?: showId,
                    subtitle = "${eps.mapNotNull { it.seasonNum }.distinct().size} seasons",
                    poster = first?.posterFile?.let { "/api/video/art/${VideoHelpers.shortHash("art:${it.absolutePath}")}" },
                    seasonCount = eps.mapNotNull { it.seasonNum }.distinct().size,
                    episodeCount = eps.size,
                    addedAt = eps.maxOfOrNull { it.file.lastModified() } ?: 0L,
                )
            }
        }.filter { query.query.isBlank() || it.title.contains(query.query, ignoreCase = true) }
        val start = query.offset.coerceIn(0, list.size)
        val end = (start + query.limit.coerceIn(1, 200)).coerceAtMost(list.size)
        return VideoPage(list.subList(start, end), list.size, start, query.limit)
    }

    override fun recentlyAdded(limit: Int): List<VideoSummary> {
        val (movies, shows, _) = scan()
        return (movies + shows.values.flatten()).sortedByDescending { it.file.lastModified() }.take(limit).map(::toSummary)
    }

    override fun listCollections(libraryId: String?) = emptyList<VideoCollection>()
    override fun collectionItems(collectionId: String): VideoCollectionDetail? = null

    override fun search(query: String, limit: Int): List<VideoSummary> =
        (listItems("movie", VideoListQuery(query = query, limit = limit)).items +
            listItems("show", VideoListQuery(query = query, limit = limit)).items).take(limit)

    override fun itemDetail(idOrBackendKey: String): VideoDetail? {
        val (movies, tv, _) = scan()
        tv[idOrBackendKey]?.let { eps ->
            val first = eps.firstOrNull() ?: return null
            val seasonList = seasons(idOrBackendKey)
            return VideoDetail(
                id = idOrBackendKey,
                backendId = idOrBackendKey,
                kind = "show",
                libraryId = "tv",
                title = first.showTitle ?: idOrBackendKey,
                poster = first.posterFile?.let { "/api/video/art/${VideoHelpers.shortHash("art:${it.absolutePath}")}" },
                seasonCount = seasonList.size,
                episodeCount = eps.size,
                seasons = seasonList,
            )
        }
        val item = (movies + tv.values.flatten()).firstOrNull { it.canonicalId == idOrBackendKey } ?: return null
        val partId = VideoHelpers.shortHash("part:${item.file.absolutePath}")
        val subTracks = item.subtitles.map { (sid, sf) ->
            VideoStreamTrack(sid, "subtitle", sf.extension.lowercase(), sf.nameWithoutExtension, "eng", externalUrl = "/api/video/subtitles/$sid", canDirectRenderWeb = true)
        }
        val ver = VideoMediaVersion(
            id = partId,
            partId = partId,
            label = item.file.extension.uppercase(),
            container = item.file.extension.lowercase(),
            resolution = "1080p",
            videoCodec = "h264",
            audioCodec = "aac",
            audioChannels = 2,
            bitrateKbps = 0,
            sizeBytes = item.file.length(),
            durationMs = 0L,
            streams = listOf(
                VideoStreamTrack("v0", "video", "h264", "Video", isDefault = true),
                VideoStreamTrack("a0", "audio", "aac", "Audio", "eng", channels = 2, isDefault = true),
            ) + subTracks,
        )
        return VideoDetail(
            id = item.canonicalId,
            backendId = item.canonicalId,
            kind = item.kind,
            libraryId = if (item.kind == "movie") "movies" else "tv",
            title = item.title,
            year = item.year,
            showId = item.showId,
            showTitle = item.showTitle,
            seasonNum = item.seasonNum,
            episodeNum = item.episodeNum,
            poster = item.posterFile?.let { "/api/video/art/${VideoHelpers.shortHash("art:${it.absolutePath}")}" },
            versions = listOf(ver),
        )
    }

    override fun seasons(showIdOrKey: String): List<VideoSeason> {
        val (_, tv, _) = scan()
        val eps = tv[showIdOrKey] ?: return emptyList()
        return eps.groupBy { it.seasonNum ?: 1 }.entries.sortedBy { it.key }.map { (num, list) ->
            VideoSeason("$showIdOrKey:s$num", showIdOrKey, num, "Season $num", list.size)
        }
    }

    override fun episodes(showIdOrKey: String, seasonNum: Int): List<VideoEpisode> {
        val (_, tv, _) = scan()
        return tv[showIdOrKey].orEmpty().filter { (it.seasonNum ?: 1) == seasonNum }.sortedBy { it.episodeNum ?: 0 }.map { ep ->
            VideoEpisode(ep.canonicalId, ep.canonicalId, showIdOrKey, ep.showTitle.orEmpty(), seasonNum, ep.episodeNum ?: 0, ep.title)
        }
    }

    override fun openPlayback(userId: Long, deviceId: String, itemIdOrKey: String, req: VideoPlaybackRequest): VideoPlaybackAnswer {
        val detail = itemDetail(itemIdOrKey) ?: throw IllegalArgumentException("Unknown video item")
        val ver = detail.versions.firstOrNull() ?: throw IllegalArgumentException("No playable file")
        val subs = ver.streams.filter { it.kind == "subtitle" }
        val audio = ver.streams.filter { it.kind == "audio" }
        val sid = "vf-" + UUID.randomUUID().toString().replace("-", "").take(12)
        return VideoPlaybackAnswer(
            sessionId = sid,
            itemId = detail.id,
            mode = "direct",
            streamUrl = "/api/video/parts/${ver.partId}",
            mimeType = if (ver.container == "webm") "video/webm" else "video/mp4",
            versionId = ver.id,
            partId = ver.partId,
            durationMs = ver.durationMs,
            startMs = req.startMs,
            audioTracks = audio,
            subtitleTracks = subs,
            selectedAudioId = audio.firstOrNull()?.id,
            selectedSubtitleId = when (req.subtitleStreamId) {
                "off" -> null
                null -> subs.firstOrNull()?.id
                else -> subs.firstOrNull { it.id == req.subtitleStreamId }?.id
            },
            chapters = emptyList(),
            markers = emptyList(),
            trickplayUrl = null,
            playbackInfo = VideoPlaybackInfo("direct", id, "Direct Play (local file)", ver.container, "h264", ver.resolution, "", "aac", 2, if (req.subtitleStreamId == "off") "off" else "webvtt", 0),
        )
    }

    override fun heartbeat(sessionId: String, userId: Long, positionMs: Long, state: String) {}
    override fun closePlayback(sessionId: String, userId: Long) {}

    override fun openDirectStream(partId: String, rangeHeader: String?): ProxiedStream? {
        val (_, _, files) = scan()
        val f = files[partId] ?: return null
        if (!f.isFile) return null
        val len = f.length()
        val mime = when (f.extension.lowercase()) {
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
        val range = parseRange(rangeHeader, len)
        if (range != null) {
            val (start, end) = range
            val count = end - start + 1
            val fis = FileInputStream(f)
            fis.skip(start)
            return ProxiedStream(206, mime, count, "bytes $start-$end/$len", "bytes", LimitedInputStream(fis, count))
        }
        return ProxiedStream(200, mime, len, null, "bytes", FileInputStream(f))
    }

    override fun openHlsAsset(sessionId: String, userId: Long, subpath: String): ProxiedStream? = null

    override fun fetchSubtitle(streamId: String): VideoSubtitlePayload? {
        val (_, _, files) = scan()
        val f = files[streamId] ?: return null
        val text = f.readText(Charsets.UTF_8)
        return if (f.extension.equals("ass", true)) VideoSubtitlePayload("text/x-ssa; charset=utf-8", f.readBytes())
        else VideoSubtitlePayload("text/vtt; charset=utf-8", VideoHelpers.srtToVtt(text).toByteArray(Charsets.UTF_8))
    }

    override fun fetchArtwork(artRef: String, width: Int): VideoArtworkPayload? {
        val (_, _, files) = scan()
        val f = files[artRef] ?: return null
        val ct = if (f.extension.equals("png", true)) "image/png" else "image/jpeg"
        return VideoArtworkPayload(ct, f.readBytes(), "\"${f.lastModified()}-${f.length()}\"")
    }

    override fun trickplayManifest(partId: String): VideoTrickplayManifest? = null
    override fun trickplayFrame(partId: String, index: Int): ByteArray? = null

    private fun toSummary(it: LocalItem) = VideoSummary(
        id = it.canonicalId,
        backendId = it.canonicalId,
        kind = it.kind,
        libraryId = if (it.kind == "movie") "movies" else "tv",
        title = it.title,
        subtitle = when {
            it.kind == "episode" -> "S${it.seasonNum} E${it.episodeNum} · ${it.title}"
            it.year > 0 -> it.year.toString()
            else -> ""
        },
        showId = it.showId,
        showTitle = it.showTitle,
        seasonNum = it.seasonNum,
        episodeNum = it.episodeNum,
        year = it.year,
        poster = it.posterFile?.let { p -> "/api/video/art/${VideoHelpers.shortHash("art:${p.absolutePath}")}" },
        addedAt = it.file.lastModified(),
    )

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank() || !header.startsWith("bytes=") || total <= 0) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val parts = spec.split('-')
        if (parts.size != 2) return null
        val start = parts[0].toLongOrNull() ?: return null
        val end = parts[1].toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
        return if (start in 0..end) start to end else null
    }

    private class LimitedInputStream(private val inner: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = inner.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
        override fun close() = inner.close()
    }
}
