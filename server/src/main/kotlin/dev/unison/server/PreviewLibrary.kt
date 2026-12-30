package dev.unison.server

import dev.unison.server.video.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory

private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

/** Only the preview opts in. The original read-only manifest remains an independent recovery point. */
internal class PreviewLibrary(
    data: File, private val video: PreviewVideoBackend, private val source: AcquisitionBackend,
    private val desk: PreviewDesk, private val clock: () -> Long = System::currentTimeMillis,
    private val inspect: (String) -> JSONObject = video::inspect,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger("PreviewLibrary")
    private val interval = 15L
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "preview-inventory").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val running = AtomicBoolean()
    private val checkpoint = File(data, "library-index.json")
    private val seed = File(data, "season-index.json")
    private var index = if (checkpoint.exists()) JSONObject(checkpoint.readText()).also {
        require(it.getInt("schema") == 1)
        video.prepare(it.getJSONArray("rows"), it.getLong("revision"))()
    } else JSONObject().put("schema", 1).put("rows", JSONArray(video.manifest.readText()))
        .put("revision", 0L).put("seasons", if (seed.isFile) JSONObject(seed.readText()) else JSONObject())
    @Volatile private var report = index.optJSONObject("report") ?: JSONObject()
    @Volatile private var next = 0L
    @Volatile private var closed = false

    fun start() {
        // Inventory and request permissions have independent lifecycles.
        if (System.getenv("UNISON_INVENTORY_TIMER") == "0") return
        next = clock() + 5_000
        worker.scheduleWithFixedDelay({
            if (!closed && running.compareAndSet(false, true)) execute(if (report.has("updated")) "Scheduled" else "Initial")
            next = clock() + TimeUnit.MINUTES.toMillis(interval)
        }, 5, interval * 60, TimeUnit.SECONDS)
        // The lab contains a single fixture. Keep both stable-file checks but avoid
        // waiting for the next library-wide scan after HolyArrs installs it.
        if (desk.lab) worker.scheduleWithFixedDelay({
            if (!closed && video.catalog.titles.isEmpty() &&
                File(video.root, "Movies").listFiles()?.isNotEmpty() == true &&
                running.compareAndSet(false, true)) execute("Lab import")
        }, 8, 6, TimeUnit.SECONDS)
    }

    fun queue(): Boolean {
        if (closed || !running.compareAndSet(false, true)) return false
        worker.execute { execute("Manual") }
        return true
    }

    private fun execute(trigger: String) {
        val started = clock()
        try {
            runScan(trigger)
            val latest = report.getJSONArray("history").getJSONObject(0)
            if (!desk.lab && trigger != "Confirmation" && !latest.optBoolean("protected") && latest.optInt("deferred") > 0) {
                worker.schedule({
                    if (!closed && running.compareAndSet(false, true)) execute("Confirmation")
                }, 65, TimeUnit.SECONDS)
            }
        } catch (e: Exception) {
            log.warn("Preview inventory did not complete ({})", e.javaClass.simpleName)
            val previous = JSONObject(report.toString())
            val event = JSONObject().put("trigger", trigger).put("started", started).put("finished", clock())
                .put("protected", true).put("error", "Scan failed. Check the preview mounts and index storage.")
            report = previous.put("protected", true).put("history", history(event))
        } finally { running.set(false) }
    }

    private fun history(event: JSONObject) = JSONArray(listOf(event) +
        report.optJSONArray("history")?.objects().orEmpty().take(19))

    @Synchronized fun runScan(trigger: String = "Manual") {
        val started = clock()
        val previous = index.getJSONArray("rows")
        val state = index.optJSONObject("state") ?: JSONObject()
        val resolver by lazy { PreviewResolver(source, previous) }
        val result = PreviewScan(video.root, clock).scan(previous, state) { path, old ->
            check(!closed)
            val matches = resolver.resolve(path, old)
            if (desk.lab) require(matches.all { it.optString("kind") == "movie" && it.optString("tmdb") == "775" })
            if (matches.isNotEmpty()) {
                val technical = inspect(path)
                for (row in matches) for (key in technical.keySet()) row.put(key, technical.get(key))
            }
            matches
        }
        val rows = result.getJSONArray("rows")
        val issues = result.getJSONArray("issues")
        val seasons = JSONObject(index.getJSONObject("seasons").toString())
        val records = rows.objects()
        var enriched = 0
        if (!result.getBoolean("protected")) {
            records.filter { it.optBoolean("needsMetadata") }.sortedBy { it.optLong("lastAttempt") }.take(6).forEach { row ->
                check(!closed)
                val updated = resolver.enrich(row)
                updated.keySet().forEach { row.put(it, updated.get(it)) }
                row.put("lastAttempt", started)
                if (!row.optBoolean("needsMetadata")) enriched++
            }
        }
        val versions = analyze(records, issues, seasons, !result.getBoolean("protected"))
        val finished = clock()
        val event = JSONObject().put("started", started).put("finished", finished).put("trigger", trigger).put("error", "")
        for (k in listOf("files","added","removed","changed","deferred","unchanged","protected")) event.put(k, result.get(k))
        val summary = JSONObject().put("updated", finished).put("history", history(event))
            .put("issues", JSONArray(issues.objects().take(500))).put("versions", versions)
        for (k in listOf("files","bytes","sidecars","protected")) summary.put(k, result.get(k))
        val changed = enriched > 0 || listOf("added","removed","changed").any { result.getInt(it) > 0 }
        val revision = if (changed) maxOf(finished, video.revision + 1) else video.revision
        // Validate the entire candidate generation before committing either disk or memory.
        val publish = if (changed) video.prepare(rows, revision) else null
        val candidate = JSONObject().put("schema", 1).put("revision", revision).put("rows", rows)
            .put("state", result.getJSONObject("state")).put("seasons", seasons).put("report", summary)
        check(!closed)
        val draft = File(checkpoint.parentFile, "library-index.next")
        draft.bufferedWriter().use { candidate.write(it) }
        check(!closed)
        Files.move(draft.toPath(), checkpoint.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        index = candidate
        synchronized(desk) {
            publish?.invoke()
            report = summary
            desk.arrivals()
        }
    }

    private fun analyze(rows: List<JSONObject>, issues: JSONArray, seasons: JSONObject, online: Boolean): Int {
        fun flag(type: String, title: String, text: String) {
            issues.put(JSONObject().put("type", type).put("title", title).put("detail", text))
        }
        fun key(row: JSONObject) = row.optString("kind") + ":" + row.optString("tmdb")
        fun name(row: JSONObject) = row.optString("title") + if (row.optString("kind") == "episode")
            " · S" + row.optInt("season") + " E" + row.optInt("episode") else ""
        var versions = 0
        val cuts = rows.groupBy { Triple(key(it), it.optInt("season"), it.optInt("episode")) }
        for (group in cuts.values) {
            val files = group.distinctBy { it.getString("path") }
            if (files.size <= 1) continue
            versions += files.size - 1
            val title = name(files.first())
            val variants = files.groupBy { listOf(it.optLong("size"), it.optInt("height"), it.optLong("durationMs"), it.optString("video")) }
            if (variants.values.any { it.size > 1 }) flag("duplicate", title, "Possible duplicate files with identical size, duration, resolution and codec. No files changed.")
            flag("version", title, files.joinToString(" · ") {
                listOf(PreviewVersions.edition(it.getString("path").substringAfterLast('/')),
                    it.optInt("height").toString() + "p", it.optString("video")).filter(String::isNotBlank).joinToString(" ")
            })
        }
        val folderIds = rows.groupBy { it.getString("path").substringBeforeLast('/').split('/').take(2) }
        folderIds.filter { it.key.size == 2 && it.value.map(::key).distinct().size > 1 }.forEach { (folder, group) ->
            flag("match", folder.last(), "Conflicting IDs in one folder · " + group.map { it.optString("title") }.distinct().joinToString())
        }
        for (r in rows) {
            val explicit = Regex("(?i)tmdb[- :_=]+([0-9]+)").find(r.optString("path"))?.groupValues?.get(1)
            if (explicit != null && explicit != r.optString("tmdb")) flag("match", name(r), "File tag and catalog ID disagree")
            if (r.optBoolean("needsMetadata")) flag("metadata", name(r), "Metadata incomplete. Will retry automatically.")
        }
        val shows = rows.filter { it.optString("kind") == "episode" && it.optInt("season") > 0 }
            .groupBy { it.getString("tmdb") + "-" + it.getInt("season") }
        for (series in shows.values.map { it.first() }.groupBy { it.getString("tmdb") }.values) {
            val numbers = series.map { it.getInt("season") }.toSet()
            val absent = (1..minOf(99, numbers.maxOrNull() ?: 0)).filterNot { it in numbers }
            if (absent.isNotEmpty()) flag("gap", series.first().getString("title"), "Missing seasons · " + absent.joinToString())
        }
        val today = LocalDate.now()
        val oldest = shows.keys.sortedBy { seasons.optJSONObject(it)?.optLong("at") ?: 0L }
        var lookups = 0
        for (id in oldest) {
            val group = shows.getValue(id)
            val sample = group.first()
            val season = sample.getInt("season")
            val title = sample.getString("title") + " · Season " + season
            val known = seasons.optJSONObject(id) ?: JSONObject()
            if (online && !closed && lookups < 4 && clock() - known.optLong("at") > 86_400_000L) {
                lookups++
                val episodes = runCatching { source.season(sample.getString("tmdb"), season) }.getOrNull()
                if (!episodes.isNullOrEmpty()) {
                    val days = JSONObject()
                    episodes.forEach { days.put(it.episode.toString(), it.airDay) }
                    known.put("days", days)
                } else flag("metadata", title, "Season check unavailable. Keeping previous episode data.")
                seasons.put(id, known.put("at", clock()))
            }
            val present = group.map { it.getInt("episode") }.toSet()
            val expected = (1..minOf(1000, present.maxOrNull() ?: 0)).toMutableSet()
            val days = known.optJSONObject("days") ?: JSONObject()
            val providerNumbers = days.keySet().mapNotNull(String::toIntOrNull).filter { it > 0 }
            val runtime = sample.optLong("durationMs") / 60_000
            // Series providers sometimes omit a feature-length installment and number
            // every subsequent season differently. Never label those as missing files.
            if (providerNumbers.isNotEmpty()) {
                val reason = when {
                    present.size == 1 && runtime >= 75 && providerNumbers.size >= 5 ->
                        "One " + runtime + "-minute installment here, " + providerNumbers.size + " episodes in the source."
                    present.size > providerNumbers.size && (present.maxOrNull() ?: 0) > providerNumbers.max() ->
                        present.size.toString() + " local episodes, " + providerNumbers.size + " listed in the source."
                    else -> null
                }
                if (reason != null) {
                    flag("match", title, reason + " Check season numbering. No files changed.")
                    continue
                }
            }
            for (n in days.keySet()) {
                val day = runCatching { LocalDate.parse(days.optString(n)) }.getOrNull() ?: continue
                val number = n.toIntOrNull() ?: continue
                if (day > today) expected.remove(number) else expected.add(number)
            }
            val gaps = (expected - present).sorted()
            if (gaps.isNotEmpty()) flag("gap", title, "Missing episode numbers · " + gaps.take(40).joinToString() +
                if (gaps.size > 40) " and " + (gaps.size - 40) + " more" else "")
        }
        return versions
    }

    fun dashboard(): JSONObject {
        val gpu = PreviewGpu.snapshot()
        val catalog = video.catalog
        val result = JSONObject(report.toString())
        val health = JSONArray()
        fun service(name: String, ok: Boolean, detail: String) {
            health.put(JSONObject().put("name", name).put("ok", ok).put("detail", detail))
        }
        service("Unison", true, "Native preview player")
        val ready = result.has("updated") && !result.optBoolean("protected")
        service("Library scanner", ready, when {
            !result.has("updated") -> "Waiting for the first inventory"
            ready -> "Read-only inventory"
            else -> "Removals paused. Check the latest scan."
        })
        service("Metadata", result.optJSONArray("issues")?.objects().orEmpty().none { it.optString("type") == "metadata" },
            "Cached catalog and HolyArrs metadata checks")
        service("NVIDIA", gpu.totalMiB > 0, gpu.name.ifBlank { "GPU telemetry unavailable" })
        val libs = catalog.libraries()
        return result.put("running", running.get()).put("intervalMinutes", interval).put("nextScan", next)
            .put("movies", libs.first().count).put("shows", libs.last().count)
            .put("episodes", catalog.series.keys.sumOf { id -> catalog.seasons(id).sumOf { it.episodeCount } })
            .put("sessions", video.activeSessions()).put("health", health)
            .put("gpu", JSONObject().put("available", gpu.totalMiB > 0).put("name", gpu.name)
                .put("load", gpu.load).put("memoryUsed", gpu.memoryMiB.coerceAtLeast(0) * 1048576L)
                .put("memoryTotal", gpu.totalMiB.coerceAtLeast(0) * 1048576L)
                .put("encoder", gpu.encodePct).put("decoder", gpu.decodePct))
    }

    override fun close() {
        closed = true
        worker.shutdownNow()
    }
}

internal fun Route.libraryAdminRoutes(library: PreviewLibrary) {
    get("/video/library-admin") {
        requireAdminRole(call.user.role)
        call.response.header(HttpHeaders.CacheControl, "private, no-store")
        val text = withContext(Dispatchers.IO) { library.dashboard().toString() }
        call.respondText(text, ContentType.Application.Json)
    }
    post("/video/library-admin/scan") {
        requireAdminRole(call.user.role)
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(JSONObject().put("started", library.queue()).toString(), ContentType.Application.Json)
    }
}
