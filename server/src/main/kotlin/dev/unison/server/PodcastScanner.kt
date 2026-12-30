package dev.unison.server

import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.text.Normalizer
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.slf4j.LoggerFactory

/** Everything the podcasts feature is made of, built once at start when `UNISON_PODCASTS` is set. */
class PodcastLibrary(
    val config: Config,
    val podcasts: Podcasts,
    val scanner: PodcastScanner,
) {
    companion object {
        fun open(config: Config, catalog: Catalog): PodcastLibrary {
            val podcasts = Podcasts(catalog.connection)
            val coversDir = File(config.data, "podcast-covers").apply { mkdirs() }
            val scanner = PodcastScanner(config.podcasts!!, podcasts, catalog, coversDir)
            return PodcastLibrary(config, podcasts, scanner)
        }
    }
}

/** Result of an automatic iTunes Podcast catalog lookup for artwork/metadata. */
data class PodcastLookupHit(
    val title: String,
    val author: String,
    val genres: List<String>,
    val artworkUrl: String,
)

/**
 * Scans the read-only `UNISON_PODCASTS` folder and keeps the podcast tables in step.
 * Supports both `Show/Season N/episode.*` (grouped as one show with seasons) and flat `Show/episode.*`.
 * Nothing is ever written to the NAS folder: extracted or auto-fetched cover artwork goes into `data/podcast-covers`.
 */
class PodcastScanner(
    private val root: File,
    private val podcasts: Podcasts,
    private val catalog: Catalog,
    private val coversDir: File,
    private val prober: ((File) -> ProbedEpisode)? = null,
    private val artExtractor: ((File, File) -> Boolean)? = null,
    private val lookupFn: ((String, String) -> PodcastLookupHit?)? = null,
    private val coverFetcher: ((String, File) -> File?)? = null,
    private val allowOnlineLookup: Boolean = true,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger("Podcasts")
    private val audioExtensions = setOf("m4b", "m4a", "mp3", "flac", "ogg", "opus", "aac", "wav")
    private val pictureExtensions = setOf("jpg", "jpeg", "png", "webp")

    class ProbedEpisode(
        val duration: Long,
        val title: String = "",
        val description: String = "",
        val published: String = "",
        val track: Double? = null,
        val artist: String = "",
        val album: String = "",
        val genre: String = "",
    )

    internal class DiscoveredEpisode(
        val file: File,
        val showDir: File,
        val season: String,
        val seasonNum: Int,
        val relKey: String,
    )

    @Volatile var unreadable = false; private set
    @Volatile var emptied = false; private set
    @Volatile var partial: String? = null; private set
    @Volatile var scanned = false; private set

    fun notes(): List<String> = listOfNotNull(
        if (unreadable) "The podcasts folder could not be read at the last check. Nothing was removed." else null,
        if (emptied) "The podcasts folder is empty, but the server knows podcasts from it. Nothing was removed." else null,
        partial,
    )

    fun waiting(): List<String> = listOfNotNull(PODCASTS.takeIf { emptied }, PARTIAL.takeIf { partial != null })

    fun acceptEmpty(library: String): Boolean {
        if (library == PARTIAL) {
            if (partial == null) return false
            catalog.setAcceptedEmpty(PARTIAL, true)
            return true
        }
        if (library != PODCASTS || !emptied) return false
        catalog.setAcceptedEmpty(PODCASTS, true)
        return true
    }

    @Synchronized
    fun scan(): Int = try { pass() } finally { scanned = true }

    private fun skipped(f: File) = f.name.startsWith(".") || f.name == "__MACOSX" || f.name == "@eaDir" || f.name == "#recycle"

    private fun isAudio(f: File) = f.isFile && !skipped(f) && f.extension.lowercase() in audioExtensions

    internal fun discover(): Map<File, List<DiscoveredEpisode>>? {
        var complete = true
        fun list(d: File): List<File> = d.listFiles()?.sortedWith(Scanner.naturalOrder) ?: run { complete = false; emptyList() }
        fun dirs(d: File) = list(d).filter { it.isDirectory && !skipped(it) && !Files.isSymbolicLink(it.toPath()) }
        val out = LinkedHashMap<File, ArrayList<DiscoveredEpisode>>()
        for (showDir in dirs(root)) {
            val eps = ArrayList<DiscoveredEpisode>()
            fun walk(dir: File, season: String) {
                for (f in list(dir)) {
                    if (isAudio(f)) {
                        val sNum = if (season.isEmpty()) 0 else parseSeasonNumber(season)
                        val rel = if (season.isEmpty()) f.name else "$season/${f.name}"
                        eps += DiscoveredEpisode(f, showDir, season, sNum, rel)
                    }
                }
                for (sub in dirs(dir)) {
                    val nextSeason = if (season.isEmpty()) sub.name else "$season / ${sub.name}"
                    walk(sub, nextSeason)
                }
            }
            walk(showDir, "")
            if (eps.isNotEmpty()) out[showDir] = eps
        }
        return if (complete) out else null
    }

    private fun pass(): Int {
        var changed = 0
        unreadable = false; emptied = false; partial = null
        val readable = root.isDirectory && root.listFiles() != null
        val discovered = if (readable) discover() else null
        val totalFound = discovered?.values?.sumOf { it.size } ?: 0
        val known = podcasts.presentEpisodeCount()
        val emptyAccepted = discovered != null && totalFound == 0 && known > 0 && catalog.acceptedEmpty(PODCASTS)
        when (Scanner.guard(catalog, PODCASTS, discovered != null, totalFound, known)) {
            Scanner.Companion.Guard.OK -> {}
            Scanner.Companion.Guard.UNREADABLE -> {
                unreadable = true
                log.warn("The podcasts folder could not be read; nothing was changed in this pass")
                return 0
            }
            Scanner.Companion.Guard.EMPTY -> {
                emptied = true
                log.warn("The podcasts folder is empty though podcasts are known from it; nothing was changed in this pass")
                return 0
            }
        }
        discovered!!
        val now = clock()
        val existingShows = podcasts.allShowsIncludingMissing().associateBy { it.id }
        val existingEps = podcasts.allEpisodesIncludingMissing().associateBy { it.id }
        val seenShows = HashSet<String>()
        val seenEps = HashSet<String>()

        for ((showDir, foundList) in discovered) {
            val showId = Scanner.sha("podcast-show|" + norm(showDir.name))
            seenShows += showId
            val oldShow = existingShows[showId]

            // Probe new/changed episodes first so we have accurate epNum and tags for ordering and show metadata.
            val probedList = ArrayList<Pair<DiscoveredEpisode, PodcastEpisode>>(foundList.size)
            var firstTags: ProbedEpisode? = null
            for (d in foundList) {
                val epKey = norm(d.season) + "|" + norm(d.file.nameWithoutExtension)
                val epId = Scanner.sha("podcast-ep|$showId|$epKey")
                seenEps += epId
                val length = d.file.length()
                val stamp = d.file.lastModified() * 31 + length
                val oldEp = existingEps[epId]
                val ep = if (oldEp != null && oldEp.stamp == stamp && oldEp.path == d.file.path && oldEp.season == d.season && oldEp.seasonNum == d.seasonNum) {
                    if (oldEp.missingSince != null) changed++
                    oldEp
                } else {
                    val info = runCatching { (prober ?: ::ffprobe)(d.file) }.onFailure { log.warn("ffprobe failed for ${d.file.name}: ${it.message}") }.getOrElse { ProbedEpisode(0L) }
                    if (firstTags == null) firstTags = info
                    val epNum = parseEpisodeNumber(d.file.nameWithoutExtension) ?: info.track
                    val title = info.title.ifBlank { cleanEpisodeTitle(d.file.nameWithoutExtension) }
                    val published = info.published.ifBlank { "" }
                    changed++
                    PodcastEpisode(
                        id = epId,
                        showId = showId,
                        season = d.season,
                        seasonNum = d.seasonNum,
                        epNum = epNum,
                        title = title,
                        description = info.description,
                        published = published,
                        path = d.file.path,
                        stamp = stamp,
                        size = length,
                        duration = info.duration,
                        sortIndex = 0,
                        updated = now,
                    )
                }
                probedList += d to ep
            }

            // Canonical podcast listening order: seasonNum -> season natural -> epNum -> filename natural.
            val ordered = probedList.sortedWith(
                compareBy<Pair<DiscoveredEpisode, PodcastEpisode>> { it.second.seasonNum }
                    .thenComparator { a, b -> Scanner.compareNatural(a.second.season, b.second.season) }
                    .thenBy { it.second.epNum ?: Double.MAX_VALUE }
                    .thenComparator { a, b -> Scanner.compareNatural(a.first.file.name, b.first.file.name) },
            )

            for ((idx, pair) in ordered.withIndex()) {
                val ep = pair.second
                val oldEp = existingEps[ep.id]
                val needFullSave = oldEp == null || oldEp.stamp != ep.stamp || oldEp.path != ep.path || oldEp.title != ep.title
                if (needFullSave) {
                    podcasts.putEpisode(ep.copy(sortIndex = idx))
                } else if (oldEp.sortIndex != idx || oldEp.season != ep.season || oldEp.seasonNum != ep.seasonNum || oldEp.size != ep.size || oldEp.missingSince != null) {
                    podcasts.updateEpisodeOrder(ep.id, ep.season, ep.seasonNum, idx, ep.path, ep.size)
                    changed++
                }
            }

            // Show metadata: folder name + optional metadata.json + tags + optional iTunes auto-lookup.
            val sidecar = readShowSidecar(showDir)
            var title = sidecar.title.ifBlank { showDir.name.trim() }
            var author = sidecar.author.ifBlank { firstTags?.artist.orEmpty() }.ifBlank { oldShow?.author.orEmpty() }
            var description = sidecar.description.ifBlank { oldShow?.description.orEmpty() }
            var genres = sidecar.genres.ifEmpty {
                firstTags?.genre?.split(';', '/', ',')?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
            }.ifEmpty { oldShow?.genres.orEmpty() }

            var coverPath = oldShow?.coverPath?.takeIf { File(it).isFile }
            if (coverPath == null) {
                coverPath = localCover(showDir)?.path
            }
            if (coverPath == null && ordered.isNotEmpty()) {
                val target = File(coversDir, "$showId.jpg")
                if (target.isFile && target.length() > 0) {
                    coverPath = target.path
                } else {
                    val extracted = runCatching { (artExtractor ?: ::ffmpegArt)(ordered.first().first.file, target) && target.isFile && target.length() > 0 }.getOrDefault(false)
                    if (extracted) coverPath = target.path else target.delete()
                }
            }

            var lookupChecked = oldShow?.lookupChecked ?: 0L
            if (lookupChecked == 0L && (coverPath == null || author.isBlank() || genres.isEmpty()) && (lookupFn != null || allowOnlineLookup)) {
                lookupChecked = now
                val hit = runCatching { (lookupFn ?: ::itunesLookup)(title, author) }
                    .onFailure { log.info("Podcast lookup for '$title' skipped: ${it.message}") }
                    .getOrNull()
                if (hit != null) {
                    if (author.isBlank() && hit.author.isNotBlank()) author = hit.author
                    if (genres.isEmpty() && hit.genres.isNotEmpty()) genres = hit.genres
                    if (coverPath == null && hit.artworkUrl.isNotBlank()) {
                        val fetched = runCatching { (coverFetcher ?: ::fetchAppleCover)(hit.artworkUrl, File(coversDir, "$showId.jpg")) }
                            .onFailure { log.info("Podcast cover fetch for '$title' failed: ${it.message}") }
                            .getOrNull()
                        if (fetched != null && fetched.isFile) coverPath = fetched.path
                    }
                }
            }

            val sortOrder = oldShow?.sortOrder ?: "asc"
            val updatedShow = PodcastShow(
                id = showId,
                title = title,
                author = author,
                description = description,
                genres = genres.distinct().take(6),
                dir = showDir.path,
                coverPath = coverPath,
                lookupChecked = lookupChecked,
                sortOrder = sortOrder,
                updated = now,
            )
            val showChanged = oldShow == null ||
                oldShow.missingSince != null ||
                oldShow.title != updatedShow.title ||
                oldShow.author != updatedShow.author ||
                oldShow.description != updatedShow.description ||
                oldShow.genres != updatedShow.genres ||
                oldShow.dir != updatedShow.dir ||
                oldShow.coverPath != updatedShow.coverPath ||
                oldShow.lookupChecked != updatedShow.lookupChecked
            if (showChanged) {
                podcasts.putShow(updatedShow)
                changed++
            }
        }

        // Guard against partial mount reads before hiding vanished episodes/shows.
        val vanishing = existingEps.values.filter { it.id !in seenEps && it.missingSince == null }
        if (!emptyAccepted && Scanner.holdBack(vanishing.size, known)) {
            if (catalog.acceptedEmpty(PARTIAL)) catalog.setAcceptedEmpty(PARTIAL, false)
            else {
                partial = "${vanishing.size} of the $known podcast episodes the server knows were not found at the last check. Nothing was hidden."
                log.warn("${vanishing.size} of $known podcast episodes were not found in this pass; nothing was hidden until an admin accepts it")
                return changed
            }
        } else if (catalog.acceptedEmpty(PARTIAL)) catalog.setAcceptedEmpty(PARTIAL, false)

        for (ep in existingEps.values) {
            if (ep.id !in seenEps) {
                if (ep.missingSince == null) {
                    podcasts.markEpisodeMissing(ep.id, now)
                    changed++
                } else if (now - ep.missingSince > Scanner.MISSING_GRACE_MS) {
                    podcasts.removeEpisode(ep.id)
                    changed++
                }
            }
        }
        for (show in existingShows.values) {
            if (show.id !in seenShows) {
                if (show.missingSince == null) {
                    podcasts.markShowMissing(show.id, now)
                    changed++
                } else if (now - show.missingSince > Scanner.MISSING_GRACE_MS) {
                    podcasts.removeShow(show.id)
                    File(coversDir, "${show.id}.jpg").delete()
                    File(coversDir, "${show.id}.png").delete()
                    changed++
                }
            }
        }
        return changed
    }

    private class Sidecar(val title: String = "", val author: String = "", val description: String = "", val genres: List<String> = emptyList())

    /** Reads ABS-style `metadata.json` from the show folder (or its first season folder, stripping `- Season N` from title). */
    private fun readShowSidecar(showDir: File): Sidecar {
        val rootFile = File(showDir, "metadata.json")
        val target = if (rootFile.isFile) rootFile to false else {
            val sub = showDir.listFiles()?.filter { it.isDirectory && !skipped(it) }?.sortedWith(Scanner.naturalOrder)
                ?.firstNotNullOfOrNull { d -> File(d, "metadata.json").takeIf { it.isFile } }
            sub?.let { it to true }
        } ?: return Sidecar()
        return runCatching {
            val m = JSONObject(target.first.readText())
            fun str(k: String) = if (m.isNull(k)) "" else m.optString(k).trim()
            fun list(k: String) = m.optJSONArray(k)?.let { a -> List(a.length()) { a.optString(it).trim() }.filter { it.isNotBlank() } }.orEmpty()
            var title = str("title")
            if (target.second && title.isNotBlank()) {
                // ABS writes "The Magnus Archives - Season 1" inside season folders; keep the show's own title.
                title = title.replace(Regex("\\s*[-–:]\\s*Season\\s*\\d+\\s*$", RegexOption.IGNORE_CASE), "").trim()
            }
            val author = str("author").ifBlank { list("authors").firstOrNull().orEmpty() }
            Sidecar(title = title, author = author, description = str("description"), genres = (list("genres") + list("tags")).distinct())
        }.getOrElse { Sidecar() }
    }

    private fun localCover(showDir: File): File? {
        fun inDir(d: File): File? {
            val pics = d.listFiles()?.filter { it.isFile && !skipped(it) && it.extension.lowercase() in pictureExtensions }?.sortedWith(Scanner.naturalOrder) ?: return null
            for (name in listOf("cover.jpg", "cover.png", "folder.jpg", "folder.png")) {
                pics.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
            }
            val preferred = pics.filter { p -> listOf("cover", "folder", "front", "poster").any { p.name.contains(it, ignoreCase = true) } }
            return (preferred.ifEmpty { pics }).maxByOrNull { it.length() }
        }
        inDir(showDir)?.let { return it }
        val subs = showDir.listFiles()?.filter { it.isDirectory && !skipped(it) }?.sortedWith(Scanner.naturalOrder) ?: return null
        for (sub in subs) inDir(sub)?.let { return it }
        return null
    }

    private fun ffprobe(file: File): ProbedEpisode {
        val process = ProcessBuilder("ffprobe", "-v", "error", "-print_format", "json", "-show_format", file.path)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.close()
        var text = ""
        var readErr: Throwable? = null
        val reader = Thread({
            try {
                text = process.inputStream.bufferedReader().use { it.readText() }
            } catch (t: Throwable) {
                readErr = t
            }
        }, "ffprobe-read").apply { isDaemon = true; start() }
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(2000)
            error("ffprobe timed out on ${file.name}")
        }
        reader.join(5000)
        readErr?.let { throw it }
        val format = JSONObject(text.ifBlank { "{}" }).optJSONObject("format") ?: JSONObject()
        val duration = (format.optDouble("duration", 0.0) * 1000).toLong().coerceAtLeast(0L)
        val tags = format.optJSONObject("tags") ?: JSONObject()
        fun tag(vararg keys: String): String = keys.firstNotNullOfOrNull { k ->
            tags.keys().asSequence().firstOrNull { it.equals(k, ignoreCase = true) }?.let { tags.optString(it).trim().takeIf { v -> v.isNotBlank() } }
        }.orEmpty()
        val track = tag("track", "TRCK").substringBefore('/').trim().toDoubleOrNull()
        return ProbedEpisode(
            duration = duration,
            title = tag("title"),
            description = tag("description", "synopsis", "comment"),
            published = tag("TDRL", "date", "year", "creation_time").take(10),
            track = track,
            artist = tag("artist", "album_artist", "author"),
            album = tag("album"),
            genre = tag("genre"),
        )
    }

    private fun ffmpegArt(file: File, target: File): Boolean {
        target.parentFile.mkdirs()
        val process = try {
            ProcessBuilder("ffmpeg", "-nostdin", "-v", "quiet", "-y", "-i", file.path, "-map", "0:v:0", "-frames:v", "1", "-f", "image2", target.path)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        } catch (e: Exception) {
            return false
        }
        process.outputStream.close()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return false
        }
        return process.exitValue() == 0 && isPicture(target)
    }

    private fun isPicture(file: File): Boolean {
        if (!file.isFile || file.length() < 100) return false
        val head = file.inputStream().use { it.readNBytes(12) }
        fun starts(vararg b: Int) = head.size >= b.size && b.indices.all { head[it] == b[it].toByte() }
        return starts(0xFF, 0xD8, 0xFF) || starts(0x89, 0x50, 0x4E, 0x47) || (starts(0x52, 0x49, 0x46, 0x46) && head.size >= 12 && String(head, 8, 4) == "WEBP")
    }

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NORMAL).build()
    private val noRedirects = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()

    /** Looks up show artwork and metadata on the public iTunes Podcast catalog (fixed Apple host). */
    private fun itunesLookup(title: String, author: String): PodcastLookupHit? {
        val term = URLEncoder.encode(title.trim(), "UTF-8")
        val req = HttpRequest.newBuilder(URI.create("https://itunes.apple.com/search?media=podcast&entity=podcast&limit=5&term=$term"))
            .timeout(Duration.ofSeconds(12))
            .header("Accept", "application/json")
            .header("User-Agent", "UnisonServer")
            .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() != 200) return null
        val results = JSONObject(resp.body()).optJSONArray("results") ?: return null
        val wantTitle = norm(title)
        val wantAuthor = norm(author)
        val candidates = List(results.length()) { results.getJSONObject(it) }
        val best = candidates.maxByOrNull { r ->
            val ct = norm(r.optString("collectionName"))
            val ca = norm(r.optString("artistName"))
            var score = 0
            if (ct == wantTitle) score += 100
            else if (ct.startsWith(wantTitle) || wantTitle.startsWith(ct)) score += 50
            else if (wantTitle in ct || ct in wantTitle) score += 20
            if (wantAuthor.isNotBlank() && (ca == wantAuthor || wantAuthor in ca || ca in wantAuthor)) score += 40
            score
        } ?: return null
        val bestTitle = best.optString("collectionName").trim()
        if (norm(bestTitle) != wantTitle && wantTitle !in norm(bestTitle) && norm(bestTitle) !in wantTitle) return null
        val genres = best.optJSONArray("genres")?.let { a -> List(a.length()) { a.optString(it).trim() }.filter { it.isNotBlank() && !it.equals("Podcasts", ignoreCase = true) } }.orEmpty()
        val art = best.optString("artworkUrl600").ifBlank { best.optString("artworkUrl100") }.trim()
        return PodcastLookupHit(
            title = bestTitle,
            author = best.optString("artistName").trim(),
            genres = genres,
            artworkUrl = art,
        )
    }

    /** Downloads a cover from verified Apple CDN hosts only, checking every redirect hop and image magic bytes. */
    private fun fetchAppleCover(url: String, target: File): File? {
        var uri = runCatching { URI.create(url) }.getOrNull() ?: return null
        var hops = 0
        val bytes = run {
            while (true) {
                val scheme = uri.scheme?.lowercase()
                val host = uri.host?.lowercase() ?: return null
                if (scheme != "https" || (uri.port != -1 && uri.port != 443) || APPLE_COVER_HOSTS.none { host == it || host.endsWith(".$it") }) return null
                val r = noRedirects.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("User-Agent", "UnisonServer").build(),
                    HttpResponse.BodyHandlers.ofInputStream(),
                )
                val body = r.body().use { if (r.statusCode() == 200) it.readNBytes(8_000_001) else ByteArray(0) }
                if (r.statusCode() in setOf(301, 302, 303, 307, 308)) {
                    if (++hops > 5) return null
                    val loc = r.headers().firstValue("Location").orElse(null) ?: return null
                    uri = runCatching { uri.resolve(loc) }.getOrNull() ?: return null
                    continue
                }
                if (r.statusCode() != 200) return null
                return@run body
            }
            @Suppress("UNREACHABLE_CODE") ByteArray(0)
        }
        if (bytes.size !in 1000..8_000_000) return null
        val png = bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte()
        val jpeg = bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()
        if (!png && !jpeg) return null
        target.parentFile.mkdirs()
        val file = File(target.parentFile, target.nameWithoutExtension + if (png) ".png" else ".jpg")
        file.writeBytes(bytes)
        return file
    }

    companion object {
        const val PODCASTS = "podcasts"
        const val PARTIAL = "podcasts-partial"
        private val APPLE_COVER_HOSTS = listOf("mzstatic.com", "apple.com")

        fun norm(s: String): String =
            Normalizer.normalize(s, Normalizer.Form.NFKD).lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

        /** Parses `Season 1`, `S02`, `Book 3`, etc.; unnumbered subfolders sort after numbered seasons (9999). */
        fun parseSeasonNumber(name: String): Int {
            Regex("(?i)(?:season|series|s|book|vol(?:ume)?)\\s*0*(\\d+)").find(name)?.let {
                return it.groupValues[1].toIntOrNull() ?: 9999
            }
            Regex("^\\s*0*(\\d+)\\b").find(name)?.let {
                return it.groupValues[1].toIntOrNull() ?: 9999
            }
            return 9999
        }

        /** Parses episode number from patterns like `MAG001 Angler Fish`, `S01E05`, `Ep 12`, or `01 - Intro`. */
        fun parseEpisodeNumber(name: String): Double? {
            Regex("(?i)^\\s*S\\d+\\s*E0*(\\d+(?:\\.\\d+)?)").find(name)?.let { return it.groupValues[1].toDoubleOrNull() }
            Regex("(?i)^\\s*(?:ep(?:isode)?\\.?\\s*#?|[a-z]{2,6}\\s*)0*(\\d+(?:\\.\\d+)?)\\b").find(name)?.let { return it.groupValues[1].toDoubleOrNull() }
            Regex("^\\s*#?0*(\\d+(?:\\.\\d+)?)\\s*[-._:|\\s]").find(name)?.let { return it.groupValues[1].toDoubleOrNull() }
            return null
        }

        /** Strips a leading episode code (`MAG001 `, `01 - `) when a readable title follows it. */
        fun cleanEpisodeTitle(name: String): String {
            val cleaned = name
                .replace(Regex("(?i)^\\s*(?:S\\d+E\\d+|(?:ep(?:isode)?\\.?|[a-z]{2,6})\\s*#?\\d+(?:\\.\\d+)?|#?\\d+(?:\\.\\d+)?)\\s*[-._:|\\s]+"), "")
                .replace('_', ' ')
                .trim()
            return cleaned.ifBlank { name.replace('_', ' ').trim() }
        }
    }
}
