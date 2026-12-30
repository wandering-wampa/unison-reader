package dev.homescreenreader

import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal fun MainActivity.settings() {
    arrive("settings")
    current = null
    val body = screen("")
    onSettings = true
    pageHeader(body, "UNISON") { if (BuildConfig.TV_BUILD) onBackPressedDispatcher.onBackPressed() else library() }
    body.addView(ui.text("Settings", if (BuildConfig.TV_BUILD) 27f else 34f, true)); ui.space(body, if (BuildConfig.TV_BUILD) 12 else 14)

    class SearchEntry(val view: View, val keywords: String, val valueView: TextView? = null)
    class SearchSection(val captionView: View?, val spacerView: View?, val groupView: LinearLayout, val entries: MutableList<SearchEntry> = mutableListOf())
    val searchSections = mutableListOf<SearchSection>()
    var activeSection: SearchSection? = null
    val emptySearch = ui.text("", 14f).apply {
        setTextColor(ui.muted)
        visibility = View.GONE
        setPadding(0, dp(16), 0, dp(8))
    }

    fun applySettingsFilter(raw: String) {
        val terms = raw.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var totalVisible = 0
        for (sec in searchSections) {
            var visibleInGroup = 0
            for (entry in sec.entries) {
                val hay = (entry.keywords + " " + (entry.valueView?.text?.toString().orEmpty())).lowercase()
                val show = terms.isEmpty() || terms.all { hay.contains(it) }
                entry.view.visibility = if (show) View.VISIBLE else View.GONE
                if (show) {
                    visibleInGroup++
                    totalVisible++
                }
            }
            // Show only the divider immediately before each visible row after the first (N visible rows -> N-1 dividers).
            var seenVisibleRow = false
            for (i in 0 until sec.groupView.childCount) {
                val child = sec.groupView.getChildAt(i)
                if (child.tag == "settings-divider") {
                    child.visibility = View.GONE
                } else if (child.visibility == View.VISIBLE) {
                    if (seenVisibleRow && i > 0) {
                        val prev = sec.groupView.getChildAt(i - 1)
                        if (prev.tag == "settings-divider") prev.visibility = View.VISIBLE
                    }
                    seenVisibleRow = true
                }
            }
            val groupVis = if (visibleInGroup > 0) View.VISIBLE else View.GONE
            sec.captionView?.visibility = groupVis
            sec.spacerView?.visibility = groupVis
            sec.groupView.visibility = groupVis
        }
        emptySearch.text = if (terms.isNotEmpty() && totalVisible == 0) "No settings match “${raw.trim()}”." else ""
        emptySearch.visibility = if (terms.isNotEmpty() && totalVisible == 0) View.VISIBLE else View.GONE
    }

    val searchBox = PlainEditText(this).apply {
        hint = "Search settings"
        setTextColor(ui.ink)
        setHintTextColor(ui.muted)
        textSize = 14f
        setSingleLine()
        minHeight = dp(48)
        background = ui.cardBg(ui.surface, ui.cardRadiusDp, maxOf(1, ui.cardStrokeDp))
        setPadding(dp(16), dp(12), dp(16), dp(12))
        contentDescription = "Search settings"
        if (isTvUiMode) {
            showSoftInputOnFocus = false
            setOnClickListener {
                requestFocus()
                (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
            ui.remoteFocus(this)
        }
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { applySettingsFilter(s?.toString().orEmpty()) }
        })
    }
    body.addView(searchBox, LinearLayout.LayoutParams(-1, -2))
    ui.space(body, if (BuildConfig.TV_BUILD) 12 else 14)
    body.addView(emptySearch)

    fun startGroup(caption: String?): LinearLayout {
        val beforeCount = body.childCount
        val group = settingsGroup(body, caption)
        val added = body.childCount - beforeCount
        val spacerView = if (caption != null && added >= 3) body.getChildAt(beforeCount) else null
        val captionView = if (caption != null && added >= 3) body.getChildAt(beforeCount + 1) else null
        activeSection = SearchSection(captionView, spacerView, group).also { searchSections.add(it) }
        return group
    }

    fun addRow(group: LinearLayout, icon: String, title: String, value: String?, extraKeywords: String = "", action: () -> Unit): TextView {
        val line = settingsRow(group, icon, title, value, action)
        val rowView = group.getChildAt(group.childCount - 1)
        activeSection?.entries?.add(SearchEntry(rowView, "$title ${value.orEmpty()} $extraKeywords", line))
        return line
    }

    val hasViewingCard = BuildConfig.TV_BUILD && videoScreens.store.available(state)
    if (hasViewingCard) {
        val viewing = startGroup(null)
        addRow(viewing, "sliders", "Viewing preferences", "Subtitles, audio, quality and home rows", "playback hdr sdr captions autoplay intro recap spoiler blur genres") {
            videoScreens.tvPreferences()
        }
        viewing.post { viewing.getChildAt(0)?.requestFocus() }
    }
    val signedIn = state.serverToken.isNotBlank()
    val ownAccount = state.ownAccount
    val host = ServerClient.normalize(state.serverUrl).removePrefix("https://").removePrefix("http://")
    val settingsEpoch = identityEpoch

    // Who is signed in, and where.
    if (signedIn) {
        val accountSpacer = if (hasViewingCard) {
            ui.space(body, 12)
            body.getChildAt(body.childCount - 1)
        } else null
        val card = startGroup(null)
        if (accountSpacer != null) {
            searchSections[searchSections.lastIndex] = SearchSection(null, accountSpacer, card)
            activeSection = searchSections.last()
        }
        val r = ui.row().apply { setPadding(dp(16), dp(14), dp(16), dp(14)) }
        val who = state.serverUser.ifBlank { "Server token" }
        r.addView(TextView(this).apply {
            text = who.take(1).uppercase(); gravity = Gravity.CENTER; textSize = 17f; setTextColor(ui.onAccent)
            background = ui.shape(ui.accent, 999)
        }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
        val names = ui.column()
        names.addView(ui.text(who, 17f))
        names.addView(ui.text((if (ownAccount && (state.serverRole == "admin" || state.serverUser.isBlank())) "Admin  ·  " else "") + host, 13f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        names.getChildAt(0).let { (it as TextView).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END } }
        r.addView(names, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
        if (ownAccount) {
            r.contentDescription = "Signed in as $who on $host. Opens your signed-in devices"
            // The card is the account: a tap shows where it is signed in (switching accounts and signing out have their own rows).
            r.background = selectable(); r.isClickable = true; r.setOnClickListener { devicesScreen() }
            if (BuildConfig.TV_BUILD) ui.remoteFocus(r)
            r.addView(ImageView(this).apply { setImageDrawable(BookishIcon("chevron", ui.muted)) }, LinearLayout.LayoutParams(dp(18), dp(18)))
        } else {
            r.contentDescription = "Signed in as $who on $host"
        }
        card.addView(r)
        activeSection?.entries?.add(SearchEntry(r, "account profile signed in $who $host" + if (ownAccount) " devices" else ""))
    }

    val themes = listOf("system" to (if (BuildConfig.TV_BUILD) "Match TV" else "Match phone"), "light" to "Light", "dark" to "Dark")
    val looks = listOf("paper" to "Paper", "white" to "White", "night" to "Dusk", "black" to "Black", "system" to "Matches the app")
    val faces = listOf("literata" to "Literata", "serif" to "Classic", "sans" to "Sans", "publisher" to "Original type")
    startGroup("APPEARANCE").apply {
        addRow(this, "sliders", "App style", ReadingState.uiThemeLabel(state.uiTheme), "theme layout default stage index deck kinetic atmos lounge color mode") { styleScreen() }
        // Fire TV stays locked to dark ink so dialogs, spinners, and cards never clash with light cream chrome.
        if (!BuildConfig.TV_BUILD) addRow(this, "moon", "Theme", themes.first { it.first == state.appTheme }.second, "dark light system color mode night appearance") {
            choose(themes.map { it.second }) {
                state.appTheme = themes[it].first
                state.appearanceOwed = true
                ReaderApplication.applyTheme(state.appTheme)
                kotlin.concurrent.thread { Server.pushAppearance(this@settings) }
                settings()
            }
        }
        addRow(this, "book", "Reading appearance", listOfNotNull(looks.firstOrNull { it.first == state.theme }?.second, faces.firstOrNull { it.first == state.typeface }?.second, "${state.font} pt").joinToString("  ·  "), "ebook reader font size typeface paper white dusk black literata serif sans") { readingOptions { settings() } }
    }

    val deviceWord = if (BuildConfig.TV_BUILD) "this TV" else "this phone"
    startGroup("YOUR READING").apply {
        if (signedIn) {
            val week = addRow(this, "chart", "Reading and listening", statsLine?.replace('\u00A0', ' ')?.removePrefix("This week  ·  ") ?: "This week, streaks and time of day", "stats statistics streak time history year") { statsScreen() }
            if (statsLine == null) kotlin.concurrent.thread {
                val client = Server.client(state) ?: return@thread
                val text = runCatching {
                    val r = client.stats(); val w = r.getJSONObject("week")
                    "${clockish(w.getLong("listenMs"))} listening  ·  ${clockish(w.getLong("readMs"))} reading" + (if (r.optInt("streak") > 0) "  ·  ${r.optInt("streak")}-day streak" else "")
                }.getOrNull() ?: return@thread
                runOnUiThread { if (!gone() && settingsEpoch == identityEpoch && week.isAttachedToWindow) week.text = text }
            }
        }
        val device = addRow(this, "phone", "On this device", "Counting…", "downloads offline storage audio books remove space") { downloadsScreen() }
        kotlin.concurrent.thread {
            val books = db.books(); val bytes = books.sumOf { Server.sizeOnDevice(this@settings, it.id) }
            runOnUiThread { device.text = "${books.size} ${if (books.size == 1) "book" else "books"}  ·  ${sizeText(bytes)}" }
        }
        ComicKeep.kept().let { k -> if (comicScreens.enabled || k.isNotEmpty()) addRow(this, "book", "Comics on $deviceWord", "${k.size} ${if (k.size == 1) "issue" else "issues"}  ·  ${ComicKeep.mb(k.sumOf { it.bytes })}", "offline comics downloads storage remove") { comicScreens.keptScreen() } }
        if (Alignment.onDevice) addRow(this, "folder", "Library folder", if (state.tree.isBlank()) "Private app storage" else Uri.decode(state.tree).substringAfterLast(':').substringAfterLast('/').ifBlank { "Chosen folder" }, "storage import directory files") {
            UnisonDialogBuilder(this@settings).setTitle("Library folder")
                .setMessage("Where new imports are kept. Books already imported stay where they are. Text positions and alignment are kept privately on this device either way.")
                .setPositiveButton("Choose a folder") { _, _ ->
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 2)
                }
                .setNeutralButton("Use private storage") { _, _ -> state.tree = ""; settings() }
                .setNegativeButton("Cancel", null).show()
        }
    }

    startGroup("SERVER").apply {
        if (!signedIn) addRow(this, "server", "Sign in to UnisonServer", "Your server's library, places and shelf on $deviceWord", "login connect account") { signInScreen() }
        else {
            if (ownAccount) {
                val devices = addRow(this, "devices", "Signed-in devices", "Devices using your account", "sessions tokens revoke sign out") { devicesScreen() }
                kotlin.concurrent.thread {
                    val client = Server.client(state) ?: return@thread
                    val n = runCatching { client.devices().size }.getOrNull() ?: return@thread
                    runOnUiThread { if (!gone() && settingsEpoch == identityEpoch && devices.isAttachedToWindow) devices.text = "$n ${if (n == 1) "device" else "devices"}" }
                }
            }
            if (ownAccount && (state.serverRole == "admin" || state.serverUser.isBlank())) addRow(this, "people", "People on your server", "Accounts, roles and passwords", "users household admin family members") { usersScreen() }
            if (ownAccount && state.serverUser.isNotBlank()) addRow(this, "lock", "Change password", null, "password security credentials") {
                val form = ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
                val p0 = PlainEditText(this@settings).apply { hint = "Current password"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
                val p1 = PlainEditText(this@settings).apply { hint = "New password (at least eight characters)"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
                val p2 = PlainEditText(this@settings).apply { hint = "Again"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
                form.addView(p0); form.addView(p1); form.addView(p2)
                UnisonDialogBuilder(this@settings).setTitle("Change password").setView(ScrollView(this@settings).apply { addView(form) })
                    .setPositiveButton("Change") { _, _ ->
                        if (p0.text.isEmpty()) { alert("Your current password is needed too."); return@setPositiveButton }
                        if (p1.text.toString() != p2.text.toString()) { alert("The two new entries differ."); return@setPositiveButton }
                        val reqEpoch = identityEpoch
                        val client = Server.client(state) ?: return@setPositiveButton
                        val cur = p0.text.toString(); val next = p1.text.toString()
                        kotlin.concurrent.thread {
                            val r = runCatching { client.changePassword(cur, next) }
                            runOnUiThread {
                                if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                                r.onSuccess { note("Password changed") }.onFailure { alert(ClientErrors.passwordChangeError(it)) }
                            }
                        }
                    }.setNegativeButton("Cancel", null).show().aboveKeyboard()
            }
            addRow(this, "swap", "Sign in as someone else", host, "switch account user login") { signInScreen() }
        }
    }

    startGroup("ABOUT").apply {
        addRow(this, "doc", "Libraries and licenses", null, "open source legal credits version") {
            val files = assets.list("licenses").orEmpty().sorted()
            choose(files) { index -> alert(assets.open("licenses/${files[index]}").bufferedReader().use { it.readText() }) }
        }
    }

    // Signing out stands apart at the end, and asks first.
    if (signedIn) {
        ui.space(body, 10)
        val outSpacer = body.getChildAt(body.childCount - 1)
        val out = startGroup(null)
        val signOutView = ui.text("Sign out", 16f).apply {
            gravity = Gravity.CENTER; setTextColor(ui.error); setPadding(dp(16), dp(16), dp(16), dp(16)); minHeight = dp(52)
            background = selectable(); isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Sign out of $host"
            setOnClickListener {
                UnisonDialogBuilder(this@settings).setTitle("Sign out of $host?")
                    .setMessage("This device stops syncing your shelf and places until you sign in again.")
                    .setPositiveButton("Sign out") { _, _ ->
                        identityEpoch++
                        libraryGeneration++
                        val client = Server.client(state); val mine = state.serverToken.take(8)
                        kotlin.concurrent.thread { runCatching { client?.signOutDevice(mine) } }
                        PlaybackService.forget(); stopService(Intent(this@settings, PlaybackService::class.java))
                        state.serverToken = ""; state.serverUser = ""; state.serverRole = ""; state.activeAccountId = 0L; state.activeViewerId = 0L; state.ownAccount = true; state.viewerSwitchInProgress = false; state.standalone = false
                        state.clearContinueAnswer()
                        serverWorks = null; serverShelf = null; serverSeriesProgress = null; serverLists = null; shelfReconciled = false; statsLine = null; worksSeen.clear(); serverFetchedAt = 0L
                        Comics.forget(this@settings)
                        ComicKeep.cancelAll()
                        PodcastStore.of(this@settings).forget()
                        unlinkHouseholdLink()
                        videoScreens.store.forget()
                        signInScreen("Signed out.")
                    }.setNegativeButton("Cancel", null).show()
            }
        }
        out.addView(signOutView, LinearLayout.LayoutParams(-1, -2))
        searchSections[searchSections.lastIndex] = SearchSection(null, outSpacer, out, mutableListOf(SearchEntry(signOutView, "sign out logout disconnect account $host")))
    }
    ui.space(body, 18)
    body.addView(ui.caption("UnisonReader ${packageManager.getPackageInfo(packageName, 0).versionName}").apply { gravity = Gravity.CENTER })
    ui.space(body, 12)
}

internal fun MainActivity.selectable(): android.graphics.drawable.Drawable? {
    val attrs = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
    return attrs.getDrawable(0).also { attrs.recycle() }
}

/** Visual theme & layout picker synced per user across Android and Web. */
internal fun MainActivity.styleScreen() {
    arrive("style")
    current = null
    val body = screen("")
    pageHeader(body, "SETTINGS") { settings() }
    body.addView(ui.text("App style", 32f, true))
    ui.space(body, 4)
    body.addView(ui.text("Synced across your devices for this account.", 13f).apply { setTextColor(ui.muted) })
    ui.space(body, 14)

    if (!BuildConfig.TV_BUILD) {
        val colorModes = listOf("system" to "Match phone", "light" to "Light", "dark" to "Dark")
        body.addView(ui.caption("COLOR MODE"))
        ui.space(body, 8)
        val modeRow = ui.buttonRow(equal = true)
        colorModes.forEach { (key, label) ->
            val on = state.appTheme == key
            modeRow.addView(ui.button(label, primary = on) {
                if (state.appTheme != key) {
                    state.appTheme = key
                    state.appearanceOwed = true
                    ReaderApplication.applyTheme(key)
                    kotlin.concurrent.thread { Server.pushAppearance(this@styleScreen) }
                    styleScreen()
                }
            }.apply { textSize = 12f; setPadding(dp(8), 0, dp(8), 0) })
        }
        body.addView(modeRow)
        ui.space(body, 18)
    }

    body.addView(ui.caption("THEME & LAYOUT"))
    ui.space(body, 8)

    data class Option(val id: String, val name: String, val sub: String, val bgHex: String, val accHex: String)
    val options = listOf(
        Option("default", "Default", "Warm Reading Room & Night Room", "#FBF6EA", "#064D73"),
        Option("stage", "Stage", "Full-bleed cinema hero & landscape rails", "#070709", "#E8B954"),
        Option("index", "Index", "Editorial broadsheet, hairlines & contact sheet", "#F7F5EF", "#CF3721"),
        Option("deck", "Deck", "Soft modular tiles & poster shelves", "#ECEAE4", "#2A6B53"),
        Option("kinetic", "Kinetic", "Broadcast hardware decks & monospace specs", "#101012", "#FF5B29"),
        Option("atmos", "Atmos", "Spatial frosted glass & peek carousel", "#090D18", "#38BDF8"),
        Option("lounge", "Lounge", "Screening room pair & curved marquee sheet", "#0E0A0C", "#E04E5F"),
    )

    options.forEachIndexed { idx, opt ->
        if (idx > 0) ui.space(body, 8)
        val active = state.uiTheme == opt.id
        val card = ui.row().apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(ui.surface)
                cornerRadius = dp(ui.cardRadiusDp).toFloat()
                setStroke(dp(if (active) 2 else maxOf(1, ui.cardStrokeDp)), if (active) ui.accent else ui.line)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(64)
            isClickable = true
            isFocusable = true
            ui.remoteFocus(this)
            isSelected = active
            contentDescription = "${opt.name}: ${opt.sub}" + if (active) ", selected" else ""
            setOnClickListener {
                if (state.uiTheme != opt.id) {
                    state.uiTheme = opt.id
                    state.appearanceOwed = true
                    refreshUi()
                    kotlin.concurrent.thread { Server.pushAppearance(this@styleScreen) }
                    styleScreen()
                }
            }
        }
        val swatch = FrameLayout(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor(opt.bgHex))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), ui.line)
            }
        }
        swatch.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor(opt.accHex))
                cornerRadius = dp(3).toFloat()
            }
        }, FrameLayout.LayoutParams(dp(26), dp(7), Gravity.TOP or Gravity.START).apply { setMargins(dp(6), dp(6), 0, 0) })
        swatch.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x38888888)
                cornerRadius = dp(3).toFloat()
            }
        }, FrameLayout.LayoutParams(dp(34), dp(12), Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(6), 0, 0, dp(6)) })
        card.addView(swatch, LinearLayout.LayoutParams(dp(46), dp(36)).apply { marginEnd = dp(12) })

        val words = ui.column()
        words.addView(ui.text(opt.name, 16f, literary = true))
        words.addView(ui.text(opt.sub, 12f).apply { setTextColor(ui.muted); maxLines = 2 })
        card.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        if (active) {
            card.addView(ImageView(this).apply { setImageDrawable(BookishIcon("check", ui.accent)) }, LinearLayout.LayoutParams(dp(20), dp(20)))
        }
        body.addView(card, LinearLayout.LayoutParams(-1, -2))
    }
    ui.space(body, 20)
}

/** A rounded block of settings under a small capitals caption, in the style of the shelf's sections. */
internal fun MainActivity.settingsGroup(body: LinearLayout, caption: String?): LinearLayout {
    if (caption != null) {
        ui.space(body, 20)
        body.addView(ui.caption(caption).apply { setPadding(dp(6), 0, 0, dp(8)) })
    }
    val group = ui.column().apply {
        background = ui.cardBg(ui.surface, if (ui.style == "default") 20 else ui.cardRadiusDp, if (ui.style == "default" || ui.style == "deck") 0 else ui.cardStrokeDp)
        clipToOutline = true
    }
    body.addView(group, LinearLayout.LayoutParams(-1, -2))
    return group
}

/** One setting: icon, name, its current value beneath, and a chevron. Returns the value line, to fill in later. */
internal fun MainActivity.settingsRow(group: LinearLayout, icon: String, title: String, value: String?, action: () -> Unit): TextView {
    if (group.childCount > 0) group.addView(View(this).apply { tag = "settings-divider"; setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(56) })
    val r = ui.row().apply { setPadding(dp(16), dp(13), dp(12), dp(13)); minimumHeight = dp(60); background = selectable(); isClickable = true }
    r.addView(android.widget.ImageView(this).apply { setImageDrawable(BookishIcon(icon, ui.accent)) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
    val words = ui.column()
    words.addView(ui.text(title, 16f))
    val line = ui.dotted(value ?: "", 13f).apply { setTextColor(ui.muted); visibility = if (value == null) View.GONE else View.VISIBLE }
    words.addView(line)
    r.addView(words, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
    r.addView(android.widget.ImageView(this).apply { setImageDrawable(BookishIcon("chevron", ui.muted)) }, LinearLayout.LayoutParams(dp(18), dp(18)))
    if (BuildConfig.TV_BUILD) ui.remoteFocus(r)
    r.contentDescription = if (value == null) title else "$title, $value"
    r.setOnClickListener { action() }
    line.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: android.text.Editable?) { r.contentDescription = "$title, ${e.toString().replace('\n', ' ')}" }
    })
    group.addView(r, LinearLayout.LayoutParams(-1, -2))
    return line
}
