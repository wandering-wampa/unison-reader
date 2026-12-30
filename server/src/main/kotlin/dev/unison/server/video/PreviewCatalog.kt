package dev.unison.server.video

import dev.unison.server.HouseholdPolicy
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** One immutable generation. Browsing never scans or probes the media directory. */
internal class PreviewCatalog private constructor(
    input: JSONArray, root: File, private val store: VideoStore, base: PreviewCatalog?, policy: HouseholdPolicy?,
) {
    constructor(input: JSONArray, root: File, store: VideoStore) : this(input, root, store, null, null)
    constructor(manifest: File, root: File, store: VideoStore) :
        this(JSONArray(manifest.readText(Charsets.UTF_8)), root, store)
    private val rootPath = root.toPath().toAbsolutePath().normalize()

    private data class Row(
        val id: String,
        val tmdb: String,
        val kind: String,
        val title: String,
        val year: Int,
        val overview: String,
        val poster: String?,
        val backdrop: String?,
        val genres: List<String>,
        val relativePath: Path,
        val partId: String,
        val added: Long,
        val size: Long?,
        val season: Int,
        val episode: Int,
        val episodeTitle: String,
        val summary: String,
        val still: String?,
        val rating: String,
        val duration: Long,
        val width: Int,
        val height: Int,
        val video: String,
        val audio: String,
        val channels: Int,
        val bitrate: Int,
        val hdr: Boolean,
    ) {
        val titleId get() = if (kind == "movie") id else showId
        val showId get() = "show:tmdb:$tmdb"
        val displayTitle get() = if (kind == "episode") episodeTitle else title
        val resolution get() = when {
            height >= 2160 || width >= 3840 -> "4K"
            height > 0 -> "${height}p"
            else -> ""
        }
    }

    private val metadata: MutableMap<String, PreviewCinema> = HashMap()
    private val rows: List<Row> = if (base != null && policy != null) {
        metadata.putAll(base.metadata.filterKeys { base.allowed(it, policy) })
        base.rows.filter { base.allowed(it.id, policy) }
    } else input.let { array ->
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let(::parse)
        }
    }
    private val items = rows.groupBy { it.id }.mapValues { (_, versions) -> versions.distinctBy { it.partId } }
    private val shows = items.values.filter { it.first().kind == "episode" }
        .groupBy { it.first().showId }
        .mapValues { (_, episodes) -> episodes.sortedWith(compareBy({ it.first().season }, { it.first().episode })) }
    private val paths = rows.associateBy { it.partId }
    private val registered = HashSet<String>()

    // One decision covers every version and episode, including next-up links and shared files.
    private val aliases by lazy {
        val shared = mutableMapOf<String, MutableSet<String>>()
        for (versions in rows.groupBy { it.partId }.values) {
            val titles = versions.map { it.titleId }.distinct()
            if (titles.size > 1) for (id in titles) shared.getOrPut(id) { mutableSetOf() }.addAll(titles)
        }
        shared
    }

    private val ratings by lazy {
        rows.groupBy { it.titleId }
            .mapValues { (_, versions) -> versions.map { it.rating }.distinct() }
    }

    fun allowed(id: String, policy: HouseholdPolicy): Boolean {
        val key = items[id]?.first()?.takeIf { it.kind == "episode" }?.showId ?: id
        if (key !in ratings) return false
        if (!policy.restricted) return true
        return (aliases[key] ?: setOf(key)).all { title ->
            ratings.getValue(title).all { policy.allows(title.substringBefore(':'), title.substringAfterLast(':'), it) }
        }
    }

    fun allowedArt(ref: String, policy: HouseholdPolicy): Boolean {
        val path = "/api/video/acquisition/image/" + ref.removePrefix("/api/video/acquisition/image/")
        return rows.any { (it.poster == path || it.backdrop == path || it.still == path) && allowed(it.id, policy) } ||
            metadata.any { (id, info) -> info.cast.any { it.photo == path } && allowed(id, policy) }
    }

    fun allowedPart(part: String, policy: HouseholdPolicy): Boolean =
        paths[part]?.let { allowed(it.id, policy) } == true

    // Keep pagination, rails, genres and episode navigation on the same filtered snapshot.
    private val views = linkedMapOf<HouseholdPolicy, PreviewCatalog>()

    @Synchronized
    fun visible(policy: HouseholdPolicy): PreviewCatalog {
        if (!policy.restricted) return this
        return views.getOrPut(policy) {
            if (views.size >= 8) views.remove(views.keys.first())
            PreviewCatalog(JSONArray(), rootPath.toFile(), store, this, policy)
        }
    }

    val titles by lazy {
        (items.values.filter { it.first().kind == "movie" }.map(::summary) +
            shows.keys.map(::showSummary)).associateBy { it.id }
    }
    val availableGenres by lazy { titles.values.flatMap { it.genres }.distinct().sorted() }
    fun playableSummary(id: String) = items[id]?.let(::summary)
    fun cinema(id: String) = metadata[id] ?: PreviewCinema()

    // A multi-episode file can have two episode numbers. Never offer the same file twice.
    val series by lazy {
        shows.mapValues { (_, episodes) ->
            val parts = mutableSetOf<String>()
            episodes.filter { ep ->
                val seen = ep.any { it.partId in parts }
                parts.addAll(ep.map { it.partId })
                !seen
            }.map(::summary)
        }
    }
    fun completedShow(id: String, watched: Set<String>): Boolean =
        shows[id]?.all { it.first().id in watched } == true

    private fun parse(json: JSONObject): Row? {
        val kind = json.optString("kind")
        val tmdb = json.optString("tmdb")
        if (kind !in setOf("movie", "episode") || !tmdb.matches(Regex("[0-9]+"))) return null
        val rawPath = json.optString("path").replace('\\', '/')
        if (rawPath.isBlank() || rawPath.startsWith('/') || Regex("^[A-Za-z]:/").containsMatchIn(rawPath) || '\u0000' in rawPath ||
            rawPath.split('/').any { it == ".." }) return null
        val relative = runCatching { Path.of(rawPath).normalize() }.getOrNull() ?: return null
        if (relative.isAbsolute || relative.toString().isBlank() || !rootPath.resolve(relative).normalize().startsWith(rootPath)) return null
        val expectedPrefix = if (kind == "movie") "Movies" else "TV"
        if (relative.nameCount < 2 || relative.getName(0).toString() != expectedPrefix ||
            relative.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT) !in setOf("mp4", "m4v", "mkv", "avi", "webm")) return null
        val size = if (json.has("size") && !json.isNull("size")) json.optLong("size", -1) else null
        if (size != null && size < 0) return null
        val season = json.optInt("season", 1)
        val episode = json.optInt("episode", 1)
        if (kind == "episode" && (season < 0 || episode <= 0)) return null
        val id = if (kind == "movie") "movie:tmdb:$tmdb" else "ep:tmdb:$tmdb:s${season}e$episode"
        val title = json.optString("title").trim().takeIf { it.isNotEmpty() } ?: return null
        val genres = json.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }.distinct()
        }.orEmpty()
        fun art(name: String) = json.optString(name).takeIf { it.startsWith("/api/video/acquisition/image/") }
        val key = if (kind == "movie") id else "show:tmdb:$tmdb"
        if (key !in metadata || json.has("cast")) metadata[key] = PreviewCinema.parse(json)
        return Row(
            id, tmdb, kind, title, json.optInt("year", 0), json.optString("overview"),
            art("poster"), art("backdrop"), genres, relative,
            VideoHelpers.shortHash("preview-part:${relative.toString().replace('\\', '/')}"),
            json.optLong("added", 0).coerceAtLeast(0), size,
            season, episode, json.optString("episodeTitle").ifBlank { "Episode $episode" },
            json.optString("summary"), art("still"), json.optString("rating"),
            json.optLong("durationMs", 0).coerceAtLeast(0),
            json.optInt("width", 0).coerceAtLeast(0), json.optInt("height", 0).coerceAtLeast(0),
            json.optString("video"), json.optString("audio"), json.optInt("channels", 0).coerceAtLeast(0),
            json.optInt("bitrateKbps", 0).coerceAtLeast(0),
            json.optBoolean("hdr"),
        )
    }

    fun libraries(): List<VideoLibrary> = listOf(
        VideoLibrary("movies", "Movies", "movie", items.values.count { it.first().kind == "movie" }),
        VideoLibrary("tv", "TV Shows", "show", shows.size),
    )

    fun listItems(kind: String, query: VideoListQuery): VideoPage {
        val candidates = when (kind) {
            "movie" -> items.values.filter { it.first().kind == "movie" }.map(::summary)
            "show", "tv" -> shows.keys.map(::showSummary)
            "episode" -> items.values.filter { it.first().kind == "episode" }.map(::summary)
            else -> emptyList()
        }.filter { item ->
            (query.libraryId == null || item.libraryId == query.libraryId) &&
                (query.query.isBlank() || item.title.contains(query.query, true)) &&
                (query.genre.isNullOrBlank() || genres(item.id).any { it.equals(query.genre, true) })
        }
        val sorted = when (query.sort) {
            "added" -> candidates.sortedWith(compareByDescending<VideoSummary> { it.addedAt }.thenBy { it.title.lowercase(Locale.ROOT) })
            "year" -> candidates.sortedWith(compareByDescending<VideoSummary> { it.year }.thenBy { it.title.lowercase(Locale.ROOT) })
            else -> candidates.sortedBy { it.title.lowercase(Locale.ROOT) }
        }
        val offset = query.offset.coerceIn(0, sorted.size)
        val limit = query.limit.coerceIn(1, 200)
        return VideoPage(sorted.drop(offset).take(limit), sorted.size, offset, limit)
    }

    fun recentlyAdded(limit: Int = 16): List<VideoSummary> = items.values.map(::summary)
        .sortedByDescending { it.addedAt }.take(limit.coerceIn(0, 200))

    fun search(query: String, limit: Int = 30): List<VideoSummary> =
        (items.values.filter { it.first().kind == "movie" }.map(::summary) + shows.keys.map(::showSummary))
            .filter { it.title.contains(query, true) }.sortedBy { it.title.lowercase(Locale.ROOT) }
            .take(limit.coerceIn(0, 200))

    private fun List<List<Row>>.firstArtwork(get: (Row) -> String?) =
        firstNotNullOfOrNull { versions -> versions.firstNotNullOfOrNull(get) }

    fun itemDetail(idOrBackendKey: String): VideoDetail? {
        shows[idOrBackendKey]?.let { episodes ->
            val first = episodes.first().first()
            registerShow(idOrBackendKey, first)
            return VideoDetail(
                id = idOrBackendKey, backendId = idOrBackendKey, kind = "show", libraryId = "tv",
                title = first.title, summary = first.overview, year = first.year,
                genres = genres(idOrBackendKey), externalIds = VideoExternalIds(tmdb = first.tmdb),
                poster = episodes.firstArtwork { it.poster }, backdrop = episodes.firstArtwork { it.backdrop },
                seasonCount = episodes.map { it.first().season }.distinct().size,
                episodeCount = episodes.size, seasons = seasons(idOrBackendKey),
            )
        }
        val versions = items[idOrBackendKey] ?: return null
        val first = versions.first()
        val summary = summary(versions)
        if (first.kind == "episode") registerShow(first.showId, first)
        register(VideoStore.IdentityRecord(
            canonicalId = first.id, kind = first.kind, showCanonical = summary.showId,
            seasonNum = summary.seasonNum, episodeNum = summary.episodeNum,
            externalIds = VideoExternalIds(tmdb = first.tmdb), title = if (first.kind == "episode") first.title else first.displayTitle,
            subtitle = summary.subtitle, badge = summary.badge,
            artwork = summary.poster ?: summary.backdrop, durationMs = summary.durationMs,
        ))
        val ordered = shows[first.showId].orEmpty()
        val index = ordered.indexOfFirst { it.first().id == first.id }
        return VideoDetail(
            id = first.id, backendId = first.id, kind = first.kind, libraryId = summary.libraryId,
            title = first.displayTitle, summary = if (first.kind == "episode") first.summary else first.overview,
            still = summary.still,
            year = first.year, durationMs = summary.durationMs, genres = first.genres,
            externalIds = VideoExternalIds(tmdb = first.tmdb), poster = summary.poster, backdrop = summary.backdrop,
            showId = summary.showId, showTitle = summary.showTitle, seasonNum = summary.seasonNum,
            episodeNum = summary.episodeNum, versions = versions.map(::version),
            prevEpisode = ordered.getOrNull(index - 1)?.let(::episode),
            // A combined episode file may represent two consecutive catalog entries.
            nextEpisode = if (index < 0) null else ordered.asSequence().drop(index + 1)
                .firstOrNull { entry -> entry.none { row -> versions.any { it.partId == row.partId } } }
                ?.let(::episode),
        )
    }

    fun seasons(showIdOrKey: String): List<VideoSeason> = shows[showIdOrKey].orEmpty()
        .groupBy { it.first().season }.toSortedMap().map { (season, episodes) ->
            VideoSeason("$showIdOrKey:s$season", showIdOrKey, season,
                if (season == 0) "Specials" else "Season $season", episodes.size, poster = episodes.firstArtwork { it.poster })
        }

    fun episodes(showIdOrKey: String, seasonNum: Int): List<VideoEpisode> = shows[showIdOrKey].orEmpty()
        .filter { it.first().season == seasonNum }.map(::episode)

    fun peer(part: String): PreviewPeer? {
        val row = paths[part] ?: return null
        if (row.kind != "episode" || row.season <= 0 || row.duration !in 360_000L..5_400_000L ||
            row.bitrate > 20_000) return null
        val other = shows[row.showId].orEmpty().asSequence().map { it.first() }.filter {
            it.partId != row.partId && it.season == row.season && it.episode != row.episode &&
                it.duration in 360_000L..5_400_000L && it.bitrate <= 20_000
        }.minByOrNull { kotlin.math.abs(it.episode - row.episode) } ?: return null
        return PreviewPeer(other.partId, other.duration)
    }

    /** Resolve only allowlisted opaque parts, rejecting links and escapes at access time. */
    fun file(partId: String): File? {
        val row = paths[partId] ?: return null
        val relative = row.relativePath
        return runCatching {
            val candidate = rootPath.resolve(relative).normalize()
            if (!candidate.startsWith(rootPath) || candidate == rootPath) return null
            // Inspect every component, including the configured root and its ancestors.
            var component = candidate.root
            for (segment in candidate) {
                component = component.resolve(segment)
                if (Files.isSymbolicLink(component)) return null
            }
            val realRoot = rootPath.toRealPath()
            val realFile = candidate.toRealPath()
            if (!realFile.startsWith(realRoot) || realFile != realRoot.resolve(relative).normalize() ||
                !Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) return null
            if (row.size != null && Files.size(realFile) != row.size) return null
            realFile.toFile()
        }.getOrNull()
    }

    private fun genres(id: String): List<String> = (items[id].orEmpty() + shows[id].orEmpty().flatten())
        .flatMap { it.genres }.distinct()

    private fun summary(versions: List<Row>): VideoSummary {
        val row = versions.first()
        return VideoSummary(
            id = row.id, backendId = row.id, kind = row.kind,
            libraryId = if (row.kind == "movie") "movies" else "tv", title = row.displayTitle,
            subtitle = if (row.kind == "episode") "S${row.season} E${row.episode} · ${row.episodeTitle}" else row.year.takeIf { it > 0 }?.toString().orEmpty(),
            year = row.year, durationMs = versions.maxOf { it.duration }, badge = row.resolution,
            poster = versions.firstNotNullOfOrNull { it.poster }, backdrop = versions.firstNotNullOfOrNull { it.backdrop },
            showId = row.showId.takeIf { row.kind == "episode" }, showTitle = row.title.takeIf { row.kind == "episode" },
            seasonNum = row.season.takeIf { row.kind == "episode" }, episodeNum = row.episode.takeIf { row.kind == "episode" },
            addedAt = versions.maxOf { it.added },
            still = versions.firstNotNullOfOrNull { it.still }, rating = row.rating,
            summary = if (row.kind == "movie") row.overview else row.summary,
            genres = row.genres,
        )
    }

    private fun showSummary(id: String): VideoSummary {
        val episodes = shows.getValue(id)
        val row = episodes.first().first()
        val count = episodes.map { it.first().season }.distinct().size
        return VideoSummary(id, id, "show", "tv", row.title,
            subtitle = "$count seasons", year = row.year, poster = episodes.firstArtwork { it.poster }, backdrop = episodes.firstArtwork { it.backdrop },
            seasonCount = count, episodeCount = episodes.size, addedAt = episodes.maxOf { ep -> ep.maxOf { it.added } },
            summary = row.overview, genres = genres(id), rating = row.rating)
    }

    private fun episode(versions: List<Row>): VideoEpisode {
        val row = versions.first()
        return VideoEpisode(row.id, row.id, row.showId, row.title, row.season, row.episode,
            row.episodeTitle, summary = row.summary, durationMs = versions.maxOf { it.duration }, still = row.still, badge = row.resolution)
    }

    private fun version(row: Row): VideoMediaVersion {
        val container = row.relativePath.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)
        return VideoMediaVersion(
            id = row.partId, partId = row.partId,
            label = listOf(PreviewVersions.edition(row.relativePath.fileName.toString()), row.resolution,
                if (row.hdr) "HDR" else "", row.video.uppercase(Locale.ROOT), row.audio.uppercase(Locale.ROOT))
                .filter { it.isNotBlank() }.joinToString(" · "),
            container = container, resolution = row.resolution, videoCodec = row.video, audioCodec = row.audio,
            audioChannels = row.channels, bitrateKbps = row.bitrate, sizeBytes = row.size ?: 0, durationMs = row.duration,
        )
    }

    private fun registerShow(id: String, row: Row) = register(VideoStore.IdentityRecord(
        canonicalId = id, kind = "show", title = row.title, externalIds = VideoExternalIds(tmdb = row.tmdb),
        artwork = row.poster ?: row.backdrop,
    ))

    @Synchronized
    private fun register(record: VideoStore.IdentityRecord) {
        if (record.canonicalId in registered) return
        store.upsertIdentity(record)
        registered.add(record.canonicalId)
    }
}
