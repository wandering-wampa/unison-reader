package dev.unison.server

import dev.homescreenreader.ComicShelfRules
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable

/**
 * One comic on a person's My shelf. `kind` is `series` or `issue`; `id` is the series' or the issue's id and `series` the series' id either way.
 * `state` is `queued` (added, not begun), `reading` or `finished`, and `finishedAt` the time the last issue (or the issue) was read.
 * For a series `issues` counts the readable issues, `read` those read, `next` is the first not yet read and `nextIndex` its place from 1 (0 when none).
 * `kind` is `issues` for a folder: two or more shelved issues of one series that are not read (state `queued`, or `reading` once one is begun) or that are all read (`finished`);
 * a series has at most one folder or issue of each. `id` is the series' id, `issues` the count, `next` the begun member, else the lowest not read (none when finished),
 * `added` the newest member's, `finishedAt` the last one read, and `members` the shelved issues in issue order; `cover` is `next`'s (the first when finished). A folder is removed by taking its members off.
 * For an issue `issueLabel` is "#5" (or the file's own label), `title` its title and `page` / `pages` where the person is. `cover` is the issue whose cover to draw.
 */
@Serializable class ComicShelfEntry(
    val kind: String, val id: String, val series: String, val seriesName: String, val issueLabel: String, val title: String, val cover: String?,
    val state: String, val added: Long, val finishedAt: Long?, val issues: Int, val read: Int, val next: String?, val nextIndex: Int, val page: Int, val pages: Int,
    val members: List<ComicShelfMember> = emptyList(),
)

/** One shelved issue inside a folder (`kind` "issues": two or more shelved issues of one series, shown as one tile; `id` is the series' id, `issues` the count shelved). `cover` is the issue's own id when it can be read. */
@Serializable class ComicShelfMember(val id: String, val issueLabel: String, val title: String, val cover: String?, val state: String, val page: Int, val pages: Int)

@Serializable class ComicShelf(val enabled: Boolean, val entries: List<ComicShelfEntry>)

/** The person's shelf entries, newest added first, drawn from what is shelved and where the person is in it. Entries whose series or issue is hidden are left out; gone ones are dropped. */
fun Comics.shelfEntries(user: Long): List<ComicShelfEntry> {
    pruneShelf(user)
    val rows = shelfRows(user)
    if (rows.isEmpty()) return emptyList()
    val places = places(user)
    val bySeries = issuesBySeries()
    // Answered from what is loaded: the visible issues (their page names are empty; nothing here needs them) and the visible series.
    val issuesById = bySeries.values.flatten().associateBy { it.id }
    val seriesById = visibleSeries().associateBy { it.id }
    val seriesShelved = rows.filter { it.kind == "series" }.map { it.ref }.toSet()
    // Shelved single issues, by series (a shelved series shows its issues itself), in reading order, to become an issue or a folder.
    val shelvedIssues = rows.filter { it.kind == "issue" }.associate { it.ref to it.added }
    // Read issues of a series sit apart from the ones still to read (the Finished folder and the shelf's), so a series has at most one folder or issue in each place.
    val groups = shelvedIssues.keys.mapNotNull { issuesById[it]?.takeIf { i -> i.series !in seriesShelved } }
        .groupBy { it.series to (places[it.id]?.done == true) }
        .mapValues { (_, list) -> list.sortedBy { i -> bySeries[i.series].orEmpty().indexOfFirst { it.id == i.id } } }
    val foldered = groups.values.filter { ComicShelfRules.foldered(it.size) }.flatten().map { it.id }.toSet()
    val folders = groups.filterValues { ComicShelfRules.foldered(it.size) }.map { (key, list) ->
        val seriesId = key.first
        val members = list.map { i ->
            val p = places[i.id]
            ComicShelfMember(i.id, ComicShelfRules.issueLabel(i.numberLabel, i.number != null), i.title, i.id.takeIf { i.ready }, ComicShelfRules.issueState(p?.done == true, p?.page ?: 0), p?.page ?: 0, i.pages)
        }
        val states = members.map { it.state }
        val state = ComicShelfRules.folderState(states)
        val at = ComicShelfRules.folderCoverIndex(states)
        val finishedAt = if (state == ComicShelfRules.FINISHED) list.maxOf { places[it.id]?.updated ?: 0L } else null
        // `next` is the begun member, else the lowest not read; in a Finished folder there is none.
        val next = if (state == ComicShelfRules.FINISHED) null else members[at]
        ComicShelfEntry("issues", seriesId, seriesId, seriesById[seriesId]?.name.orEmpty(), "", "", members[at].cover, state, list.maxOf { shelvedIssues[it.id] ?: 0L }, finishedAt, members.size, members.count { it.state == ComicShelfRules.FINISHED }, next?.id, if (next == null) 0 else at + 1, 0, 0, members)
    }
    val others = rows.mapNotNull { r ->
        if (r.kind == "series") {
            val s = seriesById[r.ref] ?: return@mapNotNull null
            val all = bySeries[s.id].orEmpty().ifEmpty { return@mapNotNull null }
            val ready = all.filter { it.ready }
            val read = ready.count { places[it.id]?.done == true }
            val begun = ready.count { places[it.id]?.let { p -> !p.done && p.page > 0 } == true }
            val state = ComicShelfRules.seriesState(ready.size, read, begun)
            val nextAt = ComicShelfRules.nextIndex(ready.map { places[it.id]?.done == true })
            val finishedAt = if (state == ComicShelfRules.FINISHED) ready.maxOf { places[it.id]?.updated ?: 0L } else null
            ComicShelfEntry("series", s.id, s.id, s.name, "", "", (ready.firstOrNull { it.grp == "" } ?: ready.firstOrNull())?.id, state, r.added, finishedAt, ready.size, read, ready.getOrNull(nextAt - 1)?.id, nextAt, 0, 0)
        } else {
            val i = issuesById[r.ref] ?: return@mapNotNull null
            if (i.series in seriesShelved || i.id in foldered) return@mapNotNull null
            val p = places[i.id]
            val state = ComicShelfRules.issueState(p?.done == true, p?.page ?: 0)
            ComicShelfEntry("issue", i.id, i.series, seriesById[i.series]?.name.orEmpty(), ComicShelfRules.issueLabel(i.numberLabel, i.number != null), i.title, i.id.takeIf { i.ready }, state, r.added, if (state == ComicShelfRules.FINISHED) p?.updated else null, 0, 0, null, 0, p?.page ?: 0, i.pages)
        }
    }
    return (others + folders).sortedByDescending { it.added }
}

/** My shelf's comics, under /api/me: the whole answer comes back from each change so a client can replace what it holds. With no comics folder the list says off and the changes answer 404. */
fun Route.comicShelfRoutes(comics: Comics?, clock: () -> Long = System::currentTimeMillis) {
    get("/comics/shelf") { call.respond(if (comics == null) ComicShelf(false, emptyList()) else ComicShelf(true, comics.shelfEntries(call.user.id))) }
    if (comics == null) return

    put("/comics/shelf/series/{id}") {
        val s = call.parameters["id"]?.let { comics.series(it) }?.takeIf { comics.issues(it.id).isNotEmpty() } ?: return@put call.respond(HttpStatusCode.NotFound, Message("Unknown series"))
        comics.shelveSeries(call.user.id, s.id, clock())
        call.respond(ComicShelf(true, comics.shelfEntries(call.user.id)))
    }
    put("/comics/shelf/issues/{id}") {
        val i = call.parameters["id"]?.let { comics.issue(it) }?.takeIf { it.missingSince == null } ?: return@put call.respond(HttpStatusCode.NotFound, Message("Unknown issue"))
        comics.shelveIssue(call.user.id, i, clock())
        call.respond(ComicShelf(true, comics.shelfEntries(call.user.id)))
    }
    // A folder is removed by taking its members off one by one (DELETE .../issues/{id}); this takes off the whole-series entry only.
    delete("/comics/shelf/series/{id}") {
        comics.unshelve(call.user.id, "series", call.parameters["id"] ?: "")
        call.respond(ComicShelf(true, comics.shelfEntries(call.user.id)))
    }
    delete("/comics/shelf/issues/{id}") {
        comics.unshelve(call.user.id, "issue", call.parameters["id"] ?: "")
        call.respond(ComicShelf(true, comics.shelfEntries(call.user.id)))
    }
}
