package dev.unison.server

import dev.unison.server.video.VideoBackend
import dev.unison.server.video.VideoListQuery
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.receive
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*

@Serializable internal data class DiscoveryCard(
    val kind: String, val tmdb: String, val title: String, val year: Int = 0,
    val overview: String = "", val poster: String = "", val backdrop: String = "",
    val status: String = "missing", val progress: Int = -1, val playId: String = "",
    val genres: List<String> = emptyList(), val score: Double = 0.0, val rating: String = "",
    val saved: Boolean = false, val following: Boolean = false,
    val seasons: List<Int> = emptyList(), val requestId: String = "", val fourK: Boolean = false,
) {
    val key get() = "$kind:tmdb:$tmdb"
}

internal data class RequestStatus(val status: String, val progress: Int = -1)
internal interface AcquisitionBackend {
    fun season(tmdb: String, number: Int): List<DiscoveryEpisode> = emptyList()
    fun details(kind: String, tmdb: String): DiscoveryDetails = error("Metadata unavailable")
    fun genre(kind: String, genre: String) = discover(kind, "popular", "")
    fun submit(kind: String, tmdb: String, seasons: List<Int>): Long {
        require(seasons.isEmpty())
        return submit(kind, tmdb)
    }
    fun decide(id: Long, approve: Boolean): Unit = error("Approvals unavailable")
    fun library(): List<DiscoveryCard>
    fun discover(kind: String, row: String, q: String): List<DiscoveryCard>
    fun submit(kind: String, tmdb: String): Long
    fun status(id: Long): RequestStatus
    fun image(size: String, file: String): ByteArray
}

@Serializable internal data class Entry(val user: Long, val id: Long, val card: DiscoveryCard)
@Serializable private data class Selection(
    val kind: String, val tmdb: String, val seasons: List<Int> = emptyList(), val fourK: Boolean = false,
)
@Serializable internal data class Results(val items: List<DiscoveryCard>)

class AcquisitionService internal constructor(
    private val backend: AcquisitionBackend, data: File,
    private val playable: () -> Set<String> = { emptySet() },
) {
    // The upstream member is shared. Only this file determines whose history a viewer may see.
    private val file = File(data, "requests.json")
    private var history = if (file.exists()) Json.decodeFromString<List<Entry>>(file.readText()) else emptyList()
    private val seen = linkedMapOf<Pair<Long, String>, DiscoveryCard>()
    private var library = emptyMap<String, DiscoveryCard>()
    private var playIds = emptySet<String>()
    private var refreshAt = 0L
    internal var desk: PreviewDesk? = null
        private set
    internal var scanner: PreviewLibrary? = null
        private set

    private fun save(entries: List<Entry>) {
        val temp = File(file.parentFile, "requests.json.tmp")
        temp.writeText(Json.encodeToString(entries))
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        history = entries
    }

    @Synchronized internal fun reset(user: Long) {
        desk?.reset(user)
        seen.keys.removeIf { it.first == user }
        save(history.filterNot { it.user == user })
    }

    private fun refresh(force: Boolean = false) {
        if (!force && System.currentTimeMillis() < refreshAt) return
        library = backend.library().associateBy { it.key }
        playIds = runCatching { playable() }.getOrDefault(emptySet())
        refreshAt = System.currentTimeMillis() + 30_000
    }

    private fun decorate(card: DiscoveryCard, entry: Entry?): DiscoveryCard {
        if (card.key in playIds) return card.copy(status = "available", playId = card.key)
        if (library[card.key]?.status == "available") return card.copy(status = "available")
        if (entry == null) return card
        val result = backend.status(entry.id)
        if (result.status == "withdrawn") return card.copy(status = "missing")
        return card.copy(status = result.status, progress = result.progress)
    }

    @Synchronized internal fun browse(user: Long, kind: String, row: String, q: String): List<DiscoveryCard> {
        require(kind in listOf("movie", "show") && row in listOf("trending", "popular", "library") && q.length <= 150)
        refresh()
        val cards = if (row == "library") library.values.filter {
            it.kind == kind && it.status == "available" && it.title.contains(q, ignoreCase = true)
        }.sortedBy { it.title.lowercase() } else backend.discover(kind, row, q)
        val mine = history.filter { it.user == user }.associateBy { it.card.key }
        return cards.distinctBy { it.key }.map { card ->
            if (card.status == "missing") {
                val key = user to card.key
                seen.remove(key)
                seen[key] = card
                if (seen.size > 2000) seen.remove(seen.keys.first())
            }
            decorate(card, mine[card.key])
        }
    }

    @Synchronized internal fun request(user: Long, kind: String, tmdb: String): DiscoveryCard {
        val key = "$kind:tmdb:$tmdb"
        val card = requireNotNull(seen[user to key]) { "Search again before requesting this title." }
        refresh(force = true)
        if (key in playIds || library[key]?.status == "available") return decorate(card, null)
        var existing = history.firstOrNull { it.card.key == key }
        if (existing != null && backend.status(existing.id).status == "withdrawn") {
            save(history.filterNot { it.card.key == key })
            existing = null
        }
        val id = existing?.id ?: backend.submit(kind, tmdb)
        if (history.none { it.user == user && it.card.key == key }) save(history + Entry(user, id, card))
        return decorate(card, Entry(user, id, card))
    }

    @Synchronized internal fun requests(user: Long): List<DiscoveryCard> {
        refresh()
        return history.asReversed().filter { it.user == user }.map { decorate(it.card, it) }
            .filterNot { it.status == "missing" }
    }

    // Only immutable, content-addressed TMDB artwork is shared within this preview.
    // Keep the lock out of network I/O so one slow image can't block other cards.
    private val images = LinkedHashMap<Pair<String, String>, ByteArray>(64, 0.75f, true)
    private var imageBytes = 0
    internal fun image(size: String, file: String): ByteArray {
        if (size !in setOf("w342", "w1280")) return backend.image(size, file)
        val key = size to file
        synchronized(images) { images[key]?.let { return it } }
        val bytes = backend.image(size, file)
        if (bytes.size in 1..2_000_000) synchronized(images) {
            imageBytes += bytes.size - (images.put(key, bytes)?.size ?: 0)
            val iter = images.entries.iterator()
            while (imageBytes > 20 * 1024 * 1024 || images.size > 350) {
                imageBytes -= iter.next().value.size
                iter.remove()
            }
        }
        return bytes
    }

    companion object {
        internal fun open(data: File, video: VideoBackend): AcquisitionService? {
            val url = System.getenv("UNISON_HOLYARRS_URL")?.trimEnd('/')?.ifBlank { null } ?: return null
            val credentials = File(requireNotNull(System.getenv("UNISON_HOLYARRS_CREDENTIALS")))
            val pilot = SeerrPilot.configured()
            if (pilot != null) check(video is dev.unison.server.video.PreviewVideoBackend)
            val source = HolyArrs(url, credentials)
            return AcquisitionService(source, data) {
                buildSet {
                    for (kind in listOf("movie", "show")) {
                        var offset = 0
                        do {
                            val page = video.listItems(kind, VideoListQuery(limit = 200, offset = offset))
                            if (page.items.isEmpty()) break
                            addAll(page.items.map { it.id })
                            offset += page.items.size
                        } while (offset < page.total)
                    }
                }
            }.also { service ->
                if (video is dev.unison.server.video.PreviewVideoBackend) {
                    service.desk = PreviewDesk(source, data, video, service.history, pilot = pilot)
                    if (System.getenv("UNISON_PREVIEW_SCAN") == "1") {
                        service.scanner = PreviewLibrary(data, video, source, requireNotNull(service.desk)).also { it.start() }
                    }
                }
            }
        }
    }
}

internal suspend fun ApplicationCall.acquisitionResponse(block: suspend () -> Unit) {
    try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: Forbidden) {
        throw e
    } catch (e: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest, Message("Invalid selection. Refresh Discover and try again."))
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (e: Exception) {
        respond(HttpStatusCode.BadGateway, Message("Could not reach the request service. Try again later."))
    }
}

// Cached artwork IDs can end in .jpg even when the stored image is PNG or WebP.
// Never serve a URL, an upstream error document or executable markup as an image.
internal fun artworkType(bytes: ByteArray): ContentType {
    fun matches(offset: Int, vararg signature: Int) = bytes.size >= offset + signature.size &&
        signature.indices.all { bytes[offset + it].toInt() and 255 == signature[it] }
    return when {
        matches(0, 0xff, 0xd8, 0xff) -> ContentType.Image.JPEG
        matches(0, 137, 80, 78, 71, 13, 10, 26, 10) -> ContentType.Image.PNG
        matches(0, 82, 73, 70, 70) && matches(8, 87, 69, 66, 80) -> ContentType("image", "webp")
        else -> error("Unrecognized artwork format")
    }
}

internal fun Route.acquisitionRoutes(service: AcquisitionService) {
    service.scanner?.let { libraryAdminRoutes(it) }
    route("/video/acquisition") {
        val desk = service.desk
        if (desk != null) previewDeskRoutes(desk) else legacyAcquisitionRoutes(service)
        get("/image/{size}/{file}") {
            call.acquisitionResponse {
                val size = call.parameters["size"].orEmpty()
                val file = call.parameters["file"].orEmpty()
                call.response.header("Cache-Control", "private, no-store")
                if (call.policy.restricted && desk?.artAllowed(call.user.id, "/api/video/acquisition/image/$size/$file", call.policy) != true)
                    throw Forbidden("Artwork unavailable")
                val bytes = try {
                    service.image(size, file)
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (size != "cached") throw e
                    val replacement = desk?.replacementPoster("/api/video/acquisition/image/cached/$file", call.policy) ?: throw e
                    service.image("w342", replacement)
                }
                call.respondBytes(bytes, artworkType(bytes))
            }
        }
    }
}

private fun Route.legacyAcquisitionRoutes(service: AcquisitionService) {
        fun ApplicationCall.legacyAccess() {
            response.header("Cache-Control", "private, no-store")
            if (policy.restricted) throw Forbidden("Discovery requires the household preview")
        }
        get("/browse") {
            call.legacyAccess()
            val p = call.request.queryParameters
            call.acquisitionResponse {
                call.respond(Results(service.browse(call.user.id, p["kind"] ?: "movie", p["row"] ?: "trending", p["q"].orEmpty().trim())))
            }
        }
        get("/requests") {
            call.legacyAccess()
            call.acquisitionResponse { call.respond(Results(service.requests(call.user.id))) }
        }
        post("/requests") {
            call.legacyAccess()
            val item = call.receive<Selection>()
            val allowed = when (item.kind) {
                "movie" -> call.policy.movies
                "show" -> call.policy.shows
                else -> false
            }
            if (!allowed || item.fourK || item.seasons.isNotEmpty() || call.policy.weekly >= 0 ||
                AccountMovies.configured || System.getenv("UNISON_HOUSEHOLD_SANDBOX") == "1" || System.getenv("UNISON_ACQUISITION_LAB") == "1")
                throw Forbidden("This request requires the household preview")
            call.acquisitionResponse { call.respond(service.request(call.user.id, item.kind, item.tmdb)) }
        }
}
