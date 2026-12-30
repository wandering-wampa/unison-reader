package dev.homescreenreader

import android.content.Context.INPUT_METHOD_SERVICE
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.button.MaterialButton
import java.io.File

private fun MainActivity.askText(title: String, hint: String, initial: String = "", ok: String, then: (String) -> Unit) {
    val input = PlainEditText(this).apply {
        setText(initial); this.hint = hint; setSingleLine(); filters = arrayOf(android.text.InputFilter.LengthFilter(60))
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; setSelection(text.length)
    }
    UnisonDialogBuilder(this).setTitle(title).setView(ScrollView(this).apply { addView(ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }) })
        .setPositiveButton(ok) { _, _ -> input.text.toString().trim().takeIf { it.isNotBlank() }?.let(then) }.setNegativeButton("Cancel", null).show().aboveKeyboard()
}

private fun booksText(n: Int) = when (n) { 0 -> "Nothing yet"; 1 -> "1 book"; else -> "$n books" }

/** Journal, opened from the top bar: the personal things. Highlights and Stats, then (with a server) the lists: Want to read, the collections and the wanted list. */
internal fun MainActivity.journalScreen() {
    arrive("journal")
    current = null
    val body = screen("")
    // An ordinary screen: Back is the screen it was opened from (a trail saved by an older build that is only "journal" goes Home).
    pageHeader(body, "UNISON") { goHome() }
    body.addView(ui.text("Journal", 34f, true)); ui.space(body, 10)
    val server = state.serverToken.isNotBlank() && state.serverUrl.isNotBlank()
    val hasMarks = db.books().any { state.marks(it.id).length() > 0 }
    if (hasMarks || server) body.addView(settingRow("Highlights", "Passages you marked, book by book", "book") { allMarksScreen() })
    if (server) body.addView(settingRow("Stats", "Reading and listening, by week and by year", "chart") { statsScreen() })
    if (!hasMarks && !server) body.addView(ui.text("Highlights you make while reading collect here.", 14f).apply { setTextColor(ui.muted) })
    if (!server) return
    sectionHead(body, "LISTS")
    val list = ui.column(); body.addView(list)
    fun render() {
        list.removeAllViews()
        val lists = serverLists
        if (lists == null) { list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) }); return }
        for (c in lists) list.addView(settingRow(c.name, booksText(c.works.size), if (c.kind == "want") "contents" else "book") { listScreen(c.key) })
        ui.space(list, 14)
        list.addView(ui.button("New collection", false) { askText("New collection", "Its name", ok = "Make") { name -> onServer({ it.createCollection(name) }) { c -> serverLists = (serverLists ?: emptyList()) + c; listScreen(c.key) } } }, LinearLayout.LayoutParams(-2, -2))
        ui.space(list, 22)
        list.addView(settingRow("The wanted list", "Books the library does not have yet", "search") { wantedScreen() })
    }
    render()
    onServer({ it.collections() }, failed = { if (serverLists == null && list.isAttachedToWindow) { list.removeAllViews(); list.addView(ui.text("Your lists are kept on your server, and it did not answer.", 13f).apply { setTextColor(ui.muted) }) } }) { serverLists = it; if (list.isAttachedToWindow) render() }
}

/** One list's books; `key` is "want" or a collection's number. */
internal fun MainActivity.listScreen(key: String) {
    arrive("list:$key")
    current = null
    val body = screen("")
    pageHeader(body, "LISTS") { journalScreen() }
    val title = ui.text(serverLists?.firstOrNull { it.key == key }?.name ?: "", 34f, true).apply { maxLines = 2 }
    body.addView(title); ui.space(body, 6)
    val count = ui.text("", 14f).apply { setTextColor(ui.muted) }; body.addView(count)
    val list = ui.column(); body.addView(list)
    fun render() {
        list.removeAllViews()
        val c = serverLists?.firstOrNull { it.key == key } ?: run { count.text = if (serverLists == null) "Loading…" else "This collection is gone."; return }
        title.text = c.name
        val works = serverWorks?.associateBy { it.id } ?: emptyMap()
        val local = db.books().associateBy { it.id }
        val entries = c.works.mapNotNull { id -> works[id]?.let { this.Entry(local[Server.bookId(id)], it) } }
        count.text = if (entries.isEmpty()) "No books" else booksText(entries.size)
        ui.space(list, 10)
        if (entries.isEmpty()) list.addView(ui.text(if (c.kind == "want") "Nothing yet. On a book's page, choose Want to read." else "Nothing yet. On a book's page, choose Collections.", 14f).apply { setTextColor(ui.muted) })
        val grid = bookColumns(list)
        for (e in entries) entryRow(grid, e)
        ui.space(list, 16)
        val actions = ui.buttonRow(equal = false)
        fun small(text: String, action: () -> Unit) = actions.addView(ui.button(text, false, action).apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0 })
        if (entries.isNotEmpty()) small("Take a book off") {
            choose(entries.map { it.title }) { i -> val w = entries[i].work!!; onServer({ it.collect(key, w.id, false) }) { serverLists = serverLists?.map { l -> if (l.key == key) l.without(w.id) else l }; note("${w.title} is off ${c.name}"); render() } }
        }
        if (c.kind == "list") {
            small("Rename") { askText("Rename this collection", "Its name", c.name, "Rename") { name -> onServer({ it.renameCollection(key, name) }) { r -> serverLists = serverLists?.map { l -> if (l.key == key) r else l }?.sortedWith(compareBy<ServerClient.ListInfo> { it.kind != "want" }.thenBy { it.name.lowercase() }); render() } } }
            small("Remove collection") {
                UnisonDialogBuilder(this).setMessage("Remove “${c.name}”? The collection goes; its books stay in the library.")
                    .setPositiveButton("Remove") { _, _ -> onServer({ it.deleteCollection(key) }) { serverLists = serverLists?.filter { it.key != key }; journalScreen() } }.setNegativeButton("Cancel", null).show()
            }
        }
        list.addView(actions)
    }
    render()
    withServerData { onServer({ it.collections() }) { serverLists = it; if (list.isAttachedToWindow) render() } }
    onPullToRefresh { done -> withServerData(force = true) { onServer({ it.collections() }, failed = done) { serverLists = it; done(); if (list.isAttachedToWindow) render() } } }
}

/** Which collections a book is in: boxes that save as they are ticked, and a way to make a new one around it. */
internal fun MainActivity.collectionsSheet(workId: String, title: String) {
    onServer({ it.collections() }) { lists ->
        serverLists = lists
        sheet("Collections") { body, _ ->
            body.addView(ui.text(title, 14f).apply { setTextColor(ui.muted) }); ui.space(body, 10)
            val box = ui.column(); body.addView(box)
            fun render() {
                box.removeAllViews()
                val mine = serverLists.orEmpty().filter { it.kind == "list" }
                if (mine.isEmpty()) box.addView(ui.text("No collections yet.", 14f).apply { setTextColor(ui.muted) })
                for (c in mine) box.addView(android.widget.CheckBox(this).apply {
                    text = c.name; textSize = 16f; setTextColor(ui.ink); isChecked = workId in c.works; minHeight = dp(48); contentDescription = c.name
                    setOnClickListener {
                        val on = isChecked
                        onServer({ it.collect(c.key, workId, on) }, failed = { isChecked = !on }) { serverLists = serverLists?.map { l -> if (l.key == c.key) (if (on) l.with(workId) else l.without(workId)) else l } }
                    }
                })
                ui.space(box, 10)
                box.addView(ui.button("New collection", false) {
                    askText("New collection", "Its name", ok = "Make") { name -> onServer({ val c = it.createCollection(name); it.collect(c.key, workId, true); c.with(workId) }) { c -> serverLists = serverLists.orEmpty() + c; render() } }
                }, LinearLayout.LayoutParams(-2, -2))
            }
            render()
        }
    }
}

/** The household's wanted list: what is still wanted, what arrived, what was declined; anyone asks, and takes back their own. */
internal fun MainActivity.wantedScreen() {
    arrive("wanted")
    current = null
    val body = screen("")
    pageHeader(body, "LISTS") { journalScreen() }
    body.addView(ui.text("The wanted list", 34f, true)); ui.space(body, 6)
    body.addView(ui.text("Books the library does not have yet.", 14f).apply { setTextColor(ui.muted) }); ui.space(body, 12)
    val list = ui.column()
    val kinds = mapOf("both" to "Ebook and audiobook", "ebook" to "Ebook", "audiobook" to "Audiobook")
    var load: (Boolean, () -> Unit) -> Unit = { _, done -> done() }
    fun render(all: List<ServerClient.Wanted>) {
        list.removeAllViews()
        for ((status, head) in listOf("wanted" to "STILL WANTED", "arrived" to "ARRIVED", "declined" to "DECLINED")) {
            val of = all.filter { it.status == status }
            if (of.isEmpty() && status != "wanted") continue
            sectionHead(list, head, of.size)
            if (of.isEmpty()) list.addView(ui.text("Nothing is waiting.", 13f).apply { setTextColor(ui.muted) })
            for (q in of) {
                val row = ui.column().apply { setPadding(0, dp(8), 0, dp(10)); if (q.work != null) { isClickable = true; contentDescription = "Open ${q.title}"; setOnClickListener { openWork(q.work!!) } } }
                row.addView(ui.text(q.title, 17f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                if (q.author.isNotBlank()) row.addView(ui.text(q.author, 13f).apply { setTextColor(ui.muted) })
                ui.space(row, 4)
                row.addView(ui.dotted(listOfNotNull(kinds[q.kind], q.requester.takeIf { it.isNotBlank() }?.let { "asked by $it" }, if (q.source == "discord") "on Discord" else null, java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(q.created))).joinToString("  ·  "), 11f).apply { setTextColor(ui.muted) })
                if (q.note.isNotBlank()) { ui.space(row, 4); row.addView(ui.text(q.note, 13f).apply { setTextColor(ui.muted) }) }
                if (q.mine && status == "wanted") { ui.space(row, 8); row.addView(ui.button("Take it back", false) { onServer({ it.removeRequest(q.id) }) { note("${q.title} is off the wanted list"); load(false) {} } }.apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0; contentDescription = "Take back ${q.title}" }, LinearLayout.LayoutParams(-2, -2)) }
                list.addView(row)
            }
        }
    }
    var loadingWanted = false
    var hasWanted = false
    fun scheduleWantedPoll() {
        screenRefresh?.let { handler.removeCallbacks(it) }
        val poll = Runnable { if (activityResumed && routeNow() == "wanted") load(true) {} }
        screenRefresh = poll
        if (activityResumed) handler.postDelayed(poll, 15_000)
    }
    load = { quiet, onDone ->
        if (loadingWanted) {
            onDone()
        } else {
            loadingWanted = true
            onServer({ it.requests() }, failed = {
                loadingWanted = false
                onDone()
                if (routeNow() == "wanted" && hasWanted) scheduleWantedPoll()
            }, quiet = quiet) { all ->
                loadingWanted = false
                if (!list.isAttachedToWindow || routeNow() != "wanted") { onDone(); return@onServer }
                for (q in all) {
                    val wid = q.work ?: continue
                    if (q.status != "arrived") continue
                    val cached = serverWorks?.firstOrNull { it.id == wid } ?: worksSeen[wid]
                    if (cached == null || (q.kind == "ebook" && !cached.hasEbook) || (q.kind == "audiobook" && !cached.hasAudio) || (q.kind == "both" && (!cached.hasEbook || !cached.hasAudio))) serverFetchedAt = 0L
                }
                render(all)
                hasWanted = all.any { it.status == "wanted" }
                if (hasWanted) scheduleWantedPoll() else { screenRefresh?.let { handler.removeCallbacks(it) }; screenRefresh = null }
                onDone()
            }
        }
    }
    onScreenResume = { load(true) {} }
    onPullToRefresh { done -> load(false, done); if (hasWanted) triggerAdminScan("wanted") { load(true) {} } }
    body.addView(ui.button("Ask for a book", true) { askForBook("") { load(false) {} } }, LinearLayout.LayoutParams(-2, dp(48)))
    body.addView(list)
    load(false) {}
}

/** Asking for a book starts with looking it up: the words typed are searched, and a result opens the book's own page. */
internal fun MainActivity.askForBook(title: String, done: () -> Unit = {}) {
    lookupDone = done
    // Words handed over (from the library's search) start a new lookup; opened without any, the last one is still there.
    if (title.isNotBlank() && title.trim() != lookupWords) { lookupWords = title.trim(); lookupHits = emptyList() }
    lookupScreen()
}

/** A cover from the lookup, fetched by way of the server and kept in the cache; the title stands in until it is there. */
private fun MainActivity.foundCover(f: ServerClient.Found, width: Int, height: Int): View {
    val slot = CoverSlot(ui, width, height, Gravity.CENTER).apply { contentDescription = "Cover of ${f.title}" }
    val file = File(cacheDir, "lookup/${f.cover.hashCode().toUInt().toString(16)}.img")
    if (f.cover.isNotBlank() && file.isFile) slot.showFile(file)
    else {
        slot.showPlaceholder(ui.coverTitle(f.title, if (width > 80) 18f else 11f, 8, 10, 4))
        if (f.cover.isNotBlank()) Server.client(state)?.let { client ->
            coverPool.execute {
                runCatching { if (!file.isFile) client.lookupCover(f.cover, file) }
                if (file.isFile) runOnUiThread { if (slot.isAttachedToWindow) slot.showFile(file) }
            }
        }
    }
    return slot
}

private fun foundLine(f: ServerClient.Found) = when {
    f.work != null && f.hasEbook && f.hasAudio -> "On your server  ·  ebook and audiobook"
    f.work != null && f.hasEbook -> "On your server  ·  ebook only"
    f.work != null -> "On your server  ·  audiobook only"
    f.wanted -> "Not on your server  ·  already on the wanted list"
    else -> null
}

/** Look a book up: a search box, and what Audible and Open Library answer, each row opening the book's page. */
internal fun MainActivity.lookupScreen() {
    arrive("lookup")
    current = null
    val body = screen("")
    pageHeader(body, "THE WANTED LIST") { wantedScreen() }
    body.addView(ui.text("Ask for a book", 34f, true)); ui.space(body, 6)
    body.addView(ui.text("Look it up first, then ask for the one you mean.", 14f).apply { setTextColor(ui.muted) }); ui.space(body, 14)
    val words = field("Title, or title and author", initial = lookupWords).apply { contentDescription = "Look up a book"; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH }
    body.addView(words)
    ui.space(body, 8)
    val list = ui.column()
    fun render(errors: List<String> = emptyList()) {
        list.removeAllViews()
        if (lookupHits.isEmpty()) {
            if (lookupWords.isNotBlank()) { ui.space(list, 16); list.addView(ui.text(if (errors.isEmpty()) "Nothing found for “$lookupWords”. Try fewer words, or ask by title below." else "The lookup could not be reached (${errors.joinToString("; ")}). You can still ask by title below.", 14f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) }) }
        } else sectionHead(list, "FOUND", lookupHits.size)
        for ((i, f) in lookupHits.withIndex()) {
            val row = ui.row().apply { gravity = Gravity.TOP; setPadding(0, dp(8), 0, dp(12)); isClickable = true; contentDescription = "Open ${f.title}"; setOnClickListener { foundScreen(i) } }
            row.addView(foundCover(f, 54, 82))
            val info = ui.column().apply { setPadding(dp(17), 0, dp(8), 0) }
            info.addView(ui.text(f.title, 18f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(info, 4)
            info.addView(ui.dotted(listOfNotNull(f.authors.joinToString(", ").ifBlank { null }, f.series.firstOrNull()?.label).joinToString("  ·  ").ifBlank { "Unknown author" }, 13f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(info, 6)
            val have = foundLine(f)
            // Always said, one way or the other: what the server has of this book.
            info.addView(ui.dotted(have ?: "Not on your server", 12f).apply { setTextColor(if (f.work != null) ui.liveText else ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(info, 3)
            info.addView(ui.dotted(listOfNotNull(f.year.ifBlank { null }, "from ${f.source}").joinToString("  ·  "), 11f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.icon("chevron", "Open ${f.title}", ui.muted) { foundScreen(i) })
            list.addView(row)
        }
        ui.space(list, 18)
        list.addView(ui.text("Not there? Ask by title  ›", 14f).apply { setTextColor(ui.accent); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; contentDescription = "Ask by title"; setOnClickListener { askByTitle(words.text.toString().trim()) } })
    }
    fun search() {
        val typed = words.text.toString().trim()
        if (typed.length < 2) { note("A title to look up"); return }
        lookupWords = typed; lookupHits = emptyList()
        list.removeAllViews(); ui.space(list, 16); list.addView(ui.text("Looking it up…", 14f).apply { setTextColor(ui.muted) })
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(words.windowToken, 0)
        onServer({ it.lookup(typed) }, failed = { if (list.isAttachedToWindow && lookupWords == typed) render(listOf("no answer from your server")) }) { (found, errors) ->
            if (lookupWords != typed) return@onServer
            lookupHits = found
            if (list.isAttachedToWindow) render(errors)
        }
    }
    words.setOnEditorActionListener { _, action, event -> if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH || (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) { search(); true } else false }
    body.addView(ui.button("Look it up", true) { search() }, LinearLayout.LayoutParams(-2, dp(48)))
    body.addView(list)
    // Words handed over (from the library's own search) are looked up at once; results already here are shown again.
    if (lookupHits.isNotEmpty()) render() else if (lookupWords.isNotBlank()) search() else render()
}

/** One book the lookup found: everything the catalogue says about it, and the way to ask the library for it. */
internal fun MainActivity.foundScreen(index: Int) {
    val f = lookupHits.getOrNull(index) ?: return
    arrive("found:$index")
    current = null
    val body = screen("")
    pageHeader(body, "ASK FOR A BOOK") { lookupScreen() }
    val head = ui.sideBySide(600, gap = 28, centerStacked = true, stackGap = 22); val info = ui.column()
    head.addView(foundCover(f, 146, 218).apply { elevation = dp(5).toFloat() }, ViewGroup.MarginLayoutParams(dp(146), dp(218)))
    head.addView(info); body.addView(head)
    info.addView(ui.text(f.title, 26f, true).apply { gravity = Gravity.CENTER; maxLines = 3 })
    if (f.subtitle.isNotBlank()) { ui.space(info, 4); info.addView(ui.text(f.subtitle, 15f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) }) }
    if (f.authors.isNotEmpty()) { ui.space(info, 8); info.addView(ui.text(f.authors.joinToString(", "), 16f).apply { gravity = Gravity.CENTER }) }
    if (f.narrators.isNotEmpty()) { ui.space(info, 6); info.addView(ui.text("Read by ${f.narrators.joinToString(", ")}", 14f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) }) }
    if (f.series.isNotEmpty()) { ui.space(info, 6); info.addView(ui.dotted(f.series.joinToString("  ·  ") { it.label }, 14f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) }) }
    val facts = listOfNotNull(f.year.ifBlank { null }, f.publisher.ifBlank { null }, "from ${f.source}")
    ui.space(info, 10); info.addView(ui.dotted(facts.joinToString("  ·  "), 13f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) })
    ui.space(info, 10); info.addView(ui.dotted(foundLine(f) ?: "Not on your server", 14f).apply { maxLines = 3; gravity = Gravity.CENTER; setTextColor(if (f.work != null) ui.liveText else ui.muted); contentDescription = "What your server has: " + (foundLine(f) ?: "nothing") })
    ui.space(info, 20)
    // What to ask for: both by default; when the library has one form already, the other.
    val kinds = listOf("both" to "Ebook and audiobook", "ebook" to "Ebook", "audiobook" to "Audiobook")
    var kind = when { f.work != null && f.hasEbook && !f.hasAudio -> "audiobook"; f.work != null && f.hasAudio && !f.hasEbook -> "ebook"; else -> "both" }
    val whole = f.work != null && f.hasEbook && f.hasAudio
    if (f.work != null) { info.addView(ui.button("Open it in your library", whole) { openWork(f.work!!) }, LinearLayout.LayoutParams(-1, dp(54))); ui.space(info, 8) }
    if (!whole) {
        val actions = ui.row()
        lateinit var pick: MaterialButton
        pick = ui.button(kinds.first { it.first == kind }.second, false) { choose(kinds.map { it.second }) { i -> kind = kinds[i].first; pick.text = kinds[i].second } }.apply { contentDescription = "Which form to ask for"; setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.END }
        actions.addView(pick, LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginEnd = dp(8) })
        lateinit var ask: MaterialButton
        ask = ui.button(if (f.wanted) "Already wanted" else "Request", true) {
            ask.isEnabled = false
            onServer({ it.ask(f.title, f.authors.firstOrNull().orEmpty(), kind, "") }, failed = { ask.isEnabled = true }) { q ->
                note(if (q.status == "arrived") "The library already has ${q.title}" else "${q.title} is on the wanted list")
                lookupWords = ""; lookupHits = emptyList()
                val done = lookupDone; lookupDone = {}
                wantedScreen(); done()
            }
        }.apply { isEnabled = !f.wanted }
        actions.addView(ask, LinearLayout.LayoutParams(0, dp(54), 1f))
        info.addView(actions)
    }
    if (f.genres.isNotEmpty()) {
        ui.space(body, 22)
        val wrap = ui.row()
        for (g in f.genres.take(8)) wrap.addView(ui.text(g, 12f).apply { setTextColor(ui.muted); background = ui.shape(ui.surface, 10); setPadding(dp(10), dp(5), dp(10), dp(5)) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        body.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(wrap) })
    }
    if (f.description.isNotBlank()) {
        ui.space(body, 20); body.addView(ui.caption("ABOUT")); ui.space(body, 8)
        body.addView(ui.text(f.description, 15f, true).apply { setLineSpacing(dp(3).toFloat(), 1f) })
    }
    ui.space(body, 30)
}

/** Asking without a lookup, for a book no catalogue knows: title, author, and which form. */
private fun MainActivity.askByTitle(title: String) {
    val t = field("Title", initial = title); val a = field("Author")
    val kinds = listOf("both" to "Ebook and audiobook", "ebook" to "Ebook", "audiobook" to "Audiobook")
    var kind = "both"
    val pick = ui.button(kinds[0].second, false) {}
    pick.setOnClickListener { choose(kinds.map { it.second }) { i -> kind = kinds[i].first; pick.text = kinds[i].second } }
    val box = ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
    box.addView(t); ui.space(box, 8); box.addView(a); ui.space(box, 8); box.addView(pick, LinearLayout.LayoutParams(-2, -2))
    UnisonDialogBuilder(this).setTitle("Ask for a book").setView(ScrollView(this).apply { addView(box) })
        .setPositiveButton("Ask") { _, _ ->
            val name = t.text.toString().trim()
            if (name.isBlank()) note("A title, please")
            else onServer({ it.ask(name, a.text.toString().trim(), kind, "") }) { q -> note(if (q.status == "arrived") "The library already has ${q.title}" else "${q.title} is on the wanted list"); lookupWords = ""; lookupHits = emptyList(); val done = lookupDone; lookupDone = {}; wantedScreen(); done() }
        }.setNegativeButton("Cancel", null).show().aboveKeyboard()
}
