package dev.homescreenreader

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton

/**
 * The phone's comics screens: the Comics tab (route `comics`), a series (`comicSeries:<id>`), the door to the reader
 * (`comic:<issue>` with an optional `|<page>`, a page counted from 0 as the server counts it) and Home's comic hero. The data
 * layer is [Comics]; this class only draws, from what is kept first and from the server's answer when it arrives.
 */
class ComicScreens(private val a: MainActivity) {
    val store = Comics.of(a).also { ComicKeep.start(a) }
    /** Whether the server has comics: the Comics tab shows only then. */
    val enabled: Boolean get() = store.enabled

    private val ui get() = a.ui
    private fun dp(n: Int) = a.dp(n)
    /** Bumped by each comics screen as it is drawn; work started by an earlier screen sees the change and stops. */
    private var generation = 0
    /** What the series page on show does when something kept or being kept changes (null on other screens); held weakly by [ComicKeep], so this screen is not kept alive by it. */
    private var onKeep: (() -> Unit)? = null
    private val keepListener = ComicKeep.listen(ComicKeep.Listener { if (!a.gone()) onKeep?.invoke() })
    /** The small lines of the series page's issue cards, each redrawn alone as keeping progresses. */
    private val cardRefresh = HashMap<String, () -> Unit>()
    private companion object {
        /** One pool for the whole process: the activity is recreated on rotation and theme changes, and must not leave threads behind. */
        val pool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newFixedThreadPool(3) { r -> Thread(r, "comic-covers").apply { isDaemon = true } }
    }

    // ---- Shared pieces

    /** Dp across the screen's content: the width less 24 dp of margin each side and the side insets (a cutout, a navigation bar in landscape). */
    private fun contentDp(): Float {
        val m = a.resources.displayMetrics
        val side = androidx.core.view.ViewCompat.getRootWindowInsets(a.window.decorView)?.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())?.let { it.left + it.right } ?: 0
        return (m.widthPixels - side) / m.density - (if (a.isTvUiMode) TvStyle.inset * 2 else 48)
    }

    /** How many cells a grid has across: three on a phone in portrait, more as the screen gets wider, so a cell stays about 105 to 140 dp. The one place that decides it. */
    private fun columns(): Int = maxOf(3, ((contentDp() + 12) / (125 + 12)).toInt())

    /** Width in dp of one cell of the grid (12 dp between cells); the cover's decode width follows it. */
    private fun cellDp(): Int = ((contentDp() - 12 * (columns() - 1)) / columns()).toInt().coerceAtLeast(80)

    private fun muted(text: String, size: Float = 13f) = ui.text(text, size).apply { setTextColor(ui.muted) }

    /**
     * A cover in a slot of the given size. The placeholder shows the name at once; the cover is fetched to the cache folder and
     * decoded at the width shown, both on a worker thread (a cover can be a whole page of the original, so it is never decoded
     * at full size). A server that cannot be reached leaves the placeholder.
     */
    private fun cover(issue: String?, name: String, wDp: Int, hDp: Int, fitHeight: Boolean = false, lazy: Boolean = false): CoverSlot {
        val slot = CoverSlot(ui, wDp, hDp, Gravity.TOP, fitHeight).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        val c = Cover(slot, issue, name, wDp)
        slot.showPlaceholder(placeholder(c))
        if (issue == null) return slot
        if (lazy) { lazies.add(c); watchScroll() } else request(c)
        return slot
    }

    /** A cover's state for lazy loading: 0 placeholder, 1 asked for, 2 shown. `ticket` changes whenever it is asked for or let go, so an older queued load drops itself. */
    private class Cover(val slot: CoverSlot, val issue: String?, val name: String, val wDp: Int) {
        @Volatile var ticket = 0
        var state = 0
        var distance = 0
    }

    private fun placeholder(c: Cover) = ui.coverTitle(c.name, if (c.wDp > 80) 14f else 12f, 8, 10, 5)

    /** Queues the load of a cover: fetch when missing (a failed or empty file is deleted so the next visit tries again), decode at the width shown, show. */
    private fun request(c: Cover) {
        val issue = c.issue ?: return
        val t = ++c.ticket; c.state = 1
        val file = store.coverFile(issue)
        val client = Server.client(a.state)
        val g = generation
        val px = ui.dp(c.wDp)
        pool.execute {
            if (c.ticket != t || g != generation) return@execute
            if (file.isFile && file.length() == 0L) file.delete()
            if (!file.isFile) {
                // The client writes a .part file beside the cover and renames it when the whole body arrived.
                if (client != null) {
                    file.parentFile?.mkdirs()
                    runCatching { client.downloadComicCover(issue, file) }
                    java.io.File(file.path + ".part").takeIf { !file.isFile }?.delete()
                }
            }
            if (c.ticket != t) return@execute
            // Not in the cache and not fetched: the cover kept with a kept issue, if there is one.
            val from = if (file.isFile) file else ComicKeep.coverFile(issue)?.takeIf { it.isFile && it.length() > 0 } ?: return@execute
            val bitmap = runCatching { coverBitmap(from.path, px) }.getOrNull()
            if (bitmap == null) { if (from === file) file.delete(); return@execute }
            a.runOnUiThread { if (c.ticket == t && !a.gone()) { c.slot.showBitmap(bitmap); c.state = 2 } }
        }
    }

    /** Puts a card back to its placeholder (freeing its bitmap) and cancels a load still queued. */
    private fun release(c: Cover) { c.ticket++; c.state = 0; c.slot.showPlaceholder(placeholder(c)) }

    // Lazy covers of the screen being shown: only cards within a screen height of the visible part load; cards over three screen heights away are let go.
    private val lazies = ArrayList<Cover>()
    private var watching: android.widget.ScrollView? = null
    private var scrollPending = false
    private var layoutQueued = false
    private val here = IntArray(2); private val there = IntArray(2)

    /** Forgets the lazy covers of the content about to be redrawn (their queued loads are cancelled). */
    private fun lazyReset() { for (c in lazies) c.ticket++; lazies.clear() }

    /** After the content is laid out, loads what is near; one scroll listener per screen keeps it so, at most once a frame. */
    private fun watchScroll() {
        val sv = a.screenScroll ?: return
        if (layoutQueued) return
        layoutQueued = true
        val observer = sv.viewTreeObserver
        observer.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val o = sv.viewTreeObserver
                if (o.isAlive) o.removeOnGlobalLayoutListener(this)
                layoutQueued = false
                if (watching !== sv) {
                    watching = sv
                    sv.setOnScrollChangeListener { _, _, _, _, _ -> if (!scrollPending) { scrollPending = true; sv.postOnAnimation { scrollPending = false; nearby(sv) } } }
                }
                nearby(sv)
            }
        })
    }

    private fun nearby(sv: android.widget.ScrollView) {
        if (!sv.isAttachedToWindow || a.screenScroll !== sv || sv.height <= 0) return
        val h = sv.height
        sv.getLocationInWindow(there)
        var want: ArrayList<Cover>? = null
        for (c in lazies) {
            if (!c.slot.isAttachedToWindow) continue
            c.slot.getLocationInWindow(here)
            val top = here[1] - there[1]; val bottom = top + c.slot.height
            val d = if (bottom < 0) -bottom else if (top > h) top - h else 0
            c.distance = d
            if (d <= h) { if (c.state == 0) (want ?: ArrayList<Cover>().also { want = it }).add(c) }
            else if (d > 2 * h && c.state != 0) release(c)
        }
        want?.sortedBy { it.distance }?.forEach { request(it) }
    }

    private fun badge(text: String, filled: Boolean) = ui.text(text, 10f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(if (filled) ui.onAccent else ui.liveText)
        background = GradientDrawable().apply { setColor(if (filled) ui.accent else ui.paper); cornerRadius = dp(99).toFloat(); if (!filled) setStroke(dp(1), ui.line) }
        setPadding(dp(7), dp(2), dp(7), dp(2))
    }

    /** A cover with an optional badge in its top right corner. */
    private fun covered(slot: View, badge: View?): FrameLayout = FrameLayout(a).apply {
        addView(slot, FrameLayout.LayoutParams(slot.layoutParams.width, slot.layoutParams.height))
        if (badge != null) addView(badge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(6), dp(6), 0) })
    }

    /** Cards [columns] to a row, 12 dp apart. */
    private fun grid(parent: LinearLayout, cards: List<View>) {
        val n = columns()
        for (chunk in cards.chunked(n)) {
            val row = WideRow(a).apply { gravity = Gravity.TOP }
            for (i in 0 until n) row.addView(chunk.getOrNull(i) ?: View(a), LinearLayout.LayoutParams(0, if (i < chunk.size) -2 else 1, 1f).apply { if (i < n - 1) marginEnd = dp(12) })
            parent.addView(row); ui.space(parent, 16)
        }
    }

    private fun heading(parent: LinearLayout, title: String, right: String) {
        ui.space(parent, 22)
        val row = ui.topRow()
        row.addView(ui.text(title, 18f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(muted(right, 12f))
        parent.addView(row); ui.space(parent, 12)
    }

    private fun plural(n: Int, one: String, many: String = one + "s") = if (n == 1) "1 $one" else "$n $many"

    private fun bar(percent: Int) = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100; progress = percent.coerceIn(0, 100); progressTintList = ColorStateList.valueOf(ui.accent); progressBackgroundTintList = ColorStateList.valueOf(ui.line)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** `2006-2012` as "2006 to 2012"; a single year or anything else as it is. */
    private fun years(s: String) = Regex("^(\\d{4})\\D+(\\d{4})$").matchEntire(s.trim())?.let { "${it.groupValues[1]} to ${it.groupValues[2]}" } ?: s.trim()

    // ---- The Comics tab

    fun comicsScreen() {
        a.arrive("comics"); a.leaveBook()
        val g = ++generation
        // Places owed from an earlier visit go up as soon as the tab opens (the refresh below flushes them).
        val body = a.screen("")
        if (!BuildConfig.TV_BUILD) {
            body.addView(a.masthead()); ui.space(body, 12)
        } else ui.space(body, 6)
        body.addView(ui.text("Comics", if (BuildConfig.TV_BUILD) 26f else 34f, true))
        val count = ui.dotted("", 13f).apply { setTextColor(ui.muted); maxLines = 3; setPadding(0, dp(6), 0, 0) }
        body.addView(count); ui.space(body, 14)
        val tabs = HashMap<String, MaterialButton>()
        val tabScroll = HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false }
        val tabRow = ui.row()
        val content = ui.column()
        var failed = false
        fun render() {
            val view = store.view
            for ((key, b) in tabs) { b.isSelected = view == key; ui.edge(b, if (view == key) ui.selected else ui.surface); b.setTextColor(if (view == key) ui.onSelected else ui.ink) }
            content.removeAllViews(); lazyReset()
            // The gap the eBooks and Audiobooks pages leave under their tab and chip rows (a section head's 22 dp); Publishers starts with its own heading.
            if (store.view != "publishers") ui.space(content, 22)
            val lib = store.library()
            if (!store.enabled && lib != null) { count.text = ""; content.addView(muted("Your server has no comics.", 14f)); return }
            if (lib == null) {
                count.text = ""
                content.addView(muted(if (failed) "Comics could not be loaded. Check the connection to your server." else "Loading…", 14f))
                val kept = ComicKeep.kept().size
                if (failed && kept > 0) {
                    // Nothing to list and no server: the kept issues are still a way in.
                    ui.space(content, 10)
                    val deviceWord = if (BuildConfig.TV_BUILD) "this TV" else "this phone"
                    content.addView(ui.text(plural(kept, "issue") + (if (kept == 1) " is" else " are") + " on $deviceWord", 15f).apply {
                        setTextColor(ui.liveText); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; isFocusable = true; ui.remoteFocus(this)
                        setOnClickListener { a.open("comicKept") }
                    })
                }
                return
            }
            count.text = "${lib.series.size} series · ${plural(lib.series.sumOf { it.issues }, "issue")}"
            if (lib.series.isEmpty()) { content.addView(muted("No comics yet.", 14f)); return }
            val byName = compareBy<ServerClient.ComicSeriesRow, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
            val all = lib.series.sortedWith(byName)
            when (view) {
                "publishers" -> {
                    val groups = all.groupBy { it.publisher.trim() }
                    for (k in groups.keys.sortedWith(compareBy<String> { it.isEmpty() }.thenBy(String.CASE_INSENSITIVE_ORDER) { it })) {
                        val list = groups.getValue(k)
                        heading(content, k.ifEmpty { "Other" }, "${list.size} series")
                        grid(content, list.map { seriesCard(it) })
                    }
                }
                "unread" -> {
                    // Series with something left to read, those already begun first.
                    val list = all.filter { it.issues > it.read }.sortedWith(compareByDescending<ServerClient.ComicSeriesRow> { it.read > 0 || it.reading > 0 }.then(byName))
                    if (list.isEmpty()) content.addView(muted("Nothing unread.", 14f)) else grid(content, list.map { seriesCard(it) })
                }
                else -> grid(content, all.map { seriesCard(it) })
            }
        }
        for ((key, label) in listOf("series" to "Series", "publishers" to "Publishers", "unread" to "Unread")) {
            val b = ui.button(label, false) { store.view = key; render() }.apply { textSize = 13f; minimumWidth = dp(48); minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); setSingleLine(true); contentDescription = "$label tab" }
            tabs[key] = b
            tabRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        }
        tabScroll.addView(tabRow); body.addView(tabScroll)
        body.addView(content)
        render()
        // The kept answer is on the screen; the server's replaces it, and the screen is drawn again only if something changed.
        val client = Server.client(a.state) ?: return
        kotlin.concurrent.thread {
            val result = runCatching { store.refresh(client) }
            a.runOnUiThread {
                if (g != generation || a.gone() || !body.isAttachedToWindow) return@runOnUiThread
                if (result.isFailure) { if (store.library() == null) { failed = true; render() } }
                else if (result.getOrDefault(false)) render()
            }
        }
    }

    // ---- My shelf

    /** Puts a series or an issue on My shelf, or takes it off: kept here at once, sent to the server when it can be reached (see [Comics.setShelved]). */
    private fun toggleShelf(kind: String, id: String, name: String) {
        val on = !store.isShelved(kind, id)
        store.setShelved(kind, id, on)
        a.note(if (on) "$name is on your shelf" else "$name is off your shelf")
        Server.client(a.state)?.let { client -> kotlin.concurrent.thread { runCatching { store.pushShelf(client) } } }
    }

    /** Takes every shelved issue of a folder off the shelf at once. */
    private fun removeFolder(e: ServerClient.ComicShelfEntry, name: String) {
        for (m in e.members) store.setShelved("issue", m.id, false)
        a.note("$name is off your shelf")
        Server.client(a.state)?.let { client -> kotlin.concurrent.thread { runCatching { store.pushShelf(client) } } }
    }

    /** The shelf entry's name: the series, or "Series #5" for a single issue. */
    private fun shelfTitle(e: ServerClient.ComicShelfEntry): String =
        if (e.kind == "series" || e.kind == "issues") e.seriesName else listOf(e.seriesName, e.issueLabel).filter { it.isNotBlank() }.joinToString(" ").ifBlank { e.title.ifBlank { "Issue" } }

    /** The one line under a shelved comic's cover. */
    private fun shelfLine(e: ServerClient.ComicShelfEntry): String {
        val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(java.util.Date(e.finishedAt ?: e.added))
        if (e.kind == "issues") return ComicShelfRules.folderLine(e.state, e.members.firstOrNull { it.id == e.next }?.issueLabel.orEmpty(), e.issues, date)
        return if (e.kind == "series") ComicShelfRules.seriesLine(e.state, e.nextIndex, e.issues, date) else when (e.state) {
            ComicShelfRules.FINISHED -> "Finished $date"
            ComicShelfRules.READING -> "Page ${e.page + 1} of ${e.pages}"
            else -> "Not started"
        }
    }

    /**
     * A cell of My shelf for a shelved comic, built as a book's is (a 100 x 150 dp box for the cover, the name, a line of state). A tap opens the
     * series page, or the reader for a single issue; a long-press offers Remove from my shelf, after which [changed] is called.
     */
    fun shelfCell(e: ServerClient.ComicShelfEntry, widthDp: Int = 100, rail: Boolean = false, changed: () -> Unit): View {
        val title = shelfTitle(e)
        val line = shelfLine(e)
        val cell = ui.column().apply {
            if (!rail) setPadding(0, dp(6), dp(12), dp(14))
            isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Open $title, $line"
        }
        cell.addView(cover(e.cover, title, widthDp, widthDp * 3 / 2).apply { elevation = dp(2).toFloat() })
        ui.space(cell, 8)
        if (rail) {
            cell.addView(ui.text(title, 14f).apply { typeface = ui.sansMedium; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(cell, 4)
            cell.addView(ui.dotted(line, 12f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        } else {
            cell.addView(ui.coverCaption(title))
            cell.addView(ui.dotted(line, 11f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        }
        cell.setOnClickListener { a.open(when (e.kind) { "series" -> "comicSeries:${e.id}"; "issues" -> "comicSeries:${e.id}|" + if (e.state == ComicShelfRules.FINISHED) "finished" else "shelf"; else -> "comic:${e.id}" }) }
        val menu = {
            a.sheet(title) { body, dialog ->
                body.addView(ui.button("Remove from my shelf", false) { dialog.dismiss(); if (e.kind == "issues") removeFolder(e, title) else toggleShelf(e.kind, e.id, title); changed() }.apply { contentDescription = "Remove $title from my shelf" }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        cell.setOnLongClickListener { menu(); true }
        ViewCompat.addAccessibilityAction(cell, "Options for $title") { _, _ -> menu(); true }
        return cell
    }

    /** The long-press sheet of a series in the Comics tab. */
    private fun seriesMenu(s: ServerClient.ComicSeriesRow) {
        a.sheet(s.name) { body, dialog ->
            val on = store.seriesShelved(s.id)
            val label = if (on) "Remove from my shelf" else "Add to my shelf"
            body.addView(ui.button(label, false) { dialog.dismiss(); toggleShelf("series", s.id, s.name) }.apply { contentDescription = "$label, ${s.name}" }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun seriesCard(s: ServerClient.ComicSeriesRow): View {
        val w = cellDp(); val h = w * 3 / 2
        val unread = s.issues - s.read
        val partly = (s.read > 0 || s.reading > 0) && s.issues > s.read
        val cell = ui.column()
        cell.addView(covered(cover(s.cover, s.name, w, h, lazy = true).apply { elevation = dp(2).toFloat() }, if (partly) badge("$unread unread", true) else null))
        ui.space(cell, 8)
        cell.addView(ui.coverCaption(s.name))
        cell.addView(muted(plural(s.issues, "issue"), 11f).apply { maxLines = 1 })
        cell.isClickable = true
        cell.isFocusable = true
        ui.remoteFocus(cell)
        cell.contentDescription = "Open ${s.name}" + if (partly) ", $unread unread" else ""
        cell.setOnClickListener { a.open("comicSeries:${s.id}") }
        cell.setOnLongClickListener { seriesMenu(s); true }
        // The same options for TalkBack, which can list this as an action of the card.
        ViewCompat.addAccessibilityAction(cell, "Options for ${s.name}") { _, _ -> seriesMenu(s); true }
        return cell
    }

    // ---- A series

    /**
     * [folder] is "shelf" or "finished" for the page of a folder on My shelf, listing just that folder's issues (the ones shelved on their own that are not read, or
     * that are read; the whole page again once none is), and "" for the whole series.
     */
    fun seriesScreen(id: String, folder: String = "") {
        a.arrive(if (folder.isEmpty()) "comicSeries:$id" else "comicSeries:$id|$folder"); a.leaveBook()
        val onlyShelved = folder.isNotEmpty()
        val g = ++generation
        val body = a.screen("")
        a.pageHeader(body, "COMICS") { comicsScreen() }
        val content = ui.column(); body.addView(content)
        var failure: String? = null
        var drawnKept = 0 to 0L
        fun keptHere() = ComicKeep.kept().filter { it.series == id }.let { it.size to it.sumOf { m -> m.bytes } }
        fun render() {
            content.removeAllViews(); lazyReset(); cardRefresh.clear()
            drawnKept = keptHere()
            val d = store.series(id)
            if (d == null) { content.addView(muted(failure?.let { "This series could not be loaded: $it" } ?: "Loading…", 14f)); return }
            val s = d.series
            val onShelf = if (onlyShelved) store.shelvedIssuesOf(id, folder == "finished").toSet() else emptySet()
            val filtered = onlyShelved && onShelf.isNotEmpty()
            val list = if (filtered) d.issues.filter { it.id in onShelf } else d.issues
            val shown = list.associate { it.id to store.shown(it) }
            val ready = list.filter { it.status == "ready" }
            fun doneOf(i: ServerClient.ComicIssueRow) = shown.getValue(i.id).done
            val unread = ready.count { !doneOf(it) }
            val first = ready.firstOrNull()
            val spread = list.map { it.year }.filter { it > 0 }
            val when_ = years(s.year).ifBlank { spread.minOrNull()?.let { lo -> val hi = spread.maxOrNull()!!; if (lo == hi) lo.toString() else "$lo to $hi" }.orEmpty() }
            val head = ui.row().apply { gravity = Gravity.TOP }
            head.addView(cover(s.cover ?: first?.id, s.name, 116, 174, fitHeight = true).apply { elevation = dp(3).toFloat() })
            val info = ui.column().apply { setPadding(dp(16), dp(3), 0, 0) }
            info.addView(ui.caption("SERIES")); ui.space(info, 6)
            info.addView(ui.text(s.name, 28f, true).apply { maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END }); ui.space(info, 8)
            // The two lines of counts break only between their parts; the publisher and the years are library text.
            val counts = (if (filtered) "On my shelf: ${plural(list.size, "issue")}" else plural(list.size, "issue")) + if (unread > 0) " · $unread unread" else ""
            val onPhone = drawnKept.takeIf { it.first > 0 }?.let { "${plural(it.first, "issue")} on this phone · ${ComicKeep.mb(it.second)}" }.orEmpty()
            val lines = listOf(s.publisher.trim() to false, when_ to false, counts to true, onPhone to true).filter { it.first.isNotBlank() }
            for ((n, line) in lines.withIndex()) info.addView(if (line.second) ui.dotted(line.first, 13f).apply { setTextColor(ui.muted); maxLines = 3 } else muted(line.first), LinearLayout.LayoutParams(-2, -2).apply { if (n > 0) topMargin = dp(3) })
            head.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            // The one button: carry on where the newest unfinished place is, else begin at the first unread issue, else begin again.
            fun nameOf(i: ServerClient.ComicIssueRow) = Comics.issueNo(i).ifBlank { Comics.issueText(i) }
            val begun = ready.filter { shown.getValue(it.id).let { p -> !p.done && p.page > 0 } }.maxByOrNull { shown.getValue(it.id).updated }
            val primary: Pair<String, String>? = when {
                begun != null -> shown.getValue(begun.id).let { p -> "Continue ${nameOf(begun)}, page ${p.page + 1} of ${begun.pages}" to "comic:${begun.id}|${p.page}" }
                else -> ready.firstOrNull { !doneOf(it) }?.let { "Start ${nameOf(it)}" to "comic:${it.id}" } ?: first?.let { "Read again from ${nameOf(it)}" to "comic:${it.id}" }
            }
            // The details and the buttons are one block with the grid's edges (see HeadAndActions); the buttons are a column of their own.
            val actions = ui.column()
            if (primary != null) { actions.addView(ui.button(primary.first, true) { a.open(primary.second) }.apply { contentDescription = primary.first }, LinearLayout.LayoutParams(-1, dp(54))); ui.space(actions, 10) }
            // The series is the thing that goes on My shelf; its issues are then not listed there one by one.
            if (filtered) {
                // The folder's page: the whole series is one tap away, and shelving it takes these issues in.
                actions.addView(ui.button("All issues", false) { a.open("comicSeries:$id") }.apply { contentDescription = "All issues of ${s.name}" }, LinearLayout.LayoutParams(-1, dp(54)))
                ui.space(actions, 10)
                actions.addView(ui.button("Add whole series", false) { toggleShelf("series", id, s.name); render() }.apply { contentDescription = "Add whole series, ${s.name}" }, LinearLayout.LayoutParams(-1, dp(54)))
            } else {
                val shelved = store.seriesShelved(id)
                val shelfLabel = if (shelved) "Remove from my shelf" else "Add to my shelf"
                actions.addView(ui.button(shelfLabel, false) { toggleShelf("series", id, s.name); render() }.apply { contentDescription = "$shelfLabel, ${s.name}" }, LinearLayout.LayoutParams(-1, dp(54)))
            }
            content.addView(HeadAndActions(a, dp(640), dp(24), dp(18)).apply { addView(head); addView(actions) }, LinearLayout.LayoutParams(-1, -2))
            // The issues in the server's order: the main run first, then each group (Extras, Collected Editions ...).
            for ((grp, items) in list.groupBy { it.grp }) {
                heading(content, if (grp.isBlank()) "Issues" else grp.split('/').joinToString(" / "), "${items.count { doneOf(it) }} of ${items.size} read")
                grid(content, items.map { issueCard(id, it, shown.getValue(it.id), ::render) })
            }
        }
        render()
        // Progress moves the cards' small lines alone; the page is drawn again only when what is kept here changes.
        onKeep = {
            if (g == generation && body.isAttachedToWindow) { if (keptHere() != drawnKept) render() else cardRefresh.values.toList().forEach { it() } }
        }
        val client = Server.client(a.state) ?: run { if (store.series(id) == null) { failure = "no connection to your server"; render() }; return }
        kotlin.concurrent.thread {
            val result = runCatching { store.flush(client); store.refreshSeries(client, id) }
            a.runOnUiThread {
                if (g != generation || a.gone() || !body.isAttachedToWindow) return@runOnUiThread
                if (result.isFailure) { if (store.series(id) == null) { failure = result.exceptionOrNull()?.message?.substringAfter(": ", "the server did not answer"); render() } }
                else if (result.getOrDefault(false)) render()
            }
        }
    }

    private fun issueCard(series: String, i: ServerClient.ComicIssueRow, p: Comics.Shown, redraw: () -> Unit): View {
        val ok = i.status == "ready"
        val name = Comics.issueText(i)
        val w = cellDp(); val h = w * 3 / 2
        val reading = !p.done && p.page > 0
        fun lineNow(): String {
            val base = when { !ok -> "Cannot be read"; p.done -> "Read"; reading -> "Page ${p.page + 1} of ${i.pages}"; else -> "Unread" }
            if (!ok) return base
            return when (val k = ComicKeep.state(i.id)) {
                is ComicKeep.State.Running -> "Keeping… ${k.percent}%"
                ComicKeep.State.Waiting -> "Waiting to keep…"
                is ComicKeep.State.Failed -> "Not kept: ${k.reason}"
                null -> if (ComicKeep.isKept(i.id)) "$base · On this phone" else base
            }
        }
        val line = lineNow()
        val cell = ui.column().apply { if (!ok) alpha = .45f }
        val tag = when { !ok -> null; p.done -> badge("Read", false); reading -> badge("In progress", true); else -> null }
        cell.addView(covered(cover(if (ok) i.id else null, name, w, h, lazy = true).apply { elevation = dp(2).toFloat() }, tag))
        ui.space(cell, 8)
        cell.addView(ui.coverCaption(name))
        val lineView = ui.text(line, 11f).apply { setTextColor(if (reading) ui.liveText else ui.muted); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        cell.addView(lineView)
        if (ok && reading && i.pages > 0) { ui.space(cell, 6); cell.addView(bar(Figures.percent(p.page + 1, i.pages)), LinearLayout.LayoutParams(-1, dp(3))) }
        fun describe(text: String) = if (!ok) "$name, cannot be read" else "Open $name, " + text.replaceFirstChar { it.lowercase() }
        cell.contentDescription = describe(line)
        if (ok) {
            cardRefresh[i.id] = { val now = lineNow(); lineView.text = now; cell.contentDescription = describe(now) }
            cell.isClickable = true
            cell.isFocusable = true
            ui.remoteFocus(cell)
            cell.setOnClickListener { a.open("comic:${i.id}") }
            val menu = { options(series, i, p.done, redraw) }
            cell.setOnLongClickListener { menu(); true }
            // The same options for TalkBack, which can list this as an action of the card.
            ViewCompat.addAccessibilityAction(cell, "Options for $name") { _, _ -> menu(); true }
        }
        return cell
    }

    /**
     * The long-press sheet of an issue: mark it read or unread, on the server (nothing changes with no connection), and keep it on
     * this phone, cancel that or remove it.
     */
    private fun options(series: String, i: ServerClient.ComicIssueRow, done: Boolean, redraw: () -> Unit) {
        val g = generation
        val what = Comics.issueNo(i).ifBlank { Comics.issueText(i) }
        a.sheet(Comics.issueText(i)) { body, dialog ->
            val label = if (done) "Mark as unread" else "Mark as read"
            body.addView(ui.button(label, false) {
                dialog.dismiss()
                a.onServer({ client ->
                    val place = client.setComicRead(i.id, !done)
                    store.adopt(i.id, place, i.pages)
                    // The series page and the Comics grid take their counts from the server's answers.
                    runCatching { store.refreshSeries(client, series) }
                    runCatching { store.refreshList(client) }
                }) { if (g == generation && !a.gone()) redraw() }
            }.apply { contentDescription = "Mark $what as ${if (done) "unread" else "read"}" }, LinearLayout.LayoutParams(-1, -2))
            if (i.status != "ready") return@sheet
            // An issue is shelved on its own only when its series is not on the shelf (it shows there) and has more than one issue (a one-shot is offered as the series).
            if (!store.seriesShelved(series) && (store.series(series)?.issues?.count { it.status == "ready" } ?: 0) > 1) {
                ui.space(body, 10)
                val label = if (store.isShelved("issue", i.id)) "Remove from my shelf" else "Add to my shelf"
                body.addView(ui.button(label, false) { dialog.dismiss(); toggleShelf("issue", i.id, "${store.series(series)?.series?.name.orEmpty()} $what".trim()); redraw() }.apply { contentDescription = "$label, $what" }, LinearLayout.LayoutParams(-1, -2))
            }
            ui.space(body, 10)
            val kept = ComicKeep.isKept(i.id)
            val state = ComicKeep.state(i.id)
            val size = if (kept) ComicKeep.keptBytes(i.id) else i.size
            val sizeText = if (size > 0) " (${ComicKeep.mb(size)})" else ""
            if (state is ComicKeep.State.Failed) { body.addView(muted("Could not keep it: ${state.reason}", 13f)); ui.space(body, 8) }
            val keep: Pair<String, () -> Unit> = when {
                kept -> "Remove from this phone$sizeText" to { ComicKeep.remove(i.id); a.note("$what is off this phone") }
                state is ComicKeep.State.Running || state is ComicKeep.State.Waiting -> "Cancel download" to { ComicKeep.cancel(i.id) }
                else -> "Keep on this phone$sizeText" to {
                    val s = store.series(series)?.series
                    if (s != null && ComicKeep.keep(a, i, s)) a.note("Keeping $what on this phone")
                }
            }
            body.addView(ui.button(keep.first, false) { dialog.dismiss(); keep.second() }.apply { contentDescription = keep.first }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** Settings' "Comics on this phone": the kept issues by series, each with its size and a way to remove it. */
    fun keptScreen() = keptList.show()
    /** One instance for the activity: it holds the listener that [ComicKeep] only holds weakly. */
    private val keptList = ComicKeepScreen(a)

    // ---- The reader's door

    /** The reader that is open (its screen is the one showing), or null. The activity's events reach it through the functions below. */
    internal var reader: ComicReaderScreen? = null
    /** The page view of the open reader, for the instrumented checks. */
    internal val readerView: ComicReaderView? get() = reader?.takeIf { !it.closed }?.view

    /**
     * The reader for one issue; `page` (from 0) is where to open it when nothing better is known (see [ComicReaderScreen]). The
     * series page is behind it on the trail, and another issue opened from it replaces its route.
     */
    fun comicReader(issueId: String, page: Int?) {
        val route = "comic:$issueId" + (page?.let { "|$it" } ?: "")
        a.arrive(route); a.leaveBook()
        ++generation
        // Drawing the screen ends the reader that was open (screen() calls leaveReader), so the new one is held after.
        val r = ComicReaderScreen(a, store, issueId, page, route)
        r.show()
        reader = r
    }

    /** The series an issue belongs to, as far as the kept answers say; null when unknown. */
    fun seriesOf(issue: String): String? = store.findIssue(issue)?.first?.id

    /** Another screen is being drawn: the open reader is left (what it owes is pushed, its session ends, the system bars come back). */
    fun leaveReader() { reader?.let { reader = null; it.leave() } }
    /** Back: closes the reader's end panel or controls when either shows. */
    fun backPressed(): Boolean = reader?.back() == true
    fun resumed() { reader?.resumed() }
    fun stopped() { reader?.stopped() }
    fun destroyed() { reader?.let { reader = null; it.destroyed() } }

    // ---- Home

    /** The comic Home's Comics card offers, or null: the kept offer (with this phone's own newer place over it) when the server has comics. */
    fun continueOffer(): ServerClient.ComicContinueItem? = if (store.enabled) store.offer() else null

    /** The Comics card of Home's continue stack, drawn from what is kept: cover, title, the series and its writers, the page, the bar and the button. */
    fun card(content: LinearLayout, item: ServerClient.ComicContinueItem) {
        val no = ComicShelfRules.issueLabel(item.numberLabel, Regex("^\\d[\\d.]*$").matches(item.numberLabel))
        val series = listOf(item.seriesName, no).filter { it.isNotBlank() }.joinToString(" ")
        val title = item.title.ifBlank { series }
        val percent = if (item.pages > 0 && item.page > 0) Figures.percent(item.page + 1, item.pages) else 0
        val go = { a.open("comic:${item.issue}|${item.page}"); Unit }
        val cover = cover(item.issue, title, if (BuildConfig.TV_BUILD) 76 else 320, 114, fitHeight = true).apply { elevation = dp(3).toFloat(); isClickable = true; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES; contentDescription = "Open $title"; setOnClickListener { go() } }
        val under = listOf(if (item.title.isNotBlank()) series else "", item.writers.trim()).filter { it.isNotBlank() }.joinToString("\n")
        val figures = ui.row().apply {
            addView(muted("Page ${item.page + 1} of ${item.pages}", 12f), LinearLayout.LayoutParams(0, -2, 1f))
            addView(muted("$percent%", 12f))
        }
        val button = ui.cardButton("Continue issue", true, "Continue issue $title, page ${item.page + 1} of ${item.pages}") { go() }
        ui.addContinueCard(content, cover, "COMICS", title, under, percent, figures, button)
    }
}
