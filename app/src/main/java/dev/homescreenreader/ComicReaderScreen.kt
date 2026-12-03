package dev.homescreenreader

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.Insets
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * What a rotation or a theme change must not lose: the reader that was open when the activity was destroyed, taken by the
 * reader the new activity draws for the same issue. Only a destruction for a configuration change leaves anything here.
 */
internal object ComicReaderMemory {
    /** What the reader knows about the issue it shows. `series` is null until something has named it. */
    class Info(var series: String?, var seriesName: String, val issueNo: String, val issueName: String, val pages: Int, var direction: String, var next: String?, var previous: String?)

    /** One reading session: when the first turn was made, when the last one, and how many pages were turned to forward. */
    class Session(val started: Long, var lastTurn: Long, var turns: Int)

    class Kept(val issue: String, val info: Info, val anchor: Int, val controls: Boolean, val dismissed: Long, val asking: ServerClient.ComicPlace?, val session: Session?, val high: Int, val at: Long = System.currentTimeMillis(), val stop: Pair<Int, Int>? = null, val whole: Boolean = false)

    @Volatile var kept: Kept? = null

    /** The record for [issue], once: whatever is kept is gone after this. */
    fun take(issue: String): Kept? = kept?.takeIf { it.issue == issue && System.currentTimeMillis() - it.at < 15_000 }.also { kept = null }
}

/**
 * The comic reader's screen around [ComicReaderView]: the stage, the controls, the two-places question, the end panel, the
 * saved place and the reading session. One instance per opening of an issue; [ComicScreens] holds the open one and hands it
 * the activity's events (Back, resume, stop, destroy).
 *
 * Reading contract: the page moves only when the reader turns it (the view's own gestures, the scrubber, "Go there"). A
 * newer place from another device is asked about, never taken; opening saves nothing and starts no session.
 */
internal class ComicReaderScreen(private val a: MainActivity, private val store: Comics, private val issue: String, private val routePage: Int?, private val route: String) {
    private companion object {
        val STAGE = 0xFF0C0F10.toInt()
        val BAR = 0xEE14181A.toInt()
        /** What an unselected chip is filled with: nearly opaque, so it reads on any art behind the bar. */
        val CHIP = 0xFF1E2427.toInt()
        val LIGHT = 0xFFE9E6DC.toInt()
        val CREAM = 0xFFF3EEDF.toInt()
        val INK = 0xFF062F47.toInt()
        val TEAL = 0xFF00B7BC.toInt()
        const val PUSH_DELAY_MS = 2000L
        /** The longest wait for the server's answer before the reader opens from what the phone knows. */
        const val ANSWER_MS = 1500L
        /** A comic session ends this long after the last turn. */
        const val IDLE_MS = 5 * 60_000L
        const val HOLD_MS = 1200L
        const val CACHE_LIMIT = 300L * 1024 * 1024
        /** One thread for every push: two pushes of one issue never overlap, which would refuse the second against the first. */
        val pushPool = Executors.newSingleThreadExecutor { r -> Thread(r, "comic-push").apply { isDaemon = true } }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val prefs = a.getSharedPreferences("comic-reader", Context.MODE_PRIVATE)
    private fun dp(n: Int) = a.dp(n)

    /** True once this reader is left or its activity destroyed: nothing a worker brings back may touch the screen then. */
    @Volatile var closed = false
        private set

    // ---- Views
    private lateinit var shell: FrameLayout
    lateinit var view: ComicReaderView
        private set
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var titleLine: TextView
    private lateinit var subtitleLine: TextView
    private lateinit var corner: TextView
    private lateinit var noteLine: TextView
    private lateinit var endPanel: FrameLayout
    private lateinit var message: TextView
    private lateinit var seek: SeekBar
    private lateinit var seekLabel: TextView
    private lateinit var systemBars: WindowInsetsControllerCompat
    private val halves = ArrayList<Pair<TextView, () -> Boolean>>()
    private lateinit var pageView: LinearLayout
    private lateinit var pageViewScroll: CappedScroll
    private lateinit var pageViewBody: LinearLayout
    private lateinit var pageViewTitle: TextView
    private lateinit var pageButton: View
    private lateinit var panelRow: LinearLayout
    private lateinit var panelSwitch: androidx.appcompat.widget.SwitchCompat
    private var pageViewOpen = false
    private var panelFeed: ComicPanelFeed? = null
    /** The server has said something of this issue's panels (now or earlier, kept on this phone) and has them on. */
    private var panelsAvailable = false
    private var insets: Insets = Insets.NONE
    private var controlsAction = 0

    // ---- State
    private var info: ComicReaderMemory.Info? = null
    private var opened = false
    private var controls = false
    private var anchor = 0
    private var last = 0
    private var high = -1
    private var session: ComicReaderMemory.Session? = null
    private var endShown = false
    /** The other device's place whose question was dismissed (its server time): not asked about again while this reader stays open. */
    private var dismissed = 0L
    private var asking: AlertDialog? = null
    private var askingPlace: ServerClient.ComicPlace? = null
    /** A question to put once the page is on screen (the opening decided it, the view has not reported a page yet). */
    private var askAfterShown: ServerClient.ComicPlace? = null
    /** True while the app itself moves the page ("Go there"): the move is not a turn and saves nothing. */
    private var quiet = false
    private var lastChecked = 0L
    private var seekDragging = false
    private lateinit var keepButton: android.widget.ImageButton
    private lateinit var keepProgress: TextView
    private var keepFailure: ComicKeep.State.Failed? = null
    private var keepSeen = false
    /** Held by this reader (the store holds it weakly) for as long as it is open. */
    private val keepListener = ComicKeep.Listener { if (!closed && !a.gone()) refreshKeep() }

    private val pushRun = Runnable { pushNow() }
    private val idleRun = Runnable { endSession(idle = true) }
    private val noteRun = Runnable { if (::noteLine.isInitialized) noteLine.visibility = View.GONE }
    private val seekRun = Runnable { view.goTo(seek.progress) }

    // ---- Opening

    /** Draws the reader and opens the issue: from what the recreated activity left, else by asking the server (see [decide]). */
    fun show() {
        build()
        val kept = ComicReaderMemory.take(issue)
        if (kept != null) { restore(kept); return }
        kotlin.concurrent.thread(isDaemon = true) { trimCache() }
        ComicKeep.start(a)
        val client = Server.client(a.state)
        if (client == null) {
            // No connection: the kept metas may still be being read after a cold start; wait for them off the main thread.
            kotlin.concurrent.thread(isDaemon = true) { ComicKeep.meta(issue); a.runOnUiThread { if (!closed && !a.gone()) decide(null) } }
            return
        }
        var decided = false
        val timeout = Runnable { if (!decided && !closed) { decided = true; decide(null) } }
        handler.postDelayed(timeout, ANSWER_MS)
        kotlin.concurrent.thread(isDaemon = true) {
            val answer = runCatching { client.comicIssue(issue) }.getOrNull()
            a.runOnUiThread {
                if (closed || a.gone()) return@runOnUiThread
                if (!decided) { decided = true; handler.removeCallbacks(timeout); decide(answer) } else if (answer != null) late(answer)
            }
        }
    }

    private fun infoOf(d: ServerClient.ComicIssueDetail) = ComicReaderMemory.Info(
        d.series.ifBlank { null }, d.seriesName, Comics.issueNo(d.issue), Comics.issueText(d.issue), d.issue.pages, if (d.direction == "rtl") "rtl" else "ltr", d.next, d.previous)

    /** What the kept series answers say of this issue (the pages, the direction, the issue after it); null when the phone knows nothing of it. */
    private fun infoKept(): ComicReaderMemory.Info? {
        val found = store.findIssue(issue)
        if (found == null) {
            // The series answer is gone: what was kept with the issue says enough to open it.
            val m = ComicKeep.meta(issue) ?: return null
            return ComicReaderMemory.Info(m.series.ifBlank { null }, m.seriesName, m.no, m.text, m.pages, if (m.direction == "rtl") "rtl" else "ltr", null, null)
        }
        val (s, i) = found
        val after = store.series(s.id)?.issues?.dropWhile { it.id != issue }?.drop(1)?.firstOrNull { it.status == "ready" }?.id
        return ComicReaderMemory.Info(s.id, s.name, Comics.issueNo(i), Comics.issueText(i), i.pages, if (s.direction == "rtl") "rtl" else "ltr", after, null)
    }

    /**
     * Where the issue opens. With the server's answer: a remembered conflict, or a local place that is owed while the server
     * holds a different newer one, opens at the LOCAL page and asks which place to keep; a server place newer than the last
     * one seen, when nothing here is owed, is adopted quietly and opened at (a finished issue at its first page, as on the
     * web); otherwise the local place; otherwise the route's page; otherwise the first page. With no answer in time, or no
     * connection: the local place, else the route's page, else the first page, with the page count and direction from the
     * kept series answer. An issue nothing is known about cannot be opened.
     */
    private fun decide(d: ServerClient.ComicIssueDetail?) {
        val i = (d?.takeIf { it.issue.status == "ready" }?.let(::infoOf) ?: if (d == null) infoKept() else null)
        if (i == null || i.pages <= 0) { unopenable(); return }
        info = i
        placeBehind()
        val local = store.place(issue)
        val server = d?.position
        var ask: ServerClient.ComicPlace? = null
        val page: Int
        fun newest(x: ServerClient.ComicPlace, y: ServerClient.ComicPlace?) = if (y != null && y.updated > x.updated) y else x
        when {
            local?.conflict != null -> { page = local.page; ask = newest(local.conflict, server) }
            server != null && local != null && local.dirty && server.updated > local.base && server.page != local.page -> { page = local.page; ask = server }
            server != null && server.updated > 0 && server.updated > (local?.base ?: 0L) -> { store.adopt(issue, server, i.pages); page = if (server.done) 0 else server.page }
            local != null -> page = if (local.done && local.page >= i.pages - 1) 0 else local.page
            else -> page = routePage ?: 0
        }
        askAfterShown = ask
        lastChecked = uptime()
        openAt(page.coerceIn(0, i.pages - 1), snap = true)
    }


    /** The server answered after the reader had opened from what the phone knew: it names the series and the neighbours, nothing more. */
    private fun late(d: ServerClient.ComicIssueDetail) {
        val i = info ?: return
        if (d.issue.status != "ready") return
        if (i.series == null) i.series = d.series.ifBlank { null }
        if (d.next != null) i.next = d.next
        if (d.previous != null) i.previous = d.previous
        if (d.seriesName.isNotBlank()) i.seriesName = d.seriesName
        placeBehind()
        if (opened) refreshTitles()
    }

    private val releaseRun = Runnable { view.releaseHold() }
    private fun releaseHold() { handler.removeCallbacks(releaseRun); view.releaseHold() }

    private fun uptime() = android.os.SystemClock.elapsedRealtime()

    private fun placeBehind() { info?.series?.let { a.placeBehind(route, "comicSeries:$it") } }

    /** The recreated activity's reader: the same issue and anchor page, the controls as they were, nothing saved or asked again. */
    private fun restore(k: ComicReaderMemory.Kept) {
        info = k.info; dismissed = k.dismissed; session = k.session; high = k.high; anchor = k.anchor; last = k.anchor
        askAfterShown = k.asking
        placeBehind()
        lastChecked = uptime()
        session?.let { s ->
            val left = IDLE_MS - (System.currentTimeMillis() - s.lastTurn)
            if (left <= 0) endSession(idle = true) else handler.postDelayed(idleRun, left)
        }
        // The same stop comes back after a rotation (opened on its page when it was the second page of a spread); a page seen whole stays whole.
        val at = k.stop?.first?.takeIf { it == k.anchor + 1 } ?: k.anchor
        openAt(at, snap = false, remembered = k.stop, whole = k.whole)
        if (k.controls) setControls(true)
    }

    private fun openAt(page: Int, snap: Boolean, remembered: Pair<Int, Int>? = store.panelStop(issue), whole: Boolean = false) {
        val i = info ?: return
        opened = true
        view.direction = i.direction
        view.twoPages = prefs.getString("spread", null) != "one"
        view.fitWidth = prefs.getString("fit", null) == "width"
        view.panelsOn = panelsOn()
        // What memory already holds goes to the view first (no thread hop after a rotation or a reopening in the same process).
        ComicPanelStore.peek(issue)?.let { onPanels(it) }
        val firstFeed = panelFeed == null
        view.holdFirstScene = firstFeed && view.panelsOn && view.panelData == null
        anchor = page; last = page // before open: the view may report the spread at once
        view.open(sourceFor(issue, i.pages), page, snap, remembered, whole)
        if (firstFeed) {
            if (view.holdFirstScene) handler.postDelayed(releaseRun, HOLD_MS)
            panelFeed = ComicPanelFeed(a, issue, Server.client(a.state), { anchor }, { p -> onPanels(p) }, { releaseHold() }).also { it.start(page) }
        }
        seek.max = max(0, i.pages - 1)
        seek.isEnabled = i.pages > 1
        seek.layoutDirection = if (i.direction == "rtl") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        refreshTitles(); refreshLabels(); refreshPageView(); refreshKeep()
        if (controls) setControls(true)
        view.requestFocus()
    }

    private fun unopenable() {
        opened = false
        message.visibility = View.VISIBLE
        titleLine.text = info?.seriesName ?: "Comic"; subtitleLine.text = ""
        setControls(true)
    }

    /**
     * The pages of an issue. Today they come from the server, one page file at a time, kept in the cache folder. The offline
     * pages kept on this phone come first; an issue that is not kept falls back to this.
     */
    private fun sourceFor(issueId: String, pages: Int): ComicPageSource =
        ComicKeep.source(a, issueId) ?: OnlineSource(Server.client(a.state), issueId, pages, File(a.cacheDir, "comic-pages/" + safe(issueId)))

    private fun safe(id: String) = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** Keeps the cache of downloaded pages under its limit: the issue folders opened longest ago go first, never this one. */
    private fun trimCache() {
        val root = File(a.cacheDir, "comic-pages")
        val mine = File(root, safe(issue)).apply { mkdirs(); setLastModified(System.currentTimeMillis()) }
        fun size(d: File) = d.listFiles()?.sumOf { it.length() } ?: 0L
        val others = root.listFiles { f -> f.isDirectory && f != mine }?.sortedBy { it.lastModified() } ?: return
        var total = size(mine) + others.sumOf { size(it) }
        for (d in others) {
            if (total <= CACHE_LIMIT) break
            total -= size(d)
            d.deleteRecursively()
        }
        // Whatever an interrupted download left behind in this issue's folder (a download of this minute may still be running).
        mine.listFiles { f -> (f.name.endsWith(".tmp") || f.name.endsWith(".part")) && System.currentTimeMillis() - f.lastModified() > 120_000 }?.forEach { it.delete() }
    }

    /** A page source that downloads: page N is fetched once into the folder and reused. Called from the loader's threads, so each page has one download at a time. */
    private class OnlineSource(private val client: ServerClient?, private val issue: String, override val count: Int, private val dir: File) : ComicPageSource {
        private val locks = ConcurrentHashMap<Int, Any>()
        override fun file(n: Int): File {
            if (n !in 0 until count) throw IOException("No page $n")
            val dest = File(dir, n.toString())
            if (dest.length() > 0L) return dest
            val c = client ?: throw IOException("No connection to your server")
            synchronized(locks.getOrPut(n) { Any() }) {
                if (dest.length() > 0L) return dest
                dir.mkdirs()
                // A name of its own: the client keeps a ".part" beside whatever it is given, and two downloads must not meet.
                val tmp = File(dir, "$n.${System.nanoTime()}.tmp")
                try {
                    c.downloadComicPage(issue, n, tmp)
                    if (tmp.length() == 0L) throw IOException("The server sent an empty page")
                    if (!tmp.renameTo(dest) && dest.length() == 0L) throw IOException("Could not keep page $n")
                } catch (e: Exception) {
                    throw if (e is IOException) e else IOException(e.message, e)
                } finally {
                    tmp.delete(); File(tmp.path + ".part").delete()
                }
            }
            return dest
        }
    }

    // ---- Turns, the place and the session

    private fun pageShown(an: Int, la: Int, byReader: Boolean) {
        if (closed) return
        val before = anchor
        anchor = an; last = la
        refreshLabels()
        askAfterShown?.let { askAfterShown = null; consider(it, an..la) }
        if (!byReader) { high = max(high, la); return }
        if (endShown) hideEnd()
        if (quiet) { high = max(high, la); return }
        val i = info ?: return
        val forward = an > before
        val fresh = if (forward) (an..la).count { it > high } else 0
        if (forward) high = max(high, la)
        touchSession(fresh)
        // The last page on screen marks the issue read, even as the second page of a spread (as the web does).
        store.setPlace(issue, if (la >= i.pages - 1) i.pages - 1 else an, i.pages)
        handler.removeCallbacks(pushRun); handler.postDelayed(pushRun, PUSH_DELAY_MS)
    }

    private fun pastEnd() {
        val i = info ?: return
        if (!endShown) {
            touchSession(0)
            store.setPlace(issue, i.pages - 1, i.pages)
            handler.removeCallbacks(pushRun); handler.postDelayed(pushRun, PUSH_DELAY_MS)
        }
        showEnd()
    }

    /** Pushes this phone's owed place (on a worker thread). A refusal asks the question when `interactive`; otherwise it stays the issue's remembered conflict. */
    private fun pushNow(force: Boolean = false, interactive: Boolean = true) {
        handler.removeCallbacks(pushRun)
        val client = Server.client(a.state) ?: return
        if (!force && store.place(issue)?.dirty != true) return
        pushPool.execute {
            val r = runCatching { store.push(client, issue, force) }.getOrNull()
            if (r is Comics.Push.Refused && interactive) a.runOnUiThread { if (!closed && !a.gone()) consider(r.newer, anchor..last) }
        }
    }

    private fun touchSession(fresh: Int) {
        val now = System.currentTimeMillis()
        val s = session ?: ComicReaderMemory.Session(now, now, 0).also { session = it }
        s.lastTurn = now; s.turns += fresh
        handler.removeCallbacks(idleRun); handler.postDelayed(idleRun, IDLE_MS)
    }

    /**
     * Queues the reading session of this issue and sends it. It ends when the reader is left or the app goes to the
     * background (capped at five minutes after the last turn), or at the last turn itself when five idle minutes passed.
     * Only a read session is ever queued here: a listening session that is going on is the playback service's own.
     */
    private fun endSession(idle: Boolean) {
        val s = session ?: return
        session = null
        handler.removeCallbacks(idleRun)
        val end = if (idle) s.lastTurn else min(System.currentTimeMillis(), s.lastTurn + IDLE_MS)
        a.state.queueSession("comic:$issue", "read", s.started, end, pages = s.turns)
        kotlin.concurrent.thread(isDaemon = true) { runCatching { Server.flushSessions(a) } }
    }

    // ---- The two places

    /**
     * Another device's place [newer] is known. The page never moves here by itself: the same place as the one on screen is
     * taken quietly (nothing moves), a place already dismissed is let be, and any other is asked about.
     */
    private fun consider(newer: ServerClient.ComicPlace, shown: IntRange) {
        val i = info ?: return
        if (closed || a.gone()) return
        if (newer.updated <= (store.place(issue)?.base ?: 0L) && store.conflict(issue) == null) return
        if (newer.updated == dismissed) return
        if (newer.page in shown) { store.adopt(issue, newer, i.pages); return }
        ask(newer)
    }

    private fun ask(newer: ServerClient.ComicPlace) {
        if (asking != null || closed || a.gone()) return
        val i = info ?: return
        val who = newer.by.ifBlank { "Another device" }
        val ago = DateUtils.getRelativeTimeSpanString(newer.updated, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString().lowercase()
        askingPlace = newer
        asking = UnisonDialogBuilder(a).setTitle("Two places in ${longName(i)}")
            .setMessage("$who left it at page ${newer.page + 1}, $ago.\n\nThis phone is at page ${anchor + 1}.")
            .setPositiveButton("Go there") { _, _ -> goThere(newer) }
            .setNegativeButton("Stay here") { _, _ -> stayHere() }
            .setOnCancelListener {
                dismissed = newer.updated
                say("Your place here is not being saved")
            }
            .setOnDismissListener { asking = null; askingPlace = null }
            .show()
    }

    private fun longName(i: ComicReaderMemory.Info) = listOf(i.seriesName, i.issueNo).filter { it.isNotBlank() }.joinToString(" ").ifBlank { i.issueName }

    private fun goThere(newer: ServerClient.ComicPlace) {
        val i = info ?: return
        store.adopt(issue, newer, i.pages)
        quiet = true
        try { view.goTo(newer.page) } finally { quiet = false }
    }

    private fun stayHere() {
        val i = info ?: return
        if (store.place(issue) == null) store.setPlace(issue, if (last >= i.pages - 1) i.pages - 1 else anchor, i.pages)
        pushNow(force = true, interactive = false)
    }

    /** The app is back in front: another device may have moved the place meanwhile. */
    fun resumed() {
        if (closed) return
        panelFeed?.resume()
        if (!opened || asking != null) return
        val now = uptime()
        if (now - lastChecked < 3000) return
        lastChecked = now
        val client = Server.client(a.state) ?: return
        kotlin.concurrent.thread(isDaemon = true) {
            val p = runCatching { client.comicPosition(issue) }.getOrNull() ?: return@thread
            a.runOnUiThread { if (!closed && !a.gone() && asking == null) consider(p, anchor..last) }
        }
    }

    // ---- Leaving

    /** The reader is left (Back, another screen): what is owed is pushed at once, the session ends, the system bars return. */
    fun leave() {
        if (closed) return
        pushNow(interactive = false)
        closed = true
        endSession(idle = false)
        cleanup()
        ComicReaderMemory.kept = null
        a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        systemBars.show(WindowInsetsCompat.Type.systemBars())
        systemBars.isAppearanceLightStatusBars = !ReadingColors.dark(a)
        systemBars.isAppearanceLightNavigationBars = !ReadingColors.dark(a)
    }

    /** The app goes to the background (or the activity is about to be recreated): push what is owed; the session ends unless this is a recreation. */
    fun stopped() {
        if (closed) return
        panelFeed?.pause()
        pushNow(interactive = false)
        if (!a.isChangingConfigurations) endSession(idle = false)
    }

    /** The activity is destroyed: a recreation keeps what the next reader needs; anything else leaves the reader. */
    fun destroyed() {
        if (closed) return
        if (a.isChangingConfigurations && !a.isFinishing && opened) {
            pushNow(interactive = false)
            val i = info
            if (i != null) ComicReaderMemory.kept = ComicReaderMemory.Kept(issue, i, anchor, controls, dismissed, askingPlace ?: askAfterShown, session, high, stop = view.stopId, whole = view.stopsDecided && view.stopId == null)
            closed = true
            cleanup()
        } else leave()
    }

    private fun cleanup() {
        panelFeed?.close(); panelFeed = null
        ComicKeep.unlisten(keepListener)
        handler.removeCallbacksAndMessages(null)
        asking?.setOnDismissListener(null)
        asking?.dismiss(); asking = null
    }

    /** Back: closes the end panel or the controls when either shows; false when there is nothing to put away. */
    fun back(): Boolean = when {
        closed -> false
        endShown -> { hideEnd(); true }
        pageViewOpen -> { closePageView(true); true }
        controls && opened -> { setControls(false); true }
        else -> false
    }

    private fun leaveToSeries() { if (a.openedFromKept()) { a.open("comicKept"); return }; a.open(info?.series?.let { "comicSeries:$it" } ?: "comics") }

    // ---- The end

    private fun showEnd() {
        val i = info ?: return
        endShown = true
        endPanel.removeAllViews()
        val card = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(24), dp(24), dp(24)); background = shape(0xF214181A.toInt(), 18); isClickable = true }
        card.addView(label("End of ${i.issueNo.ifBlank { i.issueName }}", 22f, true).apply { gravity = Gravity.CENTER })
        val next = i.next
        if (next != null) {
            val text = i.series?.let { s -> store.series(s)?.issues?.firstOrNull { it.id == next } }?.let { "Next: " + Comics.issueText(it) } ?: "Next issue"
            card.addView(choice(text, true) { a.open("comic:$next") }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(20) })
        }
        card.addView(choice("Back to ${i.seriesName.ifBlank { "the series" }}", false) { leaveToSeries() }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(if (next != null) 10 else 20) })
        endPanel.addView(card, FrameLayout.LayoutParams(min(dp(360), a.resources.displayMetrics.widthPixels - dp(48)), -2, Gravity.CENTER))
        endPanel.visibility = View.VISIBLE
        endPanel.announceForAccessibility("End of ${i.issueName}")
    }

    private fun hideEnd() { endShown = false; endPanel.visibility = View.GONE; endPanel.removeAllViews() }

    // ---- The screen

    private fun shape(color: Int, radius: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }

    private fun label(text: String, size: Float, bold: Boolean = false) = TextView(a).apply {
        this.text = text; textSize = size; setTextColor(LIGHT); includeFontPadding = false
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun choice(text: String, primary: Boolean, action: () -> Unit) = MaterialButton(a).apply {
        this.text = text; isAllCaps = false; textSize = 14f; minWidth = 0; minimumWidth = 0; minHeight = dp(48)
        cornerRadius = dp(14)
        backgroundTintList = android.content.res.ColorStateList.valueOf(if (primary) CREAM else 0xFF2A3033.toInt())
        setTextColor(if (primary) INK else LIGHT)
        setOnClickListener { action() }
    }

    /** One half of a two-part control: a radio button of its pair to TalkBack, cream when chosen. */
    private fun half(text: String, description: String, on: () -> Boolean, tap: () -> Unit) = TextView(a).apply {
        this.text = text; textSize = 14f; includeFontPadding = false; gravity = Gravity.CENTER
        setPadding(dp(8), dp(10), dp(8), dp(10)); minimumHeight = dp(48) // the View-level minimum: TextView.minHeight would be replaced by a one-line limit
        maxLines = 1
        // A little smaller (down to 12 sp) rather than a second line when a half is narrow at a large text size.
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 12, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        contentDescription = description; isClickable = true; isFocusable = true
        setOnClickListener { tap(); refreshPageView() }
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.RadioButton"; info.isCheckable = true; info.isChecked = on()
            }
        })
    }.also { halves += it to on }

    /** Two equal halves in one rounded outline. */
    private fun twoPart(first: TextView, second: TextView) = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL; setPadding(dp(1), dp(1), dp(1), dp(1))
        background = shape(Color.TRANSPARENT, 14, 0x80E9E6DC.toInt())
        addView(first, LinearLayout.LayoutParams(0, -2, 1f)); addView(second, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun refreshPageView() {
        if (!::pageView.isInitialized) return
        for ((v, on) in halves) {
            val sel = on()
            v.background = if (sel) shape(CREAM, 13) else null
            v.setTextColor(if (sel) INK else LIGHT)
            v.typeface = Typeface.create("sans-serif", if (sel) Typeface.BOLD else Typeface.NORMAL)
        }
        panelRow.visibility = if (panelsAvailable) View.VISIBLE else View.GONE
        panelSwitch.isChecked = panelsOn()
    }

    /** A scroll view that never grows past [maxHeight] (the room under the top bar and above the bottom inset). */
    private class CappedScroll(context: Context) : ScrollView(context) {
        var maxHeight = 0
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val cap = if (maxHeight > 0) MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST) else heightSpec
            super.onMeasure(widthSpec, cap)
        }
    }

    /** The "Page view" panel: the choices that were pills in the bottom bar, drawn in the reader's own colours over the stage. */
    private fun buildPageView(): View {
        val wide = a.resources.displayMetrics.let { it.widthPixels > it.heightPixels }
        val gap = dp(if (wide) 12 else 16)
        val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val handle = View(a).apply { background = shape(0x66E9E6DC, 2); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        column.addView(handle, LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        pageViewTitle = label("Page view", 16f, true).apply { isFocusable = true; ViewCompat.setAccessibilityHeading(this, true) }
        column.addView(pageViewTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(if (wide) 8 else 12) })
        fun heading(text: String) = label(text, 13f).apply { alpha = .75f }
        fun group(parent: LinearLayout, text: String, control: View) {
            parent.addView(heading(text), LinearLayout.LayoutParams(-2, -2).apply { topMargin = gap; bottomMargin = dp(6) })
            parent.addView(control, LinearLayout.LayoutParams(-1, -2))
        }
        val fit = twoPart(
            half("Whole page", "Fit the whole page on the screen", { !view.fitWidth }) { setFit(false) },
            half("Width", "Fit the page to the width of the screen", { view.fitWidth }) { setFit(true) })
        panelSwitch = androidx.appcompat.widget.SwitchCompat(a).apply {
            isClickable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = android.content.res.ColorStateList(states, intArrayOf(CREAM, LIGHT))
            trackTintList = android.content.res.ColorStateList(states, intArrayOf(TEAL, 0x40E9E6DC))
        }
        panelRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(48)
            visibility = View.GONE; isClickable = true; isFocusable = true
            contentDescription = "Panel by panel: read one panel at a time"
            setOnClickListener { setPanelMode(!panelsOn()); refreshPageView() }
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Switch"; info.isCheckable = true; info.isChecked = panelsOn()
                }
            })
            addView(label("Panel by panel", 16f), LinearLayout.LayoutParams(0, -2, 1f))
            addView(panelSwitch, LinearLayout.LayoutParams(-2, -2))
        }
        val spread = if (wide) twoPart(
            half("One page", "Show one page at a time", { !view.twoPages }) { setSpread(false) },
            half("Two pages", "Show two pages side by side", { view.twoPages }) { setSpread(true) }) else null
        val direction = twoPart(
            half("Left to right", "Read from left to right", { view.direction == "ltr" }) { setDirection("ltr") },
            half("Right to left", "Read from right to left", { view.direction == "rtl" }) { setDirection("rtl") })
        if (wide) {
            // Landscape has little height: two columns, the switch row level with the direction control.
            val left = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            val right = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
            group(left, "Fit", fit)
            left.addView(View(a), LinearLayout.LayoutParams(0, 0, 1f))
            left.addView(panelRow, LinearLayout.LayoutParams(-1, -2))
            group(right, "Pages shown", spread!!)
            group(right, "Reading direction", direction)
            val both = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            both.addView(left, LinearLayout.LayoutParams(0, -1, 1f))
            both.addView(right, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(24) })
            column.addView(both, LinearLayout.LayoutParams(-1, -2))
        } else {
            group(column, "Fit", fit)
            column.addView(panelRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            group(column, "Reading direction", direction)
        }
        pageViewBody = column
        pageViewScroll = CappedScroll(a).apply {
            isVerticalScrollBarEnabled = false
            addView(column)
        }
        // Like the bottom bar: the container carries the colour, the rounded top and the bottom inset; the scroll view sits inside the insets.
        val r = dp(20).toFloat()
        pageView = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            // A touch on an empty part of the panel ends here, not on the page under it. Not "clickable": the panel is no control,
            // and its colour runs under the gesture bar as the bottom bar's does.
            setOnTouchListener { _, _ -> true }
            background = GradientDrawable().apply { setColor(BAR or 0xFF000000.toInt()); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
            addView(pageViewScroll, LinearLayout.LayoutParams(-1, -2))
        }
        return pageView
    }

    /** Sizes and places the panel: inside the insets, narrow and in the middle, and no taller than the room under the top bar. */
    private fun placePageView() {
        if (!::pageView.isInitialized) return
        val e = insets
        val landscape = a.resources.displayMetrics.let { it.widthPixels > it.heightPixels }
        val room = a.resources.displayMetrics.widthPixels - e.left - e.right
        val cap = dp(if (landscape) 720 else FitColumn.NARROW_DP)
        (pageView.layoutParams as FrameLayout.LayoutParams).apply { width = if (room > cap) cap else -1; leftMargin = e.left; rightMargin = e.right; gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL }
        pageView.setPadding(0, 0, 0, e.bottom)
        pageViewBody.setPadding(dp(20), dp(10), dp(20), dp(if (landscape) 12 else 20))
        val top = if (topBar.height > 0) topBar.height else e.top + dp(56)
        pageViewScroll.maxHeight = max(dp(96), shell.height - top - e.bottom)
        pageView.requestLayout()
    }

    private fun openPageView() {
        if (pageViewOpen || !controls || !opened) return
        pageViewOpen = true
        applyInsets()
        refreshPageView()
        pageView.visibility = View.VISIBLE
        bottomBar.visibility = View.GONE
        ViewCompat.setStateDescription(pageButton, "Open")
        pageViewTitle.post { pageViewTitle.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    private fun closePageView(focusIcon: Boolean) {
        if (!pageViewOpen) return
        pageViewOpen = false
        pageView.visibility = View.GONE
        bottomBar.visibility = if (controls && opened) View.VISIBLE else View.GONE
        ViewCompat.setStateDescription(pageButton, "Closed")
        if (focusIcon) pageButton.post { pageButton.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    /** For the layout audit: the panel is put away before another screen is walked. */
    internal fun closePageViewForAudit() = closePageView(false)

    private fun build() {
        // The activity's own screen first (it ends the previous screen's work and resets the window); the stage then fills it edge to edge.
        val body = a.screen("", scroll = false, bars = false)
        val column = body.parent as LinearLayout
        val outer = column.parent as View
        column.setPadding(0, 0, 0, 0)
        shell = FullFrame(a).apply { setBackgroundColor(STAGE) }
        body.addView(shell, LinearLayout.LayoutParams(-1, -1))
        systemBars = WindowInsetsControllerCompat(a.window, shell).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false
            hide(WindowInsetsCompat.Type.systemBars())
        }
        if (a.state.keepAwake) a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        view = ComicReaderView(a).apply {
            isFocusableInTouchMode = true
            onShown = { an, la, byReader -> pageShown(an, la, byReader) }
            onMiddleTap = { setControls(!controls) }
            tapBlocker = { pageViewOpen }
            onBlockedTap = { closePageView(true) }
            onPastEnd = { pastEnd() }
            onBeforeStart = { say("First page") }
            onPanelMode = { on -> savePanels(on); refreshPageView() }
            onStop = { page, index, inScene -> stopShown(page, index, inScene) }
        }
        shell.addView(view, FrameLayout.LayoutParams(-1, -1))
        setControlsAction()

        message = label("This comic could not be opened", 16f).apply { gravity = Gravity.CENTER; visibility = View.GONE; setPadding(dp(32), 0, dp(32), 0) }
        shell.addView(message, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))

        corner = label("", 11f).apply { alpha = .5f; setSingleLine(true); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        shell.addView(corner, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))

        endPanel = FrameLayout(a).apply {
            visibility = View.GONE; setBackgroundColor(0xB30C0F10.toInt()); isClickable = true
            setOnClickListener { hideEnd() }
        }
        shell.addView(endPanel, FrameLayout.LayoutParams(-1, -1))

        noteLine = label("", 13f).apply {
            visibility = View.GONE; setPadding(dp(14), dp(9), dp(14), dp(9)); background = shape(0xF214181A.toInt(), 16)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        shell.addView(noteLine, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        // The top bar: back, the series and the issue, and a way to put the controls away that TalkBack can reach.
        val back = a.ui.icon("back", "Back to the series", LIGHT) { leaveToSeries() }
        titleLine = label("", 16f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        subtitleLine = label("", 12f).apply { alpha = .75f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val titles = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; addView(titleLine); addView(subtitleLine, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) }) }
        keepButton = a.ui.icon("download", "Keep on this phone", LIGHT) { keepAction() }
        keepProgress = label("", 12f).apply { visibility = View.GONE; setPadding(0, 0, dp(2), 0) }
        pageButton = a.ui.icon("sliders", "Page view", LIGHT) { if (pageViewOpen) closePageView(true) else openPageView() }
        ViewCompat.setStateDescription(pageButton, "Closed")
        val hide = a.ui.icon("close", "Hide controls", LIGHT) { setControls(false) }
        topBar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(BAR); visibility = View.GONE
            addView(back); addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) }); addView(keepProgress); addView(keepButton); addView(pageButton); addView(hide)
        }
        // The page view panel sits at the bottom like the bottom bar, over the page.
        shell.addView(buildPageView(), FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        shell.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // The bottom bar: the scrubber and the page.
        seek = SeekBar(a).apply {
            contentDescription = "Go to page"
            progressTintList = android.content.res.ColorStateList.valueOf(TEAL); thumbTintList = android.content.res.ColorStateList.valueOf(TEAL)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x40E9E6DC)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(s: SeekBar) { seekDragging = true; handler.removeCallbacks(seekRun) }
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // Dragging changes the label only; a change with no finger (TalkBack, a key) goes to the page after a short pause.
                    seekLabel.text = "${p + 1} / ${info?.pages ?: 0}"
                    if (!seekDragging) { handler.removeCallbacks(seekRun); handler.postDelayed(seekRun, 500) }
                }
                override fun onStopTrackingTouch(s: SeekBar) { seekDragging = false; if (opened) view.goTo(s.progress) }
            })
        }
        seekLabel = label("", 12f).apply { gravity = Gravity.END; minWidth = dp(72); setSingleLine(true); setPadding(dp(8), 0, 0, 0) }
        val scrub = a.ui.cappedRow(FitColumn.NARROW_DP).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(2), dp(16), dp(4))
            addView(seek, LinearLayout.LayoutParams(0, dp(48), 1f)); addView(seekLabel)
        }
        bottomBar = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BAR); visibility = View.GONE; addView(scrub, LinearLayout.LayoutParams(-1, -2).apply { gravity = Gravity.CENTER_HORIZONTAL }) }
        shell.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(outer) { _, w ->
            insets = w.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            applyInsets()
            w
        }
        ViewCompat.requestApplyInsets(outer)
        ComicKeep.listen(keepListener)
        refreshPageView(); refreshKeep()
    }

    private fun applyInsets() {
        val e = insets
        // Landscape: the row sits inside the insets with the page's 24 dp side margin (the icons are 48 dp with the glyph in the middle, so 12 dp
        // of padding puts the glyph on the margin) and a little air under the status bar. Portrait is as it was.
        val landscape = a.resources.displayMetrics.let { it.widthPixels > it.heightPixels }
        if (landscape) topBar.setPadding(e.left + dp(12), e.top + dp(8), e.right + dp(12), dp(6))
        else topBar.setPadding(e.left + dp(4), e.top, e.right + dp(4), 0)
        bottomBar.setPadding(e.left, 0, e.right, e.bottom + dp(6))
        placePageView()
        // A margin, not padding: the view itself stays out of the system bars' strips (the text was always clear of them).
        (corner.layoutParams as FrameLayout.LayoutParams).apply { leftMargin = e.left + dp(16); bottomMargin = e.bottom + dp(8) }
        corner.requestLayout()
        if (info != null && opened) refreshLabels()
        (noteLine.layoutParams as FrameLayout.LayoutParams).topMargin = e.top + dp(76)
        noteLine.requestLayout()
    }

    private fun setControls(show: Boolean) {
        controls = show
        topBar.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) closePageView(false)
        bottomBar.visibility = if (show && opened && !pageViewOpen) View.VISIBLE else View.GONE
        corner.visibility = if (show || !opened) View.GONE else View.VISIBLE
        if (show) systemBars.show(WindowInsetsCompat.Type.systemBars()) else systemBars.hide(WindowInsetsCompat.Type.systemBars())
        setControlsAction()
    }

    /** The page has no "middle" a TalkBack user can tap: the controls are shown and hidden by an action of the page view itself. */
    private fun setControlsAction() {
        if (controlsAction != 0) ViewCompat.removeAccessibilityAction(view, controlsAction)
        controlsAction = ViewCompat.addAccessibilityAction(view, if (controls) "Hide controls" else "Show controls") { _, _ -> setControls(!controls); true }
    }

    private fun refreshTitles() {
        val i = info ?: return
        titleLine.text = i.seriesName.ifBlank { "Comic" }
        subtitleLine.text = i.issueName
        (topBar.getChildAt(0) as View).contentDescription = "Back to " + i.seriesName.ifBlank { "the series" }
    }

    private fun refreshLabels() {
        val n = info?.pages ?: return
        val text = if (last > anchor) "${anchor + 1}-${last + 1} / $n" else "${anchor + 1} / $n"
        if (!seekDragging && seek.progress != anchor) seek.progress = anchor
        showCounters(text, n)
        ViewCompat.setStateDescription(seek, "Page ${anchor + 1} of $n")
    }

    /** Draws the counters with a text such as "13-14 / 24" (two pages showing) over `n` pages, without moving to a page or saving a place. */
    internal fun showCounters(text: String, n: Int) {
        corner.text = text
        // The counters are given the width of the longest text they can show ("99-100 / 100"), so no state of the reader or size
        // of text can leave one narrower than its words and cut it ("13-14 /"); the width is in pixels from the text's own paint.
        val widest = "$n-$n / $n"
        for (v in listOf(corner, seekLabel)) {
            val w = kotlin.math.ceil(v.paint.measureText(widest)).toInt() + v.paddingLeft + v.paddingRight + dp(2)
            val lp = v.layoutParams
            if (lp.width != w) { lp.width = w; v.layoutParams = lp }
        }
        if (!seekDragging) seekLabel.text = text
    }

    /** What the keep button says and does follows what [ComicKeep] knows of this issue. */
    private fun refreshKeep() {
        if (!::keepButton.isInitialized) return
        val st = ComicKeep.state(issue)
        val (icon, text) = when {
            ComicKeep.isKept(issue) -> "check" to "Remove from this phone"
            st is ComicKeep.State.Running -> "close" to "Cancel download, ${st.percent}% kept"
            st is ComicKeep.State.Waiting -> "close" to "Cancel download, waiting to start"
            else -> "download" to "Keep on this phone"
        }
        keepButton.setImageDrawable(BookishIcon(icon, LIGHT))
        keepButton.contentDescription = text; keepButton.tooltipText = text
        keepButton.visibility = if (opened) View.VISIBLE else View.GONE
        keepProgress.visibility = if (st is ComicKeep.State.Running && opened) View.VISIBLE else View.GONE
        if (st is ComicKeep.State.Running) keepProgress.text = "${st.percent}%"
        // A failure is said once, and not for one that was already there when the reader opened.
        if (st is ComicKeep.State.Failed) { if (keepSeen && st !== keepFailure) say("Could not keep it: ${st.reason}"); keepFailure = st } else keepFailure = null
        keepSeen = true
    }

    private fun keepAction() {
        val st = ComicKeep.state(issue)
        when {
            ComicKeep.isKept(issue) -> { ComicKeep.remove(issue); say("Removed from this phone") }
            st is ComicKeep.State.Running || st is ComicKeep.State.Waiting -> ComicKeep.cancel(issue)
            else -> startKeep()
        }
    }

    /** Keeping needs the issue's row and its series' row: from the kept series answer, else fetched first (off the main thread). */
    private fun startKeep() {
        fun go(): Boolean {
            val (s, i) = store.findIssue(issue) ?: return false
            if (ComicKeep.keep(a, i, s)) say("Keeping ${longName(info ?: return true)} on this phone") else say("Could not keep it")
            return true
        }
        if (go()) return
        val client = Server.client(a.state)
        val series = info?.series
        if (client == null || series == null) { say("Could not keep it: no connection"); return }
        kotlin.concurrent.thread(isDaemon = true) {
            val ok = runCatching { store.refreshSeries(client, series) }.isSuccess
            a.runOnUiThread { if (!closed && !a.gone() && (!ok || !go())) say("Could not keep it: " + if (ok) "the server does not list this issue" else "no connection") }
        }
    }

    private fun setFit(width: Boolean) { prefs.edit().putString("fit", if (width) "width" else "page").apply(); view.fitWidth = width }
    private fun setSpread(two: Boolean) { prefs.edit().putString("spread", if (two) "two" else "one").apply(); view.twoPages = two }

    // ---- Panel by panel

    /** The preference, remembered per person on this device. */
    private fun panelsOn() = prefs.getBoolean("panels:" + a.state.lastAccount, false)
    private fun savePanels(on: Boolean) { prefs.edit().putBoolean("panels:" + a.state.lastAccount, on).apply(); view.panelsOn = on }

    /** The switch in the controls: on goes to the first stop of this scene (when it has any), off shows the whole page. */
    private fun setPanelMode(on: Boolean) {
        savePanels(on)
        if (on) view.enterPanelView() else view.leavePanelView()
    }

    /** The server's panels for this issue arrived (or what was kept on this phone): stored for the next scene and for the reader's own next action; nothing on screen moves. */
    private fun onPanels(p: ComicPanelRules.Panels) {
        if (closed || a.gone()) return
        panelsAvailable = p.enabled
        view.panelData = if (p.enabled) p.lookup() else null
        refreshPageView()
    }

    /** A stop the reader moved to: remembered; a step inside a scene keeps the session alive and saves the place when it is not already this page. */
    private fun stopShown(page: Int, index: Int, inScene: Boolean) {
        if (closed) return
        store.setPanelStop(issue, page, index)
        if (!inScene) return
        val i = info ?: return
        touchSession(0)
        val target = if (last >= i.pages - 1) i.pages - 1 else anchor
        if (store.place(issue)?.page != target) {
            store.setPlace(issue, target, i.pages)
            handler.removeCallbacks(pushRun); handler.postDelayed(pushRun, PUSH_DELAY_MS)
        }
    }

    /** The direction belongs to the series on the server: applied at once, put back with a note when the server will not keep it. */
    private fun setDirection(v: String) {
        val old = view.direction
        if (v == old) return
        val series = info?.series
        if (series == null) { say("Could not save the direction"); return }
        view.direction = v; info?.direction = v
        seek.layoutDirection = if (v == "rtl") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        a.onServer({ client -> client.setComicDirection(series, v); runCatching { store.refreshSeries(client, series) } }, failed = {
            if (!closed && !a.gone()) {
                view.direction = old; info?.direction = old
                seek.layoutDirection = if (old == "rtl") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                refreshPageView()
                say("Could not save the direction")
            }
        }, quiet = true) { }
    }

    private fun say(text: String) {
        if (closed) return
        noteLine.text = text; noteLine.visibility = View.VISIBLE
        handler.removeCallbacks(noteRun); handler.postDelayed(noteRun, 3500)
    }
}
