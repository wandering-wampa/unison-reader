package dev.homescreenreader

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

// Fire OS can suppress its IME for remote-driven fields. These are ordinary focusable
// buttons editing the query, so Select never depends on an IME or synthetic key events.
internal fun VideoScreens.openDiscoveryKeyboard(submit: (String) -> Unit) {
    if (tvSearchDialog?.isShowing == true) return
    val dialog = android.app.Dialog(a)
    tvSearchDialog = dialog
    dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
    val panel = ui.column().apply {
        tag = "discover-keyboard"
        background = ui.shape(0xFF101B28.toInt(), 16)
        setPadding(dp(26),dp(20),dp(26),dp(24))
    }
    panel.addView(videoText("Search titles", 22f, true))
    ui.space(panel, 12)
    val field = EditText(a).apply {
        tag = "discover-query"
        setText(discoveryQuery)
        setSelection(text.length)
        hint = "Movie or TV show"
        setTextColor(ui.ink)
        setHintTextColor(ui.muted)
        textSize = 19f
        isSingleLine = true
        filters = arrayOf(android.text.InputFilter.LengthFilter(150))
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        tvSearch()
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE) {
                dialog.dismiss()
                submit(text.toString().trim())
                true
            } else false
        }
    }
    panel.addView(field, LinearLayout.LayoutParams(-1,dp(50)))
    fun edit(value: String) {
        val left = minOf(field.selectionStart,field.selectionEnd).coerceAtLeast(0)
        val right = maxOf(field.selectionStart,field.selectionEnd).coerceAtLeast(left)
        val from = if (value.isEmpty() && left == right && left > 0)
            Character.offsetByCodePoints(field.text, left, -1) else left
        field.text.replace(from,right,value)
        field.setSelection((from + value.length).coerceAtMost(field.length()))
    }
    fun keyRow(): LinearLayout {
        val row = ui.row()
        panel.addView(row, LinearLayout.LayoutParams(-1,dp(45)).apply { topMargin = dp(7) })
        return row
    }
    fun key(row: LinearLayout, label: String, weight: Float = 1f, action: () -> Unit): View {
        val button = link(label, label == "Search", action).apply {
            tag = "key:" + label
            minWidth = 0
            setPadding(0,0,0,0)
            textSize = if (label.length == 1) 18f else 16f
        }
        row.addView(button, LinearLayout.LayoutParams(0,-1,weight).apply {
            if (row.childCount > 0) marginStart = dp(6)
        })
        return button
    }
    var first: View? = null
    for (letters in listOf("ABCDEFGHIJ","KLMNOPQRST","UVWXYZ-.'&","1234567890")) {
        val row = keyRow()
        letters.forEach { c ->
            val button = key(row,c.toString()) { edit(c.lowercase()) }
            if (first == null) first = button
        }
    }
    val actions = keyRow()
    key(actions,"Clear") { field.text.clear() }
    key(actions,"Space",1.6f) { edit(" ") }
    key(actions,"Delete") { edit("") }
    key(actions,"Search",1.4f) { dialog.dismiss(); submit(field.text.toString().trim()) }
    dialog.setOnDismissListener { if (tvSearchDialog === dialog) tvSearchDialog = null }
    dialog.setContentView(panel)
    dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    dialog.window?.setDimAmount(.78f)
    dialog.show()
    dialog.window?.setLayout(dp(minOf(660,contentDp().toInt())), -2)
    first?.requestFocus()
}

internal fun VideoScreens.tvDiscovery(body: LinearLayout, client: VideoClient, g: Int) {
    val header = ui.row()
    val tools = ui.row()
    val results = ui.column()
    header.addView(videoText("Discover",26f,true),LinearLayout.LayoutParams(0,-2,1f))
    header.addView(link("Activity") { discoveryActivityScreen(client) })
    header.addView(link("My requests") { discoveryScreen(requests = true) })
    body.addView(header)
    ui.space(body,10)
    body.addView(HorizontalScrollView(a).apply {
        isFocusable = false; isHorizontalScrollBarEnabled = false; addView(tools)
    })
    ui.space(body,18)
    body.addView(results)

    val feeds = linkedMapOf<String,List<VideoClient.Discovery>>()
    val query = discoveryQuery
    val libraryOnly = watchNowOnly
    val kind = discoveryKind
    val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    val groups = listOf("Action & adventure", "Animation", "Comedy", "Crime", "Drama", "Family",
        "Fantasy", "Horror", "Mystery", "Romance", "Science fiction", "Thriller")
    fun matchesGroup(item: VideoClient.Discovery, name: String) = item.genres.any { genre ->
        when (name) {
            "Action & adventure" -> genre.contains("Action",true) || genre.contains("Adventure",true)
            "Science fiction" -> genre.contains("Sci-Fi",true) || genre.contains("Science Fiction",true)
            else -> genre.contains(name,true)
        }
    }
    fun valid() = g == generation && !a.gone() && store.isCurrent(client)
    fun refresh() {
        discoverReturn = null
        discoveryScreen()
    }
    val search = link(if (query.isBlank()) "Search titles" else "Edit search",true) {
        openDiscoveryKeyboard { value ->
            discoveryQuery = value
            discoveryGenre = ""
            discoveryYear = ""
            discoveryMinScore = 0.0
            discoveryKind = "all"
            refresh()
        }
    }.apply { tag = "discover-search" }
    tools.addView(search)
    tools.addView(link("Watch now", libraryOnly) {
        watchNowOnly = !libraryOnly
        refresh()
    }.apply { tag = "discover-local" })
    if (query.isNotBlank()) tools.addView(link("Clear") { discoveryQuery = ""; refresh() })
    listOf("all" to "All","movie" to "Movies","show" to "TV shows").forEach { (id,label) ->
        tools.addView(link(label,kind == id) { discoveryKind = id; refresh() }.apply { tag = "discover-" + id })
    }
    fun choices(title: String, labels: List<String>, current: Int, select: (Int)->Unit) {
        UnisonDialogBuilder(a).setTitle(title).setSingleChoiceItems(labels.toTypedArray(),current) { dialog,index ->
            dialog.dismiss(); select(index); refresh()
        }.show()
    }
    tools.addView(link(discoveryGenre.ifBlank { "Genres" } + "  ▾",discoveryGenre.isNotBlank()) {
        choices("Genres",listOf("All genres")+groups,groups.indexOf(discoveryGenre)+1) {
            discoveryGenre = groups.getOrNull(it-1).orEmpty()
        }
    })
    tools.addView(link("Filters  ▾",discoveryYear.isNotEmpty() || discoveryMinScore > 0) {
        val years = listOf("Any year") + (year+1 downTo 1900).map { it.toString() }
        val scores = listOf("Any score","6+","7+","8+","9+")
        val filters = arrayOf("Year  ·  " + discoveryYear.ifBlank { "Any" },
            "Score  ·  " + if (discoveryMinScore == 0.0) "Any" else discoveryMinScore.toInt().toString()+"+",
            "Reset filters")
        UnisonDialogBuilder(a).setTitle("Filter titles").setItems(filters) { _,i ->
            when (i) {
                0 -> choices("Year", years,years.indexOf(discoveryYear).coerceAtLeast(0)) {
                    discoveryYear = if (it == 0) "" else years[it]
                }
                1 -> choices("Minimum score",scores,(discoveryMinScore.toInt()-5).coerceAtLeast(0)) {
                    discoveryMinScore = if (it == 0) 0.0 else it+5.0
                }
                else -> { discoveryGenre = ""; discoveryYear = ""; discoveryMinScore = 0.0; refresh() }
            }
        }.show()
    })
    if (query.isBlank() && !libraryOnly) tools.addView(link(if (discoveryHideOwned) "Show owned" else "Hide owned") {
        discoveryHideOwned = !discoveryHideOwned; refresh()
    })
    search.post { if (valid() && search.isAttachedToWindow) search.requestFocus() }
    val loading = videoText("Finding titles…",15f).apply { setTextColor(ui.muted) }
    results.addView(loading)
    var failures = 0
    val rendered = mutableSetOf<String>()
    val digitalHeading = "Recently released on digital"
    val digitalLabel = java.time.format.DateTimeFormatter.ofPattern("MMM d", java.util.Locale.US)
    fun rail(name: String, items: List<VideoClient.Discovery>) {
        if (items.isEmpty() || !rendered.add(name)) return
        val title = videoText(name,19f,true).apply {
            tag = "discover-heading"
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        results.addView(title)
        ui.space(results,9)
        val row = ui.row().apply { gravity = Gravity.TOP }
        val width = ((contentDp()-60)/6).toInt().coerceIn(110,175)
        val height = width*3/2
        items.forEach { item ->
            val cell = ui.column()
            val poster = artView(item.poster,width,height,8,item.title, fallback = item.backdrop)
            cell.addView(poster,LinearLayout.LayoutParams(-1,dp(height)))
            ui.space(cell,5)
            cell.addView(videoText(item.title,14f,true).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END })
            val meta = if (name == digitalHeading && item.digitalDate.isNotEmpty())
                java.time.LocalDate.parse(item.digitalDate).format(digitalLabel) + "   ·   Digital"
            else listOfNotNull(item.year.takeIf { it > 0 }?.toString(),
                when {
                    item.playId.isNotBlank() -> "In library"
                    item.requestId.isNotBlank() -> "Requested"
                    item.score > 0 -> "★ %.1f".format(item.score)
                    item.kind == "show" -> "TV"
                    else -> "Movie"
                }).joinToString("   ")
            cell.addView(videoText(meta,14f).apply { setTextColor(ui.muted); maxLines=1 })
            val target = "discover-card:" + name + ":" + item.kind + ":" + item.tmdb
            cell.tag = target
            cell.contentDescription = item.title + ", " + meta
            cell.setOnClickListener {
                discoverReturn = target
                if (item.playId.isNotBlank()) detailScreen(item.playId) else discoveryDetailsScreen(item,client)
            }
            ui.remoteFocus(cell,poster)
            row.addView(cell,LinearLayout.LayoutParams(dp(width),-2).apply { marginEnd=dp(12) })
            if (discoverReturn == target) {
                discoverReturn = null
                cell.post { if (cell.isAttachedToWindow && valid()) cell.requestFocus() }
            }
        }
        results.addView(HorizontalScrollView(a).apply {
            isFocusable=false; isHorizontalScrollBarEnabled=false; addView(row)
        })
        ui.space(results,18)
    }
    fun display(done: Boolean) {
        results.removeView(loading)
        val all = feeds.values.flatten().distinctBy { it.kind to it.tmdb }.filter { item ->
            (kind == "all" || kind == item.kind) &&
                (if (libraryOnly) item.playId.isNotBlank() && item.title.contains(query,ignoreCase=true)
                    else query.isNotBlank() || !discoveryHideOwned || (item.playId.isBlank() && item.status !in setOf("available","ready"))) &&
                (discoveryGenre.isBlank() || matchesGroup(item,discoveryGenre)) &&
                (discoveryYear.isBlank() || discoveryYear == item.year.toString()) &&
                item.score >= discoveryMinScore
        }
        fun source(id: String): List<VideoClient.Discovery> {
            val keys = all.map { it.kind to it.tmdb }.toSet()
            return feeds[id].orEmpty().filter { (it.kind to it.tmdb) in keys }
        }
        val filter = listOfNotNull(discoveryGenre.takeIf { it.isNotBlank() },discoveryYear.takeIf { it.isNotBlank() },
            discoveryMinScore.takeIf { it > 0 }?.let { "★ " + it.toInt() + "+" }).joinToString("  ·  ")
        if (query.isNotBlank() || filter.isNotBlank()) {
            if (done) {
                val heading = (if (libraryOnly) "Watch now  ·  " else "") + if (query.isBlank()) filter else "Results for “" + query + "”" + if (filter.isBlank()) "" else "  ·  " + filter
                all.chunked(12).forEachIndexed { i,items ->
                    rail(if (i == 0) heading else "More results  ·  " + (i*12+1) + "–" + (i*12+items.size), items)
                }
            }
        } else {
            val movies = all.filter { it.kind == "movie" }
            val shows = all.filter { it.kind == "show" }
            val past = movies.filter { it.year in 1 until year }
            val popular = source("popular")
            rail(digitalHeading,source("digital"))
            if (libraryOnly) {
                val day = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)
                fun picks(titles: List<VideoClient.Discovery>) = titles.shuffled(kotlin.random.Random(day)).take(15)
                rail("Watch now  ·  Movies",picks(movies))
                rail("Watch now  ·  TV shows",picks(shows))
            }
            rail("Popular TV shows", popular.filter { it.kind == "show" }
                .sortedWith(compareBy<VideoClient.Discovery> { item ->
                    item.genres.any { it in setOf("News","Talk","Soap","Reality") }
                }.thenByDescending { it.score }).take(15))
            if (done) {
                val best = past.filter { it.score >= 7 }.sortedByDescending { it.score }.take(14)
                rail("Highly rated movies",best)
                val classics = past.filter { it.year < 2000 && it !in best }.sortedByDescending { it.score }
                val throwbacks = past.filter { it.year in 2000..2009 && it !in best }.sortedByDescending { it.score }
                if (classics.size >= 3) rail("Before 2000",classics.take(14))
                if (throwbacks.size >= 3) rail("Movies of the 2000s",throwbacks.take(14))
                rail("Popular movies",popular.filter { it.kind == "movie" && it !in best }.sortedBy { it.year >= year })
                rail("For you",source("personal").sortedBy { it.year >= year }.take(16))
                rail("TV worth revisiting",shows.filter { it.year in 1 until year-3 && it !in popular }.sortedByDescending { it.score }.take(15))
                val assigned = mutableSetOf<Pair<String,String>>()
                for (group in groups) {
                    val selection = all.filter { it.year <= year && matchesGroup(it,group) && (it.kind to it.tmdb) !in assigned }
                        .sortedBy { it.year >= year }.take(10)
                    if (selection.size >= 3) {
                        rail(group,selection)
                        selection.forEach { assigned.add(it.kind to it.tmdb) }
                    }
                }
                rail("Trending TV",source("trending").filter { it.kind == "show" })
                rail("Trending movies",source("trending").filter { it.kind == "movie" })
                rail("Coming up in movies",source("upcoming").filter { it.kind == "movie" })
            }
        }
        if (!done) results.addView(loading)
        else {
            if (rendered.isEmpty()) results.addView(videoText(when {
                failures > 0 -> "Could not load all titles."
                libraryOnly -> "No matches in your library. Turn off Watch now to include titles you can request."
                query.isNotBlank() -> "No matches for “" + query + "”. Try another title or change the filters."
                else -> "No matches in these categories. Try different filters or show owned titles."
            }))
            if (failures > 0) results.addView(mediaButton("Retry missing titles") { refresh() })
        }
    }
    // Keep browsing separate from search. Cancel stale requests between feeds and
    // publish only while the original household selection and screen are current.
    val executor = if (query.isBlank() && !libraryOnly) VideoScreens.discoveryPool else VideoScreens.pool
    executor.execute {
        var authError: Throwable? = null
        fun fetch(id: String, request: () -> List<VideoClient.Discovery>) {
            if (g != generation || !store.isCurrent(client) || authError != null) return
            val res = runCatching(request)
            val err = res.exceptionOrNull()
            if (err != null && (ClientErrors.isUnauthorized(err) || ClientErrors.isChooseViewerRequired(err))) {
                authError = err
                a.runOnUiThread {
                    if (valid() && results.isAttachedToWindow) handleVideoError(client, err)
                }
                return
            }
            val titles = res.getOrNull()
            a.runOnUiThread {
                if (!valid() || !results.isAttachedToWindow) return@runOnUiThread
                if (titles == null) failures++ else feeds[id] = titles
                if (id == "digital" || (id == "popular" && kind != "movie")) display(false)
                if (id == "personal" && kind == "movie" && query.isEmpty() &&
                    discoveryGenre.isBlank() && discoveryYear.isEmpty() && discoveryMinScore == 0.0) {
                    results.removeView(loading)
                    val past = titles.orEmpty().filter { it.year in 1 until year && it.kind == "movie" &&
                        (!discoveryHideOwned || (it.playId.isBlank() && it.status !in setOf("available","ready"))) }
                    if (past.size >= 3) rail("For you",past.take(15))
                    results.addView(loading)
                }
            }
        }
        if (discoveryPermissions == null) {
            runCatching { client.discoveryActivity().permissions }.getOrNull()?.let { perms ->
                a.runOnUiThread { if (valid()) discoveryPermissions = perms }
            }
        }
        if (libraryOnly) fetch("library") { client.browse(kind,"library","") }
        else if (query.isNotBlank()) fetch("search") { client.universalSearch(query,kind) }
        else {
            if (kind != "show" && discoveryGenre.isEmpty() && discoveryYear.isEmpty() && discoveryMinScore == 0.0) {
                fetch("digital") { client.recentDigital { generation == g && store.isCurrent(client) } }
            }
            fetch("popular") { client.browse(kind,"popular","") }
            fetch("personal") { client.browse(kind,"personal","") }
            fetch("trending") { client.browse(kind,"trending","") }
            // Expand beyond the short new-release feeds with the same policy-filtered
            // recommendations as title details. No seed is ever displayed directly.
            val anchors = mapOf("movie" to listOf("27205","680","862","120","603","348","13","550"),
                "show" to listOf("1396","1668","1399","60059","60625","94997"))
            for ((type,ids) in anchors) {
                if (kind != "all" && type != kind) continue
                val offset = java.util.Calendar.getInstance().get(java.util.Calendar.WEEK_OF_YEAR) % ids.size
                for (i in 0 until if (kind == "all") 4 else 6) {
                    if (g != generation || !store.isCurrent(client) || authError != null) return@execute
                    val id = ids[(offset+i)%ids.size]
                    val related = runCatching { client.relatedDiscovery(type,id) }.getOrNull() ?: continue
                    a.runOnUiThread { if (valid()) feeds[type+id] = related }
                }
            }
            if (kind != "show") fetch("upcoming") { client.browse("movie","upcoming","") }
        }
        a.runOnUiThread { if (authError == null && valid() && results.isAttachedToWindow) display(true) }
    }
}

internal fun VideoScreens.discoveryScreen(requests: Boolean = false) {
    val client = store.client(a.state) ?: return watchHomeScreen()
    val authorized = discoveryClient
    if (authorized == null || authorized.base != client.base || authorized.token != client.token) return watchHomeScreen()
    val g = ++generation
    a.arrive(if (requests) "watchRequests" else "watchDiscover")
    val body = a.screen("")
    if (BuildConfig.TV_BUILD && !requests) {
        tvDiscovery(body,client,g)
        return
    }
    val header = ui.row()
    if (!BuildConfig.TV_BUILD) header.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
    header.addView(if (BuildConfig.TV_BUILD) videoText(if (requests) "My requests" else "Discover", 26f, true) else ui.text(if (requests) "My requests" else "Discover", 28f, true), LinearLayout.LayoutParams(0, -2, 1f).apply { if (!BuildConfig.TV_BUILD) marginStart = dp(6) })
    val results = ui.column()
    var ticket = 0
    var includeDeclined = !BuildConfig.TV_BUILD
    fun load() {
        val batch = ++ticket
        val kind = discoveryKind
        val row = discoveryRow
        val query = discoveryQuery
        results.removeAllViews()
        results.addView(videoText("Loading…", 14f).apply { setTextColor(ui.muted) })
        VideoScreens.pool.execute {
            val perms = discoveryPermissions ?: runCatching { client.discoveryActivity().permissions }.getOrNull()
            val itemsRes = runCatching {
                val loaded = if (requests) client.myRequests() else if (query.isNotBlank()) client.universalSearch(query, kind)
                    else client.browse(kind, row, query)
                if (requests) loaded.filter { includeDeclined || it.status != "declined" } else loaded.filter { item ->
                    (query.isNotBlank() || !discoveryHideOwned || (item.playId.isBlank() && item.status !in setOf("available", "ready"))) &&
                        (discoveryYear.isBlank() || item.year.toString() == discoveryYear) &&
                        (discoveryGenre.isBlank() || item.genres.any { it.contains(discoveryGenre, ignoreCase = true) }) &&
                        item.score >= discoveryMinScore
                }
            }
            val items = itemsRes.getOrNull()
            a.runOnUiThread {
                if (g != generation || batch != ticket || !results.isAttachedToWindow) return@runOnUiThread
                if (perms != null && store.isCurrent(client)) discoveryPermissions = perms
                results.removeAllViews()
                when {
                    items == null -> {
                        if (handleVideoError(client, itemsRes.exceptionOrNull())) return@runOnUiThread
                        results.addView(videoText("Could not load titles.", 14f))
                        results.addView(mediaButton("Retry") { load() })
                    }
                    items.isEmpty() -> {
                        val message = if (requests) "No requests to show." else "No matching titles."
                        results.addView(videoText(message, 14f).apply { setTextColor(ui.muted) })
                    }
                    else -> {
                        val grid = ui.columns(if (a.isTvUiMode) 360 else 300, gap = if (a.isTvUiMode) 20 else 12, rowGap = if (a.isTvUiMode) 20 else 12)
                        items.forEach { item ->
                            val card = ui.column()
                            renderDiscoveryCard(card, item, client)
                            grid.addView(card)
                        }
                        results.addView(grid)
                        if (BuildConfig.TV_BUILD && a.currentFocus == null) grid.post { grid.getChildAt(0)?.requestFocus() }
                    }
                }
            }
        }
    }
    if (requests) {
        if (BuildConfig.TV_BUILD) {
            val history = link("Show declined") {}
            history.setOnClickListener {
                includeDeclined = !includeDeclined
                history.text = if (includeDeclined) "Hide declined" else "Show declined"
                load()
            }
            header.addView(history)
        }
        val refresh = link("Refresh") { load() }
        body.addView(headingWithAction(header, refresh))
        if (BuildConfig.TV_BUILD) refresh.post { refresh.requestFocus() }
    } else {
        if (BuildConfig.TV_BUILD) header.addView(link("Activity") { discoveryActivityScreen(client) })
        body.addView(headingWithAction(header, link("Requests") { discoveryScreen(requests = true) }))
        val filters = if (BuildConfig.TV_BUILD) ui.row() else ui.column()
        val search = PlainEditText(a).apply {
            hint = "Search titles"
            setText(discoveryQuery)
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            textSize = if (BuildConfig.TV_BUILD) TvStyle.label else 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minHeight = dp(48)
            background = ui.cardBg(ui.surface, ui.cardRadiusDp, maxOf(1, ui.cardStrokeDp))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        fun update() {
            discoveryQuery = search.text.toString().trim()
            (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(search.windowToken, 0)
            search.clearFocus()
            filters.removeAllViews()
            if (!BuildConfig.TV_BUILD) ui.space(filters, 8)
            val kinds = ui.row()
            for ((kindKey, kindLabel) in listOf("all" to "All", "movie" to "Movies", "show" to "TV shows")) {
                kinds.addView(link(kindLabel, discoveryKind == kindKey) { discoveryKind = kindKey; update() })
            }
            if (!BuildConfig.TV_BUILD) kinds.addView(link("Activity") { discoveryActivityScreen(client) })
            if (BuildConfig.TV_BUILD) {
                filters.addView(kinds)
                val active = kinds.getChildAt(listOf("all", "movie", "show").indexOf(discoveryKind))
                active?.post { if (active.isAttachedToWindow) active.requestFocus() }
            } else controlStrip(filters, kinds)
            val options = ui.row().apply { gravity = Gravity.CENTER_VERTICAL }
            if (discoveryQuery.isBlank()) {
                val labels = arrayOf("Trending", "Popular", "Upcoming", "For you")
                val rows = listOf("trending", "popular", "upcoming", "personal")
                val selected = rows.indexOf(discoveryRow).coerceAtLeast(0)
                options.addView(link(labels[selected] + "  ▾") {
                    UnisonDialogBuilder(a).setTitle("Browse").setSingleChoiceItems(labels, selected) { dialog, index ->
                        dialog.dismiss()
                        discoveryRow = rows[index]
                        update()
                    }.show()
                })
            } else {
                options.addView(videoText("Results", 16f, true).apply { setPadding(dp(8), 0, dp(14), 0) })
                options.addView(mediaButton("Clear") { search.setText(""); update() })
            }
            options.apply {
                addView(ui.icon("sliders", "Filter titles") {
                    val fields = ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
                    val year = PlainEditText(a).apply { hint = "Year (any if blank)"; setText(discoveryYear); setTextColor(ui.ink); setHintTextColor(ui.muted); minimumHeight = dp(48); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER }
                    val genre = PlainEditText(a).apply { hint = "Genre (any if blank)"; setText(discoveryGenre); setTextColor(ui.ink); setHintTextColor(ui.muted); minimumHeight = dp(48); setSingleLine() }
                    val score = PlainEditText(a).apply { hint = "Minimum score 0–10"; setText(discoveryMinScore.takeIf { it > 0 }?.toString().orEmpty()); setTextColor(ui.ink); setHintTextColor(ui.muted); minimumHeight = dp(48); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL }
                    fields.addView(year); fields.addView(genre); fields.addView(score)
                    UnisonDialogBuilder(a).setTitle("Filter titles").setView(android.widget.ScrollView(a).apply { addView(fields) })
                        .setPositiveButton("Apply") { _, _ ->
                            discoveryYear = year.text.toString().trim(); discoveryGenre = genre.text.toString().trim()
                            discoveryMinScore = score.text.toString().toDoubleOrNull()?.coerceIn(0.0, 10.0) ?: 0.0
                            update()
                        }.setNegativeButton("Cancel", null).show()
                })
                if (discoveryQuery.isBlank()) addView(link(if (discoveryHideOwned) "Show owned" else "Hide owned") {
                    discoveryHideOwned = !discoveryHideOwned; update()
                })
            }
            if (BuildConfig.TV_BUILD) filters.addView(options) else {
                controlStrip(filters, options)
                ui.space(filters, 6)
            }
            load()
        }
        search.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { update(); true } else false
        }
        val tools = ui.row()
        tools.addView(search, LinearLayout.LayoutParams(0,-2,1f))
        tools.addView(ui.icon("search", "Search titles") { update() })
        if (BuildConfig.TV_BUILD) {
            val line = ui.row()
            search.tvSearch()
            line.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled=false; addView(filters) }, LinearLayout.LayoutParams(0,-2,1f))
            line.addView(tools, LinearLayout.LayoutParams(dp(236),-2).apply { marginStart=dp(12) })
            body.addView(line)
        } else {
            ui.space(body, 8)
            body.addView(tools)
            ui.space(body, 8)
            body.addView(filters)
        }
        update()
    }
    ui.space(body, 10)
    body.addView(results)
    if (requests) load()
}

internal fun VideoScreens.renderDiscoveryCard(card: LinearLayout, item: VideoClient.Discovery, client: VideoClient, detailed: Boolean = false) {
    card.removeAllViews()
    card.background = cardShape()
    card.setPadding(dp(12), dp(12), dp(12), dp(12))
    val row = ui.row()
    card.addView(row)
    row.addView(artView(item.poster, 80, 120, ui.posterRadiusDp, item.title, fallback = item.backdrop),
        LinearLayout.LayoutParams(dp(80), dp(120)).apply { marginEnd = dp(12) })
    val info = ui.column()
    row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
    val kind = if (item.kind == "show") "TV show" else "Movie"
    val meta = listOf(kind, item.year.takeIf { it > 0 }?.toString().orEmpty(), item.rating,
        item.score.takeIf { it > 0 }?.let { "★\u00a0%.1f".format(it) }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    info.addView(videoText(meta, 12f).apply { setTextColor(ui.muted) })
    ui.space(info, 4)
    info.addView(videoText(item.title, 19f, true))
    ui.space(info, 6)
    val active = item.status == "downloading" || item.status == "processing"
    val label = when (item.status) {
        "available" -> if (item.playId.isBlank()) "On disk · No player connected" else "Ready to watch"
        "ready" -> if (item.playId.isBlank()) "Ready · Waiting for player" else "Ready to watch"
        "missing" -> "Available to request"
        "pending" -> "Awaiting approval"
        "approved" -> "Approved"
        "external_pending" -> "Awaiting Seerr approval"
        "monitoring" -> "Approved · Waiting for a release"
        "series_active" -> "Series download active"
        "review" -> "Needs review · Check request before retrying"
        "searching" -> "Searching for a source"
        "downloading" -> "Downloading"
        "processing" -> "Importing or checking the library"
        "declined" -> "Declined"
        "failed" -> "Request failed"
        else -> "Status unavailable"
    }
    val progress = active && item.progress >= 0
    info.addView(videoText(if (progress) "$label · ${item.progress}%" else label, 14f).apply { setTextColor(ui.accent) })
    if (progress) {
        ui.space(info, 6)
        info.addView(progressStrip(item.progress), LinearLayout.LayoutParams(-1, dp(4)))
    }
    if (item.overview.isNotBlank() && (detailed || !BuildConfig.TV_BUILD)) {
        ui.space(card, 10)
        card.addView(videoText(item.overview, 14f).apply {
            setTextColor(ui.muted)
            tag = "expandable-overview"
            maxLines = if (detailed) Int.MAX_VALUE else 3
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { maxLines = if (maxLines == 3) Int.MAX_VALUE else 3 }
        })
    }
    if (item.genres.isNotEmpty()) info.addView(videoText(item.genres.joinToString(" · "), 11f).apply { setTextColor(ui.muted) })
    val g = generation
    fun changeInterest(save: Boolean? = null, follow: Boolean? = null) {
        VideoScreens.pool.execute {
            val res = runCatching { client.discoveryInterest(item, save, follow) }
            val updated = res.getOrNull()
            a.runOnUiThread {
                if (a.gone() || g != generation || !store.isCurrent(client) || !card.isAttachedToWindow) return@runOnUiThread
                if (updated != null) renderDiscoveryCard(card, updated, client, detailed)
                else if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not update this title.")
            }
        }
    }
    if (BuildConfig.TV_BUILD && !detailed) {
        card.setOnClickListener { discoveryDetailsScreen(item, client) }
        card.contentDescription = listOf(item.title, meta, label).joinToString(", ")
        ui.remoteFocus(card)
        return
    }
    ui.space(card, 6)
    val commands = if (BuildConfig.TV_BUILD) ui.row() else ui.buttonRow(false)
    if (BuildConfig.TV_BUILD) {
        (commands as LinearLayout).apply {
            dividerDrawable=android.graphics.drawable.GradientDrawable().apply { setSize(dp(8),1) }
            showDividers=LinearLayout.SHOW_DIVIDER_MIDDLE
        }
        controlStrip(card,commands)
    } else card.addView(commands)
    commands.apply {
        if (!detailed) addView(mediaButton("Details") { discoveryDetailsScreen(item, client) })
        addView(mediaButton(if (item.saved) "✓ My List" else "+ My List") { changeInterest(save = !item.saved) })
        if (item.kind == "show") addView(mediaButton(if (item.following) "Following" else "Follow") { changeInterest(follow = !item.following) })
    }
    val actionHost = if (BuildConfig.TV_BUILD) commands else card
    if (item.playId.isNotBlank()) actionHost.addView(mediaButton("Open in Theater", true) { detailScreen(item.playId) })
    val perms = discoveryPermissions
    val canRequestKind = perms == null || if (item.kind == "show") perms.shows else perms.movies
    val quotaExhausted = perms != null && perms.weekly >= 0 && perms.used >= perms.weekly
    val eligibleStatus = item.status in setOf("missing", "failed", "declined")
    if ((!detailed && item.kind == "show") || (item.kind != "show" && eligibleStatus)) {
        if (canRequestKind && !quotaExhausted) {
            actionHost.addView(mediaButton(if (item.kind == "show") "Request seasons" else "Request", true) {
                if (item.kind == "show") discoveryDetailsScreen(item, client)
                else requestDiscovery(item, client, emptyList()) { renderDiscoveryCard(card, it, client, detailed = detailed) }
            })
        } else if (detailed && eligibleStatus) {
            val reason = if (!canRequestKind) "Requests are disabled for this profile."
                else "Weekly request limit reached (${perms!!.used}/${perms.weekly})."
            ui.space(card, 6)
            card.addView(videoText(reason, 13f).apply { setTextColor(ui.muted) })
        }
    }
}

internal fun VideoScreens.requestDiscovery(item: VideoClient.Discovery, client: VideoClient, seasons: List<Int>, done: (VideoClient.Discovery) -> Unit) {
    val g = generation
    VideoScreens.pool.execute {
        val res = runCatching { client.requestTitle(item, seasons) }
        val updated = res.getOrNull()
        a.runOnUiThread {
            if (a.gone() || g != generation || !store.isCurrent(client)) return@runOnUiThread
            if (updated == null) {
                if (!handleVideoError(client, res.exceptionOrNull())) {
                    a.note(ClientErrors.discoveryRequestError(res.exceptionOrNull()))
                }
            } else {
                discoveryPermissions?.let { p ->
                    if (p.weekly >= 0) discoveryPermissions = p.copy(used = p.used + 1)
                }
                a.note("Request sent.")
                done(updated)
            }
        }
    }
}

internal fun VideoScreens.openDiscoveryDetailByKey(key: String) {
    val last = lastDiscoveryDetail
    if (last != null && "${last.first.kind}:${last.first.tmdb}" == key && store.isCurrent(last.second)) {
        discoveryDetailsScreen(last.first, last.second)
    } else {
        discoveryScreen()
    }
}

internal fun VideoScreens.discoveryDetailsScreen(item: VideoClient.Discovery, client: VideoClient) {
    val g = ++generation
    lastDiscoveryDetail = item to client
    a.arrive(if (BuildConfig.TV_BUILD) "watchDiscoverItem" else "watchDiscoverDetail:${item.kind}:${item.tmdb}")
    val body = a.screen("")
    if (!BuildConfig.TV_BUILD) a.pageHeader(body, "DISCOVER") { a.onBackPressedDispatcher.onBackPressed() }
    val host = ui.column(); body.addView(host)
    host.addView(videoText("Loading details…", 14f))
    VideoScreens.pool.execute {
        val detailRes = runCatching { client.discoveryDetail(item) }
        val detail = detailRes.getOrNull()
        val perms = discoveryPermissions ?: if (detail != null) runCatching { client.discoveryActivity().permissions }.getOrNull() else null
        a.runOnUiThread {
            if (a.gone() || g != generation || !store.isCurrent(client)) return@runOnUiThread
            if (perms != null) discoveryPermissions = perms
            host.removeAllViews()
            if (detail == null) {
                if (handleVideoError(client, detailRes.exceptionOrNull())) return@runOnUiThread
                host.addView(videoText("Could not load details.", 14f))
                ui.space(host, 10)
                val retry = mediaButton("Retry", true) { discoveryDetailsScreen(item, client) }
                host.addView(retry)
                if (BuildConfig.TV_BUILD) retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                return@runOnUiThread
            }
            val card = ui.column(); host.addView(card); renderDiscoveryCard(card, detail.card, client, detailed = true)
            if (detail.release.isNotBlank() || detail.runtime > 0) {
                ui.space(host, 12)
                host.addView(videoText(listOf(detail.release, detail.runtime.takeIf { it > 0 }?.let { "$it min" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "), 13f).apply { setTextColor(ui.muted) })
            }
            if (detail.directors.isNotEmpty()) {
                ui.space(host, 8)
                host.addView(videoText("Directors: " + detail.directors.joinToString(", "), 13f))
            }
            if (detail.cast.isNotEmpty()) {
                ui.space(host, 8)
                host.addView(videoText("Cast: " + detail.cast.joinToString(" · ") { it.name + it.role.takeIf { role -> role.isNotBlank() }?.let { role -> " ($role)" }.orEmpty() }, 13f))
            }
            if (detail.card.kind == "show") {
                ui.space(host, 18)
                host.addView(videoText("Seasons", if (BuildConfig.TV_BUILD) 19f else 20f, true))
                ui.space(host, 8)
                val available = detail.seasons.filter { !it.owned && !it.requested }
                val selected = available.filter { it.number > 0 }.map { it.number }.toMutableSet()
                detail.seasons.forEach { season ->
                    val check = android.widget.CheckBox(a).apply {
                        text = "Season ${season.number} · ${countLabel(season.episodeCount, "episode")}" + when { season.owned -> " · Owned"; season.requested -> " · Requested"; else -> "" }
                        setTextColor(ui.ink); isEnabled = !season.owned && !season.requested
                        isChecked = season.number in selected
                        minimumHeight = dp(48)
                        ui.remoteFocus(this)
                        setOnCheckedChangeListener { _, checked -> if (checked) selected.add(season.number) else selected.remove(season.number) }
                    }
                    host.addView(check)
                }
                if (available.isNotEmpty()) {
                    ui.space(host, 10)
                    val p = discoveryPermissions
                    val canShows = p == null || (p.shows && p.seasons)
                    val quotaOut = p != null && p.weekly >= 0 && p.used >= p.weekly
                    if (canShows && !quotaOut) {
                        host.addView(mediaButton("Request selected seasons", true) {
                            if (selected.isEmpty()) a.note("Select at least one season.") else requestDiscovery(detail.card, client, selected.sorted()) { discoveryDetailsScreen(it, client) }
                        })
                    } else {
                        val reason = if (!canShows) "Show requests are disabled for this profile."
                            else "Weekly request limit reached (${p!!.used}/${p.weekly})."
                        host.addView(videoText(reason, 13f).apply { setTextColor(ui.muted) })
                    }
                }
            }
            if (detail.similar.isNotEmpty()) {
                ui.space(host, 20)
                host.addView(videoText("Similar titles", if (BuildConfig.TV_BUILD) 19f else 20f, true))
                ui.space(host, 10)
                detail.similar.take(8).forEachIndexed { idx, similar ->
                    if (idx > 0) ui.space(host, 12)
                    val similarCard = ui.column(); host.addView(similarCard); renderDiscoveryCard(similarCard, similar, client)
                }
            }
        }
    }
}

internal fun VideoScreens.showDiscoveryActivityScreen(clientArg: VideoClient? = null, section: String = "fresh") {
    val client = clientArg ?: store.client(a.state) ?: return
    val g = ++generation
    a.arrive("watchDiscoverActivity:$section")
    val body = a.screen("")
    if (BuildConfig.TV_BUILD) {
        ui.space(body, 6)
        body.addView(videoText("Your activity", 26f, true))
        ui.space(body, 10)
    } else {
        a.pageHeader(body, "THEATER") { a.onBackPressedDispatcher.onBackPressed() }
        body.addView(ui.text("Your activity", 28f, true))
        ui.space(body, 10)
    }
    val tabs = ui.row()
    listOf("saved" to "My List", "fresh" to "New for You", "following" to "Following", "notifications" to "Notifications").forEach { (key, label) ->
        tabs.addView(link(label, section == key) { discoveryActivityScreen(client, key) })
    }
    body.addView(HorizontalScrollView(a).apply {
        isHorizontalScrollBarEnabled = false
        isFocusable = false
        addView(tabs)
        val selected = tabs.getChildAt(listOf("saved", "fresh", "following", "notifications").indexOf(section))
        post { selected?.let {
            scrollTo((it.left + it.right - width) / 2, 0)
            if (BuildConfig.TV_BUILD) it.requestFocus()
        } }
    })
    ui.space(body, 12)
    val host = ui.column(); body.addView(host); host.addView(videoText("Loading…", 14f))
    VideoScreens.pool.execute {
        val activityRes = runCatching { client.discoveryActivity() }
        val activity = activityRes.getOrNull()
        val localRes = if (section == "saved") runCatching { client.theaterBrowse().myList } else null
        val local = if (section == "saved") localRes?.getOrNull() else emptyList()
        a.runOnUiThread {
            if (a.gone() || g != generation || !store.isCurrent(client)) return@runOnUiThread
            if (activity != null) discoveryPermissions = activity.permissions
            host.removeAllViews()
            if (activity == null) {
                if (handleVideoError(client, activityRes.exceptionOrNull() ?: localRes?.exceptionOrNull())) return@runOnUiThread
                if (section == "saved" && !local.isNullOrEmpty()) {
                    renderPosterGrid(host, local)
                    return@runOnUiThread
                }
                host.addView(videoText("Could not load activity.", 14f))
                ui.space(host, 10)
                val retry = mediaButton("Retry", true) { discoveryActivityScreen(client, section) }
                host.addView(retry)
                if (BuildConfig.TV_BUILD) retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                return@runOnUiThread
            }
            if (section == "notifications") {
                if (activity.notifications.isEmpty()) host.addView(videoText("No notifications yet.", 14f))
                activity.notifications.forEachIndexed { idx, notification ->
                    if (idx > 0) ui.space(host, 14)
                    host.addView(videoText(notification.text, 14f, !notification.read))
                    ui.space(host, 8)
                    val card = ui.column(); host.addView(card); renderDiscoveryCard(card, notification.card, client)
                    if (!notification.read) {
                        ui.space(host, 8)
                        host.addView(mediaButton("Mark read") {
                            VideoScreens.pool.execute {
                                val res = runCatching { client.readDiscoveryNotification(notification.id) }
                                a.runOnUiThread { if (!a.gone() && g == generation && store.isCurrent(client)) {
                                    if (res.isSuccess) discoveryActivityScreen(client, section)
                                    else if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not mark notification read.")
                                } }
                            }
                        })
                    }
                }
            } else {
                val items = when (section) { "saved" -> activity.saved; "following" -> activity.following; else -> activity.fresh }
                if (!local.isNullOrEmpty()) {
                    ui.space(host, 12)
                    val grid = ui.column()
                    host.addView(grid)
                    renderPosterGrid(grid, local)
                }
                if (local == null) host.addView(videoText("Could not load saved library titles.", 14f))
                if (items.isEmpty() && local?.isEmpty() == true) {
                    if (BuildConfig.TV_BUILD && section == "saved") {
                        host.addView(videoText("Save movies and shows with + My List to find them here.", 16f))
                        ui.space(host, 12)
                        val discover = mediaButton("Discover titles", true) { tvDiscover() }
                        host.addView(discover)
                        discover.post { if (discover.isAttachedToWindow) discover.requestFocus() }
                    } else host.addView(videoText("Nothing here yet.", 14f))
                }
                items.forEachIndexed { idx, item ->
                    if (idx > 0 || !local.isNullOrEmpty()) ui.space(host, 12)
                    val card = ui.column(); host.addView(card); renderDiscoveryCard(card, item, client)
                }
            }
        }
    }
}
