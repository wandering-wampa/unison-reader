package dev.homescreenreader

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Theater screens on Android phone and tablet: Continue Watching, recent and pinned titles, movies, TV shows, collections
 * and Title Detail (with full-bleed backdrop dissolve, version picker and spoiler-safe episode blur).
 *
 * Strictly separated from Library mode: nothing Watch-related renders on Library Home and nothing
 * Library-related renders on Watch screens.
 */
class VideoScreens(internal val a: MainActivity) {
    val store: VideoStore = VideoStore.of(a)
    val enabled: Boolean get() = store.enabled

    internal val ui get() = a.ui
    internal fun dp(n: Int) = a.dp(n)
    @Volatile internal var generation = 0
    private var movieFilter = "all" // "all" | "unwatched" | "recent"
    private var showFilter = "all" // "all" | "unwatched" | "recent"
    private var movieQuery = ""
    private var showQuery = ""
    internal var discoveryKind = "all"
    internal var discoveryRow = "trending"
    internal var discoveryQuery = ""
    internal var discoveryYear = ""
    internal var discoveryGenre = ""
    internal var discoveryMinScore = 0.0
    internal var discoveryHideOwned = true
    internal var discoveryClient: VideoClient? = null
    internal var discoveryPermissions: VideoClient.DiscoveryPermissions? = null
    private val handler = Handler(Looper.getMainLooper())
    private val revealedEpisodes = HashSet<String>()

    /** Central handler for Theater 401 (revokes paired household-link and falls back) and 403 "Choose a user first". */
    internal fun handleVideoError(client: VideoClient, error: Throwable?): Boolean {
        if (ClientErrors.isUnauthorized(error)) {
            if (store.handleUnauthorized(a.state, client)) {
                discoveryClient = null
                discoveryPermissions = null
                a.note(if (BuildConfig.TV_BUILD) "Theater session expired. Sign in again." else "Reconnecting Theater…")
                watchHomeScreen()
                return true
            }
        }
        if (ClientErrors.isChooseViewerRequired(error)) {
            forgetNavigation()
            store.clearProfile(client)
            discoveryClient = null
            discoveryPermissions = null
            a.note("Choose a user first.")
            watchHomeScreen()
            return true
        }
        return false
    }

    internal companion object {
        val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "video-catalog").apply { isDaemon = true } }
        val discoveryPool = Executors.newSingleThreadExecutor { r -> Thread(r, "discovery-shelves").apply { isDaemon=true } }
        val artPool = Executors.newFixedThreadPool(3) { r -> Thread(r, "video-art").apply { isDaemon = true } }
    }

    fun isWatchRoute(route: String): Boolean {
        val head = route.substringBefore(':')
        return head in setOf("watchHome", "watchRecent", "watchDiscover", "watchDiscoverItem", "watchDiscoverDetail", "watchDiscoverActivity", "watchRequests", "watchMovies", "watchTv", "watchCollections", "watchCollection", "watchDetail", "watchStats")
    }

    // Navigation rebuilds the masthead synchronously. Carry the visible thumb position
    // into that one replacement, including when a second tap reverses an unfinished slide.
    private var switchFrom: Float? = null

    fun modeSwitch(inWatch: Boolean): View = LibraryModeSwitch(ui, inWatch, switchFrom) { position ->
        switchFrom = position
        try {
            if (inWatch) a.goHome() else watchHomeScreen()
        } finally {
            switchFrom = null
        }
    }

    internal fun contentDp(): Float {
        val m = a.resources.displayMetrics
        val side = ViewCompat.getRootWindowInsets(a.window.decorView)
            ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            ?.let { it.left + it.right } ?: 0
        return (m.widthPixels - side) / m.density - (if (a.isTvUiMode) TvStyle.inset * 2 else 48)
    }

    private val fontScale: Float get() = a.resources.configuration.fontScale.coerceAtLeast(1f)

    private fun columns(widthPx: Int = 0): Int {
        val minPoster = if (a.isTvUiMode) 145f else (112 * fontScale).coerceAtMost(150f)
        val widthDp = if (widthPx > 0) widthPx / a.resources.displayMetrics.density else contentDp()
        return ((widthDp + 12) / (minPoster + 12)).toInt().coerceIn(1, if (a.isTvUiMode) 7 else 12)
    }

    // Measure both labels at their natural widths and stack them if they collide.
    internal fun headingWithAction(title: View, action: View): android.view.ViewGroup {
        if (BuildConfig.TV_BUILD) return ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(action, LinearLayout.LayoutParams(-2, dp(TvStyle.controlHeight)))
        }
        return ui.buttonRow(false).apply {
            addView(title)
            addView(action)
        }
    }

    // Keep the reader's chosen colors but reserve its book typeface for reading.
    internal fun videoText(value: String, size: Float = 16f, strong: Boolean = false) =
        ui.text(value, if (BuildConfig.TV_BUILD) size.coerceAtLeast(14f) else size).apply {
            if (strong) {
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                setTextColor(ui.heading)
            }
        }

    internal fun controlStrip(parent: LinearLayout, controls: LinearLayout) {
        parent.addView(HorizontalScrollView(a).apply {
            isHorizontalScrollBarEnabled = false
            addView(controls)
        }, LinearLayout.LayoutParams(-1, -2))
    }

    internal fun mediaButton(value:String, primary:Boolean=false, action:()->Unit) =
        ui.button(value, primary, action).apply {
            if (BuildConfig.TV_BUILD) {
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                minimumWidth = dp(86)
                minimumHeight = dp(TvStyle.controlHeight)
                minHeight = dp(TvStyle.controlHeight)
                insetTop = 0
                insetBottom = 0
                textSize = TvStyle.label
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                cornerRadius = dp(TvStyle.radius)
                strokeWidth = 0
                backgroundTintList = ColorStateList.valueOf(if (primary) 0xFFF5F9FA.toInt() else TvStyle.secondary)
                setTextColor(if (primary) 0xFF09121B.toInt() else android.graphics.Color.WHITE)
            }
        }

    internal fun EditText.tvSearch() {
        showSoftInputOnFocus = false
        setOnClickListener {
            requestFocus()
            (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
        textSize = TvStyle.label
        minHeight = dp(TvStyle.controlHeight)
        setPadding(dp(16),0,dp(16),0)
        background = ui.shape(0xFF1D2937.toInt(),9)
        ui.remoteFocus(this)
    }

    internal fun link(label: String, active: Boolean = false, action: () -> Unit) =
        videoText(label, 13f, true).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(9), 0, dp(9), 0)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (active) ui.accent else ui.muted)
            isSelected = active
            if (active) background = android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(ui.accent)
            )).apply {
                setLayerGravity(0, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                setLayerHeight(0, dp(2))
            }
            if (BuildConfig.TV_BUILD) {
                textSize = TvStyle.label
                minWidth = dp(68)
                minHeight = dp(TvStyle.controlHeight)
                setPadding(dp(14),0,dp(14),0)
                background = ui.shape(if (active) 0xFF23404E.toInt() else 0xFF182331.toInt(),9)
                setTextColor(if (active) 0xFF78ECE0.toInt() else 0xFFE3EBF4.toInt())
                layoutParams = LinearLayout.LayoutParams(-2,-2).apply { marginEnd=dp(8) }
            }
            isFocusable = true
            setOnClickListener { action() }
            ui.remoteFocus(this)
        }

    private val rowPositions = mutableMapOf<String, TheaterPosition>()
    private var homeOwner: Pair<String, String>? = null
    private var homeOrigin: String? = null
    private var episodeOrigin: String? = null
    private var returningEpisode: String? = null
    private var returningSeason: Int? = null
    private val lastEpisodes = mutableMapOf<Pair<String, Int>, String>()
    private val lastSeasons = mutableMapOf<String, Int>()
    private fun forgetNavigation() {
        rowPositions.clear()
        lastEpisodes.clear()
        lastSeasons.clear()
        homeOrigin = null
        episodeOrigin = null
        returningEpisode = null
        returningSeason = null
        returnTile = null
        returnRoute = null
    }

    private var returnTile:String?=null
    private var returnRoute: String? = null
    private fun tvTile(v:View,id:String,label:String) {
        if(!BuildConfig.TV_BUILD) return
        v.tag="title:$id"
        v.contentDescription=label
        if (returnTile==id) {
            returnTile=null
            v.post { if(v.isAttachedToWindow) v.requestFocus() }
        }
    }
    private fun remoteTarget(view: View) = ui.remoteFocus(view)

    private fun overlay(name: String, label: String, action: () -> Unit) =
        ui.icon(name, label, android.graphics.Color.WHITE, action).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xD011202C.toInt())
                setStroke(dp(1),0x44FFFFFF)
            }
        }

    internal fun cardShape(radiusDp: Int = ui.cardRadiusDp): GradientDrawable {
        val r = if (ui.style == "default") radiusDp else ui.cardRadiusDp
        return ui.cardBg(ui.surface, r, if (ui.style == "default") 1 else ui.cardStrokeDp)
    }

    internal fun artView(artPath: String?, wDp: Int, hDp: Int, radiusDp: Int, placeholderTitle: String, blur: Boolean = false, borderless: Boolean = false, fallback: String? = null): FrameLayout {
        val g = generation
        val effRadius = if (ui.style == "default") radiusDp else if (radiusDp == 0) 0 else minOf(radiusDp, ui.posterRadiusDp)
        val drawBorder = !borderless && ui.style !in setOf("stage", "deck", "lounge")
        val box = FrameLayout(a).apply {
            background = GradientDrawable().apply {
                setColor(ui.surfaceHigh)
                cornerRadius = dp(effRadius).toFloat()
                if (drawBorder) setStroke(dp(if (ui.style == "kinetic") 2 else 1), ui.line)
            }
            clipToOutline = true
        }
        val ph = ui.coverTitle(if (blur && Build.VERSION.SDK_INT < 31) "Preview hidden" else placeholderTitle, if (wDp >= 90) 13f else 11f, 8, 8, 3)
        box.addView(ph, FrameLayout.LayoutParams(-1, -1))
        val paths = listOfNotNull(artPath, fallback).filter { it.isNotBlank() }.distinct()
        if (paths.isNotEmpty() && !(blur && Build.VERSION.SDK_INT < 31)) {
            val img = ImageView(a).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (blur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRenderEffect(RenderEffect.createBlurEffect(18f, 18f, Shader.TileMode.CLAMP))
                }
            }
            val px = dp(wDp).coerceAtLeast(160)
            box.visibleArtwork(artPool, {
                paths.firstNotNullOfOrNull { if (g == generation) store.loadArtBitmap(a.state, it, px) else null }
            }) { bmp ->
                if (g == generation && !a.gone()) {
                    img.setImageBitmap(bmp)
                    box.removeView(ph)
                    box.addView(img, 0, FrameLayout.LayoutParams(-1, -1))
                }
            }
        }
        return box
    }

    internal fun progressStrip(percent: Int): ProgressBar =
        ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = percent.coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.line)
        }

    // ---- Theater Home

    private fun switchViewer(client: VideoClient, id: Long, pin: String = "", remember: Boolean = false) {
        if (!store.isCurrent(client)) return
        val g = ++generation
        discoveryClient = null
        discoveryPermissions = null
        forgetNavigation()
        revealedEpisodes.clear()
        movieQuery = ""
        showQuery = ""
        movieFilter = "all"
        showFilter = "all"
        discoveryKind = "all"
        discoveryRow = "trending"
        discoveryYear = ""
        discoveryGenre = ""
        discoveryMinScore = 0.0
        discoveryHideOwned = true
        watchNowOnly = false
        a.screen("", scroll = true, bars = true).addView(videoText("Switching user…", 14f))
        val sharedToken = client.token == a.state.serverToken
        if (sharedToken) {
            PlaybackService.forget()
            a.stopService(Intent(a, PlaybackService::class.java))
        }
        pool.execute {
            if (sharedToken) {
                // Flush pending Reader work under the previous viewer before changing who owns this shared token.
                runCatching { Server.settle(a) }
                // Mark switch-in-progress and wipe previous viewer's personal state BEFORE selectViewer commits on the server
                // so neither concurrent threads nor a process kill can leak Viewer A's state into Viewer B's account.
                a.prepareSharedViewerSwitch()
            }
            val selectResult = runCatching { client.selectViewer(id, pin, remember) }
            val changed = selectResult.getOrDefault(false)
            forgetNavigation()
            store.clearProfile(client)
            if (sharedToken) {
                a.finishSharedViewerSwitch(client)
            }
            a.runOnUiThread {
                if (sharedToken) a.onSharedViewerChanged()
                if (g != generation || a.gone()) return@runOnUiThread
                if (!changed) {
                    if (handleVideoError(client, selectResult.exceptionOrNull())) return@runOnUiThread
                    a.note(if (pin.isBlank()) "Could not switch users." else "Check your PIN or try again later.")
                }
                watchHomeScreen()
            }
        }
    }

    private fun chooseViewer(parent: LinearLayout, client: VideoClient, household: VideoClient.Household) {
        parent.addView(videoText("Who’s watching?", 24f, strong = true))
        ui.space(parent, 12)
        val remember = android.widget.CheckBox(a).apply {
            text = "Remember this user on this device"
            setTextColor(ui.ink)
        }
        val unlock = ui.column()
        for (viewer in household.profiles) {
            val label = if (viewer.locked) viewer.name + " · PIN required" else viewer.name
            parent.addView(mediaButton(label) {
                unlock.removeAllViews()
                if (!viewer.locked) {
                    switchViewer(client, viewer.id, remember = remember.isChecked)
                } else {
                    val pin = EditText(a).apply {
                        hint = "4–8 digit PIN for " + viewer.name
                        isSaveEnabled = false
                        setTextColor(ui.ink)
                        setHintTextColor(ui.muted)
                        inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
                        filters = arrayOf(android.text.InputFilter.LengthFilter(8))
                    }
                    if (BuildConfig.TV_BUILD) pin.tvSearch()
                    unlock.addView(pin)
                    unlock.addView(mediaButton("Continue as " + viewer.name, true) {
                        val digits = pin.text.toString()
                        if (digits.matches(Regex("[0-9]{4,8}"))) {
                            pin.text.clear()
                            switchViewer(client, viewer.id, digits, remember.isChecked)
                        } else pin.error = "Enter a PIN of 4 to 8 digits."
                    }.apply { isSingleLine = false })
                    pin.requestFocus()
                }
            }.apply { isSingleLine = false })
            ui.space(parent, 6)
        }
        parent.addView(unlock)
        parent.addView(remember)
        if (BuildConfig.TV_BUILD) {
            ui.remoteFocus(remember)
            parent.post { parent.getChildAt(2)?.requestFocus() }
        }
    }

    fun tvList() {
        val c = store.client(a.state) ?: return
        discoveryActivityScreen(c,"saved")
    }

    fun tvPreferences() { store.client(a.state)?.let { profileSettings(it) } }

    fun tvDiscover() {
        discoveryClient = store.client(a.state) ?: return
        discoveryScreen()
    }

    fun watchHomeScreen() {
        val g = ++generation
        discoveryClient = null
        discoveryQuery = ""
        discoverReturn = null
        episodeOrigin = null
        returningEpisode = null
        returningSeason = null
        watchNowOnly = false
        a.arrive("watchHome")
        val body = a.screen("", scroll = true, bars = true)
        if (!BuildConfig.TV_BUILD) {
            body.addView(a.masthead())
            a.onPullToRefresh { done -> done(); watchHomeScreen() }
        }
        ui.space(body, 6)
        val discovery = ui.column()
        body.addView(discovery)
        val initialFocus = a.currentFocus
        val slot = ui.column()
        slot.addView(videoText("Loading your library…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: run {
            slot.removeAllViews()
            if (BuildConfig.TV_BUILD) {
                ui.space(slot, 60)
                slot.addView(videoText("Watch on this TV", 32f, true))
                ui.space(slot, 14)
                val btn = mediaButton("Sign in as " + a.state.serverUser) { a.connectTv() }
                slot.addView(btn, LinearLayout.LayoutParams(-2,-2))
                btn.post { if (btn.isAttachedToWindow) btn.requestFocus() }
            } else slot.addView(videoText("Sign in to UnisonServer to watch your library.", 14f).apply { setTextColor(ui.muted) })
            return
        }
        pool.execute {
            if (BuildConfig.TV_BUILD) runCatching { store.refresh(a.state) }
            val statusResult = runCatching { client.status() }
            val status = statusResult.getOrNull()
            if (statusResult.isFailure && (ClientErrors.isUnauthorized(statusResult.exceptionOrNull()) || ClientErrors.isChooseViewerRequired(statusResult.exceptionOrNull()))) {
                a.runOnUiThread {
                    if (g != generation || a.gone() || !slot.isAttachedToWindow || !store.isCurrent(client)) return@runOnUiThread
                    handleVideoError(client, statusResult.exceptionOrNull())
                }
                return@execute
            }
            val preview = status?.backend == "preview"
            val sharedToken = client.token == a.state.serverToken
            val selection = if (preview) runCatching {
                store.household(client, onBeforeLock = if (sharedToken) {
                    {
                        runCatching { Server.settle(a) }
                        a.prepareSharedViewerSwitch()
                    }
                } else null)
            } else null
            val household = selection?.getOrNull()
            if (sharedToken && a.state.viewerSwitchInProgress) {
                a.finishSharedViewerSwitch(client, household)
                a.runOnUiThread { a.onSharedViewerChanged() }
            }
            if (selection?.isFailure == true && ClientErrors.isUnauthorized(selection.exceptionOrNull())) {
                a.runOnUiThread {
                    if (g != generation || a.gone() || !slot.isAttachedToWindow || !store.isCurrent(client)) return@runOnUiThread
                    handleVideoError(client, selection.exceptionOrNull())
                }
                return@execute
            }
            if (selection?.isFailure == true || household?.activeId == 0L) {
                a.runOnUiThread {
                    if (g != generation || a.gone() || !slot.isAttachedToWindow || !store.isCurrent(client)) return@runOnUiThread
                    slot.removeAllViews()
                    if (household != null) chooseViewer(slot, client, household)
                    else {
                        val retry = mediaButton("Retry loading users") { watchHomeScreen() }
                        slot.addView(retry)
                        if (BuildConfig.TV_BUILD) retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                    }
                }
                return@execute
            }
            if (sharedToken && household != null) {
                a.syncAccountIdentityFromHousehold(household)
            }
            val browseResult = if (preview) runCatching { client.theaterBrowse() } else null
            val browse = browseResult?.getOrNull()
            val homeResult = if (browse == null) runCatching { client.home() } else null
            val home = homeResult?.getOrNull()
            val fatalErr = browseResult?.exceptionOrNull() ?: homeResult?.exceptionOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone() || !slot.isAttachedToWindow || !store.isCurrent(client)) return@runOnUiThread
                if (browse == null && home == null && handleVideoError(client, fatalErr)) return@runOnUiThread
                slot.removeAllViews()
                if (household != null) {
                    val active = household.profiles.firstOrNull { it.id == household.activeId }
                    if (active == null) { chooseViewer(slot, client, household); return@runOnUiThread }
                    if (household.profiles.size > 1 || active.locked) {
                        discovery.addView(mediaButton("Switch user · " + active.name) { switchViewer(client, 0) }.apply {
                            isSingleLine = false
                        })
                        ui.space(discovery, 6)
                    }
                }
                if (BuildConfig.TV_BUILD && browse != null) {
                    if (status?.acquisition == true) discoveryClient = client
                    if (a.currentFocus != null && a.currentFocus !== initialFocus &&
                        a.currentFocus?.tag != "theater-active") homeOrigin = null
                    renderBrowseHome(slot, browse, client, household?.activeId)
                    return@runOnUiThread
                }
                if (status?.acquisition == true) {
                    discoveryClient = client
                    val nav = ui.row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        addView(link("Discover") { discoveryScreen() }.apply { setPadding(0,0,dp(9),0) })
                        addView(link("Requests") { discoveryScreen(requests = true) })
                        addView(link("My List") { discoveryActivityScreen(client, "saved") })
                    }
                    val line = ui.row()
                    line.addView(HorizontalScrollView(a).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(nav)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    if (browse != null) line.addView(ui.icon("sliders", "Viewing preferences") { profileSettings(client) })
                    discovery.addView(line)
                    ui.space(discovery, 6)
                } else if (browse != null) {
                    discovery.addView(link("Viewing preferences") { profileSettings(client) })
                }
                if (browse != null) {
                    renderBrowseHome(slot, browse, client)
                    return@runOnUiThread
                }
                if (home == null) {
                    slot.addView(videoText("Could not reach your server.", 14f).apply { setTextColor(ui.muted) })
                    ui.space(slot, 10)
                    val retry = mediaButton("Retry", true) { watchHomeScreen() }
                    slot.addView(retry)
                    if (BuildConfig.TV_BUILD) {
                        slot.addView(mediaButton("Reconnect Theater") { a.connectTv() })
                        retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                    }
                    return@runOnUiThread
                }
                renderWatchHome(slot, home)
            }
        }
    }

    internal var watchNowOnly = false
    internal var discoverReturn: String? = null
    internal var tvSearchDialog: android.app.Dialog? = null
    internal var lastDiscoveryDetail: Pair<VideoClient.Discovery, VideoClient>? = null
    internal fun closeTvSearch() = tvSearchDialog?.dismiss()

    @JvmName("discoveryActivityScreen")
    internal fun discoveryActivityScreen(clientArg: VideoClient? = null, section: String = "fresh") =
        showDiscoveryActivityScreen(clientArg, section)

    private val VideoClient.Summary.displayTitle: String
        get() = if (kind == "episode") showTitle ?: title else title

    private val VideoClient.Summary.caption: String
        get() = when {
            kind == "episode" -> subtitle.ifBlank { title }
            year > 0 -> year.toString()
            else -> subtitle
        }

    private fun homeHeading(parent: LinearLayout, title: String, link: String? = null, open: () -> Unit = {}) {
        val label = videoText(title, 17f, strong = true)
        parent.addView(if (link == null) label else headingWithAction(label, mediaButton(link, false, open)))
        ui.space(parent, 10)
    }

    private fun tvFeature(parent: LinearLayout, item: VideoClient.Summary, saved: MutableSet<String>, client: VideoClient) {
        val height = (a.resources.configuration.screenHeightDp * .48f).toInt().coerceIn(220,340)
        val hero = FrameLayout(a).apply { tag = "featured-card"; background = ui.shape(ui.paper, 14); clipToOutline = true }
        val picture = artView(item.backdrop ?: item.still ?: item.poster, (contentDp()*.78f).toInt(),height,0,"",borderless=true)
        hero.addView(picture,FrameLayout.LayoutParams((dp(contentDp().toInt())*.78f).toInt(),-1,Gravity.END))
        val shade = 0xFF090F18.toInt()
        picture.addView(View(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(shade,0xF0090F18.toInt(),0x80090F18.toInt(),0x15090F18,0x00090F18))
        },FrameLayout.LayoutParams(-1,-1))
        hero.addView(View(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x15090F18,0x00090F18,0x00090F18,0x18090F18,shade))
        },FrameLayout.LayoutParams(-1,-1))
        val info = ui.column()
        info.addView(videoText(if (item.kind=="show") "FEATURED SERIES" else "FEATURED MOVIE",11f,true).apply {
            letterSpacing=.17f; setTextColor(0xFF54E4D5.toInt())
        })
        ui.space(info,7)
        info.addView(videoText(item.displayTitle,if(item.displayTitle.length>32) 29f else 35f,true).apply {
            maxLines=2; ellipsize=TextUtils.TruncateAt.END; setTextColor(android.graphics.Color.WHITE)
        })
        ui.space(info,6)
        info.addView(videoText(listOf(item.year.takeIf{it>0}?.toString().orEmpty(),item.genres.take(2).joinToString("  ·  ")).filter{it.isNotBlank()}.joinToString("  ·  "),14f).apply {
            setTextColor(0xFFD2DFED.toInt()); maxLines=1; ellipsize=TextUtils.TruncateAt.END
        })
        ui.space(info,17)
        val actions=ui.row().apply { tag="feature-actions" }
        fun button(label:String,primary:Boolean=false,action:()->Unit):View {
            val b=videoText(label,15f,true).apply {
                id=View.generateViewId(); gravity=Gravity.CENTER
                setTextColor(if(primary) shade else android.graphics.Color.WHITE)
                background=ui.shape(if(primary) 0xFFF5F9FA.toInt() else TvStyle.secondary,9)
                setPadding(dp(18),0,dp(18),0)
                setOnClickListener { action() }
                ui.remoteFocus(this)
            }
            actions.addView(b,LinearLayout.LayoutParams(-2,dp(TvStyle.controlHeight)).apply { marginEnd=dp(10) })
            return b
        }
        val label=when {
            item.resumeId!=null || item.positionMs>0 && !item.watched -> "Resume"
            item.kind=="show" -> "Episodes"
            else -> "Play"
        }
        val play=button("▶  $label",true) { playSummary(item) }
        val details=button("Details") { detailScreen(item.id) }
        val save=saveOverlay(item,saved,client).apply { id=View.generateViewId(); ui.remoteFocus(this) }
        actions.addView(save,LinearLayout.LayoutParams(dp(TvStyle.controlHeight),dp(TvStyle.controlHeight)))
        play.nextFocusRightId=details.id; details.nextFocusLeftId=play.id
        details.nextFocusRightId=save.id; save.nextFocusLeftId=details.id
        info.addView(actions)
        hero.addView(info,FrameLayout.LayoutParams((dp(contentDp().toInt())*.53f).toInt(),-2,Gravity.CENTER_VERTICAL))
        parent.addView(hero,LinearLayout.LayoutParams(-1,dp(height)))
        ui.space(parent,12)
        val returnToHero = homeOrigin == null
        play.post {
            if (play.isAttachedToWindow && a.currentFocus == null && returnToHero) {
                play.isFocusableInTouchMode = true
                play.requestFocus()
            }
        }
    }

    // A local shelf preference. A new episode or changed playhead makes the title visible again.
    private fun watchingKey(client: VideoClient, viewer: Long?, page: VideoClient.Browse, item: VideoClient.Summary) =
        JSONArray().put(client.base).put(viewer?.toString() ?: "name:" + page.profileName).put(item.id).toString()

    private val hiddenTitles by lazy { a.getSharedPreferences("tv-continue-hidden", 0) }

    private fun isHidden(key: String, item: VideoClient.Summary): Boolean {
        val at = hiddenTitles.getLong(key, -1L)
        if (at == -1L) return false
        if (at == item.positionMs) return true
        hiddenTitles.edit().remove(key).apply()
        return false
    }

    private fun changeWatching(key: String, item: VideoClient.Summary, restore: Boolean) {
        if (restore) hiddenTitles.edit().remove(key).apply()
        else hiddenTitles.edit().putLong(key, item.positionMs).apply()
        a.note(if (restore) "Restored to Keep Watching" else "Removed on this TV. Your progress is saved.")
    }

    private fun renderBrowseHome(parent: LinearLayout, browse: VideoClient.Browse, client: VideoClient, viewer: Long? = null) {
        val owner = client.base to (viewer?.toString() ?: browse.profileName)
        if (homeOwner != owner) {
            forgetNavigation()
            homeOwner = owner
        }
        val customRows = browse.profile?.homeRows.orEmpty()
        val queue = if (customRows.isEmpty()) watchingQueue(browse.continueWatching, browse.nextUp) else browse.continueWatching
        val continuing = if (!BuildConfig.TV_BUILD) queue else queue.filterNot {
            isHidden(watchingKey(client, viewer, browse, it), it)
        }
        browse.profile?.let { store.updateProfile(client, it) }
        val saved = browse.myList.map { it.id }.toMutableSet()
        if (BuildConfig.TV_BUILD) {
            (browse.featured.firstOrNull { feature ->
                queue.none { it !in continuing && (it.id == feature.id || it.showId == feature.id) }
            } ?: continuing.firstOrNull() ?: browse.rails.firstNotNullOfOrNull { it.items.firstOrNull() })?.let {
                tvFeature(parent,it,saved,client)
            }
        } else browse.featured.firstOrNull()?.let { item ->
            val width = contentDp().toInt()
            val height = if (a.isTvUiMode) 204 else (width * 0.64f).toInt().coerceIn(172, 310)
            val heroBg = if (ui.isDark) 0xFF101E29.toInt() else ui.surface
            val heroInk = if (ui.isDark) android.graphics.Color.WHITE else ui.ink
            val heroMuted = if (ui.isDark) 0xFFC4D6DE.toInt() else ui.muted
            val hero = ui.column().apply {
                background = ui.cardBg(heroBg, ui.cardRadiusDp, ui.cardStrokeDp)
                clipToOutline = true
                tag = "featured-card"
                if (a.isTvUiMode) { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            }
            val picture = artView(item.backdrop ?: item.still ?: item.poster, width, height, 0, item.displayTitle, borderless = true, fallback = item.poster)
            picture.contentDescription = "Details for " + item.displayTitle
            picture.setOnClickListener { detailScreen(item.id) }
            remoteTarget(picture)
            picture.addView(View(a).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x00000000, 0x00000000, heroBg))
            }, FrameLayout.LayoutParams(-1, -1))
            hero.addView(picture, if (a.isTvUiMode) LinearLayout.LayoutParams(0, dp(height), 1.22f)
                else LinearLayout.LayoutParams(-1, dp(height)))
            val info = ui.column().apply { setPadding(dp(16), 0, dp(16), dp(14)) }
            info.addView(videoText(item.displayTitle, 23f, true).apply {
                setTextColor(heroInk)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val meta = listOf(item.year.takeIf { it > 0 }?.toString().orEmpty(), item.genres.take(2).joinToString(" · "))
                .filter(String::isNotBlank).joinToString(" · ")
            if (meta.isNotBlank()) {
                ui.space(info, 5)
                info.addView(videoText(meta, 12f).apply { setTextColor(heroMuted) })
            }
            ui.space(info, 12)
            val actions = ui.row().apply { gravity = Gravity.CENTER_VERTICAL; tag = "feature-actions" }
            val label = when {
                item.resumeId != null -> item.resumeLabel.ifBlank { "Resume" }
                item.kind == "show" -> "Episodes"
                item.positionMs > 0 && !item.watched -> "Resume"
                else -> "Play"
            }
            actions.addView(mediaButton(label, true) { playSummary(item) }.apply {
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(2), dp(8), dp(2))
                isSingleLine = false
                icon = BookishIcon("play", currentTextColor)
                iconSize = dp(19)
                iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
            }, LinearLayout.LayoutParams(0, -2, 1f))
            actions.addView(saveOverlay(item, saved, client), LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginStart=dp(8) })
            actions.addView(overlay("more", "Details for " + item.displayTitle) { detailScreen(item.id) },
                LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginStart=dp(8) })
            if (a.isTvUiMode) {
                for (index in 0 until actions.childCount) {
                    val target = actions.getChildAt(index)
                    target.id = View.generateViewId()
                    ui.remoteFocus(target)
                    if (index > 0) {
                        val previous = actions.getChildAt(index - 1)
                        previous.nextFocusRightId = target.id
                        target.nextFocusLeftId = previous.id
                    }
                }
            }
            info.addView(actions)
            hero.addView(info, if (a.isTvUiMode) LinearLayout.LayoutParams(0, -2, 1f)
                else LinearLayout.LayoutParams(-1, -2).apply { topMargin = -dp(16) })
            parent.addView(hero, LinearLayout.LayoutParams(-1, -2))
            ui.space(parent, 20)
        }
        val posterWidth = if (BuildConfig.TV_BUILD) ((contentDp()-60)/6).toInt().coerceIn(110,175) else if (a.isTvUiMode) 160 else ((contentDp() - 24) / 2.45f).toInt().coerceIn(116, 148)
        val posterHeight = posterWidth * 3 / 2
        val tvRows = linkedMapOf<String, TheaterRail>()
        fun rail(title: String, items: List<VideoClient.Summary>, key: String) {
            val keep = key == "continue"
            val direct = keep || key == "next"
            if (items.isEmpty()) return
            if (BuildConfig.TV_BUILD && keep) {
                val heading = ui.row().apply { gravity = Gravity.CENTER_VERTICAL }
                heading.addView(videoText(title, if (BuildConfig.TV_BUILD) 19f else 18f, true), LinearLayout.LayoutParams(0,-2,1f))
                heading.addView(videoText("Hold Select for options", 14f).apply { setTextColor(ui.muted) })
                parent.addView(heading)
                ui.space(parent, 10)
            } else homeHeading(parent, title)
            if (BuildConfig.TV_BUILD) {
                val rail = TheaterRail(this, items, direct, rowPositions[key]) { rowPositions[key] = it }
                rail.previous = tvRows.values.lastOrNull()
                rail.previous?.following = rail
                tvRows[key] = rail
                rail.mount(parent) { card, item ->
                    remoteTarget(card)
                    card.tag = "title:${item.id}"
                    card.contentDescription = item.displayTitle
                    card.setOnClickListener {
                        homeOrigin = key
                        if (direct) playSummary(item) else detailScreen(item.id)
                    }
                    card.setOnLongClickListener {
                        val option = if (keep) "Remove from Keep Watching" else "Hide from suggestions"
                        UnisonDialogBuilder(a).setTitle(item.displayTitle)
                            .setItems(arrayOf("Details", option)) { _, index ->
                                if (!card.isAttachedToWindow || !store.isCurrent(client)) return@setItems
                                homeOrigin = key
                                if (index == 0) detailScreen(item.showId ?: item.id)
                                else if (keep) {
                                    changeWatching(watchingKey(client, viewer, browse, item), item, false)
                                    watchHomeScreen()
                                } else {
                                    val g = generation
                                    pool.execute {
                                        val res = runCatching { client.setDismissed(item.id, true) }
                                        a.runOnUiThread {
                                            if (!a.gone() && g == generation && store.isCurrent(client)) {
                                                if (res.isSuccess) watchHomeScreen()
                                                else if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not hide this title.")
                                            }
                                        }
                                    }
                                }
                            }.show()
                        true
                    }
                }
                return
            }
            val row = ui.row().apply { gravity = Gravity.TOP; clipChildren = false; clipToPadding = false }
            val width = if (direct) (contentDp() * .68f).toInt().coerceIn(188, 340) else posterWidth
            val height = if (direct) width * 9 / 16 else posterHeight
            items.forEachIndexed { index, item ->
                val cell = ui.column()
                val artwork = artView(if (direct) item.still ?: item.backdrop ?: item.poster else item.poster ?: item.still ?: item.backdrop,
                    width, height, ui.posterRadiusDp, item.displayTitle, fallback = item.poster ?: item.backdrop,
                    blur = item.kind == "episode" && !item.watched && item.positionMs == 0L && store.userPrefs.spoilerBlur)
                remoteTarget(artwork)
                artwork.setOnClickListener { if (direct) playSummary(item) else detailScreen(item.id) }
                cell.setOnClickListener { detailScreen(item.showId ?: item.id) }
                artwork.setOnLongClickListener { detailScreen(item.showId ?: item.id); true }
                if (item.kind == "movie" || item.kind == "show") {
                    artwork.addView(saveOverlay(item, saved, client),
                        FrameLayout.LayoutParams(dp(48),dp(48),Gravity.END or Gravity.TOP).apply {
                            marginEnd = dp(6); topMargin = dp(6)
                        })
                }
                if (item.resumeId != null || item.kind == "episode" || item.positionMs > 0 && !item.watched) {
                    artwork.addView(overlay("play", item.resumeLabel.ifBlank { "Play" } + " " + item.displayTitle) { playSummary(item) },
                        FrameLayout.LayoutParams(dp(48),dp(48),Gravity.START or Gravity.BOTTOM).apply {
                            marginStart = dp(6); bottomMargin = dp(8)
                        })
                }
                if (item.positionMs > 0 && !item.watched) artwork.addView(progressStrip(item.percent),
                    FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
                cell.addView(artwork, LinearLayout.LayoutParams(-1, dp(height)))
                posterCaption(cell, item)
                if (direct) {
                    val label = if (item.positionMs > 0 && item.durationMs > item.positionMs)
                        Figures.duration((item.durationMs - item.positionMs) / 60000.0) + " left" else "Play next"
                    cell.addView(videoText(label, 12f, true).apply { setTextColor(ui.accent) })
                }
                row.addView(cell, LinearLayout.LayoutParams(dp(width), -2).apply { if (index > 0) marginStart = dp(12) })
            }
            parent.addView(HorizontalScrollView(a).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                clipChildren = false
                clipToPadding = false
                addView(row)
            })
            ui.space(parent, 20)
        }
        val rowKeys = browse.profile?.homeRows.orEmpty().ifEmpty {
            listOf("continue", "next", "list", "picks", "recent", "series", "collections", "genres")
        }
        rowKeys.forEach { key ->
            when (key) {
                "continue" -> rail(if (BuildConfig.TV_BUILD) "Keep Watching" else "Continue watching", continuing, key)
                "next" -> if (customRows.isNotEmpty()) rail("Up next", browse.nextUp, key)
                "list" -> rail("My List", browse.myList, key)
                else -> browse.rails.filter { r ->
                    when (key) {
                        "picks" -> r.id == "picks" || r.id == "uhd" || r.id == "rediscover" || r.id.startsWith("because-")
                        "recent" -> r.id == "recent"
                        "series" -> r.id == "series"
                        "collections" -> r.id.startsWith("collection-")
                        "genres" -> r.id.startsWith("genre-")
                        else -> false
                    }
                }.forEach { rail(it.title, it.items, it.id) }
            }
        }
        if (BuildConfig.TV_BUILD) {
            val origin = homeOrigin
            homeOrigin = null
            if (returnRoute == "watchHome") returnTile = null
            if (origin != null) {
                val target = tvRows[origin]?.current ?: tvRows.values.firstOrNull()?.current
                val initial = a.currentFocus
                parent.post {
                    if (parent.isAttachedToWindow && a.currentFocus === initial) target?.requestFocus()
                }
            }
        }
    }

    private fun saveOverlay(item: VideoClient.Summary, saved: MutableSet<String>, client: VideoClient): View {
        val added = item.id in saved
        val label = if (added) "Remove from My List" else "Add to My List"
        return overlay(if (added) "check" else "plus", "$label · ${item.displayTitle}") {}.apply {
            setOnClickListener { changeList(this, item.id, saved, client) { watchHomeScreen() } }
        }
    }

    private fun playSummary(item: VideoClient.Summary) {
        val playableId = item.resumeId ?: item.id
        if (item.kind == "show" && item.resumeId == null) detailScreen(item.id)
        else launchPlayer(playableId, item.displayTitle, item.resumeLabel.ifBlank { item.subtitle },
            if (item.resumeId != null) item.resumeMs else if (item.watched) 0L else item.positionMs, null)
    }

    private fun myListButton(itemId: String, saved: MutableSet<String>, client: VideoClient, onSaved: () -> Unit = { watchHomeScreen() }): View {
        val button = mediaButton(if (itemId in saved) "✓ My List" else "+ My List") {}.apply { isSingleLine = false }
        button.setOnClickListener { changeList(button, itemId, saved, client, onSaved) }
        return button
    }

    private fun changeList(button: View, itemId: String, saved: Set<String>, client: VideoClient, onSaved: () -> Unit) {
            if (!store.isCurrent(client)) return
            val desired = itemId !in saved
            button.isEnabled = false
            val g = generation
            pool.execute {
                val res = runCatching { client.setMyList(itemId, desired) }
                a.runOnUiThread {
                    if (a.gone() || g != generation || !store.isCurrent(client)) return@runOnUiThread
                    button.isEnabled = true
                    if (res.isFailure) {
                        if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not update My List.")
                    } else onSaved()
                }
            }
    }

    private fun profileSettings(client: VideoClient) {
        val g = generation
        pool.execute {
            val res = runCatching { client.profile() }
            val profile = res.getOrNull()
            a.runOnUiThread {
                if (a.gone() || g != generation || !store.isCurrent(client)) return@runOnUiThread
                if (profile == null) {
                    if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not load your settings.")
                    return@runOnUiThread
                }
                store.updateProfile(client, profile)
                val form = ui.column().apply { setPadding(dp(24), dp(8), dp(24), dp(8)) }
                form.addView(videoText("Subtitle preference", 14f, true))
                val mode = android.widget.Spinner(a).apply {
                    adapter = android.widget.ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item,
                        arrayOf("Off", "Sidecar subtitles", "Any text subtitles"))
                    setSelection(listOf("off", "sidecar", "text").indexOf(profile.subtitleMode).coerceAtLeast(0))
                }
                form.addView(mode)
                form.addView(videoText("Sidecar prefers your language, then any external SRT/VTT. Text also allows embedded text subtitles.", 12f).apply { setTextColor(ui.muted) })
                form.addView(videoText("Subtitle language", 14f, true))
                val language = EditText(a).apply {
                    contentDescription = "Subtitle language"
                    hint = "Any"; setText(profile.subtitleLanguage)
                    setTextColor(ui.ink); setHintTextColor(ui.muted); isSingleLine = true
                }
                form.addView(language)
                fun check(label: String, value: Boolean) = android.widget.CheckBox(a).apply {
                    text = label; setTextColor(ui.ink); isChecked = value; form.addView(this)
                }
                val blur = check("Blur unwatched episode images", profile.spoilerBlur)
                val skip = check("Automatically skip intros", profile.autoSkipIntro)
                val next = check("Automatically play next episode", profile.autoNextEpisode)
                val hide = check("Hide watched titles from recommendations", profile.hideWatched)
                val recap = check("Automatically skip labeled recaps", profile.autoSkipRecap)
                fun choice(label: String, selected: String, values: List<String>, labels: List<String> = values): android.widget.Spinner {
                    form.addView(videoText(label, 14f, true))
                    return android.widget.Spinner(a).apply {
                        adapter = android.widget.ArrayAdapter(a, android.R.layout.simple_spinner_dropdown_item, labels)
                        setSelection(values.indexOf(selected).coerceAtLeast(0))
                        form.addView(this)
                    }
                }
                form.addView(videoText("Audio language", 14f, true))
                val audio = EditText(a).apply {
                    contentDescription = "Audio language"
                    hint = "Original"; setText(profile.audioLanguage)
                    setTextColor(ui.ink); setHintTextColor(ui.muted); isSingleLine = true; form.addView(this)
                }
                val qualityValues = listOf("original", "adaptive", "1080p", "720p", "480p")
                val quality = choice("Default quality", profile.quality, qualityValues)
                form.addView(videoText("Next episode countdown (3–30 seconds)", 14f, true))
                val countdown = EditText(a).apply {
                    contentDescription = "Next episode countdown (3–30 seconds)"
                    hint = "Seconds"; setText(profile.countdownSeconds.toString())
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER; setTextColor(ui.ink); form.addView(this)
                }
                val stillValues = listOf("0", "2", "3", "4", "5", "6")
                val still = choice("Are you still watching?", profile.stillWatchingAfter.toString(), stillValues,
                    listOf("Off", "After 2 episodes", "After 3 episodes", "After 4 episodes", "After 5 episodes", "After 6 episodes"))
                val fontValues = listOf("sans", "serif", "mono")
                val font = choice("Caption font", profile.subtitleFont, fontValues, listOf("Sans serif", "Serif", "Monospace"))
                val sizes = (75..175 step 5).map(Int::toString)
                val size = choice("Caption size (%)", profile.subtitleSize.toString(), sizes)
                val colorValues = listOf("white", "yellow", "cyan")
                val color = choice("Caption color", profile.subtitleColor, colorValues)
                val backgroundValues = listOf("none", "shadow", "black")
                val captionBackground = choice("Caption background", profile.subtitleBackground, backgroundValues)
                val positionValues = listOf("bottom", "middle", "top")
                val position = choice("Caption position", profile.subtitlePosition, positionValues)
                form.addView(videoText("Home rows · use arrows to set the order", 14f, true))
                val rowNames = linkedMapOf("continue" to (if (BuildConfig.TV_BUILD) "Keep Watching" else "Continue watching"), "next" to "Up next", "list" to "My List",
                    "picks" to "Picks for you", "recent" to "Recently added", "series" to "Series",
                    "collections" to "Collections", "genres" to "Genres")
                val homeRows = profile.homeRows.ifEmpty { rowNames.keys.toList() }.toMutableList()
                val rowForm = ui.column()
                form.addView(rowForm)
                fun drawRows(focusKey: String? = null) {
                    rowForm.removeAllViews()
                    var focusTarget: View? = null
                    (homeRows + rowNames.keys.filterNot { it in homeRows }).forEach { key ->
                        val row = ui.row()
                        val box = android.widget.CheckBox(a).apply {
                            text = rowNames[key]; setTextColor(ui.ink); isChecked = key in homeRows
                            minimumHeight = dp(48)
                            if (BuildConfig.TV_BUILD) ui.remoteFocus(this)
                            setOnCheckedChangeListener { _, on ->
                                if (on) homeRows.add(key) else homeRows.remove(key)
                                drawRows(key)
                            }
                        }
                        if (key == focusKey) focusTarget = box
                        row.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
                        val index = homeRows.indexOf(key)
                        if (index >= 0) {
                            listOf(-1 to "↑", 1 to "↓").forEach { (delta, glyph) ->
                                row.addView(mediaButton(glyph) {
                                    java.util.Collections.swap(homeRows, index, index + delta); drawRows(key)
                                }.apply { isEnabled = index + delta in homeRows.indices; contentDescription = "Move ${rowNames[key]} ${if (delta < 0) "up" else "down"}" })
                            }
                        }
                        rowForm.addView(row)
                    }
                    if (BuildConfig.TV_BUILD) focusTarget?.post { if (focusTarget!!.isAttachedToWindow) focusTarget!!.requestFocus() }
                }
                drawRows()

                val genres = profile.favoriteGenres.toMutableSet()
                form.addView(mediaButton("Favorite genres") {
                    val labels = profile.genres.toTypedArray()
                    UnisonDialogBuilder(a).setTitle("Favorite genres")
                        .setMultiChoiceItems(labels, labels.map { it in genres }.toBooleanArray()) { _, index, selected ->
                            if (selected) genres.add(labels[index]) else genres.remove(labels[index])
                        }.setPositiveButton("Done", null).show()
                })
                val dialog = UnisonDialogBuilder(a).setTitle("Viewing preferences")
                    .setView(android.widget.ScrollView(a).apply { addView(form) })
                    .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
                dialog.show()
                if (BuildConfig.TV_BUILD) {
                    dialog.window?.setGravity(Gravity.END)
                    dialog.window?.setLayout(dp(470), -1)
                    dialog.window?.setDimAmount(.64f)
                    mode.post { mode.requestFocus() }
                    for (i in 0 until form.childCount) {
                        val row = form.getChildAt(i)
                        if (row is TextView) row.textSize = row.textSize.div(a.resources.displayMetrics.scaledDensity).coerceAtLeast(15f)
                        if (row is android.widget.Spinner || row is android.widget.CheckBox || row is EditText) {
                            row.minimumHeight=dp(48)
                            ui.remoteFocus(row)
                        }
                    }
                }
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (!store.isCurrent(client)) { dialog.dismiss(); return@setOnClickListener }
                        val lang = language.text.toString().trim().lowercase(java.util.Locale.ROOT)
                        if (lang.isNotEmpty() && !Regex("[a-z]{2}").matches(lang)) { language.error = "Use a two-letter language code"; return@setOnClickListener }
                        val audioCode = audio.text.toString().trim().lowercase(java.util.Locale.ROOT)
                        if (audioCode.isNotEmpty() && !Regex("[a-z]{2}").matches(audioCode)) { audio.error = "Use a two-letter language code"; return@setOnClickListener }
                        val countdownSeconds = countdown.text.toString().toIntOrNull()
                        if (countdownSeconds == null || countdownSeconds !in 3..30) { countdown.error = "Use 3–30 seconds"; return@setOnClickListener }
                        if (genres.size > 5) { a.note("Choose up to five favorite genres."); return@setOnClickListener }
                        val body = JSONObject().put("subtitleMode", listOf("off", "sidecar", "text")[mode.selectedItemPosition])
                            .put("subtitleLanguage", lang).put("spoilerBlur", blur.isChecked).put("autoSkipIntro", skip.isChecked)
                            .put("autoNextEpisode", next.isChecked).put("hideWatched", hide.isChecked).put("favoriteGenres", JSONArray(genres.toList()))
                            .put("homeRows", JSONArray(homeRows))
                            .put("audioLanguage", audioCode).put("quality", qualityValues[quality.selectedItemPosition])
                            .put("autoSkipRecap", recap.isChecked).put("countdownSeconds", countdownSeconds)
                            .put("stillWatchingAfter", stillValues[still.selectedItemPosition].toInt())
                            .put("subtitleFont", fontValues[font.selectedItemPosition]).put("subtitleSize", sizes[size.selectedItemPosition].toInt())
                            .put("subtitleColor", colorValues[color.selectedItemPosition])
                            .put("subtitleBackground", backgroundValues[captionBackground.selectedItemPosition])
                            .put("subtitlePosition", positionValues[position.selectedItemPosition])
                        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
                        pool.execute {
                            val res = runCatching { client.saveProfile(body) }
                            val updated = res.getOrNull()
                            a.runOnUiThread {
                                if (a.gone() || g != generation || !store.isCurrent(client)) { dialog.dismiss(); return@runOnUiThread }
                                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).isEnabled = true
                                if (updated == null) {
                                    dialog.dismiss()
                                    if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not save your settings.")
                                } else { store.updateProfile(client, updated); dialog.dismiss(); watchHomeScreen() }
                            }
                        }
                }
            }
        }
    }

    private fun renderWatchHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie).sortedByDescending { it.updated }
        if (cards.isNotEmpty()) {
            homeHeading(parent, "Continue watching")
            when (ui.style) {
                "index" -> indexContinue(parent, cards)
                "kinetic" -> kineticContinue(parent, cards)
                "atmos" -> atmosContinue(parent, cards)
                "lounge" -> loungeContinue(parent, cards)
                "stage", "deck" -> {
                    val c = cards.first()
                    feature(parent, c.artwork, c.title, if (c.kind == "tv") "TV series" else "Movie",
                        listOf(c.subtitle, "${Figures.duration(c.remainingMs / 60_000.0)} left").filter { it.isNotBlank() }.joinToString(" · "),
                        "Resume", c.percent, { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) },
                        if (c.kind == "tv") "Episodes" else "Details", { detailScreen(c.showId ?: c.id) })
                    cards.drop(1).forEach { parent.addView(continueCardView(it)) }
                }
                else -> cards.forEach { parent.addView(continueCardView(it)); ui.space(parent, 8) }
            }
            ui.space(parent, 8)
        }
        val recent = home.recentlyAdded
        if (recent.isNotEmpty()) {
            homeHeading(parent, "Recently added", "See all") { recentScreen() }
            val items = if (cards.isEmpty()) {
                val item = recent.first()
                val kind = when (item.kind) { "episode", "show" -> "TV series"; else -> "Movie" }
                feature(parent, item.still ?: item.backdrop ?: item.poster, item.displayTitle, kind,
                    item.caption, "Details", onPrimary = { detailScreen(item.id) })
                recent.drop(1)
            } else recent
            renderHomeShelf(parent, items)
        } else if (cards.isEmpty()) {
            emptyTheaterCard(parent)
        }
        home.rails.filter { it.items.isNotEmpty() }.forEach { rail ->
            ui.space(parent, 14)
            homeHeading(parent, rail.title, "Open") { collectionDetailScreen(rail.id) }
            renderHomeShelf(parent, rail.items)
        }
        ui.space(parent, 14)
        ui.rule(parent)
        fun footer(label: String, value: String, open: () -> Unit) {
            val row = ui.row().apply { minimumHeight = dp(48); isClickable = true; isFocusable = true; ui.remoteFocus(this); setOnClickListener { open() } }
            row.addView(videoText(label, 14f), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(videoText("$value  ›", 13f).apply { setTextColor(ui.liveText) })
            parent.addView(row)
        }
        footer("Collections", "${home.collectionCount} collections") { collectionsScreen() }
        footer("This week", "${Figures.duration(home.weekly.watchMs / 60_000.0)} watched") { statsScreen() }
    }

    private fun feature(parent: LinearLayout, art: String?, title: String, kind: String, subtitle: String,
                        action: String, percent: Int? = null, onPrimary: () -> Unit,
                        secondary: String? = null, onSecondary: () -> Unit = {}) {
        val height = if (ui.style == "stage") 216 else 178
        val frame = FrameLayout(a).apply {
            background = cardShape()
            clipToOutline = true
            minimumHeight = dp(height)
        }
        val split = contentDp() >= 285 * fontScale && ui.style in setOf("default", "index", "kinetic", "lounge")
        val artWidth = if (split) (contentDp() * .37f).toInt() else contentDp().toInt()
        val imageParams = FrameLayout.LayoutParams(if (split) dp(artWidth) else -1, -1, Gravity.START)
        frame.addView(artView(art, artWidth, height, 0, "", borderless = true), imageParams)
        if (!split) frame.addView(View(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xEC0A1014.toInt(), 0xC60A1014.toInt(), 0x780A1014))
        }, FrameLayout.LayoutParams(-1, -1))
        val info = ui.column().apply { setPadding(dp(16), dp(16), dp(16), dp(12)) }
        val foreground = if (split) ui.heading else android.graphics.Color.WHITE
        if (ui.style == "atmos") info.background = ui.shape(0xCF101927.toInt(), ui.cardRadiusDp)
        info.addView(ui.caption(kind.uppercase()).apply { setTextColor(foreground) })
        ui.space(info, 3)
        info.addView(videoText(title, 24f, strong = true).apply { setTextColor(foreground) })
        if (subtitle.isNotBlank()) info.addView(videoText(subtitle, 13f).apply { setTextColor(foreground) })
        if (percent != null) {
            ui.space(info, 6)
            info.addView(progressStrip(percent), LinearLayout.LayoutParams(dp(110), dp(4)))
        }
        ui.space(info, 6)
        val buttons = ui.buttonRow(equal = false)
        buttons.addView(mediaButton(action, true, onPrimary))
        if (secondary != null) buttons.addView(mediaButton(secondary, false, onSecondary))
        info.addView(buttons)
        frame.addView(info, FrameLayout.LayoutParams(-1, -2, if (split) Gravity.CENTER_VERTICAL else Gravity.BOTTOM).apply {
            if (split) marginStart = dp(artWidth)
            if (ui.style == "atmos") setMargins(dp(8), dp(8), dp(8), dp(8))
        })
        parent.addView(frame)
        ui.space(parent, 10)
    }

    private fun renderHomeShelf(parent: LinearLayout, items: List<VideoClient.Summary>) {
        if (items.isEmpty()) return
        if (ui.style == "index") {
            val grid = ui.column()
            parent.addView(grid)
            renderPosterGrid(grid, items)
            return
        }
        val wide = ui.style == "kinetic"
        val width = when (ui.style) {
            "kinetic" -> 164
            "lounge" -> 138
            "stage", "atmos" -> 112
            else -> 100
        }
        val height = if (wide) width * 9 / 16 else width * 3 / 2
        val rail = ui.row().apply { gravity = Gravity.TOP }
        items.forEachIndexed { i, item ->
            val cell = ui.column().apply { isClickable = true; isFocusable = true; ui.remoteFocus(this); setOnClickListener { detailScreen(item.id) } }
            val path = if (wide) item.still ?: item.backdrop ?: item.poster else item.poster ?: item.still ?: item.backdrop
            cell.addView(artView(path, width, height, ui.posterRadiusDp, item.displayTitle, fallback = if (wide) item.poster else item.backdrop), LinearLayout.LayoutParams(-1, dp(height)))
            posterCaption(cell, item)
            rail.addView(cell, LinearLayout.LayoutParams(dp(width), -2).apply { if (i > 0) marginStart = dp(8) })
        }
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; addView(rail) })
    }

    private fun posterCaption(cell: LinearLayout, item: VideoClient.Summary) {
        ui.space(cell, 7)
        cell.addView(videoText(item.displayTitle, 13f, strong = true).apply {
            tag = "poster-title"
            setLines(2)
            ellipsize = TextUtils.TruncateAt.END
        })
        val meta = listOf(item.caption.substringBefore(" · "), item.rating.removeSuffix("/10")).filter { it.isNotBlank() }.joinToString(" · ")
        cell.addView(videoText(meta, 11.5f).apply {
            tag = "poster-meta"
            contentDescription = listOf(item.caption, item.rating).filter { it.isNotBlank() }.joinToString(", ")
            setTextColor(ui.muted)
            setLines(1)
            ellipsize = TextUtils.TruncateAt.END
        })
    }

    fun recentScreen() {
        val g = ++generation
        a.arrive("watchRecent")
        val body = a.screen("", scroll = true, bars = true)
        val header = ui.row()
        header.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        header.addView(videoText("Recently added", 24f, strong = true))
        body.addView(header)
        val grid = ui.column()
        body.addView(grid)
        grid.addView(videoText("Loading…", 13f))
        pool.execute {
            val items = runCatching { store.client(a.state)?.home()?.recentlyAdded }.getOrNull()
            a.runOnUiThread {
                if (g != generation || !grid.isAttachedToWindow) return@runOnUiThread
                if (items != null) renderPosterGrid(grid, items) else {
                    grid.removeAllViews()
                    grid.addView(videoText("Could not load recently added titles.", 14f))
                }
            }
        }
    }

    /** Matched Continue card used for both TV and Movie on Watch Home. */
    private fun continueCardView(c: VideoClient.ContinueCard): LinearLayout {
        val card = ui.column().apply {
            background = cardShape(16)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val top = ui.row()
        val thumb = artView(c.artwork, 108, 64, 10, c.title)
        top.addView(thumb, LinearLayout.LayoutParams(dp(108), dp(64)).apply { marginEnd = dp(12) })

        val info = ui.column()
        info.addView(ui.caption(if (c.kind == "tv") "CONTINUE · TV" else "CONTINUE · MOVIE"))
        info.addView(videoText(c.title, 16f, strong = true))
        if (c.subtitle.isNotBlank()) {
            info.addView(videoText(c.subtitle, 12f).apply { setTextColor(ui.muted) })
        }
        ui.space(info, 5)
        info.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(4)))
        val meta = ui.buttonRow(false, gap = 4)
        meta.addView(videoText("${Figures.duration(c.remainingMs / 60_000.0)} left", 11f).apply { setTextColor(ui.muted) })
        meta.addView(videoText("${c.percent}%", 11f).apply { setTextColor(ui.muted) })
        info.addView(meta)
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(top)

        ui.space(card, 10)
        val btns = ui.buttonRow(true)
        btns.addView(mediaButton("Resume", primary = true) { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) })
        val secondaryLabel = if (c.kind == "tv") "Episodes" else "Details"
        val secondaryTarget = if (c.kind == "tv" && !c.showId.isNullOrBlank()) c.showId else c.id
        btns.addView(mediaButton(secondaryLabel) { detailScreen(secondaryTarget) })
        card.addView(btns)
        return card
    }

    private fun emptyTheaterCard(parent: LinearLayout) {
        val empty = ui.column().apply { background = cardShape(); setPadding(dp(16), dp(14), dp(16), dp(14)) }
        empty.addView(ui.caption("THEATER"))
        ui.space(empty, 4)
        empty.addView(videoText("Nothing in progress yet.", 16f, strong = true))
        ui.space(empty, 10)
        val actions = ui.buttonRow(true)
        actions.addView(mediaButton("Browse Movies", primary = true) { moviesScreen() })
        actions.addView(mediaButton("TV Shows") { tvScreen() })
        empty.addView(actions)
        parent.addView(empty)
    }

    private fun indexContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val first = cards[0]
        val hdr = ui.row()
        hdr.addView(ui.monoText("01 / CONTINUE ${if (first.kind == "tv") "TV" else "MOVIE"}", 10f, ui.accent), LinearLayout.LayoutParams(0, -2, 1f))
        hdr.addView(ui.monoText("${first.percent}% · ${Figures.duration(first.remainingMs / 60_000.0)} LEFT", 10f, ui.muted))
        parent.addView(hdr)
        ui.space(parent, 6)
            val still = artView(first.artwork, if (a.isTvUiMode) 520 else 340, if (a.isTvUiMode) 250 else 176, 2, first.title).apply {
            isClickable = true; setOnClickListener { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) }
        }
            remoteTarget(still)
            parent.addView(still, LinearLayout.LayoutParams(-1, dp(if (a.isTvUiMode) 250 else 176)))
        ui.space(parent, 8)
        parent.addView(videoText(if (first.subtitle.isNotBlank()) "${first.title} — ${first.subtitle}" else first.title, 21f, strong = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        ui.space(parent, 8)
        parent.addView(progressStrip(first.percent), LinearLayout.LayoutParams(-1, dp(2)))
        ui.space(parent, 8)
        val ledger = ui.row()
        val secTarget = if (first.kind == "tv" && !first.showId.isNullOrBlank()) first.showId else first.id
        ledger.addView(mediaButton("Resume", primary = true) { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        ledger.addView(mediaButton(if (first.kind == "tv") "Episodes" else "Details", primary = false) { detailScreen(secTarget) }, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(ledger)
        ui.space(parent, 12); ui.rule(parent)

        if (cards.size > 1) {
            val second = cards[1]
            val row = ui.row().apply {
                setPadding(0, dp(10), 0, dp(10)); minimumHeight = dp(56); isClickable = true
                setOnClickListener { launchPlayer(second.id, second.title, second.subtitle, second.positionMs, null) }
            }
            remoteTarget(row)
            row.addView(ui.monoText("02", 11f, ui.muted), LinearLayout.LayoutParams(dp(26), -2))
            row.addView(artView(second.artwork, 68, 42, 2, second.title), LinearLayout.LayoutParams(dp(68), dp(42)).apply { marginEnd = dp(10) })
            val mid = ui.column()
            mid.addView(videoText(second.title, 15f, strong = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            mid.addView(ui.monoText("${second.percent}% · ${Figures.duration(second.remainingMs / 60_000.0)} left", 10f, ui.muted))
            row.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.monoText("PLAY ›", 11f, ui.accent))
            parent.addView(row); ui.rule(parent)
        }
    }

    private fun kineticContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        cards.forEachIndexed { idx, c ->
            val deck = ui.row().apply {
                background = cardShape(5); clipToOutline = true; gravity = Gravity.CENTER_VERTICAL
                isClickable = true; setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            remoteTarget(deck)
            deck.addView(View(a).apply { setBackgroundColor(if (idx == 0) ui.accent else ui.muted) }, LinearLayout.LayoutParams(dp(5), dp(82)))
            deck.addView(artView(c.artwork, 96, 82, 0, c.title, borderless = true), LinearLayout.LayoutParams(dp(96), dp(82)))
            val mid = ui.column().apply { setPadding(dp(10), dp(8), dp(8), dp(8)) }
            mid.addView(ui.monoText("CH.0${idx + 1} · ${if (c.kind == "tv") "TV" else "MOVIE"} · ${c.percent}%", 9.5f, if (idx == 0) ui.accent else ui.muted))
            mid.addView(videoText(c.title.uppercase(), 14f, strong = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            mid.addView(ui.monoText("${Figures.duration(c.remainingMs / 60_000.0)} LEFT", 9.5f, ui.muted))
            ui.space(mid, 5)
            val blocks = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            val filled = (c.percent + 5) / 10
            for (b in 0 until 10) {
                blocks.addView(View(a).apply { setBackgroundColor(if (b < filled) ui.accent else ui.surfaceHigh) }, LinearLayout.LayoutParams(0, dp(5), 1f).apply { if (b > 0) marginStart = dp(2) })
            }
            mid.addView(blocks)
            deck.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
            val playBox = FrameLayout(a).apply {
                setBackgroundColor(if (idx == 0) ui.accent else ui.surfaceHigh)
                isClickable = true; contentDescription = "Resume ${c.title}"
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            playBox.addView(ImageView(a).apply { setImageDrawable(BookishIcon("play", if (idx == 0) ui.onAccent else ui.heading)) }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            deck.addView(playBox, LinearLayout.LayoutParams(dp(48), dp(82)))
            parent.addView(deck, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun atmosContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val carousel = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        cards.forEachIndexed { idx, c ->
            val cardW = if (cards.size == 1) contentDp().toInt().coerceAtLeast(260) else 256
            val tile = FrameLayout(a).apply {
                background = cardShape(24); clipToOutline = true; isClickable = true
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            remoteTarget(tile)
            tile.addView(artView(c.artwork, cardW, 268, 0, c.title, borderless = true), FrameLayout.LayoutParams(-1, dp(268)))
            val hud = ui.column().apply {
                background = GradientDrawable().apply { setColor(0xC20C1428.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0x33FFFFFF) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            hud.addView(ui.monoText(if (c.kind == "tv") "TV · ${c.percent}%" else "MOVIE · ${c.percent}%", 9.5f, ui.live))
            hud.addView(videoText(c.title, 16f, strong = true).apply { setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            hud.addView(videoText("${Figures.duration(c.remainingMs / 60_000.0)} left", 11f).apply { setTextColor(0xCCFFFFFF.toInt()) })
            ui.space(hud, 6)
            hud.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(3)))
            tile.addView(hud, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(10), 0, dp(10), dp(10)) })
            carousel.addView(tile, LinearLayout.LayoutParams(dp(cardW), dp(268)).apply { if (idx > 0) marginStart = dp(12) })
        }
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(carousel) })
        ui.space(parent, 14)
    }

    private fun loungeContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val pair = ui.row().apply { gravity = Gravity.TOP }
        cards.forEachIndexed { idx, c ->
            val tile = ui.column().apply {
                background = cardShape(14); clipToOutline = true; isClickable = true
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            remoteTarget(tile)
            val artBox = FrameLayout(a)
            artBox.addView(artView(c.artwork, 168, 102, 0, c.title, borderless = true), FrameLayout.LayoutParams(-1, dp(102)))
            val orb = FrameLayout(a).apply { background = ui.shape(if (idx == 0) ui.accent else ui.surfaceHigh, 16) }
            orb.addView(ImageView(a).apply { setImageDrawable(BookishIcon("play", if (idx == 0) ui.onAccent else ui.heading)) }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            artBox.addView(orb, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
            tile.addView(artBox, LinearLayout.LayoutParams(-1, dp(102)))
            tile.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(3)))
            val bd = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
            bd.addView(ui.monoText("${Figures.duration(c.remainingMs / 60_000.0)} left", 9.5f, ui.gold))
            bd.addView(videoText(c.title, 15f, strong = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            tile.addView(bd)
            pair.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = dp(10) })
        }
        parent.addView(pair)
        ui.space(parent, 14)
    }

    // ---- Movies & TV Shows grids

    fun moviesScreen() = catalogScreen(kind = "movie", route = "watchMovies", heading = "Movies")
    fun tvScreen() = catalogScreen(kind = "show", route = "watchTv", heading = "TV Shows")

    private fun catalogScreen(kind: String, route: String, heading: String) {
        val g = ++generation
        if (returnRoute != route) returnTile = null
        a.arrive(route)
        val body = a.screen("", scroll = true, bars = true)
        if (!BuildConfig.TV_BUILD) {
            body.addView(a.masthead())
            ui.space(body, 12)
        } else ui.space(body, 6)
        val countLine = videoText("Loading…", 13f).apply { setTextColor(ui.muted) }
        body.addView(ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(if (BuildConfig.TV_BUILD) videoText(heading, 26f, strong = true) else ui.text(heading, 34f, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(countLine)
        })
        ui.space(body, 12)

        val currentFilter = if (kind == "movie") movieFilter else showFilter
        val currentQuery = if (kind == "movie") movieQuery else showQuery
        val gridHost = ui.column()
        val client = store.client(a.state)

        var pendingSearch: Runnable? = null
        val retry = ui.column()
        val items = mutableListOf<VideoClient.Summary>()
        var grid: BrowseGrid? = null
        val jump = link(if (BuildConfig.TV_BUILD) "A–Z  ·  Hold ↑ ↓" else "A–Z") { grid?.chooseLetter() }
        jump.visibility = View.GONE
        var request = 0
        fun fetchList(q: String, offset: Int = 0) {
            if (g != generation) return
            val c = client ?: return
            val ticket = ++request
            retry.removeAllViews()
            if (offset == 0) {
                gridHost.removeAllViews()
                grid = null
                items.clear()
                jump.visibility = View.GONE
                countLine.text = "Loading…"
            }
            pool.execute {
                // Preview search combines playable library matches with titles available to request.
                val universalRes = if (offset == 0 && q.isNotBlank() && store.backend == "preview") runCatching { c.universalSearch(q, kind) } else null
                if (universalRes?.isFailure == true && (ClientErrors.isUnauthorized(universalRes.exceptionOrNull()) || ClientErrors.isChooseViewerRequired(universalRes.exceptionOrNull()))) {
                    a.runOnUiThread {
                        if (g != generation || request != ticket || !gridHost.isAttachedToWindow || !store.isCurrent(c)) return@runOnUiThread
                        handleVideoError(c, universalRes.exceptionOrNull())
                    }
                    return@execute
                }
                val universal = universalRes?.getOrNull()
                if (universal != null) {
                    a.runOnUiThread {
                        if (g != generation || request != ticket || !gridHost.isAttachedToWindow || !store.isCurrent(c)) return@runOnUiThread
                        discoveryClient = c
                        countLine.text = "${universal.size} results"
                        gridHost.removeAllViews()
                        if (universal.isEmpty()) gridHost.addView(videoText("No matching titles.", 14f))
                        universal.forEachIndexed { idx, item ->
                            if (idx > 0) ui.space(gridHost, 12)
                            val card = ui.column(); gridHost.addView(card); renderDiscoveryCard(card, item, c)
                        }
                    }
                    return@execute
                }
                val sort = if (currentFilter == "recent") "added" else "title"
                val unwatched = currentFilter == "unwatched"
                val pageRes = runCatching {
                    if (kind == "movie") c.movies(query = q, sort = sort, unwatched = unwatched, offset = offset, limit = 200)
                    else c.shows(query = q, sort = sort, unwatched = unwatched, offset = offset, limit = 200)
                }
                val page = pageRes.getOrNull()
                a.runOnUiThread {
                    if (g != generation || request != ticket || !gridHost.isAttachedToWindow || !store.isCurrent(c)) return@runOnUiThread
                    if (page == null || page.offset != offset || page.limit <= 0) {
                        if (handleVideoError(c, pageRes.exceptionOrNull())) return@runOnUiThread
                        countLine.text = "Could not load $heading."
                        retry.addView(mediaButton("Retry", false) { fetchList(q, offset) })
                        return@runOnUiThread
                    }
                    // Watched titles can be removed after paging, even leaving an empty page.
                    val next = page.offset + page.limit
                    val start = items.size
                    items.addAll(page.items)
                    val total = if (unwatched) items.size else page.total
                    countLine.text = "$total ${if (kind == "movie") "movies" else "shows"}" +
                        if (next < page.total) "…" else ""
                    if (items.isNotEmpty()) {
                        val view = grid ?: posterGrid(items, sort == "title").also {
                            grid = it
                            gridHost.addView(it)
                        }
                        view.appended(items.size)
                        if (sort == "title" && items.size > 24) jump.visibility = View.VISIBLE
                        returnTile?.let { id ->
                            val index = page.items.indexOfFirst { it.id == id }
                            if (index >= 0) view.jumpTo(start + index)
                        }
                    } else if (next >= page.total) gridHost.addView(videoText("Nothing here yet.", 14f))
                    if (next < page.total) fetchList(q, next)
                }
            }
        }

        // Clean search input (250 ms debounce, matching Library search)
        val searchBox = PlainEditText(a).apply {
            hint = "Search ${heading.lowercase()}…"
            setText(currentQuery)
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            textSize = 14f
            isSingleLine = true
            minHeight = dp(48)
            background = ui.cardBg(ui.surface, ui.cardRadiusDp, maxOf(1, ui.cardStrokeDp))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty().trim()
                    if (kind == "movie") movieQuery = q else showQuery = q
                    request++
                    retry.removeAllViews()
                    pendingSearch?.let { handler.removeCallbacks(it) }
                    val task = Runnable { fetchList(q) }
                    pendingSearch = task
                    handler.postDelayed(task, if (q.isEmpty()) 0L else 250L)
                }
            })
        }
        val tools = ui.row()
        tools.addView(searchBox, LinearLayout.LayoutParams(0,-2,1f))
        val keys = listOf("all", "unwatched", "recent")
        val labels = arrayOf("All", "Unwatched", "Recent")
        val selected = keys.indexOf(currentFilter).coerceAtLeast(0)
        tools.addView(ui.icon("sliders", if (selected == 0) "Filters" else labels[selected], if (selected == 0) ui.ink else ui.accent) {
            UnisonDialogBuilder(a).setTitle("Filters").setSingleChoiceItems(labels, selected) { dialog, index ->
                dialog.dismiss()
                if (kind == "movie") movieFilter = keys[index] else showFilter = keys[index]
                catalogScreen(kind, route, heading)
            }.show()
        })
        if (BuildConfig.TV_BUILD) {
            tools.removeViewAt(1)
            tools.removeView(searchBox)
            searchBox.tvSearch()
            keys.forEachIndexed { i, key ->
                tools.addView(link(labels[i],i==selected) {
                    if (kind=="movie") movieFilter=key else showFilter=key
                    catalogScreen(kind,route,heading)
                })
            }
            tools.addView(View(a),LinearLayout.LayoutParams(0,1,1f))
            tools.addView(searchBox,LinearLayout.LayoutParams(dp(236),dp(TvStyle.controlHeight)))
        }
        tools.addView(jump)
        body.addView(tools)
        if (!BuildConfig.TV_BUILD && selected > 0) body.addView(videoText(labels[selected], 13f, true))
        ui.space(body, 10)
        body.addView(gridHost)
        body.addView(retry)
        if (BuildConfig.TV_BUILD && returnTile == null) tools.getChildAt(selected)?.requestFocus()
        fetchList(currentQuery)
    }

    internal fun renderPosterGrid(parent: LinearLayout, items: List<VideoClient.Summary>) {
        parent.removeAllViews()
        if (items.isEmpty()) {
            parent.addView(videoText("Nothing here yet.", 14f).apply { setTextColor(ui.muted) })
            return
        }
        val grid = posterGrid(items, false)
        parent.addView(grid)
        grid.appended(items.size)
        returnTile?.let { id -> grid.jumpTo(items.indexOfFirst { it.id == id }) }
    }

    private fun posterGrid(items: List<VideoClient.Summary>, alphabetical: Boolean): BrowseGrid {
        val initialCols = columns()
        val initialW = ((contentDp() - 10 * (initialCols - 1)) / initialCols).toInt().coerceAtLeast(112)
        return BrowseGrid(a, { width -> columns(width) }, dp(10), dp(14),
            if (alphabetical) ({ index -> items[index].title }) else null
        ) { index ->
            val item = items[index]
            val cell = ui.column().apply {
                isClickable = true
                setOnClickListener {
                    if (BuildConfig.TV_BUILD) {
                        returnRoute = a.routeNow()
                    }
                    detailScreen(item.id)
                }
            }
            tvTile(cell,item.id,item.displayTitle)
            val poster = artView(item.poster, initialW, (initialW * 3) / 2, ui.posterRadiusDp, item.title, fallback = item.backdrop ?: item.still)
            if (item.badge.isNotBlank()) {
                poster.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
            }
            if (item.watched) {
                poster.addView(watchedMark(), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(6); marginEnd = dp(6) })
            } else if (item.percent in 1..99) {
                poster.addView(progressStrip(item.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
            }
            val frame = object : FrameLayout(a) {
                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    val width = MeasureSpec.getSize(widthSpec)
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec((width * 3) / 2, MeasureSpec.EXACTLY))
                }
            }
            frame.addView(poster, FrameLayout.LayoutParams(-1, -1))
            cell.addView(frame, LinearLayout.LayoutParams(-1, -2))
            ui.remoteFocus(cell, if (BuildConfig.TV_BUILD) poster else cell)
            posterCaption(cell, item)
            cell
        }
    }

    // ---- Collections

    fun collectionsScreen() {
        val g = ++generation
        a.arrive("watchCollections")
        val body = a.screen("", scroll = true, bars = true)
        if (!BuildConfig.TV_BUILD) {
            body.addView(a.masthead())
            a.onPullToRefresh { done -> done(); collectionsScreen() }
            ui.space(body, 12)
        } else ui.space(body, 6)
        val countLine = videoText("Loading…", 13f).apply { setTextColor(ui.muted) }
        body.addView(ui.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(if (BuildConfig.TV_BUILD) videoText("Collections", 26f, strong = true) else ui.text("Collections", 34f, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(countLine)
        })
        ui.space(body, 12)
        val listHost = ui.column()
        body.addView(listHost)

        val client = store.client(a.state) ?: return
        pool.execute {
            val colsRes = runCatching { client.collections() }
            val cols = colsRes.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                if (cols == null) {
                    if (handleVideoError(client, colsRes.exceptionOrNull())) return@runOnUiThread
                    countLine.text = "Could not load collections."
                    val retry = mediaButton("Retry", true) { collectionsScreen() }
                    listHost.addView(retry)
                    if (BuildConfig.TV_BUILD) retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                    return@runOnUiThread
                }
                countLine.text = "${cols.size} collections"
                if (cols.isEmpty()) countLine.visibility = View.GONE
                if (cols.isEmpty()) {
                    listHost.addView(videoText("No collections yet.", 16f).apply { setTextColor(ui.muted) })
                    if (BuildConfig.TV_BUILD) {
                        ui.space(listHost, 14)
                        val browse = mediaButton("Browse movies", true) { moviesScreen() }
                        listHost.addView(browse)
                        browse.post { if (browse.isAttachedToWindow) browse.requestFocus() }
                    }
                    return@runOnUiThread
                }
                val colCount = if (a.isTvUiMode) (contentDp() / 280).toInt().coerceIn(2, 5) else maxOf(2, (contentDp() / 170).toInt())
                var i = 0
                while (i < cols.size) {
                    val row = WideRow(a).apply { gravity = Gravity.TOP }
                    for (c in 0 until colCount) {
                        val col = cols.getOrNull(i + c)
                        if (col == null) {
                            row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c > 0) marginStart = dp(10) })
                            continue
                        }
                        val card = ui.column().apply {
                            background = cardShape(14)
                            clipToOutline = true
                            isClickable = true
                            setOnClickListener { collectionDetailScreen(col.id) }
                        }
                        remoteTarget(card)
                        card.addView(artView(col.backdrop ?: col.poster, 180, 96, 0, col.title), LinearLayout.LayoutParams(-1, dp(96)))
                        val pad = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
                        pad.addView(videoText(col.title, 14f, strong = true).apply { maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
                        pad.addView(videoText("${col.count} titles", 11f).apply { setTextColor(ui.muted) })
                        card.addView(pad)
                        row.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c > 0) marginStart = dp(10) })
                    }
                    listHost.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                    i += colCount
                }
            }
        }
    }

    fun collectionDetailScreen(collectionId: String) {
        val g = ++generation
        a.arrive("watchCollection:$collectionId")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        val heading = videoText("Collection", 20f, strong = true)
        top.addView(heading, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        body.addView(top)
        ui.space(body, 8)

        val client = store.client(a.state) ?: return
        if (store.backend != "preview") {
            val isPinned = collectionId in store.userPrefs.homeRows
            val pinBtn = mediaButton(if (isPinned) "Pinned to Theater" else "Pin to Theater", primary = false) {
                val cur = store.userPrefs
                val nextRows = if (collectionId in cur.homeRows) cur.homeRows - collectionId else (cur.homeRows + collectionId).take(6)
                val updated = cur.copy(homeRows = nextRows)
                store.updateUserPrefs(updated, client)
                pool.execute { runCatching { client.savePrefs(updated) } }
                collectionDetailScreen(collectionId)
            }.apply {
                if (isPinned) {
                    backgroundTintList = ColorStateList.valueOf(ui.selected)
                    setTextColor(ui.onSelected)
                    strokeWidth = 0
                }
            }
            body.addView(pinBtn, LinearLayout.LayoutParams(-2, -2))
            ui.space(body, 10)
        }
        val host = ui.column()
        body.addView(host)

        pool.execute {
            val detailRes = runCatching { client.collectionDetail(collectionId) }
            val detail = detailRes.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                if (detail == null) {
                    if (handleVideoError(client, detailRes.exceptionOrNull())) return@runOnUiThread
                    host.addView(videoText("Could not load collection.", 14f).apply { setTextColor(ui.muted) })
                    return@runOnUiThread
                }
                heading.text = detail.collection.title
                renderPosterGrid(host, detail.items)
            }
        }
    }

    internal fun countLabel(n: Number, noun: String) = "$n $noun" + if (n.toLong() == 1L) "" else "s"

    fun statsScreen() {
        val g = ++generation
        a.arrive("watchStats")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        top.addView(videoText("Theater Stats", 22f, strong = true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        body.addView(top)
        ui.space(body, 12)
        val slot = ui.column()
        slot.addView(videoText("Loading…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: return
        pool.execute {
            val reportRes = runCatching { client.stats() }
            val report = reportRes.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                slot.removeAllViews()
                if (report == null) {
                    if (handleVideoError(client, reportRes.exceptionOrNull())) return@runOnUiThread
                    slot.addView(videoText("Could not load watch stats.", 14f).apply { setTextColor(ui.muted) })
                    return@runOnUiThread
                }
                val summary = ui.column().apply { background = cardShape(16); setPadding(dp(16), dp(14), dp(16), dp(14)) }
                summary.addView(ui.caption("ALL TIME"))
                summary.addView(videoText(Figures.duration(report.totalWatchMs / 60_000.0), 26f, strong = true))
                ui.space(summary, 4)
                summary.addView(videoText("${countLabel(report.moviesFinished, "movie")} · ${countLabel(report.episodesFinished, "episode")} · ${countLabel(report.activeDays, "day")} · ${Figures.duration(report.weekWatchMs / 60_000.0)} this week", 13f).apply { setTextColor(ui.muted) })
                slot.addView(summary)

                if (report.topTitles.isNotEmpty()) {
                    ui.space(slot, 16)
                    slot.addView(ui.caption("MOST WATCHED"))
                    ui.space(slot, 8)
                    report.topTitles.forEach { t ->
                        val row = ui.row().apply {
                            background = cardShape(12)
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            minimumHeight = dp(48)
                            isClickable = true
                            isFocusable = true
                            ui.remoteFocus(this)
                            setOnClickListener { detailScreen(t.id) }
                        }
                        val left = ui.column()
                        left.addView(videoText(t.title, 15f, strong = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        val sub = if (t.kind == "show" && t.episodes > 0) countLabel(t.episodes, "episode") else "Movie"
                        left.addView(videoText(sub, 12f).apply { setTextColor(ui.muted) })
                        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
                        row.addView(videoText(Figures.duration(t.watchMs / 60_000.0), 13f).apply { setTextColor(ui.liveText) })
                        slot.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }
                }
            }
        }
    }

    // ---- Title Detail (Movie or TV Show, with full-bleed backdrop dissolve & Spoiler Blur)

    fun detailScreen(itemId: String) {
        if (episodeOrigin != null && episodeOrigin != itemId) {
            episodeOrigin = null
            returningEpisode = null
            returningSeason = null
        }
        if (BuildConfig.TV_BUILD && a.routeNow() != "watchHome" && a.currentFocus?.tag=="title:$itemId") {
            returnTile = itemId
            returnRoute = a.routeNow()
        }
        val g = ++generation
        a.arrive("watchDetail:$itemId")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        top.addView(ui.caption("THEATER"), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        if (!BuildConfig.TV_BUILD) body.addView(top)
        val slot = ui.column()
        slot.addView(videoText("Loading…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: return
        pool.execute {
            val detailRes = runCatching { client.detail(itemId) }
            val detail = detailRes.getOrNull()
            val preview = if (BuildConfig.TV_BUILD && store.backend == "preview") true
                else runCatching { client.status().backend == "preview" }.getOrDefault(false)
            val cinemaRequest = if (preview && detail != null) java.util.concurrent.CompletableFuture.supplyAsync {
                runCatching { client.cinema(itemId) }.getOrNull()
            } else null
            val page = if (preview && (BuildConfig.TV_BUILD || detail?.kind in setOf("movie", "show")))
                runCatching { client.theaterBrowse() }.getOrNull() else null
            val profile = if (preview) page?.profile ?: runCatching { client.profile() }.getOrNull() else null
            val watching = if (page == null) emptyList() else if (page.profile?.homeRows.isNullOrEmpty())
                watchingQueue(page.continueWatching, page.nextUp) else page.continueWatching
            val viewer = if (BuildConfig.TV_BUILD && watching.any { it.id == itemId || it.showId == itemId })
                runCatching { client.household() } else null
            val cinema = cinemaRequest?.get()
            val saved = page?.myList?.map { it.id }?.toMutableSet()?.takeIf { detail?.kind in setOf("movie", "show") }
            a.runOnUiThread {
                if (g != generation || a.gone() || !store.isCurrent(client)) return@runOnUiThread
                slot.removeAllViews()
                if (detail == null) {
                    if (handleVideoError(client, detailRes.exceptionOrNull())) return@runOnUiThread
                    slot.addView(videoText("Could not load details.", 14f).apply { setTextColor(ui.muted) })
                    ui.space(slot, 10)
                    val retry = mediaButton("Retry", true) { detailScreen(itemId) }
                    slot.addView(retry)
                    if (BuildConfig.TV_BUILD) retry.post { if (retry.isAttachedToWindow) retry.requestFocus() }
                    return@runOnUiThread
                }
                profile?.let { store.updateProfile(client, it) }
                if (BuildConfig.TV_BUILD) renderTvDetail(slot, detail, client, g, cinema)
                else renderDetail(slot, detail, client, g, cinema?.next)
                cinema?.let { renderCinema(slot, detail, it, client, g) }
                if (saved != null) {
                    val button = myListButton(detail.id, saved, client) { detailScreen(detail.id) }
                    val actions = slot.findViewWithTag<LinearLayout>("tv-detail-actions")
                    if (actions != null) actions.addView(button,LinearLayout.LayoutParams(-2,-2).apply { marginStart=dp(10) })
                    else { ui.space(slot, 10); slot.addView(button) }
                }
                if (BuildConfig.TV_BUILD) {
                    val actions = slot.findViewWithTag<LinearLayout>("tv-detail-actions")
                    if (page != null && viewer?.isSuccess == true) {
                        watching.firstOrNull { it.id == itemId || it.showId == itemId }?.let { item ->
                            val key = watchingKey(client, viewer.getOrNull()?.activeId, page, item)
                            val restore = isHidden(key, item)
                            actions?.addView(mediaButton(if (restore) "Restore to Keep Watching" else "Remove from Keep Watching") {
                                if (store.isCurrent(client)) {
                                    changeWatching(key, item, restore)
                                    detailScreen(itemId)
                                }
                            }, minOf(2, actions.childCount), LinearLayout.LayoutParams(-2,-2).apply { marginStart = dp(10) })
                        }
                    }
                    val restore = episodeOrigin == detail.id && detail.kind == "show" && !a.isFinishing
                    if (restore) {
                        episodeOrigin = null
                        returningSeason?.let { season ->
                            lastSeasons[detail.id] = season
                            returningEpisode?.let { lastEpisodes[detail.id to season] = it }
                        }
                        returningSeason = null
                        returningEpisode = null
                        actions?.findViewWithTag<View>("tv-episodes")?.requestFocus()
                        if (detail.seasons.isNotEmpty() && a.routeNow() == "watchDetail:${detail.id}")
                            showTvEpisodes(detail, client, g, cinema?.next)
                    } else actions?.getChildAt(0)?.requestFocus()
                }
            }
        }
    }

    private fun renderCinema(parent: LinearLayout, detail: VideoClient.Detail, cinema: VideoClient.Cinema, client: VideoClient, g: Int) {
        ui.space(parent, 12)
        if (!BuildConfig.TV_BUILD && cinema.rating.isNotBlank()) {
            parent.addView(videoText(cinema.rating, 13f).apply { setTextColor(ui.muted) })
            ui.space(parent, 6)
        }
        if (cinema.directors.isNotEmpty()) {
            parent.addView(videoText("Directed by " + cinema.directors.joinToString(", "), 13f))
            ui.space(parent, 10)
        }
        cinema.trailer?.let { trailer ->
            val uri = android.net.Uri.parse(trailer)
            if (uri.scheme == "https" && uri.host in setOf("youtube.com", "www.youtube.com", "youtu.be", "m.youtube.com")) {
                val trailerHost=parent.findViewWithTag<LinearLayout>("tv-detail-actions") ?: parent
                trailerHost.addView(mediaButton(if (BuildConfig.TV_BUILD) "Trailer" else "Watch trailer on YouTube") {
                    runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, uri)) }.onFailure { a.note("No app can open this trailer.") }
                }.apply { if(BuildConfig.TV_BUILD) layoutParams=LinearLayout.LayoutParams(-2,-2).apply { marginStart=dp(10) } })
                if (!BuildConfig.TV_BUILD) ui.space(parent, 12)
            }
        }
        if (cinema.cast.isNotEmpty()) {
            ui.space(parent, 14)
            homeHeading(parent, "Cast")
            val row = ui.row().apply { gravity = Gravity.TOP; clipChildren = false; clipToPadding = false }
            cinema.cast.take(20).forEach { member ->
                val cell = ui.column()
                cell.addView(artView(member.photo, 96, 128, ui.posterRadiusDp, member.name), LinearLayout.LayoutParams(-1, dp(128)))
                if (BuildConfig.TV_BUILD) {
                    cell.tag = "cast"
                    cell.contentDescription = listOf(member.name, member.role).joinToString(", ")
                    ui.remoteFocus(cell, cell.getChildAt(0))
                }
                cell.addView(videoText(member.name, 12f, true))
                cell.addView(videoText(member.role, 11f).apply { setTextColor(ui.muted) })
                row.addView(cell, LinearLayout.LayoutParams(dp(96), -2).apply { marginEnd = dp(12) })
            }
            parent.addView(HorizontalScrollView(a).apply {
                isHorizontalScrollBarEnabled = false; isFocusable = false
                clipChildren = false; clipToPadding = false
                if (BuildConfig.TV_BUILD) setPadding(0, dp(4), 0, dp(4))
                addView(row)
            })
        }
        listOf(cinema.collection.ifBlank { "In this collection" } to cinema.franchise, "More like this" to cinema.related).forEach { (title, items) ->
            if (items.isNotEmpty()) {
                ui.space(parent, 18)
                homeHeading(parent, title)
                val row = ui.row().apply { gravity = Gravity.TOP; clipChildren = false; clipToPadding = false }
                val rw = if (BuildConfig.TV_BUILD) 134 else 116
                val rh = rw * 3 / 2
                items.forEach { item ->
                    val cell = ui.column()
                    cell.addView(artView(item.poster, rw, rh, ui.posterRadiusDp, item.displayTitle, fallback = item.backdrop).apply {
                        setOnClickListener { detailScreen(item.id) }
                    }, LinearLayout.LayoutParams(-1, dp(rh)))
                    if (BuildConfig.TV_BUILD) ui.remoteFocus(cell.getChildAt(0))
                    posterCaption(cell, item)
                    row.addView(cell, LinearLayout.LayoutParams(dp(rw), -2).apply { marginEnd = dp(12) })
                }
                parent.addView(HorizontalScrollView(a).apply {
                    isHorizontalScrollBarEnabled = false; isFocusable = false
                    clipChildren = false; clipToPadding = false
                    if (BuildConfig.TV_BUILD) setPadding(0, dp(4), 0, dp(4))
                    addView(row)
                })
            }
        }
        ui.space(parent, 16)
        val dismiss = mediaButton(if (cinema.dismissed) "Restore to suggestions" else "Hide from suggestions") {}
        dismiss.setOnClickListener {
            dismiss.isEnabled = false
            pool.execute {
                val res = runCatching { client.setDismissed(detail.id, !cinema.dismissed) }
                a.runOnUiThread {
                    if (g != generation || a.gone() || !store.isCurrent(client)) return@runOnUiThread
                    if (res.isSuccess) detailScreen(detail.id)
                    else {
                        dismiss.isEnabled = true
                        if (!handleVideoError(client, res.exceptionOrNull())) a.note("Could not update suggestions.")
                    }
                }
            }
        }
        parent.addView(dismiss)
    }

    private fun renderDetail(parent: LinearLayout, d: VideoClient.Detail, client: VideoClient, g: Int, next: VideoClient.Summary?) {
        val metaParts = listOfNotNull(
            d.year.takeIf { it > 0 }?.toString(),
            d.contentRating.takeIf { it.isNotBlank() },
            d.durationMs.takeIf { it > 0 }?.let { Figures.duration(it / 60_000.0) },
            d.edition.takeIf { it.isNotBlank() },
        )

        // Theme-specific Hero Header Composition
        when (ui.style) {
            "index" -> {
                // Criterion Split Poster + Dossier Header
                val split = ui.row().apply { gravity = Gravity.TOP }
                split.addView(artView(d.poster, 112, 166, 2, d.title, fallback = d.backdrop), LinearLayout.LayoutParams(dp(112), dp(166)).apply { marginEnd = dp(14) })
                val dossier = ui.column()
                dossier.addView(ui.monoText(if (d.kind == "show") "TV SERIES" else "FEATURE FILM", 10f, ui.accent))
                ui.space(dossier, 4)
                dossier.addView(videoText(d.title, 24f, strong = true))
                ui.space(dossier, 8)
                metaParts.forEach { part -> dossier.addView(ui.monoText(part.uppercase(), 10.5f, ui.muted).apply { setPadding(0, dp(2), 0, dp(2)) }) }
                split.addView(dossier, LinearLayout.LayoutParams(0, -2, 1f))
                parent.addView(split)
                ui.space(parent, 12); ui.rule(parent); ui.space(parent, 12)
            }
            "deck" -> {
                // Rounded banner + overlapping mini poster
                val hero = FrameLayout(a)
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 186, 20, d.title, borderless = true), FrameLayout.LayoutParams(-1, dp(186)))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(186)))
                val overlap = ui.row().apply { gravity = Gravity.BOTTOM; setPadding(dp(8), 0, 0, 0) }
                val miniP = FrameLayout(a).apply {
                    background = GradientDrawable().apply { setColor(ui.paper); cornerRadius = dp(12).toFloat(); setStroke(dp(3), ui.paper) }
                    setPadding(dp(3), dp(3), dp(3), dp(3)); clipToOutline = true; elevation = dp(4).toFloat()
                }
                miniP.addView(artView(d.poster, 78, 116, 9, d.title, borderless = true, fallback = d.backdrop), FrameLayout.LayoutParams(-1, -1))
                overlap.addView(miniP, LinearLayout.LayoutParams(dp(84), dp(122)).apply { marginEnd = dp(12) })
                val titleCol = ui.column().apply { setPadding(0, dp(42), 0, dp(4)) }
                titleCol.addView(videoText(d.title, 22f, strong = true))
                if (metaParts.isNotEmpty()) titleCol.addView(videoText(metaParts.joinToString(" · "), 12f).apply { setTextColor(ui.muted) })
                overlap.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
                parent.addView(overlap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = -dp(42) })
                ui.space(parent, 14)
            }
            "kinetic" -> {
                // Corner-HUD sharp frame + 4-cell bordered spec matrix
                val hero = FrameLayout(a)
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 188, 4, d.title), FrameLayout.LayoutParams(-1, dp(188)))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(188)))
                ui.space(parent, 10)
                parent.addView(videoText(d.title.uppercase(), 24f, strong = true))
                ui.space(parent, 8)
                val grid = ui.column().apply { background = cardShape(4) }
                val r1 = ui.row()
                fun specCell(k: String, v: String) = ui.column().apply {
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    addView(ui.monoText(k, 9f, ui.muted))
                    addView(ui.monoText(v, 11.5f, ui.heading))
                }
                r1.addView(specCell("YEAR / RATING", listOfNotNull(d.year.takeIf { it > 0 }?.toString(), d.contentRating.ifBlank { null }).joinToString(" · ").ifBlank { "—" }), LinearLayout.LayoutParams(0, -2, 1f))
                r1.addView(View(a).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(dp(1), -1))
                r1.addView(specCell("RUNTIME", if (d.durationMs > 0) Figures.duration(d.durationMs / 60_000.0) else "${d.seasons.size} SEASONS"), LinearLayout.LayoutParams(0, -2, 1f))
                grid.addView(r1)
                parent.addView(grid)
                ui.space(parent, 12)
            }
            "stage", "atmos", "lounge" -> {
                // Cinematic stage hero with scrim + scannable metadata pills
                val hero = FrameLayout(a).apply {
                    background = ui.shape(ui.surface, if (ui.style == "atmos") 22 else 18)
                    clipToOutline = true
                }
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 224, 0, d.title, borderless = true), FrameLayout.LayoutParams(-1, dp(224)))
                hero.addView(View(a).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0x20000000, (ui.paper and 0x00FFFFFF) or 0xAA000000.toInt(), ui.paper),
                    )
                }, FrameLayout.LayoutParams(-1, dp(148), Gravity.BOTTOM))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(224)))

                val headerBlock = ui.column().apply {
                    if (ui.style == "atmos") {
                        background = cardShape(22); setPadding(dp(16), dp(14), dp(16), dp(14))
                    } else if (ui.style == "lounge") {
                        gravity = Gravity.CENTER_HORIZONTAL
                    } else if (ui.style == "stage") {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
                headerBlock.addView(videoText(d.title, 26f, strong = true).apply {
                    if (ui.style == "stage" || ui.style == "lounge") gravity = Gravity.CENTER
                })
                if (metaParts.isNotEmpty()) {
                    ui.space(headerBlock, 6)
                    headerBlock.addView(videoText(metaParts.joinToString(" · "), 13f).apply {
                        setTextColor(ui.muted)
                        if (ui.style != "atmos") gravity = Gravity.CENTER
                    })
                }
                parent.addView(headerBlock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (ui.style == "atmos") -dp(36) else -dp(24) })
                ui.space(parent, 12)
            }
            else -> {
                // Default 16:9 hero backdrop dissolving cleanly into ui.paper
                val hero = FrameLayout(a)
                val art = artView(d.backdrop ?: d.still ?: d.poster, 360, 200, 16, d.title)
                hero.addView(art, FrameLayout.LayoutParams(-1, dp(200)))
                val fade = View(a).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0x18000000, ui.paper and 0x00FFFFFF or 0xCC000000.toInt(), ui.paper),
                    )
                }
                hero.addView(fade, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(200)))
                ui.space(parent, 8)
                parent.addView(videoText(d.title, 26f, strong = true))
                if (metaParts.isNotEmpty()) {
                    parent.addView(videoText(metaParts.joinToString(" · "), 13f).apply { setTextColor(ui.muted) })
                }
                ui.space(parent, 12)
            }
        }

        var version = d.versions.firstOrNull()
        val playable = d.kind == "movie" || d.kind == "episode"
        val started = !d.place.watched && d.place.positionMs > 10_000L
        if (playable) {
            val remaining = Figures.duration((d.durationMs - d.place.positionMs).coerceAtLeast(0L) / 60_000.0)
            parent.addView(mediaButton(if (started) "Resume · $remaining left" else "Play", true) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), if (started) d.place.positionMs else 0L, version?.id)
            }.apply { isSingleLine = false })
        }

        if (d.summary.isNotBlank()) {
            ui.space(parent, 12)
            parent.addView(videoText(d.summary, 14f).apply { setTextColor(ui.ink) })
        }

        if (d.genres.isNotEmpty()) {
            ui.space(parent, 8)
            parent.addView(videoText(d.genres.joinToString(" · "), 12f).apply { setTextColor(ui.muted) })
        }

        if (playable) {
            ui.space(parent, 14)
            ui.rule(parent)
            if (d.versions.isNotEmpty()) {
                fun playbackLabel() = listOfNotNull("Playback details", version?.label?.takeIf { it.isNotBlank() }).joinToString(" · ")
                val details = videoText(playbackLabel() + "  ›", 13f).apply {
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    setTextColor(ui.liveText)
                    setOnClickListener {
                        val labels = d.versions.map { listOf(it.label, it.container.uppercase(), it.audioCodec.uppercase())
                            .filter(String::isNotBlank).joinToString(" · ") }.toTypedArray()
                        UnisonDialogBuilder(a).setTitle("Playback details")
                            .setSingleChoiceItems(labels, d.versions.indexOfFirst { it.id == version?.id }) { dialog, index ->
                                version = d.versions[index]
                                text = playbackLabel() + "  ›"
                                dialog.dismiss()
                            }.show()
                    }
                }
                parent.addView(details)
            }
            val options = ui.buttonRow(equal = false)
            if (started) options.addView(mediaButton("Start over", false) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), 0L, version?.id)
            })
            options.addView(mediaButton(if (d.place.watched) "Mark unwatched" else "Mark watched", false) {
                pool.execute {
                    val res = runCatching { client.setWatched(d.id, !d.place.watched) }
                    a.runOnUiThread {
                        if (g == generation && parent.isAttachedToWindow) {
                            if (res.isSuccess) detailScreen(d.id)
                            else if (!handleVideoError(client, res.exceptionOrNull())) {
                                android.widget.Toast.makeText(a, "Could not update watched status.", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            })
            parent.addView(options)
        }

        if (d.kind == "show" && d.seasons.isNotEmpty()) {
            ui.space(parent, 16)
            next?.let { target ->
                val label = if (target.positionMs > 0) "Resume" else "Play"
                val episode = target.seasonNum?.let { "S$it E${target.episodeNum}" } ?: target.title
                parent.addView(mediaButton("$label  ·  $episode", true) { playSummary(target) })
                if (target.positionMs > 0) parent.addView(mediaButton("Start over") {
                    launchPlayer(target.id, d.title, target.title, 0L, null)
                })
                ui.space(parent, 12)
            }
            var activeSeason = d.seasons.firstOrNull { it.seasonNum == next?.seasonNum }?.seasonNum
                ?: d.seasons.firstOrNull { it.seasonNum > 0 }?.seasonNum ?: d.seasons.first().seasonNum
            val epHost = ui.column()
            val seasonBarHost = ui.row()

            // Spoiler blur toggle chip
            val blurBtn = mediaButton("Spoiler blur: ${if (store.userPrefs.spoilerBlur) "On" else "Off"}", primary = false) {
                val updated = store.userPrefs.copy(spoilerBlur = !store.userPrefs.spoilerBlur)
                store.updateUserPrefs(updated, client)
                pool.execute {
                    if (store.backend == "preview") runCatching { client.saveProfile(JSONObject().put("spoilerBlur", updated.spoilerBlur)) }
                    else runCatching { client.savePrefs(updated) }
                }
                detailScreen(d.id)
            }
            parent.addView(blurBtn, LinearLayout.LayoutParams(-2, -2))
            ui.space(parent, 10)

            fun loadSeason(sNum: Int) {
                activeSeason = sNum
                seasonBarHost.removeAllViews()
                d.seasons.forEachIndexed { idx, s ->
                    val on = s.seasonNum == activeSeason
                    val chip = mediaButton(s.title, primary = false) { loadSeason(s.seasonNum) }.apply {
                        if (on) {
                            backgroundTintList = ColorStateList.valueOf(ui.selected)
                            setTextColor(ui.onSelected)
                            strokeWidth = 0
                        }
                    }
                    seasonBarHost.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(8) })
                }
                epHost.removeAllViews()
                epHost.addView(videoText("Loading episodes…", 13f).apply { setTextColor(ui.muted) })
                pool.execute {
                    val epsRes = runCatching { client.episodes(d.id, sNum) }
                    val eps = epsRes.getOrNull()
                    a.runOnUiThread {
                        if (g != generation || a.gone() || activeSeason != sNum) return@runOnUiThread
                        epHost.removeAllViews()
                        if (eps == null) {
                            if (handleVideoError(client, epsRes.exceptionOrNull())) return@runOnUiThread
                            epHost.addView(videoText("Could not load episodes.", 13f).apply { setTextColor(ui.muted) })
                            return@runOnUiThread
                        }
                        renderEpisodes(epHost, d, eps)
                    }
                }
            }

            parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(seasonBarHost) })
            ui.space(parent, 10)
            parent.addView(epHost)
            loadSeason(activeSeason)
        }
    }

    /** Spacious poster and title composition tuned for a television viewing distance. */
    private fun renderTvDetail(parent: LinearLayout, d: VideoClient.Detail, client: VideoClient, g: Int, cinema: VideoClient.Cinema?) {
        val playable = d.kind == "movie" || d.kind == "episode"
        val started = !d.place.watched && d.place.positionMs > 10_000L
        var version = d.versions.firstOrNull()
        val hero = FrameLayout(a).apply {
            background = ui.shape(ui.paper, 14)
            clipToOutline = true
        }
        val next = cinema?.next
        val width = (contentDp() * .77f).toInt()
        val shade = ui.paper
        val picture = artView(d.backdrop ?: d.still ?: d.poster, width, 296, 0, "", borderless = true)
        hero.addView(picture, FrameLayout.LayoutParams(dp(width), -1, Gravity.END))
        fun fade(direction: GradientDrawable.Orientation, vararg alpha: Int) {
            picture.addView(View(a).apply {
                background = GradientDrawable(direction, alpha.map { (shade and 0xffffff) or (it shl 24) }.toIntArray())
            }, FrameLayout.LayoutParams(-1,-1))
        }
        fade(GradientDrawable.Orientation.LEFT_RIGHT, 255, 245, 205, 60, 0, 0)
        fade(GradientDrawable.Orientation.TOP_BOTTOM, 20, 0, 0, 40, 255)
        val info = ui.column()
        val category = when (d.kind) {
            "show" -> "SERIES"
            "episode" -> "S${d.seasonNum}   E${d.episodeNum}     ${d.showTitle.orEmpty()}"
            else -> "MOVIE"
        }
        info.addView(videoText(category, 14f, true).apply {
            setTextColor(ui.accent); letterSpacing = .14f; maxLines = 1
        })
        ui.space(info, 6)
        info.addView(videoText(d.title, if (d.title.length > 26) 29f else 37f, true).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        })
        val metadata = listOfNotNull(
            d.year.takeIf { it > 0 }?.toString(), cinema?.rating?.takeIf { it.isNotBlank() } ?: d.contentRating.takeIf { it.isNotBlank() },
            d.durationMs.takeIf { it > 0 }?.let { Figures.duration(it / 60_000.0) },
            d.edition.takeIf { it.isNotBlank() },
            d.versions.singleOrNull()?.label?.substringBefore(" · ")?.takeIf { it.isNotBlank() },
            if (d.kind == "show" && d.seasons.isNotEmpty()) (if (d.seasons.size==1) "1 season" else "${d.seasons.size} seasons") else null,
        )
        if (metadata.isNotEmpty()) {
            ui.space(info, 9)
            info.addView(videoText(metadata.joinToString("   ·   "), 15f).apply { setTextColor(0xFFD1D8E2.toInt()) })
        }
        if (d.genres.isNotEmpty()) {
            ui.space(info, 7)
            info.addView(videoText(d.genres.take(3).joinToString("   ·   "), 13f).apply { setTextColor(0xFFD1D8E2.toInt()) })
        }
        if (d.summary.isNotBlank()) {
            ui.space(info, 16)
            info.addView(videoText(d.summary, 15f).apply { setTextColor(ui.ink); maxLines = 4; ellipsize = TextUtils.TruncateAt.END })
        }
        val actions = ui.row().apply { gravity = Gravity.CENTER_VERTICAL; tag="tv-detail-actions" }
        if (d.kind == "show") {
            next?.let {
                val label = if (it.positionMs > 0L) "Resume" else "Play"
                actions.addView(mediaButton("▶   $label  ·  " + it.subtitle.substringBefore(" · ").ifBlank { it.title.take(24) }, true) {
                    playSummary(it)
                })
            }
            if (d.seasons.isNotEmpty()) actions.addView(mediaButton("Episodes", next == null) {
                showTvEpisodes(d, client, g, next)
            }.apply { tag = "tv-episodes" }, LinearLayout.LayoutParams(-2, -2).apply { if (actions.childCount > 0) marginStart = dp(10) })
        }
        if (playable) {
            val remaining = Figures.duration((d.durationMs - d.place.positionMs).coerceAtLeast(0L) / 60_000.0)
            actions.addView(mediaButton(if (started) "▶   Resume · $remaining left" else "▶   Play", true) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), if (started) d.place.positionMs else 0L, version?.id)
            })
            if (started) actions.addView(mediaButton("Start over", false) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), 0L, version?.id)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            actions.addView(mediaButton(if (d.place.watched) "Mark unwatched" else "Mark watched", false) {
                pool.execute {
                    val res = runCatching { client.setWatched(d.id, !d.place.watched) }
                    a.runOnUiThread {
                        if (g == generation && parent.isAttachedToWindow) {
                            if (res.isSuccess) detailScreen(d.id)
                            else if (!handleVideoError(client, res.exceptionOrNull())) {
                                android.widget.Toast.makeText(a, "Could not update watched status.", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        }
        val position = next?.positionMs ?: d.place.positionMs
        val duration = next?.durationMs ?: d.durationMs
        if (position > 0 && duration > 0 && !d.place.watched) {
            ui.space(info, 12)
            info.addView(progressStrip((position * 100 / duration).toInt()), LinearLayout.LayoutParams(dp(240), dp(5)))
        }
        hero.addView(info, FrameLayout.LayoutParams((dp(contentDp().toInt())*.54f).toInt(),-2,Gravity.CENTER_VERTICAL))
        // Keep the action row still as the backdrop decodes at its native aspect ratio.
        parent.addView(hero, LinearLayout.LayoutParams(-1, dp(296)))
        parent.addView(HorizontalScrollView(a).apply { isFocusable=false; isHorizontalScrollBarEnabled=false; addView(actions) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        if (playable && d.versions.size > 1) {
            lateinit var details: com.google.android.material.button.MaterialButton
            details = mediaButton("Version  · ${version?.label?.takeIf { it.isNotBlank() } ?: "Default"}  ›", false) {
                val labels = d.versions.map { listOf(it.label, it.container.uppercase(), it.audioCodec.uppercase()).filter(String::isNotBlank).joinToString(" · ") }.toTypedArray()
                UnisonDialogBuilder(a).setTitle("Playback details")
                    .setSingleChoiceItems(labels, d.versions.indexOfFirst { it.id == version?.id }) { dialog, index ->
                        version = d.versions[index]
                        details.text = "Version  · ${version?.label?.takeIf { it.isNotBlank() } ?: "Default"}  ›"
                        dialog.dismiss()
                    }
                    .show()
            }
            parent.addView(details, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(4) })
        }
        if (d.kind == "episode" && d.showId != null) actions.addView(mediaButton("View series") {
            detailScreen(d.showId)
        }, LinearLayout.LayoutParams(-2,-2).apply { marginStart = dp(10) })
        if (d.summary.length > 110 || d.summary.contains('\n')) actions.addView(mediaButton("Synopsis") {
            UnisonDialogBuilder(a).setTitle(d.title).setMessage(d.summary).setPositiveButton("Close", null).show()
        }, LinearLayout.LayoutParams(-2,-2).apply { marginStart = dp(10) })
    }

    private var episodeDialog: android.app.Dialog? = null
    internal fun closeTvEpisodes() = episodeDialog?.dismiss()

    private fun showTvEpisodes(show: VideoClient.Detail, client: VideoClient, g: Int, next: VideoClient.Summary?) {
        val dialog = android.app.Dialog(a)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val panel = ui.column().apply {
            setBackgroundColor(0xFF090F18.toInt())
            setPadding(dp(TvStyle.inset), dp(24), dp(TvStyle.inset), dp(24))
        }
        val title = ui.row()
        title.addView(videoText(show.title, 27f, true).apply {
            isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0,-2,1f))
        val count = videoText("", 15f).apply { setTextColor(ui.muted) }
        title.addView(count)
        panel.addView(title)
        ui.space(panel, 18)
        val columns = ui.row()
        val seasons = ui.column().apply { tag = "tv-seasons" }
        val episodes = ui.column()
        fun scroller(child: View) = android.widget.ScrollView(a).apply {
            isFocusable = false; isVerticalScrollBarEnabled = false; addView(child)
        }
        val list = scroller(episodes)
        columns.addView(scroller(seasons), LinearLayout.LayoutParams(dp(196), -1).apply { marginEnd = dp(24) })
        columns.addView(list, LinearLayout.LayoutParams(0,-1,1f))
        panel.addView(columns, LinearLayout.LayoutParams(-1,0,1f))
        episodeDialog = dialog
        val opener = a.currentFocus
        dialog.setOnDismissListener {
            if (episodeDialog === dialog) {
                episodeDialog = null
                if (g == generation && opener?.isAttachedToWindow == true) opener.requestFocus()
            }
        }
        val hint = videoText("Hold Select on an episode to reveal its preview", 14f).apply {
            gravity = Gravity.END; setTextColor(ui.muted); setPadding(0,dp(10),0,0)
            visibility = if (store.userPrefs.spoilerBlur) View.VISIBLE else View.GONE
        }
        panel.addView(hint, LinearLayout.LayoutParams(-1,-2))
        dialog.setContentView(panel)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setLayout(-1,-1)

        fun highlight(view: View) {
            view.id = View.generateViewId()
            view.background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.shape(0xFF283849.toInt(), 8))
                addState(intArrayOf(android.R.attr.state_selected), ui.shape(0xFF182533.toInt(), 8))
                addState(intArrayOf(), ui.shape(0x00000000, 8))
            }
            ui.remoteFocus(view)
        }
        var request = 0
        fun load(index: Int) {
            val season = show.seasons[index]
            lastSeasons[show.id] = season.seasonNum
            val active = seasons.getChildAt(index)
            val ticket = ++request
            for (i in show.seasons.indices) {
                (seasons.getChildAt(i) as TextView).apply {
                    isSelected = i == index
                    setTextColor(if (isSelected) ui.accent else ui.ink)
                    nextFocusRightId = View.NO_ID
                }
            }
            active.requestFocus()
            count.text = season.title
            episodes.removeAllViews()
            list.scrollTo(0,0)
            episodes.addView(videoText("Loading episodes…"))
            pool.execute {
                val res = runCatching { client.episodes(show.id, season.seasonNum) }
                val result = res.getOrNull()
                a.runOnUiThread {
                    if (!dialog.isShowing || ticket != request || g != generation || a.gone() || !store.isCurrent(client)) return@runOnUiThread
                    episodes.removeAllViews()
                    if (result.isNullOrEmpty()) {
                        if (result == null && (ClientErrors.isUnauthorized(res.exceptionOrNull()) || ClientErrors.isChooseViewerRequired(res.exceptionOrNull()))) {
                            dialog.dismiss()
                            handleVideoError(client, res.exceptionOrNull())
                            return@runOnUiThread
                        }
                        episodes.addView(mediaButton(if (result == null) "Could not load episodes. Retry" else "No episodes. Refresh") { load(index) })
                        return@runOnUiThread
                    }
                    count.text = season.title + "    ·    " + result.size + if (result.size == 1) " episode" else " episodes"
                    result.forEach { ep ->
                        val row = ui.row().apply {
                            tag = "episode:${ep.seasonNum}"
                            highlight(this)
                            nextFocusLeftId = active.id
                            val ring = onFocusChangeListener
                            setOnFocusChangeListener { v, hasFocus ->
                                ring?.onFocusChange(v, hasFocus)
                                if (hasFocus) {
                                    active.nextFocusRightId = v.id
                                    lastEpisodes[show.id to season.seasonNum] = ep.id
                                }
                            }
                            setPadding(dp(10),dp(10),dp(14),dp(10))
                            setOnClickListener {
                                if (g == generation && store.isCurrent(client)) {
                                    episodeOrigin = show.id
                                    returningEpisode = ep.id
                                    returningSeason = ep.seasonNum
                                    dialog.dismiss()
                                    launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title,
                                        if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L, null, fromEpisodes = true)
                                }
                            }
                        }
                        fun drawEpisode(hidden: Boolean) {
                            row.removeAllViews()
                            val preview = artView(if (hidden) show.backdrop else ep.still ?: show.backdrop ?: show.poster,
                                176, 99, 6, "", borderless = true)
                            if (hidden) preview.addView(videoText("E${ep.episodeNum}", 23f, true).apply {
                                gravity = Gravity.CENTER; setBackgroundColor(0xB0090F18.toInt())
                            }, FrameLayout.LayoutParams(-1,-1))
                            if (!ep.watched && ep.positionMs > 0) preview.addView(progressStrip(ep.percent),
                                FrameLayout.LayoutParams(-1,dp(5),Gravity.BOTTOM))
                            row.addView(preview, LinearLayout.LayoutParams(dp(176),dp(99)).apply { marginEnd = dp(16) })
                            val info = ui.column()
                            val heading = ui.row()
                            heading.addView(videoText(if (hidden) "Episode ${ep.episodeNum}" else "${ep.episodeNum}.  ${ep.title}", 17f,true).apply {
                                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                            }, LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd = dp(8) })
                            val time = when {
                                ep.watched -> "✓  Watched"
                                ep.positionMs > 0 && ep.durationMs > ep.positionMs -> Figures.duration((ep.durationMs - ep.positionMs)/60000.0) + " left"
                                ep.durationMs > 0 -> Figures.duration(ep.durationMs/60000.0)
                                else -> ""
                            }
                            heading.addView(videoText(time, 14f).apply { setTextColor(if (ep.watched) ui.accent else ui.muted) })
                            info.addView(heading)
                            val description = if (hidden) "" else ep.summary
                            if (description.isNotBlank()) {
                                ui.space(info, 6)
                                info.addView(videoText(description, 14f).apply {
                                    setTextColor(0xFFBECAD7.toInt()); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
                                })
                            }
                            row.addView(info, LinearLayout.LayoutParams(0,-2,1f))
                        }
                        val hidden = store.userPrefs.spoilerBlur && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
                        drawEpisode(hidden)
                        if (hidden) row.setOnLongClickListener {
                            revealedEpisodes.add(ep.id)
                            drawEpisode(false)
                            row.isLongClickable = false
                            true
                        }
                        episodes.addView(row, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(6) })
                    }
                    val remembered = lastEpisodes[show.id to season.seasonNum]
                    val position = result.indexOfFirst { it.id == remembered }.takeIf { it >= 0 }
                        ?: result.indexOfFirst { it.id == next?.id }.coerceAtLeast(0)
                    val target = episodes.getChildAt(position)
                    active.nextFocusRightId = target.id
                    if (active.hasFocus()) target.requestFocus()
                }
            }
        }
        show.seasons.forEachIndexed { index, season ->
            seasons.addView(videoText(season.title, 17f, true).apply {
                highlight(this)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14),dp(10),dp(10),dp(10))
                minimumHeight = dp(52)
                setOnClickListener { load(index) }
            }, LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(5) })
        }
        seasons.addView(mediaButton(if (store.userPrefs.spoilerBlur) "Show previews" else "Hide spoilers") {
            val prefs = store.userPrefs.copy(spoilerBlur = !store.userPrefs.spoilerBlur)
            store.updateUserPrefs(prefs, client)
            pool.execute {
                runCatching {
                    if (store.backend == "preview") client.saveProfile(JSONObject().put("spoilerBlur", prefs.spoilerBlur))
                    else client.savePrefs(prefs)
                }
            }
            hint.visibility = if (prefs.spoilerBlur) View.VISIBLE else View.GONE
            if (prefs.spoilerBlur) revealedEpisodes.clear()
            load(show.seasons.indices.first { seasons.getChildAt(it).isSelected })
            (seasons.getChildAt(show.seasons.size) as TextView).text = if (prefs.spoilerBlur) "Show previews" else "Hide spoilers"
        }, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(16) })
        val number = lastSeasons[show.id] ?: next?.seasonNum
            ?: next?.subtitle?.let { Regex("S([0-9]+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        load(show.seasons.indexOfFirst { it.seasonNum == number }.takeIf { it >= 0 }
            ?: show.seasons.indexOfFirst { it.seasonNum > 0 }.coerceAtLeast(0))
    }

    private fun renderEpisodes(parent: LinearLayout, show: VideoClient.Detail, eps: List<VideoClient.Episode>) {
        val blurEnabled = store.userPrefs.spoilerBlur
        if (ui.style == "stage") {
            // Stage: horizontal scrolling widescreen 16:9 episode cards
            val rail = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            eps.forEachIndexed { idx, ep ->
                val hide = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
                val tile = ui.column().apply {
                    background = cardShape(14); clipToOutline = true; isClickable = true
                    setOnClickListener {
                        val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                        launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                    }
                }
                val thumb = artView(ep.still ?: show.backdrop, 210, 118, 0, "E${ep.episodeNum}", blur = hide, borderless = true)
                if (ep.watched) thumb.addView(watchedMark(), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                else if (ep.percent in 1..99) thumb.addView(progressStrip(ep.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
                tile.addView(thumb, LinearLayout.LayoutParams(dp(210), dp(118)))
                val pad = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
                pad.addView(videoText("${ep.episodeNum}. ${ep.title}", 13.5f, strong = true))
                if (hide) {
                    pad.addView(videoText("Synopsis hidden · Tap", 11.5f).apply {
                        setTextColor(ui.accent); minHeight = dp(32); gravity = Gravity.CENTER_VERTICAL; isClickable = true
                        setOnClickListener { revealedEpisodes.add(ep.id); parent.removeAllViews(); renderEpisodes(parent, show, eps) }
                    })
                } else if (ep.summary.isNotBlank()) {
                    pad.addView(videoText(ep.summary, 11.5f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                }
                tile.addView(pad)
                rail.addView(tile, LinearLayout.LayoutParams(dp(210), -2).apply { if (idx > 0) marginStart = dp(10) })
            }
            parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(rail) })
            return
        }
        if (ui.style == "index") {
            // Index: clean numbered tabular episode index separated by hairlines
            eps.forEach { ep ->
                val hide = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
                val row = ui.row().apply {
                    setPadding(0, dp(10), 0, dp(10)); gravity = Gravity.TOP; minimumHeight = dp(52); isClickable = true
                    setOnClickListener {
                        val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                        launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                    }
                }
                row.addView(ui.monoText(ep.episodeNum.toString().padStart(2, '0'), 11f, if (ep.percent in 1..99) ui.accent else ui.muted), LinearLayout.LayoutParams(dp(28), -2))
                val info = ui.column()
                info.addView(videoText(ep.title, 15f, strong = true))
                if (hide) {
                    info.addView(ui.monoText("HIDDEN · TAP TO REVEAL", 10f, ui.accent).apply {
                        minHeight = dp(32); gravity = Gravity.CENTER_VERTICAL; isClickable = true
                        setOnClickListener { revealedEpisodes.add(ep.id); parent.removeAllViews(); renderEpisodes(parent, show, eps) }
                    })
                } else if (ep.summary.isNotBlank()) {
                    info.addView(videoText(ep.summary, 12f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                }
                row.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                row.addView(ui.monoText(if (ep.watched) "✓" else if (ep.durationMs > 0) Figures.duration(ep.durationMs / 60_000.0) else "", 10.5f, ui.muted))
                parent.addView(row); ui.rule(parent)
            }
            return
        }
        eps.forEach { ep ->
            val hideSpoilers = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
            val card = ui.row().apply {
                if (ui.style == "lounge") {
                    setPadding(0, dp(10), 0, dp(10))
                } else {
                    background = cardShape(14)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                gravity = Gravity.TOP
                isClickable = true
                setOnClickListener {
                    val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                    launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                }
            }
            remoteTarget(card)
            val thumb = artView(ep.still ?: show.backdrop, 108, 64, 10, "E${ep.episodeNum}", blur = hideSpoilers)
            if (ep.watched) {
                thumb.addView(watchedMark(), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); marginEnd = dp(4) })
            } else if (ep.percent in 1..99) {
                thumb.addView(progressStrip(ep.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
            }
            card.addView(thumb, LinearLayout.LayoutParams(dp(108), dp(64)).apply { marginEnd = dp(10) })

            val info = ui.column()
            val titleRow = ui.buttonRow(false, gap = 4)
            titleRow.addView(videoText("${ep.episodeNum}. ${ep.title}", 14f, strong = true))
            if (ep.durationMs > 0) {
                titleRow.addView(videoText(Figures.duration(ep.durationMs / 60_000.0), 11f).apply { setTextColor(ui.muted) })
            }
            info.addView(titleRow)
            ui.space(info, 3)
            if (hideSpoilers) {
                val reveal = videoText("Synopsis hidden · Tap to reveal", 12f).apply {
                    setTextColor(ui.muted)
                    minHeight = dp(32)
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setOnClickListener {
                        revealedEpisodes.add(ep.id)
                        parent.removeAllViews()
                        renderEpisodes(parent, show, eps)
                    }
                }
                info.addView(reveal)
            } else if (ep.summary.isNotBlank()) {
                info.addView(videoText(ep.summary, 12f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            }
            card.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun launchPlayer(itemId: String, title: String, subtitle: String, startMs: Long, versionId: String?, fromEpisodes: Boolean = false) {
        if (!fromEpisodes) {
            episodeOrigin = null
            returningEpisode = null
            returningSeason = null
        }
        // Pause any active audiobook before opening video playback.
        if (PlaybackService.playing()) PlaybackService.send(a, "pause", "")
        val intent = Intent(a, VideoPlayerActivity::class.java).apply {
            putExtra(VideoPlayerActivity.EXTRA_ITEM_ID, itemId)
            putExtra(VideoPlayerActivity.EXTRA_TITLE, title)
            putExtra(VideoPlayerActivity.EXTRA_SUBTITLE, subtitle)
            putExtra(VideoPlayerActivity.EXTRA_START_MS, startMs)
            if (versionId != null) putExtra(VideoPlayerActivity.EXTRA_VERSION_ID, versionId)
        }
        a.refreshTvAfterPlayer()
        if (BuildConfig.TV_BUILD && fromEpisodes && episodeOrigin != null) {
            intent.putExtra(VideoPlayerActivity.EXTRA_SEASON, returningSeason ?: -1)
            @Suppress("DEPRECATION")
            a.startActivityForResult(intent, VideoPlayerActivity.RETURN_TO_EPISODES)
        } else a.startActivity(intent)
    }

    internal fun playerReturned(data: Intent?) {
        if (episodeOrigin == null || a.routeNow() != "watchDetail:$episodeOrigin") {
            episodeOrigin = null
            returningEpisode = null
            returningSeason = null
            return
        }
        data?.getStringExtra(VideoPlayerActivity.EXTRA_ITEM_ID)?.let { returningEpisode = it }
        data?.getIntExtra(VideoPlayerActivity.EXTRA_SEASON, -1)?.takeIf { it >= 0 }?.let { returningSeason = it }
    }

    private fun badgePill(label: String): TextView = TextView(a).apply {
        text = label
        textSize = if (BuildConfig.TV_BUILD) 12f else 9.5f
        setTextColor(0xFFF3EEDF.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = GradientDrawable().apply { setColor(0xA8000000.toInt()); cornerRadius = dp(5).toFloat() }
        setPadding(dp(if (BuildConfig.TV_BUILD) 7 else 5), dp(2), dp(if (BuildConfig.TV_BUILD) 7 else 5), dp(2))
    }

    private fun watchedMark(): TextView = TextView(a).apply {
        text = "✓"
        textSize = if (BuildConfig.TV_BUILD) 12f else 10f
        gravity = Gravity.CENTER
        setTextColor(ui.onAccent)
        background = ui.shape(ui.accent, 10)
    }
}
