package dev.unison.server.video

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.serialization.Serializable

@Serializable data class VideoLibrary(val id: String, val title: String, val kind: String, val count: Int = 0)
@Serializable data class VideoStatus(val enabled: Boolean, val backend: String = "", val libraries: List<VideoLibrary> = emptyList(), val acquisition: Boolean = false)

@Serializable
data class VideoExternalIds(
    val tmdb: String? = null,
    val tvdb: String? = null,
    val imdb: String? = null,
)

@Serializable
data class VideoStreamTrack(
    val id: String,
    val kind: String, // "video" | "audio" | "subtitle"
    val codec: String,
    val title: String = "",
    val language: String = "",
    val profile: String = "",
    val bitDepth: Int = 0,
    val hdr: String = "", // "" | "HDR10" | "DV" | "HLG"
    val width: Int = 0,
    val height: Int = 0,
    val channels: Int = 0,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isSelected: Boolean = false,
    val externalUrl: String? = null,
    val canDirectRenderWeb: Boolean = false,
)

@Serializable
data class VideoMediaVersion(
    val id: String,
    val partId: String,
    val label: String,
    val container: String,
    val resolution: String,
    val videoCodec: String,
    val audioCodec: String,
    val audioChannels: Int,
    val bitrateKbps: Int,
    val sizeBytes: Long,
    val durationMs: Long,
    val hasTrickplay: Boolean = false,
    val streams: List<VideoStreamTrack> = emptyList(),
)

@Serializable data class VideoChapter(val title: String, val startMs: Long, val endMs: Long)
@Serializable data class VideoMarker(val type: String, val startMs: Long, val endMs: Long, val final: Boolean = false)

@Serializable
data class VideoPlace(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val finished: Boolean = false,
    val watched: Boolean = false,
    val device: String = "",
    val deviceName: String = "",
    val updated: Long = 0,
)

@Serializable
data class VideoSummary(
    val id: String, // canonical Unison ID
    val backendId: String,
    val kind: String, // "movie" | "show" | "episode"
    val libraryId: String = "",
    val title: String,
    val subtitle: String = "",
    val year: Int = 0,
    val durationMs: Long = 0,
    val contentRating: String = "",
    val badge: String = "", // e.g. "4K HDR", "1080p"
    val poster: String? = null,
    val backdrop: String? = null,
    val clearLogo: String? = null,
    val still: String? = null,
    val showId: String? = null,
    val showTitle: String? = null,
    val seasonNum: Int? = null,
    val episodeNum: Int? = null,
    val seasonCount: Int = 0,
    val episodeCount: Int = 0,
    val watched: Boolean = false,
    val positionMs: Long = 0,
    val percent: Int = 0,
    val addedAt: Long = 0,
    val rating: String = "",
    val resumeId: String? = null,
    val resumeMs: Long = 0,
    val resumeLabel: String = "",
    val summary: String = "",
    val genres: List<String> = emptyList(),
)

@Serializable data class VideoPage(val items: List<VideoSummary>, val total: Int, val offset: Int, val limit: Int)
@Serializable data class VideoCollection(val id: String, val libraryId: String, val title: String, val count: Int, val poster: String? = null, val backdrop: String? = null, val summary: String = "")
@Serializable data class VideoCollectionDetail(val collection: VideoCollection, val items: List<VideoSummary>)
@Serializable data class VideoSeason(val id: String, val showId: String, val seasonNum: Int, val title: String, val episodeCount: Int, val watchedCount: Int = 0, val poster: String? = null)

@Serializable
data class VideoEpisode(
    val id: String,
    val backendId: String,
    val showId: String,
    val showTitle: String,
    val seasonNum: Int,
    val episodeNum: Int,
    val title: String,
    val summary: String = "",
    val durationMs: Long = 0,
    val still: String? = null,
    val badge: String = "",
    val watched: Boolean = false,
    val positionMs: Long = 0,
    val percent: Int = 0,
)

@Serializable
data class VideoDetail(
    val id: String,
    val backendId: String,
    val kind: String, // "movie" | "show" | "episode"
    val libraryId: String = "",
    val title: String,
    val tagline: String = "",
    val summary: String = "",
    val year: Int = 0,
    val durationMs: Long = 0,
    val contentRating: String = "",
    val rating: Double = 0.0,
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val edition: String = "",
    val externalIds: VideoExternalIds = VideoExternalIds(),
    val poster: String? = null,
    val backdrop: String? = null,
    val clearLogo: String? = null,
    val still: String? = null,
    val showId: String? = null,
    val showTitle: String? = null,
    val seasonNum: Int? = null,
    val episodeNum: Int? = null,
    val seasonCount: Int = 0,
    val episodeCount: Int = 0,
    val versions: List<VideoMediaVersion> = emptyList(),
    val chapters: List<VideoChapter> = emptyList(),
    val markers: List<VideoMarker> = emptyList(),
    val place: VideoPlace = VideoPlace(),
    val nextEpisode: VideoEpisode? = null,
    val prevEpisode: VideoEpisode? = null,
    val seasons: List<VideoSeason> = emptyList(),
)

@Serializable
data class VideoContinueCard(
    val kind: String, // "movie" | "tv"
    val id: String, // movie canonical_id or episode canonical_id
    val showId: String? = null,
    val title: String,
    val subtitle: String,
    val badge: String = "",
    val artwork: String? = null,
    val positionMs: Long,
    val durationMs: Long,
    val percent: Int,
    val remainingMs: Long,
    val updated: Long,
)

@Serializable data class VideoContinueAnswer(val tv: VideoContinueCard? = null, val movie: VideoContinueCard? = null)
@Serializable data class VideoHomeRail(val id: String, val title: String, val kind: String, val items: List<VideoSummary>)
@Serializable data class VideoWeeklyStats(val watchMs: Long, val episodesFinished: Int, val moviesFinished: Int)
@Serializable data class VideoTopTitle(val id: String, val kind: String, val title: String, val watchMs: Long, val episodes: Int = 0)
@Serializable data class VideoStatsReport(
    val totalWatchMs: Long,
    val weekWatchMs: Long,
    val moviesFinished: Int,
    val episodesFinished: Int,
    val activeDays: Int,
    val topTitles: List<VideoTopTitle> = emptyList(),
)

@Serializable
data class VideoHomeAnswer(
    val continueTv: VideoContinueCard? = null,
    val continueMovie: VideoContinueCard? = null,
    val recentlyAdded: List<VideoSummary> = emptyList(),
    val rails: List<VideoHomeRail> = emptyList(),
    val weekly: VideoWeeklyStats = VideoWeeklyStats(0, 0, 0),
    val movieCount: Int = 0,
    val showCount: Int = 0,
    val collectionCount: Int = 0,
)

@Serializable
data class VideoClientCaps(
    val platform: String = "android", // "android" | "web"
    val containers: List<String> = emptyList(),
    val videoCodecs: List<String> = emptyList(),
    val audioCodecs: List<String> = emptyList(),
    val nativeSubtitles: List<String> = emptyList(),
    val maxBitrateKbps: Int = 0, // 0 = unlimited / original
    val maxWidth: Int = 0,
    val maxAudioChannels: Int = 2,
    val hdr: String = "", // "hdr10" or "hlg" when the output supports it
)

@Serializable
data class VideoPlaybackRequest(
    val versionId: String? = null,
    val audioStreamId: String? = null,
    val subtitleStreamId: String? = null, // null = auto/saved, "off" = disabled
    val quality: String = "original", // "original" | "1080p" | "720p" | "480p"
    val startMs: Long = 0,
    val caps: VideoClientCaps = VideoClientCaps(),
)

@Serializable
data class VideoPlaybackInfo(
    val mode: String, // preview also distinguishes "remux" and "audio" on HLS
    val backend: String,
    val reason: String,
    val container: String,
    val videoCodec: String,
    val resolution: String,
    val hdr: String = "",
    val audioCodec: String,
    val audioChannels: Int,
    val subtitleMode: String = "off", // "off" | "native" | "webvtt" | "ass-client" | "burn"
    val bitrateKbps: Int = 0,
)

@Serializable
data class VideoPlaybackAnswer(
    val sessionId: String,
    val itemId: String,
    val mode: String, // "direct" | "transcode"
    val streamUrl: String,
    val mimeType: String,
    val versionId: String,
    val partId: String,
    val durationMs: Long,
    val startMs: Long,
    val audioTracks: List<VideoStreamTrack>,
    val subtitleTracks: List<VideoStreamTrack>,
    val selectedAudioId: String?,
    val selectedSubtitleId: String?,
    val chapters: List<VideoChapter>,
    val markers: List<VideoMarker>,
    val trickplayUrl: String?,
    val playbackInfo: VideoPlaybackInfo,
    val nextEpisode: VideoEpisode? = null,
)

@Serializable data class VideoHeartbeatIn(val positionMs: Long, val durationMs: Long = 0, val state: String = "playing", val watchedDeltaMs: Long = 0, val device: String = "")
@Serializable data class VideoPositionIn(val positionMs: Long, val durationMs: Long = 0, val finished: Boolean? = null, val device: String = "", val name: String = "")
@Serializable data class VideoWatchedIn(val watched: Boolean)
@Serializable data class VideoPositionConflict(val message: String, val place: VideoPlace)

@Serializable
data class VideoTrackPrefs(
    val scopeId: String,
    val audioLang: String? = null,
    val audioStream: String? = null,
    val subLang: String? = null,
    val subStream: String? = null,
    val versionId: String? = null,
    val speed: Float = 1.0f,
)

@Serializable
data class VideoUserPrefs(
    val spoilerBlur: Boolean = true,
    val autoSkipIntro: Boolean = false,
    val autoNextEpisode: Boolean = true,
    val subStyleJson: String = "",
    val homeRows: List<String> = emptyList(),
)

@Serializable data class VideoTrickplayCue(val index: Int, val startMs: Long, val endMs: Long)
@Serializable data class VideoTrickplayManifest(val partId: String, val intervalMs: Long, val count: Int, val cues: List<VideoTrickplayCue>)

data class VideoBackendHealth(val ok: Boolean, val detail: String = "")
data class VideoSubtitlePayload(val contentType: String, val bytes: ByteArray)
data class VideoArtworkPayload(val contentType: String, val bytes: ByteArray, val etag: String)
data class VideoListQuery(
    val libraryId: String? = null,
    val genre: String? = null,
    val sort: String = "title",
    val query: String = "",
    val unwatchedOnly: Boolean = false,
    val offset: Int = 0,
    val limit: Int = 60,
)

data class ProxiedStream(
    val status: Int,
    val contentType: String,
    val contentLength: Long?,
    val contentRange: String?,
    val acceptRanges: String?,
    val body: InputStream,
) : AutoCloseable {
    override fun close() = body.close()
}

/**
 * Clean backend boundary so Stage 1 (Plex + Folder) and Stage 2 (Native scanner + FFmpeg transcoder)
 * expose the exact same server routes and client payloads.
 */
interface VideoBackend {
    val id: String
    fun health(): VideoBackendHealth
    fun libraries(): List<VideoLibrary>
    fun listItems(kind: String, query: VideoListQuery): VideoPage
    fun recentlyAdded(limit: Int = 16): List<VideoSummary>
    fun listCollections(libraryId: String? = null): List<VideoCollection>
    fun collectionItems(collectionId: String): VideoCollectionDetail?
    fun search(query: String, limit: Int = 30): List<VideoSummary>
    fun itemDetail(idOrBackendKey: String): VideoDetail?
    fun seasons(showIdOrKey: String): List<VideoSeason>
    fun episodes(showIdOrKey: String, seasonNum: Int): List<VideoEpisode>

    fun openPlayback(userId: Long, deviceId: String, itemIdOrKey: String, req: VideoPlaybackRequest): VideoPlaybackAnswer
    fun heartbeat(sessionId: String, userId: Long, positionMs: Long, state: String)
    fun closePlayback(sessionId: String, userId: Long)
    fun openDirectStream(partId: String, rangeHeader: String?): ProxiedStream?
    fun openHlsAsset(sessionId: String, userId: Long, subpath: String): ProxiedStream?
    fun fetchSubtitle(streamId: String): VideoSubtitlePayload?
    fun fetchArtwork(artRef: String, width: Int): VideoArtworkPayload?
    fun trickplayManifest(partId: String): VideoTrickplayManifest?
    fun trickplayFrame(partId: String, index: Int): ByteArray?
    fun close() {}
}

object VideoHelpers {
    /** Builds a backend-independent canonical ID preferring TMDB -> TVDB -> IMDB -> deterministic fallback. */
    fun canonicalId(kind: String, ids: VideoExternalIds, fallbackSeed: String): String {
        val prefix = when (kind) {
            "movie" -> "movie"
            "show" -> "show"
            "season" -> "season"
            "episode" -> "ep"
            else -> kind
        }
        ids.tmdb?.takeIf { it.isNotBlank() }?.let { return "$prefix:tmdb:$it" }
        ids.tvdb?.takeIf { it.isNotBlank() }?.let { return "$prefix:tvdb:$it" }
        ids.imdb?.takeIf { it.isNotBlank() }?.let { return "$prefix:imdb:$it" }
        return "$prefix:ref:${shortHash(fallbackSeed)}"
    }

    fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun parseGuids(guids: List<String>): VideoExternalIds {
        var tmdb: String? = null
        var tvdb: String? = null
        var imdb: String? = null
        for (raw in guids) {
            val g = raw.trim()
            when {
                g.startsWith("tmdb://", true) -> tmdb = g.substringAfter("://").substringBefore("?").trim()
                g.startsWith("tvdb://", true) -> tvdb = g.substringAfter("://").substringBefore("?").trim()
                g.startsWith("imdb://", true) -> imdb = g.substringAfter("://").substringBefore("?").trim()
            }
        }
        return VideoExternalIds(tmdb = tmdb, tvdb = tvdb, imdb = imdb)
    }

    /** Matches Unison's Figures percent rule: round down, 100 only when finished. */
    fun percent(positionMs: Long, durationMs: Long, finished: Boolean): Int {
        if (finished) return 100
        if (durationMs <= 0L || positionMs <= 0L) return 0
        return ((positionMs * 100L) / durationMs).toInt().coerceIn(0, 99)
    }

    /** Converts standard SubRip (.srt) text to WebVTT (.vtt). Already-VTT input is normalized and returned. */
    fun srtToVtt(raw: String): String {
        val clean = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n').trim()
        if (clean.startsWith("WEBVTT")) return clean + "\n"
        val tsRegex = Regex("""(\d{1,2}:\d{2}:\d{2}),(\d{3})\s*-->\s*(\d{1,2}:\d{2}:\d{2}),(\d{3})""")
        val converted = clean.lineSequence().map { line ->
            tsRegex.replace(line) { m ->
                val s1 = m.groupValues[1].padStart(8, '0')
                val s2 = m.groupValues[3].padStart(8, '0')
                "$s1.${m.groupValues[2]} --> $s2.${m.groupValues[4]}"
            }
        }.joinToString("\n")
        return "WEBVTT\n\n$converted\n"
    }

    private val BIF_MAGIC = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)

    /** Parses a Roku/Plex .bif index binary into timestamped JPEG slices. Returns empty if malformed. */
    fun parseBif(bytes: ByteArray): Pair<Long, List<Pair<Long, ByteArray>>>? {
        if (bytes.size < 64) return null
        for (i in BIF_MAGIC.indices) if (bytes[i] != BIF_MAGIC[i]) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(12)
        val count = buf.int
        val multMs = buf.int.toLong().let { if (it <= 0L) 1000L else it }
        if (count <= 0 || count > 50_000) return null
        val tableEnd = 64 + (count + 1) * 8
        if (tableEnd > bytes.size) return null
        val entries = ArrayList<Pair<Long, Int>>(count + 1)
        buf.position(64)
        for (i in 0..count) {
            val ts = buf.int.toLong() and 0xFFFFFFFFL
            val offset = buf.int
            entries.add(ts to offset)
        }
        val frames = ArrayList<Pair<Long, ByteArray>>(count)
        for (i in 0 until count) {
            val (ts, start) = entries[i]
            val end = entries[i + 1].second
            if (start < tableEnd || end < start || end > bytes.size) continue
            frames.add((ts * multMs) to bytes.copyOfRange(start, end))
        }
        return multMs to frames
    }

    fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) output.write(buf, 0, n)
        }
    }
}
