package dev.unison.server

import java.io.File
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.Serializable
import org.json.JSONArray

/** What a scan compares a file against: an issue without its page names. */
class ComicKnown(val id: String, val series: String, val grp: String, val path: String, val stamp: Long, val status: String, val missingSince: Long?, val added: Long, val size: Long = 0)

class ComicSeries(val id: String, val name: String, val year: String, val publisher: String, val direction: String)

class ComicIssue(
    val id: String, val series: String, val grp: String, val number: Double?, val numberLabel: String, val title: String, val summary: String,
    val writers: String, val year: Int, val month: Int, val path: String, val stamp: Long, val kind: String, val pages: Int,
    /** The entry names of the pages in reading order. Empty in the lists (`issues`, `issuesBySeries`), which do not load them: `issue(id)` has them. */
    val pageNames: List<String>,
    val status: String, val error: String, val missingSince: Long?, val direction: String, val added: Long, val updated: Long, val size: Long = 0,
) {
    val ready get() = status == "ready" && pages > 0
}

/** A person's place in one issue: the newest page from any device, and whether any device finished it. */
@Serializable class ComicPlace(val page: Int, val done: Boolean, val updated: Long, val by: String = "")

/**
 * The comics' own tables in `catalog.db`: series, issues and each person's progress. They are not rows of `works`, so the books' scan,
 * which hides what it did not see, never touches them.
 */
class Comics(private val db: Connection) {
    init {
        synchronized(db) {
            db.createStatement().use { s ->
                s.execute("CREATE TABLE IF NOT EXISTS comic_series (id TEXT PRIMARY KEY, name TEXT NOT NULL, year TEXT NOT NULL DEFAULT '', publisher TEXT NOT NULL DEFAULT '', summary TEXT NOT NULL DEFAULT '', direction TEXT NOT NULL DEFAULT 'ltr', updated INTEGER NOT NULL DEFAULT 0)")
                s.execute(
                    """CREATE TABLE IF NOT EXISTS comic_issues (
                    id TEXT PRIMARY KEY, series TEXT NOT NULL, grp TEXT NOT NULL DEFAULT '', number REAL, number_label TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '', summary TEXT NOT NULL DEFAULT '', writers TEXT NOT NULL DEFAULT '', year INTEGER NOT NULL DEFAULT 0, month INTEGER NOT NULL DEFAULT 0,
                    path TEXT NOT NULL, stamp INTEGER NOT NULL DEFAULT 0, kind TEXT NOT NULL DEFAULT '', pages INTEGER NOT NULL DEFAULT 0, page_names TEXT NOT NULL DEFAULT '[]',
                    status TEXT NOT NULL DEFAULT 'ready', error TEXT NOT NULL DEFAULT '', missing_since INTEGER, direction TEXT NOT NULL DEFAULT 'ltr',
                    added INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL DEFAULT 0)""",
                )
                // A reader's own choice of direction for a series: '' follows the files. The column is added to databases made without it.
                val columns = s.executeQuery("PRAGMA table_info(comic_series)").use { r -> buildList { while (r.next()) add(r.getString("name")) } }
                if ("direction_set" !in columns) s.execute("ALTER TABLE comic_series ADD COLUMN direction_set TEXT NOT NULL DEFAULT ''")
                // The archive's size in bytes, for clients that show what a download takes; 0 until the scan has seen the file. Added to databases made without it.
                val issueColumns = s.executeQuery("PRAGMA table_info(comic_issues)").use { r -> buildList { while (r.next()) add(r.getString("name")) } }
                if ("size" !in issueColumns) s.execute("ALTER TABLE comic_issues ADD COLUMN size INTEGER NOT NULL DEFAULT 0")
                s.execute("CREATE INDEX IF NOT EXISTS comic_issues_series ON comic_issues (series)")
                // What a person keeps on My shelf: a whole series (`kind` series, `ref` its id) or a single issue (`kind` issue).
                s.execute("CREATE TABLE IF NOT EXISTS comic_shelf (user INTEGER NOT NULL, kind TEXT NOT NULL, ref TEXT NOT NULL, added INTEGER NOT NULL, PRIMARY KEY (user, kind, ref))")
                s.execute("CREATE TABLE IF NOT EXISTS comic_progress (user INTEGER NOT NULL, issue TEXT NOT NULL, device TEXT NOT NULL, page INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL, name TEXT NOT NULL DEFAULT '', PRIMARY KEY (user, issue, device))")
            }
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> = synchronized(db) {
        db.prepareStatement(sql).use { p -> args.forEachIndexed { i, a -> p.setObject(i + 1, a) }; p.executeQuery().use { r -> buildList { while (r.next()) add(read(r)) } } }
    }
    private fun exec(sql: String, vararg args: Any?): Int = synchronized(db) {
        db.prepareStatement(sql).use { p -> args.forEachIndexed { i, a -> p.setObject(i + 1, a) }; p.executeUpdate() }
    }
    private fun <T> transaction(block: () -> T): T = synchronized(db) {
        if (!db.autoCommit) return@synchronized block()
        db.autoCommit = false
        try {
            val r = block()
            db.commit()
            r
        } catch (e: Throwable) {
            runCatching { db.rollback() }
            throw e
        } finally {
            db.autoCommit = true
        }
    }

    private fun series(r: ResultSet) = ComicSeries(r.getString("id"), r.getString("name"), r.getString("year"), r.getString("publisher"), r.getString("direction_set").ifBlank { r.getString("direction") })
    /** Every column of an issue except the page names, which only opening a page needs; the lists select these. */
    private val LIST_COLUMNS = "id, series, grp, number, number_label, title, summary, writers, year, month, path, stamp, kind, pages, status, error, missing_since, direction, added, updated, size"

    /** A row of `SELECT *` has the page names; a row of [LIST_COLUMNS] has none and its `pageNames` is empty. */
    private fun issue(r: ResultSet, names: Boolean = true) = ComicIssue(
        r.getString("id"), r.getString("series"), r.getString("grp"), r.getDouble("number").takeIf { !r.wasNull() }, r.getString("number_label"), r.getString("title"),
        r.getString("summary"), r.getString("writers"), r.getInt("year"), r.getInt("month"), r.getString("path"), r.getLong("stamp"), r.getString("kind"), r.getInt("pages"),
        if (names) JSONArray(r.getString("page_names")).let { a -> List(a.length()) { a.getString(it) } } else emptyList(), r.getString("status"), r.getString("error"),
        r.getLong("missing_since").takeIf { !r.wasNull() }, r.getString("direction"), r.getLong("added"), r.getLong("updated"), r.getLong("size"),
    )

    fun series(id: String): ComicSeries? = query("SELECT * FROM comic_series WHERE id = ?", id) { series(it) }.firstOrNull()
    fun issue(id: String): ComicIssue? = query("SELECT * FROM comic_issues WHERE id = ?", id) { issue(it) }.firstOrNull()
    /** The issues of a series that are not hidden, in reading order, without their page names. */
    fun issues(seriesId: String): List<ComicIssue> = readingOrder(query("SELECT $LIST_COLUMNS FROM comic_issues WHERE series = ? AND missing_since IS NULL", seriesId) { issue(it, names = false) })
    fun knownIssues(): List<ComicKnown> = query("SELECT id, series, grp, path, stamp, status, missing_since, added, size FROM comic_issues") {
        ComicKnown(it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getLong(5), it.getString(6), it.getLong(7).takeIf { _ -> !it.wasNull() }, it.getLong(8), it.getLong(9))
    }
    /** Series id to name, year and publisher. */
    fun knownSeries(): MutableMap<String, Triple<String, String, String>> =
        query("SELECT id, name, year, publisher FROM comic_series") { it.getString(1) to Triple(it.getString(2), it.getString(3), it.getString(4)) }.toMap().toMutableMap()
    fun presentCount(): Int = query("SELECT COUNT(*) FROM comic_issues WHERE missing_since IS NULL") { it.getInt(1) }.first()

    fun putSeries(s: ComicSeries, now: Long) {
        exec(
            "INSERT INTO comic_series (id, name, year, publisher, direction, updated) VALUES (?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name = excluded.name, year = excluded.year, publisher = excluded.publisher, updated = excluded.updated",
            s.id, s.name, s.year, s.publisher, s.direction, now,
        )
    }

    fun putIssue(i: ComicIssue) {
        exec(
            """INSERT INTO comic_issues (id, series, grp, number, number_label, title, summary, writers, year, month, path, stamp, kind, pages, page_names, status, error, missing_since, direction, added, updated, size)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NULL,?,?,?,?) ON CONFLICT(id) DO UPDATE SET series = excluded.series, grp = excluded.grp, number = excluded.number, number_label = excluded.number_label,
            title = excluded.title, summary = excluded.summary, writers = excluded.writers, year = excluded.year, month = excluded.month, path = excluded.path, stamp = excluded.stamp, kind = excluded.kind,
            pages = excluded.pages, page_names = excluded.page_names, status = excluded.status, error = excluded.error, missing_since = NULL, direction = excluded.direction, updated = excluded.updated, size = excluded.size""",
            i.id, i.series, i.grp, i.number, i.numberLabel, i.title, i.summary, i.writers, i.year, i.month, i.path, i.stamp, i.kind, i.pages, JSONArray(i.pageNames).toString(), i.status, i.error, i.direction, i.added, i.updated, i.size,
        )
    }

    /** A file that is unchanged but may have moved: where it is now, and back in the list if it had been hidden. */
    fun relocate(id: String, series: String, grp: String, path: String) {
        exec("UPDATE comic_issues SET series = ?, grp = ?, path = ?, missing_since = NULL WHERE id = ?", series, grp, path, id)
    }

    /** The size of an unchanged file, written when the stored one differs (rows made before the size was kept). */
    fun setSize(id: String, size: Long) { exec("UPDATE comic_issues SET size = ? WHERE id = ?", size, id) }

    fun markMissing(id: String, now: Long) { exec("UPDATE comic_issues SET missing_since = ? WHERE id = ?", now, id) }

    fun delete(id: String) {
        exec("DELETE FROM comic_progress WHERE issue = ?", id)
        exec("DELETE FROM comic_issues WHERE id = ?", id)
    }

    /** Series left with no issue at all go; the direction of the rest follows their issues. */
    fun tidySeries() {
        exec("DELETE FROM comic_series WHERE id NOT IN (SELECT series FROM comic_issues)")
        // Only rows whose direction really changes are written, so a pass over an unchanged library writes nothing.
        val want = "CASE WHEN EXISTS (SELECT 1 FROM comic_issues i WHERE i.series = comic_series.id AND i.missing_since IS NULL AND i.direction = 'rtl') THEN 'rtl' ELSE 'ltr' END"
        exec("UPDATE comic_series SET direction = $want WHERE direction <> $want")
    }

    /** A reader's direction for the series: `ltr` or `rtl`, or blank to follow the files again. False when there is no such series. */
    fun setDirection(id: String, direction: String): Boolean {
        require(direction in setOf("", "ltr", "rtl")) { "Direction is ltr, rtl or empty" }
        return exec("UPDATE comic_series SET direction_set = ? WHERE id = ?", direction, id) > 0
    }

    /** Series that have at least one issue that is not hidden, by name. */
    fun visibleSeries(): List<ComicSeries> =
        query("SELECT * FROM comic_series WHERE id IN (SELECT series FROM comic_issues WHERE missing_since IS NULL)") { series(it) }.sortedWith { a, b -> Scanner.compareNatural(a.name, b.name) }

    /** The issues of every visible series, in reading order, by series, without their page names. */
    fun issuesBySeries(): Map<String, List<ComicIssue>> =
        query("SELECT $LIST_COLUMNS FROM comic_issues WHERE missing_since IS NULL") { issue(it, names = false) }.groupBy { it.series }.mapValues { readingOrder(it.value) }

    // ---- the shelf (what the person keeps on My shelf; see ComicShelf.kt for how an entry is drawn from it)

    class ShelfRow(val kind: String, val ref: String, val added: Long)

    fun shelfRows(user: Long): List<ShelfRow> = query("SELECT kind, ref, added FROM comic_shelf WHERE user = ? ORDER BY added DESC", user) { ShelfRow(it.getString(1), it.getString(2), it.getLong(3)) }

    /** Shelves a series; any single issues of it already on the shelf are absorbed (removed), the series being the one thing shown. */
    fun shelveSeries(user: Long, series: String, now: Long) = transaction {
        exec("DELETE FROM comic_shelf WHERE user = ? AND kind = 'issue' AND ref IN (SELECT id FROM comic_issues WHERE series = ?)", user, series)
        exec("INSERT OR IGNORE INTO comic_shelf (user, kind, ref, added) VALUES (?, 'series', ?, ?)", user, series, now)
    }

    /**
     * Shelves one issue. Nothing is added while its series is on the shelf (it is already shown there); a series with only one
     * issue is shelved as the series, so a one-shot is offered once.
     */
    fun shelveIssue(user: Long, issue: ComicIssue, now: Long) = transaction {
        if (query("SELECT 1 FROM comic_shelf WHERE user = ? AND kind = 'series' AND ref = ?", user, issue.series) { 1 }.isNotEmpty()) return@transaction
        if (dev.homescreenreader.ComicShelfRules.shelvedAsSeries(issues(issue.series).count { it.ready })) {
            shelveSeries(user, issue.series, now)
            return@transaction
        }
        exec("INSERT OR IGNORE INTO comic_shelf (user, kind, ref, added) VALUES (?, 'issue', ?, ?)", user, issue.id, now)
    }

    fun unshelve(user: Long, kind: String, ref: String) { exec("DELETE FROM comic_shelf WHERE user = ? AND kind = ? AND ref = ?", user, kind, ref) }

    /** Entries whose series or issue is gone for good (not merely hidden) are dropped. */
    fun pruneShelf(user: Long) {
        exec("DELETE FROM comic_shelf WHERE user = ? AND kind = 'series' AND ref NOT IN (SELECT id FROM comic_series)", user)
        exec("DELETE FROM comic_shelf WHERE user = ? AND kind = 'issue' AND ref NOT IN (SELECT id FROM comic_issues)", user)
    }

    /** Removes the person's shelf entries (a reset); returns the rows removed. */
    fun clearShelf(user: Long): Int = exec("DELETE FROM comic_shelf WHERE user = ?", user)

    /** Removes every place the person has; returns the rows removed. */
    fun clearPlaces(user: Long): Int = exec("DELETE FROM comic_progress WHERE user = ?", user)

    /**
     * What Home may offer: the person's places newest first (visible, ready issues only); the first to qualify wins. A place not done with
     * page > 0 gives that issue and page; a done place gives the next ready issue in reading order when that one is not done, at its own page.
     */
    fun continueFor(user: Long): ComicContinueItem? {
        val places = places(user)
        if (places.isEmpty()) return null
        val bySeries = issuesBySeries()
        val byId = bySeries.values.flatten().associateBy { it.id }
        fun item(i: ComicIssue, page: Int, updated: Long) = ComicContinueItem(i.id, i.series, series(i.series)?.name.orEmpty(), i.numberLabel, i.title, i.writers, page, i.pages, updated)
        for ((id, p) in places.entries.sortedByDescending { it.value.updated }) {
            val i = byId[id]?.takeIf { it.ready } ?: continue
            if (!p.done) { if (p.page > 0) return item(i, p.page, p.updated); continue }
            val order = bySeries[i.series].orEmpty().filter { it.ready || it.id == i.id }
            val next = order.getOrNull(order.indexOfFirst { it.id == i.id } + 1) ?: continue
            val np = places[next.id]
            if (np?.done == true) continue
            return item(next, np?.page ?: 0, p.updated)
        }
        return null
    }

    /** A reading session's work `comic:<issue>` becomes `comic:<series>:<issue>`; one for an unknown or hidden issue is dropped, other work passes through. */
    fun sessionsWithSeries(sessions: List<SessionIn>): List<SessionIn> = sessions.mapNotNull { s ->
        if (!s.work.startsWith("comic:")) return@mapNotNull s
        val issue = issue(s.work.removePrefix("comic:"))?.takeIf { it.missingSince == null } ?: return@mapNotNull null
        s.copy(work = "comic:${issue.series}:${issue.id}")
    }

    /** Series names for the stats' `comic:<series>` keys; a series no longer on the server is left out. */
    fun seriesTitles(keys: kotlin.collections.Collection<String>): Map<String, Pair<String, String>> =
        keys.filter { it.startsWith("comic:") }.mapNotNull { k -> series(k.removePrefix("comic:"))?.let { k to (it.name to "") } }.toMap()

    private class Row(val issue: String, val device: String, val page: Int, val done: Boolean, val updated: Long, val name: String)
    private fun rows(r: ResultSet) = Row(r.getString("issue"), r.getString("device"), r.getInt("page"), r.getInt("done") != 0, r.getLong("updated"), r.getString("name"))
    private fun place(rows: List<Row>): ComicPlace? {
        val newest = rows.maxByOrNull { it.updated } ?: return null
        return ComicPlace(newest.page, rows.any { it.done }, newest.updated, newest.name)
    }

    /** Every issue the person has a place in. */
    fun places(user: Long): Map<String, ComicPlace> =
        query("SELECT * FROM comic_progress WHERE user = ?", user) { rows(it) }.groupBy { it.issue }.mapValues { place(it.value)!! }

    fun place(user: Long, issue: String): ComicPlace? = place(query("SELECT * FROM comic_progress WHERE user = ? AND issue = ?", user, issue) { rows(it) })

    /** The newest place saved by a device other than this one, as the place it saved (not whether another device finished). */
    fun elsewhere(user: Long, issue: String, device: String): ComicPlace? =
        query("SELECT * FROM comic_progress WHERE user = ? AND issue = ? AND device <> ? ORDER BY updated DESC LIMIT 1", user, issue, device) { rows(it) }.firstOrNull()
            ?.let { ComicPlace(it.page, it.done, it.updated, it.name) }

    /**
     * Saves a device's page. `base` is the server time of the place the client last had: when another device has saved since, nothing is
     * written and that newer place comes back as the conflict. Reaching the last page marks the issue read.
     */
    fun savePlace(user: Long, issue: ComicIssue, device: String, name: String, page: Int, base: Long?, now: Long): Pair<Boolean, ComicPlace> = transaction {
        val newer = base?.let { b -> elsewhere(user, issue.id, device)?.takeIf { it.updated > b } }
        if (newer != null) return@transaction false to newer
        val last = (issue.pages - 1).coerceAtLeast(0)
        val p = page.coerceIn(0, last)
        val prevMax = place(user, issue.id)?.updated ?: 0L
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        val stamp = maxOf(now, nextMin)
        val wasDone = query("SELECT done FROM comic_progress WHERE user = ? AND issue = ? AND device = ?", user, issue.id, device) { it.getInt(1) != 0 }.firstOrNull() == true
        write(user, issue.id, device, name, p, p >= last || wasDone, stamp)
        true to place(user, issue.id)!!
    }

    /** Marks the issue read for this person, from this device. */
    fun markRead(user: Long, issue: ComicIssue, device: String, name: String, now: Long): ComicPlace = transaction {
        val prevMax = place(user, issue.id)?.updated ?: 0L
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        val stamp = maxOf(now, nextMin)
        write(user, issue.id, device, name, (issue.pages - 1).coerceAtLeast(0), true, stamp)
        place(user, issue.id)!!
    }

    /** Unread: the person's place goes back to the first page on every device. */
    fun markUnread(user: Long, issue: ComicIssue, device: String, name: String, now: Long): ComicPlace = transaction {
        val prevMax = place(user, issue.id)?.updated ?: 0L
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        val stamp = maxOf(now, nextMin)
        exec("UPDATE comic_progress SET done = 0 WHERE user = ? AND issue = ?", user, issue.id)
        write(user, issue.id, device, name, 0, false, stamp)
        place(user, issue.id)!!
    }

    private fun write(user: Long, issue: String, device: String, name: String, page: Int, done: Boolean, now: Long) {
        exec(
            "INSERT INTO comic_progress (user, issue, device, page, done, updated, name) VALUES (?,?,?,?,?,?,?) ON CONFLICT(user, issue, device) DO UPDATE SET page = excluded.page, done = excluded.done, updated = excluded.updated, name = excluded.name",
            user, issue, device, page, if (done) 1 else 0, now, name,
        )
    }

    companion object {
        /** The main run first, then each group by name; inside one, numbered issues by number and the unnumbered after them by name. */
        fun readingOrder(issues: List<ComicIssue>): List<ComicIssue> = issues.sortedWith(
            compareBy<ComicIssue> { it.grp != "" }
                .thenComparator { a, b -> Scanner.compareNatural(a.grp, b.grp) }
                .thenBy { it.number == null }
                .thenBy { it.number ?: 0.0 }
                .thenComparator { a, b -> Scanner.compareNatural(File(a.path).name, File(b.path).name) },
        )
    }
}
