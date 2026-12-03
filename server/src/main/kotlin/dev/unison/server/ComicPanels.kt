package dev.unison.server

import java.sql.Connection
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.slf4j.LoggerFactory

/** `UNISON_COMIC_PANELS`: `all` works on request and in the background, `open` only for issues a reader asked for, `off` computes nothing. */
enum class PanelMode {
    ALL, OPEN, OFF;

    val text get() = name.lowercase()

    companion object {
        fun parse(text: String?): PanelMode = when (text?.trim()?.lowercase()) { "open" -> OPEN; "off" -> OFF; else -> ALL }
    }
}

@Serializable class PanelPageOut(val page: Int, val state: String, val width: Int, val height: Int, val confidence: Double, val panels: List<List<Double>>, val rtl: List<Int>, val note: String)

/** `panels` of a page are `[x, y, w, h]` in left-to-right order; `rtl` holds their indices in right-to-left order. */
@Serializable class PanelsAnswer(val issue: String, val version: Int, val stamp: Long, val enabled: Boolean, val complete: Boolean, val pages: List<PanelPageOut>)

@Serializable class PanelsStatus(val enabled: Boolean, val mode: String, val version: Int, val pages: Long, val done: Long, val running: Boolean)

/** One stored page. */
class StoredPanels(val width: Int, val height: Int, val confidence: Double, val panels: List<PanelRect>, val note: String)

/**
 * The panels of every comic page, worked out once and kept in `comic_panels` on the catalog's connection. A row counts only while its stamp is the
 * issue's current stamp and its version the current detector version; any other row is as good as absent and is overwritten when recomputed.
 * One low-priority thread computes them: issues a reader asked for first (newest request first, from the page given), then, in mode `all`, the
 * whole library in the background, never while a library scan runs.
 */
class ComicPanels(
    private val db: Connection,
    private val comics: Comics,
    private val archives: ComicArchives,
    val mode: PanelMode = PanelMode.ALL,
    private val detect: (ByteArray) -> PanelPage = PanelDetector::detect,
    val version: Int = PanelDetector.VERSION,
    private val scanning: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val startDelayMs: Long = 2 * 60_000L,
    private val idleMs: Long = 60_000L,
    private val batch: Int = 8,
) {
    private val log = LoggerFactory.getLogger("Comics")
    private val json = Json { encodeDefaults = true }

    val enabled get() = mode != PanelMode.OFF

    init {
        synchronized(db) {
            db.createStatement().use { s ->
                s.execute(
                    """CREATE TABLE IF NOT EXISTS comic_panels (
                    issue TEXT NOT NULL, page INTEGER NOT NULL, stamp INTEGER NOT NULL, version INTEGER NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL,
                    confidence REAL NOT NULL, panels TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', PRIMARY KEY (issue, page))""",
                )
            }
        }
    }

    // ---- storage

    /** The pages of the issue that have a row for its current stamp and the current version. */
    fun stored(issue: ComicIssue): Map<Int, StoredPanels> = synchronized(db) {
        db.prepareStatement("SELECT page, width, height, confidence, panels, note FROM comic_panels WHERE issue = ? AND stamp = ? AND version = ? AND page < ?").use { p ->
            p.setString(1, issue.id); p.setLong(2, issue.stamp); p.setInt(3, version); p.setInt(4, issue.pages)
            p.executeQuery().use { r ->
                buildMap { while (r.next()) put(r.getInt(1), StoredPanels(r.getInt(2), r.getInt(3), r.getDouble(4), parse(r.getString(5)), r.getString(6))) }
            }
        }
    }

    /** Writes pages in one small batch; an existing row of the same page, valid or not, is replaced. */
    fun store(issue: ComicIssue, pages: Map<Int, PanelPage>) {
        if (pages.isEmpty()) return
        synchronized(db) {
            // One transaction for the batch. Inside one already open (autoCommit off) the caller's commit decides: nothing is committed or rolled back here.
            val own = db.autoCommit
            if (own) db.autoCommit = false
            try {
                db.prepareStatement(
                    "INSERT INTO comic_panels (issue, page, stamp, version, width, height, confidence, panels, note) VALUES (?,?,?,?,?,?,?,?,?) " +
                        "ON CONFLICT(issue, page) DO UPDATE SET stamp = excluded.stamp, version = excluded.version, width = excluded.width, height = excluded.height, confidence = excluded.confidence, panels = excluded.panels, note = excluded.note",
                ).use { p ->
                    for ((n, page) in pages) {
                        p.setString(1, issue.id); p.setInt(2, n); p.setLong(3, issue.stamp); p.setInt(4, version); p.setInt(5, page.width); p.setInt(6, page.height)
                        p.setDouble(7, round(page.confidence)); p.setString(8, encode(page.panels)); p.setString(9, page.note)
                        p.addBatch()
                    }
                    p.executeBatch()
                }
                if (own) db.commit()
            } catch (e: Throwable) {
                if (own) runCatching { db.rollback() }
                throw e
            } finally {
                if (own) db.autoCommit = true
            }
        }
    }

    /** The issue is gone or its file changed: its rows go. */
    fun forget(id: String) {
        synchronized(db) { db.prepareStatement("DELETE FROM comic_panels WHERE issue = ?").use { it.setString(1, id); it.executeUpdate() } }
        synchronized(lock) { asked.remove(id); failed.remove(id) }
    }

    /** Issue id to the number of its pages that have a valid row, for every issue that has any. One query. */
    private fun validCounts(): Map<String, Int> = synchronized(db) {
        db.prepareStatement("SELECT p.issue, COUNT(*) FROM comic_panels p JOIN comic_issues i ON i.id = p.issue WHERE p.stamp = i.stamp AND p.version = ? AND p.page < i.pages GROUP BY p.issue").use { p ->
            p.setInt(1, version)
            p.executeQuery().use { r -> buildMap { while (r.next()) put(r.getString(1), r.getInt(2)) } }
        }
    }

    /** Series in which anyone has a place. */
    private fun seriesWithPlaces(): Set<String> = synchronized(db) {
        db.createStatement().use { s -> s.executeQuery("SELECT DISTINCT i.series FROM comic_progress p JOIN comic_issues i ON i.id = p.issue").use { r -> buildSet { while (r.next()) add(r.getString(1)) } } }
    }

    // ---- answers

    fun answer(issue: ComicIssue): PanelsAnswer = answer(issue, stored(issue))

    private fun answer(issue: ComicIssue, rows: Map<Int, StoredPanels>): PanelsAnswer {
        val pages = (0 until issue.pages).map { n ->
            val r = rows[n] ?: return@map PanelPageOut(n, "pending", 0, 0, 0.0, emptyList(), emptyList(), "")
            PanelPageOut(
                n, if (r.panels.isEmpty()) "none" else "ready", r.width, r.height, r.confidence, r.panels.map { listOf(it.x, it.y, it.w, it.h) },
                PanelOrder.rtlIndices(r.panels, r.width > r.height), r.note,
            )
        }
        return PanelsAnswer(issue.id, version, issue.stamp, enabled, pages.none { it.state == "pending" }, pages)
    }

    /** Counts over every ready, visible issue, without a query per issue. */
    fun status(): PanelsStatus = counts().let { (pages, done) -> PanelsStatus(enabled, mode.text, version, pages, done, running) }

    /** All pages of ready, visible issues, and how many of them have a valid row. */
    private fun counts(): Pair<Long, Long> {
        val pages = synchronized(db) {
            db.createStatement().use { s -> s.executeQuery("SELECT COALESCE(SUM(pages), 0) FROM comic_issues WHERE status = 'ready' AND pages > 0 AND missing_since IS NULL").use { it.next(); it.getLong(1) } }
        }
        val done = synchronized(db) {
            db.prepareStatement("SELECT COUNT(*) FROM comic_panels p JOIN comic_issues i ON i.id = p.issue WHERE p.stamp = i.stamp AND p.version = ? AND p.page < i.pages AND i.status = 'ready' AND i.pages > 0 AND i.missing_since IS NULL").use { p ->
                p.setInt(1, version); p.executeQuery().use { it.next(); it.getLong(1) }
            }
        }
        return pages to done
    }

    /** What a download with the panels adds: pages without a valid row are detected from the bytes the repack already holds, then `panels.json` closes the zip. */
    inner class Collector(private val issue: ComicIssue) {
        private val rows = stored(issue).toMutableMap()
        private val fresh = LinkedHashMap<Int, PanelPage>()

        fun page(n: Int, bytes: ByteArray) {
            if (n in rows) return
            val page = if (n == 0) COVER else safeDetect(bytes)
            fresh[n] = page
            rows[n] = StoredPanels(page.width, page.height, round(page.confidence), page.panels.map(::rounded), page.note)
            if (fresh.size >= batch) flush()
        }

        private fun flush() { store(issue, fresh.toMap()); fresh.clear() }

        fun finish(zip: ZipOutputStream) {
            flush()
            val bytes = json.encodeToString(PanelsAnswer.serializer(), answer(issue, rows)).toByteArray(Charsets.UTF_8)
            val entry = ZipEntry("panels.json")
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong(); entry.compressedSize = bytes.size.toLong()
            entry.crc = CRC32().also { it.update(bytes) }.value
            zip.putNextEntry(entry); zip.write(bytes); zip.closeEntry()
        }
    }

    fun collector(issue: ComicIssue) = Collector(issue)

    private fun safeDetect(bytes: ByteArray): PanelPage =
        try { detect(bytes) } catch (e: Throwable) { log.info("Comic panels: the detector failed on a page: ${e.message ?: e.javaClass.simpleName}"); PanelPage(0, 0, emptyList(), 0.0, "undecodable") }

    // ---- the worker

    private class Ask(val from: Int, val seq: Long)

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = java.lang.Object()
    private val asked = LinkedHashMap<String, Ask>()
    private var seq = 0L
    /** Issues asked for since the background walk began its current issue. */
    private val askedDuring = HashSet<String>()
    /** Issues whose archive as a whole could not be read, with the stamp they had; left alone until the file changes or the server restarts. */
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile var running = false; private set
    private val born = clock()
    private var walkPages = 0L
    private var walkStarted = 0L
    @Volatile private var thread: Thread? = null

    /** Starts the worker thread (nothing in mode `off`). */
    fun start() {
        log.info("Comic panels: mode ${mode.text}")
        if (mode == PanelMode.OFF) return
        thread = Thread({
            while (true) {
                try {
                    if (!step()) synchronized(lock) { if (asked.isEmpty()) lock.wait(waitMs()) }
                } catch (e: InterruptedException) { return@Thread } catch (e: Throwable) {
                    log.warn("Comic panels: the worker met an error: ${e.message}")
                    Thread.sleep(5000)
                }
            }
        }, "comic-panels").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private fun waitMs(): Long = when {
        scanning() -> 1000L
        clock() - born < startDelayMs -> (startDelayMs - (clock() - born)).coerceIn(100L, idleMs)
        else -> idleMs
    }

    /** A reader wants this issue's panels: it goes to the front, and the work starts at `from` and wraps round. */
    fun request(issue: ComicIssue, from: Int) {
        if (!enabled) return
        synchronized(lock) {
            asked.remove(issue.id)
            asked[issue.id] = Ask(from.coerceIn(0, (issue.pages - 1).coerceAtLeast(0)), ++seq)
            askedDuring += issue.id
            lock.notifyAll()
        }
    }

    private fun newestAsked(): Map.Entry<String, Ask>? = synchronized(lock) { asked.entries.maxByOrNull { it.value.seq } }

    /** One unit of work: an asked-for issue, else (mode `all`, no scan, after the start delay) the background walk. False when there was nothing to do. */
    internal fun step(): Boolean {
        if (!enabled) return false
        val a = newestAsked()
        if (a != null) {
            val finished = work(a.key, a.value.from, true)
            if (finished) synchronized(lock) { if (asked[a.key]?.seq == a.value.seq) asked.remove(a.key) }
            return true
        }
        if (mode != PanelMode.ALL || scanning() || clock() - born < startDelayMs) return false
        return walk()
    }

    private fun backgroundMayGo() = mode == PanelMode.ALL && !scanning() && synchronized(lock) { asked.isEmpty() }

    /** One pass over the library; true when it did or began work, false when everything was done already. */
    private fun walk(): Boolean {
        val (all, have) = counts()
        if (have >= all) {
            if (walkPages > 0) { log.info("Comic panels: background walk finished, $walkPages pages in ${((clock() - walkStarted) / 60_000).coerceAtLeast(0)} minutes"); walkPages = 0 }
            return false
        }
        val places = seriesWithPlaces()
        val bySeries = comics.issuesBySeries()
        val series = comics.visibleSeries().sortedBy { it.id !in places } // stable: names stay in order inside each half
        val counts = validCounts()
        var worked = false
        for (s in series) for (issue in bySeries[s.id].orEmpty()) {
            if (!issue.ready) continue
            if ((counts[issue.id] ?: 0) >= issue.pages) continue
            if (failed[issue.id] == issue.stamp) continue
            if (!backgroundMayGo()) return true
            if (walkPages == 0L) walkStarted = clock()
            worked = true
            work(issue.id, 0, false)
        }
        if (!worked && walkPages > 0) {
            log.info("Comic panels: background walk finished, $walkPages pages in ${((clock() - walkStarted) / 60_000).coerceAtLeast(0)} minutes")
            walkPages = 0
        }
        return worked
    }

    /**
     * Works on one issue: its pages without a valid row, from `from` and wrapping round, the archive opened once. An asked-for issue gives way to a
     * newer request, a background one to any request or a scan. True when the issue was finished (or cannot be worked on), false when it was left.
     */
    private fun work(id: String, from: Int, askedJob: Boolean): Boolean {
        val issue = comics.issue(id)?.takeIf { it.ready && it.missingSince == null } ?: return true
        if (failed[id] == issue.stamp) return true
        val have = stored(issue)
        val start = from.coerceIn(0, issue.pages - 1)
        val all = ((start until issue.pages) + (0 until start)).filter { it !in have }
        if (all.isEmpty()) return true
        // The cover is always shown whole: it is stored without being read or detected.
        if (0 in all) store(issue, mapOf(0 to COVER))
        val todo = all.filter { it != 0 }
        if (todo.isEmpty()) return true
        val wasCached = archives.cache.isCached(id)
        val usesBefore = archives.cache.uses(id)
        if (!askedJob) synchronized(lock) { askedDuring.remove(id) }
        val stop: () -> Boolean = if (askedJob) ({ newestAsked()?.key != id }) else ({ !backgroundMayGo() })
        val pending = LinkedHashMap<Int, PanelPage>()
        var handled = 0
        running = true
        try {
            archives.readPages(issue, todo, stop) { n, bytes, why ->
                pending[n] = if (bytes == null) { log.info("Comic panels: page $n of ${java.io.File(issue.path).name} cannot be read: $why"); PanelPage(0, 0, emptyList(), 0.0, "unreadable") } else safeDetect(bytes)
                handled++
                if (!askedJob) walkPages++
                if (pending.size >= batch) { store(issue, pending); pending.clear() }
            }
            return handled == todo.size
        } catch (e: ComicArchives.ArchiveFailure) {
            log.warn("Comic panels: ${java.io.File(issue.path).name} cannot be read as a whole: ${e.message}")
            failed[id] = issue.stamp
            return true
        } catch (e: Throwable) {
            log.warn("Comic panels: ${java.io.File(issue.path).name} could not be worked on: ${e.message}")
            failed[id] = issue.stamp
            return true
        } finally {
            try { store(issue, pending) } catch (e: Throwable) { log.warn("Comic panels: rows were not saved: ${e.message}"); failed[id] = issue.stamp }
            running = false
            // The background walk leaves the page cache as it found it: it drops the folder only when its own single unpacking is the only use
            // the cache has seen (a page request would count as another) and no reader asked for the panels meanwhile.
            if (!askedJob && !wasCached && synchronized(lock) { id !in askedDuring }) archives.cache.dropIfUses(id, usesBefore + 1)
        }
    }

    companion object {
        /** Page 0 is the cover, shown whole. */
        private val COVER = PanelPage(0, 0, emptyList(), 0.0, "cover")
        private fun round(v: Double) = Math.round(v * 10000.0) / 10000.0
        private fun rounded(r: PanelRect) = PanelRect(round(r.x), round(r.y), round(r.w), round(r.h))

        fun encode(panels: List<PanelRect>): String = JSONArray().also { a -> for (r in panels) a.put(JSONArray().put(round(r.x)).put(round(r.y)).put(round(r.w)).put(round(r.h))) }.toString()

        fun parse(text: String): List<PanelRect> = JSONArray(text).let { a -> List(a.length()) { i -> a.getJSONArray(i).let { PanelRect(it.getDouble(0), it.getDouble(1), it.getDouble(2), it.getDouble(3)) } } }
    }
}
