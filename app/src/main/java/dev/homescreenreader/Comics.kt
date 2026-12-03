package dev.homescreenreader

import android.content.Context
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * What the phone keeps of the server's comics: whether the server has them, the last answers (so the Comics tab, the series
 * pages and Home draw at once and with no connection), and a local place in each issue that is pushed to the server when it
 * can be reached.
 *
 * Reading contract: a place pushed with `?base=` that the server refuses (another device saved since) moves nothing here.
 * The refusal is remembered as [Place.conflict] and the reader asks which place to keep when that issue is next opened;
 * [flush] never pushes an issue that has a remembered conflict.
 *
 * All personal state (places, answers, the Continue offer) is dropped by [forget], which `ReadingState.forgetPersonalState`
 * calls at sign-in, sign-out and an account switch. Functions marked "blocking" talk to the network or the disk's slow side
 * and belong on a worker thread; the others are quick (preferences and a small file kept in memory).
 */
class Comics private constructor(private val context: Context) {
    companion object {
        @Volatile private var instance: Comics? = null
        fun of(context: Context): Comics = instance ?: synchronized(this) { instance ?: Comics(context.applicationContext).also { instance = it } }
        /** Drops every comic answer and place kept on this phone (the covers, which are not personal, stay). */
        fun forget(context: Context) = of(context).forget()

        /** "#14" for a numbered issue; a label taken from the file name as it is; blank without a label. */
        fun issueNo(i: ServerClient.ComicIssueRow) = ComicShelfRules.issueLabel(i.numberLabel, i.number != null)
        /** "#14 The Innocents": the number and the title; the number alone when there is no title. */
        fun issueText(i: ServerClient.ComicIssueRow): String {
            val no = issueNo(i)
            return listOf(no, i.title.takeIf { it.isNotBlank() && !it.equals(no, true) }.orEmpty()).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Issue" }
        }
    }

    /**
     * This phone's place in one issue. `page` counts from 0. `moved` is when it moved here (this phone's clock; for a place
     * taken from the server, the server's time for it). `base` is the server's `updated` for this issue as last seen: it is
     * what a push sends as `?base=`. `dirty` means a push is owed. `conflict` is the other device's place that a push was
     * refused with, kept until the person chooses (then [adopt] or a forced [push] clears it).
     */
    class Place(val page: Int, val pages: Int, val done: Boolean, val moved: Long, val base: Long, val dirty: Boolean, val conflict: ServerClient.ComicPlace?)

    /** The place of an issue as it should be drawn (a card, a badge): local when newer than the server's row, or owed to it, else the server's. */
    class Shown(val page: Int, val done: Boolean, val updated: Long)

    /** What one [push] came to. */
    sealed class Push {
        /** The server has the place now (its answer). */
        class Saved(val place: ServerClient.ComicPlace) : Push()
        /** Refused: another device saved a newer place. Nothing moved here; the place is remembered as the issue's conflict. */
        class Refused(val newer: ServerClient.ComicPlace) : Push()
        /** The server could not be reached (or answered with an error): the place stays owed. */
        object Unreachable : Push()
        /** There was nothing to push (no local place, or the issue is gone from the server). */
        object Nothing : Push()
    }

    private val prefs = context.getSharedPreferences("comics", Context.MODE_PRIVATE)

    /** When a place was last sent to the server and saved (wall clock ms), 0 if never since sign-in. */
    val lastPushAt: Long get() = prefs.getLong("lastPushAt", 0)
    private val dir = File(context.filesDir, "comics/cache")
    private val lock = Any()
    private val memory = HashMap<String, String?>()

    // ---- Whether the server has comics

    /** True once the server has said it has comics; remembered, so the tab shows with no connection. */
    val enabled: Boolean get() = prefs.getBoolean("enabled", false)

    /** The sub-view the Comics tab was left on: "series", "publishers" or "unread". */
    var view: String
        get() = prefs.getString("view", "series")!!.takeIf { it in setOf("series", "publishers", "unread") } ?: "series"
        set(v) { prefs.edit().putString("view", v).apply() }

    // ---- The answers kept on disk

    private fun read(name: String): String? = synchronized(lock) {
        if (memory.containsKey(name)) memory[name]
        else File(dir, name).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }.also { memory[name] = it }
    }

    /**
     * True when `text` differs from what was kept and is now kept. A write that fails (no space, a locked file) changes nothing:
     * what is read stays what is on disk, so nothing looks saved that a restart would lose, and the next refresh tries again.
     */
    private fun write(name: String, text: String): Boolean = synchronized(lock) {
        if (read(name) == text) return false
        val tmp = File(dir, "$name.part")
        val placed = runCatching {
            dir.mkdirs()
            tmp.writeText(text)
            File(dir, name).let { dest -> tmp.renameTo(dest) || (dest.delete() && tmp.renameTo(dest)) }
        }.onFailure { Log.w("Unison", "Could not keep $name", it) }.getOrDefault(false)
        if (!placed) { runCatching { tmp.delete() }; memory.remove(name); return false }
        memory[name] = text
        true
    }

    private fun seriesFile(id: String) = "series-" + id.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".json"

    /** The last series list the server gave, or null when none has been kept. */
    fun library(): ServerClient.ComicLibrary? = read("list.json")?.let { runCatching { ServerClient.comicLibrary(it) }.getOrNull() }
    /** The last answer for a series, or null when that series has not been opened (or not since sign-in). */
    fun series(id: String): ServerClient.ComicSeriesDetail? = read(seriesFile(id))?.let { runCatching { ServerClient.comicSeriesDetail(it) }.getOrNull() }

    /**
     * The library refresh (blocking): asks whether the server has comics, keeps the series list, pushes the places owed ([flush])
     * and keeps the Continue offer. A server that cannot be reached changes nothing here. Returns true when something a
     * screen draws changed, the Comics tab appearing or going away included.
     */
    fun refresh(client: ServerClient): Boolean {
        var changed = refreshList(client)
        if (!enabled) return changed
        if (flush(client) > 0) changed = true
        runCatching { if (refreshShelf(client)) changed = true }
        // The offer is asked for after the pushes, so it names the place just sent.
        runCatching { client.comicContinueJson() }.getOrNull()?.let { if (write("continue.json", it)) changed = true }
        // Kept issues that have no panels yet (or older ones) ask for them: a few per refresh, one request each.
        runCatching { ComicPanelTopUp.run(client) }
        return changed
    }

    /** Only the series list and the on/off answer (blocking). True when either changed. */
    fun refreshList(client: ServerClient): Boolean {
        val text = client.comicsJson()
        val on = text?.let { runCatching { ServerClient.comicLibrary(it).enabled }.getOrNull() } ?: false
        var changed = on != enabled
        if (changed) prefs.edit().putBoolean("enabled", on).apply()
        if (text != null && on && write("list.json", text)) changed = true
        return changed
    }

    /** Fetches a series and keeps the answer (blocking); true when it differs from what was kept. Throws when the server cannot be reached. */
    fun refreshSeries(client: ServerClient, id: String): Boolean = write(seriesFile(id), client.comicSeriesJson(id))

    /** The Continue offer last kept, with this phone's own newer place laid over it (see [offer]). */
    private fun keptOffer(): ServerClient.ComicContinueItem? = read("continue.json")?.let { runCatching { ServerClient.comicContinue(it) }.getOrNull() }

    /**
     * What Home offers as the comic to continue: the server's offer as last kept, unless this phone holds a newer unfinished
     * place past the first page (an owed one, or a later place in the offered issue itself), which then takes over. Null when
     * there is nothing to offer. Quick; draws from what is kept.
     */
    fun offer(): ServerClient.ComicContinueItem? {
        // A place this phone itself pushed comes back with the server's receive time: the offer keeps the time the page was turned.
        val kept = keptOffer()?.let { k -> place(k.issue)?.takeIf { !it.dirty && it.base == k.updated && it.moved in 1 until k.updated }?.let { k.copy(updated = it.moved) } ?: k }
        val newest = places().filter { (issue, p) -> !p.done && p.page > 0 && (p.dirty || issue == kept?.issue) }.maxByOrNull { it.second.moved } ?: return kept
        val (issue, p) = newest
        if (p.moved <= (kept?.updated ?: 0L)) return kept
        if (kept != null && kept.issue == issue) return kept.copy(page = p.page, pages = p.pages.takeIf { it > 0 } ?: kept.pages, updated = p.moved)
        val (s, i) = findIssue(issue) ?: return kept
        return ServerClient.ComicContinueItem(issue, s.id, s.name, i.numberLabel, i.title, "", p.page, p.pages.takeIf { it > 0 } ?: i.pages, p.moved)
    }

    /** The series row and issue row for an issue id, found in the kept series answers (those of series opened on this phone). Null when unknown. */
    fun findIssue(issue: String): Pair<ServerClient.ComicSeriesRow, ServerClient.ComicIssueRow>? {
        val names = synchronized(lock) { dir.list()?.filter { it.startsWith("series-") && it.endsWith(".json") }.orEmpty() }
        for (n in names) {
            val detail = read(n)?.let { runCatching { ServerClient.comicSeriesDetail(it) }.getOrNull() } ?: continue
            detail.issues.firstOrNull { it.id == issue }?.let { return detail.series to it }
        }
        return null
    }

    /** Where an issue's cover is kept (not personal; fetched once and kept in the cache folder). */
    fun coverFile(issue: String) = File(context.cacheDir, "comic-covers/" + issue.filter { it.isLetterOrDigit() || it == '-' || it == '_' } + ".jpg")

    // ---- The stop last read in an issue (personal: dropped by [forget] with the places)

    /** The panel stop `(page, index)` last read in [issue], or null. */
    fun panelStop(issue: String): Pair<Int, Int>? {
        val parts = prefs.getString("stop.$issue", null)?.split(':') ?: return null
        if (parts.size != 2) return null
        return (parts[0].toIntOrNull() ?: return null) to (parts[1].toIntOrNull() ?: return null)
    }
    fun setPanelStop(issue: String, page: Int, index: Int) { prefs.edit().putString("stop.$issue", "$page:$index").apply() }

    // ---- Places

    private fun key(issue: String) = "p.$issue"

    private fun decode(raw: String?): Place? = raw?.let {
        runCatching {
            val o = JSONObject(it)
            Place(o.getInt("page"), o.optInt("pages"), o.optBoolean("done"), o.optLong("moved"), o.optLong("base"), o.optBoolean("dirty"),
                if (o.has("cUpdated")) ServerClient.ComicPlace(o.optInt("cPage"), o.optBoolean("cDone"), o.getLong("cUpdated"), o.optString("cBy")) else null)
        }.getOrNull()
    }

    private fun save(issue: String, p: Place) {
        val o = JSONObject().put("page", p.page).put("pages", p.pages).put("done", p.done).put("moved", p.moved).put("base", p.base).put("dirty", p.dirty)
        p.conflict?.let { o.put("cPage", it.page).put("cDone", it.done).put("cUpdated", it.updated).put("cBy", it.by) }
        prefs.edit().putString(key(issue), o.toString()).apply()
    }

    /** Every issue with a local place, with it. */
    private fun places(): List<Pair<String, Place>> = prefs.all.mapNotNull { (k, v) -> if (k.startsWith("p.")) decode(v as? String)?.let { k.substring(2) to it } else null }

    /** This phone's place in an issue, or null when it has none. */
    fun place(issue: String): Place? = decode(prefs.getString(key(issue), null))

    /** The other device's place a refused push is waiting on, or null. */
    fun conflict(issue: String): ServerClient.ComicPlace? = place(issue)?.conflict

    /**
     * Sets the place here: `page` (from 0, kept inside `pages`) is the page the person turned to. Marks the place owed to the
     * server and never talks to the network, so it is safe on the main thread. An issue read to its last page is done, and
     * stays done when the person goes back. A remembered conflict stays until the person chooses.
     */
    fun setPlace(issue: String, page: Int, pages: Int, now: Long = System.currentTimeMillis()) = synchronized(lock) {
        val old = place(issue)
        val last = (pages - 1).coerceAtLeast(0)
        val p = page.coerceIn(0, last)
        save(issue, Place(p, pages, old?.done == true || (pages > 0 && p >= last), now, old?.base ?: 0L, true, old?.conflict))
    }

    /**
     * Takes a place from the server as this phone's own: not owed, any remembered conflict forgotten, `base` the server's time
     * for it. `pages` 0 keeps the page count already known. Call after a mark read or unread, and after the person chooses
     * "Go there" on the other device's place.
     */
    fun adopt(issue: String, place: ServerClient.ComicPlace, pages: Int = 0) = synchronized(lock) {
        val old = place(issue)
        val count = pages.takeIf { it > 0 } ?: old?.pages ?: 0
        val p = if (count > 0) place.page.coerceIn(0, count - 1) else place.page.coerceAtLeast(0)
        save(issue, Place(p, count, place.done, place.updated, place.updated, false, null))
    }

    /**
     * Pushes this phone's place in one issue (blocking). Sends `?base=` of the server time last seen, so another device's newer
     * place refuses it ([Push.Refused], remembered as the conflict, nothing moved). With `force` ("Stay here") it is sent
     * without `base` and overrides the other place. A save clears the owed mark unless the page moved again meanwhile.
     */
    fun push(client: ServerClient, issue: String, force: Boolean = false): Push = synchronized(pushing) {
        // One network call at a time for the whole store, and the place is read after the wait: a caller that waited finds what the one before it sent already sent.
        val sent = place(issue) ?: return Push.Nothing
        if (!force && !sent.dirty) return Push.Nothing
        val answer = try { client.putComicPosition(issue, sent.page, if (force) null else sent.base) } catch (e: Exception) {
            // An issue the server no longer has cannot be pushed ever: drop what is owed rather than retry for ever.
            // Only this server's own 404 says so: one from something in front of it (a proxy's page) leaves the place owed.
            if (e is ServerRefusal && e.status == 404 && e.ownJson) { synchronized(lock) { place(issue)?.let { save(issue, Place(it.page, it.pages, it.done, it.moved, it.base, false, null)) } }; return Push.Nothing }
            return Push.Unreachable
        }
        synchronized(lock) {
            val now = place(issue) ?: return Push.Nothing
            if (answer.saved) {
                val same = now.moved == sent.moved && now.page == sent.page
                save(issue, Place(now.page, now.pages, now.done || answer.place.done, now.moved, answer.place.updated, !same, null))
                prefs.edit().putLong("lastPushAt", System.currentTimeMillis()).apply()
                return Push.Saved(answer.place)
            }
            save(issue, Place(now.page, now.pages, now.done, now.moved, now.base, now.dirty, answer.place))
            return Push.Refused(answer.place)
        }
    }

    /**
     * Pushes every owed place that has no remembered conflict (blocking; call when the server is reachable). A refused one moves
     * nothing and is kept for the reader to ask about. Stops at the first place the server cannot be reached for. Returns how
     * many were saved.
     */
    fun flush(client: ServerClient): Int = synchronized(flushing) {
        var saved = 0
        // The place is read again for each push, so a second caller that waited finds what the first sent already sent.
        for ((issue, _) in places()) {
            val p = place(issue) ?: continue
            if (!p.dirty || p.conflict != null) continue
            when (push(client, issue)) {
                is Push.Saved -> saved++
                Push.Unreachable -> return saved
                else -> Unit
            }
        }
        saved
    }

    // ---- My shelf (the comics on it; kept by the server, with what this phone owes it laid over the last answer)

    /** One sender of shelf changes at a time. */
    private val shelfPushing = Any()

    /** What this phone owes the server about the shelf: "kind:id" to the time it was added here, or -1 for taken off. */
    private fun shelfOwed(): Map<String, Long> = runCatching {
        JSONObject(prefs.getString("shelfOwed", "{}")!!).let { o -> o.keys().asSequence().associateWith { o.getLong(it) } }
    }.getOrDefault(emptyMap())

    private fun setShelfOwed(key: String, value: Long?) = synchronized(lock) {
        val now = HashMap(shelfOwed())
        if (value == null) now.remove(key) else now[key] = value
        prefs.edit().putString("shelfOwed", JSONObject(now as Map<*, *>).toString()).apply()
    }

    /** The shelf the server last gave (or an empty one), with owed changes applied, a series' single issues hidden and each entry's state drawn from the places held here, newest added first. */
    fun shelfNow(): List<ServerClient.ComicShelfEntry> {
        val flat = shelfFlat()
        // Read issues of a series are folded apart from the ones not read: at most one folder or issue of a series in each place.
        val folders = flat.filter { it.kind == "issue" }.groupBy { it.series to (it.state == ComicShelfRules.FINISHED) }.filterValues { ComicShelfRules.foldered(it.size) }
        val inFolder = folders.values.flatten().map { it.id }.toSet()
        return (flat.filter { !(it.kind == "issue" && it.id in inFolder) } + folders.map { (key, list) -> folder(key.first, list) }).sortedByDescending { it.added }
    }

    /** Each shelved series and each shelved single issue on its own (a folder of the server's answer taken apart), states drawn here, newest added first. */
    private fun shelfFlat(): List<ServerClient.ComicShelfEntry> {
        val base = read("shelf.json")?.let { runCatching { ServerClient.comicShelf(it) }.getOrNull() }.orEmpty().flatMap { e ->
            if (e.kind != "issues") listOf(e) else e.members.map { m -> ServerClient.ComicShelfEntry("issue", m.id, e.series, e.seriesName, m.issueLabel, m.title, m.cover, m.state, e.added, null, 0, 0, null, 0, m.page, m.pages) }
        }
        val owed = shelfOwed()
        val list = base.filter { (owed["${it.kind}:${it.id}"] ?: 0L) >= 0L }.toMutableList()
        for ((key, at) in owed) {
            if (at < 0 || list.any { "${it.kind}:${it.id}" == key }) continue
            synthesized(key.substringBefore(':'), key.substringAfter(':'), at)?.let { list.add(it) }
        }
        val series = list.filter { it.kind == "series" }.map { it.id }.toSet()
        return list.filter { it.kind == "series" || it.series !in series }.map { live(it) }.sortedByDescending { it.added }
    }

    /** Two or more shelved issues of a series as one folder entry, its members in issue order (the same as the server's, which answers it). */
    private fun folder(seriesId: String, list: List<ServerClient.ComicShelfEntry>): ServerClient.ComicShelfEntry {
        val order = series(seriesId)?.issues?.map { it.id }.orEmpty()
        val sorted = list.sortedBy { order.indexOf(it.id).let { at -> if (at < 0) Int.MAX_VALUE else at } }
        val members = sorted.map { ServerClient.ComicShelfMember(it.id, it.issueLabel, it.title, it.cover, it.state, it.page, it.pages) }
        val states = members.map { it.state }
        val state = ComicShelfRules.folderState(states)
        val at = ComicShelfRules.folderCoverIndex(states)
        val finishedAt = if (state == ComicShelfRules.FINISHED) sorted.maxOf { it.finishedAt ?: it.added } else null
        return ServerClient.ComicShelfEntry("issues", seriesId, seriesId, sorted.first().seriesName, "", "", members[at].cover, state, sorted.maxOf { it.added }, finishedAt,
            members.size, members.count { it.state == ComicShelfRules.FINISHED }, if (state == ComicShelfRules.FINISHED) null else members[at].id, if (state == ComicShelfRules.FINISHED) 0 else at + 1, 0, 0, members)
    }

    fun isShelved(kind: String, id: String): Boolean = shelfFlat().any { it.kind == kind && it.id == id }

    /** The issues of a series shelved on their own that are read (`finished`) or not, in issue order; empty when the series itself is shelved. A folder's members. */
    fun shelvedIssuesOf(seriesId: String, finished: Boolean): List<String> = shelfFlat().filter { it.kind == "issue" && it.series == seriesId && (it.state == ComicShelfRules.FINISHED) == finished }.map { it.id }

    /** Whether the series is on the shelf as the series (its issues are then not offered one by one). */
    fun seriesShelved(id: String): Boolean = isShelved("series", id)

    /** Puts a series or an issue on the shelf, or takes it off, here at once; the server is told by [pushShelf]. Quick. */
    fun setShelved(kind: String, id: String, on: Boolean, now: Long = System.currentTimeMillis()) = setShelfOwed("$kind:$id", if (on) now else -1L)

    /** Sends the changes owed (blocking), keeping the shelf the server answers. True when what was kept changed. */
    fun pushShelf(client: ServerClient): Boolean = synchronized(shelfPushing) {
        var changed = false
        for ((key, at) in shelfOwed()) {
            val kind = key.substringBefore(':'); val id = key.substringAfter(':')
            try {
                if (write("shelf.json", client.setComicShelved(kind, id, at >= 0))) changed = true
            } catch (e: Exception) {
                // A series or issue the server no longer has is dropped quietly; anything else stays owed.
                if (!(at >= 0 && e is ServerRefusal && e.status == 404 && e.ownJson)) return changed
            }
            if (shelfOwed()[key] == at) setShelfOwed(key, null)
        }
        changed
    }

    /** Sends what is owed, then keeps the server's shelf (blocking). True when what was kept changed. */
    fun refreshShelf(client: ServerClient): Boolean {
        val pushed = pushShelf(client)
        val text = client.comicShelfJson() ?: return pushed
        return write("shelf.json", text) || pushed
    }

    /** An entry for something shelved here that the server has not answered for yet, from what is kept; null when it is not known. */
    private fun synthesized(kind: String, id: String, at: Long): ServerClient.ComicShelfEntry? {
        if (kind == "series") {
            val s = library()?.series?.firstOrNull { it.id == id } ?: series(id)?.series ?: return null
            val state = ComicShelfRules.seriesState(s.issues, s.read, s.reading)
            return ServerClient.ComicShelfEntry("series", id, id, s.name, "", "", s.cover, state, at, null, s.issues, s.read, null, if (s.read < s.issues) s.read + 1 else 0, 0, 0)
        }
        val (s, i) = findIssue(id) ?: return null
        return ServerClient.ComicShelfEntry("issue", id, s.id, s.name, issueNo(i), i.title, id.takeIf { i.status == "ready" }, ComicShelfRules.QUEUED, at, null, 0, 0, null, 0, 0, i.pages)
    }

    /** The entry with its state, line and place drawn from the places held here, when this phone has the series' or the issue's rows. */
    private fun live(e: ServerClient.ComicShelfEntry): ServerClient.ComicShelfEntry {
        if (e.kind == "series") {
            val d = series(e.id) ?: return e
            val ready = d.issues.filter { it.status == "ready" }
            val shown = ready.map { shown(it) }
            val read = shown.count { it.done }
            val state = ComicShelfRules.seriesState(ready.size, read, shown.count { !it.done && it.page > 0 })
            val next = ComicShelfRules.nextIndex(shown.map { it.done })
            return e.copy(state = state, issues = ready.size, read = read, next = ready.getOrNull(next - 1)?.id, nextIndex = next, cover = e.cover ?: d.series.cover, finishedAt = if (state == ComicShelfRules.FINISHED) shown.maxOfOrNull { it.updated } else null)
        }
        val (_, i) = findIssue(e.id) ?: return e
        val p = shown(i)
        val state = ComicShelfRules.issueState(p.done, p.page)
        return e.copy(state = state, page = p.page, pages = i.pages, finishedAt = if (state == ComicShelfRules.FINISHED) p.updated else null)
    }

    /** One sender at a time: the library refresh and `Server.settle` both flush, and a place sent twice would be refused against its own save. */
    private val flushing = Any()
    /** Held around one push's network call and its bookkeeping. Lock order: [flushing] (a whole flush) is taken before [pushing], and [pushing] before [lock] (the preferences); [lock] is never held while taking either of the others. */
    private val pushing = Any()

    /**
     * The place to draw for a row the server gave: this phone's when it is owed or newer than the row's, else the row's. A row older
     * than the server time this phone last saw or saved (`base`; an answer kept for offline use goes stale after a push) loses too.
     */
    fun shown(row: ServerClient.ComicIssueRow): Shown {
        val l = place(row.id)
        return if (l != null && (l.dirty || l.moved > row.updated || l.base > row.updated)) Shown(l.page, l.done, l.moved) else Shown(row.page, row.done, row.updated)
    }

    /** Committed, like `ReadingState.forgetPersonalState`: owed places must not survive a kill to be sent as the next account's. */
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun forget() {
        synchronized(lock) {
            prefs.edit().clear().commit()
            memory.clear()
            dir.deleteRecursively()
        }
    }
}
