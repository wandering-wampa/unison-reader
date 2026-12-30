package dev.homescreenreader

import android.content.*
import java.io.File
import android.net.Uri
import android.os.*
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import org.json.JSONArray
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
/** The household's server, filled in on the sign-in screen; Change reveals the field for another. */
/** The address the sign-in form starts with: `unison.defaultServer` in local.properties (not in the repository), or nothing. */
internal const val DEFAULT_SERVER = BuildConfig.DEFAULT_SERVER

class MainActivity : AppCompatActivity() {
    /** Leanback devices need larger, visibly focused controls; never inferred from screen size alone. */
    internal val isTvUiMode: Boolean
        get() = BuildConfig.TV_BUILD || (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK) == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback")
    private lateinit var root: LinearLayout
    internal lateinit var state: ReadingState
    internal lateinit var db: Library
    internal var current: Book? = null
    private var reader: FormattedReader? = null
    internal var detailStatus: TextView? = null
    private var syncLine: TextView? = null
    private val syncLines = mutableListOf<Triple<TextView, Book, Boolean>>()
    private var redisplay: (() -> Unit)? = null
    private var shelfSignature = ""
    /** What the library screens show that can change underneath them; the tick re-renders only when this moves. */
    private fun shelfSignatureNow() = db.books().joinToString { it.id + readiness(it) + state.finished(it.id) + state.onShelf(it.id) }
    private var overviewRefresh: Runnable? = null
    internal var screenRefresh: Runnable? = null
    internal var onScreenResume: (() -> Unit)? = null
    private var swipeRefresh: androidx.swiperefreshlayout.widget.SwipeRefreshLayout? = null
    private var lastAdminScanAt = 0L
    internal var activityResumed = false
    private var wasPaused = false
    internal fun onPullToRefresh(action: (done: () -> Unit) -> Unit) {
        val sw = swipeRefresh ?: return
        if (Server.client(state) == null) return
        sw.isEnabled = true
        sw.setOnRefreshListener {
            var finished = false
            val done = { if (!finished) { finished = true; sw.isRefreshing = false } }
            action(done)
        }
    }
    internal fun triggerAdminScan(route: String, then: () -> Unit) {
        val client = Server.client(state) ?: return
        if (state.serverRole != "admin") return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAdminScanAt < 20_000) return
        lastAdminScanAt = now
        kotlin.concurrent.thread {
            if (runCatching { client.scan() }.isSuccess) {
                handler.postDelayed({ if (!gone() && routeNow() == route) then() }, 3_500)
            }
        }
    }
    private fun findReplacedWork(old: ServerClient.Work, pendingId: Long?, onFound: (ServerClient.Work) -> Unit, onMiss: () -> Unit) {
        val client = Server.client(state) ?: run { onMiss(); return }
        kotlin.concurrent.thread {
            val result = runCatching {
                val works = client.works()
                val reqs = runCatching { client.requests() }.getOrDefault(emptyList())
                val byReq = reqs.firstOrNull { (pendingId != null && it.id == pendingId) || (it.status == "arrived" && it.title.equals(old.title, true)) }
                    ?.work?.let { wid -> works.firstOrNull { it.id == wid } }
                val byTitle = works.firstOrNull { it.id != old.id && it.title.equals(old.title, true) && it.hasAudio && it.hasEbook }
                    ?: works.firstOrNull { it.id != old.id && it.title.equals(old.title, true) }
                works to (byReq ?: byTitle)
            }
            runOnUiThread {
                if (gone()) return@runOnUiThread
                val (works, hit) = result.getOrNull() ?: run { onMiss(); return@runOnUiThread }
                serverWorks = works; serverFetchedAt = SystemClock.elapsedRealtime()
                for (item in works) if (item.id in worksSeen) worksSeen[item.id] = item
                if (hit != null) { cacheWork(hit); onFound(hit) } else onMiss()
            }
        }
    }
    private fun cacheWork(w: ServerClient.Work) {
        worksSeen[w.id] = w
        serverWorks = serverWorks?.map { if (it.id == w.id) w else it }
    }
    private fun workChanged(a: ServerClient.Work, b: ServerClient.Work) =
        a.hasAudio != b.hasAudio || a.hasEbook != b.hasEbook || a.audioOnly != b.audioOnly ||
            a.ebookFormat != b.ebookFormat || a.shelf != b.shelf || a.status != b.status ||
            a.passages != b.passages || a.duration != b.duration || a.title != b.title ||
            a.coverVersion != b.coverVersion
    private fun companionAvailable(b: Book, w: ServerClient.Work) =
        (b.tracks.isEmpty() && w.hasAudio) || (b.passages.isEmpty() && w.hasEbook && w.ebookFormat == "epub")
    private fun companionSubtitle(w: ServerClient.Work) = when {
        w.shelf == "preparing" && !Server.isFailed(w.status) -> "Still syncing on your server · tap to bring it here now; your place is kept"
        else -> "Tap to bring it here; your place is kept"
    }
    private var attach: String? = null
    internal val handler = Handler(Looper.getMainLooper())
    private var lastPosition = -1
    private var lastServerPush = 0L
    // A reading session: the time the reader is open while narration is not playing, and what was read.
    private var readingBook: String? = null
    private var readStart = 0L
    private var readMs = 0L
    private var readPassage = 0
    private var pagesTurned = 0
    private var lastSessionFlush = 0L
    private fun closeReading() {
        val id = readingBook ?: return
        readingBook = null
        // A minute or more of reading forward teaches the pace used for "time left"; jumps (contents, search) fall outside the plausible range.
        current?.takeIf { it.id == id && readMs >= 60_000 }?.let { b ->
            val w = wordsBefore(b); val from = readPassage.coerceIn(0, b.passages.size); val to = state.passage(id).coerceIn(0, b.passages.size)
            val sample = (w[to] - w[from]) / (readMs / 60000f)
            if (to > from && w[to] - w[from] >= 150 && sample in 80f..700f) state.readWpm = (state.readWpm.takeIf { it > 0 } ?: 230f) * .7f + sample * .3f
        }
        if (readMs >= 3000) state.serverWork(id)?.let { state.queueSession(it, "read", readStart, readStart + readMs, (state.passage(id) - readPassage).coerceAtLeast(0), pagesTurned) }
    }
    /** Whether the sentence at [lastPosition] carries the narration highlight. */
    private var highlighted = false
    private var wasPlaying = false
    private var uiCache: BookishUi? = null
    internal val ui: BookishUi get() = uiCache ?: BookishUi(this).also { uiCache = it }
    internal fun refreshUi() { uiCache = BookishUi(this) }
    /** The comics screens (the Comics tab, a series, the reader's door) and Home's comic hero: `ComicScreens.kt`. */
    internal val comicScreens by lazy { ComicScreens(this) }
    /** The podcasts sub-view inside Audiobooks, show/episode screens, player and Home card: `PodcastScreens.kt`. */
    internal val podcastScreens by lazy { PodcastScreens(this) }
    /** Watch mode screens (Watch Home, Movies, TV Shows, Collections, Title Detail): `VideoScreens.kt`. */
    internal val videoScreens by lazy { VideoScreens(this) }
    /** A screen that is not a book's: no book is the current one. */
    internal fun leaveBook() { current = null }
    private var pageFrame: ReaderPageFrame? = null
    private var readingShell: FrameLayout? = null
    private var readingChrome: LinearLayout? = null
    private var chapterLabel: TextView? = null
    private var readingFooter: TextView? = null
    private var miniTime: TextView? = null
    private var miniPlay: ImageButton? = null
    private var followButton: MaterialButton? = null
    private var listenButton: MaterialButton? = null
    private var programmaticGoAt = 0L
    private var chosenAt = 0L
    private var brightnessPill: TextView? = null
    private var readerInsets: androidx.core.graphics.Insets? = null
    /** The listening dock's height above the system bar, and the page's own bottom margin (reader.js: renderer margin 34px). */
    private val dockDp = 50
    private val pageMarginDp = 34
    /** Whether the open book has audio, decided once when the reader opens: its pages always leave room for the dock, playing or not, so nothing on the page moves when narration starts or stops. */
    private var readerHasDock = false
    /** The dock room (px) currently added to the page view's bottom margin; 0 when it does not apply. */
    private var dockRoom = 0
    private var browsedAt = 0L
    private var bottomChrome: LinearLayout? = null
    private var listeningDock: FrameLayout? = null
    private var dockTime: TextView? = null
    private var dockPause: MaterialButton? = null
    private var fadeTop: View? = null
    private var fadeBottom: View? = null
    private var fadeTopHeight = 0 // the height the top fade was built for
    private var fadeTopTall = false // whether its drawing is the controls-showing look
    private var fadePaper: Int? = null // the paper colour the fade drawables were built for
    private var chromeVisible = false
    private var pageFraction = 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state = ReadingState(this)
        db = Library(this)
        // If a previous process was killed mid-viewer switch before reset finished, wipe personal state now so nothing leaks.
        if (state.viewerSwitchInProgress) {
            state.forgetPersonalState()
            PodcastStore.of(this).forget()
            state.activeViewerId = 0L
            state.lastAccount = ""
            state.viewerSwitchInProgress = false
        }
        // Playback started from the headphones or the lock screen finds another device's newer place while the reader is open on the book: it asks here, the text never moves by itself.
        PlaybackService.placeAsker = object : PlaceAsker {
            override fun readerOpenOn(bookId: String) = !gone() && reader != null && current?.id == bookId
            override fun ask(bookId: String, remote: ServerClient.Position) {
                val b = db.load(bookId) ?: return
                askWhichPlace(b, remote) { there -> if (there && reader != null && current?.id == bookId) showReader(b) }
            }
        }
        PlaybackService.podcastConflictAsker = { conflict ->
            runOnUiThread { if (!gone()) askPodcastConflict(conflict) }
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // In the reader the first Back puts the controls away; otherwise Back is the screen before this one.
                    // From eBooks, Audiobooks or Comics, Back is Home; from Home, out of the app. Journal is an ordinary screen: Back is the screen it was opened from.
                    if (comicScreens.backPressed()) Unit
                    else if (reader != null && chromeVisible) toggleChrome(false)
                    else if (reader == null && ((trail.lastOrNull() == "library" && state.libraryTab != "shelf") || trail.lastOrNull() == "comics")) goHome()
                    else if (reader == null && !BuildConfig.TV_BUILD && trail.lastOrNull() in setOf("watchMovies", "watchTv", "watchCollections")) videoScreens.watchHomeScreen()
                    else if (BuildConfig.TV_BUILD && focusTheaterMenu()) return
                    else goBack(backTarget)
                }
            },
        )
        attach = savedInstanceState?.getString("attach")
        // A fresh start opens at Home; a redrawn screen stays where it was.
        if (savedInstanceState == null) state.libraryTab = "shelf"
        // unisonreader://connect?url=…&token=… from a browser or adb connects this app to a UnisonServer.
        // It only asks: nothing changes until the person agrees (see connectByLink). The link stays on the intent until the question is answered,
        // so a screen redrawn while it shows asks again (and only then: a redrawn screen with no question open does not).
        val link = intent?.data?.takeIf { (savedInstanceState == null || savedInstanceState.getBoolean("linkAsked")) && it.scheme == "unisonreader" && it.host == "connect" }
        signInDraft = savedInstanceState?.getStringArray("signinDraft")
        finishedExpanded = savedInstanceState?.getBoolean("finishedExpanded") ?: false
        sizeDp = "${resources.configuration.screenWidthDp}x${resources.configuration.screenHeightDp}"
        // Asked on a fresh start only: a redrawn screen (a theme change) does not ask again after a "Don't allow".
        if (
            !BuildConfig.TV_BUILD && savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        )
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9)
        // "Play <book> on Unison": the audiobook whose title or author holds the words asked for (else the last one played) starts.
        val asked = intent?.takeIf { savedInstanceState == null && it.action == android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH }?.let { i ->
            val words = i.getStringExtra(android.app.SearchManager.QUERY).orEmpty().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
            val books = db.books().filter { it.tracks.isNotEmpty() }
            (books.firstOrNull { b -> val hay = (b.title + " " + b.author).lowercase(); words.isNotEmpty() && words.all { it in hay } } ?: books.firstOrNull { it.id == state.active })?.id
        }
        if (asked != null) PlaybackService.send(this, "play", asked)
        // Redrawn (a rotation, a theme or text-size change, or brought back by the system): the same screen, with the
        // screens behind it, the library's search and filter, and how far it was scrolled.
        val before = savedInstanceState?.getStringArrayList("trail")?.takeIf { it.isNotEmpty() }
        // The home-screen widget's cover: this book's player, not playing; handled once, as a fresh start only.
        val widgetBook = intent?.takeIf { savedInstanceState == null && it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }?.getStringExtra(UnisonWidget.EXTRA_PLAYER_BOOK)
        val id = if (before != null) before.last().takeIf { it.startsWith("book:") || it.startsWith("reader:") }?.substringAfter(':') else asked ?: widgetBook ?: intent.getStringExtra("book")
        val b = id?.let { db.load(it) }
        Alignment.autoStart(this, b ?: state.active.takeIf { it.isNotBlank() }?.let { db.load(it) })
        if (before != null) {
            librarySearch = savedInstanceState.getString("librarySearch").orEmpty()
            libraryFilter = savedInstanceState.getString("libraryFilter") ?: libraryFilter
            trail.addAll(before)
            while (trail.isNotEmpty() && !open(trail.last())) trail.removeAt(trail.lastIndex)
            if (trail.isEmpty()) { if (state.serverToken.isBlank() && !state.standalone) signInScreen() else launchHome() }
            else if (trail.last() == before.last()) {
                val y = savedInstanceState.getInt("scroll"); val share = savedInstanceState.getFloat("scrollShare", -1f)
                // Redrawn for another size (a rotation of a comic screen): the same share of the page, not the same pixel offset.
                val resized = savedInstanceState.getString("sizeDp") != sizeDp
                screenScroll?.let { s -> s.post { s.scrollTo(0, if (resized && share >= 0f) (share * (s.getChildAt(0)?.height ?: 0)).toInt() else y) } }
            }
        }
        else if (b != null && widgetBook != null && b.tracks.isNotEmpty()) playerScreen(b)
        else if (b != null) {
            if (intent.getBooleanExtra("read", false)) showReader(b) else details(b)
            if (intent.getBooleanExtra("listen", false)) listen(b)
        } else if (state.serverToken.isBlank() && !state.standalone) signInScreen()
        else launchHome()
        if (link != null) connectByLink(link.getQueryParameter("url"), link.getQueryParameter("token"))
    }

    /**
     * A rotation or other change of size is handled here (the manifest's `configChanges`), so nothing is destroyed: open
     * dialogs and sheets, typed text, expanded sections, fetched lists, the open book and playback all stay, and the
     * views are laid out again for the new size. A change of theme, text size, density or language still redraws the
     * activity through the bundle (`onSaveInstanceState` and the trail), and the comic screens, built and tested on
     * that path, are sent down it for a rotation too.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = "${newConfig.screenWidthDp}x${newConfig.screenHeightDp}"
        if (size == sizeDp) return
        val route = trail.lastOrNull().orEmpty()
        // sizeDp stays the size the views were laid out for until the redrawn activity starts: it is saved with the scroll share.
        if (route == "comics" || route == "comicKept" || route.startsWith("comicSeries:") || route.startsWith("comic:")) { recreate(); return }
        sizeDp = size
        appearanceSheet?.configurationChanged()
        // Insets come again for the new orientation (the cutout and the bars move); the screens' listeners apply them.
        ViewCompat.requestApplyInsets(window.decorView)
        val r = reader
        if (r == null) { keepScrollPlace(); return }
        // The open book: the page (and the sentence it begins with) is kept by the page itself; see reader.js, beginResize.
        pageFrame?.cancelTurn()
        val following = current?.let { b -> state.follow(b.id) && PlaybackService.playingBook() == b.id && PlaybackService.playing() } == true
        r.willResize(following)
        // Fades, strips and the dock are measured: laid again once the shell has its new size.
        readingShell?.afterNextLayout { updateReaderFades() }
    }

    /**
     * Keeps the place in the page showing (`screenScroll`) through a change of its width or height that is about to
     * reflow it, such as a rotation: the same pixel offset would be another place. Call it before the layout that
     * follows. The anchor is the deepest view still on the screen's top edge (down through a few levels of columns, so
     * a row of a long list rather than the whole list), and once the next layout with a new size has run it is
     * scrolled back to the same distance from the top (a view that begins above the top keeps the same share of itself above it).
     */
    internal fun keepScrollPlace(scroll: ScrollView? = screenScroll) {
        val s = scroll ?: return
        val content = s.getChildAt(0) as? ViewGroup ?: return
        if (s.scrollY <= 0) return
        fun topIn(v: View): Int { var y = 0; var p: View = v; while (p !== content) { y += p.top; p = p.parent as? View ?: return Int.MIN_VALUE }; return y }
        var group: ViewGroup = content; var anchor: View? = null; var depth = 0
        while (true) {
            val next = (0 until group.childCount).map { group.getChildAt(it) }.firstOrNull { it.visibility != View.GONE && topIn(it) + it.height > s.scrollY } ?: break
            anchor = next
            // Down through vertical columns, and into the two containers that lay a page out by its width: a columns container
            // is entered (its children are the items) but an item inside it is the anchor, not something within the item.
            val enter = group !is ColumnsLayout && next.let { (it is LinearLayout && it.orientation == LinearLayout.VERTICAL) || it is ColumnsLayout || it is SideBySideLayout }
            if (depth < 4 && enter && next is ViewGroup && next.childCount > 0) { group = next; depth++ } else break
        }
        val a = anchor ?: return
        val off = topIn(a) - s.scrollY
        val above = if (off < 0) -off.toFloat() / a.height.coerceAtLeast(1) else -1f
        val w = s.width; val h = s.height
        val listener = object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (s.width == w && s.height == h) return
                if (s.viewTreeObserver.isAlive) s.viewTreeObserver.removeOnGlobalLayoutListener(this)
                s.post {
                    val top = topIn(a)
                    if (!a.isAttachedToWindow || s.getChildAt(0) !== content || top == Int.MIN_VALUE) return@post
                    s.scrollTo(0, (if (above >= 0f) top + (above * a.height).toInt() else top - off).coerceAtLeast(0))
                }
            }
        }
        s.viewTreeObserver.addOnGlobalLayoutListener(listener)
        // No new size came (the call was for nothing): the listener is not left waiting for some later layout.
        s.postDelayed({ if (s.viewTreeObserver.isAlive) s.viewTreeObserver.removeOnGlobalLayoutListener(listener) }, 1500)
    }

    /** For tests: the route showing, whether the ebook reader is open and on which book, whether its controls show, its page, and the first sentence the page shows. */
    internal fun routeNow() = trail.lastOrNull()
    internal fun readerBookId(): String? = if (reader != null) current?.id else null
    internal fun readerControlsShown() = reader != null && chromeVisible
    internal fun readerView(): FormattedReader? = reader
    internal fun readerFirstSentence(callback: (Int) -> Unit) = reader?.firstSentence(callback) ?: callback(-1)

    /** The widget's cover pressed while the app is open: the same player, still not playing. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.TV_BUILD && intent.action == Intent.ACTION_MAIN && state.serverToken.isNotBlank()) {
            launchHome()
            return
        }
        intent.getStringExtra(UnisonWidget.EXTRA_PLAYER_BOOK)?.let { db.load(it) }?.takeIf { it.tracks.isNotEmpty() }?.let { playerScreen(it) }
    }

    /**
     * A `unisonreader://connect` link asks to point this app at a server with a key. Any page or app can make such a
     * link, so the person is shown where it leads and nothing changes unless they agree. Agreeing is a change of
     * account: what this phone held for the previous server's books is forgotten, as at any other sign-in.
     */
    private fun connectByLink(url: String?, token: String?) {
        if (url.isNullOrBlank() || token.isNullOrBlank()) { intent.data = null; return }
        val address = ServerClient.normalize(url)
        val host = Uri.parse(address).host ?: address
        val plain = address.startsWith("http://")
        UnisonDialogBuilder(this).setTitle("Connect to $host?")
            .setMessage("A link asks this app to use the server at $address" + (if (plain) ", over a connection that is not encrypted" else "") + ".\n\nOnly continue if you were expecting this. Your books and places would then come from that server, and what this phone holds for the current server's books is forgotten.")
            .setPositiveButton("Connect") { _, _ ->
                identityEpoch++
                libraryGeneration++
                PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java))
                state.forgetPersonalState()
                PodcastStore.of(this).forget()
                unlinkHouseholdLink()
                videoScreens.store.forget()
                state.serverUrl = address; state.serverToken = token; state.serverUser = ""; state.serverRole = ""
                state.activeAccountId = 0L; state.activeViewerId = 0L; state.ownAccount = true; state.viewerSwitchInProgress = false
                state.lastAccount = ""; state.standalone = false
                serverWorks = null; serverShelf = null; serverSeriesProgress = null; serverLists = null; shelfReconciled = false; statsLine = null; statsLineAt = 0L; genreCache.clear(); worksSeen.clear(); serverFetchedAt = 0L
                val reqEpoch = identityEpoch
                val newClient = Server.client(state)
                if (newClient != null) kotlin.concurrent.thread {
                    val vc = videoScreens.store.client(state)?.takeIf { it.token == token }
                    val hh = vc?.let { runCatching { it.household() }.getOrNull() }
                    if (reqEpoch == identityEpoch) syncAccountIdentityFromHousehold(hh, newClient)
                    runOnUiThread {
                        if (!gone() && reqEpoch == identityEpoch && routeNow() == "settings") settings()
                    }
                }
                note("Connected to $host"); library()
            }
            .setNegativeButton("Cancel", null)
            // Answered (either button, or Back): the link is spent. A window torn down by a destroy does not call this, so the redrawn screen asks again.
            .setOnDismissListener { intent.data = null; linkAsked = false }
            .show()
        linkAsked = true
    }
    /** Whether the connect-by-link question is showing (the link itself is never saved: it stays on the intent). */
    private var linkAsked = false
    internal var signInDraft: Array<String>? = null
    /** The sign-in screen's typed address and name (never the password) and whether the address field is open; null off that screen. */
    internal var signInNow: (() -> Array<String>)? = null
    /** The size the screen was last laid out for, in dp: a configuration change that moves neither is not a rotation. */
    private var sizeDp = ""

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("attach", attach)
        out.putBoolean("linkAsked", linkAsked); out.putBoolean("finishedExpanded", finishedExpanded)
        if (trail.lastOrNull() == "signin") signInNow?.invoke()?.let { out.putStringArray("signinDraft", it) }
        out.putStringArrayList("trail", ArrayList(trail))
        out.putString("librarySearch", librarySearch); out.putString("libraryFilter", libraryFilter)
        out.putInt("scroll", if (reader == null) screenScroll?.scrollY ?: 0 else 0)
        out.putString("sizeDp", sizeDp)
        out.putFloat("scrollShare", screenScroll?.let { s -> val h = s.getChildAt(0)?.height ?: 0; if (reader == null && h > 0) s.scrollY.toFloat() / h else -1f } ?: -1f)
    }

    /**
     * The screens the person came through, oldest first, each as a route that `open` can draw again; the last is the
     * one showing. Back (the key, the gesture and every on-screen arrow) returns to the one before, wherever that was.
     */
    private val trail = ArrayList<String>()
    /** How far each screen left behind was scrolled, so coming back lands where the person was. */
    private val scrolls = HashMap<String, Int>()
    private val browseFocus = HashMap<String, String>()
    private var restoreBrowse: Pair<String, String>? = null
    internal var screenScroll: ScrollView? = null
    private var librarySearch = ""

    /**
     * Called first by every screen. A screen already on the trail is returned to (what was above it is dropped), so a
     * screen that sends the person "up" needs no knowledge of how they arrived; a new screen goes on top; a screen
     * redrawing itself changes nothing.
     */
    internal fun arrive(route: String) {
        val leaving = trail.lastOrNull()
        if (leaving != null && leaving != route) screenScroll?.let { scroll ->
            scrolls[leaving] = scroll.scrollY
            if (BuildConfig.TV_BUILD) {
                browseFocus.remove(leaving)
                val view = scroll.findFocus()
                if (view?.parent is BrowseGrid) (view.tag as? String)?.let { browseFocus[leaving] = it }
            }
        }
        val signedOut = state.serverToken.isBlank() && !state.standalone
        if (route == "library" || route == "comics" || route in setOf("watchHome", "watchMovies", "watchTv", "watchCollections") || (route == "signin" && signedOut)) { trail.clear(); trail.add(route); return }
        val at = trail.indexOf(route)
        if (at >= 0) { while (trail.size > at + 1) trail.removeAt(trail.lastIndex); return }
        // Opened straight from outside (a widget, a notification): the library is behind it.
        if (trail.isEmpty() && !signedOut) trail.add("library")
        // The reader always has its book's page behind it.
        if (route.startsWith("reader:")) { val page = "book:" + route.substringAfter(':'); if (page !in trail) trail.add(page) }
        // One year of the statistics replaces another.
        if (route.startsWith("year:") && trail.lastOrNull()?.startsWith("year:") == true) trail.removeAt(trail.lastIndex)
        // Skipping between podcast episodes keeps the player as one Back step.
        if (route.startsWith("podcastPlayer:") && trail.lastOrNull()?.startsWith("podcastPlayer:") == true) trail.removeAt(trail.lastIndex)
        // A comic's reader has its series page behind it, and another issue opened from the reader replaces it.
        if (route.startsWith("comic:")) {
            if (trail.lastOrNull()?.startsWith("comic:") == true) trail.removeAt(trail.lastIndex)
            // Opened from if (BuildConfig.TV_BUILD) "Comics on this TV" else "Comics on this phone", Back returns there, not to a series page that may need the server.
            if (trail.lastOrNull() != "comicKept") comicScreens.seriesOf(route.substringAfter(':').substringBefore('|'))?.let { s -> if (trail.none { t -> t.substringBefore('|') == "comicSeries:$s" }) trail.add("comicSeries:$s") }
        }
        trail.add(route)
    }

    /** The route is the screen showing; `behind` goes under it on the trail when it is not there yet (the comic reader learns its series late). */
    internal fun placeBehind(route: String, behind: String) {
        if (trail.lastOrNull() == route && behind !in trail && trail.getOrNull(trail.lastIndex - 1) != "comicKept") trail.add(trail.lastIndex, behind)
    }

    /** True when the screen showing was opened from "Comics on this phone" (the comic reader then goes back there, not to a series page). */
    internal fun openedFromComicsTab() = trail.getOrNull(trail.lastIndex - 1) == "comics"

    internal fun openedFromKept() = trail.getOrNull(trail.lastIndex - 1) == "comicKept"

    /** Draws the screen a route names. False when it can no longer be shown (its book is gone from this device). */
    internal fun open(route: String): Boolean {
        val arg = route.substringAfter(':', "")
        fun book() = db.load(arg.substringBefore('|'))
        when (route.substringBefore(':')) {
            "library" -> library()
            "signin" -> signInScreen()
            "shelf" -> shelfPage()
            "series" -> seriesPage(unformat(arg), formatOf(arg) ?: seriesFmt(unformat(arg)))
            "author" -> authorPage(unformat(arg), formatOf(arg) ?: authorFmt(unformat(arg)))
            "genre" -> genrePage(unformat(arg), formatOf(arg) ?: state.lastFormat)
            "narrator" -> narratorPage(arg)
            "player" -> { val b = book() ?: return false; if (b.tracks.isEmpty()) return false; playerScreen(b) }
            "work" -> workDetail(serverWorks?.firstOrNull { it.id == arg } ?: worksSeen[arg] ?: return false)
            "book" -> details(book() ?: return false)
            "reader" -> { val b = book() ?: return false; if (b.passages.isEmpty()) return false; showReader(b) }
            "marks" -> marksScreen(book() ?: return false)
            "overview" -> syncOverview(book() ?: return false)
            "search" -> searchScreen(book() ?: return false, arg.substringAfter('|') == "true")
            "allMarks" -> allMarksScreen()
            "settings" -> settings()
            "style" -> styleScreen()
            "stats" -> statsScreen()
            "year" -> yearScreen(arg.toIntOrNull())
            "downloads" -> downloadsScreen()
            "devices" -> devicesScreen()
            "users" -> usersScreen()
            "journal", "lists" -> journalScreen()
            "comics" -> comicScreens.comicsScreen()
            "comicSeries" -> comicScreens.seriesScreen(arg.substringBefore('|'), arg.substringAfter('|', ""))
            "comicKept" -> comicScreens.keptScreen()
            "comic" -> comicScreens.comicReader(arg.substringBefore('|'), arg.substringAfter('|', "").toIntOrNull())
            "podcastShow" -> podcastScreens.showScreen(arg)
            "podcastPlayer" -> podcastScreens.playerScreen(arg)
            "watchHome" -> videoScreens.watchHomeScreen()
            "watchDiscover" -> videoScreens.discoveryScreen()
            "watchDiscoverActivity" -> videoScreens.discoveryActivityScreen(section = arg.ifBlank { "saved" })
            "watchDiscoverDetail" -> videoScreens.openDiscoveryDetailByKey(arg)
            "watchDiscoverItem" -> videoScreens.discoveryScreen()
            "watchRequests" -> videoScreens.discoveryScreen(requests = true)
            "watchRecent" -> videoScreens.recentScreen()
            "watchMovies" -> videoScreens.moviesScreen()
            "watchTv" -> videoScreens.tvScreen()
            "watchCollections" -> videoScreens.collectionsScreen()
            "watchCollection" -> videoScreens.collectionDetailScreen(arg)
            "watchDetail" -> videoScreens.detailScreen(arg)
            "watchStats" -> videoScreens.statsScreen()
            "list" -> listScreen(arg)
            "wanted" -> wantedScreen()
            "lookup" -> lookupScreen()
            "found" -> { if (lookupHits.getOrNull(arg.toIntOrNull() ?: -1) == null) return false; foundScreen(arg.toInt()) }
            else -> return false
        }
        return true
    }

    /** Back: the screen before this one, scrolled as it was left. With nothing behind, `otherwise` (a screen's own parent) or out of the app. */
    internal fun goBack(otherwise: (() -> Unit)? = null) {
        while (trail.size > 1) {
            trail.removeAt(trail.lastIndex)
            val to = trail.last()
            restoreBrowse = browseFocus.remove(to)?.let { to to it }
            if (open(to)) { val y = scrolls[to] ?: 0; if (y > 0) screenScroll?.let { s -> s.post { s.scrollTo(0, y) } }; return }
        }
        if (BuildConfig.TV_BUILD && state.serverToken.isNotBlank() && trail.lastOrNull().orEmpty().substringBefore(':') in setOf("watchMovies","watchTv","watchCollections","watchDiscover","watchRequests","watchDiscoverActivity","library","comics")) {
            launchHome()
            return
        }
        if (otherwise != null) { trail.clear(); otherwise() } else finish()
    }

    internal fun refreshTvAfterPlayer() {
        val route = routeNow() ?: return
        onScreenResume = {
            onScreenResume = null
            if (routeNow() == route) open(route)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        comicScreens.resumed()
        handler.post(tick)
        handler.post(followTick)
        playerUpdate?.let { handler.removeCallbacks(it); handler.post(it) }
        screenRefresh?.let { handler.removeCallbacks(it); handler.postDelayed(it, 15_000) }
        if (VideoPlayerActivity.consumeViewerSelectionRequired()) {
            videoScreens.watchHomeScreen()
        } else {
            PlaybackService.pendingPodcastConflict()?.let { askPodcastConflict(it) }
            if (wasPaused) {
                wasPaused = false
                onScreenResume?.invoke()
            }
        }
        // Whatever was changed without a connection goes up when the app comes forward.
        settleInBackground()
    }

    /** Sends what this phone owes the server, off the main thread; a failure (no connection) is logged and the entries stay owed. */
    private fun settleInBackground() { kotlin.concurrent.thread { settleNow() } }
    private fun settleNow() { runCatching { Server.settle(this) }.onFailure { android.util.Log.w("Unison", "Sending what is owed failed", it) } }

    override fun onPause() {
        activityResumed = false
        wasPaused = true
        // The reading session pauses with the app; what is read after resuming counts towards a new one.
        if (readingBook != null) { closeReading(); current?.let { b -> if (reader != null) { readingBook = b.id; readStart = System.currentTimeMillis(); readMs = 0; readPassage = state.passage(b.id); pagesTurned = 0 } } }
        settleInBackground()
        current?.id?.let { id -> if (state.serverWork(id) != null) kotlin.concurrent.thread { runCatching { Server.push(this, id) }.onFailure { android.util.Log.w("Unison", "Sending the place failed", it) } } }
        handler.removeCallbacks(tick)
        handler.removeCallbacks(followTick)
        playerUpdate?.let { handler.removeCallbacks(it) }
        screenRefresh?.let { handler.removeCallbacks(it) }
        super.onPause()
    }

    /** Five times a second while following narration: move the highlight (and the page) as the audio reaches each sentence, leading by a quarter second so page turns land on time. */
    private val followTick = object : Runnable {
        override fun run() {
            val b = current
            if (b != null && reader != null && state.follow(b.id) && PlaybackService.playingBook() == b.id && PlaybackService.playing()) {
                // Smooth follow engages as soon as narration is heard to be playing, not on the slower chrome tick.
                applyFollowScroll(b, true)
                val pos = PlaybackService.livePosition()
                if (pos >= 0) {
                    var a = db.atTime(b.id, pos)
                    if (a != null && pos >= a.end - 250) db.atTime(b.id, a.end)?.let { a = it }
                    val p = a?.passage
                    // The sentence narration starts with was placed before the audio began, so it is
                    // not yet highlighted: highlight it now rather than waiting for the next one.
                    if (p != null && (p != lastPosition || !highlighted)) { state.audio(b.id, pos, p); goTo(p) }
                }
            }
            handler.postDelayed(this, 200)
        }
    }

    override fun onStop() {
        comicScreens.stopped()
        super.onStop()
    }

    override fun onDestroy() {
        if (BuildConfig.TV_BUILD) { videoScreens.closeTvEpisodes(); videoScreens.closeTvSearch() }
        comicScreens.destroyed()
        coverPool.shutdownNow()
        // Nothing this instance scheduled (the ticks, the overview's refresh, a delayed refresh) runs on after it: they would hold its views and a database connection.
        handler.removeCallbacksAndMessages(null)
        PlaybackService.placeAsker = null
        reader?.destroy()
        db.close()
        super.onDestroy()
    }

    internal fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    internal fun label(text: String, size: Float = 16f) = ui.text(text, size).apply {
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun button(text: String, action: () -> Unit) = ui.button(text, false, action)

    /** Where the system Back key goes from a screen that is not a book's; set by the page header. */
    internal var backTarget: (() -> Unit)? = null

    /** The bar along the bottom of every ordinary screen (Home, Library), and above it what is playing. */
    private var navBar: LinearLayout? = null
    /** The box that holds the mini player (when showing) and the bottom bar, for the layout audit; null without bars. */
    internal fun bottomBox(): View? = navBar?.parent as? View
    private var miniBar: LinearLayout? = null
    private var miniBarBook: Book? = null
    private var miniBarPodcastId: String? = null
    /** Home only: the book of the Listening card (or the card for both), null when no card offers listening. The mini player keeps out of the way while it shows that same book, until that book has played or started on this visit. */
    private var listeningCardBookId: String? = null
    private var listeningCardPodcastId: String? = null
    private var miniBarShown = false
    private var miniBarCover: FrameLayout? = null
    private var miniBarTitle: TextView? = null
    private var miniBarLine: TextView? = null
    private var miniBarTime: TextView? = null
    private var miniBarPlay: ImageButton? = null
    private var playerUpdate: Runnable? = null

    internal fun launchHome() {
        if (BuildConfig.TV_BUILD) videoScreens.watchHomeScreen() else library()
    }

    internal fun goHome() { librarySearch = ""; state.libraryTab = "shelf"; library() }
    /** eBooks or Audiobooks ("ebooks" or "audio"): the sub-view it was left on comes back; the filter starts again when the section changes. */
    private fun goSection(tab: String) {
        librarySearch = ""
        if (state.libraryTab != tab) { libraryFilter = "all" }
        state.libraryTab = tab; library()
    }
    /** Back from a person, series or genre page: the section and the sub-view it belongs to. */
    private fun backToSection(fmt: String, view: String) { state.libraryTab = if (fmt == "audio") "audio" else "ebooks"; state.subView(fmt, view); library() }

    /** Home, eBooks and Audiobooks (and Comics when the server has comics), on every ordinary screen. Home is the shelf (what is being read and listened to); the two sections are the whole collection by format. Journal is not a tab: it opens from the top bar, and while it shows no tab is selected. */
    private fun bottomBar(): LinearLayout {
        val last = trail.lastOrNull().orEmpty()
        val route = last.substringBefore(':')
        val pageFormat = formatOf(last.substringAfter(':', ""))
        val sectionOfFormat = if ((pageFormat ?: state.lastFormat) == "audio") "audio" else "ebooks"
        val inWatch = videoScreens.isWatchRoute(last)
        val section = if (inWatch) {
            when (route) {
                "watchHome", "watchRecent", "watchDiscover", "watchRequests" -> "watchHome"
                "watchMovies" -> "watchMovies"
                "watchTv" -> "watchTv"
                "watchCollections", "watchCollection" -> "watchCollections"
                else -> ""
            }
        } else when {
            route == "library" -> when (state.libraryTab) { "ebooks" -> "ebooks"; "audio" -> "audio"; else -> "home" }
            route in setOf("comics", "comicSeries", "comic") -> "comics"
            route in setOf("journal", "lists", "list", "wanted", "lookup", "found") -> ""
            // Highlights, statistics and the year are under Journal (no tab selected) when the person came from it, else they belong to wherever they came from (Home's stats row).
            route in setOf("allMarks", "stats", "year") -> if (trail.any { it == "journal" || it == "lists" }) "" else "home"
            route == "shelf" -> "home"
            route == "book" -> when (state.libraryTab) { "ebooks" -> "ebooks"; "audio" -> "audio"; else -> "home" }
            route in setOf("narrator", "podcastShow") -> "audio"
            route in setOf("series", "author", "genre") -> sectionOfFormat
            route in setOf("work", "kind") -> if (state.lastFormat == "audio") "audio" else "ebooks"
            else -> ""
        }
        val bar = ui.column()
        when (ui.style) {
            "index" -> bar.addView(View(this).apply { setBackgroundColor(ui.heading) }, LinearLayout.LayoutParams(-1, dp(1)))
            "kinetic" -> bar.addView(View(this).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(-1, dp(2)))
            "deck" -> { bar.setBackgroundColor(ui.surface); bar.elevation = dp(4).toFloat() }
            "atmos" -> Unit
            else -> ui.rule(bar)
        }
        val tabLabels = ArrayList<TextView>()
        val row = TabRow(this, dp(168), tabLabels)
        if (ui.style == "default" && ui.isDark) bar.setBackgroundColor(Color.rgb(11, 21, 30))
        fun item(key: String, icon: String, label: String, action: () -> Unit) {
            val on = section == key
            val cell = ui.column().apply {
                gravity = Gravity.CENTER; isClickable = true; isSelected = on; setPadding(0, 0, 0, dp(8))
                contentDescription = label; setOnClickListener { action() }
            }
            ui.remoteFocus(cell)
            val tabColor = if (on) ui.accent else ui.muted
            cell.addView(View(this).apply { if (on) setBackgroundColor(tabColor) },
                LinearLayout.LayoutParams(dp(42), dp(3)).apply { bottomMargin = dp(5) })
            cell.addView(ImageView(this).apply {
                setImageDrawable(BookishIcon(icon, tabColor))
            }, LinearLayout.LayoutParams(dp(24), dp(24)))
            cell.addView(ui.text(label, 12f).apply {
                gravity = Gravity.CENTER; maxLines = 1; setTextColor(tabColor); setPadding(0, dp(6), 0, 0)
                if (on) typeface = if (ui.style == "kinetic") ui.mono else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else if (ui.style == "kinetic") typeface = ui.mono
                tabLabels.add(this)
            })
            row.addView(cell)
        }
        if (inWatch) {
            item("watchHome", "watch", "Theater") { videoScreens.watchHomeScreen() }
            item("watchMovies", "movies", "Movies") { videoScreens.moviesScreen() }
            item("watchTv", "tv", "TV Shows") { videoScreens.tvScreen() }
            item("watchCollections", "collections", "Collections") { videoScreens.collectionsScreen() }
        } else {
            item("home", "home", "Home") { goHome() }
            item("ebooks", "book", "eBooks") { goSection("ebooks") }
            item("audio", "headphones", "Audiobooks") { goSection("audio") }
            if (comicScreens.enabled) item("comics", "comics", "Comics") { comicScreens.comicsScreen() }
        }
        if (ui.style == "atmos") {
            val dock = FrameLayout(this).apply {
                background = ui.cardBg(ui.surface, 8, 1)
                setPadding(dp(6), dp(2), dp(6), dp(2))
            }
            dock.addView(row, FrameLayout.LayoutParams(-1, -2))
            bar.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), dp(4), dp(12), dp(8)) })
        } else {
            bar.addView(row)
        }
        return bar
    }

    /** What is playing (or paused in the player), one tap from its own screen. Hidden until the player holds a book. */
    private fun miniPlayer(): LinearLayout {
        // At most 672 dp (four 168 dp tabs) wide, in the middle of the screen.
        val bar = ui.cappedRow(672).apply { visibility = View.GONE; background = ui.shape(ui.surface, 14); setPadding(dp(8), dp(6), dp(4), dp(6)); isClickable = true; contentDescription = "Open audio player"; setOnClickListener { miniBarPodcastId?.let { podcastScreens.playerScreen(it) } ?: miniBarBook?.let { playerScreen(it) } } }
        miniBarCover = FrameLayout(this).also { bar.addView(it, LinearLayout.LayoutParams(dp(32), dp(48))) }
        val texts = ui.column().apply { setPadding(dp(12), 0, dp(4), 0) }
        miniBarTitle = ui.text("", 15f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }.also { texts.addView(it) }
        // The chapter name gives way with an ellipsis; the time (and "paused") is never cut.
        miniBarLine = ui.text("", 12f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        miniBarTime = ui.text("", 12f).apply { setTextColor(ui.muted); maxLines = 1 }
        texts.addView(GivingWayRow(this).apply { setPadding(0, dp(4), 0, 0); addView(miniBarLine); addView(miniBarTime) })
        bar.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        miniBarPlay = ui.icon("play", "Play audio") {
            if (miniBarPodcastId != null) { PlaybackService.sendPodcast(this, "podcast_toggle"); refreshMiniBar(); handler.postDelayed({ refreshMiniBar() }, 200) }
            else miniBarBook?.let { PlaybackService.send(this, "toggle", it.id); refreshMiniBar(); handler.postDelayed({ refreshMiniBar() }, 200) }
        }.also { bar.addView(it) }
        miniBar = bar; miniBarBook = null; miniBarPodcastId = null
        refreshMiniBar()
        return bar
    }

    /**
     * A play button's face. It turns to pause on the press itself, with a ring turning round it until the sound comes,
     * so a press is seen at once while a book takes its seconds to start; pressing again takes the start back.
     */
    private fun showPlay(button: android.widget.ImageButton, bookId: String, color: Int) {
        val playing = PlaybackService.playingBook() == bookId && PlaybackService.playing()
        val face = if (playing) "pause" else if (PlaybackService.starting(bookId)) "starting" else "play"
        if (button.tag == face) return
        button.tag = face
        button.setImageDrawable(BookishIcon(if (face == "play") "play" else "pause", color))
        button.foreground = if (face == "starting") BookishRing(color, dp(4), dp(2).toFloat()) else null
        button.contentDescription = if (face == "play") "Play audiobook" else "Pause audiobook"
    }

    private fun refreshMiniBar() {
        val bar = miniBar ?: return
        if (videoScreens.isWatchRoute(trail.lastOrNull().orEmpty())) { if (bar.visibility != View.GONE) bar.visibility = View.GONE; return }
        val pod = PlaybackService.playingPodcast()
        if (pod != null) {
            miniBarBook = null
            if (miniBarPodcastId != pod.episodeId) {
                miniBarPodcastId = pod.episodeId
                miniBarCover?.let { it.removeAllViews(); it.addView(podcastScreens.coverSlot(pod.showId, pod.hasCover, pod.showTitle, 32, fitHeight = true), FrameLayout.LayoutParams(-1, -1)) }
                miniBarTitle?.text = pod.episodeTitle
            }
            val playing = PlaybackService.playing()
            val starting = PlaybackService.podcastStarting(pod.episodeId)
            if (playing || starting) miniBarShown = true
            if (listeningCardPodcastId == pod.episodeId && !miniBarShown) { if (bar.visibility != View.GONE) bar.visibility = View.GONE; return }
            val position = PlaybackService.podcastPosition()
            miniBarLine?.text = pod.showTitle
            miniBarTime?.text = (if (pod.showTitle.isNotBlank()) "  ·  " else "") + Alignment.clock(position) + if (playing || starting) "" else "  ·  paused"
            miniBarPlay?.let { btn ->
                val face = if (playing) "pause" else if (starting) "starting" else "play"
                if (btn.tag != face) {
                    btn.tag = face
                    btn.setImageDrawable(BookishIcon(if (face == "play") "play" else "pause", ui.ink))
                    btn.foreground = if (face == "starting") BookishRing(ui.ink, dp(4), dp(2).toFloat()) else null
                    btn.contentDescription = if (face == "play") "Play podcast" else "Pause podcast"
                }
            }
            if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
            return
        }
        miniBarPodcastId = null
        val id = PlaybackService.playingBook()
        if (id == null) { if (bar.visibility != View.GONE) bar.visibility = View.GONE; miniBarBook = null; return }
        var b = miniBarBook
        if (b?.id != id) {
            b = db.load(id) ?: return
            miniBarBook = b
            miniBarCover?.let { it.removeAllViews(); it.addView(ui.cover(b, 32, 48, listening = true), FrameLayout.LayoutParams(-1, -1)) }
            miniBarTitle?.text = b.title
        }
        val playing = PlaybackService.playing()
        if (playing || PlaybackService.starting(b.id)) miniBarShown = true
        if (listeningCardBookId == b.id && !miniBarShown) { if (bar.visibility != View.GONE) bar.visibility = View.GONE; return }
        val position = PlaybackService.livePosition().takeIf { it >= 0 } ?: state.audio(b.id)
        val chapterName = b.chapters.lastOrNull { it.start <= position }?.title?.trim()?.takeIf { it.isNotBlank() }
        miniBarLine?.text = chapterName.orEmpty()
        miniBarTime?.text = (if (chapterName != null) "  ·  " else "") + Alignment.clock(position) + if (playing || PlaybackService.starting(b.id)) "" else "  ·  paused"
        miniBarPlay?.let { showPlay(it, b.id, ui.ink) }
        if (bar.visibility != View.VISIBLE) bar.visibility = View.VISIBLE
    }

    internal fun screen(title: String, scroll: Boolean = true, bars: Boolean = true): LinearLayout {
        comicScreens.leaveReader()
        closeReading(); backTarget = null; onSettings = false
        playerUpdate?.let { handler.removeCallbacks(it) }; playerUpdate = null
        pageFrame?.cancelTurn(); reader?.destroy(); reader = null; pageFrame = null
        readingShell = null; fadeTop = null; fadeBottom = null; fadePaper = null; readingChrome = null; readingFooter = null; chapterLabel = null
        miniTime = null; miniPlay = null; followButton = null; detailStatus = null; syncLine = null
        listenButton = null; bottomChrome = null
        syncLines.clear(); redisplay = null; overviewRefresh?.let { handler.removeCallbacks(it) }; overviewRefresh = null; screenRefresh?.let { handler.removeCallbacks(it) }; screenRefresh = null; onScreenResume = null; swipeRefresh = null; signInNow = null
        listeningDock = null; dockTime = null; dockPause = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = -1f }
        val outer = ui.column().apply { setBackgroundColor(ui.paper) }
        root = ui.column()
        outer.addView(root, LinearLayout.LayoutParams(-1, 0, 1f))
        // Signed out there is nowhere to go yet; the player has the whole screen to itself.
        val routeHead = trail.lastOrNull().orEmpty().substringBefore(':')
        val tvVideo = BuildConfig.TV_BUILD && videoScreens.isWatchRoute(trail.lastOrNull().orEmpty())
        val tvLibrary = BuildConfig.TV_BUILD && routeHead in setOf("library", "comics")
        val tvRoot = tvVideo && routeHead in setOf("watchHome","watchMovies","watchTv","watchCollections","watchDiscover","watchDiscoverActivity","watchRequests")
        // Fire OS can omit the inset callback when both system bars are absent.
        val shelfHome = !isTvUiMode && routeNow() == "library" && state.libraryTab == "shelf"
        val horizontalInset = if (isTvUiMode) TvStyle.inset else if (shelfHome) 0 else 24
        val topInset = if (isTvUiMode) 24 else 12
        val bottomOverscan = if (isTvUiMode) 24 else 12
        if (BuildConfig.TV_BUILD) root.setPadding(dp(horizontalInset),dp(topInset),dp(horizontalInset),dp(bottomOverscan))
        if (tvRoot || tvLibrary) root.addView(tvHeader(tvRoot))
        val withBars = !tvVideo && bars && (state.serverToken.isNotBlank() || state.standalone)
        navBar = null; miniBar = null; miniBarBook = null; miniBarPodcastId = null; listeningCardBookId = null; listeningCardPodcastId = null; miniBarShown = false
        // The mini player and the bottom bar sit in one box, so that the box can go while the keyboard is up.
        val bottomBox = ui.column()
        var mini: View? = null
        if (withBars) {
            mini = miniPlayer().also { bottomBox.addView(it, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(12), 0, dp(12), dp(8)); gravity = Gravity.CENTER_HORIZONTAL }) }
            if (!BuildConfig.TV_BUILD) navBar = bottomBar().also { bottomBox.addView(it) }
            outer.addView(bottomBox)
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { _, insets ->
            val edges = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            // With the keyboard up the window is not resized for it (the app draws edge to edge): the page ends at the keyboard's top
            // and the bars below it are out of the way, so the field being typed in stays in view.
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val typing = keyboard > edges.bottom
            root.setPadding(dp(horizontalInset) + edges.left, edges.top + dp(topInset), dp(horizontalInset) + edges.right, if (typing) keyboard else if (withBars && !isTvUiMode) 0 else edges.bottom + dp(bottomOverscan))
            bottomBox.visibility = if (typing) View.GONE else View.VISIBLE
            navBar?.setPadding(edges.left, 0, edges.right, edges.bottom)
            (mini?.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.leftMargin != dp(12) + edges.left || lp.rightMargin != dp(12) + edges.right) { lp.setMargins(dp(12) + edges.left, 0, dp(12) + edges.right, dp(8)); mini?.layoutParams = lp }
            }
            if (typing) outer.post { currentFocus?.let { f -> if (f.isAttachedToWindow) f.requestRectangleOnScreen(android.graphics.Rect(0, 0, f.width, f.height), false) } }
            insets
        }
        setContentView(outer)
        // A root attached after the first one receives no inset pass on its own.
        ViewCompat.requestApplyInsets(outer)
        WindowInsetsControllerCompat(window, outer).apply {
            show(WindowInsetsCompat.Type.systemBars())
            isAppearanceLightStatusBars = !ReadingColors.dark(this@MainActivity)
            isAppearanceLightNavigationBars = !ReadingColors.dark(this@MainActivity)
        }
        if (title.isNotBlank()) { root.addView(ui.text(title, 30f, true)); ui.space(root, 16) }
        val body = if (BuildConfig.TV_BUILD || isTvUiMode && videoScreens.isWatchRoute(trail.lastOrNull().orEmpty())) ui.column() else FitColumn(this)
        screenScroll = null
        if (scroll) {
            val sv = FitScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                if (withBars && !isTvUiMode) { setPadding(0, 0, 0, dp(16)); clipToPadding = false }
                addView(body)
                screenScroll = this
            }
            val sw = androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this).apply {
                isEnabled = false
                setColorSchemeColors(ui.accent)
                setProgressBackgroundColorSchemeColor(ui.surface)
                addView(sv, ViewGroup.LayoutParams(-1, -1))
            }
            swipeRefresh = sw
            root.addView(sw, LinearLayout.LayoutParams(-1, 0, 1f))
        } else root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        return body
    }

    private fun row(parent: LinearLayout, vararg buttons: View) {
        val r = LinearLayout(this)
        buttons.forEach {
            r.addView(
                it,
                LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) },
            )
        }
        parent.addView(r)
    }

    internal fun alert(message: String) {
        UnisonDialogBuilder(this).setMessage(message).setPositiveButton("OK", null).show()
    }

    private enum class Readiness { READY, PREPARING, MISSING }

    /** A completed sync that matched almost nothing usually means the ebook and audiobook are different books. */
    private fun poorlyMatched(b: Book) = b.passages.isNotEmpty() && db.anchorCount(b.id) * 5 < b.passages.size

    private fun readiness(b: Book): Readiness = when {
        b.passages.isEmpty() || b.tracks.isEmpty() -> Readiness.MISSING
        // A book from the server arrives with the server's alignment; the device never syncs it itself.
        state.serverWork(b.id) != null -> if (db.anchorCount(b.id) > 0 && !state.syncPending(b.id)) Readiness.READY else Readiness.PREPARING
        db.prep(b.id).second == "Synced" && getSharedPreferences("alignment-versions", 0).getInt(b.id, 0) == Alignment.VERSION && !poorlyMatched(b) -> Readiness.READY
        else -> Readiness.PREPARING
    }

    /** The one line under a book that says what it needs or how far along it is. */
    private fun shelfLine(b: Book): String = when (readiness(b)) {
        // A server book with one half is whole as it is; only a book imported here can be given its other half on the phone.
        Readiness.MISSING -> if (state.serverWork(b.id) != null) (if (b.passages.isEmpty()) "Audiobook · no ebook on your server" else "Ebook · no audiobook on your server") else if (b.passages.isEmpty()) "Needs the ebook to sync" else "Needs an audiobook to sync"
        else -> syncSummary(b)
    }

    /** The same state as [shelfLine] in a form that fits one line: the narrow column beside the cover on Home and the library's list rows. */
    private fun shortLine(b: Book): String {
        val server = state.serverWork(b.id) != null
        if (readiness(b) == Readiness.MISSING) return if (server) (if (b.passages.isEmpty()) "Audiobook only" else "Ebook only") else if (b.passages.isEmpty()) "Needs the ebook" else "Needs an audiobook"
        val p = db.prep(b.id)
        val percent = Figures.percent(p.first, b.duration)
        val matched = Figures.percent(db.anchorCount(b.id), b.passages.size)
        return when {
            server && state.syncPending(b.id) && state.syncFailed(b.id).isNotEmpty() -> state.syncFailed(b.id)
            server && state.syncPending(b.id) -> "Syncing · $matched% matched"
            server -> if (db.anchorCount(b.id) > 0) "Synced · ${if (state.serverDownloaded(b.id)) "downloaded" else "streaming"}" else "Waiting for the server's sync"
            PreparationService.running && PreparationService.bookId == b.id -> p.second.ifBlank { "Syncing" }
            p.second == "Synced" && poorlyMatched(b) -> "Only $matched% matched"
            p.second == "Synced" -> "Synced"
            p.second.startsWith("Paused") -> "Sync paused · $percent%"
            p.first > 0 -> "Partly synced · $percent%"
            else -> "Not synced yet"
        }
    }

    // ---- The library: My shelf, the whole collection, series and authors. Server data is cached per session.
    private var libraryFilter = "all"
    private val genreCache = HashMap<String, List<ServerClient.GenreSummary>>()
    private val genreFetched = HashMap<String, Long>()
    private var genreError: String? = null
    private var finishedExpanded = false
    internal var serverWorks: List<ServerClient.Work>? = null
    private var serverSeriesList: List<ServerClient.SeriesSummary>? = null
    private var serverAuthorsList: List<ServerClient.PersonSummary>? = null
    internal var serverFetchedAt = 0L
    private var serverError: String? = null
    @Volatile internal var identityEpoch = 0
    internal var libraryGeneration = 0
    internal var shelfReconciled = false

    /**
     * Runs off-main-thread BEFORE `client.selectViewer()` commits on a shared token: persists the durable
     * switch-in-progress marker, bumps `identityEpoch`, and clears personal state so neither concurrent threads
     * nor a process kill can leak the outgoing viewer's state into the incoming viewer's account.
     */
    internal fun prepareSharedViewerSwitch() {
        state.viewerSwitchInProgress = true
        identityEpoch++
        libraryGeneration++
        state.forgetPersonalState()
        PodcastStore.of(this).forget()
        state.activeViewerId = 0L
        state.lastAccount = ""
    }

    /** Refreshes `serverUser`, `serverRole`, `activeAccountId`, `activeViewerId`, `ownAccount`, and `lastAccount` from `/api/me` + `/api/household`. */
    internal fun syncAccountIdentityFromHousehold(household: VideoClient.Household?, serverClient: ServerClient? = Server.client(state)) {
        val me = serverClient?.let { runCatching { it.me() }.getOrNull() }
        if (me != null) {
            state.serverUser = me.name
            state.serverRole = me.role
            if (state.activeAccountId == 0L) state.activeAccountId = me.id
        }
        if (household != null) {
            state.activeAccountId = household.accountId
            state.activeViewerId = household.activeId
            state.ownAccount = household.ownAccount
            if (household.activeId != 0L) {
                val activeProfile = household.profiles.firstOrNull { it.id == household.activeId }
                if (me == null && activeProfile != null) state.serverUser = activeProfile.name
                state.serverRole = if (household.admin) "admin" else "member"
                val key = IdentityRules.accountKey(state.serverUrl, state.serverUser, household.accountId, household.activeId)
                if (key.isNotBlank()) state.lastAccount = key
            } else {
                state.lastAccount = ""
            }
        } else {
            state.ownAccount = true
            state.activeViewerId = 0L
            if (me != null) {
                state.activeAccountId = me.id
                val key = IdentityRules.accountKey(state.serverUrl, me.name, me.id, 0L)
                if (key.isNotBlank()) state.lastAccount = key
            }
        }
    }

    /** Completes a shared-viewer switch off-main-thread: refreshes `/api/me` + `/api/household` and clears the switch marker. */
    internal fun finishSharedViewerSwitch(videoClient: VideoClient, preloadedHousehold: VideoClient.Household? = null) {
        val household = preloadedHousehold ?: runCatching { videoClient.household() }.getOrNull()
        syncAccountIdentityFromHousehold(household)
        state.viewerSwitchInProgress = false
    }

    /** App-wide viewer transition when Theater shares the Reader token (unpaired unified phone). */
    internal fun onSharedViewerChanged() {
        identityEpoch++
        libraryGeneration++
        PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java))
        serverWorks = null; serverShelf = null; serverSeriesProgress = null; serverLists = null
        shelfReconciled = false; statsLine = null; statsLineAt = 0L; genreCache.clear(); worksSeen.clear(); serverFetchedAt = 0L
    }
    internal var statsLine: String? = null
    private var statsLineAt = 0L
    internal fun clockish(ms: Long): String = Figures.duration(ms / 60000.0)

    internal val coverPool = java.util.concurrent.Executors.newFixedThreadPool(3) { r -> Thread(r, "covers").apply { isDaemon = true } }

    /** One row of the collection: a local book, a server work, or a server work already on this device. */
    internal inner class Entry(val book: Book?, val work: ServerClient.Work?) {
        val id: String get() = book?.id ?: Server.bookId(work!!.id)
        val title: String get() = book?.title ?: work!!.title
        val author: String get() = book?.author?.ifBlank { null } ?: work?.author?.ifBlank { null } ?: "Unknown author"
        val series: List<ServerClient.SeriesRef> get() = work?.series ?: emptyList()
        val local: Boolean get() = book != null
        /** What the book has: a server work says so itself, a book only on this device by its sentences and tracks. */
        val hasEbook: Boolean get() = if (work != null) work.hasEbook else book!!.passages.isNotEmpty()
        val hasAudio: Boolean get() = if (work != null) work.hasAudio else book!!.tracks.isNotEmpty()
        fun has(format: String) = if (format == "audio") hasAudio else hasEbook
        val finished: Boolean get() = book != null && state.finished(book.id) > 0
        val ready: Boolean get() = if (book != null) readiness(book) == Readiness.READY else work!!.shelf == "ready"
        val line: String
            get() = when {
                book != null -> shortLine(book)
                work!!.shelf == "ready" -> "Synced on your server · tap to add"
                work.shelf == "preparing" -> when {
                    work.status.startsWith("Ebook could not be read") || work.status.startsWith("Failed") -> work.status
                    work.passages == 0 -> "Waiting for the ebook to be read"
                    work.syncedPercent > 0 -> "Syncing · ${work.syncedPercent}% · tap to add"
                    else -> "Queued for syncing · tap to add"
                }
                // One half alone is still a book: an ebook to read, an audiobook to listen to.
                work.hasEbook && !work.hasAudio -> if (work.ebookFormat == "epub") "Ebook on your server · tap to add" else "Ebook (${work.ebookFormat.ifBlank { "unknown format" }}) · this app reads EPUB"
                else -> "Audiobook on your server · tap to add"
            }
        fun open() { if (book != null) details(book) else workDetail(work!!) }
    }

    /** The whole collection: every server work (with its local copy when there is one) plus local-only books. */
    private fun entries(): List<Entry> {
        val local = db.books()
        val byId = local.associateBy { it.id }
        val fromServer = (serverWorks ?: emptyList()).map { w -> Entry(byId[Server.bookId(w.id)], w) }
        val serverIds = fromServer.map { it.id }.toSet()
        return (fromServer + local.filter { it.id !in serverIds }.map { Entry(it, null) }).sortedBy { it.title.lowercase() }
    }

    /**
     * Fetches the server's works, series and authors once a minute at most and runs `then` on the UI thread as soon as they are
     * in. What else the answer calls for (covers and titles kept on this phone, the comics, the Continue offer, the shelf's
     * progress) follows on the same thread, and `then` runs a second time only if that changed something a screen draws.
     */
    internal fun withServerData(force: Boolean = false, then: () -> Unit) {
        val client = Server.client(state)
        if (client == null) { serverWorks = null; serverSeriesList = null; serverAuthorsList = null; then(); return }
        if (!force && serverWorks != null && SystemClock.elapsedRealtime() - serverFetchedAt < 60_000) { then(); return }
        val generation = libraryGeneration
        val reqEpoch = identityEpoch
        val reqToken = state.serverToken
        fun sameIdentity() = reqEpoch == identityEpoch && state.serverToken == reqToken
        kotlin.concurrent.thread {
            // Check household lock state BEFORE fetching Reader data on cold start so a shared token that must lock
            // (`remember == false` or `activeId == 0`) routes straight to `chooseViewer()` instead of fetching Reader data first.
            val sharedVideo = videoScreens.store.client(state)?.takeIf { it.token == reqToken }
            if (sharedVideo != null) {
                val hhRes = runCatching {
                    videoScreens.store.household(sharedVideo, onBeforeLock = {
                        runCatching { Server.settle(this) }
                        prepareSharedViewerSwitch()
                    })
                }
                if (state.viewerSwitchInProgress) {
                    finishSharedViewerSwitch(sharedVideo, hhRes.getOrNull())
                    runOnUiThread { if (!gone()) onSharedViewerChanged() }
                }
                val household = hhRes.getOrNull()
                if (household != null) {
                    if (household.activeId == 0L) {
                        runOnUiThread {
                            if (!gone() && state.serverToken == reqToken) videoScreens.watchHomeScreen()
                        }
                        return@thread
                    }
                    syncAccountIdentityFromHousehold(household, client)
                }
            }
            if (!sameIdentity()) return@thread
            val result = runCatching { Triple(client.works(), client.series(), client.authors()) }
            if (!sameIdentity()) return@thread
            val lockedViewer = ClientErrors.isChooseViewerRequired(result.exceptionOrNull())
            if (lockedViewer) {
                runOnUiThread {
                    if (!gone() && sameIdentity()) videoScreens.watchHomeScreen()
                }
                return@thread
            }
            val shelf = runCatching { client.shelf() }.getOrNull()
            if (!sameIdentity()) return@thread
            val comicsWas = comicScreens.enabled
            val podcastsWas = podcastScreens.enabled
            val videoWas = videoScreens.enabled
            val expired = (result.exceptionOrNull() as? ServerRefusal)?.status == 401 && reqToken.isNotBlank()
            // The screen first, with what it needs.
            runOnUiThread {
                if (gone() || !sameIdentity()) return@runOnUiThread
                result.onSuccess { (w, se, au) -> serverWorks = w; serverSeriesList = se; serverAuthorsList = au; serverFetchedAt = SystemClock.elapsedRealtime(); serverError = null; for (item in w) if (item.id in worksSeen) worksSeen[item.id] = item }
                    .onFailure { serverError = it.message ?: it.javaClass.simpleName }
                if (shelf != null) serverShelf = shelf
                // A token the server no longer knows (expired after a year idle, or signed out from another device) sends the phone back to sign in.
                if (expired) {
                    identityEpoch++
                    libraryGeneration++
                    state.serverToken = ""; serverWorks = null; serverShelf = null; serverSeriesProgress = null; worksSeen.clear(); serverFetchedAt = 0L
                    // Only from the library: a book being read is left alone, and the library asks when it is next shown.
                    if (generation == libraryGeneration - 1 && trail.lastOrNull() == "library") signInScreen("Your sign-in on this phone has expired. Sign in again to continue.")
                    return@runOnUiThread
                }
                if (generation == libraryGeneration) then()
            }
            if (expired || !sameIdentity()) return@thread
            var changed = false
            val works = result.getOrNull()?.first.orEmpty()
            for (w in works) {
                if (!sameIdentity()) return@thread
                val id = Server.bookId(w.id)
                if (state.serverWork(id) == null) continue
                // A title, author or narrator corrected on the server reaches the copies kept on this device.
                if (runCatching { db.rename(id, w.title, w.author.ifBlank { db.load(id)?.author.orEmpty() }, w.narrator.ifBlank { db.load(id)?.narrator.orEmpty() }) }.getOrDefault(false)) changed = true
                // So does a cover an admin chose (or put back) there: the copy kept beside the book is fetched again.
                if (w.cover && w.coverVersion != state.coverVersion(id)) runCatching {
                    val kept = db.load(id)?.cover.orEmpty()
                    if (kept.isNotBlank()) { client.download("/api/works/${w.id}/cover", File(kept)); state.coverVersion(id, w.coverVersion); changed = true }
                }
            }
            if (!sameIdentity()) return@thread
            // A book added before the server kept the audiobook's own picture gets it here, without being added again.
            val fetched = works.count { w -> sameIdentity() && w.audioCover && w.hasAudio && state.serverWork(Server.bookId(w.id)) != null && runCatching { Server.fetchAudioCover(this, client, db, w.id) }.getOrDefault(false) }
            if (fetched > 0 && sameIdentity()) { UnisonWidget.refresh(this); changed = true }
            val progress = if (shelf != null && sameIdentity()) runCatching { client.seriesProgress() }.getOrNull() else null
            // Books added while the server was still syncing them take what it has matched since.
            for (id in state.serverBooks()) if (sameIdentity() && state.syncPending(id)) runCatching { Server.refreshSync(this, id) }
            if (!sameIdentity()) return@thread
            // Books this person asked for that have arrived since they were last told.
            val arrived = runCatching { client.requests() }.getOrNull()?.filter { it.mine && it.status == "arrived" }
            if (!sameIdentity()) return@thread
            // Whether the server has comics, its series list, the places owed to it and the Home offer.
            if (runCatching { comicScreens.store.refresh(client) }.getOrDefault(false)) changed = true
            if (!sameIdentity()) return@thread
            if (runCatching { podcastScreens.store.refresh(client) }.getOrDefault(false)) changed = true
            if (!sameIdentity()) return@thread
            if (runCatching { videoScreens.store.refresh(state) }.getOrDefault(false)) changed = true
            if (!sameIdentity()) return@thread
            val appearanceChanged = runCatching { Server.syncAppearance(this) }.getOrDefault(false)
            if (appearanceChanged) changed = true
            if (!sameIdentity()) return@thread
            if (fetchContinue(client)) changed = true
            if (!sameIdentity()) return@thread
            // Once per session the shelf here and the server's are brought into step: what this device still owes is
            // sent, and the rest follows the server, so a book taken off the shelf elsewhere stays off.
            if (shelf != null && !shelfReconciled && sameIdentity()) {
                shelfReconciled = true
                runCatching { Server.reconcileShelf(this, shelf) }
            }
            runOnUiThread {
                if (gone() || !sameIdentity()) return@runOnUiThread
                if (appearanceChanged) {
                    refreshUi()
                    ReaderApplication.applyTheme(state.appTheme)
                }
                if (progress != null) { if (progressKey(progress) != progressKey(serverSeriesProgress)) changed = true; serverSeriesProgress = progress }
                // The Comics tab, Podcasts sub-switch, Watch mode switch, or synced theme changing redraws the full chrome.
                if (generation == libraryGeneration) { if ((comicScreens.enabled != comicsWas || podcastScreens.enabled != podcastsWas || videoScreens.enabled != videoWas || appearanceChanged) && trail.lastOrNull() == "library") library() else if (changed) then() }
                if (arrived != null) announceArrivals(arrived)
            }
        }
    }

    private fun progressKey(l: List<ServerClient.SeriesProgress>?) = l?.map { listOf(it.name, it.total, it.finished, it.current, it.next, it.lastFinished) }

    /** Asks for the server's Continue answer (what it last saw read and listened to, for Home's cards) and keeps it (blocking). True when it differs from the one kept; a 404 (an older server) or a failure changes nothing. */
    private fun fetchContinue(client: ServerClient): Boolean = runCatching { client.continueJson()?.let { state.keepContinueAnswer(it) } }.getOrNull() == true

    /**
     * Says once, when the library is next shown, that a book this person asked for is in the library now, with the way
     * to it. The first look only notes what had arrived before, so an old list is not announced all over again.
     */
    private fun announceArrivals(arrived: List<ServerClient.Wanted>) {
        val ids = arrived.map { it.id.toString() }.toSet()
        val seen = state.arrivalsSeen
        state.arrivalsSeen = ids
        if (seen == null || gone()) return
        val fresh = arrived.filter { it.id.toString() !in seen }
        when {
            fresh.isEmpty() -> Unit
            fresh.size == 1 -> fresh[0].let { q -> note("${q.title} is in the library now", if (q.work != null) "Open" else "See", 10000) { if (q.work != null) openWork(q.work!!) else wantedScreen() } }
            else -> note("${fresh.size} books you asked for are in the library now", "See", 10000) { wantedScreen() }
        }
    }

    /** A cover for a server work: cached from the server the first time it is shown. */
    private val coverLocks = Array(16) { Any() }

    private fun loadCover(slot: CoverSlot, id: String, width: Int, version: Long, kinds: List<Boolean>, local: Book? = null) {
        val client = Server.client(state)
        val px = dp(width)
        slot.visibleArtwork(coverPool, {
            listOfNotNull(local?.cover, local?.audioCover).firstNotNullOfOrNull { path ->
                if (path.isNotBlank() && File(path).isFile) coverBitmap(path, px) else null
            } ?: kinds.firstNotNullOfOrNull { audio ->
                val suffix = if (audio) "-audio" else if (version > 0) "-$version" else ""
                val file = File(cacheDir, "covers/$id$suffix.jpg")
                synchronized(coverLocks[file.hashCode() and 15]) {
                    val cached = if (file.isFile) coverBitmap(file.path, px) else null
                    cached ?: client?.let {
                        runCatching {
                            it.download("/api/works/$id/cover" + if (audio) "?kind=audio" else "", file)
                            coverBitmap(file.path, px)
                        }.getOrNull()
                    }
                }
            }
        }) { if (!gone()) slot.showBitmap(it) }
    }

    private fun serverCover(work: ServerClient.Work, width: Int, height: Int, place: Int = Gravity.CENTER, local: Book? = null): CoverSlot {
        val slot = CoverSlot(ui, width, height, place).apply { contentDescription = "Cover of ${work.title}" }
        slot.showPlaceholder(ui.coverTitle(work.title, if (width > 80) 18f else 12f, 8, 10, 4))
        val kinds = buildList {
            if (work.cover) add(false)
            if (work.audioCover) add(true)
        }
        if (kinds.isNotEmpty() || local != null) loadCover(slot, work.id, width, work.coverVersion, kinds, local)
        return slot
    }

    private fun coverFor(e: Entry, width: Int, height: Int, place: Int = Gravity.CENTER): View =
        if (e.work != null) serverCover(e.work, width, height, place, e.book) else ui.cover(e.book!!, width, height, place)

    /** A list row for an entry: cover, title, series, author, one status line; tap opens it. */
    internal fun entryRow(parent: ViewGroup?, e: Entry, badge: String? = null, line: String? = null, live: Boolean = false, showSeries: Boolean = true, accent: Boolean = false): LinearLayout {
        val row = ui.row().apply { gravity = Gravity.TOP; setPadding(0, dp(8), 0, dp(12)); isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Open ${e.title}"; setOnClickListener { e.open() } }
        if (e.book != null) row.setOnLongClickListener { bookOptions(e.book); true }
        row.addView(coverFor(e, 54, 82))
        val info = ui.column().apply { setPadding(dp(17), 0, dp(8), 0) }
        val titleRow = ui.row().apply { gravity = Gravity.TOP }
        if (badge != null) titleRow.addView(ui.text(badge, 12f).apply { setTextColor(ui.liveText); setPadding(0, dp(5), dp(8), 0) })
        titleRow.addView(ui.text(e.title, 18f, true).apply { if (parent == null) setLines(2) else maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
        info.addView(titleRow)
        ui.space(info, 4)
        val under = listOfNotNull(e.author, if (showSeries) e.series.firstOrNull()?.label else null).joinToString("  ·  ")
        info.addView(ui.dotted(under, 13f).apply { setTextColor(ui.muted); if (parent == null) setLines(2) else maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        ui.space(info, 6)
        val status = ui.dotted(line ?: e.line, 12f).apply { setTextColor(if (live || accent) ui.liveText else ui.muted); if (parent == null) setLines(2) else maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.END }
        // accent only colours the line; a live line is also refreshed from the book's sync state each second.
        info.addView(status)
        if (live && e.book != null) {
            val lineRef = Triple(status, e.book, true)
            status.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) { syncLines += lineRef }
                override fun onViewDetachedFromWindow(v: View) { syncLines -= lineRef }
            })
        }
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ui.icon("chevron", "Open ${e.title}", ui.muted) { e.open() })
        if (parent == null) row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        parent?.addView(row)
        return row
    }

    private fun <T> browseRows(parent: LinearLayout, rows: List<T>, minWidth: Int = 300,
                               key: (T) -> String, identity: (T) -> String = key, row: (T) -> View) {
        if (rows.isEmpty()) return
        val gap = dp(24)
        val grid = BrowseGrid(this, { (it + gap) / (dp(minWidth) + gap) }, gap, 0,
            { key(rows[it]) }) { index -> row(rows[index]).apply { tag = identity(rows[index]) } }
        grid.appended(rows.size)
        restoreBrowse?.let { (route, id) ->
            if (route == routeNow()) {
                val index = rows.indexOfFirst { identity(it) == id }
                if (index >= 0) {
                    grid.jumpTo(index)
                    restoreBrowse = null
                }
            }
        }
        if (rows.size > 24) {
            val label = if (BuildConfig.TV_BUILD) "A–Z  ·  Hold ↑ ↓ to jump" else "Jump to letter"
            parent.addView(ui.button(label, false) { grid.chooseLetter() }, LinearLayout.LayoutParams(-2, -2))
        }
        parent.addView(grid)
    }

    private fun browseBooks(parent: LinearLayout, entries: List<Entry>) {
        browseRows(parent, entries, 340, { it.title }, { "book:" + it.id }) { e ->
            entryRow(null, e, live = e.book != null && readiness(e.book) == Readiness.PREPARING)
        }
    }

    private fun browsePeople(parent: LinearLayout, people: List<ServerClient.PersonSummary>, kind: String, open: (String) -> Unit) {
        browseRows(parent, people, key = { it.name.substringAfterLast(' ') }, identity = { kind + it.name }) { person ->
            val count = "${person.works}" + if (person.ready > 0) " · ${person.ready} synced" else ""
            nameRow(person.name, count, kind) { open(person.name) }
        }
    }

    private fun nameRow(name: String, count: String, kind: String, open: () -> Unit) = ui.row().apply {
        setPadding(0, dp(8), 0, dp(8))
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
        ui.remoteFocus(this)
        contentDescription = "Open $kind $name"
        setOnClickListener { open() }
        addView(ui.text(name, 16f).apply { setLines(1); ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
        addView(ui.dotted(count, 12f).apply { setTextColor(ui.muted); setLines(1); gravity = Gravity.END })
    }

    /** Book rows in as many columns as the width allows, from a cell of 340 dp (one column on a phone upright, two turned); added to `parent`. */
    internal fun bookColumns(parent: LinearLayout): ColumnsLayout = ui.columns(340).also { parent.addView(it) }

    internal fun sectionHead(parent: LinearLayout, title: String, count: Int? = null, note: String? = null, trailing: View? = null, unit: String = "book", onTap: (() -> Unit)? = null) {
        ui.space(parent, 22)
        val row = ui.topRow().apply { setPadding(0, dp(4), 0, dp(4)); if (onTap != null) { minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; contentDescription = "Open $title"; setOnClickListener { onTap() } } }
        row.addView(ui.caption(title), LinearLayout.LayoutParams(0, -2, 1f))
        if (count != null) row.addView(ui.text("$count ${if (count == 1 || unit.endsWith("s")) unit else unit + "s"}", 12f).apply { setTextColor(ui.muted) })
        if (trailing != null) row.addView(trailing)
        parent.addView(row)
        if (note != null) { ui.space(parent, 6); parent.addView(ui.text(note, 13f).apply { setTextColor(ui.muted) }) }
        ui.space(parent, 10)
    }

    internal fun library() {
        arrive("library")
        current = null
        libraryGeneration++
        shelfRefetched = false
        // The first time the shelf exists, books already in progress on this device go onto it.
        val seeded = getSharedPreferences("ui", 0)
        if (!seeded.getBoolean("shelfSeeded", false)) {
            for (b in db.books()) if (state.finished(b.id) == 0L && (state.passage(b.id) > 0 || state.audio(b.id) > 0 || b.id == state.active)) state.addToShelf(b.id)
            seeded.edit().putBoolean("shelfSeeded", true).apply()
        }
        val body = screen("")
        if (!BuildConfig.TV_BUILD) body.addView(masthead().apply {
            if (state.libraryTab == "shelf") setPadding(dp(24), 0, dp(24), 0)
        })
        // Home is the shelf alone; eBooks and Audiobooks each have the search, a row of views (All, Authors, Series, Genres, and Narrators for Audiobooks) and, under All, the filters.
        val home = state.libraryTab == "shelf"
        val fmt = if (state.libraryTab == "audio") "audio" else "ebook"
        if (!home) state.lastFormat = fmt
        val search = PlainEditText(this).apply {
            hint = "Search title, author, series"; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(ui.ink); setHintTextColor(ui.muted)
            textSize = 14f; setSingleLine(); background = ui.cardBg(ui.surface, ui.cardRadiusDp, maxOf(1, ui.cardStrokeDp))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            contentDescription = "Search the library"
            if (isTvUiMode) {
                showSoftInputOnFocus = false
                setOnClickListener {
                    requestFocus()
                    (getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
                ui.remoteFocus(this)
            }
        }
        val tabButtons = HashMap<String, MaterialButton>()
        val filterButtons = HashMap<String, MaterialButton>()
        val audioModeButtons = HashMap<String, MaterialButton>()
        val hasPodcastsSwitch = !home && fmt == "audio" && podcastScreens.enabled
        // The filters are built once and stay where they were scrolled: only their colours change when the list is drawn again.
        val chips = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        var audioTabsView: View? = null
        var headingView: TextView? = null
        if (!home) {
            // From 600 dp wide (a phone turned on its side) the title and the search share a row and the gaps are tighter, so books show under the header.
            val head = ui.sideBySide(600, gap = 20, centerSide = true, stackGap = 18)
            headingView = ui.text(if (hasPodcastsSwitch && state.audioMode == "podcasts") "Podcasts" else sectionName(fmt), 34f, true)
            head.addView(headingView, ViewGroup.MarginLayoutParams(-2, -2))
            head.addView(search, ViewGroup.MarginLayoutParams(-1, dp(48)))
            val gapAbove = View(this); val gapBelow = View(this)
            // The vertical gaps follow the width the header is given, in the same pass as the layout (nothing here is decided when the screen is drawn).
            head.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val tight = head.beside
                val above = dp(if (tight) 4 else 12); val below = dp(if (tight) 8 else 14)
                if (gapAbove.layoutParams.height != above) gapAbove.layoutParams = LinearLayout.LayoutParams(1, above)
                if (gapBelow.layoutParams.height != below) gapBelow.layoutParams = LinearLayout.LayoutParams(1, below)
                (chips.layoutParams as? LinearLayout.LayoutParams)?.let { lp -> val m = dp(if (tight) 8 else 16); if (lp.topMargin != m) { lp.topMargin = m; chips.layoutParams = lp } }
            }
            body.addView(gapAbove, LinearLayout.LayoutParams(1, dp(12)))
            body.addView(head)
            body.addView(gapBelow, LinearLayout.LayoutParams(1, dp(14)))
            if (hasPodcastsSwitch && !BuildConfig.TV_BUILD) {
                val switchRow = ButtonRow(this, dp(8), equal = true)
                for ((key, label) in listOf("audiobooks" to "Audiobooks", "podcasts" to "Podcasts")) {
                    val b = ui.button(label, state.audioMode == key) {
                        if (state.audioMode != key) {
                            state.audioMode = key
                            search.setText("")
                            redisplay?.invoke()
                        }
                    }.apply { textSize = 13f; minHeight = dp(48); setSingleLine(true); contentDescription = "$label section" }
                    audioModeButtons[key] = b
                    switchRow.addView(b)
                }
                body.addView(switchRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            }
            // Coming back from a result, or redrawn: the search is as it was left.
            if (librarySearch.isNotEmpty()) search.setText(librarySearch)
            // All · Authors · (Narrators) · Series · Genres: the row scrolls sideways when the labels do not fit.
            val views = listOf("all" to "All", "authors" to "Authors") + (if (fmt == "audio") listOf("narrators" to "Narrators") else emptyList()) + listOf("series" to "Series", "genres" to "Genres")
            val tabs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
            val tabRow = ui.row()
            for ((key, label) in views) {
                val b = ui.button(label, state.subView(fmt) == key) { state.subView(fmt, key); search.setText(""); redisplay?.invoke() }.apply { textSize = 13f; minimumWidth = dp(48); minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); setSingleLine(true); contentDescription = "$label tab" }
                tabButtons[key] = b
                tabRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            }
            tabs.addView(tabRow)
            audioTabsView = tabs
            body.addView(tabs)
            val chipRow = ui.row()
            val filters = listOf("all" to "All", "both" to (if (fmt == "audio") "With ebook" else "With audiobook"), "preparing" to "Syncing", "only" to (if (fmt == "audio") "Audiobook only" else "Ebook only"), "device" to "Downloaded")
            for ((key, label) in filters) {
                val b = ui.button(label, libraryFilter == key) { libraryFilter = key; redisplay?.invoke() }.apply { minimumWidth = dp(48); textSize = 12f; minHeight = dp(36); setPadding(dp(12), 0, dp(12), 0); insetTop = 0; insetBottom = 0; contentDescription = "Filter $label" }
                filterButtons[key] = b
                chipRow.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            }
            chips.addView(chipRow)
            body.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        }
        detailStatus = label(ImportService.status, 13f).also { it.setTextColor(ui.muted); it.visibility = if (ImportService.status.isBlank()) View.GONE else View.VISIBLE; body.addView(it) }
        val content = ui.column(); body.addView(content)
        fun render() {
            val oldFocus = if (BuildConfig.TV_BUILD && home) content.findFocus()?.tag as? String else null
            content.removeAllViews(); syncLines.clear()
            val view = state.subView(fmt)
            val showingPodcasts = hasPodcastsSwitch && state.audioMode == "podcasts"
            headingView?.text = if (showingPodcasts) "Podcasts" else sectionName(fmt)
            search.hint = if (showingPodcasts) "Search podcasts" else "Search title, author, series"
            for ((key, b) in audioModeButtons) { b.isSelected = state.audioMode == key; ui.edge(b, if (state.audioMode == key) ui.selected else ui.surface); b.setTextColor(if (state.audioMode == key) ui.onSelected else ui.ink) }
            for ((key, b) in tabButtons) { b.isSelected = view == key; ui.edge(b, if (view == key) ui.selected else ui.surface); b.setTextColor(if (view == key) ui.onSelected else ui.ink) }
            for ((key, b) in filterButtons) { b.isSelected = libraryFilter == key; ui.edge(b, if (libraryFilter == key) ui.accent else ui.surface); b.setTextColor(if (libraryFilter == key) ui.onAccent else ui.ink) }
            shelfSignature = shelfSignatureNow()
            val query = search.text.toString().trim()
            audioTabsView?.visibility = if (showingPodcasts) View.GONE else View.VISIBLE
            chips.visibility = if (!home && !showingPodcasts && query.isBlank() && view == "all") View.VISIBLE else View.GONE
            if (home) {
                renderShelf(content)
                if (oldFocus!=null) content.findViewWithTag<View>(oldFocus)?.requestFocus()
                return
            }
            if (showingPodcasts) { podcastScreens.renderShows(content, query); return }
            if (query.isNotBlank()) { renderSearch(content, query); return }
            when (view) {
                "authors" -> renderAuthors(content, fmt)
                "narrators" -> renderNarrators(content)
                "series" -> renderSeries(content, fmt)
                "genres" -> renderGenres(content, fmt)
                else -> renderBooks(content, fmt)
            }
        }
        redisplay = { render() }
        render()
        withServerData { if (redisplay != null) render() }
        onScreenResume = { withServerData(force = SystemClock.elapsedRealtime() - serverFetchedAt >= 5_000) { if (redisplay != null) render() } }
        onPullToRefresh { done -> withServerData(force = true) { done(); if (redisplay != null) render() } }
        // The list is drawn once typing pauses, not on every key; clearing the box and the keyboard's search key draw at once.
        // A pending draw does nothing once this screen has been replaced.
        val pendingRender = Runnable { if (redisplay != null && search.isAttachedToWindow) render() }
        search.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        search.setOnEditorActionListener { _, _, _ -> handler.removeCallbacks(pendingRender); pendingRender.run(); false }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                librarySearch = s?.toString().orEmpty()
                handler.removeCallbacks(pendingRender)
                if (librarySearch.isEmpty()) render() else handler.postDelayed(pendingRender, 250)
            }
            override fun afterTextChanged(e: android.text.Editable?) {}
        })
        if (Alignment.onDevice && getSharedPreferences("import-job", 0).contains("uris")) body.addView(button("Resume interrupted import") {
            val prefs = getSharedPreferences("import-job", 0); val a = JSONArray(prefs.getString("uris", "[]"))
            startImports(ArrayList(List(a.length()) { a.getString(it) }), prefs.getString("attach", null), true)
        })
        if (db.cleanup().isNotEmpty()) body.addView(button("Review original-file cleanup") { alert(db.cleanup().joinToString("\n\n") { it.second + "\n" + it.first }) })
    }

    /** A dialog with a field that stays above the keyboard: the window shrinks to what the keyboard leaves, so its buttons stay reachable (the content of such a dialog scrolls). */
    internal fun androidx.appcompat.app.AlertDialog.aboveKeyboard() = apply {
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // On a phone turned on its side the keyboard leaves about 120 dp: the title would take most of it, so it becomes the first line of the scrolling content.
        if (context.resources.configuration.screenHeightDp >= 500) return@apply
        val heading = findViewById<TextView>(androidx.appcompat.R.id.alertTitle) ?: return@apply
        val scroll = findViewById<ViewGroup>(androidx.appcompat.R.id.custom)?.getChildAt(0) as? ScrollView ?: return@apply
        val content = scroll.getChildAt(0) as? LinearLayout ?: return@apply
        // The window is not always cut to what the keyboard leaves, so the scrolling part is: as tall as it needs, never taller than the visible frame.
        val decor = window?.decorView
        decor?.viewTreeObserver?.addOnGlobalLayoutListener {
            val frame = android.graphics.Rect(); decor.getWindowVisibleDisplayFrame(frame)
            val limit = (frame.height() - dp(56)).coerceAtLeast(dp(96))
            val want = if (content.height > limit) limit else ViewGroup.LayoutParams.WRAP_CONTENT
            if (scroll.layoutParams.height != want) scroll.layoutParams = scroll.layoutParams.apply { height = want }
        }
        findViewById<View>(androidx.appcompat.R.id.topPanel)?.visibility = View.GONE
        // The buttons go to the end of the scrolling content too, so the field gets all the room there is; each press goes to the dialog's own button.
        val own = listOf(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE, androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).mapNotNull { which -> getButton(which)?.takeIf { it.visibility == View.VISIBLE }?.let { which to it } }
        // The dialog's own buttons (same style, colour and order as in the portrait form) move to the end of the scrolling content; their clicks stay the dialog's.
        findViewById<View>(androidx.appcompat.R.id.buttonPanel)?.visibility = View.GONE
        // The top padding the other dialogs give their title (their title panel has 24 dp above it; the same here).
        content.setPadding(content.paddingLeft, dp(24), content.paddingRight, 0)
        content.addView(ui.text(heading.text.toString(), 20f).apply { setPadding(0, 0, 0, dp(4)) }, 0)
        content.addView(ui.row().apply {
            gravity = Gravity.END; setPadding(0, dp(8), 0, dp(8))
            for ((_, source) in own) { (source.parent as? ViewGroup)?.removeView(source); addView(source, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }) }
        })
    }

    /** The row along the top of Home, eBooks, Audiobooks and Comics: the mark, the name, import (on a device that aligns), Journal and Settings. */
    private fun focusTheaterMenu(): Boolean {
        val header = window.decorView.findViewWithTag<View>("tv-navigation") ?: return false
        if (header.hasFocus() || !videoScreens.isWatchRoute(routeNow().orEmpty())) return false
        val tab = header.findViewWithTag<View>("theater-active") ?: return false
        val origin = currentFocus
        if (origin != null) {
            if (origin.id == View.NO_ID) origin.id = View.generateViewId()
            tab.nextFocusDownId = origin.id
        }
        return tab.requestFocus()
    }

    private fun tvHeader(video: Boolean): LinearLayout {
        val route = trail.lastOrNull().orEmpty()
        val routeHead = route.substringBefore(':')
        val bar = ui.row().apply {
            tag = "tv-navigation"
            setPadding(0, dp(4), 0, dp(8))
        }
        bar.addView(ui.text("UNISON", 18f).apply {
            setTextColor(TvStyle.focus)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = .12f
            setPadding(0,0,dp(24),0)
        })
        val links = ui.row()
        fun tab(label: String, on: Boolean = false, action: () -> Unit) {
            links.addView(ui.text(label, TvStyle.label).apply {
                gravity = Gravity.CENTER
                typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (on) Color.WHITE else Color.rgb(191,204,215))
                if (on) background = ui.shape(Color.rgb(34,57,73), 9)
                setPadding(dp(13),0,dp(13),0)
                minHeight = dp(TvStyle.controlHeight)
                isSelected = on
                if (video && on) tag = "theater-active"
                setOnClickListener { action() }
                ui.remoteFocus(this)
            })
        }
        if (video) {
            tab("Home", routeHead=="watchHome") { launchHome() }
            if (videoScreens.store.available(state)) {
                tab("Movies", routeHead=="watchMovies") { open("watchMovies") }
                tab("TV Shows", routeHead=="watchTv") { open("watchTv") }
                tab("Collections", routeHead=="watchCollections") { open("watchCollections") }
                tab("My List", routeHead=="watchDiscoverActivity") { videoScreens.tvList() }
                tab("Discover", routeHead in setOf("watchDiscover", "watchRequests")) { videoScreens.tvDiscover() }
            }
            tab("Library") { goHome() }
        } else {
            val section = state.libraryTab.takeIf { routeHead=="library" }
            tab("Home", section=="shelf") { goHome() }
            tab("eBooks", section=="ebooks") { goSection("ebooks") }
            tab("Audiobooks", section=="audio" && state.audioMode!="podcasts") {
                state.audioMode="audiobooks"
                goSection("audio")
            }
            if (comicScreens.enabled) tab("Comics", routeHead=="comics") { comicScreens.comicsScreen() }
            if (podcastScreens.enabled) tab("Podcasts", section=="audio" && state.audioMode=="podcasts") {
                state.audioMode="podcasts"
                goSection("audio")
            }
            tab("Journal") { journalScreen() }
            tab("Theater") { launchHome() }
        }
        bar.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(links)
        },LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(ui.icon("settings","Settings") { settings() }.apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(TvStyle.controlHeight), dp(TvStyle.controlHeight))
        })
        return bar
    }

    internal fun masthead(): LinearLayout {
        if (BuildConfig.TV_BUILD) return tvHeader(false)
        val mast = ui.topRow()
        val inWatch = videoScreens.isWatchRoute(trail.lastOrNull().orEmpty())
        val hasSwitch = videoScreens.store.available(state)
        mast.addView(ImageView(this).apply { setImageResource(if (ui.isDark) R.drawable.unison_mark_dark else R.drawable.unison_mark_light); contentDescription = "Unison" }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(if (hasSwitch) 4 else 12) })
        if (hasSwitch) {
            val holder = LinearLayout(this).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            holder.addView(videoScreens.modeSwitch(inWatch))
            mast.addView(holder, LinearLayout.LayoutParams(0, -2, 1f))
        } else {
            mast.addView(ui.caption("UNISON"), LinearLayout.LayoutParams(0, -2, 1f))
        }
        if (!inWatch) {
            if (Alignment.onDevice) mast.addView(ui.icon("plus", "Import files") { pick(null) })
            mast.addView(ui.icon("journal", "Journal") { journalScreen() })
        }
        mast.addView(ui.icon("settings", "Settings") { settings() })
        return mast
    }

    private fun serverLine(parent: LinearLayout) {
        when {
            state.serverToken.isBlank() -> {
                ui.space(parent, 24)
                parent.addView(ui.text("Connect to your UnisonServer to browse its whole library here.", 13f).apply { setTextColor(ui.muted) })
                ui.space(parent, 10)
                parent.addView(ui.button("Sign in to UnisonServer", false) { signInScreen() }, LinearLayout.LayoutParams(-2, -2))
            }
            serverWorks == null && serverError == null -> { ui.space(parent, 24); parent.addView(ui.text("Reaching ${ServerClient.normalize(state.serverUrl)}…", 13f).apply { setTextColor(ui.muted) }) }
            serverError != null -> { ui.space(parent, 24); parent.addView(ui.text("Server unreachable: $serverError", 13f).apply { setTextColor(ui.muted) }) }
        }
    }

    /**
     * The books on the shelf as Home counts them and My shelf lists them: `reading` and `finished` are on this phone (the book open
     * now first, then the latest shelved or finished first); `elsewhere` and `finishedElsewhere` (with when it was finished) are the
     * server's shelf entries for books not kept here, as works.
     */
    private class ShelfBooks(val reading: List<Book>, val finished: List<Book>, val elsewhere: List<ServerClient.Work>, val finishedElsewhere: List<Pair<ServerClient.Work, Long>>) {
        val finishedCount get() = finished.size + finishedElsewhere.size
    }

    private fun shelfBooks(local: List<Book>): ShelfBooks {
        val byId = local.associateBy { it.id }
        val entries = (serverShelf ?: emptyList()).filter { Server.bookId(it.work) !in byId }
        return ShelfBooks(
            state.shelf().mapNotNull { byId[it] }.filter { state.finished(it.id) == 0L }.sortedWith(compareByDescending<Book> { it.id == state.active }.thenByDescending { state.shelvedAt(it.id) }),
            local.filter { state.finished(it.id) > 0 }.sortedByDescending { state.finished(it.id) },
            entries.filter { it.state != "finished" }.mapNotNull { e -> serverWorks?.firstOrNull { it.id == e.work } },
            entries.filter { it.state == "finished" }.mapNotNull { e -> serverWorks?.firstOrNull { it.id == e.work }?.let { it to (e.finishedAt ?: e.added) } },
        )
    }

    /** Home: what you are reading or listening to, what you have queued, and what you have finished. */
    private fun tvShelf(content: LinearLayout, books: ShelfBooks, cards: List<HomeCard>) {
        val shade = Color.rgb(9, 15, 24)
        val muted = Color.rgb(193, 209, 221)
        val selected = cards.firstOrNull { it.book != null || it.remoteBook != null }
        val local = selected?.book
        val remote = selected?.remoteBook
        val listening = selected?.kind == "listening" || (selected?.kind == "both" && !selected.readLast)
        val catalog = entries()
        val shelf = books.reading.map { Entry(it, null) } + books.elsewhere.map { Entry(null, it) }
        val primary = when {
            local != null -> Entry(local, null)
            remote != null -> catalog.find { it.work?.id == remote.work }
            else -> shelf.firstOrNull() ?: catalog.firstOrNull { it.ready && it.work?.cover == true }
        }
        val title = remote?.title ?: primary?.title
        val hero = FrameLayout(this).apply {
            tag = "library-feature"
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(shade, shade, Color.rgb(20, 44, 60), Color.rgb(31, 70, 78), Color.rgb(17, 34, 48))).apply {
                cornerRadius = dp(14).toFloat()
            }
            clipToOutline = true
        }
        val info = ui.column()
        val art = when {
            remote != null -> remoteContinueCover(remote, listening, 156, 220, Gravity.CENTER)
            local != null -> ui.cover(local, 156, 220, listening = listening)
            else -> primary?.let { coverFor(it, 156, 220) }
        }
        if (art != null) {
            art.elevation = dp(7).toFloat()
            hero.addView(art, FrameLayout.LayoutParams(dp(156),dp(220), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd=dp(85) })
        }
        fun line(value: String, size: Float, color: Int, bold: Boolean=false, lines: Int=1) =
            ui.text(value, size, bold).apply {
                typeface=if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                maxLines=lines
                ellipsize=android.text.TextUtils.TruncateAt.END
                setTextColor(color)
            }
        val heading = when {
            selected == null -> if (title == null) "UNISON" else "FEATURED BOOK"
            listening -> "CONTINUE LISTENING"
            else -> "CONTINUE READING"
        }
        info.addView(line(heading,14f,TvStyle.focus,true).apply { letterSpacing=.15f })
        ui.space(info,6)
        info.addView(line(title ?: "Your library", if ((title?.length ?: 0)>28) 28f else 34f,Color.WHITE,true,2))
        val duration = remote?.duration ?: local?.duration ?: 0L
        val audio = remote?.audio ?: local?.let { state.audio(it.id) } ?: 0L
        val percent = if (listening) Figures.percent(audio, duration) else
            Figures.percent(remote?.passage ?: local?.let { state.passage(it.id) } ?: 0, remote?.passages ?: local?.passages?.size ?: 0)
        val detail = listOfNotNull(remote?.author ?: primary?.author,
            if (listening && duration>audio) clockish(duration-audio)+" left" else null,
            if (selected!=null) "$percent%" else null).joinToString("   ·   ")
        ui.space(info,5)
        if (detail.isNotBlank()) info.addView(line(detail,15f,muted))
        if (selected != null) {
            ui.space(info,10)
            val track = FrameLayout(this).apply { background=ui.shape(TvStyle.secondary,2) }
            track.addView(View(this).apply { background=ui.shape(TvStyle.focus,2) },FrameLayout.LayoutParams(dp(3*percent.coerceIn(0,100)),-1))
            info.addView(track,LinearLayout.LayoutParams(dp(300),dp(4)))
        }
        ui.space(info,16)
        val actions=ui.row().apply { tag="library-actions" }
        fun action(label:String, onSelect:(TextView)->Unit) {
            val first=actions.childCount==0
            val button=line(label,TvStyle.label,if(first) shade else Color.WHITE,true).apply {
                tag="library-action-"+label
                id=View.generateViewId()
                gravity=Gravity.CENTER
                setPadding(dp(18),0,dp(18),0)
                background=ui.shape(if(first) Color.WHITE else TvStyle.secondary,TvStyle.radius)
                setOnClickListener { onSelect(this) }
                ui.remoteFocus(this)
            }
            if (!first) actions.getChildAt(actions.childCount-1).nextFocusRightId=button.id
            actions.addView(button,LinearLayout.LayoutParams(-2,dp(TvStyle.controlHeight)).apply { marginEnd=dp(10) })
        }
        fun resume(listen:Boolean) {
            val label=if (listen) "▶  Listen" else "Read"
            action(label) { button ->
                val busy:(Boolean)->Unit = { button.text=if(it) "Opening…" else label }
                if (remote != null) openRemoteContinue(remote,listen,busy)
                else if (local != null) {
                    if (listen) state.active=local.id
                    withCurrentPlace(local,busy) { if (listen) playerScreen(local) else showReader(local) }
                }
            }
        }
        if (selected != null) resume(listening)
        if (selected?.kind=="both") resume(!listening)
        if (title!=null) action("Details") { if(remote!=null) openWork(remote.work) else primary?.open() }
        else action("Browse eBooks") { goSection("ebooks") }
        action("My shelf") { openShelf() }
        info.addView(actions)
        hero.addView(info,FrameLayout.LayoutParams(-1,-2,Gravity.CENTER_VERTICAL).apply { marginEnd=dp(275) })
        content.addView(hero,LinearLayout.LayoutParams(-1,dp(260)))
        actions.getChildAt(0)?.let { first -> first.post { if (first.isAttachedToWindow && currentFocus == null) first.requestFocus() } }
        fun rail(label:String, entries:List<Entry>) {
            if (entries.isEmpty()) return
            ui.space(content,18)
            content.addView(line(label,19f,Color.WHITE,true))
            val row=ui.row().apply { clipChildren=false; clipToPadding=false }
            val width=((resources.configuration.screenWidthDp-2*TvStyle.inset-60)/6).coerceIn(90,168)
            for (entry in entries.take(12)) {
                val cell=ui.column()
                val cover=coverFor(entry,width,width*3/2,Gravity.TOP)
                cover.contentDescription=entry.title+", "+entry.author
                cover.tag="library-cover-"+entry.id
                cover.setOnClickListener { entry.open() }
                ui.remoteFocus(cover)
                cell.addView(cover)
                ui.space(cell,6)
                cell.addView(line(entry.title,15f,Color.WHITE,true))
                cell.addView(line(entry.author,13f,muted))
                row.addView(cell,LinearLayout.LayoutParams(dp(width),-2).apply { if(row.childCount>0) marginStart=dp(12) })
            }
            content.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled=false
                isFocusable=false
                clipToPadding=false
                clipChildren=false
                setPadding(0,dp(8),0,dp(6))
                addView(row)
            })
        }
        val remaining = shelf.filter { it.id != primary?.id }
        val excluded = shelf.map { it.id }.toSet() + listOfNotNull(primary?.id)
        val paired = catalog.filter { it.ready && it.hasEbook && it.hasAudio && it.id !in excluded }
        // Give a short personal shelf its own row below the full cover rail.
        val shelfFirst = remaining.size>=5 || paired.size<5
        if (shelfFirst) rail("On my shelf",remaining) else rail("Ready to read & listen",paired)
        val other = cards.filter { it !== selected }
        for (c in other) {
            ui.space(content,12)
            when {
                c.comic != null -> comicScreens.card(content,c.comic)
                c.podcast != null -> podcastScreens.continueCard(content,c.podcast)
                c.book != null -> bookCard(content,c)
                c.remoteBook != null -> remoteBookCard(content,c)
            }
        }
        if (shelfFirst) rail("Ready to read & listen",paired) else rail("On my shelf",remaining)
        ui.space(content,12)
        content.addView(line("Your reading & listening  ›",15f,TvStyle.focus,true).apply {
            minHeight=dp(44)
            setOnClickListener { statsScreen() }
            ui.remoteFocus(this)
        })
        serverLine(content)
    }

    private fun renderShelf(content: LinearLayout) {
        val local = db.books()
        val books = shelfBooks(local)
        val reading = books.reading
        // The continue cards: the book read last, the book listened to last and the comic, newest first (see continueCards).
        refreshContinueIfStale()
        val cards = continueCards(reading, local)
        fun visibleCards(visible: List<HomeCard>) {
            listeningCardBookId = visible.firstOrNull { it.kind == "listening" || it.kind == "both" }
                ?.let { it.book?.id ?: it.remoteBook?.let { r -> Server.bookId(r.work) } }
            listeningCardPodcastId = visible.firstNotNullOfOrNull { it.podcast?.episodeId }
            refreshMiniBar()
        }
        visibleCards(cards)
        if (BuildConfig.TV_BUILD) return tvShelf(content,books,cards)
        if (cards.isNotEmpty()) {
            // SwipeRefreshLayout honors the pager's interception requests for a nested scrolling child.
            screenScroll?.isNestedScrollingEnabled = true
            val labels = cards.map { when (it.kind) {
                "reading" -> "eBook"
                "listening" -> "Audiobook"
                "comic" -> "Comic"
                "podcast" -> "Podcast"
                else -> "Read & listen"
            } }
            val host = ShelfFeature(ui, labels) { index ->
                visibleCards(if (index == null) cards else listOf(cards[index]))
            }
            for (c in cards) {
                when {
                    c.comic != null -> comicScreens.card(host, c.comic)
                    c.podcast != null -> podcastScreens.continueCard(host, c.podcast)
                    c.book != null -> bookCard(host, c)
                    c.remoteBook != null -> remoteBookCard(host, c)
                }
            }
            content.addView(host, LinearLayout.LayoutParams(-1, -2))
        }
        val below = ui.column().apply { setPadding(dp(24), 0, dp(24), dp(20)) }
        content.addView(below)
        val comics = shelvedComics()
        val queued = nextInSeries(serverSeriesProgress).map { Server.bookId(it.first.id) }.toSet()
        val active = reading.map { Entry(it, null) } + books.elsewhere.map { Entry(null, it) }
        val shelf = active.filter { it.id !in queued }
        val issues = comics.filter { it.state != "finished" }
        val finished = books.finishedCount + comics.count { it.state == "finished" }
        val first = cards.singleOrNull()
        val featuredId = first?.book?.id ?: first?.remoteBook?.let { Server.bookId(it.work) }
        val others = shelf.filter { it.id != featuredId }
        val rowBooks = if (others.isEmpty() && issues.isEmpty()) shelf else others
        ui.space(below, 12)
        val heading = ui.topRow().apply {
            minimumHeight = dp(48)
        }
        heading.addView(ui.text("On my shelf", 21f, true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(ui.text("See all  ›", 14f).apply {
            setTextColor(ui.accent)
            minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(4), 0)
            isClickable = true; isFocusable = true; ui.remoteFocus(this); background = selectable()
            contentDescription = "Open my shelf"
            setOnClickListener { openShelf() }
        })
        below.addView(heading)
        if (rowBooks.isNotEmpty() || issues.isNotEmpty()) {
            homeRail(below, rowBooks, issues)
        } else if (finished == 0 && queued.isEmpty()) {
            below.addView(ui.text("Add a book from eBooks or Audiobooks to start your shelf.", 14f).apply { setTextColor(ui.muted) })
            ui.space(below, 14)
            below.addView(ui.button("Browse the library", true) { goSection("ebooks") }, LinearLayout.LayoutParams(-2, -2))
        }
        val inProg = shelf.size + issues.size
        val counts = listOfNotNull("$inProg in progress".takeIf { inProg > 0 },
            "${queued.size} next in series".takeIf { queued.isNotEmpty() }, "$finished finished".takeIf { finished > 0 })
        if (counts.isNotEmpty()) below.addView(ui.dotted(counts.joinToString("  ·  "), 13f).apply { setTextColor(ui.muted); maxLines = 3 })
        shelfFooter(below)
    }

    private fun homeRail(parent: LinearLayout, entries: List<Entry>, issues: List<ServerClient.ComicShelfEntry>) {
        val rail = ui.row().apply { gravity = Gravity.TOP }
        val positions = serverShelf.orEmpty().associate { it.work to it.position }
        val width = if (resources.configuration.screenWidthDp >= 600) 148 else 116
        // The full shelf (including option menus) stays available via See all.
        val books = entries.sortedByDescending { e ->
            e.book?.let { b -> maxOf(state.readAt(b.id), state.playedAt(b.id), state.shelvedAt(b.id)) }
                ?: positions[e.work?.id]?.updated ?: 0L
        }.take(12)
        for (e in books) {
            val b = e.book
            val audio = e.hasAudio && (!e.hasEbook || b != null && state.playedAt(b.id) > state.readAt(b.id))
            val pct = when {
                b == null -> elsewherePercent(e.work!!, positions[e.work.id])
                audio -> Figures.percent(state.audio(b.id), b.duration)
                else -> Figures.percent(state.passage(b.id), b.passages.size)
            }
            val cell = ui.column().apply {
                isClickable = true; isFocusable = true; ui.remoteFocus(this)
                contentDescription = "Open ${e.title}, $pct%"
                setOnClickListener { e.open() }
                if (b != null) setOnLongClickListener { bookOptions(b); true }
            }
            val cover = FrameLayout(this)
            cover.addView(coverFor(e, width, width * 3 / 2, Gravity.BOTTOM), FrameLayout.LayoutParams(-1, -1))
            cover.addView(ImageView(this).apply {
                background = ui.shape(0xDF07131E.toInt(), 5)
                setImageDrawable(BookishIcon(if (audio) "headphones" else "book", Color.WHITE))
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }, FrameLayout.LayoutParams(dp(24), dp(24), Gravity.BOTTOM or Gravity.START).apply { bottomMargin = dp(6); marginStart = dp(6) })
            cell.addView(cover, LinearLayout.LayoutParams(-1, dp(width * 3 / 2)))
            cell.addView(ui.progressBar(pct), LinearLayout.LayoutParams(-1, dp(4)))
            ui.space(cell, 8)
            cell.addView(ui.text(e.title, 14f).apply { typeface = ui.sansMedium; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(cell, 4)
            cell.addView(ui.text("$pct%  ·  ${e.author}", 12f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
            rail.addView(cell, LinearLayout.LayoutParams(dp(width), -2).apply { if (rail.childCount > 0) marginStart = dp(12) })
        }
        for (issue in issues.take(6)) rail.addView(comicScreens.shelfCell(issue, widthDp = width, rail = true) { redisplay?.invoke() }, LinearLayout.LayoutParams(dp(width), -2).apply { if (rail.childCount > 0) marginStart = dp(12) })
        parent.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            addView(rail)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
    }

    private fun shelfFooter(content: LinearLayout) {
        if (state.serverToken.isNotBlank() && state.serverUrl.isNotBlank()) {
            ui.space(content, 22)
            val statsRow = ui.row().apply { minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; contentDescription = "Your statistics"; setOnClickListener { statsScreen() } }
            // The parts of the line (this week, listening, reading, the streak) are kept whole: a wrap falls between two, with no dot at its end.
            val line = ui.dotted("Your reading & listening", 13f).apply { setTextColor(ui.accent); maxLines = 3 }
            statsRow.addView(line, LinearLayout.LayoutParams(0, -2, 1f))
            statsRow.addView(ui.icon("chevron", "Your statistics", ui.accent) { statsScreen() })
            content.addView(statsRow)
            fun showStats(text: String) { line.text = text }
            statsLine?.let { showStats(it) }
            // Shown at once from the last answer, and asked for again once that is a minute old.
            if (statsLine == null || SystemClock.elapsedRealtime() - statsLineAt > 60_000) {
                val reqEpoch = identityEpoch
                val client = Server.client(state)
                if (client != null) kotlin.concurrent.thread {
                    val text = runCatching {
                        if (reqEpoch != identityEpoch) return@runCatching null
                        Server.flushSessions(this)
                        if (reqEpoch != identityEpoch) return@runCatching null
                        val r = client.stats(); val week = r.getJSONObject("week")
                        val segments = listOf("This week", "${clockish(week.getLong("listenMs"))} listening", "${clockish(week.getLong("readMs"))} reading") + (if (r.optInt("streak") > 0) listOf("${r.optInt("streak")}-day streak") else emptyList())
                        segments.joinToString("  ·  ")
                    }.getOrNull() ?: return@thread
                    runOnUiThread {
                        if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                        statsLine = text
                        statsLineAt = SystemClock.elapsedRealtime()
                        if (line.isAttachedToWindow) showStats(text)
                    }
                }
            }
        }
        serverLine(content)
    }

    /**
     * Asks for the server's Continue answer alone when the one kept is 15 seconds old or this phone has sent a place since it was
     * kept, and draws Home again only when the answer changed. One ask per draw at most: the ask is stamped at once, so the
     * redraw it causes finds a fresh answer. A failure shows nothing.
     */
    private fun refreshContinueIfStale() {
        if (state.serverUrl.isBlank() || state.serverToken.isBlank()) return
        val now = System.currentTimeMillis()
        val pushed = maxOf(state.placePushedAt, comicScreens.store.lastPushAt, podcastScreens.store.lastPushAt)
        if (now - state.continueFetchedAt < 15_000 && pushed <= state.continueFetchedAt) return
        state.continueFetchedAt = now
        val client = Server.client(state) ?: return
        val generation = libraryGeneration
        val reqEpoch = identityEpoch
        kotlin.concurrent.thread {
            if (reqEpoch != identityEpoch) return@thread
            val changed = fetchContinue(client)
            if (changed && reqEpoch == identityEpoch) runOnUiThread { if (!gone() && reqEpoch == identityEpoch && generation == libraryGeneration && redisplay != null) redisplay?.invoke() }
        }
    }

    /** One continue card of Home: a local book (`book`), a remote server book (`remoteBook`), a comic (`comic`), or a podcast (`podcast`). */
    private class HomeCard(val kind: String, val updated: Long, val book: Book? = null, val comic: ServerClient.ComicContinueItem? = null, val readLast: Boolean = true, val remoteBook: ServerClient.BookContinueItem? = null, val podcast: ServerClient.PodcastContinueItem? = null)

    /**
     * The cards Home shows, newest first. The books are picked by [ContinueRules] from the unfinished, begun books on this phone
     * together with any remote books offered by `GET /api/me/continue` that are not kept here yet (so a second device sees the
     * same reading and listening progress right away). Local books take the later of the server's time and this device's own
     * (`readAt` for page turns, `playedAt` for listening). The comic is the kept offer.
     */
    private fun continueCards(shelved: List<Book>, local: List<Book> = db.books()): List<HomeCard> {
        TestHooks.current?.homeCards(local)?.let { given -> return given.map { HomeCard(it.kind, it.updated, it.book, it.comic) } }
        val answer = state.continueAnswer
        val times = answer?.let { runCatching { ServerClient.continueTimes(it) }.getOrNull() }
        val remoteBooks = answer?.let { runCatching { ServerClient.continueBooks(it) }.getOrNull() }.orEmpty()
        val moved = (serverShelf ?: emptyList()).associate { Server.bookId(it.work) to (it.position?.updated ?: 0L) }
        val byId = HashMap<String, Book>(); val remoteById = HashMap<String, ServerClient.BookContinueItem>()
        val stamps = HashMap<String, Pair<Long, Long>>()
        val candidates = shelved.mapNotNull { b ->
            val hasText = b.passages.isNotEmpty(); val hasAudio = b.tracks.isNotEmpty()
            val placeText = state.passage(b.id) > 0; val placeAudio = state.audio(b.id) > 0
            if (!placeText && !placeAudio) return@mapNotNull null
            val server = state.serverWork(b.id)?.let { times?.get(it) }
            var read = maxOf(server?.first ?: 0L, state.readAt(b.id)); var listen = maxOf(server?.second ?: 0L, state.playedAt(b.id))
            if (times == null && read == 0L && listen == 0L) {
                val last = maxOf(moved[b.id] ?: 0L, state.serverUpdated(b.id))
                if (hasText) read = last
                if (hasAudio) listen = last
            }
            byId[b.id] = b; stamps[b.id] = read to listen
            ContinueRules.Candidate(b.id, hasText, hasAudio, placeText, placeAudio, read, listen)
        }.toMutableList()
        val localById = local.associateBy { it.id }
        for (rb in remoteBooks) {
            val id = Server.bookId(rb.work)
            if (id in byId || id in remoteById) continue
            if (state.finished(id) > 0) continue
            if (id in localById && !state.onShelf(id) && state.shelfOwed(id)) continue
            remoteById[id] = rb; stamps[id] = rb.readAt to rb.listenAt
            candidates.add(ContinueRules.Candidate(id, rb.hasEbook, rb.hasAudio, rb.passage > 0, rb.audio > 0, rb.readAt, rb.listenAt))
        }
        val cards = ContinueRules.pick(candidates).map {
            val localBook = byId[it.id]
            HomeCard(it.kind, it.updated, localBook, readLast = (stamps[it.id]?.let { (r, l) -> r >= l } ?: true), remoteBook = if (localBook == null) remoteById[it.id] else null)
        }.toMutableList()
        podcastScreens.continueOffer()?.let { pod ->
            val podCard = HomeCard("podcast", pod.updated, podcast = pod)
            val listenIdx = cards.indexOfFirst { it.kind == "listening" }
            val bothIdx = cards.indexOfFirst { it.kind == "both" }
            when {
                listenIdx >= 0 -> if (pod.updated > cards[listenIdx].updated) cards[listenIdx] = podCard
                bothIdx >= 0 -> {
                    val bCard = cards[bothIdx]
                    val id = bCard.book?.id ?: bCard.remoteBook?.let { Server.bookId(it.work) }.orEmpty()
                    val (readAt, listenAt) = stamps[id] ?: (0L to bCard.updated)
                    if (pod.updated > listenAt) {
                        if (readAt > 0L) {
                            cards[bothIdx] = HomeCard("reading", readAt, bCard.book, readLast = true, remoteBook = bCard.remoteBook)
                            cards.add(podCard)
                        } else {
                            cards[bothIdx] = podCard
                        }
                    }
                }
                else -> cards.add(podCard)
            }
        }
        comicScreens.continueOffer()?.let { cards.add(HomeCard("comic", it.updated, comic = it)) }
        return cards.sortedByDescending { it.updated }
    }

    /** Cover for a remote Continue book: cached from the server the first time it is shown. */
    private fun remoteContinueCover(item: ServerClient.BookContinueItem, listening: Boolean, width: Int=76, height: Int=114, gravity: Int=Gravity.TOP): CoverSlot {
        val slot = CoverSlot(ui, width, height, gravity, fitHeight = !BuildConfig.TV_BUILD).apply { contentDescription = "Cover of ${item.title}" }
        slot.showPlaceholder(ui.coverTitle(item.title, 12f, 8, 10, 4))
        val kinds = if (item.audioCover) listOf(listening, !listening) else listOf(false)
        loadCover(slot, item.work, width, 0, kinds)
        return slot
    }

    /** Brings a remote Continue book onto this device in streaming mode (no audio download) and opens it straight into the reader or player. */
    private fun openRemoteContinue(item: ServerClient.BookContinueItem, listen: Boolean, busy: (Boolean) -> Unit) {
        val id = Server.bookId(item.work)
        val existing = db.load(id)
        if (existing != null) {
            if (!state.onShelf(existing.id)) state.addToShelf(existing.id)
            withCurrentPlace(existing, busy) { if (listen) { state.active = existing.id; playerScreen(existing) } else showReader(existing) }
            return
        }
        if (placeAsked || !fetching.add(item.work)) return
        placeAsked = true; busy(true)
        val reqEpoch = identityEpoch
        kotlin.concurrent.thread {
            val result = runCatching {
                if (reqEpoch != identityEpoch) error("Session changed")
                val client = Server.client(state) ?: error("Not connected to a server")
                val work = serverWorks?.firstOrNull { it.id == item.work } ?: client.detail(item.work).work
                if (reqEpoch != identityEpoch) error("Session changed")
                Server.add(this, work, download = false).also { if (reqEpoch == identityEpoch) state.addToShelf(it.id) }
            }
            runOnUiThread {
                placeAsked = false; fetching.remove(item.work); busy(false)
                if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                result.onSuccess { book ->
                    if (listen) { state.active = book.id; playerScreen(book) } else showReader(book)
                }.onFailure { note("Could not open ${item.title}: ${it.message}") }
            }
        }
    }

    /** A remote book's continue card (not yet kept on this device): tapping its button streams it from the server and opens right at the synced place. */
    private fun remoteBookCard(content: LinearLayout, c: HomeCard) {
        val r = c.remoteBook!!
        val label = when (c.kind) { "reading" -> "READING"; "listening" -> "LISTENING"; else -> "READING AND LISTENING" }
        val byText = Figures.percent(r.passage, r.passages)
        val byAudio = Figures.percent(r.audio, r.duration)
        val percent = when (c.kind) { "reading" -> byText; "listening" -> byAudio; else -> if (r.passages > 0 && r.passage > 0) byText else byAudio }
        val cover = remoteContinueCover(r, c.kind == "listening", width = if (BuildConfig.TV_BUILD) 76 else 320).apply { elevation = dp(3).toFloat(); isClickable = true; contentDescription = "Open ${r.title}"; setOnClickListener { openWork(r.work) } }
        val figures: View = if (c.kind == "reading") ui.text("$percent%", 12f).apply { setTextColor(ui.muted) }
            else ui.dotted(listOfNotNull("$percent%", if (r.duration > 0) clockish((r.duration - r.audio).coerceAtLeast(0)) + " left" else null).joinToString("  ·  "), 12f).apply { setTextColor(ui.muted); maxLines = 2 }
        fun button(text: String, primary: Boolean, description: String, listen: Boolean): MaterialButton {
            lateinit var go: MaterialButton
            go = ui.cardButton(text, primary, description) { openRemoteContinue(r, listen) { go.text = if (it) "Opening…" else text } }
            return go
        }
        val both = c.kind == "both"
        val read = { button(if (both) "Read" else "Continue reading", c.kind == "reading" || c.readLast, if (both) "Read ${r.title}" else "Continue reading ${r.title}", false) }
        if (both) {
            val pair = ui.buttonRow(equal = true, minHeight = 48, gap = 12)
            pair.addView(read()); pair.addView(button("Listen", !c.readLast, "Listen to ${r.title}", true))
            ui.addContinueCard(content, cover, label, r.title, r.author, percent, figures, null, pair)
        } else {
            val go = if (c.kind == "reading") read() else button("Continue listening", true, "Continue listening ${r.title}", true)
            ui.addContinueCard(content, cover, label, r.title, r.author, percent, figures, go)
        }
    }

    /** A book's card: Reading, Listening, or both with a Read and a Listen button across the card. */
    private fun bookCard(content: LinearLayout, c: HomeCard) {
        val b = c.book!!
        val label = when (c.kind) { "reading" -> "READING"; "listening" -> "LISTENING"; else -> "READING AND LISTENING" }
        val byText = Figures.percent(state.passage(b.id), b.passages.size)
        val byAudio = Figures.percent(state.audio(b.id), b.duration)
        val percent = when (c.kind) { "reading" -> byText; "listening" -> byAudio; else -> if (b.passages.isNotEmpty() && state.passage(b.id) > 0) byText else byAudio }
        val cover = ui.cover(b, if (BuildConfig.TV_BUILD) 76 else 320, 114, Gravity.TOP, fitHeight = true, listening = c.kind == "listening").apply { elevation = dp(3).toFloat(); isClickable = true; contentDescription = "Open ${b.title}"; setOnClickListener { details(b) } }
        val passage = state.passage(b.id)
        val chapter = b.toc.lastOrNull { it.second <= passage }?.first?.takeIf { it.length <= 28 && !BuildConfig.TV_BUILD }
        val figures: View = if (c.kind == "reading") ui.text(listOfNotNull(chapter, "$percent%").joinToString("  ·  "), 13f).apply { setTextColor(ui.muted) }
            else ui.dotted(listOfNotNull("$percent%", if (b.duration > 0) clockish((b.duration - state.audio(b.id)).coerceAtLeast(0)) + " left" else null).joinToString("  ·  "), 12f).apply { setTextColor(ui.muted); maxLines = 2 }
        // The server is asked for the newest place first (a second and a half at most): the button pressed says it is opening.
        fun button(label: String, primary: Boolean, description: String, before: () -> Unit, then: () -> Unit): MaterialButton {
            lateinit var go: MaterialButton
            go = ui.cardButton(label, primary, description) { before(); withCurrentPlace(b, { go.text = if (it) "Opening…" else label }) { then() } }
            return go
        }
        val both = c.kind == "both"
        val read = { button(if (both) "Read" else "Continue reading", c.kind == "reading" || c.readLast, if (both) "Read ${b.title}" else "Continue reading ${b.title}", {}) { showReader(b) } }
        if (both) {
            val pair = ui.buttonRow(equal = true, minHeight = 48, gap = 12)
            pair.addView(read()); pair.addView(button("Listen", !c.readLast, "Listen to ${b.title}", { state.active = b.id }) { playerScreen(b) })
            ui.addContinueCard(content, cover, label, b.title, b.author, percent, figures, null, pair)
        } else {
            val go = if (c.kind == "reading") read() else button("Continue listening", true, "Continue listening ${b.title}", {}) { playerScreen(b) }
            ui.addContinueCard(content, cover, label, b.title, b.author, percent, figures, go)
        }
    }

    /** Progress of a book shelved on another device, from the place the server holds: by sentences, else by audio. */
    private fun elsewherePercent(w: ServerClient.Work, pos: ServerClient.Position?): Int = when {
        pos == null -> 0
        w.hasEbook && w.passages > 0 && pos.passage > 0 -> Figures.percent(pos.passage, w.passages)
        w.duration > 0 -> Figures.percent(pos.audio, w.duration)
        else -> 0
    }

    /** Opens My shelf from Home (or the layout audit): the Finished section starts closed unless [finishedOpen]. */
    internal fun openShelf(finishedOpen: Boolean = false) { finishedExpanded = finishedOpen; shelfPage() }

    /** The comics on this person's shelf as last known (the server's answer with this phone's owed changes over it); none when the server has no comics. */
    private fun shelvedComics(): List<ServerClient.ComicShelfEntry> = TestHooks.current?.comicShelf() ?: if (comicScreens.enabled) comicScreens.store.shelfNow() else emptyList()

    /** My shelf as a wall of covers: what I am reading, then what I have finished. Tap opens, long-press for options. */
    private var shelfRefetched = false
    private fun shelfPage() {
        arrive("shelf")
        current = null
        // A page brought back after the activity was remade (night mode, a font change) has none of the server's lists yet: fetch them once and draw it again.
        if (!shelfRefetched && serverWorks == null && Server.client(state) != null) {
            shelfRefetched = true
            withServerData { if (trail.lastOrNull() == "shelf") shelfPage() }
        }
        val body = screen("")
        pageHeader(body, "MY SHELF") { library() }
        onPullToRefresh { done -> withServerData(force = true) { done(); if (routeNow() == "shelf") shelfPage() } }
        val local = db.books()
        val books = shelfBooks(local)
        val reading = books.reading
        val finished = books.finished
        // Shelved on another device and not here yet: shown with the server's cover; a tap opens its page to bring it over.
        val elsewhere = books.elsewhere
        fun bookCell(e: Entry, line: String): View {
            val cell = ui.column().apply { setPadding(0, dp(6), dp(12), dp(14)); isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Open ${e.title}"; setOnClickListener { e.open() }; if (e.book != null) setOnLongClickListener { bookOptions(e.book); true } }
            // Every cover has the same 100 x 150 dp box with the cover at its foot, so the titles of a row start on one line (a square cover is shorter).
            cell.addView(coverFor(e, 100, 150, Gravity.BOTTOM).apply { elevation = dp(2).toFloat() })
            ui.space(cell, 8)
            cell.addView(ui.coverCaption(e.title))
            cell.addView(ui.dotted(line, 11f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            return cell
        }
        // As many covers across as the width allows (three on a phone upright, a cell is 104 dp at least), no gap beyond each cell's own padding.
        fun wall(parent: LinearLayout, cells: List<View>) { parent.addView(ui.columns(104, gap = 0).apply { cells.forEach { addView(it) } }) }
        fun grid(parent: LinearLayout, entries: List<Entry>, line: (Entry) -> String) = wall(parent, entries.map { bookCell(it, line(it)) })
        // The comics on the shelf (a series or a single issue), mixed with the books; a long-press offers Remove from my shelf and the page is drawn again.
        val comicsOnShelf = shelvedComics()
        fun comicCell(e: ServerClient.ComicShelfEntry): View = comicScreens.shelfCell(e) { shelfPage() }
        // The shelf kept by the server is asked for once the page is up; it is drawn again only when it differs from what was shown.
        val shelfEpoch = identityEpoch
        if (TestHooks.current?.comicShelf() == null && comicScreens.enabled) Server.client(state)?.let { client -> kotlin.concurrent.thread {
            if (shelfEpoch != identityEpoch) return@thread
            if (runCatching { comicScreens.store.refreshShelf(client) }.getOrDefault(false)) runOnUiThread { if (!gone() && shelfEpoch == identityEpoch && routeNow() == "shelf") shelfPage() }
        } }
        // A next-in-series book not yet started sits in its own section below, not among the books in progress.
        val upNext = nextInSeries(serverSeriesProgress).map { Server.bookId(it.first.id) }.toSet()
        val inProgress = reading.filter { it.id !in upNext }.map { Entry(it, serverWorks?.firstOrNull { w -> Server.bookId(w.id) == it.id }) } + elsewhere.filter { Server.bookId(it.id) !in upNext }.map { Entry(null, it) }
        fun bookLine(e: Entry): String { val b = e.book; return when { b == null -> "${elsewherePercent(e.work!!, serverShelf?.firstOrNull { it.work == e.work.id }?.position)}%"; b.passages.isNotEmpty() -> "${Figures.percent(state.passage(b.id), b.passages.size)}%"; b.duration > 0 -> "${Figures.percent(state.audio(b.id), b.duration)}%"; else -> "" } }
        // Books and comics in one order: the book open now first, then what was added last; the books shelved on another device follow.
        val comicsIn = comicsOnShelf.filter { it.state != "finished" }
        val inProgressCells = (inProgress.filter { it.book != null }.map { (if (it.id == state.active) Long.MAX_VALUE else state.shelvedAt(it.id)) to bookCell(it, bookLine(it)) } + comicsIn.map { it.added to comicCell(it) })
            .sortedByDescending { it.first }.map { it.second } + inProgress.filter { it.book == null }.map { bookCell(it, bookLine(it)) }
        val inProgressCount = inProgress.size + comicsIn.size
        body.addView(ui.text("My shelf", 34f, true)); ui.space(body, 6)
        val comicsDone = comicsOnShelf.filter { it.state == "finished" }
        val finishedCount = books.finishedCount + comicsDone.size
        // "books" while only books are on the shelf; "in progress" alone once a comic is.
        body.addView(ui.dotted((if (comicsOnShelf.isEmpty()) "$inProgressCount ${if (inProgressCount == 1) "book" else "books"} in progress" else "$inProgressCount in progress") + (if (finishedCount > 0) "  ·  $finishedCount finished" else ""), 14f).apply { setTextColor(ui.muted); maxLines = 3 })
        ui.space(body, 14)
        if (inProgressCount == 0) { ui.space(body, 12); body.addView(ui.text("Nothing on the shelf. Add books from eBooks or Audiobooks.", 14f).apply { setTextColor(ui.muted) }) }
        else wall(body, inProgressCells)
        // A finished book in a series offers the next one; fetched fresh, since a book may have just been finished.
        val nextBox = ui.column(); body.addView(nextBox)
        fun showNext(progress: List<ServerClient.SeriesProgress>?) {
            nextBox.removeAllViews()
            val next = nextInSeries(progress)
            if (next.isEmpty()) return
            sectionHead(nextBox, "NEXT IN YOUR SERIES", next.size)
            val byWork = next.associate { it.first.id to it.second }
            val shelved = (serverShelf ?: emptyList()).map { it.work }.toSet() + state.shelf().mapNotNull { state.serverWork(it) }
            grid(nextBox, next.map { (w, _) -> Entry(local.firstOrNull { it.id == Server.bookId(w.id) }, w) }) { e -> byWork[e.work?.id]?.let { (if (e.work!!.id in shelved) "On my shelf · " else "") + "${it.finished} of ${it.total} finished" } ?: "" }
        }
        showNext(serverSeriesProgress)
        Server.client(state)?.let { client -> kotlin.concurrent.thread {
            if (shelfEpoch != identityEpoch) return@thread
            val progress = runCatching { client.seriesProgress() }.getOrNull() ?: return@thread
            runOnUiThread {
                if (gone() || shelfEpoch != identityEpoch) return@runOnUiThread
                val before = nextInSeries(serverSeriesProgress).map { it.first.id }.toSet()
                serverSeriesProgress = progress
                if (!nextBox.isAttachedToWindow) return@runOnUiThread
                // A changed set moves books between the sections, so the page is drawn again; otherwise only the section.
                if (nextInSeries(progress).map { it.first.id }.toSet() != before) shelfPage() else showNext(progress)
            }
        } }
        // Finished books that are not kept on this phone (finished on the web or another device, or taken off this one
        // since) are the server's to tell: they belong here as much as the ones that are.
        val finishedAt = HashMap<String, Long>()
        for ((w, at) in books.finishedElsewhere) finishedAt[Server.bookId(w.id)] = at
        for (b in finished) finishedAt[b.id] = state.finished(b.id)
        val allFinished = (finished.map { Entry(it, serverWorks?.firstOrNull { w -> Server.bookId(w.id) == it.id }) } + books.finishedElsewhere.map { Entry(null, it.first) }).sortedByDescending { finishedAt[it.id] ?: 0L }
        // A section that opens and closes in place (no redraw, so the scroll stays). Closed each time the page is opened from Home
        // (`openShelf`); `finishedExpanded` keeps it across a rotation and a redraw, and is not saved anywhere else.
        if (allFinished.isNotEmpty() || comicsDone.isNotEmpty()) {
            val n = allFinished.size + comicsDone.size
            val box = ui.column()
            val finishedCells = allFinished.map { e -> (finishedAt[e.id] ?: 0L) to bookCell(e, "Finished " + java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(java.util.Date(finishedAt[e.id] ?: 0L))) } +
                comicsDone.map { (it.finishedAt ?: it.added) to comicCell(it) }
            wall(box, finishedCells.sortedByDescending { it.first }.map { it.second })
            val chevron = android.widget.ImageView(this).apply { setImageDrawable(BookishIcon("chevron", ui.muted)); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            val row = ui.topRow().apply { setPadding(0, dp(4), 0, dp(4)); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true }
            fun apply() {
                box.visibility = if (finishedExpanded) View.VISIBLE else View.GONE
                chevron.rotation = if (finishedExpanded) 90f else 0f
                row.contentDescription = "Finished, $n ${if (comicsOnShelf.isEmpty()) (if (n == 1) "book" else "books") else (if (n == 1) "item" else "items")}, ${if (finishedExpanded) "expanded" else "collapsed"}"
            }
            row.setOnClickListener { finishedExpanded = !finishedExpanded; apply() }
            row.addView(ui.caption("FINISHED ($n)").apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(chevron, LinearLayout.LayoutParams(dp(18), dp(18)))
            ui.space(body, 22)
            body.addView(row)
            ui.space(body, 10)
            body.addView(box)
            apply()
        } else {
            // Nothing finished yet: the plain header, and below it the hint about where "Mark as finished" is.
            sectionHead(body, "FINISHED", 0)
            body.addView(ui.text("Nothing finished yet. Mark as finished is in a book's options.", 13f).apply { setTextColor(ui.muted) })
        }
        ui.space(body, 24)
        body.addView(ui.text("Long-press a cover for its options, including Remove from my shelf.", 12f).apply { setTextColor(ui.muted) })
    }

    // ---- Formats: eBooks and Audiobooks are two views of one collection. A book with both shows in both.
    private fun sectionName(fmt: String) = if (fmt == "audio") "Audiobooks" else "eBooks"
    private fun otherFmt(fmt: String) = if (fmt == "audio") "ebook" else "audio"
    /** A route's argument starts with the format ("ebook" or "audio") of the section a person, series or genre page belongs to. */
    private fun formatOf(arg: String) = arg.substringBefore(':').takeIf { it == "ebook" || it == "audio" }
    private fun unformat(arg: String) = if (formatOf(arg) != null) arg.substringAfter(':') else arg
    private fun hasFormat(w: ServerClient.Work, fmt: String) = if (fmt == "audio") w.hasAudio else w.hasEbook
    private fun worksIn(fmt: String) = serverWorks.orEmpty().filter { hasFormat(it, fmt) }
    private fun authorsOf(w: ServerClient.Work) = w.authors.ifEmpty { listOf(w.author) }.filter { it.isNotBlank() }
    /** Where a person, series or genre opens: the section last used when the book (or the person) has both formats, else the one it has. */
    private fun pickFormat(inEbook: Boolean, inAudio: Boolean) = when { inAudio && !inEbook -> "audio"; inEbook && !inAudio -> "ebook"; else -> state.lastFormat }
    private fun authorFmt(name: String) = serverWorks.orEmpty().filter { w -> authorsOf(w).any { it.equals(name, true) } }.let { ws -> pickFormat(ws.any { it.hasEbook }, ws.any { it.hasAudio }) }
    private fun seriesFmt(name: String) = serverWorks.orEmpty().filter { w -> w.series.any { it.name.equals(name, true) } }.let { ws -> pickFormat(ws.any { it.hasEbook }, ws.any { it.hasAudio }) }

    /** The authors with a book in this format, by family name, each with how many books and how many of those are synced. */
    private fun authorList(fmt: String): List<ServerClient.PersonSummary> {
        val counts = HashMap<String, IntArray>()
        for (w in worksIn(fmt)) for (a in authorsOf(w)) { val c = counts.getOrPut(a) { IntArray(2) }; c[0]++; if (w.shelf == "ready") c[1]++ }
        return counts.map { (name, c) -> ServerClient.PersonSummary(name, c[0], c[1]) }.sortedWith(compareBy({ it.name.substringAfterLast(' ').lowercase() }, { it.name.lowercase() }))
    }

    /** The series with a book in this format. */
    private fun seriesList(fmt: String): List<ServerClient.SeriesSummary> {
        val groups = LinkedHashMap<String, MutableList<ServerClient.Work>>()
        for (w in worksIn(fmt)) for (s in w.series) groups.getOrPut(s.name) { ArrayList() }.add(w)
        return groups.map { (name, ws) -> ServerClient.SeriesSummary(name, ws.size, ws.count { it.shelf == "ready" }, ws.sumOf { it.duration }, ws.flatMap { authorsOf(it) }.distinct().take(3), null) }.sortedBy { it.name.lowercase() }
    }

    /** One section's whole collection with filter chips: every book that has this format. */
    private fun renderBooks(content: LinearLayout, fmt: String) {
        val every = entries()
        val all = every.filter { it.has(fmt) }
        val other = otherFmt(fmt)
        val filter = if (libraryFilter in setOf("all", "both", "preparing", "only", "device")) libraryFilter else "all"
        val shown = all.filter { e ->
            when (filter) {
                "preparing" -> (e.book != null && readiness(e.book) == Readiness.PREPARING) || (e.work?.shelf == "preparing")
                "both" -> e.has(other)
                "only" -> !e.has(other)
                // Everything the book has is on this phone: the text always is once a book is added; the audio only when it was downloaded (or imported here).
                "device" -> e.book != null && (e.book.tracks.isEmpty() || state.serverWork(e.book.id) == null || state.serverDownloaded(e.book.id))
                else -> true
            }
        }
        sectionHead(content, when (filter) { "all" -> "EVERYTHING"; "preparing" -> "GETTING READY"; "both" -> if (fmt == "audio") "WITH EBOOK" else "WITH AUDIOBOOK"; "only" -> if (fmt == "audio") "AUDIOBOOK ONLY" else "EBOOK ONLY"; else -> "DOWNLOADED" }, shown.size)
        if (shown.isEmpty()) content.addView(ui.text(when {
            every.isEmpty() -> if (Alignment.onDevice) "No books yet. Import one, or connect to your server." else "No books yet. Connect to your server in Settings."
            filter == "device" -> "Nothing is downloaded. A book with audio streams from your server until you choose Download on its page (On this device)."
            all.isEmpty() -> if (fmt == "audio") "No audiobooks in the library yet." else "No ebooks in the library yet."
            else -> "Nothing matches this filter."
        }, 14f).apply { setTextColor(ui.muted) })
        browseBooks(content, shown)
        serverLine(content)
    }

    private fun renderSeries(content: LinearLayout, fmt: String) {
        serverLine(content)
        if (serverWorks == null) return
        val list = seriesList(fmt)
        sectionHead(content, "SERIES", list.size, unit = "series")
        browseRows(content, list, key = { it.name }) { s ->
            val row = ui.row().apply { setPadding(0, dp(10), 0, dp(10)); isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Open series ${s.name}"; setOnClickListener { seriesPage(s.name, fmt) } }
            val info = ui.column()
            info.addView(ui.text(s.name, 18f, true).apply { setLines(1); ellipsize = android.text.TextUtils.TruncateAt.END })
            ui.space(info, 4)
            info.addView(ui.dotted(listOfNotNull(s.authors.joinToString(", ").ifBlank { "Various authors" }, "${s.works} ${if (s.works == 1) "book" else "books"}", "${s.ready} synced".takeIf { s.ready > 0 }, "${s.duration / 3600000} h of audio".takeIf { fmt == "audio" && s.duration > 0 }).joinToString("  ·  "), 12f).apply { setTextColor(ui.muted); setLines(3); ellipsize = android.text.TextUtils.TruncateAt.END })
            row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.icon("chevron", "Open series ${s.name}", ui.muted) { seriesPage(s.name, fmt) })
            row.apply { descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS }
        }
    }

    private fun renderAuthors(content: LinearLayout, fmt: String) {
        serverLine(content)
        if (serverWorks == null) return
        val list = authorList(fmt)
        sectionHead(content, "AUTHORS", list.size, unit = "author")
        browsePeople(content, list, "author") { authorPage(it, fmt) }
    }

    private fun renderGenres(content: LinearLayout, fmt: String) {
        val client = Server.client(state)
        if (client == null) {
            ui.space(content, 24)
            content.addView(ui.text("Genres come from a server library.", 13f).apply { setTextColor(ui.muted) })
            return
        }
        val now = SystemClock.elapsedRealtime()
        val cached = genreCache[fmt]
        // Asked for once a minute at most; a failed answer is not asked for again at once either.
        val last = genreFetched[fmt]
        if (last == null || now - last > 60_000) {
            genreFetched[fmt] = now
            val generation = libraryGeneration
            val reqEpoch = identityEpoch
            kotlin.concurrent.thread {
                val r = runCatching { client.genres(fmt) }
                runOnUiThread {
                    if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                    r.onSuccess { genreCache[fmt] = it; genreError = null }.onFailure { genreError = it.message ?: it.javaClass.simpleName }
                    if (generation == libraryGeneration && redisplay != null) redisplay?.invoke()
                }
            }
        }
        if (cached == null) {
            ui.space(content, 24)
            content.addView(ui.text(if (genreError != null) "This server does not list genres yet, or could not be reached." else "Loading…", 13f).apply { setTextColor(ui.muted) })
            return
        }
        sectionHead(content, "GENRES", cached.size, unit = "genre")
        if (cached.isEmpty()) content.addView(ui.text("No genres are recorded for these books.", 14f).apply { setTextColor(ui.muted) })
        browseRows(content, cached.sortedBy { it.name.lowercase() }, key = { it.name }) { g ->
            nameRow(g.name, g.works.toString(), "genre") { genrePage(g.name, fmt) }
        }
    }

    /** Who reads an entry aloud: the server's list of names, else the one line kept with a book on this device. */
    private fun narratorsOf(e: Entry): List<String> =
        e.work?.narrators?.takeIf { it.isNotEmpty() } ?: listOfNotNull((e.work?.narrator?.takeIf { it.isNotBlank() } ?: e.book?.narrator)?.trim()?.takeIf { it.isNotBlank() })

    /** Every narrator in the collection by family name, each with how many books they read and how many of those are synced. */
    private fun narratorList(all: List<Entry> = entries()): List<ServerClient.PersonSummary> {
        val counts = HashMap<String, IntArray>()
        for (e in all) for (n in narratorsOf(e)) { val c = counts.getOrPut(n) { IntArray(2) }; c[0]++; if (e.ready) c[1]++ }
        return counts.map { (name, c) -> ServerClient.PersonSummary(name, c[0], c[1]) }.sortedWith(compareBy({ it.name.substringAfterLast(' ').lowercase() }, { it.name.lowercase() }))
    }

    private fun renderNarrators(content: LinearLayout) {
        serverLine(content)
        val list = narratorList(entries().filter { it.hasAudio })
        if (list.isEmpty() && serverWorks == null && Server.client(state) != null) return
        sectionHead(content, "NARRATORS", list.size, unit = "narrator")
        if (list.isEmpty()) content.addView(ui.text("No audiobook here names its narrator.", 14f).apply { setTextColor(ui.muted) })
        browsePeople(content, list, "narrator") { narratorPage(it) }
    }

    /** A narrator (always in Audiobooks): everything they read, series first and in order, then the other titles. */
    private fun narratorPage(name: String) {
        arrive("narrator:$name")
        state.lastFormat = "audio"
        current = null
        val body = screen("")
        pageHeader(body, "NARRATOR") { backToSection("audio", "narrators") }
        body.addView(ui.text(name, 28f, true).apply { maxLines = 2 })
        val list = ui.column(); body.addView(list)
        fun render() {
            list.removeAllViews()
            val books = entries().filter { e -> e.hasAudio && narratorsOf(e).any { it.equals(name, true) } }
                .sortedWith(compareBy<Entry>({ it.series.firstOrNull() == null }, { it.series.firstOrNull()?.name?.lowercase().orEmpty() }, { it.series.firstOrNull()?.sequence ?: Double.MAX_VALUE }, { it.title.lowercase() }))
            if (books.isEmpty()) {
                ui.space(list, 16)
                list.addView(ui.text(if (serverWorks == null && serverError == null && Server.client(state) != null) "Loading…" else "Nothing read by $name is in the library now.", 13f).apply { setTextColor(ui.muted) })
                return
            }
            val hours = books.sumOf { it.work?.duration ?: it.book?.duration ?: 0L } / 3600000
            ui.space(list, 6)
            list.addView(ui.dotted(listOfNotNull("${books.size} ${if (books.size == 1) "book" else "books"}", "$hours h of audio".takeIf { hours > 0 }).joinToString("  ·  "), 13f).apply { setTextColor(ui.muted) })
            var group: String? = "\u0000"
            var grid: ColumnsLayout = bookColumns(list)
            for (e in books) {
                val series = e.series.firstOrNull()
                if (series?.name != group) { group = series?.name; sectionHead(list, group?.uppercase() ?: "OTHER BOOKS"); grid = bookColumns(list) }
                entryRow(grid, e, badge = series?.sequence?.let { "#" + if (it == Math.floor(it)) it.toLong().toString() else it.toString() })
            }
        }
        render()
        // Opened before the library answered (a redrawn screen): drawn again when it has.
        withServerData { if (trail.lastOrNull() == "narrator:$name" && list.parent != null) render() }
        onPullToRefresh { done -> withServerData(force = true) { done(); if (routeNow() == "narrator:$name" && list.parent != null) render() } }
    }

    /** Search covers the whole library, both formats. A person, series or genre found opens in the section last used, or in the format it has when it lacks the other. */
    private fun renderSearch(content: LinearLayout, query: String) {
        val q = query.lowercase()
        val all = entries()
        val books = all.filter { e -> e.title.lowercase().contains(q) || e.author.lowercase().contains(q) || e.series.any { it.name.lowercase().contains(q) } || (e.work?.narrators?.any { it.lowercase().contains(q) } == true) || (e.book?.narrator?.lowercase()?.contains(q) == true) }
        val series = serverSeriesList?.filter { it.name.lowercase().contains(q) } ?: emptyList()
        val authors = serverAuthorsList?.filter { it.name.lowercase().contains(q) } ?: emptyList()
        val narrators = narratorList(all).filter { it.name.lowercase().contains(q) }
        if (series.isNotEmpty()) {
            sectionHead(content, "SERIES")
            browseRows(content, series.sortedBy { it.name.lowercase() }, key = { it.name }) { s ->
                nameRow(s.name, s.works.toString(), "series") { seriesPage(s.name, seriesFmt(s.name)) }
            }
        }
        if (authors.isNotEmpty()) {
            sectionHead(content, "AUTHORS")
            browsePeople(content, authors.sortedBy { it.name.substringAfterLast(' ').lowercase() }, "author") { authorPage(it, authorFmt(it)) }
        }
        if (narrators.isNotEmpty()) {
            sectionHead(content, "NARRATORS")
            browsePeople(content, narrators, "narrator") { narratorPage(it) }
        }
        sectionHead(content, "BOOKS", books.size)
        if (books.isEmpty()) {
            content.addView(ui.text("No books match.", 14f).apply { setTextColor(ui.muted) })
            if (Server.client(state) != null) { ui.space(content, 10); content.addView(ui.button("Ask for it", false) { askForBook(query.trim()) }, LinearLayout.LayoutParams(-2, -2)) }
        }
        browseBooks(content, books)
    }

    internal fun pageHeader(body: LinearLayout, caption: String, trailing: View? = null, back: () -> Unit) {
        backTarget = back
        val bar = ui.topRow()
        bar.addView(ui.icon("back", "Back") { goBack(back) })
        bar.addView(ui.caption(caption), LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) bar.addView(trailing)
        body.addView(bar); ui.space(body, 18)
    }

    /** The line under a person's or series' name when the same also exists in the other format: "Also 3 as audiobooks ›", which opens the same page in the other section. */
    private fun alsoLine(parent: LinearLayout, n: Int, other: String, open: () -> Unit) {
        if (n <= 0) return
        val noun = if (other == "audio") (if (n == 1) "an audiobook" else "audiobooks") else (if (n == 1) "an ebook" else "ebooks")
        parent.addView(ui.text("Also $n as $noun  ›", 14f).apply { setTextColor(ui.accent); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Also $n as $noun"; setOnClickListener { open() } })
    }

    /** A series in one section: its books of that format in sequence order, each with its state and a way in. */
    private fun seriesPage(name: String, fmt: String = seriesFmt(name)) {
        arrive("series:$fmt:$name")
        state.lastFormat = fmt
        current = null
        val body = screen("")
        pageHeader(body, "SERIES") { backToSection(fmt, "series") }
        onPullToRefresh { done -> done(); seriesPage(name, fmt) }
        body.addView(ui.text(name, 28f, true).apply { maxLines = 2 })
        val summaryLine = ui.dotted("", 13f).apply { setTextColor(ui.muted); maxLines = 3; visibility = View.GONE; setPadding(0, dp(6), 0, 0) }
        body.addView(summaryLine)
        val alsoBox = ui.column(); body.addView(alsoBox)
        val progressLine = ui.text("", 13f).apply { setTextColor(ui.liveText); visibility = View.GONE; setPadding(0, dp(4), 0, 0) }
        body.addView(progressLine)
        val list = ui.column(); body.addView(list)
        ui.space(list, 16); list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
        val client = Server.client(state) ?: return
        kotlin.concurrent.thread {
            val result = runCatching { client.seriesWorks(name) }
            val progress = runCatching { client.seriesProgress() }.getOrNull()
            runOnUiThread {
                if (current != null || list.parent == null) return@runOnUiThread
                list.removeAllViews()
                val every = result.getOrElse { list.addView(ui.text("Could not load the series: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                val works = every.filter { hasFormat(it, fmt) }
                summaryLine.text = listOf(works.flatMap { authorsOf(it) }.distinct().take(3).joinToString(", "), "${works.size} ${if (works.size == 1) "book" else "books"}", "${works.count { it.shelf == "ready" }} synced").filter { it.isNotBlank() }.joinToString("  ·  ")
                summaryLine.visibility = View.VISIBLE
                alsoLine(alsoBox, every.count { hasFormat(it, otherFmt(fmt)) }, otherFmt(fmt)) { seriesPage(name, otherFmt(fmt)) }
                if (progress != null) serverSeriesProgress = progress
                val p = progress?.firstOrNull { it.name.equals(name, true) }
                val local = db.books().associateBy { it.id }
                val finishedHere = (serverShelf ?: emptyList()).filter { it.state == "finished" }.map { it.work }.toSet()
                // Counted among this section's own books: the server's figure covers the whole series, both formats.
                if (p != null) { progressLine.text = "${works.count { w -> w.id in finishedHere || (local[Server.bookId(w.id)]?.let { state.finished(it.id) > 0 } == true) }} of ${works.size} finished"; progressLine.visibility = View.VISIBLE }
                // One list in series order. After the last finished book, the one being read or, once that is finished, the next
                // carries its state in its status line; the page opens scrolled to it.
                val pinned = (p?.next ?: p?.current)?.let { id -> works.firstOrNull { it.id == id } }
                ui.space(list, 10)
                var pinnedRow: View? = null
                val grid = bookColumns(list)
                for (w in works) {
                    val seq = w.series.firstOrNull { it.name.equals(name, true) }?.sequence
                    val badge = seq?.let { "#" + if (it == Math.floor(it)) it.toLong().toString() else it.toString() }
                    val e = Entry(local[Server.bookId(w.id)], w)
                    val isPinned = w === pinned
                    val line = if (e.finished || w.id in finishedHere) "Finished" else if (isPinned) (if (p?.next != null) "Next up" else "Reading now") else null
                    val r = entryRow(grid, e, badge = badge, line = line, showSeries = false, accent = isPinned && line != "Finished")
                    if (isPinned) pinnedRow = r
                }
                // Once, after the list is laid out: a long series opens on the right book.
                // Only the row's first 64 dp need to show: asking for the whole row nudged a page in landscape up by a few lines, the header half under the status bar, for a row that was already in view.
                pinnedRow?.let { r -> r.post { if (r.isAttachedToWindow) r.requestRectangleOnScreen(android.graphics.Rect(0, 0, r.width, minOf(r.height, dp(64))), true) } }
            }
        }
    }

    /** An author in one section: that format's books, series first, in order, then standalone titles. */
    private fun authorPage(name: String, fmt: String = authorFmt(name)) {
        arrive("author:$fmt:$name")
        state.lastFormat = fmt
        current = null
        val body = screen("")
        pageHeader(body, "AUTHOR") { backToSection(fmt, "authors") }
        onPullToRefresh { done -> done(); authorPage(name, fmt) }
        body.addView(ui.text(name, 28f, true).apply { maxLines = 2 })
        val alsoBox = ui.column(); body.addView(alsoBox)
        val list = ui.column(); body.addView(list)
        ui.space(list, 16); list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
        val client = Server.client(state) ?: return
        kotlin.concurrent.thread {
            val result = runCatching { client.authorWorks(name) }
            runOnUiThread {
                if (current != null || list.parent == null) return@runOnUiThread
                list.removeAllViews()
                val every = result.getOrElse { list.addView(ui.text("Could not load the author: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                val works = every.filter { hasFormat(it, fmt) }
                alsoLine(alsoBox, every.count { hasFormat(it, otherFmt(fmt)) }, otherFmt(fmt)) { authorPage(name, otherFmt(fmt)) }
                if (works.isEmpty()) { ui.space(list, 10); list.addView(ui.text(if (fmt == "audio") "No audiobooks by $name in the library." else "No ebooks by $name in the library.", 13f).apply { setTextColor(ui.muted) }) }
                val local = db.books().associateBy { it.id }
                var group: String? = "\u0000"
                var grid: ColumnsLayout = bookColumns(list)
                for (w in works) {
                    val series = w.series.firstOrNull()
                    val g = series?.name
                    if (g != group) { group = g; sectionHead(list, g?.uppercase() ?: "OTHER BOOKS"); grid = bookColumns(list) }
                    entryRow(grid, Entry(local[Server.bookId(w.id)], w), badge = series?.sequence?.let { "#" + if (it == Math.floor(it)) it.toLong().toString() else it.toString() })
                }
            }
        }
    }

    /** A genre in one section: the name, how many books, and the books as the same rows as All, a page at a time. */
    private fun genrePage(name: String, fmt: String = state.lastFormat) {
        arrive("genre:$fmt:$name")
        state.lastFormat = fmt
        current = null
        val body = screen("")
        pageHeader(body, "GENRE") { backToSection(fmt, "genres") }
        onPullToRefresh { done -> genreCache.clear(); done(); genrePage(name, fmt) }
        body.addView(ui.text(name, 28f, true).apply { maxLines = 2 })
        val countLine = ui.text("", 13f).apply { setTextColor(ui.muted); setPadding(0, dp(6), 0, 0); visibility = View.GONE }
        body.addView(countLine)
        val alsoBox = ui.column(); body.addView(alsoBox)
        val list = ui.column(); body.addView(list)
        ui.space(list, 16); list.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
        val client = Server.client(state) ?: return
        // The same genre in the other section: from the cached list of that format, else one request per page open.
        val other = otherFmt(fmt)
        fun showAlso(all: List<ServerClient.GenreSummary>) {
            val n = all.firstOrNull { it.name.equals(name, true) }?.works ?: 0
            if (alsoBox.parent != null) alsoLine(alsoBox, n, other) { genrePage(name, other) }
        }
        genreCache[other]?.let { showAlso(it) } ?: kotlin.concurrent.thread {
            runCatching { client.genres(other) }.onSuccess { all -> runOnUiThread { genreCache[other] = all; if (current == null) showAlso(all) } }
        }
        kotlin.concurrent.thread {
            val result = runCatching { client.genreWorks(name, fmt) }
            runOnUiThread {
                if (current != null || list.parent == null) return@runOnUiThread
                list.removeAllViews()
                val works = result.getOrElse { list.addView(ui.text("This server does not list genres yet, or could not be reached.", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                val local = db.books().associateBy { it.id }
                val rows = works.sortedBy { it.title.lowercase() }.map { Entry(local[Server.bookId(it.id)], it) }
                countLine.text = "${rows.size} ${if (rows.size == 1) "book" else "books"}"; countLine.visibility = View.VISIBLE
                ui.space(list, 10)
                browseBooks(list, rows)
            }
        }
    }

    private fun workStatusLine(localBook: Book?, work: ServerClient.Work): String = when {
        localBook != null -> shortLine(localBook)
        work.audioOnly -> "Audio only · ready to listen"
        work.shelf == "ready" -> "Synced on your server"
        work.shelf == "preparing" -> when {
            work.status.startsWith("Ebook could not be read") || work.status.startsWith("Failed") -> work.status
            work.passages == 0 -> "Waiting for the ebook to be read"
            work.syncedPercent > 0 -> "Syncing · ${work.syncedPercent}%"
            else -> "Queued for syncing"
        }
        work.hasEbook && !work.hasAudio -> if (work.ebookFormat == "epub") "Ebook only" else "Ebook (${work.ebookFormat.ifBlank { "unknown format" }}) · this app reads EPUB"
        else -> "Audiobook only"
    }

    /** A server work: everything known about it, and the way onto this device and the shelf. */
    private fun bookHeading(body: LinearLayout, cover: CoverSlot, title: String): LinearLayout {
        val head = ui.sideBySide(600, gap = 28, centerStacked = true, stackGap = 20)
        val info = ui.column()
        head.addView(cover.apply { elevation = dp(5).toFloat() }, ViewGroup.MarginLayoutParams(dp(146), dp(218)))
        head.addView(info)
        val frame = FrameLayout(this).apply {
            background = ui.shape(ui.paper, 10)
            clipToOutline = true
            addView(ui.backdrop(cover, detail = true), FrameLayout.LayoutParams(-1, -1))
            addView(head, FrameLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        }
        body.addView(frame)
        info.addView(ui.text(title, 32f, true).apply { gravity = if (resources.configuration.screenWidthDp >= 600) Gravity.START else Gravity.CENTER; letterSpacing = -.03f })
        return info
    }

    private fun bookProgress(info: LinearLayout, book: Book?, work: ServerClient.Work?) {
        val pos = work?.let { w -> serverShelf?.firstOrNull { it.work == w.id }?.position }
        val passage = book?.let { state.passage(it.id) } ?: pos?.passage ?: 0
        val audio = book?.let { state.audio(it.id) } ?: pos?.audio ?: 0L
        if (passage <= 0 && audio <= 0) return
        val pct = when {
            book == null && work != null -> elsewherePercent(work, pos)
            book == null -> return
            passage > 0 && book.passages.isNotEmpty() -> Figures.percent(passage, book.passages.size)
            else -> Figures.percent(audio, book.duration)
        }
        val chapter = if (passage > 0) book?.toc?.lastOrNull { it.second <= passage }?.first else null
        val row = ui.row()
        row.addView(ui.text(chapter ?: if (audio > 0) Alignment.clock(audio) else "Reading progress", 14f).apply {
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(ui.text("$pct%", 14f).apply { setTextColor(ui.accent) })
        info.addView(row)
        ui.space(info, 8)
        info.addView(ui.progressBar(pct), LinearLayout.LayoutParams(-1, dp(4)))
        ui.space(info, 16)
    }

    private fun bookAbout(body: LinearLayout, work: ServerClient.Work?) {
        val description = work?.description?.takeIf { it.isNotBlank() } ?: return
        ui.space(body, 20)
        body.addView(ui.text("About", 21f, true))
        ui.space(body, 8)
        val about = ui.text(description, 15f).apply {
            setLineSpacing(dp(4).toFloat(), 1f)
            maxLines = 7; ellipsize = android.text.TextUtils.TruncateAt.END; touchTarget()
        }
        about.setOnClickListener { about.maxLines = if (about.maxLines == 7) Int.MAX_VALUE else 7 }
        body.addView(about)
    }

    private fun workDetail(work: ServerClient.Work) {
        worksSeen[work.id] = work; arrive("work:${work.id}")
        current = null
        val localBook = db.load(Server.bookId(work.id))
        val onShelf = localBook != null && state.onShelf(localBook.id)
        val workFmt = pickFormat(work.hasEbook, work.hasAudio)
        val missingKind = when {
            work.hasEbook && !work.hasAudio -> "audiobook"
            work.hasAudio && !work.hasEbook && !work.audioOnly -> "ebook"
            else -> null
        }
        var pendingReq: ServerClient.Wanted? = null
        val body = screen("")
        val listsLine = ui.text("", 13f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted); visibility = View.GONE }
        fun wanted() = TestHooks.current?.wanted() == true || serverLists?.firstOrNull { it.kind == "want" }?.works?.contains(work.id) == true
        fun updateListsLine() {
            val names = buildList {
                if (!onShelf && wanted()) add("Want to read")
                serverLists?.filter { it.kind == "list" && work.id in it.works }?.forEach { add(it.name) }
            }
            if (names.isEmpty()) listsLine.visibility = View.GONE
            else { listsLine.text = "In ${names.joinToString(", ")}"; listsLine.visibility = View.VISIBLE }
        }
        val hasMenu = localBook != null || work.hasAudio || Server.client(state) != null
        fun workOptions() {
            val items = mutableListOf<Pair<String, () -> Unit>>()
            if (localBook != null) {
                if (onShelf) items += "Remove from my shelf" to { shelfRemove(localBook.id); workDetail(work) }
                items += "Book details" to { details(localBook) }
            }
            if (work.hasAudio && (localBook == null || !state.serverDownloaded(localBook.id))) {
                items += "Download for offline" to {
                    if (localBook != null) downloadAudioFor(localBook) { workDetail(work) }
                    else addServerWork(work, true, toShelf = true)
                }
            }
            if (Server.client(state) != null) {
                if (!onShelf) {
                    items += (if (wanted()) "✓ Want to read" else "Want to read") to {
                        val on = !wanted()
                        onServer({ it.collect("want", work.id, on); it.collections() }) {
                            serverLists = it; updateListsLine()
                            note(if (on) "${work.title} is on Want to read" else "${work.title} is off Want to read")
                        }
                    }
                }
                items += "Collections" to { collectionsSheet(work.id, work.title) }
            }
            if (items.isNotEmpty()) choose(items.map { it.first }) { i -> items[i].second() }
        }
        pageHeader(body, "ON YOUR SERVER", trailing = if (hasMenu) ui.icon("more", "Book options") { workOptions() } else null) { library() }
        // From 600 dp wide the cover stands left and the title, facts and buttons right; narrower, the cover sits above them as it always did.
        val info = bookHeading(body, serverCover(work, 146, 218), work.title)
        val align = if (resources.configuration.screenWidthDp >= 600) Gravity.START else Gravity.CENTER
        if (work.subtitle.isNotBlank()) { ui.space(info, 4); info.addView(ui.text(work.subtitle, 15f).apply { gravity = align; setTextColor(ui.muted) }) }
        ui.space(info, 8)
        val authorsRow = ui.row().apply { gravity = align }
        for ((i, a) in (work.authors.ifEmpty { listOf(work.author) }).withIndex()) authorsRow.addView(ui.text((if (i > 0) ", " else "") + a, 16f).apply { setTextColor(ui.accent); minimumHeight = dp(48); minimumWidth = dp(48); gravity = Gravity.CENTER_VERTICAL or align; isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = "Open author $a"; setOnClickListener { authorPage(a, workFmt) } })
        info.addView(authorsRow)
        if (work.narrators.isNotEmpty()) {
            val readBy = ui.row().apply { gravity = align }
            readBy.addView(ui.text("Read by ", 14f).apply { setTextColor(ui.muted) })
            for ((i, n) in work.narrators.withIndex()) readBy.addView(ui.text((if (i > 0) ", " else "") + n, 14f).apply { setTextColor(ui.accent); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL or align; isClickable = true; isFocusable = true; ui.remoteFocus(this); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; contentDescription = "Open narrator $n"; setOnClickListener { narratorPage(n) } })
            info.addView(readBy)
        }
        if (work.series.isNotEmpty()) {
            ui.space(info, 10)
            val chips = ui.row().apply { gravity = align }
            for (s in work.series) chips.addView(ui.button(s.label, false) { seriesPage(s.name, workFmt) }.apply { textSize = 12f; minHeight = dp(34); insetTop = 0; insetBottom = 0; setPadding(dp(12), 0, dp(12), 0) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            info.addView(chips)
        }
        ui.space(info, 14)
        val facts = listOfNotNull(
            work.duration.takeIf { it > 0 }?.let { Alignment.clock(it) },
            work.passages.takeIf { it > 0 }?.let { "%,d sentences".format(it) },
            work.publishedYear.takeIf { it.isNotBlank() },
            work.rating.takeIf { it > 0 }?.let { "★ " + (if (it == Math.floor(it)) it.toLong().toString() else "%.1f".format(it)) },
        )
        if (facts.isNotEmpty()) info.addView(ui.dotted(facts.joinToString("  ·  "), 13f).apply { gravity = align; setTextColor(ui.muted) })
        ui.space(info, 8)
        val statusLine = ui.text(workStatusLine(localBook, work), 13f).apply { gravity = align; setTextColor(if (work.shelf == "ready" || work.audioOnly) ui.liveText else ui.muted) }
        info.addView(statusLine)
        ui.space(info, 4)
        info.addView(listsLine)
        ui.space(info, 20)
        bookProgress(info, localBook, work)
        val actions = ui.buttonRow(equal = true, minHeight = 54)
        fun reqLabel(kind: String, requested: Boolean) = when {
            requested && kind == "audiobook" -> "✓ Audiobook requested"
            requested -> "✓ Ebook requested"
            kind == "audiobook" -> "Request audiobook"
            else -> "Request ebook"
        }
        var reqButton: TextView? = null
        var checkDetail: () -> Unit = {}
        var schedulePoll: () -> Unit = {}
        if (Server.client(state) != null && missingKind != null) {
            reqButton = ui.button(reqLabel(missingKind, false), false) {
                val b = reqButton ?: return@button
                if (pendingReq != null) { wantedScreen(); return@button }
                b.isEnabled = false
                onServer({ it.ask(work.title, work.authors.firstOrNull().orEmpty().ifBlank { work.author }, missingKind, "") }, failed = { b.isEnabled = true }) { q ->
                    b.isEnabled = true
                    if (q.status == "wanted") {
                        pendingReq = q
                        b.text = reqLabel(missingKind, true)
                        statusLine.text = if (missingKind == "audiobook") "Ebook only · audiobook requested" else "Audiobook only · ebook requested"
                        schedulePoll()
                    } else if (q.status == "arrived") {
                        serverFetchedAt = 0L
                        checkDetail()
                    }
                    note(if (q.status == "arrived") "The library already has ${q.title}" else "${if (missingKind == "audiobook") "Audiobook" else "Ebook"} requested")
                }
            }
        }
        val readable = work.hasEbook && work.ebookFormat == "epub"
        val canRead = localBook?.passages?.isNotEmpty() == true || readable
        val canListen = localBook?.tracks?.isNotEmpty() == true || work.hasAudio
        if (canRead || canListen) {
            if (canRead) {
                lateinit var readBtn: TextView
                readBtn = ui.button("Read", true) {
                    if (localBook != null && localBook.passages.isNotEmpty()) {
                        withCurrentPlace(localBook, busy = { b -> readBtn.isEnabled = !b }) { showReader(localBook) }
                    } else {
                        readBtn.isEnabled = false; readBtn.text = "Opening…"
                        addServerWork(work, download = localBook != null && state.serverDownloaded(localBook.id), toShelf = onShelf, openAs = "read") {
                            readBtn.isEnabled = true; readBtn.text = "Read"
                        }
                    }
                }
                actions.addView(readBtn)
            }
            if (canListen) {
                lateinit var listenBtn: TextView
                listenBtn = ui.button("Listen", !canRead) {
                    if (localBook != null && localBook.tracks.isNotEmpty()) {
                        withCurrentPlace(localBook, busy = { b -> listenBtn.isEnabled = !b }) { state.active = localBook.id; details(localBook); playerScreen(localBook) }
                    } else {
                        listenBtn.isEnabled = false; listenBtn.text = "Opening…"
                        addServerWork(work, download = localBook != null && state.serverDownloaded(localBook.id), toShelf = onShelf, openAs = "listen") {
                            listenBtn.isEnabled = true; listenBtn.text = "Listen"
                        }
                    }
                }
                actions.addView(listenBtn)
            }
            info.addView(actions)
            val secondary = ui.buttonRow(equal = true, minHeight = 48)
            if (!onShelf) {
                secondary.addView(ui.button("Add to my shelf", false) {
                    if (localBook != null && !companionAvailable(localBook, work)) { shelfAdd(localBook.id); workDetail(work) }
                    else addServerWork(work, localBook != null && state.serverDownloaded(localBook.id), toShelf = true)
                })
            }
            if (reqButton != null) secondary.addView(reqButton)
            if (secondary.childCount > 0) {
                ui.space(info, 8)
                info.addView(secondary)
            }
            if (localBook == null) {
                ui.space(info, 6)
                info.addView(ui.text(when {
                    !work.hasAudio -> "The ebook alone: your server has no audiobook for it."
                    work.shelf == "preparing" && work.status.startsWith("Failed: only") -> "Your server found too little of this book's text in the audiobook, so the text cannot follow the narration. The audiobook may be a different book or edition, or the book is not in English. You can still ${if (readable) "read it and listen to it" else "listen to it"}."
                    work.shelf == "preparing" && Server.isFailed(work.status) -> "Your server could not finish matching this book. You can still ${if (readable) "read it and listen to it" else "listen to it"}."
                    work.shelf == "preparing" -> "Your server is still matching the text to the audio. You can read and listen now; the text follows the narration for what is matched so far, and the rest arrives by itself."
                    !readable -> "The audiobook alone: streams from your server; Download for offline is in ⋯."
                    else -> "Streams audio from your server; Download for offline is in ⋯."
                }, 12f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) })
            }
        } else {
            info.addView(ui.text("This ebook is ${work.ebookFormat.ifBlank { "in a format" }.let { if (it == "in a format") it else "a ${it.uppercase()} file" }} this app cannot open: it reads EPUB.", 13f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) })
            if (reqButton != null) { ui.space(info, 10); actions.addView(reqButton); info.addView(actions) }
        }
        if (localBook != null && companionAvailable(localBook, work)) {
            ui.space(body, 14)
            body.addView(settingRow(if (localBook.tracks.isEmpty()) "The audiobook is on your server now" else "The ebook is on your server now", companionSubtitle(work), "plus") {
                addServerWork(work, state.serverDownloaded(localBook.id), toShelf = onShelf)
            })
        }
        if (Server.client(state) != null) {
            updateListsLine()
            TestHooks.current?.wantRefresh { updateListsLine() }
            // Quietly: a book's page opened without a connection says nothing about it.
            onServer({ it.collections() }, quiet = true) { serverLists = it; if (routeNow() == "work:${work.id}") updateListsLine() }
            var detailInFlight = false
            fun stopPoll() {
                screenRefresh?.let { handler.removeCallbacks(it) }
                screenRefresh = null
            }
            var runDetail: (Boolean, () -> Unit) -> Unit = { _, done -> done() }
            schedulePoll = {
                stopPoll()
                val poll = Runnable { if (activityResumed && routeNow() == "work:${work.id}") runDetail(false) {} }
                screenRefresh = poll
                if (activityResumed) handler.postDelayed(poll, 15_000)
            }
            runDetail = { manual, onDone ->
                val client = Server.client(state)
                if (client == null || (detailInFlight && !manual)) {
                    onDone()
                } else {
                    detailInFlight = true
                    kotlin.concurrent.thread {
                        val r = runCatching { client.detail(work.id) }
                        runOnUiThread {
                            detailInFlight = false
                            if (gone() || routeNow() != "work:${work.id}") { onDone(); return@runOnUiThread }
                            val err = r.exceptionOrNull()
                            if (err is ServerRefusal && err.status == 404) {
                                // Pairing with a newly arrived companion under the other half's key replaces the old work id.
                                findReplacedWork(work, pendingReq?.id, onFound = { hit ->
                                    onDone()
                                    if (routeNow() != "work:${work.id}") return@findReplacedWork
                                    stopPoll()
                                    if (trail.lastOrNull() == "work:${work.id}") trail.removeAt(trail.lastIndex)
                                    workDetail(hit)
                                    if (missingKind != null) note(if (missingKind == "audiobook") "The audiobook is in the library now" else "The ebook is in the library now")
                                }, onMiss = {
                                    onDone()
                                    if (pendingReq != null) schedulePoll()
                                })
                                return@runOnUiThread
                            }
                            val d = r.getOrNull()
                            if (d == null) {
                                onDone()
                                if (manual) note("Could not reach your server")
                                if (pendingReq != null || (work.shelf == "preparing" && !Server.isFailed(work.status))) schedulePoll()
                                return@runOnUiThread
                            }
                            cacheWork(d.work)
                            if (workChanged(work, d.work)) {
                                val arrivedNow = pendingReq != null && ((missingKind == "ebook" && d.work.hasEbook) || (missingKind == "audiobook" && d.work.hasAudio))
                                serverFetchedAt = 0L
                                stopPoll()
                                onDone()
                                val y = screenScroll?.scrollY ?: 0
                                workDetail(d.work)
                                if (y > 0) screenScroll?.let { s -> s.post { s.scrollTo(0, y) } }
                                if (arrivedNow) note(if (missingKind == "audiobook") "The audiobook is in the library now" else "The ebook is in the library now")
                                return@runOnUiThread
                            }
                            if (missingKind != null) {
                                if (d.work.audioOnly || (d.work.hasAudio && d.work.hasEbook)) {
                                    pendingReq = null
                                    reqButton?.visibility = View.GONE
                                    stopPoll()
                                } else if (d.pendingRequest != null) {
                                    pendingReq = d.pendingRequest
                                    reqButton?.visibility = View.VISIBLE
                                    reqButton?.text = reqLabel(missingKind, true)
                                    statusLine.text = if (missingKind == "audiobook") "Ebook only · audiobook requested" else "Audiobook only · ebook requested"
                                    schedulePoll()
                                    if (manual) triggerAdminScan("work:${work.id}") { runDetail(false) {} }
                                } else {
                                    pendingReq = null
                                    reqButton?.visibility = View.VISIBLE
                                    reqButton?.text = reqLabel(missingKind, false)
                                    statusLine.text = workStatusLine(localBook, d.work)
                                    stopPoll()
                                }
                            } else if (d.work.shelf == "preparing" && !Server.isFailed(d.work.status)) {
                                statusLine.text = workStatusLine(localBook, d.work)
                                schedulePoll()
                            } else {
                                stopPoll()
                            }
                            onDone()
                        }
                    }
                }
            }
            checkDetail = { runDetail(false) {} }
            onScreenResume = { runDetail(false) {} }
            onPullToRefresh { done ->
                onServer({ it.collections() }, quiet = true) { serverLists = it; if (routeNow() == "work:${work.id}") updateListsLine() }
                runDetail(true, done)
            }
            runDetail(false) {}
        }
        if (work.genres.isNotEmpty()) {
            ui.space(body, 16)
            val wrap = ui.row().apply { setPadding(0, dp(6), 0, dp(6)) }  // room above and below the chips for their 48 dp touch area
            val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(wrap) }
            for (g in work.genres.take(8)) wrap.addView(ui.text(g, 12f).apply { setTextColor(ui.accent); minimumHeight = dp(36); gravity = Gravity.CENTER_VERTICAL; isClickable = true; contentDescription = "Open genre $g"; setOnClickListener { genrePage(g, workFmt) }; background = ui.shape(ui.surface, 10); setPadding(dp(10), dp(5), dp(10), dp(5)); touchTarget() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            body.addView(scroll)
        }
        bookAbout(body, work)
        if (work.publisher.isNotBlank()) { ui.space(body, 14); body.addView(ui.text("Published by ${work.publisher}${if (work.publishedYear.isNotBlank()) ", ${work.publishedYear}" else ""}", 12f).apply { setTextColor(ui.muted) }) }
        ui.space(body, 30)
    }

    /**
     * Before opening a server book straight from the shelf: its newest place from the server, taken, or the question
     * when two devices left it far apart; then `open`. The server gets a second and a half (offline, the book opens at
     * once); an answer after the book has opened never moves it quietly, since the reader or player is already at the
     * old place: a newer place then comes as the question too.
     */
    private fun withCurrentPlace(b: Book, busy: (Boolean) -> Unit = {}, open: () -> Unit) {
        if (state.serverWork(b.id) == null || state.serverToken.isBlank()) { open(); return }
        // One wait at a time: a second press while the first is still asking opens nothing twice.
        if (placeAsked) return
        placeAsked = true; busy(true)
        val reqEpoch = identityEpoch
        var opened = false
        val answer = { r: Server.Pulled ->
            if (reqEpoch != identityEpoch) {
                if (!opened) { opened = true; placeAsked = false; busy(false) }
            } else {
                val remote = (r as? Server.Pulled.Newer)?.remote ?: (r as? Server.Pulled.Apart)?.remote
                when {
                    !opened -> { opened = true; placeAsked = false; busy(false); when (r) { is Server.Pulled.Newer -> { takePlace(b, r.remote); open() }; is Server.Pulled.Apart -> askWhichPlace(b, r.remote) { open() }; else -> open() } }
                    remote != null -> askWhichPlace(b, remote) { there -> if (there && reader != null && current?.id == b.id) showReader(b) }
                }
            }
        }
        kotlin.concurrent.thread {
            val r = if (reqEpoch == identityEpoch) runCatching { Server.sync(this, b.id) }.getOrDefault(Server.Pulled.Nothing) else Server.Pulled.Nothing
            runOnUiThread { if (!gone()) answer(r) }
        }
        handler.postDelayed({
            if (!opened && !gone()) {
                opened = true; placeAsked = false; busy(false)
                if (reqEpoch == identityEpoch) open()
            }
        }, 1500)
    }
    /** True while a book's newest place is being asked for before it opens (`withCurrentPlace`). */
    private var placeAsked = false

    /** Takes another device's place; a player holding this book (paused) moves with it. */
    private fun takePlace(b: Book, remote: ServerClient.Position) {
        Server.keepRemote(this, b.id, remote)
        if (PlaybackService.playingBook() == b.id) PlaybackService.send(this, "seek", b.id, remote.audio)
    }

    /** The text's chapter and how far through when there is a sentence; otherwise the audio's chapter and time. */
    private fun placeText(b: Book, passage: Int, audio: Long): String = when {
        passage <= 0 && audio <= 0 -> "the beginning"
        passage > 0 && b.passages.isNotEmpty() -> listOfNotNull(b.toc.filter { it.second <= passage }.maxByOrNull { it.second }?.first?.trim(), "${Figures.percent(passage, b.passages.size)}% through").joinToString(", ")
        else -> {
            // Heard, not read: the ebook's chapter of the sentence narrated there (as the web names it), else the audio's own mark.
            val heard = db.atTime(b.id, audio)?.passage
            val chapter = heard?.let { s -> b.toc.filter { it.second <= s }.maxByOrNull { it.second }?.first?.trim() }?.takeIf { it.isNotBlank() } ?: b.chapters.lastOrNull { it.start <= audio }?.title?.trim()
            listOfNotNull(chapter, Alignment.clock(audio)).joinToString(", ")
        }
    }

    /** Two devices left the book far apart: the person picks the place. Nothing moves until they do. `then(true)` after Go there. */
    private fun askWhichPlace(b: Book, remote: ServerClient.Position, then: (Boolean) -> Unit) {
        // A dialog cannot be shown on a screen that was rotated away or closed; the question comes again next time.
        if (gone()) return
        // One question at a time: a second answer about the same book while it is showing adds nothing.
        if (askingPlace == b.id) return
        askingPlace = b.id
        val there = placeText(b, remote.passage, remote.audio)
        val here = placeText(b, state.passage(b.id), state.audio(b.id))
        val who = remote.by.ifBlank { "Another device" }
        val ago = android.text.format.DateUtils.getRelativeTimeSpanString(remote.updated, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
        UnisonDialogBuilder(this).setTitle("Two places in ${b.title}")
            .setMessage("$who left it at $there, $ago.\n\nThis phone is at $here.")
            .setPositiveButton("Go there") { _, _ -> takePlace(b, remote); then(true) }
            .setNegativeButton("Stay here") { _, _ -> kotlin.concurrent.thread { Server.push(this, b.id, force = true) }; then(false) }
            .setOnCancelListener { then(false) }
            .setOnDismissListener { askingPlace = null }
            .show()
    }
    private var askingPlace: String? = null
    private var askingPodcastConflictId: String? = null

    /** Far 409 conflict on an active podcast episode: lets the user pick remote or local and resumes saving. */
    internal fun askPodcastConflict(conflict: PlaybackService.PodcastConflict) {
        if (gone() || askingPodcastConflictId == conflict.episodeId) return
        askingPodcastConflictId = conflict.episodeId
        val who = conflict.remoteBy.ifBlank { "Another device" }
        val there = if (conflict.remoteFinished) "the end (finished)" else Alignment.clock(conflict.remotePosition)
        val here = Alignment.clock(conflict.localPosition)
        UnisonDialogBuilder(this)
            .setTitle("Two places in ${conflict.episodeTitle}")
            .setMessage("$who left it at $there.\n\nThis device is at $here.")
            .setPositiveButton("Go there") { _, _ ->
                PlaybackService.resolvePodcastConflict(conflict.episodeId, goRemote = true)
            }
            .setNegativeButton("Stay here") { _, _ ->
                PlaybackService.resolvePodcastConflict(conflict.episodeId, goRemote = false)
            }
            .setOnDismissListener { if (askingPodcastConflictId == conflict.episodeId) askingPodcastConflictId = null }
            .show()
    }

    /** The server's address as the sign-in screen shows it; a plain http address says what that means. */
    internal fun serverLabel(typed: String): String {
        val address = ServerClient.normalize(typed)
        return if (address.startsWith("http://")) "$address  ·  not encrypted: your password and books can be read on the network" else address.removePrefix("https://")
    }

    /** True once this screen instance is finishing or destroyed (a rotation, a theme change): background answers must stop there. */
    internal fun gone() = isFinishing || isDestroyed

    private fun details(b: Book) {
        arrive("book:${b.id}")
        val detailsEpoch = identityEpoch
        if (state.serverWork(b.id) != null) kotlin.concurrent.thread {
            if (detailsEpoch != identityEpoch) return@thread
            val pulled = runCatching { Server.sync(this, b.id) }.getOrDefault(Server.Pulled.Nothing)
            if (detailsEpoch != identityEpoch) return@thread
            val marks = runCatching { Server.pullMarks(this, b.id) }.getOrDefault(false)
            if (detailsEpoch != identityEpoch) return@thread
            // Added while the server was still syncing it: what has been matched since.
            val grew = runCatching { Server.refreshSync(this, b.id) }.getOrDefault(false)
            runOnUiThread {
                // The person has moved on (to its bookmarks, its sync screen, another book): the answer waits for next time.
                if (gone() || detailsEpoch != identityEpoch || current?.id != b.id || trail.lastOrNull() !in setOf("book:${b.id}", "reader:${b.id}")) return@runOnUiThread
                // Still on the book's page: a newer place is taken and shown. Already reading: the text never moves by
                // itself, so it comes as the question.
                val reopen = { there: Boolean -> if (there && current?.id == b.id) { if (reader == null) details(b) else showReader(b) } }
                when (pulled) {
                    is Server.Pulled.Newer -> if (reader == null) { takePlace(b, pulled.remote); details(b) } else askWhichPlace(b, pulled.remote, reopen)
                    is Server.Pulled.Apart -> askWhichPlace(b, pulled.remote, reopen)
                    else -> if ((marks || grew) && reader == null) details(db.load(b.id) ?: b)
                }
            }
        }
        current = b; state.active = b.id
        val body = screen("")
        pageHeader(body, if (state.onShelf(b.id)) "ON MY SHELF" else "IN YOUR LIBRARY", trailing = ui.icon("more", "Book options") { bookOptions(b) }) { library() }
        val info = bookHeading(body, ui.cover(b, 146, 218), b.title)
        val align = if (resources.configuration.screenWidthDp >= 600) Gravity.START else Gravity.CENTER
        ui.space(info, 10)
        info.addView(ui.text(b.author, 17f).apply { gravity = align; setTextColor(ui.accent) })
        val serverWorkId = state.serverWork(b.id)
        val cachedWork = serverWorkId?.let { id -> serverWorks?.firstOrNull { it.id == id } ?: worksSeen[id] }
        val metadata = listOfNotNull(cachedWork?.publishedYear, cachedWork?.genres?.firstOrNull()).filter { it.isNotBlank() }
        if (metadata.isNotEmpty()) {
            ui.space(info, 10)
            info.addView(ui.text(metadata.joinToString("  ·  "), 14f).apply { gravity = align; setTextColor(ui.muted) })
        }
        if (b.narrator.isNotBlank()) { ui.space(info, 8); info.addView(ui.text("Read by ${b.narrator}", 12f).apply { gravity = align; setTextColor(ui.muted) }) }
        ui.space(info, 24)
        val actions = ui.buttonRow(equal = true, minHeight = 54)
        bookProgress(info, b, cachedWork)
        if (b.passages.isNotEmpty()) actions.addView(ui.button(if (state.passage(b.id) > 0) "Continue reading" else "Read", true) { showReader(b) })
        if (b.tracks.isNotEmpty()) actions.addView(ui.button(if (state.audio(b.id) > 0) "Continue listening" else "Listen", b.passages.isEmpty()) { playerScreen(b) })
        val localMissingKind = when {
            b.passages.isNotEmpty() && b.tracks.isEmpty() -> "audiobook"
            b.tracks.isNotEmpty() && b.passages.isEmpty() -> "ebook"
            else -> null
        }
        val missingKind = if (serverWorkId != null && Server.client(state) != null) when (localMissingKind) {
            "audiobook" -> if (cachedWork?.hasAudio != true) "audiobook" else null
            "ebook" -> if (cachedWork?.hasEbook != true && cachedWork?.audioOnly != true) "ebook" else null
            else -> null
        } else null
        var pendingReq: ServerClient.Wanted? = null
        var reqBtn: TextView? = null
        var checkBookDetail: () -> Unit = {}
        var scheduleBookPoll: () -> Unit = {}
        fun reqLabel(kind: String, requested: Boolean) = when {
            requested && kind == "audiobook" -> "✓ Audiobook requested"
            requested -> "✓ Ebook requested"
            kind == "audiobook" -> "Request audiobook"
            else -> "Request ebook"
        }
        if (serverWorkId != null && missingKind != null) {
            reqBtn = ui.button(reqLabel(missingKind, false), false) {
                val btn = reqBtn ?: return@button
                if (pendingReq != null) { wantedScreen(); return@button }
                btn.isEnabled = false
                onServer({ it.ask(b.title, b.author, missingKind, "") }, failed = { btn.isEnabled = true }) { q ->
                    btn.isEnabled = true
                    if (q.status == "wanted") {
                        pendingReq = q
                        btn.text = reqLabel(missingKind, true)
                        scheduleBookPoll()
                    } else if (q.status == "arrived") {
                        serverFetchedAt = 0L
                        checkBookDetail()
                    }
                    note(if (q.status == "arrived") "The library already has ${q.title}" else "${if (missingKind == "audiobook") "Audiobook" else "Ebook"} requested")
                }
            }
            actions.addView(reqBtn)
        }
        info.addView(actions)
        bookAbout(body, cachedWork)
        ui.space(body, 24); ui.rule(body); ui.space(body, 12)
        // Added as one half alone, and the server has since got the other: show at the top so one tap brings it over.
        val companionSlot = ui.column()
        body.addView(companionSlot)
        fun renderCompanion(w: ServerClient.Work?) {
            companionSlot.removeAllViews()
            if (w != null && companionAvailable(b, w)) {
                companionSlot.addView(settingRow(if (b.tracks.isEmpty()) "The audiobook is on your server now" else "The ebook is on your server now", companionSubtitle(w), "plus") { addServerWork(w, state.serverDownloaded(b.id), toShelf = false) })
            }
        }
        renderCompanion(cachedWork)
        body.addView(settingRow(if (state.onShelf(b.id)) "On my shelf" else "Not on my shelf", if (state.onShelf(b.id)) "Since ${java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(state.shelvedAt(b.id)))} · tap to remove" else "Tap to add it to what you are reading next", "book") { if (state.onShelf(b.id)) shelfRemove(b.id) else shelfAdd(b.id); details(b) })
        // An audiobook alone has no pages: its progress is the Audiobook row below.
        if (b.passages.isNotEmpty() || state.finished(b.id) > 0) body.addView(settingRow("Reading progress", if (state.finished(b.id) > 0) "Finished on ${java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(state.finished(b.id)))}" else "${Figures.percent(state.passage(b.id), b.passages.size)}% of your book", "book") { if (b.passages.isNotEmpty()) showReader(b) })
        if (b.tracks.isNotEmpty()) body.addView(settingRow("Audiobook", "${Alignment.clock(state.audio(b.id))} of ${Alignment.clock(b.duration)}" + (if (state.serverWork(b.id) != null) (if (state.serverDownloaded(b.id)) " · downloaded" else " · streaming from your server") else ""), "headphones") { playerScreen(b) })
        body.addView(settingRow("Bookmarks & highlights", state.marks(b.id).length().let { if (it == 0) "None yet · long-press a sentence in the reader and choose Highlight" else "$it ${if (it == 1) "mark" else "marks"}" }, "contents") { marksScreen(b) })
        if (state.serverWork(b.id) != null) body.addView(settingRow("On this device", "${sizeText(Server.sizeOnDevice(this, b.id))}${if (b.tracks.isNotEmpty() && !state.serverDownloaded(b.id)) " · tap to download the audio for offline" else " · tap to manage"}", "plus") {
            if (b.tracks.isNotEmpty() && !state.serverDownloaded(b.id)) downloadAudioFor(b) { details(db.load(b.id) ?: b) } else downloadsScreen()
        })
        if (b.toc.isNotEmpty()) body.addView(settingRow("Contents", "${b.toc.size} sections", "contents") { choose(b.toc.map { it.first }) { i -> state.select(b.id, b.toc[i].second); showReader(b) } })
        if (serverWorkId != null && Server.client(state) != null) {
            var runBookDetail: (Boolean, () -> Unit) -> Unit = { _, done -> done() }
            if (localMissingKind != null) {
                var bookDetailInFlight = false
                fun stopBookPoll() {
                    screenRefresh?.let { handler.removeCallbacks(it) }
                    screenRefresh = null
                }
                scheduleBookPoll = {
                    stopBookPoll()
                    val poll = Runnable { if (activityResumed && routeNow() == "book:${b.id}") runBookDetail(false) {} }
                    screenRefresh = poll
                    if (activityResumed) handler.postDelayed(poll, 15_000)
                }
                runBookDetail = { manual, onDone ->
                    if (Server.client(state) == null || (bookDetailInFlight && !manual)) {
                        onDone()
                    } else {
                        bookDetailInFlight = true
                        onServer({ it.detail(serverWorkId) }, failed = {
                            bookDetailInFlight = false
                            onDone()
                            if (routeNow() == "book:${b.id}" && pendingReq != null) scheduleBookPoll()
                        }, quiet = !manual) { d ->
                            bookDetailInFlight = false
                            if (routeNow() != "book:${b.id}") { onDone(); return@onServer }
                            cacheWork(d.work)
                            if (companionAvailable(b, d.work)) {
                                val arrivedNow = pendingReq != null
                                pendingReq = null
                                reqBtn?.visibility = View.GONE
                                renderCompanion(d.work)
                                if (arrivedNow) {
                                    serverFetchedAt = 0L
                                    note(if (localMissingKind == "audiobook") "The audiobook is on your server now" else "The ebook is on your server now")
                                }
                                if (d.work.shelf == "preparing" && !Server.isFailed(d.work.status)) scheduleBookPoll() else stopBookPoll()
                            } else if (d.work.audioOnly || (d.work.hasAudio && d.work.hasEbook)) {
                                pendingReq = null
                                reqBtn?.visibility = View.GONE
                                renderCompanion(null)
                                stopBookPoll()
                            } else if (d.pendingRequest != null) {
                                pendingReq = d.pendingRequest
                                reqBtn?.visibility = View.VISIBLE
                                reqBtn?.text = reqLabel(localMissingKind, true)
                                renderCompanion(null)
                                scheduleBookPoll()
                                if (manual) triggerAdminScan("book:${b.id}") { runBookDetail(false) {} }
                            } else {
                                pendingReq = null
                                reqBtn?.visibility = View.VISIBLE
                                reqBtn?.text = reqLabel(localMissingKind, false)
                                renderCompanion(null)
                                stopBookPoll()
                            }
                            onDone()
                        }
                    }
                }
                checkBookDetail = { runBookDetail(false) {} }
                runBookDetail(false) {}
            }
            onScreenResume = {
                if (localMissingKind != null) runBookDetail(false) {}
                if (state.syncPending(b.id)) kotlin.concurrent.thread {
                    val grew = runCatching { Server.refreshSync(this, b.id) }.getOrDefault(false)
                    if (grew) runOnUiThread { if (!gone() && routeNow() == "book:${b.id}" && reader == null) details(db.load(b.id) ?: b) }
                }
            }
            onPullToRefresh { done ->
                if (localMissingKind != null) runBookDetail(true, done)
                kotlin.concurrent.thread {
                    val pulled = runCatching { Server.sync(this, b.id) }.getOrDefault(Server.Pulled.Nothing)
                    val marks = runCatching { Server.pullMarks(this, b.id) }.getOrDefault(false)
                    val grew = runCatching { Server.refreshSync(this, b.id) }.getOrDefault(false)
                    runOnUiThread {
                        if (localMissingKind == null) done()
                        if (gone() || routeNow() != "book:${b.id}" || reader != null) return@runOnUiThread
                        val reopen = { there: Boolean -> if (there && current?.id == b.id) details(db.load(b.id) ?: b) }
                        when (pulled) {
                            is Server.Pulled.Newer -> { takePlace(b, pulled.remote); details(db.load(b.id) ?: b) }
                            is Server.Pulled.Apart -> askWhichPlace(b, pulled.remote, reopen)
                            else -> if (marks || grew) details(db.load(b.id) ?: b)
                        }
                    }
                }
            }
        }
        if (b.tracks.isNotEmpty() && b.passages.isNotEmpty()) body.addView(settingRow("Reading & listening", syncSummary(b), "settings") { syncOverview(b) })
        else if (Alignment.onDevice) body.addView(settingRow(if (b.passages.isEmpty()) "Add the ebook" else "Add the audiobook", "Both halves together sync automatically", "plus") { pick(b.id) })
    }

    internal fun settingRow(title: String, subtitle: String, icon: String, action: () -> Unit): View {
        val row = ui.row().apply {
            setPadding(dp(4), dp(12), dp(4), dp(12))
            minimumHeight = dp(56)
            background = selectable()
            isClickable = true
            isFocusable = true
            contentDescription = "$title, $subtitle"
            setOnClickListener { action() }
            ui.remoteFocus(this)
        }
        row.addView(ImageView(this).apply { setImageDrawable(BookishIcon(icon, ui.accent)) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) })
        val texts = ui.column()
        texts.addView(ui.text(title, 16f)); ui.space(texts, 3)
        texts.addView(ui.dotted(subtitle, 13f).apply { setTextColor(ui.muted); if (title == "Reading & listening") syncLine = this })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) })
        row.addView(ImageView(this).apply { setImageDrawable(BookishIcon("chevron", ui.muted)) }, LinearLayout.LayoutParams(dp(18), dp(18)))
        return row
    }

    internal fun sheet(title: String, build: (LinearLayout, BottomSheetDialog) -> Unit) {
        val dialog = BottomSheetDialog(this)
        val body = ui.column().apply { setPadding(dp(24), dp(12), dp(24), dp(28)); setBackgroundColor(ui.paper) }
        val bar = ui.row(); bar.addView(ui.text(title, 25f, true), LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(ui.icon("close", "Close $title") { dialog.dismiss() }); body.addView(bar); ui.space(body, 16)
        build(body, dialog)
        dialog.setContentView(ScrollView(this).apply { addView(body) })
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.capWidth()
        dialog.show()
    }

    private fun bookOptions(b: Book) {
        val items = mutableListOf<Pair<String, () -> Unit>>()
        items += (if (state.onShelf(b.id)) "Remove from my shelf" else "Add to my shelf") to {
            if (state.onShelf(b.id)) { shelfRemove(b.id); note("${b.title} is off your shelf") } else { shelfAdd(b.id); note("${b.title} is on your shelf") }
            if (current?.id == b.id && reader == null) details(b) else redisplay?.invoke()
        }
        items += (if (state.finished(b.id) > 0) "Mark as unfinished" else "Mark as finished") to { markFinished(b, state.finished(b.id) == 0L) }
        items += "Discard progress" to { discardProgress(b) }
        if (b.passages.isNotEmpty()) items += "Search in this book" to { searchScreen(b, false) }
        state.serverWork(b.id)?.let { w -> items += "Collections" to { collectionsSheet(w, b.title) } }
        if (state.serverWork(b.id) == null && Alignment.onDevice) items += "Attach files" to { pick(b.id) }
        items += "Reading appearance" to { readingOptions {} }
        if (b.tracks.isNotEmpty() && state.serverWork(b.id) == null && Alignment.onDevice) {
            items += "Correct track order" to { order(b) }
            items += "Correct ebook / audiobook pairing" to {
                val candidates = db.books().filter { it.id != b.id && it.tracks.isEmpty() }
                choose(candidates.map { it.title } + "Separate audiobook entry") { n ->
                    val target = if (n < candidates.size) candidates[n] else Book(java.util.UUID.randomUUID().toString(), b.title + " — audiobook", b.author)
                    stopService(Intent(this, PlaybackService::class.java)); val paired = db.moveAudio(b, target); Alignment.autoStart(this, paired); details(paired)
                }
            }
        }
        choose(items.map { it.first }) { i -> items[i].second() }
    }

    /** A mark of a server book was added, changed or removed here: recorded as owed at once, then sent (now, or when there is a connection again). */
    private fun owe(b: Book, passage: Int, kind: String, remove: Boolean, settle: Boolean = true) {
        if (state.serverWork(b.id) == null) return
        state.markOwed(b.id, passage, kind, remove)
        if (settle) settleInBackground()
    }

    /** Adds or removes a bookmark or highlight on a sentence, draws it, and mirrors it to the server. */
    private fun toggleMark(b: Book, passage: Int, kind: String) {
        if (passage !in b.passages.indices) return
        val had = passage in state.markIds(b.id, kind)
        if (had) state.removeMark(b.id, passage, kind) else state.setMark(b.id, passage, kind, "", b.passages[passage].text)
        reader?.setMarks(state.markIds(b.id, "highlight"))
        owe(b, passage, kind, had)
        note(when { had && kind == "highlight" -> "Highlight removed"; had -> "Bookmark removed"; kind == "highlight" -> "Sentence highlighted"; else -> "Page bookmarked" })
    }

    /** The selection menu's Highlight: removes the highlights when every touched sentence has one, else highlights those without. One highlight a sentence, as toggleMark stores them. */
    private fun highlightSentences(b: Book, first: Int, last: Int) {
        val touched = (first..last).filter { it in b.passages.indices }
        if (touched.isEmpty()) return
        val marked = state.markIds(b.id, "highlight").toSet()
        val removing = touched.all { it in marked }
        for (p in touched) {
            if (removing) state.removeMark(b.id, p, "highlight")
            else if (p !in marked) state.setMark(b.id, p, "highlight", "", b.passages[p].text)
            else continue
            owe(b, p, "highlight", removing, settle = false)
        }
        // Every sentence is owed by now: one upload covers them all.
        if (state.serverWork(b.id) != null) settleInBackground()
        reader?.setMarks(state.markIds(b.id, "highlight"))
        val count = if (removing) touched.size else touched.count { it !in marked }
        note(when { removing -> "Highlight removed"; count == 1 -> "Sentence highlighted"; else -> "$count sentences highlighted" })
    }

    /**
     * The note editor for a mark: a multi-line field filled with its note, Save and Cancel. An empty note removes the note,
     * never the mark. With [commit] the caller stores the saved text itself; Cancel and dismissing store nothing.
     */
    private fun editMarkNote(b: Book, p: Int, kind: String, current: org.json.JSONObject?, commit: ((String) -> Unit)? = null, saved: () -> Unit = {}) {
        val input = PlainEditText(this).apply { setText(current?.optString("note").orEmpty()); hint = "Your note"; setTextColor(ui.ink); setHintTextColor(ui.muted); minLines = 2 }
        UnisonDialogBuilder(this).setTitle("Note").setView(android.widget.ScrollView(this).apply { addView(ui.column().apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }) })
            .setPositiveButton("Save") { _, _ ->
                val note = input.text.toString().trim()
                if (commit != null) commit(note)
                else {
                    state.setMark(b.id, p, kind, note, current?.optString("text")?.ifBlank { null } ?: b.passages.getOrNull(p)?.text.orEmpty(), current?.optLong("created") ?: System.currentTimeMillis())
                    owe(b, p, kind, false)
                }
                saved()
            }
            .setNegativeButton("Cancel", null).show().aboveKeyboard()
    }

    /** The selection menu's Note: the editor opens first; Save highlights the sentences not yet highlighted, keeps the note on the first one and uploads once. Cancel stores nothing. */
    private fun noteSentences(b: Book, first: Int, last: Int) {
        val touched = (first..last).filter { it in b.passages.indices }
        if (touched.isEmpty()) return
        val at = touched.first()
        val all = state.marks(b.id)
        val existing = (0 until all.length()).map { all.getJSONObject(it) }.firstOrNull { it.getInt("passage") == at && it.getString("kind") == "highlight" }
        editMarkNote(b, at, "highlight", existing, commit = { note ->
            val marked = state.markIds(b.id, "highlight").toSet()
            for (p in touched.filter { it !in marked && it != at }) { state.setMark(b.id, p, "highlight", "", b.passages[p].text); owe(b, p, "highlight", false, settle = false) }
            state.setMark(b.id, at, "highlight", note, existing?.optString("text")?.ifBlank { null } ?: b.passages[at].text, existing?.optLong("created") ?: System.currentTimeMillis())
            owe(b, at, "highlight", false, settle = false)
            reader?.setMarks(state.markIds(b.id, "highlight"))
            if (state.serverWork(b.id) != null) settleInBackground()
        })
    }

    /** A book's bookmarks and highlights: tap to go there, add a note, or remove. */
    private fun marksScreen(b: Book) {
        arrive("marks:${b.id}")
        current = b
        val body = screen("")
        pageHeader(body, "BOOKMARKS & HIGHLIGHTS") { details(b) }
        body.addView(ui.text(b.title, 24f, true).apply { maxLines = 2 })
        val list = ui.column(); body.addView(list)
        fun render() {
            list.removeAllViews()
            val a = state.marks(b.id)
            val marks = (0 until a.length()).map { a.getJSONObject(it) }.sortedBy { it.getInt("passage") }
            if (marks.isEmpty()) { ui.space(list, 16); list.addView(ui.text("Nothing marked yet. In the reader, long-press a sentence and choose Highlight, or bookmark the page you are on from the ⋯ menu.", 14f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) }); return }
            ui.space(list, 10)
            list.addView(ui.button("Share as Markdown", false) { shareMarkdown("${b.title} - highlights", marksMarkdown(b)) }, LinearLayout.LayoutParams(-2, -2))
            for (kind in listOf("bookmark", "highlight")) {
                val ofKind = marks.filter { it.getString("kind") == kind }
                if (ofKind.isEmpty()) continue
                sectionHead(list, if (kind == "bookmark") "BOOKMARKS" else "HIGHLIGHTS", ofKind.size, unit = kind)
                for (m in ofKind) {
                    val p = m.getInt("passage")
                    val row = ui.column().apply { setPadding(0, dp(8), 0, dp(10)); isClickable = true; setOnClickListener { state.select(b.id, p.coerceIn(0, (b.passages.size - 1).coerceAtLeast(0))); foundPassage = p; showReader(b) } }
                    val before = b.toc.filter { it.second <= p }; val nearest = before.maxOfOrNull { it.second }
                    val where = before.singleOrNull { it.second == nearest }?.first?.takeIf { it.isNotBlank() }
                    row.addView(ui.text(listOfNotNull(where, "${Figures.percent(p, b.passages.size)}%", java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(m.optLong("created")))).joinToString("  ·  "), 11f).apply { setTextColor(ui.muted) })
                    ui.space(row, 4)
                    row.addView(ui.text(m.optString("text").ifBlank { b.passages.getOrNull(p)?.text ?: "" }, 15f, true).apply { maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END; if (kind == "highlight") setBackgroundColor(0x40ECC94B) })
                    if (m.optString("note").isNotBlank()) { ui.space(row, 4); row.addView(ui.text(m.optString("note"), 13f).apply { setTextColor(ui.muted) }) }
                    ui.space(row, 8)
                    val actions = ui.row()
                    actions.addView(ui.button(if (m.optString("note").isBlank()) "Add a note" else "Edit note", false) {
                        editMarkNote(b, p, kind, m, saved = { render() })
                    }.apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0 }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                    actions.addView(ui.button("Remove", false) { state.removeMark(b.id, p, kind); owe(b, p, kind, true); render() }.apply { textSize = 12f; minHeight = dp(36); insetTop = 0; insetBottom = 0 }, LinearLayout.LayoutParams(-2, -2))
                    row.addView(actions)
                    list.addView(row)
                }
            }
        }
        render()
        if (state.serverWork(b.id) != null) kotlin.concurrent.thread { if (Server.pullMarks(this, b.id)) runOnUiThread { if (list.parent != null) render() } }
    }

    private var paceLine: TextView? = null
    private var wordCache: Pair<String, IntArray>? = null
    /** Words before each sentence (and, last, in the whole book). */
    private fun wordsBefore(b: Book): IntArray {
        // Same book and the same number of sentences: a book repaired on the server gets a new count.
        wordCache?.takeIf { it.first == b.id && it.second.size == b.passages.size + 1 }?.let { return it.second }
        val w = IntArray(b.passages.size + 1); val space = Regex("\\s+")
        for (i in b.passages.indices) w[i + 1] = w[i] + b.passages[i].text.trim().split(space).size
        wordCache = b.id to w; return w
    }

    /** Time left in the chapter and the book: at the narration's speed while it plays, else at this reader's own pace. */
    private fun paceText(b: Book): String {
        val n = b.passages.size; if (n == 0) return ""
        val playing = PlaybackService.playingBook() == b.id && PlaybackService.playing()
        val audio = state.audio(b.id)
        val here = (if (playing) db.atTime(b.id, audio)?.passage ?: state.passage(b.id) else state.passage(b.id)).coerceIn(0, n)
        val end = b.toc.map { it.second }.filter { it > here }.minOrNull() ?: n
        val chapter: Float?; val book: Float
        if (playing && b.duration > 0) {
            val speed = state.speed(b.id).toFloat().coerceAtLeast(.5f)
            val endMs = if (end >= n) b.duration else db.nearestAfter(b.id, end, 40)?.start
            chapter = endMs?.let { (it - audio).coerceAtLeast(0) / speed / 60000f }
            book = (b.duration - audio).coerceAtLeast(0) / speed / 60000f
        } else {
            val w = wordsBefore(b); val wpm = state.readWpm.takeIf { it > 0 } ?: 230f
            chapter = (w[end] - w[here]) / wpm; book = (w[n] - w[here]) / wpm
        }
        fun f(m: Float) = if (m < 1) "under a minute" else Figures.duration(m.toDouble())
        return listOfNotNull(chapter?.let { "${f(it)} left in chapter" }, "${f(book)} in book").joinToString("  ·  ")
    }

    /** One book's marks as Markdown: highlights as quotes with their notes, then bookmarks (the web client writes the same). */
    private fun marksMarkdown(b: Book): String {
        val a = state.marks(b.id)
        return marksMarkdown(b.title, b.author, b.passages.size, (0 until a.length()).map { a.getJSONObject(it) },
            { p -> b.toc.filter { it.second <= p }.maxByOrNull { it.second }?.first?.trim()?.takeIf { it.isNotBlank() } }, { p -> b.passages.getOrNull(p)?.text ?: "" })
    }
    /** `chapter` names a sentence's chapter when known; `textOf` is the sentence itself for a mark that carries no text. */
    private fun marksMarkdown(title: String, author: String, total: Int, all: List<org.json.JSONObject>, chapter: (Int) -> String?, textOf: (Int) -> String): String {
        val marks = all.sortedBy { it.getInt("passage") }
        fun where(m: org.json.JSONObject): String { val p = m.getInt("passage"); return listOfNotNull(chapter(p), if (total > 0) "${Figures.percent(p, total)}%" else null).joinToString(" · ") }
        fun quote(m: org.json.JSONObject) = m.optString("text").ifBlank { textOf(m.getInt("passage")) }.replace(Regex("\\s+"), " ").trim()
        fun note(m: org.json.JSONObject) = m.optString("note").replace(Regex("\\s*\\n\\s*"), " ").trim()
        val out = StringBuilder("# $title\n"); if (author.isNotBlank()) out.append("*$author*\n"); out.append('\n')
        val hl = marks.filter { it.getString("kind") == "highlight" }; val bm = marks.filter { it.getString("kind") == "bookmark" }
        if (hl.isNotEmpty()) { out.append("## Highlights\n\n"); for (m in hl) { out.append("> ${quote(m)}\n>\n> — ${where(m)}\n\n"); if (note(m).isNotEmpty()) out.append("Note: ${note(m)}\n\n") } }
        if (bm.isNotEmpty()) { out.append("## Bookmarks\n\n"); for (m in bm) out.append("- ${where(m)}: “${quote(m).take(140)}”${if (note(m).isNotEmpty()) " (${note(m)})" else ""}\n"); out.append('\n') }
        return out.toString()
    }
    private fun shareMarkdown(subject: String, text: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, text), "Share highlights"))
    }

    /** A server book that is not on this device: its page, where it can be added. */
    internal fun openWork(work: String) {
        val reqEpoch = identityEpoch
        val client = Server.client(state) ?: return
        kotlin.concurrent.thread {
            val result = runCatching { client.detail(work).work }
            runOnUiThread {
                if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                result.onSuccess { cacheWork(it); workDetail(it) }.onFailure { note("Could not open the book: ${it.message}") }
            }
        }
    }

    /**
     * Everything this person marked, a book at a time: the books on this device from the device (a tap opens the reader
     * there), and, once the server has answered, the books marked elsewhere that are not kept here (a tap opens the
     * book's page).
     */
    internal fun allMarksScreen() {
        arrive("allMarks")
        current = null
        val body = screen("")
        pageHeader(body, "JOURNAL") { journalScreen() }
        body.addView(ui.text("Highlights", 34f, true)); ui.space(body, 6)
        val summary = ui.dotted("", 14f).apply { setTextColor(ui.muted); maxLines = 3 }; body.addView(summary)
        val list = ui.column(); body.addView(list)
        class Group(val title: String, val author: String, val total: Int, val marks: List<org.json.JSONObject>, val book: Book?, val work: String?)
        var remote = JSONArray()
        fun render() {
            list.removeAllViews()
            val books = db.books()
            val local = books.filter { state.marks(it.id).length() > 0 }.map { b -> val a = state.marks(b.id); Group(b.title, b.author, 0, (0 until a.length()).map { a.getJSONObject(it) }, b, null) }
            val here = books.mapNotNull { state.serverWork(it.id) }.toSet()
            val away = (0 until remote.length()).map { remote.getJSONObject(it) }.filter { it.getString("work") !in here }.map { w ->
                val a = w.getJSONArray("marks"); Group(w.getString("title"), w.optString("author"), w.optInt("passages"), (0 until a.length()).map { a.getJSONObject(it) }, null, w.getString("work"))
            }
            val groups = (local + away).filter { it.marks.isNotEmpty() }.sortedByDescending { g -> g.marks.maxOf { it.optLong("created") } }
            if (groups.isEmpty()) { summary.text = "Nothing marked yet. In the reader, long-press a sentence and choose Highlight, or bookmark the page you are on from the ⋯ menu."; return }
            val all = groups.flatMap { it.marks }; val highlights = all.count { it.getString("kind") == "highlight" }
            summary.text = "$highlights ${if (highlights == 1) "highlight" else "highlights"}  ·  ${all.size - highlights} ${if (all.size - highlights == 1) "bookmark" else "bookmarks"}  ·  ${groups.size} ${if (groups.size == 1) "book" else "books"}"
            ui.space(list, 10)
            list.addView(ui.button("Share all as Markdown", false) {
                shareMarkdown("Unison highlights", groups.joinToString("\n---\n\n") { g -> g.book?.let { db.load(it.id) }?.let(::marksMarkdown) ?: marksMarkdown(g.title, g.author, g.total, g.marks, { null }, { "" }) })
            }, LinearLayout.LayoutParams(-2, -2))
            for (g in groups) {
                sectionHead(list, g.title.uppercase(), null, note = if (g.book == null) "Not on this phone" else null) { if (g.book != null) db.load(g.book.id)?.let { marksScreen(it) } else openWork(g.work!!) }
                for (m in g.marks.sortedBy { it.getInt("passage") }) {
                    val p = m.getInt("passage"); val highlight = m.getString("kind") == "highlight"
                    val row = ui.column().apply {
                        setPadding(0, dp(8), 0, dp(10)); isClickable = true
                        setOnClickListener {
                            if (g.book == null) openWork(g.work!!)
                            else db.load(g.book.id)?.let { full -> if (full.passages.isNotEmpty()) { state.select(full.id, p.coerceIn(0, full.passages.size - 1)); foundPassage = p; showReader(full) } else details(full) }
                        }
                    }
                    row.addView(ui.text(m.optString("text").ifBlank { "…" }, 15f, true).apply { maxLines = 4; ellipsize = android.text.TextUtils.TruncateAt.END; if (highlight) setBackgroundColor(0x40ECC94B) })
                    if (m.optString("note").isNotBlank()) { ui.space(row, 4); row.addView(ui.text(m.optString("note"), 13f).apply { setTextColor(ui.muted) }) }
                    ui.space(row, 4)
                    row.addView(ui.text(listOfNotNull(if (highlight) null else "Bookmark", java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(m.optLong("created")))).joinToString("  ·  "), 11f).apply { setTextColor(ui.muted) })
                    list.addView(row)
                }
            }
        }
        render()
        // Marks made on other devices arrive for the server books kept here; the books marked but not kept here come as a list.
        val marksEpoch = identityEpoch
        kotlin.concurrent.thread {
            if (marksEpoch != identityEpoch) return@thread
            val changed = db.books().filter { state.serverWork(it.id) != null }.map { if (marksEpoch == identityEpoch) Server.pullMarks(this, it.id) else false }.any { it }
            if (marksEpoch != identityEpoch) return@thread
            val fetched = runCatching { Server.client(state)?.allMarks() }.getOrNull()
            if (changed || fetched != null) runOnUiThread {
                if (gone() || marksEpoch != identityEpoch) return@runOnUiThread
                if (fetched != null) remote = fetched
                if (list.parent != null && list.isAttachedToWindow) render()
            }
        }
    }

    /** The sentence a search result opened, for the reader to mark once; -1 when none. */
    private var foundPassage = -1
    private val searchQueries = HashMap<String, String>()
    private val searchScroll = HashMap<String, Int>()

    /** Lower case, plain quotes and dashes, no accents, one character for one so match offsets carry over. */
    private fun foldForSearch(s: String): String {
        val out = StringBuilder(s.length)
        for (c in s) out.append(when {
            c == '‘' || c == '’' || c == 'ʼ' -> '\''
            c == '“' || c == '”' -> '"'
            c == '–' || c == '—' -> '-'
            c == '\u00A0' || c.isWhitespace() -> ' '
            c.code < 128 -> c.lowercaseChar()
            else -> java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD)[0].lowercaseChar()
        })
        return out.toString()
    }

    /** Search inside a book: every sentence with the words, in reading order; a tap opens its page with the sentence marked. */
    private fun searchScreen(b: Book, fromReader: Boolean) {
        arrive("search:${b.id}|$fromReader")
        val body = screen("")
        // Not the book's own page: Back follows the header, and a late answer from the server leaves this screen alone.
        current = null
        pageHeader(body, "SEARCH IN BOOK") { if (fromReader) showReader(b) else details(b) }
        body.addView(ui.text(b.title, 24f, true).apply { maxLines = 2 }); ui.space(body, 14)
        val input = PlainEditText(this).apply {
            hint = "Words, or \"an exact phrase\""; setTextColor(ui.ink); setHintTextColor(ui.muted)
            textSize = 14f; setSingleLine(); background = ui.shape(ui.surface, 14)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            contentDescription = "Search in this book"
            setText(searchQueries[b.id].orEmpty()); setSelection(text.length)
        }
        body.addView(input, LinearLayout.LayoutParams(-1, dp(48)))
        val summary = ui.text("", 12f).apply { setTextColor(ui.muted); setPadding(0, dp(14), 0, dp(4)) }
        body.addView(summary)
        val list = ui.column(); body.addView(list)
        val scroller = body.parent as? ScrollView
        val folded by lazy { b.passages.map { foldForSearch(it.text) } }
        var shown = 50
        fun render() {
            list.removeAllViews()
            searchQueries[b.id] = input.text.toString()
            // Words in any order within a sentence; in quotes, the exact phrase.
            val typed = foldForSearch(input.text.toString().trim()).replace(Regex(" +"), " ")
            val exact = typed.length > 2 && typed.startsWith('"') && typed.endsWith('"')
            val query = typed.trim('"').trim()
            if (query.length < 2) { summary.text = ""; return }
            val terms = if (exact || ' ' !in query) listOf(query) else query.split(' ').filter { it.length >= 2 }.distinct().ifEmpty { listOf(query) }
            val hits = folded.indices.filter { i -> terms.all { it in folded[i] } }
            val words = wordsBefore(b)
            summary.text = when (hits.size) { 0 -> "Nothing found"; 1 -> "1 sentence"; else -> "%,d sentences".format(hits.size) }
            for (p in hits.take(shown)) {
                val text = b.passages[p].text; val at = terms.minOf { folded[p].indexOf(it) }
                // A long sentence shows the part around the first match.
                val from = if (text.length > 240 && at > 100) text.lastIndexOf(' ', at - 60) + 1 else 0
                val to = if (text.length - from > 240) text.indexOf(' ', from + 220).let { if (it < 0) text.length else it } else text.length
                val lead = if (from > 0) "…" else ""
                val snippet = android.text.SpannableString(lead + text.substring(from, to) + if (to < text.length) "…" else "")
                for (term in terms) {
                    var i = folded[p].indexOf(term)
                    while (i >= 0 && i < to) {
                        if (i >= from) {
                            val start = i - from + lead.length; val end = minOf(i + term.length, to) - from + lead.length
                            snippet.setSpan(android.text.style.StyleSpan(Typeface.BOLD), start, end, 0)
                            snippet.setSpan(android.text.style.BackgroundColorSpan(0x4000B7BC), start, end, 0)
                        }
                        i = folded[p].indexOf(term, i + term.length)
                    }
                }
                val row = ui.column().apply {
                    setPadding(0, dp(10), 0, dp(12)); isClickable = true
                    setOnClickListener {
                        searchScroll[b.id] = scroller?.scrollY ?: 0
                        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
                        // The reader's own choice of place, like a page turn: narration, if it plays, carries on where it is.
                        state.select(b.id, p); foundPassage = p; showReader(b)
                    }
                }
                val before = b.toc.filter { it.second <= p }; val nearest = before.maxOfOrNull { it.second }
                val where = before.lastOrNull { it.second == nearest }?.first?.trim()?.takeIf { it.isNotBlank() }
                row.addView(ui.text(listOfNotNull(where, "${100L * words[p] / words[b.passages.size].coerceAtLeast(1)}%").joinToString("  ·  "), 11f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                ui.space(row, 4)
                row.addView(ui.text("", 15f, true).apply { setText(snippet); setLineSpacing(dp(2).toFloat(), 1f) })
                list.addView(row); ui.rule(list)
            }
            if (hits.size > shown) { ui.space(list, 10); list.addView(ui.button("Show more", false) { shown += 100; render() }) }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { shown = 50; render() }
            override fun afterTextChanged(e: android.text.Editable?) {}
        })
        input.setOnEditorActionListener { v, _, _ -> (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); true }
        render()
        if (input.text.isEmpty()) {
            input.requestFocus()
            input.post { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(input, 0) }
        } else searchScroll[b.id]?.let { y -> scroller?.post { scroller.scrollTo(0, y) } }
    }

    /** Finished: the position goes to the end, playback stops, and the book says so; undone with "Mark as unfinished". */
    private fun markFinished(b: Book, finished: Boolean) {
        if (!finished) { state.setFinished(b.id, 0); state.shelfOwed(b.id, true); if (state.serverWork(b.id) != null) kotlin.concurrent.thread { Server.pushShelf(this, b.id) }; note("${b.title} is back in progress"); if (current?.id == b.id && reader == null) details(b) else redisplay?.invoke(); return }
        UnisonDialogBuilder(this)
            .setTitle("Mark as finished?")
            .setMessage("${b.title} will be set to its end for reading and listening, and playback stops.")
            .setPositiveButton("Finish") { _, _ ->
                // The service lets go of the book first: stopping, it would otherwise save its own position over the end.
                PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java))
                // What was read up to here is recorded before the place jumps to the end, so the jump is not counted as reading.
                closeReading()
                state.position(b.id, (b.passages.size - 1).coerceAtLeast(0), b.duration)
                state.setFinished(b.id, System.currentTimeMillis()); state.shelfOwed(b.id, true)
                lastPosition = state.passage(b.id)
                if (state.serverWork(b.id) != null) kotlin.concurrent.thread { Server.push(this, b.id, force = true); Server.pushShelf(this, b.id) }
                note("Finished ${b.title}")
                // From inside the reader too: left open, its next page turn would move the place off the end again.
                if (current?.id == b.id) details(b) else redisplay?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Discards the position: back to the first sentence and the start of the audio, playback stopped. */
    private fun discardProgress(b: Book) {
        UnisonDialogBuilder(this)
            .setTitle("Discard progress?")
            .setMessage("${b.title} goes back to the beginning for reading and listening. The book and its sync stay.")
            .setPositiveButton("Discard") { _, _ ->
                // As when finishing: the stopping service must not save its position over the new beginning.
                PlaybackService.forget(); stopService(Intent(this, PlaybackService::class.java))
                state.position(b.id, 0, 0)
                state.setFinished(b.id, 0); state.shelfOwed(b.id, true)
                state.follow(b.id, true)
                lastPosition = 0
                if (state.serverWork(b.id) != null) kotlin.concurrent.thread { Server.push(this, b.id, force = true); Server.pushShelf(this, b.id) }
                note("Progress discarded for ${b.title}")
                if (current?.id == b.id) details(b) else redisplay?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Full-screen view of one book's synchronization: progress, numbers, and every chapter's state. */
    private fun syncOverview(b: Book) {
        arrive("overview:${b.id}")
        current = b
        val body = screen("")
        pageHeader(body, "READING & LISTENING") { details(b) }
        body.addView(ui.text(b.title, 26f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        ui.space(body, 6); body.addView(ui.text(b.author, 13f).apply { setTextColor(ui.muted) })
        ui.space(body, 20)
        val headline = ui.text("", 17f).apply { maxLines = 2 }; body.addView(headline)
        ui.space(body, 10)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progressTintList = ColorStateList.valueOf(ui.accent); progressBackgroundTintList = ColorStateList.valueOf(ui.line)
        }
        body.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))
        ui.space(body, 16)
        val action = ui.button("Sync now", true) {}; body.addView(action)
        ui.space(body, 20); ui.rule(body); ui.space(body, 8)
        fun stat(title: String): TextView {
            val row = ui.row().apply { setPadding(0, dp(9), 0, dp(9)) }
            row.addView(ui.text(title, 14f), LinearLayout.LayoutParams(0, -2, 1f))
            val value = ui.text("", 14f).apply { setTextColor(ui.muted); gravity = Gravity.END }
            row.addView(value, LinearLayout.LayoutParams(0, -2, 1.2f)); body.addView(row); return value
        }
        val sentences = stat("Sentences matched")
        val chapters = stat("Chapters synced")
        val audio = stat("Audio synced")
        val spent = stat("Time spent")
        ui.space(body, 8); ui.rule(body); ui.space(body, 20)
        body.addView(ui.caption("CHAPTERS")); ui.space(body, 12)
        val units = Alignment.units(b)
        val groups = units.groupBy { it.chapter }.toSortedMap()
        val chapterRows = groups.map { (_, parts) ->
            val row = ui.row().apply { setPadding(0, dp(7), 0, dp(7)) }
            val title = parts.first().title.ifBlank { "Chapter" }
            row.addView(ui.text(title, 14f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            val state = ui.text("", 12f).apply { setTextColor(ui.muted); gravity = Gravity.END; maxLines = 1 }
            row.addView(state, LinearLayout.LayoutParams(0, -2, 1.1f))
            row.setOnClickListener { PlaybackService.send(this, "play", b.id, parts.first().startMs); playerScreen(b) }
            row.contentDescription = "Listen from $title"
            body.addView(row); parts to state
        }
        ui.space(body, 24)
        body.addView(ui.text(if (state.serverWork(b.id) != null) "Your server matched every sentence to its place in the narration. Tap a chapter to listen from its start." else if (!Alignment.onDevice) "This book was matched to its narration on this device by an earlier version of the app. Tap a chapter to listen from its start." else "Every sentence is matched to its place in the narration on this device, chapter by chapter, starting where you are listening. Tap a chapter to listen from its start. Syncing runs in the background and usually finishes in well under an hour; completed chapters are kept if you pause.", 13f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) })
        ui.space(body, 24)
        fun duration(ms: Long): String { val s = ms / 1000; return if (s < 60) "$s s" else if (s < 3600) "${s / 60} min ${s % 60} s" else "${s / 3600} h ${s / 60 % 60} min" }
        val refresh = object : Runnable {
            override fun run() {
                if (current?.id != b.id) return
                val prep = db.prep(b.id)
                val running = PreparationService.running && PreparationService.bookId == b.id
                val synced = prep.second == "Synced"
                val done = db.doneUnits(b.id)
                val stats = db.unitStats(b.id)
                val live = Alignment.live?.takeIf { it.book == b.id }
                val syncedMs = prep.first.coerceAtMost(b.duration)
                val liveMs = live?.pieceMs ?: 0L
                headline.text = syncSummary(b)
                progress.progress = if (b.duration > 0) ((syncedMs + liveMs) * 1000 / b.duration).toInt().coerceIn(0, 1000) else 0
                // Only a book synced on this device can be synced again here: a server book carries the server's sync,
                // and the default build has no speech model.
                action.visibility = if (Alignment.onDevice && state.serverWork(b.id) == null) View.VISIBLE else View.GONE
                action.text = if (running) "Pause syncing" else if (synced) "Sync again" else "Sync now"
                action.contentDescription = "${action.text} for ${b.title}"
                action.setOnClickListener {
                    if (running) Alignment.pause(this@MainActivity, b.id)
                    else {
                        if (synced) { db.invalidateAlignment(b.id); getSharedPreferences("alignment-versions", 0).edit().remove(b.id).apply() }
                        Alignment.resume(this@MainActivity, b)
                    }
                    handler.removeCallbacks(this); handler.postDelayed(this, 500)
                }
                val matched = db.anchorCount(b.id)
                sentences.text = "${"%,d".format(matched)} of ${"%,d".format(b.passages.size)}" + if (b.passages.isNotEmpty()) " · ${Figures.percent(matched, b.passages.size)}%" else ""
                chapters.text = "${groups.count { (_, parts) -> parts.all { it.key in done } }} of ${groups.size}"
                audio.text = "${Alignment.clock(syncedMs)} of ${Alignment.clock(b.duration)}"
                val rate = if (prep.third > 0) syncedMs.toDouble() / prep.third else 0.0
                spent.text = if (prep.third == 0L) "—" else duration(prep.third) + if (rate > 0) " · ${"%.0f".format(rate)}× realtime" else ""
                for ((parts, view) in chapterRows) {
                    val all = parts.all { it.key in done }
                    val part = parts.firstOrNull { it.key == live?.unit }
                    view.text = when {
                        all -> {
                            val count = db.anchorCountBetween(b.id, parts.first().startMs, parts.last().endMs)
                            val took = parts.sumOf { stats[it.key]?.elapsed ?: 0L }
                            if (count == 0) "Synced" else "Synced · ${"%,d".format(count)} sentences" + if (took > 0) " · ${duration(took)}" else ""
                        }
                        part != null -> "Syncing · ${Figures.percent(parts.filter { it.key in done }.sumOf { it.coreMs } + liveMs, parts.sumOf { it.coreMs }).coerceAtMost(99)}%"
                        parts.any { it.key in done } -> "Partly synced"
                        running -> "Queued"
                        prep.second.startsWith("Paused") -> "Paused"
                        else -> "Not synced"
                    }
                    view.setTextColor(if (part != null) ui.liveText else ui.muted)
                }
                handler.postDelayed(this, 1000)
            }
        }
        overviewRefresh = refresh
        handler.post(refresh)
    }

    /** One-line synchronization state for the shelf and book details. */
    private fun syncSummary(b: Book): String {
        val p = db.prep(b.id)
        val running = PreparationService.running && PreparationService.bookId == b.id
        val percent = Figures.percent(p.first, b.duration)
        return when {
            state.serverWork(b.id) != null && state.syncPending(b.id) && state.syncFailed(b.id).isNotEmpty() -> state.syncFailed(b.id)
            state.serverWork(b.id) != null && state.syncPending(b.id) -> "Syncing on your server · ${"%,d".format(db.anchorCount(b.id))} of ${"%,d".format(b.passages.size)} sentences matched so far"
            state.serverWork(b.id) != null -> if (db.anchorCount(b.id) > 0) "Synced on your server · ${"%,d".format(db.anchorCount(b.id))} sentences matched · ${if (state.serverDownloaded(b.id)) "downloaded" else "streaming"}" else "Waiting for the server's sync"
            running -> p.second.ifBlank { "Syncing" }
            p.second == "Synced" && poorlyMatched(b) -> "Only ${Figures.percent(db.anchorCount(b.id), b.passages.size)}% matched · check pairing"
            p.second == "Synced" -> "Synced · ${"%,d".format(db.anchorCount(b.id))} sentences matched"
            p.second.startsWith("Paused") -> "Sync paused · $percent% done"
            p.first > 0 -> "Partly synced · $percent% done"
            else -> "Not synced yet"
        }
    }

    private fun status(b: Book): String {
        val p = db.prep(b.id)
        val units = Alignment.units(b)
        val done = db.doneUnits(b.id).size
        return "Passage ${"%,d".format(state.passage(b.id) + 1)} of ${"%,d".format(b.passages.size)} · listening at ${Alignment.clock(state.audio(b.id))}\n${"%,d".format(db.anchorCount(b.id))} sentences matched · $done of ${units.size} chapter parts synced\nSynced ${Alignment.clock(p.first.coerceAtMost(b.duration))} of ${Alignment.clock(b.duration)}"
    }

    /**
     * Starts narration where the reader is: a sentence they long-pressed since the last page turn,
     * else the paused audio spot if it is still on the visible page, else the top of the page.
     */
    private fun listen(b: Book) {
        if (b.tracks.isEmpty()) { alert("Attach an audiobook in book details."); return }
        if (chosenAt > browsedAt && chosenAt > 0) { listenFrom(b, state.passage(b.id), false); return }
        val reader = reader
        if (reader == null) { listenFrom(b, state.passage(b.id), false); return }
        reader.visible { first, last ->
            val narrated = db.atTime(b.id, state.audio(b.id))?.passage
            when {
                narrated != null && first >= 0 && last >= first && narrated in first..last -> listenFrom(b, narrated, true)
                // Paused in the last sentence or two of the page before this one (the page was turned
                // when the ear reached its end): pick up inside that sentence rather than skip its tail.
                narrated != null && first >= 0 && narrated in (first - 2) until first -> listenFrom(b, narrated, true)
                first >= 0 -> listenFrom(b, first, false)
                else -> listenFrom(b, state.passage(b.id), false)
            }
        }
    }

    /**
     * Starts narration at `passage`: its measured sentence, or the next measured one within twelve
     * sentences, never anything earlier. With `resumeInside`, audio that stopped inside that very
     * sentence picks up where it stopped. Listen here passes the page's first sentence, or the
     * sentence the audio stopped in when that is still on the page.
     */
    private fun listenFrom(b: Book, passage: Int, resumeInside: Boolean) {
        val audioNow = state.audio(b.id)
        val exact = db.atPassage(b.id, passage)
        val near = exact ?: db.nearestAfter(b.id, passage, 12)
        val target = near?.start
        if (target == null) {
            val syncing = PreparationService.running && PreparationService.bookId == b.id
            UnisonDialogBuilder(this)
                .setMessage(if (state.syncPending(b.id)) "Your server has not matched this part of the book to its audio yet. Resume at the last listening position?" else if (syncing) "This part of the book is not synced yet; syncing is still running in the background. Resume at the last listening position?" else "This passage has no measured audio match. Resume at the last listening position?")
                .setPositiveButton("Resume audio") { _, _ -> PlaybackService.send(this, "play", b.id) }
                .setNegativeButton("Keep reading", null)
                .show()
            return
        }
        val start = if (resumeInside && exact != null && audioNow in exact.start until exact.end) audioNow else target
        PlaybackService.send(this, "play", b.id, start)
        reader?.clearSelection()
        state.follow(b.id, true)
        chosenAt = 0
        near?.let { state.audio(b.id, start, it.passage); goTo(it.passage) }
        refreshReadingChrome(b)
        // A big jump away from where the audio was: a small way back, and nothing otherwise.
        if (audioNow > 0 && kotlin.math.abs(audioNow - start) > 90_000) note("Was at ${Alignment.clock(audioNow)}", "Resume", 4000) { PlaybackService.send(this, "play", b.id, audioNow) }
    }

    /** A quiet, palette-matched notice with an optional single action. */
    internal fun note(text: String, action: String? = null, duration: Int = 6000, onAction: () -> Unit = {}) {
        val host = readingShell ?: root
        val bg = ReadingColors.background(this, state); val fg = ReadingColors.foreground(this, state)
        val bar = com.google.android.material.snackbar.Snackbar.make(host, text, duration)
        bar.setBackgroundTint(androidx.core.graphics.ColorUtils.blendARGB(fg, bg, .08f)); bar.setTextColor(bg); bar.setActionTextColor(bg)
        // Above the reader's controls, or above the bottom bar (and the mini player) on an ordinary screen: never over them.
        (bottomChrome?.takeIf { chromeVisible } ?: if (readingShell == null) (miniBar?.takeIf { it.visibility == View.VISIBLE && it.isAttachedToWindow } ?: navBar?.takeIf { it.isAttachedToWindow }) else null)?.let { bar.anchorView = it }
        if (action != null) bar.setAction(action) { onAction() }
        bar.show()
    }

    /**
     * Now listening: the audiobook's own screen. The cover, where the narration is in the chapter and the book, the
     * transport with chapter skips, the speed, the sleep timer and the chapters; Read from here opens the text at the
     * sentence being spoken. Back returns to wherever it was opened from.
     */
    private fun playerScreen(b: Book) {
        if (b.tracks.isEmpty()) return
        arrive("player:${b.id}")
        current = b; state.active = b.id
        val body = screen("", bars = false)
        backTarget = { library() }
        val end = android.text.TextUtils.TruncateAt.END
        val bar = ui.topRow()
        bar.addView(ui.icon("down", "Close player") { goBack { library() } })
        bar.addView(ui.caption("NOW LISTENING").apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(ui.icon("book", "Book details") { details(b) })
        body.addView(bar)
        // The screen fits exactly: everything below has its own height, and the cover is given whatever is left, so
        // nothing scrolls. Only when even a small cover does not fit (a very short screen, very large text) does it scroll.
        screenScroll?.isFillViewport = true
        val coverBox = FrameLayout(this).apply { minimumHeight = dp(120); setPadding(0, dp(10), 0, dp(14)); clipToPadding = false; clipChildren = false }
        var coverShown = 0; var coverRoomW = 0
        coverBox.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val room = ((bottom - top - coverBox.paddingTop - coverBox.paddingBottom) / resources.displayMetrics.density).toInt().coerceIn(96, if ((right - left) >= dp(500)) 340 else 360)
            // The box's own width, so a rotation in place (same height room, new width) draws the cover again.
            val roomW = ((right - left) / resources.displayMetrics.density).toInt()
            if (room != coverShown || roomW != coverRoomW) {
                coverShown = room; coverRoomW = roomW
                coverBox.post { coverBox.removeAllViews(); val wide = if (b.listeningCover != b.cover) minOf(room, roomW) else room * 2 / 3
                coverBox.addView(ui.cover(b, wide, room, listening = true).apply { elevation = dp(6).toFloat() }, FrameLayout.LayoutParams(dp(wide), dp(room), Gravity.CENTER)) }
            }
        }
        // From 600 dp wide the cover stands left, as tall as the page, and the title, bar, controls and extras right, with the
        // spaces between them tightened so the play button shows; narrower, one column with the cover taking what is left.
        val info = ui.column()
        // The right part scrolls on its own when it is taller than the room beside the cover (a phone on its side, large text).
        val infoScroll = EndSnapScroll(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(info, FrameLayout.LayoutParams(-1, -2)) }
        val stage = ListeningStage(this, dp(600), dp(24), dp(340)).apply { above = bar }
        stage.addView(coverBox, ViewGroup.MarginLayoutParams(-1, -2)); stage.addView(infoScroll, ViewGroup.MarginLayoutParams(-1, -2))
        body.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        fun gap(n: Int) = info.addView(ShrinkingGap(this, dp(n)) { stage.gapFactor() }, LinearLayout.LayoutParams(1, -2))
        gap(8)
        info.addView(ui.text(b.title, 24f, true).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = end })
        gap(8)
        val authorText = ui.text(b.author, 14f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted); maxLines = 1; ellipsize = end }
        if (b.narrator.isNotBlank()) {
            // Side by side the two names share one line when they fit ("Stephen King · Read by Craig Wasson").
            val narratorText = ui.text("Read by ${b.narrator}", 12f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted); maxLines = 1; ellipsize = end }
            val dot = ui.text(" · ", 14f).apply { setTextColor(ui.muted); visibility = View.GONE }
            info.addView(NamesLine(this, authorText, narratorText, dot, dp(6)) { stage.beside }, LinearLayout.LayoutParams(-1, -2))
        } else info.addView(authorText)
        gap(20)
        fun now() = (if (PlaybackService.playingBook() == b.id) PlaybackService.livePosition().takeIf { it >= 0 } else null) ?: state.audio(b.id)
        val chapter = ui.text("", 13f).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = end }; info.addView(chapter)
        val elapsed = ui.text("", 12f)
        val left = ui.text("", 12f).apply { setTextColor(ui.muted) }
        val total = ui.text(Alignment.clock(b.duration), 12f).apply { setTextColor(ui.muted); gravity = Gravity.END }
        val seek = SeekBar(this).apply {
            max = 1000; contentDescription = "Audiobook seek"
            progressTintList = ColorStateList.valueOf(ui.accent); thumbTintList = ColorStateList.valueOf(ui.accent)
        }
        var dragging = false
        // With chapters the bar spans the chapter being played, one step a second; otherwise the whole book in 1000 steps.
        val byChapter = b.chapters.size > 1
        var spanStart = 0L; var spanEnd = b.duration
        // Chapter i runs to the start of the next (the last to the book's end); before the first chapter, from 0 to its start.
        fun spanAt(position: Long): Pair<Long, Long> {
            val i = b.chapters.indexOfLast { it.start <= position }
            return if (i < 0) 0L to b.chapters[0].start else b.chapters[i].start to (b.chapters.getOrNull(i + 1)?.start ?: b.duration)
        }
        fun showSpan(position: Long) {
            val (s, e) = spanAt(position)
            val steps = ((e - s) / 1000).toInt().coerceAtLeast(1)
            if (s != spanStart || e != spanEnd || seek.max != steps) { spanStart = s; spanEnd = e; seek.max = steps; total.text = Alignment.clock((e - s).coerceAtLeast(0)) }
        }
        if (byChapter) showSpan(now())
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) elapsed.text = Alignment.clock(if (byChapter) p * 1000L else p * b.duration / 1000) }
            override fun onStopTrackingTouch(s: SeekBar) {
                val target = if (byChapter) (spanStart + s.progress * 1000L).coerceAtMost(spanEnd) else s.progress * b.duration / 1000
                PlaybackService.send(this@MainActivity, "seek", b.id, target); dragging = false
            }
        })
        info.addView(seek, LinearLayout.LayoutParams(-1, dp(46)))
        // The times start where the bar's track starts and end where it ends (the bar keeps room for its thumb at both ends).
        val times = ui.row().apply { setPadding(seek.paddingLeft, 0, seek.paddingRight, 0) }
        // With chapters: time into the chapter and its length; the book's own times are one muted line below.
        val bookLine = ui.text("", 12f).apply { setTextColor(ui.muted); gravity = Gravity.CENTER; maxLines = 1; setSingleLine(true); ellipsize = end }
        if (byChapter) { total.gravity = Gravity.END; times.addView(elapsed, LinearLayout.LayoutParams(0, -2, 1f)); times.addView(total, LinearLayout.LayoutParams(0, -2, 1f)) }
        else { times.addView(elapsed, LinearLayout.LayoutParams(0, -2, 1f)); times.addView(left); times.addView(total, LinearLayout.LayoutParams(0, -2, 1f)) }
        info.addView(times)
        if (byChapter) { gap(4); info.addView(bookLine); stage.optional = bookLine }
        gap(18)
        // The transport: the buttons keep their size, the gaps around Play give way on a narrow screen.
        val controls = SqueezeRow(this)
        val skips = b.chapters.size > 1
        // Previous chapter: the start of this one, or of the one before when this one has only just begun.
        if (skips) controls.addView(ui.icon("previous", "Previous chapter") {
            val p = now(); val i = b.chapters.indexOfLast { it.start <= p }
            PlaybackService.send(this, "seek", b.id, if (i > 0 && p - b.chapters[i].start < 3000) b.chapters[i - 1].start else b.chapters.getOrNull(i)?.start ?: 0L)
        })
        controls.addView(button("−15s") { PlaybackService.send(this, "back", b.id) })
        lateinit var play: android.widget.ImageButton
        play = ui.icon("play", "Play audiobook", ui.onAccent) {
            PlaybackService.send(this, "toggle", b.id); showPlay(play, b.id, ui.onAccent)
            handler.postDelayed({ if (playerUpdate != null && play.isAttachedToWindow) showPlay(play, b.id, ui.onAccent) }, 200)
        }.apply { background = ui.pressable(ui.accent, 36, ui.onAccent); setPadding(dp(22), dp(22), dp(22), dp(22)) }
        controls.addView(play, ViewGroup.MarginLayoutParams(dp(72), dp(72)).apply { setMargins(dp(14), 0, dp(14), 0) })
        controls.addView(button("+30s") { PlaybackService.send(this, "forward", b.id) })
        if (skips) controls.addView(ui.icon("next", "Next chapter") {
            val p = now(); b.chapters.firstOrNull { it.start > p }?.let { PlaybackService.send(this, "seek", b.id, it.start) }
        })
        info.addView(controls); stage.keep = controls; gap(22)
        // Side by side while every label fits on one line, one under the other when not (see ButtonRow).
        val extras = ui.buttonRow(equal = true, minHeight = 50, gap = 6)
        fun small(v: MaterialButton) = v.apply { textSize = 13f; setSingleLine(true); ellipsize = end; setPadding(dp(6), 0, dp(6), 0) }
        lateinit var speed: MaterialButton
        // The speed is this book's, kept on the server too so the web plays it at the same speed.
        speed = small(button("${state.speed(b.id)}× speed") { val speeds = listOf(.75f, .8f, 1f, 1.1f, 1.2f, 1.25f, 1.5f, 1.75f, 2f); choose(speeds.map { "$it×" }) { state.speed(b.id, speeds[it], local = true); PlaybackService.send(this, "speed", b.id); speed.text = "${state.speed(b.id)}× speed"; kotlin.concurrent.thread { Server.pushSpeed(this, b.id) } } })
        extras.addView(speed)
        // Minutes or the end of the chapter (-1); while it runs, a shake extends it.
        val sleep = small(button("Sleep timer") { val minutes = listOf(0L, 15L, 30L, 45L, 60L) + (if (b.chapters.isNotEmpty()) listOf(-1L) else emptyList()); choose(minutes.map { when (it) { 0L -> "Off"; -1L -> "End of chapter"; else -> "$it minutes" } }) { PlaybackService.send(this, "sleep", b.id, minutes = minutes[it]) } })
        sleep.contentDescription = "Sleep timer. While it runs, shake the phone to extend it."
        extras.addView(sleep)
        if (b.chapters.isNotEmpty()) extras.addView(small(button("Chapters") { choose(b.chapters.map { it.title }) { PlaybackService.send(this, "play", b.id, b.chapters[it].start) } }))
        info.addView(extras)
        if (b.passages.isNotEmpty()) { gap(18); info.addView(ui.button("Read from here", true) { showReader(b); followNarration(b) }, LinearLayout.LayoutParams(-1, dp(54))) }
        val update = object : Runnable {
            override fun run() {
                if (playerUpdate !== this) return
                val position = now()
                if (!dragging) {
                    if (byChapter) { showSpan(position); elapsed.text = Alignment.clock((position - spanStart).coerceAtLeast(0)); seek.progress = ((position - spanStart).coerceAtLeast(0) / 1000).toInt() }
                    else { elapsed.text = Alignment.clock(position); seek.progress = if (b.duration > 0) (position * 1000 / b.duration).toInt() else 0 }
                }
                chapter.text = b.chapters.lastOrNull { it.start <= position }?.title?.trim()?.takeIf { it.isNotBlank() } ?: "Audiobook"
                val rate = state.speed(b.id)
                left.text = clockish(((b.duration - position).coerceAtLeast(0) / rate).toLong()) + " left" + if (rate != 1f) " at $rate×" else ""
                if (byChapter) bookLine.text = "${Alignment.clock(position)} of ${Alignment.clock(b.duration)}  ·  ${left.text}"
                val sleeping = if (PlaybackService.playingBook() == b.id) PlaybackService.sleepLeft() else -1L
                sleep.text = when { sleeping < 0 -> "Sleep timer"; PlaybackService.sleepByChapter() -> "Ch. end ${Alignment.clock(sleeping)}"; else -> "Sleep ${Alignment.clock(sleeping)}" }
                // A speed set on the web arrives after the screen opens.
                "$rate× speed".let { if (speed.text != it) speed.text = it }
                showPlay(play, b.id, ui.onAccent)
                handler.postDelayed(this, 500)
            }
        }
        playerUpdate = update; update.run()
    }

    private fun showReader(b: Book) {
        if (b.passages.isEmpty()) return
        comicScreens.leaveReader()
        arrive("reader:${b.id}"); screenScroll = null; backTarget = null
        playerUpdate?.let { handler.removeCallbacks(it) }; playerUpdate = null
        closeReading()
        readingBook = b.id; readStart = System.currentTimeMillis(); readMs = 0; readPassage = state.passage(b.id); pagesTurned = 0
        current = b; state.active = b.id; readerHasDock = b.tracks.isNotEmpty()
        pageFrame?.cancelTurn(); reader?.destroy(); detailStatus = null; syncLine = null
        miniTime = null; miniPlay = null; followButton = null; listenButton = null; bottomChrome = null
        listeningDock = null; dockTime = null; dockPause = null
        val bg = ReadingColors.background(this, state); val fg = ReadingColors.foreground(this, state)
        val shell = FrameLayout(this).apply { setBackgroundColor(bg) }; readingShell = shell
        val layout = ui.column()
        chapterLabel = ui.text(b.title, 10f).apply {
            setTextColor(fg); alpha = .72f; gravity = Gravity.CENTER; letterSpacing = .1f
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(30), 0, dp(30), 0)
        }
        chapterLabel?.visibility = if (state.scrollMode) View.VISIBLE else View.GONE
        layout.addView(chapterLabel, LinearLayout.LayoutParams(-1, dp(30)))
        val formatted = FormattedReader(this, b) { p ->
            // A relocation the app itself requested echoes the page's first sentence back; that is
            // not the reader browsing away, so it must not cancel narration-follow.
            if (state.follow(b.id) && SystemClock.elapsedRealtime() - programmaticGoAt < 3000) lastPosition = state.passage(b.id)
            else { state.select(b.id, p); lastPosition = p; refreshReadingChrome(b) }
        }
        reader = formatted
        val frame = ReaderPageFrame(this, formatted)
        pageFrame = frame
        frame.onToggle = { toggleChrome(!chromeVisible) }
        ViewCompat.addAccessibilityAction(frame, "Next page") { _, _ -> frame.turn(1); true }
        ViewCompat.addAccessibilityAction(frame, "Previous page") { _, _ -> frame.turn(-1); true }
        ViewCompat.addAccessibilityAction(frame, "Show or hide the reading controls") { _, _ -> toggleChrome(!chromeVisible); true }
        val frameReady = formatted.onReady
        var found = foundPassage; foundPassage = -1
        formatted.onReady = { frameReady(); formatted.setMarks(state.markIds(b.id, "highlight")); if (found >= 0) formatted.found(found) }
        formatted.onHighlight = { first, last -> highlightSentences(b, first, last) }
        formatted.onNote = { first, last -> noteSentences(b, first, last) }
        formatted.onListen = { first, _ -> listenFrom(b, first, false) }
        formatted.onChosen = { p ->
            chosenAt = SystemClock.elapsedRealtime()
            state.select(b.id, p); lastPosition = p; refreshReadingChrome(b)
        }
        frame.onBrowse = {
            pagesTurned++
            browsedAt = SystemClock.elapsedRealtime()
            if (found >= 0) { found = -1; formatted.found(-1) }
            // Turning a page is reading on: the controls get out of the way; a tap brings them back.
            if (chromeVisible) toggleChrome(false)
            state.follow(b.id, false)
            if (state.pauseOnTurn && PlaybackService.playingBook() == b.id && PlaybackService.playing()) PlaybackService.send(this, "pause", b.id)
            refreshReadingChrome(b)
        }
        frame.brightnessNow = {
            window.attributes.screenBrightness.takeIf { it >= 0f }
                ?: runCatching { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(.5f)
        }
        frame.onBrightness = { value ->
            window.attributes = window.attributes.apply { screenBrightness = value }
            brightnessPill?.let { it.text = "Brightness ${(value * 100).toInt()}%"; it.visibility = View.VISIBLE; it.alpha = 1f }
        }
        frame.onBrightnessEnd = { brightnessPill?.animate()?.alpha(0f)?.setStartDelay(500)?.setDuration(250)?.withEndAction { brightnessPill?.visibility = View.GONE }?.start() }
        // The right edge: text size, applied the way the appearance sheet applies it, only when the value moves.
        frame.textSizeNow = { state.font }
        frame.onTextSize = { size ->
            if (size != state.font) { state.font = size; pageFrame?.cancelTurn(); reader?.restyle() }
            brightnessPill?.let { it.text = "Text size $size"; it.visibility = View.VISIBLE; it.alpha = 1f }
        }
        frame.onTextSizeEnd = frame.onBrightnessEnd
        frame.scrollOverride = false
        frame.onLeaveFollow = { leaveSmoothFollow(b) }
        formatted.onLocation = { chapter, fraction ->
            chapterLabel?.text = chapter.takeUnless { it.equals("Contents", true) }?.ifBlank { b.title } ?: b.title
            pageFraction = fraction
            readingFooter?.text = "${(fraction * 100).toInt()}%   ·   ${b.title}"
        }
        layout.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        readingFooter = ui.text("${Figures.percent(state.passage(b.id), b.passages.size)}%   ·   ${b.title}", 11f).apply {
            setTextColor(fg); alpha = .72f; gravity = Gravity.CENTER; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(24), 0, dp(24), 0)
        }
        readingFooter?.visibility = if (state.scrollMode) View.VISIBLE else View.GONE
        layout.addView(readingFooter, LinearLayout.LayoutParams(-1, dp(34)))
        if (b.tracks.isNotEmpty()) {
            // The dock's background spans the screen; its controls stand in the middle, at most 560 dp wide.
            val dock = FrameLayout(this).apply {
                visibility = View.GONE
                setPadding(dp(16), 0, dp(16), 0)
                setBackgroundColor(androidx.core.graphics.ColorUtils.blendARGB(bg, fg, .05f))
            }
            val dockRow = ui.cappedRow(560)
            dock.addView(dockRow, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
            // Same control, same place as the control row: Pause at the left, the headphones at the right.
            val dockAccent = ReadingColors.accent(this, state)
            val dockOnAccent = if (androidx.core.graphics.ColorUtils.calculateLuminance(dockAccent) > .5) Color.rgb(16, 24, 32) else Color.WHITE
            dockPause = ui.button("Pause", true) { PlaybackService.send(this, "pause", b.id) }
                .apply {
                    backgroundTintList = ColorStateList.valueOf(dockAccent)
                    setTextColor(dockOnAccent)
                    setSingleLine(true); setPadding(dp(16), 0, dp(16), 0); minHeight = dp(44); contentDescription = "Pause narration"
                }
            dockRow.addView(dockPause, LinearLayout.LayoutParams(-2, -2))
            dockTime = ui.text("", 12f).apply { setTextColor(fg); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12), 0, dp(6), 0); setOnClickListener { if (state.follow(b.id)) playerScreen(b) else followNarration(b) } }
            dockRow.addView(dockTime, LinearLayout.LayoutParams(0, -2, 1f))
            dockRow.addView(ui.icon("headphones", "Expand audiobook player", fg) { playerScreen(b) })
            listeningDock = dock
        }
        shell.addView(layout, FrameLayout.LayoutParams(-1, -1))
        // Fades over the page where a bar or the dock would slice a line; plain views that take no touches (see updateReaderFades).
        fun fade() = View(this).apply { isClickable = false; isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; visibility = View.INVISIBLE }
        fadeTop = fade(); fadeBottom = fade(); fadePaper = null
        shell.addView(fadeTop, FrameLayout.LayoutParams(-1, dp(20)).apply { gravity = Gravity.TOP })
        shell.addView(fadeBottom, FrameLayout.LayoutParams(-1, dp(20)).apply { gravity = Gravity.TOP })
        val refit = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateReaderFades() }
        frame.addOnLayoutChangeListener(refit); listeningDock?.addOnLayoutChangeListener(refit)
        // The dock overlays the bottom of the page (it carries the progress), so playback never resizes the page.
        listeningDock?.let { shell.addView(it, FrameLayout.LayoutParams(-1, dp(dockDp)).apply { gravity = Gravity.BOTTOM }) }
        brightnessPill = ui.text("", 13f).apply {
            setTextColor(bg); background = ui.shape(androidx.core.graphics.ColorUtils.setAlphaComponent(fg, 220), 18)
            setPadding(dp(16), dp(8), dp(16), dp(8)); visibility = View.GONE
        }
        shell.addView(brightnessPill, FrameLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP; topMargin = dp(56) })
        val chrome = ui.column().apply { visibility = View.GONE }; readingChrome = chrome
        val top = ui.row().apply { setBackgroundColor(bg); elevation = dp(3).toFloat(); setPadding(dp(8), dp(4), dp(8), dp(4)) }
        top.addView(ui.icon("back", "Back to book", fg) { goBack { details(b) } })
        top.addView(ui.text(b.title, 17f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setTextColor(fg) }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(ui.icon("search", "Search in this book", fg) { searchScreen(b, true) })
        top.addView(ui.icon("contents", "Contents", fg) { formatted.contents() })
        top.addView(ui.icon("font", "Reading appearance", fg) { readingOptions {} })
        top.addView(ui.icon("more", "Reading options", fg) {
            val highlighted = state.passage(b.id) in state.markIds(b.id, "highlight")
            choose(listOf("Book details", if (highlighted) "Remove highlight from this sentence" else "Highlight this sentence", "Bookmark this page", "Bookmarks & highlights", "Mark as finished", "Discard progress", "Hide controls")) { when (it) {
                0 -> details(b)
                1 -> toggleMark(b, state.passage(b.id), "highlight")
                2 -> reader?.visible { first, _ -> runOnUiThread { if (first >= 0) toggleMark(b, first, "bookmark") else note("This page has no text to bookmark") } }
                3 -> marksScreen(b)
                4 -> markFinished(b, true); 5 -> discardProgress(b); 6 -> toggleChrome(false)
            } }
        })
        chrome.addView(top); top.addOnLayoutChangeListener(refit)
        chrome.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        val bottom = ui.column().apply { setBackgroundColor(bg); elevation = dp(4).toFloat(); setPadding(dp(16), dp(8), dp(16), dp(12)) }
        bottomChrome = bottom
        paceLine = ui.text("", 11f).apply { gravity = Gravity.CENTER; setTextColor(fg); alpha = .6f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, dp(8)); contentDescription = "Time left" }
        bottom.addView(paceLine)
        if (b.tracks.isEmpty()) {
            bottom.addView(ui.text("Tap the center to hide controls  ·  tap an edge or swipe to turn", 11f).apply { gravity = Gravity.CENTER; setTextColor(fg); alpha = .6f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        } else {
            // One row, one position: listen from this page, or pause; Follow appears only while
            // narration continues somewhere you are not reading.
            // The audio line stands in the middle of the bar, at most 560 dp wide.
            val mini = ui.cappedRow(560)
            listenButton = ui.button("Listen here", true) {
                if (PlaybackService.playingBook() == b.id && PlaybackService.playing() || PlaybackService.starting(b.id)) { PlaybackService.send(this, "pause", b.id); handler.postDelayed({ if (current?.id == b.id) refreshReadingChrome(b) }, 200) } else listen(b)
            }.apply { setSingleLine(true); setPadding(dp(16), 0, dp(16), 0); minHeight = dp(48); contentDescription = "Listen from this page" }
            // The page text, the back arrow's glyph and the progress line start about 12 dp in from this bar's 16 dp padding.
            mini.addView(listenButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(11) })
            miniTime = ui.dotted("Audiobook", 13f).apply { shrinks = true; setTextColor(fg); minimumHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(12), 0, dp(6), 0); setOnClickListener { playerScreen(b) } }
            mini.addView(miniTime, LinearLayout.LayoutParams(0, -2, 1f))
            followButton = button("Follow") { followNarration(b) }.apply { setSingleLine(true); setPadding(dp(14), 0, dp(14), 0); minHeight = dp(48); visibility = View.GONE }
            mini.addView(followButton, LinearLayout.LayoutParams(-2, -2))
            mini.addView(ui.icon("headphones", "Expand audiobook player", fg) { playerScreen(b) })
            bottom.addView(mini, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        chrome.addView(bottom); bottom.addOnLayoutChangeListener(refit); shell.addView(chrome, FrameLayout.LayoutParams(-1, -1))
        ViewCompat.setOnApplyWindowInsetsListener(shell) { _, insets ->
            // Edge to edge: the page (and its curl) covers the whole screen; only the text and the
            // native bars keep clear of the cutout and the gesture bar.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            readerInsets = bars
            chrome.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            (brightnessPill?.layoutParams as? FrameLayout.LayoutParams)?.let { it.topMargin = dp(56) + bars.top; brightnessPill?.layoutParams = it }
            applyReaderInsets()
            insets
        }
        setContentView(shell)
        ViewCompat.requestApplyInsets(shell)
        WindowInsetsControllerCompat(window, shell).apply {
            isAppearanceLightStatusBars = androidx.core.graphics.ColorUtils.calculateLuminance(bg) > .5
            isAppearanceLightNavigationBars = isAppearanceLightStatusBars
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.statusBars())
        }
        if (state.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        lastPosition = state.passage(b.id); chromeVisible = false
        refreshReadingChrome(b)
        if (!getPreferences(MODE_PRIVATE).getBoolean("readingHint", false)) {
            Toast.makeText(this, if (b.tracks.isNotEmpty()) "Tap the center for controls. Long-press a sentence and choose Listen to hear it read from there." else "Tap the center for controls. Tap an edge or swipe to turn.", Toast.LENGTH_LONG).show()
            getPreferences(MODE_PRIVATE).edit().putBoolean("readingHint", true).apply()
        }
    }

    private fun followNarration(b: Book) {
        state.follow(b.id, true)
        db.atTime(b.id, state.audio(b.id))?.let { state.audio(b.id, state.audio(b.id), it.passage); goTo(it.passage) }
        refreshReadingChrome(b)
    }

    /** Moves the page for the app's own reasons (narration, follow, listen here), not the reader's. */
    private fun goTo(p: Int) {
        programmaticGoAt = SystemClock.elapsedRealtime()
        lastPosition = p
        highlighted = reader?.go(p) == true
    }
    private fun toggleChrome(show: Boolean) {
        chromeVisible = show
        if (show) current?.let { b -> paceLine?.let { val t = paceText(b); it.text = t; it.contentDescription = "Time left: $t" } }
        val fg = ReadingColors.foreground(this, state); val bg = ReadingColors.background(this, state)
        readingChrome?.let { chrome ->
            for (index in listOf(0, chrome.childCount - 1)) chrome.getChildAt(index)?.setBackgroundColor(bg)
            fun tint(view: View) {
                when (view) {
                    is MaterialButton -> if (view === listenButton || view === dockPause) { view.setTextColor(ReadingColors.onAccent(this, state)); view.backgroundTintList = ColorStateList.valueOf(ReadingColors.accent(this, state)) } else { view.setTextColor(fg); view.backgroundTintList = ColorStateList.valueOf(androidx.core.graphics.ColorUtils.blendARGB(bg, fg, .09f)) }
                    is ImageButton -> view.imageTintList = ColorStateList.valueOf(fg)
                    is TextView -> view.setTextColor(fg)
                    is ViewGroup -> for (i in 0 until view.childCount) tint(view.getChildAt(i))
                }
            }
            tint(chrome); chrome.visibility = if (show) View.VISIBLE else View.GONE
            listeningDock?.let { dock ->
                if (dock.visibility != View.GONE) dock.visibility = if (show) View.INVISIBLE else View.VISIBLE
                dock.setBackgroundColor(androidx.core.graphics.ColorUtils.blendARGB(bg, fg, .05f)); tint(dock)
            }
        }
        updateReaderFades()
    }
    /** Where the narration is relative to the page being read. */
    private fun parity(b: Book): String {
        if (state.follow(b.id)) return "In sync"
        val narrated = db.atTime(b.id, state.audio(b.id))?.passage ?: return "Audio not synced"
        val reading = state.passage(b.id)
        if (narrated == reading) return "In sync"
        fun chapter(p: Int) = b.toc.indexOfLast { it.second <= p }
        val apart = chapter(narrated) - chapter(reading)
        val direction = if (narrated > reading) "ahead" else "behind"
        return when (kotlin.math.abs(apart)) {
            0 -> "Audio $direction"
            1 -> "Audio a chapter $direction"
            else -> "Audio ${kotlin.math.abs(apart)} chapters $direction"
        }
    }

    /**
     * Soft edges over the page, drawing only: where a bar or the dock would cut a line of text through, the text
     * dissolves into the paper. Controls shown: below the top bar and above the bottom bar. Controls hidden in the
     * continuous layout: below the content's top edge and above the dock (or the content's bottom edge). Pages with
     * the controls hidden get none, and none while a page is turning.
     */
    private fun updateReaderFades() {
        val shell = readingShell ?: return; val frame = pageFrame ?: return
        val top = fadeTop ?: return; val bottom = fadeBottom ?: return
        var topEdge = -1; var bottomEdge = -1
        val bars = readerInsets
        val dock = listeningDock
        if (frame.isTurning) { /* nothing floats over a turning page */ }
        else if (chromeVisible) {
            val bar = readingChrome?.getChildAt(0); val foot = bottomChrome
            if (bar != null && foot != null && bar.height > 0 && foot.height > 0) { topEdge = bar.bottom; bottomEdge = foot.top }
        } else if ((state.scrollMode || reader?.scrollOverride == true) && bars != null && frame.height > 0) {
            topEdge = frame.top + (if (chapterLabel?.visibility == View.VISIBLE) 0 else bars.top)
            bottomEdge = if (dock != null && dock.visibility == View.VISIBLE && dock.height > 0) dock.top else frame.bottom - (if (readingFooter?.visibility == View.VISIBLE) 0 else bars.bottom) - dockRoom
        }
        val paper = ReadingColors.background(this, state)
        val h = dp(20)
        // The top and bottom fade views are each one line of the page's text tall (text size times line spacing, in the page's own
        // units, which are dp), never under 20 dp, so a line a bar's edge cuts dissolves instead of showing half
        // letters. Its height depends only on the text settings, so showing or hiding the controls never changes it
        // and asks for no layout: what differs is the drawing inside it (controls showing: the whole height, solid
        // over the first third and then easing out; hidden: a 20 dp fade at the top and clear below).
        val topH = kotlin.math.ceil(state.font * state.lineHeight / 100.0).toInt().let { dp(it) }.coerceAtLeast(h)
        // Built only when the paper colour, the height or the look changes; INVISIBLE, never GONE, so no layout is asked for from here.
        if (fadePaper != paper || fadeTopHeight != topH || fadeTopTall != chromeVisible) {
            val clear = androidx.core.graphics.ColorUtils.setAlphaComponent(paper, 0)
            val tall = chromeVisible
            val colors = if (tall) intArrayOf(paper, paper, androidx.core.graphics.ColorUtils.setAlphaComponent(paper, 110), clear) else intArrayOf(paper, clear, clear)
            val stops = if (tall) floatArrayOf(0f, .33f, .7f, 1f) else floatArrayOf(0f, h.toFloat() / topH, 1f)
            top.background = android.graphics.drawable.PaintDrawable().apply {
                shape = android.graphics.drawable.shapes.RectShape()
                shaderFactory = object : android.graphics.drawable.ShapeDrawable.ShaderFactory() {
                    override fun resize(width: Int, height: Int) = android.graphics.LinearGradient(0f, 0f, 0f, height.toFloat(), colors, stops, android.graphics.Shader.TileMode.CLAMP)
                }
            }
            // The bottom fade is the mirror: the same height, clear at the top, nearly solid over the last third nearest
            // the bar when the controls show; hidden, a 20 dp fade at the bottom of the view and clear above it.
            val bColors = if (tall) intArrayOf(clear, androidx.core.graphics.ColorUtils.setAlphaComponent(paper, 110), paper, paper) else intArrayOf(clear, clear, paper)
            val bStops = if (tall) floatArrayOf(0f, .3f, .67f, 1f) else floatArrayOf(0f, 1f - h.toFloat() / topH, 1f)
            bottom.background = android.graphics.drawable.PaintDrawable().apply {
                shape = android.graphics.drawable.shapes.RectShape()
                shaderFactory = object : android.graphics.drawable.ShapeDrawable.ShaderFactory() {
                    override fun resize(width: Int, height: Int) = android.graphics.LinearGradient(0f, 0f, 0f, height.toFloat(), bColors, bStops, android.graphics.Shader.TileMode.CLAMP)
                }
            }
            // Only a change of text size or line spacing reaches this: the controls do not.
            for (v in listOf(top, bottom)) (v.layoutParams as FrameLayout.LayoutParams).let { lp -> if (lp.height != topH) { lp.height = topH; v.layoutParams = lp } }
            fadePaper = paper; fadeTopHeight = topH; fadeTopTall = tall
        }
        fun place(v: View, edge: Int, y: Float) {
            val want = if (edge < 0) View.INVISIBLE else View.VISIBLE
            if (v.visibility != want) v.visibility = want
            if (edge >= 0 && v.translationY != y) v.translationY = y
        }
        place(top, topEdge, topEdge.toFloat())
        // The bottom view is topH tall too, so it is lifted by its real height and still ends exactly at the edge.
        place(bottom, bottomEdge, (bottomEdge - topH).toFloat())
    }

    /** Gives the system-bar insets to whichever views touch the screen edges right now. */
    private fun applyReaderInsets() {
        val bars = readerInsets ?: return
        val frame = pageFrame ?: return
        val topStrip = chapterLabel?.visibility == View.VISIBLE
        val bottomStrip = readingFooter?.visibility == View.VISIBLE
        chapterLabel?.let { it.setPadding(dp(30) + bars.left, bars.top, dp(30) + bars.right, 0); it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { height = dp(30) + bars.top } }
        readingFooter?.let { it.setPadding(dp(24) + bars.left, 0, dp(24) + bars.right, bars.bottom); it.layoutParams = (it.layoutParams as LinearLayout.LayoutParams).apply { height = dp(34) + bars.bottom } }
        listeningDock?.let { it.setPadding(dp(16) + bars.left, 0, dp(16) + bars.right, bars.bottom); it.layoutParams = (it.layoutParams as FrameLayout.LayoutParams).apply { height = dp(dockDp) + bars.bottom } }
        // The same margins go to the live page and the pre-rendered pages (setContentInsets), so turns do not jump.
        // Not in the reader's own scrolled mode (a setting, so never switched by playback): there the text runs under the dock and the fade handles it.
        val dockClear = if (readerHasDock && !state.scrollMode) (dp(dockDp) - dp(pageMarginDp)).coerceAtLeast(0) else 0
        dockRoom = dockClear
        frame.setContentInsets(bars.left, if (topStrip) 0 else bars.top, bars.right, (if (bottomStrip) 0 else bars.bottom) + dockClear)
        updateReaderFades()
    }

    /**
     * Smooth follow switches the page to a continuous layout when narration is followed, and keeps
     * it while paused: pausing changes nothing on screen but the highlight. Pages return with the
     * next page turn (see [leaveSmoothFollow]) or when the book is reopened.
     */
    private fun applyFollowScroll(b: Book, playing: Boolean) {
        val r = reader ?: return
        if (r.scrollOverride) return
        val wanted = state.followScroll && !state.scrollMode && playing && state.follow(b.id)
        if (!wanted) return
        r.scrollOverride = true
        pageFrame?.scrollOverride = true
        pageFrame?.cancelTurn()
        updateReaderFades()
        programmaticGoAt = SystemClock.elapsedRealtime()
        r.restyle()
    }

    /**
     * A page turn while paused in the smooth-follow layout brings the pages back: the frame turns
     * from the screen as it is to the next page, and the reader switches flow underneath the turn.
     */
    private fun leaveSmoothFollow(b: Book): Boolean {
        val r = reader ?: return false
        if (!r.scrollOverride || (PlaybackService.playingBook() == b.id && PlaybackService.playing())) return false
        r.scrollOverride = false
        updateReaderFades()
        programmaticGoAt = SystemClock.elapsedRealtime()
        return true
    }

    private fun refreshReadingChrome(b: Book) {
        (if (state.scrollMode) View.VISIBLE else View.GONE).let { v -> if (chapterLabel?.visibility != v) chapterLabel?.visibility = v; if (readingFooter?.visibility != v) readingFooter?.visibility = v }
        val playing = PlaybackService.playingBook() == b.id && PlaybackService.playing()
        applyFollowScroll(b, playing)
        // Pausing changes one thing on screen: the narration highlight goes away.
        if (wasPlaying && !playing) { reader?.clearHighlight(); highlighted = false }
        wasPlaying = playing
        val audio = state.audio(b.id)
        // From the press until the sound comes the button says so, and pressing it again takes the start back.
        val starting = !playing && PlaybackService.starting(b.id)
        listenButton?.let { it.text = if (playing) "Pause" else if (starting) "Starting…" else "Listen here"; it.contentDescription = if (playing || starting) "Pause narration" else "Listen from this page" }
        miniTime?.text = if (playing) "${Alignment.clock(audio)}  ·  ${parity(b)}" else if (audio > 0) "Audio at ${Alignment.clock(audio)}  ·  ${state.speed(b.id)}×" else "Audiobook  ·  ${state.speed(b.id)}×"
        followButton?.visibility = if (playing && !state.follow(b.id)) View.VISIBLE else View.GONE
        if (chromeVisible) paceLine?.let { val t = paceText(b); it.text = t; it.contentDescription = "Time left: $t" }
        // While listening, the dock is the only bottom line: it carries the page percent the footer would show.
        dockTime?.text = "${(pageFraction * 100).toInt()}%  ·  ${Alignment.clock(audio)}  ·  ${parity(b)}" + if (state.follow(b.id)) "" else "  ·  Follow"
        dockTime?.contentDescription = if (state.follow(b.id)) "Expand audiobook player" else "Return to narration"
        listeningDock?.let { dock ->
            dock.visibility = if (!playing) View.GONE else if (chromeVisible) View.INVISIBLE else View.VISIBLE
            // In paged flow the chapter and progress live inside the page (they curl with it); the
            // native strips appear only in scrolled flow, and the footer never beside the dock.
            // Follow-scroll must look exactly like the pages, so the native strips appear only in
            // the reader's own continuous mode.
            val scrolled = state.scrollMode
            chapterLabel?.visibility = if (scrolled) View.VISIBLE else View.GONE
            readingFooter?.visibility = if (scrolled && !playing) View.VISIBLE else View.GONE
            applyReaderInsets()
        }
        updateReaderFades()
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysTurn() && keyCode in listOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event.repeatCount == 0) pageFrame?.turn(if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1)
            return true
        }
        if (reader != null && !chromeVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PAGE_DOWN -> { if (event.repeatCount == 0) pageFrame?.turn(1); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_PAGE_UP -> { if (event.repeatCount == 0) pageFrame?.turn(-1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> { if (event.repeatCount == 0) toggleChrome(true); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }
    /** Volume keys turn pages in the reader when that is switched on, except while this book is being narrated: then they are the volume. */
    private fun volumeKeysTurn() = reader != null && state.volumeTurns && !(PlaybackService.playing() && PlaybackService.playingBook() == current?.id)
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (volumeKeysTurn() && keyCode in listOf(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP)) return true
        return super.onKeyUp(keyCode, event)
    }

    internal fun choose(items: List<String>, action: (Int) -> Unit) {
        // Rows in a scroller rather than a list view: a list view makes the dialog as tall as the window, this one is as tall as its rows, up to the room there is, and scrolls only past that.
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val column = ui.column().apply { setPadding(0, dp(8), 0, dp(8)) }
        items.forEachIndexed { i, label ->
            column.addView(ui.text(label, 16f).apply {
                minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(24), dp(8), dp(24), dp(8))
                background = selectable(); isClickable = true; isFocusable = true; ui.remoteFocus(this); contentDescription = label
                setOnClickListener { dialog.dismiss(); action(i) }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        dialog = UnisonDialogBuilder(this).setView(ScrollView(this).apply { addView(column) }).setNegativeButton("Cancel", null).show()
    }

    internal fun readingOptions(done: () -> Unit) {
        ReadingAppearance(this) {
            pageFrame?.cancelTurn()
            reader?.restyle()
            readingShell?.setBackgroundColor(ReadingColors.background(this, state))
            val fg = ReadingColors.foreground(this, state)
            chapterLabel?.setTextColor(fg); readingFooter?.setTextColor(fg)
            if (reader != null) {
                toggleChrome(false)
                readingShell?.let { shell -> WindowInsetsControllerCompat(window, shell).apply {
                    isAppearanceLightStatusBars = androidx.core.graphics.ColorUtils.calculateLuminance(ReadingColors.background(this@MainActivity, state)) > .5
                    isAppearanceLightNavigationBars = isAppearanceLightStatusBars
                } }
                if (state.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            done()
        }.also { appearanceSheet = it }.show()
    }
    /** The reading appearance sheet last opened; told when the screen is turned while it shows. */
    private var appearanceSheet: ReadingAppearance? = null

    internal var onSettings = false

    private fun order(b: Book) {
        choose(b.tracks.mapIndexed { i, t -> "${i+1}. ${t.name}" }) { i ->
            choose(listOf("Move earlier", "Move later")) { direction ->
                val next = if (direction == 0) i - 1 else i + 1
                if (next in b.tracks.indices) {
                    val tracks = b.tracks.toMutableList()
                    java.util.Collections.swap(tracks, i, next)
                    val changed = b.reordered(tracks)
                    db.save(changed)
                    db.invalidateAlignment(b.id)
                    stopService(Intent(this, PlaybackService::class.java))
                    Alignment.autoStart(this, changed)
                    details(changed)
                }
            }
        }
    }

    private fun pick(id: String?) {
        attach = id
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                ),
            1,
        )
    }

    private fun startImports(uris: ArrayList<String>, target: String?, resume: Boolean = false) {
        if (!Alignment.onDevice) return
        startForegroundService(
            Intent(this, ImportService::class.java)
                .putStringArrayListExtra("uris", uris)
                .putExtra("attach", target)
                .putExtra("resume", resume)
        )
        library()
    }

    @Deprecated("Android activity result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VideoPlayerActivity.RETURN_TO_EPISODES) {
            videoScreens.playerReturned(data)
            return
        }
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == 2) {
            data.data?.let {
                contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                state.tree = it.toString()
                settings()
            }
            return
        }
        if (requestCode == 1) {
            val uris =
                data.clipData?.let { c -> List(c.itemCount) { c.getItemAt(it).uri } }
                    ?: listOfNotNull(data.data)
            uris.forEach {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        it,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                    if (data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                        contentResolver.takePersistableUriPermission(
                            it,
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                }
            }
            startImports(ArrayList(uris.map { it.toString() }), attach)
        }
    }

    private var previousImport = ""
    private val tick =
        object : Runnable {
            override fun run() {
                val b = current
                PlaybackService.takeFailure()?.let { note(it) }
                refreshMiniBar()
                if (b != null) {
                    syncLine?.text = syncSummary(b)
                    refreshReadingChrome(b)
                    if (reader != null && readingBook == b.id && !(PlaybackService.playingBook() == b.id && PlaybackService.playing())) readMs += 1000
                    if (SystemClock.elapsedRealtime() - lastSessionFlush > 60_000) { lastSessionFlush = SystemClock.elapsedRealtime(); kotlin.concurrent.thread { settleNow(); if (state.syncPending(b.id)) runCatching { Server.refreshSync(this@MainActivity, b.id) } } }
                    if (state.serverWork(b.id) != null && SystemClock.elapsedRealtime() - lastServerPush > 20_000) {
                        lastServerPush = SystemClock.elapsedRealtime()
                        kotlin.concurrent.thread { Server.push(this@MainActivity, b.id) }
                    }
                    val p = state.passage(b.id)
                    val unmatched =
                        state.follow(b.id) &&
                            PlaybackService.playingBook() == b.id &&
                            PlaybackService.playing() &&
                            db.atTime(b.id, state.audio(b.id)) == null
                    if (unmatched) {
                        reader?.clearHighlight()
                        lastPosition = -1; highlighted = false
                    } else if (p != lastPosition) {
                        goTo(p)
                    }
                } else {
                    detailStatus?.text = ImportService.status
                    detailStatus?.visibility = if (ImportService.status.isBlank()) View.GONE else View.VISIBLE
                    for ((view, book, short) in syncLines) view.text = (if (short) shortLine(book) else shelfLine(book)) + if (short) "  ›" else ""
                    if (redisplay != null && shelfSignatureNow() != shelfSignature) redisplay?.invoke()
                    if (!ImportService.busy && ImportService.status != previousImport) {
                        previousImport = ImportService.status
                        library()
                    }
                }
                handler.postDelayed(this, 1000)
            }
        }

    /** Address, name and password for the server; a successful sign-in keeps a token for this device. */
    /** A text field in the library's style. */
    internal fun field(hint: String, password: Boolean = false, initial: String = ""): EditText = PlainEditText(this).apply {
        this.hint = hint; setText(initial); setSingleLine(); textSize = 16f
        setTextColor(ui.ink); setHintTextColor(ui.muted); background = ui.shape(ui.surface, 14)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        inputType = if (password) android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
    }

    internal fun sizeText(bytes: Long): String = when { bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024)); bytes >= 1L shl 20 -> "%d MB".format(bytes shr 20); else -> "%d KB".format((bytes shr 10).coerceAtLeast(1)) }

    /** Fetches a streamed server book's audio for offline listening, with progress in the status line. */
    /** Books being added or downloaded right now, so a second tap does not start a second copy into the same files. */
    private val fetching = HashSet<String>()

    internal fun downloadAudioFor(b: Book, then: () -> Unit) {
        if (!fetching.add(b.id)) { note("${b.title} is already downloading"); return }
        note("Downloading ${b.title}…")
        val from = trail.lastOrNull()
        kotlin.concurrent.thread {
            val result = runCatching { Server.downloadAudio(this, b.id) { message -> runOnUiThread { detailStatus?.let { it.text = "${b.title}: $message"; it.visibility = View.VISIBLE } } } }
            runOnUiThread {
                fetching.remove(b.id)
                if (gone()) return@runOnUiThread
                detailStatus?.let { it.text = ""; it.visibility = View.GONE }; result.onSuccess { note("${b.title} is on this device") }.onFailure { alert("Could not download: ${it.message}") }
                // Redraw only the screen it was started from; someone reading by now stays in their book.
                if (trail.lastOrNull() == from) then()
            }
        }
    }

    /** Removes a book from this device after a confirmation; a server book stays on the server and on your shelf there. */
    internal fun removeFromDevice(b: Book, then: () -> Unit) {
        val server = state.serverWork(b.id) != null
        UnisonDialogBuilder(this)
            .setTitle("Remove ${b.title} from this device?")
            .setMessage(if (server) "Its files here go. It stays on your server and on your shelf there, and can be brought back in a tap." else "This book was imported on this device. Its files and sync here go for good.")
            .setPositiveButton("Remove") { _, _ ->
                if (PlaybackService.playingBook() == b.id) stopService(Intent(this, PlaybackService::class.java))
                db.remove(b.id); state.removeFromShelf(b.id)
                if (state.active == b.id) state.active = db.books().firstOrNull()?.id ?: ""
                note("Removed ${b.title} from this device"); then()
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---- My shelf, mirrored to the server for the signed-in person
    internal var serverShelf: List<ServerClient.ShelfEntry>? = null
    internal var serverSeriesProgress: List<ServerClient.SeriesProgress>? = null

    /**
     * The next book of each series, offered only once the book before it is finished; shelved or not, newest finish
     * first. The server never names a book already started; one started or finished here since the last fetch is skipped.
     */
    private fun nextInSeries(progress: List<ServerClient.SeriesProgress>?): List<Pair<ServerClient.Work, ServerClient.SeriesProgress>> {
        val works = serverWorks?.associateBy { it.id } ?: return emptyList()
        val local = db.books().associateBy { it.id }
        fun begun(work: String) = local[Server.bookId(work)]?.let { b -> state.finished(b.id) > 0 || state.passage(b.id) > 0 || state.audio(b.id) > 0 } == true
        return (progress ?: emptyList()).filter { it.finished > 0 }.mapNotNull { p -> p.next?.takeIf { !begun(it) }?.let { works[it] }?.let { it to p } }.distinctBy { it.first.id }
    }
    // ---- lists: Want to read, collections made by hand, and the household's wanted list (all kept on the server)

    /** The person's lists as the server last gave them; null until asked for. */
    internal var serverLists: List<ServerClient.ListInfo>? = null

    /** What the last lookup found, so its screens can be drawn again (Back, a rotation) without asking the catalogues twice. */
    internal var lookupWords = ""
    internal var lookupHits: List<ServerClient.Found> = emptyList()
    internal var lookupDone: () -> Unit = {}

    /** Runs a server call off the main thread and hands its result to the screen; a failure is said in a line, never thrown. */
    internal fun <T> onServer(call: (ServerClient) -> T, failed: () -> Unit = {}, quiet: Boolean = false, then: (T) -> Unit) {
        val client = Server.client(state) ?: run { if (!quiet) note("Connect to your server first"); failed(); return }
        val reqEpoch = identityEpoch
        kotlin.concurrent.thread {
            val r = runCatching { call(client) }
            // Answered after this activity was destroyed or the account/viewer changed: drop the stale response.
            runOnUiThread {
                if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                r.onSuccess(then).onFailure { e ->
                    if (ClientErrors.isChooseViewerRequired(e)) {
                        failed()
                        videoScreens.watchHomeScreen()
                        return@onFailure
                    }
                    if (!quiet) note(when {
                        // A route this server does not have (its own errors carry a message) or a field an older server does not send: it needs an update.
                        e is ServerRefusal && e.status == 404 && !e.ownJson -> "Your server needs an update for this"
                        e is org.json.JSONException && e.message.orEmpty().startsWith("No value for") -> { android.util.Log.w("Unison", "The server's answer lacks a field", e); "Your server needs an update for this" }
                        e is org.json.JSONException -> { android.util.Log.e("Unison", "The server's answer could not be read", e); "The answer from your server could not be read" }
                        e is ServerRefusal && e.detail.isNotBlank() -> e.detail
                        else -> "Could not reach your server"
                    })
                    failed()
                }
            }
        }
    }

    private fun shelfAdd(id: String) {
        state.addToShelf(id); state.shelfOwed(id, true)
        // A book on the shelf has been picked up: the server takes it off Want to read, and so does the copy kept here.
        state.serverWork(id)?.let { w -> serverLists = serverLists?.map { if (it.kind == "want") it.without(w) else it } }
        if (state.serverWork(id) != null) kotlin.concurrent.thread { Server.pushShelf(this, id) } }
    private fun shelfRemove(id: String) { state.removeFromShelf(id); state.shelfOwed(id, true); if (state.serverWork(id) != null) kotlin.concurrent.thread { Server.pushShelf(this, id) } }

    /** Brings a server work onto this device, streaming its audio or downloading it, then opens its details or goes straight into reading/listening (`openAs` = "read"|"listen"). */
    private fun addServerWork(work: ServerClient.Work, download: Boolean, toShelf: Boolean = true, openAs: String? = null, onFailed: () -> Unit = {}) {
        if (!fetching.add(work.id)) { note("${work.title} is already on its way"); onFailed(); return }
        note(when {
            openAs != null -> "Opening ${work.title}…"
            download -> "Downloading ${work.title}…"
            else -> "Adding ${work.title}…"
        })
        val reqEpoch = identityEpoch
        kotlin.concurrent.thread {
            val result = runCatching {
                if (reqEpoch != identityEpoch) error("Session changed")
                Server.add(this, work, download) { message -> runOnUiThread { if (!gone() && reqEpoch == identityEpoch) detailStatus?.let { it.text = "${work.title}: $message"; it.visibility = View.VISIBLE } } }
            }
            runOnUiThread {
                fetching.remove(work.id)
                if (gone() || reqEpoch != identityEpoch) return@runOnUiThread
                detailStatus?.let { it.text = ""; it.visibility = View.GONE }
                result.onSuccess { book ->
                    if (toShelf) shelfAdd(book.id)
                    if (openAs != null) {
                        val stillHere = trail.lastOrNull() == "work:${work.id}" || trail.lastOrNull() == "book:${book.id}"
                        if (!stillHere) { note("${book.title} is ready"); redisplay?.invoke(); return@onSuccess }
                        if (trail.lastOrNull() == "work:${work.id}") trail.removeAt(trail.lastIndex)
                        when {
                            openAs == "read" && book.passages.isNotEmpty() -> { details(book); showReader(book) }
                            openAs == "listen" && book.tracks.isNotEmpty() -> { state.active = book.id; details(book); playerScreen(book) }
                            else -> details(book)
                        }
                        return@onSuccess
                    }
                    note(if (book.tracks.isEmpty()) "${book.title} is on your shelf" else if (download) "${book.title} is on this device and on your shelf" else "${book.title} is on your shelf, streaming from your server")
                    // Still on the book's server page: it becomes the book's own page. Gone elsewhere (reading
                    // another book, say): the note is enough and nothing moves.
                    if (trail.lastOrNull() == "work:${work.id}") { trail.removeAt(trail.lastIndex); details(book) } else if (trail.lastOrNull() == "book:${book.id}") details(book) else redisplay?.invoke()
                }.onFailure { onFailed(); alert("Could not ${if (openAs != null) "open" else "add"} ${work.title}: ${it.message}") }
            }
        }
    }
}

/** Server books looked at in this run of the app, so Back can return to one whose page came from a single request. */
internal val worksSeen = HashMap<String, ServerClient.Work>()

/**
 * A scroller whose content never ends with a line cut at the top. When the content is taller than the scroller, room is added under
 * it so that the end of the scroll falls inside a gap (a [ShrinkingGap] between two lines) instead of through a line of text. The room
 * is at most the height of the line that would have been cut. Nothing is added when the content fits.
 */
class EndSnapScroll(context: android.content.Context) : ScrollView(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val column = getChildAt(0) as? ViewGroup ?: return
        val base = column.height - column.paddingBottom
        val over = base - height
        var pad = 0
        if (over > 0) {
            for (i in 0 until column.childCount) {
                val c = column.getChildAt(i)
                if (c.visibility == View.GONE) continue
                val inGap = c is ShrinkingGap
                if (inGap && over in c.top..c.bottom) { pad = 0; break }
                if (c.top >= over) { pad = c.top - over; break }
            }
        }
        if (pad != column.paddingBottom) column.post { column.setPadding(column.paddingLeft, column.paddingTop, column.paddingRight, pad) }
    }
}
