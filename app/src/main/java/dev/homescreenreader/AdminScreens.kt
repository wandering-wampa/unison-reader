package dev.homescreenreader

import android.content.Context.INPUT_METHOD_SERVICE
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.button.MaterialButton

/**
 * The sign-in screen: the first thing a fresh install shows, and where Sign out and an expired token
 * return to. The household's server is filled in; Change reveals the address for another one.
 */
internal fun MainActivity.signInScreen(message: String? = null) {
    arrive("signin")
    val body = screen("", scroll = true, bars = false)
    backTarget = { if (state.standalone || db.books().isNotEmpty()) library() else finish() }
    ui.space(body, 48)
    // From 600 dp wide the mark, title and subtitle stand left and the form right, so the form is in reach without scrolling past the logo.
    val sign = ui.sideBySide(600, gap = 48, centerSide = true, stackGap = 32); val mark = ui.column(); val form = ui.column()
    sign.addView(mark); sign.addView(form); body.addView(sign)
    val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
    mark.addView(ImageView(this).apply { setImageResource(if (night) R.drawable.unison_mark_dark else R.drawable.unison_mark_light); contentDescription = "Unison" }, LinearLayout.LayoutParams(dp(64), dp(64)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    ui.space(mark, 18)
    mark.addView(ui.caption("UNISON").apply { gravity = Gravity.CENTER })
    ui.space(mark, 10)
    mark.addView(ui.text("Sign in", 34f, true).apply { gravity = Gravity.CENTER })
    ui.space(mark, 8)
    mark.addView(ui.text("Your ebooks and audiobooks, in unison.", 15f).apply { setTextColor(ui.muted); gravity = Gravity.CENTER })
    // A screen redrawn while it was showing (a theme change) brings back what was typed, once; never the password.
    val draft = signInDraft; signInDraft = null
    val address = field("Server, e.g. https://unison.example.org", initial = draft?.getOrNull(0) ?: state.serverUrl.ifBlank { DEFAULT_SERVER }).apply { inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI; visibility = View.GONE }
    // A build with no default server (and nothing saved) has no address to show: the field is open from the start.
    val noServer = address.text.isBlank()
    val changing = !noServer && draft?.getOrNull(2) == "1"
    if (noServer || changing) address.visibility = View.VISIBLE
    val serverLine = ui.row()
    val serverText = ui.text("Server · ${serverLabel(address.text.toString())}", 13f).apply { setTextColor(ui.muted) }
    serverLine.addView(serverText, LinearLayout.LayoutParams(0, -2, 1f))
    serverLine.addView(ui.button("Change", false) { address.visibility = View.VISIBLE; serverLine.visibility = View.GONE; address.requestFocus() }.apply { textSize = 13f; minHeight = dp(36) })
    if (!noServer) form.addView(serverLine)
    if (changing) serverLine.visibility = View.GONE
    form.addView(address, LinearLayout.LayoutParams(-1, -2)); ui.space(form, 12)
    val name = field("Your name", initial = draft?.getOrNull(1) ?: state.serverUser)
    val password = field("Password", password = true)
    form.addView(name, LinearLayout.LayoutParams(-1, -2)); ui.space(form, 10)
    form.addView(password, LinearLayout.LayoutParams(-1, -2)); ui.space(form, 10)
    val error = ui.text(message ?: "", 14f).apply { setTextColor(if (message != null && message.contains("expired")) ui.error else ui.muted); visibility = if (message == null) View.GONE else View.VISIBLE; setPadding(dp(4), dp(4), dp(4), dp(8)) }
    form.addView(error)
    ui.space(form, 6)
    lateinit var signIn: MaterialButton
    fun attempt() {
        val url = address.text.toString().trim(); val who = name.text.toString().trim(); val secret = password.text.toString()
        if (url.isBlank()) { error.text = "Type the server's address first, like https://unison.example.org."; error.setTextColor(ui.error); error.visibility = View.VISIBLE; address.visibility = View.VISIBLE; serverLine.visibility = View.GONE; address.requestFocus(); return }
        if (url.any { it.isWhitespace() } || runCatching { java.net.URI(ServerClient.normalize(url)).host }.getOrNull().isNullOrBlank()) { error.text = "That is not a server address. It looks like https://unison.example.org."; error.setTextColor(ui.error); error.visibility = View.VISIBLE; address.visibility = View.VISIBLE; serverLine.visibility = View.GONE; address.requestFocus(); return }
        if (who.isBlank() || secret.isBlank()) { error.text = "Your name and password are both needed."; error.setTextColor(ui.error); error.visibility = View.VISIBLE; return }
        signIn.isEnabled = false; signIn.text = "Signing in…"; error.visibility = View.GONE
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(password.windowToken, 0)
        kotlin.concurrent.thread {
            val result = runCatching { ServerClient(url, "", state.deviceId).login(who, secret, android.os.Build.MODEL) }
            runOnUiThread {
                if (gone()) return@runOnUiThread
                result.onSuccess { (token, user) ->
                    // The account on the server is the truth for shelf, places and marks. Whatever this device
                    // held for server books belonged to whoever was signed in before (a token-only connection is the
                    // built-in admin) and goes now, so nothing is mirrored into this account by mistake; the
                    // account's own shelf shows at once and each book's place comes back when it is opened.
                    // The same person signing in again (an expired sign-in, or after signing out) keeps it all: it may
                    // hold progress the phone has not been able to send yet.
                    val account = IdentityRules.accountKey(url, user.name, user.id, 0L)
                    val before = state.lastAccount.ifBlank {
                        if (state.serverUser.isNotBlank() && state.serverUrl.isNotBlank()) {
                            IdentityRules.accountKey(state.serverUrl, state.serverUser, state.activeAccountId, state.activeViewerId)
                        } else ""
                    }
                    val same = IdentityRules.isSameAccount(before, account, state.viewerSwitchInProgress)
                    identityEpoch++
                    libraryGeneration++
                    if (!same) {
                        // The service lets go of its book before anything is cleared, so nothing it does while
                        // stopping is recorded under the new account.
                        PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java))
                        state.forgetPersonalState()
                        PodcastStore.of(this).forget()
                        unlinkHouseholdLink()
                        videoScreens.store.forget()
                    }
                    state.serverUrl = url; state.serverToken = token; state.serverUser = user.name; state.serverRole = user.role
                    state.activeAccountId = user.id; state.activeViewerId = 0L; state.ownAccount = true; state.viewerSwitchInProgress = false
                    state.lastAccount = account; state.standalone = false
                    serverWorks = null; serverShelf = null; serverSeriesProgress = null; serverLists = null; shelfReconciled = false; statsLine = null; worksSeen.clear(); serverFetchedAt = 0L
                    note(if (same) "Signed in as ${user.name}." else "Signed in as ${user.name}. Your shelf and places come from the server."); launchHome()
                }.onFailure {
                    signIn.isEnabled = true; signIn.text = "Sign in"
                    val m = it.message.orEmpty()
                    error.text = when {
                        m.contains("401") -> "Wrong name or password."
                        m.contains("429") -> m.substringAfter(": ", "Too many attempts. Wait a little and try again.")
                        m.contains("Unable to resolve host") || m.contains("Failed to connect") -> "Could not reach ${ServerClient.normalize(url).removePrefix("https://")}. Check the address and your connection."
                        else -> "Could not sign in: $m"
                    }
                    error.setTextColor(ui.error); error.visibility = View.VISIBLE
                }
            }
        }
    }
    signIn = ui.button("Sign in", true) { attempt() }
    password.setOnEditorActionListener { _, _, _ -> attempt(); true }
    form.addView(signIn, LinearLayout.LayoutParams(-1, -2))
    ui.space(form, 18)
    // Without a server the default build can only show books an earlier version imported; offered when there are some.
    val deviceWord = if (BuildConfig.TV_BUILD) "this TV" else "this phone"
    if (Alignment.onDevice || db.books().isNotEmpty()) form.addView(ui.button("Use $deviceWord without a server", false) { state.standalone = true; library() }.apply { backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT); setTextColor(ui.muted); textSize = 13f }, LinearLayout.LayoutParams(-1, -2))
    ui.space(body, 24)
    body.addView(ui.caption("UnisonReader ${packageManager.getPackageInfo(packageName, 0).versionName}").apply { gravity = Gravity.CENTER })
    signInNow = { arrayOf(address.text.toString(), name.text.toString(), if (address.visibility == View.VISIBLE) "1" else "0") }
    (if (noServer) address else if (name.text.isBlank()) name else password).requestFocus()
}

/** What the library takes on this device, book by book, with audio downloads and removals. */
internal fun MainActivity.downloadsScreen() {
    arrive("downloads")
    current = null
    val body = screen("")
    pageHeader(body, "SETTINGS") { settings() }
    body.addView(ui.text("On this device", if (BuildConfig.TV_BUILD) 26f else 28f, true)); ui.space(body, 8)
    detailStatus = label("", 13f).also { it.setTextColor(ui.muted); it.visibility = View.GONE; body.addView(it) }
    val books = db.books().map { it to Server.sizeOnDevice(this, it.id) }.sortedByDescending { it.second }
    body.addView(ui.dotted("${books.size} ${if (books.size == 1) "book" else "books"} · ${sizeText(books.sumOf { it.second })}", 15f).apply { maxLines = 3 })
    ui.space(body, 6)
    body.addView(ui.text("Server books stream unless their audio is downloaded; downloaded audio plays without a connection. Removing a server book here leaves it on your server.", 13f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) })
    for ((b, size) in books) {
        val server = state.serverWork(b.id) != null
        val downloaded = !server || state.serverDownloaded(b.id)
        ui.space(body, 14)
        val row = ui.row().apply { gravity = Gravity.TOP }
        row.addView(ui.cover(b, 44, 66))
        val info = ui.column().apply { setPadding(dp(14), 0, 0, 0) }
        info.addView(ui.text(b.title, 16f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        info.addView(ui.text(listOfNotNull(sizeText(size), when { !server -> "imported here"; downloaded -> "audio downloaded"; b.tracks.isNotEmpty() -> "audio streams"; else -> null }).joinToString("  ·  "), 12f).apply { setTextColor(ui.muted) })
        ui.space(info, 8)
        val actions = ui.buttonRow(equal = false)
        if (server && b.tracks.isNotEmpty()) actions.addView(ui.button(if (downloaded) "Remove audio" else "Download audio", false) {
            if (downloaded) {
                // Its files are about to go: a player holding them stops first (the place is already saved).
                if (PlaybackService.playingBook() == b.id) { PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java)) }
                Server.removeAudio(this, b.id); note("Audio for ${b.title} streams again"); downloadsScreen()
            } else downloadAudioFor(b) { downloadsScreen() }
        }.apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0 }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actions.addView(ui.button("Remove from device", false) { removeFromDevice(b) { downloadsScreen() } }.apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0 }, LinearLayout.LayoutParams(-2, -2))
        info.addView(actions)
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        body.addView(row)
    }
    ui.space(body, 30)
}

/** Every device signed in as this person, with the way to sign one out. */
internal fun MainActivity.devicesScreen() {
    arrive("devices")
    current = null
    val body = screen("")
    pageHeader(body, "SETTINGS") { settings() }
    body.addView(ui.text("Signed-in devices", if (BuildConfig.TV_BUILD) 26f else 28f, true)); ui.space(body, 8)
    body.addView(ui.text("Each device you sign in on holds its own key. Sign one out here if it is lost or no longer yours.", 14f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) })
    val list = ui.column(); body.addView(list)
    ui.space(list, 16); list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
    val reqEpoch = identityEpoch
    val client = Server.client(state) ?: return
    kotlin.concurrent.thread {
        val result = runCatching { client.devices() }
        runOnUiThread {
            if (gone() || reqEpoch != identityEpoch || list.parent == null) return@runOnUiThread
            list.removeAllViews(); ui.space(list, 12)
            val devices = result.getOrElse { list.addView(ui.text("Could not load: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
            val mine = state.serverToken.take(8) + "…"
            val group = FigureGroup()
            for (d in devices) {
                val row = ui.labelFigures(12, group).apply { setPadding(0, dp(10), 0, dp(10)) }
                val info = ui.column()
                info.addView(ui.text(d.device.ifBlank { "Unnamed device" } + if (d.token == mine) "  (this one)" else "", 16f, true))
                info.addView(ui.dotted("Last seen ${java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(d.lastSeen)).replace(' ', '\u00A0')} · ${java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(d.lastSeen)).replace(' ', '\u00A0')}", 12f).apply { setTextColor(ui.muted); maxLines = 2 })
                row.addView(info)
                // Beside its text when both fit with 12 dp between, under it (at the text's left edge) when not; every row of the screen alike.
                row.addView(if (d.token != mine) ui.button("Sign out", false) {
                    val actionEpoch = identityEpoch
                    val c = Server.client(state) ?: return@button
                    kotlin.concurrent.thread { runCatching { c.signOutDevice(d.token) }; runOnUiThread { if (!gone() && actionEpoch == identityEpoch) devicesScreen() } }
                }.apply { textSize = 13f; minHeight = dp(40) } else View(this))
                list.addView(row)
            }
        }
    }
}

/** The household's accounts, for an admin: who there is, add someone, remove someone. */
internal fun MainActivity.usersScreen() {
    arrive("users")
    current = null
    val body = screen("")
    pageHeader(body, "SETTINGS") { settings() }
    body.addView(ui.text("People on your server", if (BuildConfig.TV_BUILD) 26f else 28f, true)); ui.space(body, 8)
    body.addView(ui.text("Each person has their own shelf, positions and finished list. Members sign in with their name and password on any device.", 14f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) })
    val list = ui.column(); body.addView(list)
    ui.space(body, 16)
    body.addView(ui.button("Add a family member", true) {
        val form = ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0) }
        val name = PlainEditText(this).apply { hint = "Name"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine() }
        val password = PlainEditText(this).apply { hint = "Password (at least eight characters)"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        form.addView(name); form.addView(password)
        UnisonDialogBuilder(this).setTitle("Add a family member").setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Add") { _, _ ->
                val who = name.text.toString().trim(); val secret = password.text.toString()
                val actionEpoch = identityEpoch
                val c = Server.client(state) ?: return@setPositiveButton
                kotlin.concurrent.thread {
                    val result = runCatching { c.createUser(who, secret) }
                    runOnUiThread {
                        if (gone() || actionEpoch != identityEpoch) return@runOnUiThread
                        result.onSuccess { note("${it.name} can sign in now"); usersScreen() }.onFailure { alert("Could not add: ${it.message}") }
                    }
                }
            }.setNegativeButton("Cancel", null).show().aboveKeyboard()
    }, LinearLayout.LayoutParams(-2, -2))
    ui.space(list, 16); list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
    val reqEpoch = identityEpoch
    val client = Server.client(state) ?: return
    kotlin.concurrent.thread {
        val result = runCatching { client.users() }
        runOnUiThread {
            if (gone() || reqEpoch != identityEpoch || list.parent == null) return@runOnUiThread
            list.removeAllViews(); ui.space(list, 12)
            val users = result.getOrElse { list.addView(ui.text("Could not load: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
            val group = FigureGroup()
            for (u in users) {
                val row = ui.labelFigures(12, group).apply { setPadding(0, dp(10), 0, dp(10)) }
                val buttons = ui.buttonRow(false, 0, 6)
                val info = ui.column()
                info.addView(ui.text(u.name + if (u.name.equals(state.serverUser, true)) "  (you)" else "", 17f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                info.addView(ui.text(if (u.role == "admin") "Admin" else "Member", 12f).apply { setTextColor(ui.muted) })
                // The name is never cut while there is room: the buttons sit beside it (12 dp between) when both fit, else under it.
                row.addView(info); row.addView(buttons)
                // Someone who forgot their password gets a new one from an admin; your own is changed in Settings, with the current one.
                if (!u.name.equals(state.serverUser, true)) buttons.addView(ui.button("Set password", false) {
                    val secret = PlainEditText(this).apply { hint = "New password (at least eight characters)"; setTextColor(ui.ink); setHintTextColor(ui.muted); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
                    val box = ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0); addView(secret) }
                    UnisonDialogBuilder(this).setTitle("New password for ${u.name}").setMessage("This signs ${u.name} out on every device. They sign in again with the new password.").setView(box)
                        .setPositiveButton("Set") { _, _ ->
                            val typed = secret.text.toString()
                            if (typed.length < 8) note("Eight characters at least")
                            else onServer({ it.setUserPassword(u.id, typed) }) { note("Password set for ${u.name}") }
                        }.setNegativeButton("Cancel", null).show().aboveKeyboard()
                }.apply { textSize = 13f; minHeight = dp(40); contentDescription = "Set password for ${u.name}" })
                if (u.id != 1L && !u.name.equals(state.serverUser, true)) buttons.addView(ui.button("Remove", false) {
                    UnisonDialogBuilder(this).setTitle("Remove ${u.name}?").setMessage("Their shelf, positions and finished list on the server go with them.")
                        .setPositiveButton("Remove") { _, _ ->
                            val actionEpoch = identityEpoch
                            val c = Server.client(state) ?: return@setPositiveButton
                            kotlin.concurrent.thread { runCatching { c.deleteUser(u.id) }; runOnUiThread { if (!gone() && actionEpoch == identityEpoch) usersScreen() } }
                        }
                        .setNegativeButton("Cancel", null).show()
                }.apply { textSize = 13f; minHeight = dp(40) })
                list.addView(row)
            }
        }
    }
}
