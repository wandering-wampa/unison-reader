package dev.homescreenreader

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The layout audit (`-e mode layout`): every phone screen that can be reached without changing anything, at font scale 1.0 and
 * 1.5, in portrait and landscape, in light and dark (eight settings), checked by [LayoutAudit] and photographed. Run with the
 * app force-stopped, on an install signed in to a server (signed out it audits the sign-in screen only). It only browses: it
 * saves nothing, moves no reading place and puts back the font scale, the phone's night mode, the app's theme setting and
 * the rotation lock in a `finally` (the reading preferences are put back by `preservingReadingPreferences`, as in the other modes).
 *
 * Arguments: `-e settings 1.5-portrait-dark,1.0-landscape-light` limits the settings, `-e screens home,settings` the screens
 * (names are in [screens]), `-e size 1080x2410 -e density 420` the screen. Output, in the app's external files folder under `layout-audit/`: `<setting>/<nn>-<screen>.png`
 * (half size) and `failures.txt`. A failure is one line, `LAYOUT <setting> <screen>: <rule>: <what>`; PASS only with none.
 * To add a screen, add one line to [screens].
 */
class LayoutChecks(private val test: ReaderInstrumentation, private val args: Bundle?, private val report: (String) -> Unit) {
    private val c = test.targetContext
    private val s = ReadingState(c)
    private val failures = LinkedHashSet<String>()
    private val notes = LinkedHashSet<String>()
    private val excusedTotal = LinkedHashMap<String, Int>()
    private val data = HashSet<String>()
    private var portraitIsWide = false
    private var audited = 0

    /** The screen cannot be reached on this install: a NOTE, not a failure. */
    private class Skip(message: String) : RuntimeException(message)

    private class Setting(val scale: String, val landscape: Boolean, val dark: Boolean) {
        val name get() = "$scale-${if (landscape) "landscape" else "portrait"}-${if (dark) "dark" else "light"}"
    }

    private class Screen(val name: String, val dialog: Boolean = false, val open: () -> Unit)

    // What this install and its server offer, fetched once.
    private var client: ServerClient? = null
    private var book: Book? = null
    private var offPhone: ServerClient.Work? = null
    private var offPhoneSingle: ServerClient.Work? = null
    private var authorName: String? = null
    private var seriesName: String? = null
    private var genreName: String? = null
    private var narratorName: String? = null
    private var listKey: String? = null
    private var comicSeriesId: String? = null
    private var comicIssue: Pair<String, Int>? = null
    /** Issues the audit put on the shelf for the folder's page; taken off again when it ends. */
    private val auditShelvedIssues = ArrayList<String>()

    /** What the app asks for through [TestHooks]: the audit's made-up cards, comic shelf and "Want to read" state. */
    private class AuditHook : TestHook {
        @Volatile var cardCount = 0
        @Volatile var shortCards = false
        @Volatile var comicShelf: List<ServerClient.ComicShelfEntry>? = null
        @Volatile var wanted = false
        @Volatile var wantRefresh: (() -> Unit)? = null
        @Volatile var homeFit: ContinueFit? = null
        override fun homeCards(books: List<Book>): List<TestCard>? {
            val n = cardCount.takeIf { it > 0 } ?: return null
            val first = books.firstOrNull() ?: return emptyList()
            val second = books.getOrNull(1) ?: first
            val comic = if (shortCards) ServerClient.ComicContinueItem("audit-issue", "audit-series", "The Walking Dead Deluxe", "#103", "", "", 3, 36, 1L)
                else ServerClient.ComicContinueItem("audit-issue", "audit-series", "The Night Owl Chronicles of the Harbour", "#12", "The Long Way Back to the Harbour Lights", "A. Writer, B. Penciller", 7, 24, 1L)
            return listOf(TestCard("reading", 3L, first), TestCard("listening", 2L, second), TestCard("comic", 1L, comic = comic)).take(n)
        }
        override fun comicShelf() = comicShelf
        override fun wanted() = wanted
        override fun wantRefresh(refresh: () -> Unit) { wantRefresh = refresh }
        override fun homeFit(fit: ContinueFit?) { homeFit = fit }
    }
    private val hook = AuditHook()

    private val act: MainActivity get() = test.liveMain ?: error("No MainActivity instance has been created")
    private fun now() = SystemClock.elapsedRealtime()

    private fun <T> main(f: () -> T): T {
        var r: Result<T>? = null
        test.runOnMainSync { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    private fun waitFor(what: String, seconds: Int = 15, test: () -> Boolean) {
        val end = now() + seconds * 1000L
        while (now() < end) { if (runCatching(test).getOrDefault(false)) return; Thread.sleep(200) }
        error("Timed out after $seconds s: $what")
    }

    private fun shell(command: String): String =
        test.uiAutomation.executeShellCommand(command).use { ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }.toString(Charsets.UTF_8)

    private fun all(v: View, out: MutableList<View> = ArrayList()): MutableList<View> {
        out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out)
        return out
    }

    private fun route(): String? = main { act.routeNow() }
    private fun size(): Pair<Int, Int> = main { act.window.decorView.let { it.width to it.height } }

    /** The app's windows that are showing (the activity first, then dialogs and sheets). Main thread only. */
    private fun appWindows(): List<View> {
        val decor = act.window.decorView
        return WindowInspector.getGlobalWindowViews().filter { v ->
            val type = (v.layoutParams as? WindowManager.LayoutParams)?.type ?: 1
            v.isAttachedToWindow && v.visibility == View.VISIBLE && v.width > 0 && v.height > 0 && type !in 2000..2999
        }.sortedBy { if (it === decor) 0 else 1 }
    }
    private fun strays(): List<View> = main { val decor = act.window.decorView; appWindows().filter { it !== decor } }

    // ---- driving the app ----
    private fun clickWhere(what: String, seconds: Int = 15, optional: Boolean = false, match: (View) -> Boolean) {
        var done = false
        val end = now() + seconds * 1000L
        while (now() < end && !done) {
            done = main { val v = all(act.window.decorView).firstOrNull { it.isShown && match(it) }; v?.performClick() == true }
            if (!done) Thread.sleep(250)
        }
        if (!done) { if (optional) throw Skip("no $what on this screen") else error("Missing: $what (route '${route()}')") }
    }
    private fun clickDescription(d: String, seconds: Int = 15) = clickWhere("a view described \"$d\"", seconds) { it.contentDescription?.toString() == d }

    /** Draws a route with the activity's own `open`, retrying for `seconds` while the data it needs is still arriving. */
    private fun go(route: String, seconds: Int = 0) {
        val end = now() + seconds * 1000L
        while (!main { act.open(route) }) {
            if (now() >= end) throw Skip("the app cannot show '$route' on this install")
            Thread.sleep(1000)
        }
        val kind = route.substringBefore(':')
        waitFor("the route '$route' did not show (the route is '${route()}')", 10) { route()?.startsWith(kind) == true }
    }

    private fun needServer(): ServerClient = client ?: throw Skip("this install is not signed in to a server")

    private fun section(bar: String, sub: String) {
        go("library")
        clickDescription(bar)
        waitFor("the $bar section did not show its tabs", 15) { main { all(act.window.decorView).any { it.contentDescription?.toString() == "All tab" } } }
        clickDescription("$sub tab")
    }

    private fun awaitStray(what: String) {
        waitFor("the $what did not open (no dialog or sheet window)", 12) { strays().isNotEmpty() }
        Thread.sleep(700)
    }

    /** Closes any dialog or sheet: through its Cancel button when it has one, else with Back. */
    private fun closeStray() {
        var tries = 0
        while (strays().isNotEmpty() && tries < 4) {
            tries++
            val pressed = main {
                val decor = act.window.decorView
                val cancel = appWindows().filter { it !== decor }.flatMap { all(it) }.firstOrNull { it is TextView && it.isShown && it.isClickable && it.text.toString() == "Cancel" }
                cancel?.performClick() == true
            }
            if (!pressed) test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            val end = now() + 4000
            while (now() < end && strays().isNotEmpty()) Thread.sleep(200)
        }
        check(strays().isEmpty()) { "A dialog or sheet could not be closed" }
        Thread.sleep(300)
    }

    /** The on-screen keyboard covers the page and swallows taps meant for it: a screen with a field is photographed with it, then it is put away. */
    private fun hideKeyboard() {
        if (main { act.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) {
            test.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            val end = now() + 3000
            while (now() < end && main { act.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true }) Thread.sleep(150)
            Thread.sleep(400)
        }
    }

    /** Waits until the texts on the screen (digits ignored, a clock ticks) stop changing and nothing says it is loading. */
    private fun settle() {
        Thread.sleep(700)
        var previous = ""; var stable = 0
        val end = now() + 12000
        while (now() < end) {
            val (sig, busy) = main {
                val texts = appWindows().flatMap { all(it) }.filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }
                texts.joinToString("|").replace(Regex("\\d"), "#") to texts.any { it.startsWith("Loading") || it.startsWith("Reaching") || it.startsWith("Counting") }
            }
            if (!busy && sig == previous) { if (++stable >= 2) return } else stable = 0
            previous = sig
            Thread.sleep(450)
        }
        notes.add("a screen was still changing or loading after 12 s and was audited as it was (route '${route()}')")
    }

    // ---- device settings ----
    private fun nightMode(): String {
        val out = shell("cmd uimode night").lowercase()
        return Regex("\\b(auto|yes|no)\\b").find(out.substringAfter(':', out))?.value ?: "auto"
    }
    private fun restoreScale(original: String) {
        if (original.isBlank() || original == "null") shell("settings delete system font_scale") else shell("settings put system font_scale $original")
    }

    private fun applyDevice(st: Setting) {
        val want = st.scale.toFloat()
        val have = main { act.resources.configuration.fontScale }
        val dark = main { ReadingColors.dark(act) }
        if (Math.abs(have - want) > 0.01f) shell("settings put system font_scale ${st.scale}")
        if (dark != st.dark) shell("cmd uimode night ${if (st.dark) "yes" else "no"}")
        waitFor("the app did not take font scale ${st.scale} and ${if (st.dark) "dark" else "light"} (decor ${runCatching { size() }.getOrNull()}, scale ${runCatching { main { act.resources.configuration.fontScale } }.getOrNull()}, dark ${runCatching { main { ReadingColors.dark(act) } }.getOrNull()})", 30) {
            val a = test.liveMain
            a != null && main {
                !a.isFinishing && !a.isDestroyed && a.window.decorView.isAttachedToWindow && a.window.decorView.width > 0 && a.routeNow() != null &&
                    Math.abs(a.resources.configuration.fontScale - want) < 0.01f && ReadingColors.dark(a) == st.dark
            }
        }
        Thread.sleep(1500)
    }

    private fun rotateTo(landscape: Boolean) {
        val wantWide = landscape != portraitIsWide
        check(test.uiAutomation.setRotation(if (landscape) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0)) { "setRotation was refused" }
        waitFor("the display did not turn to ${if (landscape) "landscape" else "portrait"} (decor ${runCatching { size() }.getOrNull()}): setRotation does not rotate on this device", 20) {
            val a = test.liveMain
            a != null && main { a.window.decorView.let { it.isAttachedToWindow && it.width > 0 && (it.width > it.height) == wantWide } && a.routeNow() != null }
        }
        Thread.sleep(1500)
    }

    // ---- the reader ----
    private fun js(code: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        test.runOnMainSync { (act.readerView() ?: error("The ebook reader is not open")).evaluateJavascript(code) { out = it; latch.countDown() } }
        check(latch.await(5, TimeUnit.SECONDS)) { "The reader did not answer a script within 5 s" }
        return out
    }

    private fun tapReader() {
        val xy = IntArray(2); var w = 0; var h = 0
        test.runOnMainSync { val v = act.readerView()!!; v.getLocationOnScreen(xy); w = v.width; h = v.height }
        val time = SystemClock.uptimeMillis()
        for ((action, elapsed) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 60L)) {
            val e = MotionEvent.obtain(time, time + elapsed, action, xy[0] + w * .5f, xy[1] + h * .5f, 0)
            test.uiAutomation.injectInputEvent(e, true); e.recycle()
        }
        Thread.sleep(900)
    }

    /** The reader open on the active book, its controls shown or hidden as asked (a tap in the middle of the page toggles them; no page turns). */
    private fun reader(controls: Boolean) {
        val b = book ?: throw Skip("this install has no active book")
        if (b.passages.isEmpty()) throw Skip("the active book (${b.title}) has no text")
        if (route() != "reader:${b.id}" || main { act.readerView() } == null) {
            check(main { act.open("reader:${b.id}") }) { "the app refused the route reader:${b.id}" }
            waitFor("the reader did not open (route '${route()}')", 20) { main { act.readerView() != null } }
            waitFor("the formatted reader showed no chapter text", 30) { (js("document.querySelector('foliate-view')?.renderer?.getContents()?.[0]?.doc?.body?.innerText?.length").toIntOrNull() ?: 0) > 1000 }
            Thread.sleep(1200)
        }
        if (main { act.readerControlsShown() } != controls) {
            // The first tap after the page opens can be swallowed while the page settles: tap again (only when the state did not change).
            var tries = 0
            while (main { act.readerControlsShown() } != controls) {
                check(tries++ < 4) { "a tap on the page did not ${if (controls) "show" else "hide"} the controls" }
                tapReader()
                Thread.sleep(1200)
            }
            Thread.sleep(600)
        }
    }

    /** Gives the app comics on My shelf (and Home's counts) with no server, or takes them away again; the names count as library text. */
    private fun auditComics(on: Boolean) {
        val e = { kind: String, id: String, series: String, label: String, state: String, added: Long, finished: Long?, issues: Int, read: Int, next: Int, page: Int ->
            ServerClient.ComicShelfEntry(kind, id, if (kind == "series") id else "s-$id", series, label, "", null, state, added, finished, issues, read, null, next, page, if (kind == "issue") 24 else 0)
        }
        val folder = { id: String, series: String, state: String, added: Long, finished: Long?, count: Int ->
            val members = List(count) { n -> ServerClient.ComicShelfMember("$id-$n", "#${n + 3}", "", null, if (state == "finished") "finished" else "queued", 0, 24) }
            ServerClient.ComicShelfEntry("issues", id, "s-$id", series, "", "", null, state, added, finished, count, if (state == "finished") count else 0, if (state == "finished") null else members[0].id, if (state == "finished") 0 else 1, 0, 0, members)
        }
        val now = System.currentTimeMillis()
        val entries = listOf(
            e("series", "a1", "The Night Owl Chronicles of the Harbour", "", "queued", now - 1000, null, 24, 0, 1, 0),
            e("series", "a2", "Moon Walk", "", "reading", now - 2000, null, 24, 4, 5, 0),
            e("series", "a3", "Starlight Express", "", "finished", now - 3000, now - 3000, 12, 12, 0, 0),
            e("issue", "i1", "Night Owl", "#5", "reading", now - 4000, null, 0, 0, 0, 7),
            e("issue", "i2", "Moon Walk Annual", "#1", "finished", now - 5000, now - 5000, 0, 0, 0, 23),
            // Folders: two or more shelved issues of one series that are not read (shelf), and that are read (Finished). A long name and the longest lines.
            folder("f1", "Absolute Batman and the Long Halloween", "reading", now - 6000, null, 3),
            folder("f2", "Absolute Batman and the Long Halloween", "finished", now - 7000, now - 7000, 2),
            folder("f3", "Saga", "queued", now - 8000, null, 4),
        )
        entries.forEach { addData(it.seriesName) }
        hook.comicShelf = if (on) entries else null
    }

    // ---- the walk ----
    private val screens: List<Screen> = listOf(
        Screen("home") { auditComics(false); go("library"); clickDescription("Home") },
        // Home with one, two and three continue cards, at scroll zero (the books are two of those on this phone and the comic is made up). With three, the last card must end above the bottom bar (rule home-fit in `homeFit`).
        Screen("home-cards-1") { homeCards(1) },
        Screen("home-cards-2") { homeCards(2) },
        Screen("home-cards-3") { homeCards(3) },
        Screen("home-cards-3-short") { homeCards(3, short = true) },
        Screen("home-comics") { auditComics(true); go("library"); clickDescription("Home") },
        Screen("ebooks-all") { section("eBooks", "All") },
        Screen("ebooks-authors") { section("eBooks", "Authors") },
        Screen("ebooks-series") { section("eBooks", "Series") },
        Screen("ebooks-genres") { section("eBooks", "Genres") },
        Screen("audio-all") { section("Audiobooks", "All") },
        Screen("audio-authors") { section("Audiobooks", "Authors") },
        Screen("audio-narrators") { section("Audiobooks", "Narrators") },
        Screen("audio-series") { section("Audiobooks", "Series") },
        Screen("audio-genres") { section("Audiobooks", "Genres") },
        Screen("genre-page") { go("genre:ebook:${needServer().let { genreName ?: throw Skip("the server lists no genre") }}") },
        Screen("author-page") { go("author:ebook:${needServer().let { authorName ?: throw Skip("the server lists no ebook author") }}") },
        Screen("series-page") { go("series:ebook:${needServer().let { seriesName ?: throw Skip("the server lists no ebook series") }}") },
        Screen("narrator-page") { go("narrator:${needServer().let { narratorName ?: throw Skip("the server lists no narrator") }}") },
        Screen("my-shelf") { auditComics(false); main { act.openShelf(false) }; waitFor("My shelf did not show", 10) { route() == "shelf" } },
        Screen("my-shelf-finished-open") { auditComics(false); main { act.openShelf(true) }; waitFor("My shelf did not show", 10) { route() == "shelf" } },
        // My shelf with comics on it: a series not started, one in progress, one finished, a single issue begun and one read (the app is given the entries, so no server is needed).
        Screen("my-shelf-comics") { auditComics(true); main { act.openShelf(false) }; waitFor("My shelf did not show", 10) { route() == "shelf" } },
        Screen("my-shelf-comics-finished-open") { auditComics(true); main { act.openShelf(true) }; waitFor("My shelf did not show", 10) { route() == "shelf" } },
        Screen("work-not-on-phone") {
            val w = needServer().let { offPhone ?: throw Skip("every work on the server is on this phone") }
            section("eBooks", "All")
            hook.wanted = false
            go("work:${w.id}", 25)
        },
        // The same page after "Want to read" is set: updates the lists line and menu state.
        Screen("work-want-to-read") {
            val w = needServer().let { offPhone ?: throw Skip("every work on the server is on this phone") }
            section("eBooks", "All")
            hook.wanted = false
            go("work:${w.id}", 25)
            waitFor("the book page did not register wantRefresh", 10) { hook.wantRefresh != null }
            Thread.sleep(800)
            hook.wanted = true; main { hook.wantRefresh?.invoke() }
            Thread.sleep(500)
        },
        Screen("work-options", dialog = true) {
            val w = needServer().let { offPhone ?: throw Skip("every work on the server is on this phone") }
            section("eBooks", "All")
            go("work:${w.id}", 25)
            clickWhere("the Book options icon", 10) { it is ImageButton && it.contentDescription?.toString() == "Book options" }
            awaitStray("Book options menu")
        },
        Screen("work-single-format") {
            val w = needServer().let { offPhoneSingle ?: throw Skip("no single-format work off-phone on this server") }
            section(if (w.hasEbook) "eBooks" else "Audiobooks", "All")
            go("work:${w.id}", 25)
        },
        Screen("book-on-phone") { go("book:${(book ?: throw Skip("this install has no active book")).id}") },
        Screen("reader-controls-hidden") { reader(false) },
        Screen("reader-controls-shown") { reader(true) },
        Screen("reader-search") { go("search:${(book ?: throw Skip("this install has no active book")).id}|true") },
        Screen("reader-contents", dialog = true) { reader(true); clickWhere("the Contents icon", 5) { it is ImageButton && it.contentDescription?.toString() == "Contents" }; awaitStray("Contents list") },
        Screen("reader-appearance", dialog = true) { reader(true); clickWhere("the Reading appearance icon", 5) { it is ImageButton && it.contentDescription?.toString() == "Reading appearance" }; awaitStray("reading appearance sheet") },
        Screen("now-listening") { go("player:${listeningBook().id}") },
        // The same page scrolled to its end (the page's own scroller and the one beside the cover): "Read from here" must be reachable.
        Screen("now-listening-end") {
            go("player:${listeningBook().id}")
            Thread.sleep(500)
            if (main { all(act.window.decorView).none { it is Button && it.text.toString() == "Read from here" } }) throw Skip("this book has no ebook, so no Read from here")
            main { all(act.window.decorView).filterIsInstance<android.widget.ScrollView>().forEach { it.scrollTo(0, it.getChildAt(0)?.height ?: 0) } }
            Thread.sleep(400)
            waitFor("Read from here cannot be scrolled fully into view on the player page", 3) {
                main { all(act.window.decorView).any { v -> v is Button && v.text.toString() == "Read from here" && android.graphics.Rect().let { r -> v.getGlobalVisibleRect(r) && r.height() >= v.height - 1 && r.width() >= v.width - 1 } } }
            }
        },
        Screen("now-listening-speed", dialog = true) {
            go("player:${listeningBook().id}")
            clickWhere("the speed button", 10) { it is Button && it.text.toString().endsWith("× speed") }; awaitStray("speed dialog")
        },
        Screen("now-listening-sleep", dialog = true) {
            go("player:${listeningBook().id}")
            clickWhere("the sleep timer button", 10) { it is Button && it.contentDescription?.toString()?.startsWith("Sleep timer") == true }; awaitStray("sleep timer dialog")
        },
        Screen("now-listening-chapters", dialog = true) {
            go("player:${listeningBook().id}")
            clickWhere("the Chapters button", 4, optional = true) { it is Button && it.text.toString() == "Chapters" }; awaitStray("chapter list")
        },
        Screen("journal") { go("journal") },
        Screen("journal-new-collection", dialog = true) {
            needServer(); go("journal")
            clickWhere("the New collection button (the lists load from the server)", 20, optional = true) { it is Button && it.text.toString() == "New collection" }; awaitStray("New collection dialog")
        },
        Screen("list-page") { needServer(); go("list:${listKey ?: throw Skip("the server has no list")}") },
        Screen("wanted-list") { needServer(); go("wanted") },
        Screen("lookup-form") { needServer(); go("lookup") },
        Screen("highlights") { go("allMarks") },
        Screen("statistics") { needServer(); go("stats") },
        Screen("year") { needServer(); go("year:") },
        Screen("settings") { go("settings") },
        Screen("settings-theme", dialog = true) {
            go("settings")
            clickWhere("the Theme row", 10) { it.isClickable && it.contentDescription?.toString()?.startsWith("Theme, ") == true }; awaitStray("Theme dialog")
        },
        Screen("settings-devices") { needServer(); go("devices") },
        Screen("settings-people") { needServer(); go("users") },
        Screen("settings-on-this-device") { go("downloads") },
        Screen("comics") { if (!main { act.comicScreens.enabled }) throw Skip("this server has no comics"); go("comics") },
        Screen("comics-series") { if (!main { act.comicScreens.enabled }) throw Skip("this server has no comics"); go("comicSeries:${comicSeriesId ?: throw Skip("the comics library has no series")}") },
        // The comic reader (it was not walked before): the page counter in the corner, and the bar with the scrubber's counter, with two pages showing in landscape.
        Screen("comic-reader") { comicReader(false) },
        Screen("comic-reader-controls") { comicReader(true) },
        // The "Page view" panel open over the page, in place of the slider bar.
        Screen("comic-reader-page-view") { comicReader(true, pageView = true) },
        // A folder's page: the series page with only the issues shelved on their own (two put on the shelf here, taken off again at the end of the audit).
        Screen("comics-series-folder") {
            if (!main { act.comicScreens.enabled }) throw Skip("this server has no comics")
            val id = comicSeriesId ?: throw Skip("the comics library has no series")
            val ids = main { act.comicScreens.store.series(id)?.issues?.filter { it.status == "ready" }?.take(2)?.map { it.id } }.orEmpty()
            if (ids.size < 2) throw Skip("the first series has fewer than two readable issues")
            main { ids.forEach { act.comicScreens.store.setShelved("issue", it, true); auditShelvedIssues.add(it) } }
            go("comicSeries:$id|shelf")
        },
        Screen("comics-on-this-phone") { if (!main { act.comicScreens.enabled } && ComicKeep.kept().isEmpty()) throw Skip("no comics on this install"); go("comicKept") },
    )

    private fun homeCards(n: Int, short: Boolean = false) {
        auditComics(false)
        hook.shortCards = short; hook.cardCount = n
        go("library"); clickDescription("Home")
        waitFor("Home did not show $n continue cards", 10) { main { all(act.window.decorView).count { it is CoverSlot && it.contentDescription?.toString()?.startsWith("Open ") == true && it.isShown } == n } }
        main { act.screenScroll?.scrollTo(0, 0) }
        Thread.sleep(600)
    }

    /**
     * Rule `home-fit`: on Home with three cards at scroll zero, either the gap under the third card is within 2 dp of the gap
     * between the cards and nothing else shows between it and the bottom bar (the mini player when it shows), or the next block
     * (the statistics line) is shown whole above the bar. Where the layout says three cards cannot fit whole (a short screen: the
     * page scrolls) the rule is a NOTE.
     */
    private fun homeFit(setting: String, screen: String) {
        val r = main {
            val covers = all(act.window.decorView).filter { it is CoverSlot && it.contentDescription?.toString()?.startsWith("Open ") == true && it.isShown }.sortedBy { val xy = IntArray(2); it.getLocationOnScreen(xy); xy[1] }
            if (covers.size != 3) return@main "three cards were expected, ${covers.size} showing"
            val cards = covers.map { it.parent.parent as View }
            fun top(v: View) = IntArray(2).also { v.getLocationOnScreen(it) }[1]
            val bar = act.bottomBox() ?: return@main "no bottom bar"
            val d = act.resources.displayMetrics.density
            val bottom = top(cards[2]) + cards[2].height
            val barTop = top(bar)
            val between = (top(cards[1]) - (top(cards[0]) + cards[0].height) + top(cards[2]) - (top(cards[1]) + cards[1].height)) / 2f
            val under = barTop - bottom
            val fit = hook.homeFit
            val next = fit?.next
            val nextTop = next?.let { top(it) }; val nextBottom = next?.let { top(it) + it.height }
            val line = "third card ends at %.1f dp, the bottom bar starts at %.1f dp, space under it %.1f dp, between the cards %.1f dp, next block %s to %s dp, spacing %s (natural overrun %.1f dp)".format(bottom / d, barTop / d, under / d, between / d, nextTop?.let { "%.1f".format(it / d) }, nextBottom?.let { "%.1f".format(it / d) }, if (fit == null) "none" else if (fit.engaged) "changed t=%.3f".format(fit.chosen) else if (fit.cannotFit) "cannot fit" else "natural", (fit?.naturalOverrunPx ?: 0) / d)
            report("HOMEFIT $setting $screen: $line")
            when {
                fit == null -> "no fit was made for three cards"
                fit.cannotFit && bottom > barTop -> { notes.add("$setting $screen: three cards cannot fit whole here, the page scrolls ($line)"); null }
                bottom > barTop -> "the third card is cut by the bottom bar: $line"
                fit.engaged -> when {
                    Math.abs(under - between) > 2 * d + 1 -> "space under the third card differs from the space between the cards: $line"
                    nextTop != null && nextTop < barTop - d -> "the next block shows at the bar: $line"
                    else -> null
                }
                nextBottom != null && nextBottom > barTop + 1 -> "the next block is half shown at the bar (natural spacing): $line"
                else -> null
            }
        }
        if (r != null) fail(setting, screen, "home-fit", r)
    }

    /** The comic reader on a ready issue with at least 14 pages, opened at a page in the middle by its route (nothing is turned, so no place is saved), controls hidden or shown. In landscape it shows two pages and the counter reads "13-14 / 24". */
    private fun comicReader(controls: Boolean, pageView: Boolean = false) {
        val (id, pages) = comicIssue ?: throw Skip("the comics library has no ready issue of 14 pages")
        if (!main { act.comicScreens.enabled }) throw Skip("this server has no comics")
        val page = (pages - 3).coerceAtMost(12) // 13-14 in a 24-page issue; always with a page after it
        check(main { act.open("comic:$id|$page") }) { "the app refused the route comic:$id" }
        waitFor("the comic reader did not open", 20) { main { act.comicScreens.readerView != null } }
        waitFor("the comic page did not show", 20) { main { (act.comicScreens.readerView?.liveBitmaps ?: 0) >= 1 } }
        Thread.sleep(1200)
        // The issue opens on whatever place it has (often the first page, which is alone), so the counters are drawn with the longest
        // thing they say in landscape, "13-14 / 24", as they would be in the middle of the issue; no page is turned and no place saved.
        main { act.comicScreens.reader?.showCounters("${pages / 2}-${pages / 2 + 1} / $pages", pages) }
        main { act.comicScreens.reader?.closePageViewForAudit() } // a screen walked before may have left the panel open
        val shown = { main { all(act.window.decorView).any { it.contentDescription?.toString() == "Hide controls" && it.isShown } } }
        var tries = 0
        while (shown() != controls) {
            check(tries++ < 4) { "a tap on the comic page did not ${if (controls) "show" else "hide"} the controls" }
            val xy = IntArray(2); var w = 0; var h = 0
            test.runOnMainSync { val v = act.comicScreens.readerView!!; v.getLocationOnScreen(xy); w = v.width; h = v.height }
            val time = SystemClock.uptimeMillis()
            for ((action, elapsed) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 60L)) {
                val e = MotionEvent.obtain(time, time + elapsed, action, xy[0] + w * .5f, xy[1] + h * .5f, 0)
                test.uiAutomation.injectInputEvent(e, true); e.recycle()
            }
            Thread.sleep(1200)
        }
        if (pageView) {
            clickDescription("Page view")
            waitFor("the Page view panel did not open", 10) { main { all(act.window.decorView).any { (it as? android.widget.TextView)?.text?.toString() == "Page view" && it.isShown } } }
            Thread.sleep(600)
        }
    }

    private val signInScreens = listOf(Screen("sign-in") { go("signin") })

    private fun listeningBook(): Book {
        val b = book ?: throw Skip("this install has no active book")
        if (b.tracks.isEmpty()) throw Skip("the active book (${b.title}) has no audio")
        return b
    }

    // ---- what the install offers, and the library's own words ----
    private fun norm(x: String?) = x?.replace(' ', ' ')?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    private fun addData(vararg texts: String?) { for (t in texts) norm(t).let { if (it.length >= 3) data.add(it) } }
    /** The library's own words in a server answer: only the fields that carry a name or a passage, never an id, a kind or a state word (those are the app's). */
    private val wordFields = setOf("title", "name", "author", "publisher", "text", "note", "series", "summary", "description", "narrator", "label", "chapter", "subtitle", "requester")
    private fun addJson(x: Any?, key: String? = null) {
        when (x) {
            is String -> if (key in wordFields && x.length >= 4) addData(x)
            is JSONObject -> x.keys().forEach { k -> addJson(x.opt(k), k) }
            is JSONArray -> for (i in 0 until x.length()) addJson(x.opt(i), key)
        }
    }
    private fun addBook(b: Book) {
        addData(b.title, b.author, b.narrator)
        b.chapters.forEach { addData(it.title) }
        b.toc.forEach { addData(it.first) }
        b.tracks.forEach { addData(it.name) }
        addJson(s.marks(b.id))
    }

    private fun isLibraryText(text: String): Boolean {
        if (text.length < 3) return false
        if (text in data) return true
        for (d in data) if (d.length >= 5 && text.contains(d)) return true
        if (text.length >= 12) for (d in data) if (d.length > text.length && d.contains(text)) return true
        return false
    }

    private fun learn() {
        client = Server.client(s)
        addData(s.serverUser, ServerClient.normalize(s.serverUrl).removePrefix("https://").removePrefix("http://"))
        // The made-up comic of the home-cards screens (`MainActivity`, the audit's continue item): its names are library text.
        addData("The Long Way Back to the Harbour Lights", "The Night Owl Chronicles of the Harbour", "A. Writer, B. Penciller")
        val local = Library(c).use { db ->
            val books = db.books()
            books.forEach { addBook(it) }
            book = s.active.takeIf { it.isNotBlank() }?.let { db.load(it) }
            books.map { it.id }.toSet()
        }
        book?.let { addBook(it) }
        val cl = client ?: return
        runCatching {
            val works = cl.works()
            for (w in works) {
                addData(w.title, w.subtitle, w.author, w.narrator, w.publisher, w.description, w.publishedYear)
                w.genres.forEach { addData(it) }; w.series.forEach { addData(it.name, it.label) }; w.authors.forEach { addData(it) }; w.narrators.forEach { addData(it) }
            }
            offPhone = works.firstOrNull { Server.bookId(it.id) !in local }
            offPhoneSingle = works.firstOrNull { Server.bookId(it.id) !in local && ((it.hasEbook && !it.hasAudio) || (it.hasAudio && !it.hasEbook && !it.audioOnly)) }
            offPhone?.let { w -> runCatching { cl.detail(w.id) }.getOrNull()?.let { d -> d.chapters.forEach { addData(it.title) }; d.tracks.forEach { addData(it.name) } } }
        }.onFailure { notes.add("the server's work list could not be fetched (${it.message}): library text is known only from this phone") }
        runCatching { val a = cl.authors("ebook"); authorName = a.firstOrNull()?.name; a.forEach { addData(it.name) } }
        runCatching { val a = cl.series("ebook"); seriesName = a.firstOrNull()?.name; a.forEach { addData(it.name); it.authors.forEach { x -> addData(x) } } }
        runCatching { val a = cl.genres("ebook"); genreName = a.firstOrNull()?.name; a.forEach { addData(it.name) } }
        runCatching { val a = cl.narrators("audio"); narratorName = a.firstOrNull()?.name; a.forEach { addData(it.name) } }
        runCatching { cl.genres("audio").forEach { addData(it.name) }; cl.authors("audio").forEach { addData(it.name) }; cl.series("audio").forEach { addData(it.name) } }
        runCatching { val l = cl.collections(); listKey = l.firstOrNull()?.key; l.forEach { addData(it.name) } }
        runCatching { cl.requests().forEach { addData(it.title, it.author, it.note, it.requester) } }
        runCatching { cl.users().forEach { addData(it.name) } }
        runCatching { cl.devices().forEach { addData(it.device) } }
        runCatching { addJson(cl.allMarks()) }
        runCatching {
            cl.comicsJson()?.let { json ->
                addJson(JSONObject(json))
                val lib = ServerClient.comicLibrary(json)
                if (lib.enabled) comicSeriesId = lib.series.firstOrNull()?.id
                comicSeriesId?.let { id -> runCatching { addJson(JSONObject(cl.comicSeriesJson(id))) } }
                // The first ready issue of 14 pages or more whose pages the server can read (an issue it answers 500 for would leave the reader blank).
                var probes = 0
                search@ for (sr in lib.series) {
                    val detail = runCatching { ServerClient.comicSeriesDetail(cl.comicSeriesJson(sr.id)) }.getOrNull() ?: continue
                    for (iss in detail.issues) {
                        if (iss.status != "ready" || iss.pages < 14 || probes++ >= 12) continue
                        val probe = java.io.File.createTempFile("probe", ".tmp")
                        val ok = runCatching { cl.downloadComicPage(iss.id, 0, probe); probe.length() > 0 }.getOrDefault(false)
                        probe.delete(); java.io.File(probe.path + ".part").delete()
                        if (ok) { comicIssue = iss.id to iss.pages; break@search }
                        break // one probe a series: a series whose issues cannot be read is not tried further
                    }
                }
            }
        }
    }

    // ---- results ----
    private fun fail(setting: String, screen: String, rule: String, what: String) { failures.add("LAYOUT $setting $screen: $rule: $what") }

    private fun shot(file: File) {
        val bm = test.uiAutomation.takeScreenshot() ?: error("takeScreenshot returned nothing")
        val half = Bitmap.createScaledBitmap(bm, Math.max(1, bm.width / 2), Math.max(1, bm.height / 2), true)
        file.outputStream().use { half.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun auditNow(dialogOnly: Boolean): Pair<List<LayoutAudit.Failure>, Map<String, Int>> = main {
        val a = act
        val bounds = a.windowManager.currentWindowMetrics.bounds
        val decor = a.window.decorView
        val roots = appWindows().filter { !dialogOnly || it !== decor }
        val audit = LayoutAudit(a.resources.displayMetrics.density, bounds.width(), bounds.height()) { isLibraryText(it) }
        audit.audit(roots) to audit.excused
    }

    private fun runSetting(st: Setting, wanted: List<Pair<Int, Screen>>, out: File) {
        val before = failures.size
        try { applyDevice(st); rotateTo(st.landscape) } catch (e: Throwable) {
            fail(st.name, "-", "setup", "the setting could not be applied: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val dir = File(out, st.name).apply { mkdirs() }
        var done = 0
        for ((index, sc) in wanted) {
            val label = "%02d-%s".format(index + 1, sc.name)
            try {
                hideKeyboard()
                if (strays().isNotEmpty()) closeStray()
                hook.cardCount = 0; hook.shortCards = false
                sc.open()
                settle()
                shot(File(dir, "$label.png"))
                val (found, excused) = auditNow(sc.dialog)
                found.forEach { fail(st.name, sc.name, it.rule, it.what) }
                if (sc.name.startsWith("home-cards-3")) homeFit(st.name, sc.name)
                excused.forEach { (reason, n) -> excusedTotal[reason] = (excusedTotal[reason] ?: 0) + n }
                done++; audited++
                hideKeyboard()
                if (sc.dialog) closeStray()
            } catch (e: Skip) {
                notes.add("${sc.name}: skipped, ${e.message}")
                runCatching { closeStray() }
            } catch (e: Throwable) {
                fail(st.name, sc.name, "open", "the screen did not open or could not be audited: ${e.message ?: e.javaClass.simpleName}")
                runCatching { closeStray() }
                runCatching { main { act.open("library") }; Thread.sleep(800) }
            }
        }
        report("Setting ${st.name}: $done screens audited, ${failures.size - before} failures")
    }

    fun run() {
        val every = listOf("1.0", "1.5").flatMap { sc -> listOf(false, true).flatMap { dk -> listOf(false, true).map { ls -> Setting(sc, ls, dk) } } }
        val settingNames = args?.getString("settings")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        val chosenSettings = if (settingNames == null) every else settingNames.map { n -> every.firstOrNull { it.name == n } ?: error("Unknown setting '$n': one of ${every.joinToString { it.name }}") }
        val screenNames = args?.getString("screens")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        if (screenNames != null) screenNames.forEach { n -> check(screens.any { it.name == n } || signInScreens.any { it.name == n }) { "Unknown screen '$n': one of ${screens.joinToString { it.name }}, sign-in" } }

        val originalScale = shell("settings get system font_scale").trim()
        // `-e size 1080x2410 -e density 420` runs the audit at another screen (the owner's phone is 1080x2410 at 420 dpi); both are put back with `wm size reset` and `wm density reset`.
        val wantSize = args?.getString("size")?.takeIf { Regex("[0-9]+x[0-9]+").matches(it) }
        val wantDensity = args?.getString("density")?.takeIf { Regex("[0-9]+").matches(it) }
        val originalAccelerometer = shell("settings get system accelerometer_rotation").trim()
        val originalUserRotation = shell("settings get system user_rotation").trim()
        val originalNight = nightMode()
        val originalTheme = s.appTheme
        val out = File(c.getExternalFilesDir(null) ?: error("The app has no external files folder"), "layout-audit")
        var started = false
        val playingBefore = PlaybackService.playing()
        var placeBefore: Triple<String, Int, Long>? = null
        try {
            TestHooks.current = hook
            out.deleteRecursively(); out.mkdirs()
            if (wantSize != null) shell("wm size $wantSize")
            if (wantDensity != null) shell("wm density $wantDensity")
            if (wantSize != null || wantDensity != null) { Thread.sleep(2000); notes.add("run at screen size ${wantSize ?: "default"}, density ${wantDensity ?: "default"}") }
            val first = test.startActivitySync(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            test.liveMain = first
            started = true
            waitFor("the app did not start", 25) { main { !act.isFinishing && act.window.decorView.isAttachedToWindow && act.window.decorView.width > 0 && act.routeNow() != null } }
            check(test.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)) { "the first setRotation was refused" }
            Thread.sleep(1500)
            portraitIsWide = size().let { it.first > it.second }
            if (originalTheme != "system") main { s.appTheme = "system"; ReaderApplication.applyTheme("system") }
            learn()
            placeBefore = book?.let { Triple(s.active, s.passage(it.id), s.audio(it.id)) }
            val signedOut = client == null && !s.standalone
            val pool = if (signedOut) signInScreens else screens
            if (signedOut) notes.add("this install is signed out: only the sign-in screen is audited")
            val wanted = pool.withIndex().filter { screenNames == null || it.value.name in screenNames }.map { it.index to it.value }
            check(wanted.isNotEmpty()) { "No screen matches -e screens ${screenNames?.joinToString(",")}" }
            report("Layout audit: ${chosenSettings.size} settings, ${wanted.size} screens each, book ${book?.title ?: "none"}, server ${if (client != null) "yes" else "no"}")
            for (st in chosenSettings) runSetting(st, wanted, out)
            // It only browsed: the place, the active book and playback are as they were.
            val after = book?.let { Triple(s.active, s.passage(it.id), s.audio(it.id)) }
            if (placeBefore != null && after != placeBefore) fail("-", "-", "state", "the reading place or the active book changed during the audit: $placeBefore -> $after")
            if (PlaybackService.playing() != playingBefore) fail("-", "-", "state", "playback changed during the audit: playing was $playingBefore, is ${PlaybackService.playing()}")
        } catch (e: Throwable) {
            fail("-", "-", "audit", "the audit stopped: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { closeStray() }
            runCatching { test.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE) }
            // setRotation leaves the user rotation where it froze it: put both rotation settings back as found.
            runCatching { if (originalUserRotation.matches(Regex("[0-3]"))) shell("settings put system user_rotation $originalUserRotation") }
            runCatching { if (originalAccelerometer.matches(Regex("[01]"))) shell("settings put system accelerometer_rotation $originalAccelerometer") }
            runCatching { if (wantSize != null) shell("wm size reset"); if (wantDensity != null) shell("wm density reset") }
            runCatching { shell("cmd uimode night $originalNight") }
            runCatching { restoreScale(originalScale) }
            runCatching { TestHooks.current = null; hook.wanted = false; hook.wantRefresh = null; hook.cardCount = 0; hook.shortCards = false; hook.comicShelf = null; hook.homeFit = null }
            runCatching { main { auditShelvedIssues.forEach { act.comicScreens.store.setShelved("issue", it, false) } } }
            runCatching { main { if (s.appTheme != originalTheme) s.appTheme = originalTheme; ReaderApplication.applyTheme(originalTheme) } }
            runCatching { Thread.sleep(1500) }
            val lines = ArrayList<String>()
            lines.add("Layout audit: ${failures.size} failures, $audited screens audited")
            lines.addAll(failures)
            for ((reason, n) in excusedTotal) lines.add("EXCUSED $n: $reason")
            for (n in notes) lines.add("NOTE: $n")
            runCatching { out.mkdirs(); File(out, "failures.txt").writeText(lines.joinToString("\n") + "\n") }
            lines.forEach { report(it) }
        }
        check(failures.isEmpty()) { "layout: ${failures.size} failures (listed above, and in layout-audit/failures.txt)" }
    }
}
