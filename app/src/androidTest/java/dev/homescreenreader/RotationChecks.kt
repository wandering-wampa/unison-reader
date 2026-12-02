package dev.homescreenreader

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rotations on a real device (`-e mode rotation`): the activity handles one in place (same instance, dialogs, typed text, lists,
 * the open ebook reader and playback all stay), except on the comic screens, which are recreated. Needs an install whose active
 * book has text and audio and is signed in or standalone; the New collection part needs a server. Leaves the reading
 * preferences to the caller (`preservingReadingPreferences`), and puts rotation, font size and playback back itself.
 * Not in the default set of modes.
 */
class RotationChecks(private val test: ReaderInstrumentation, private val report: (String) -> Unit) {
    private val c = test.targetContext
    private val s = ReadingState(c)
    private lateinit var book: Book
    private var anchorPassage = 0
    private var anchorStart = 0L
    private var lastSize = 0 to 0
    private var portraitIsWide = false
    private val notes = ArrayList<String>()

    private val act: MainActivity get() = test.liveMain ?: error("No MainActivity instance has been created")
    private fun now() = SystemClock.elapsedRealtime()
    private fun dp(x: Int) = (x * c.resources.displayMetrics.density).toInt()

    private fun <T> main(f: () -> T): T {
        var r: Result<T>? = null
        test.runOnMainSync { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    private fun waitForMsg(what: () -> String, seconds: Int = 15, test: () -> Boolean) {
        val end = now() + seconds * 1000L
        while (now() < end) { if (runCatching(test).getOrDefault(false)) return; Thread.sleep(200) }
        error(what())
    }
    private fun waitFor(what: String, seconds: Int = 15, test: () -> Boolean) = waitForMsg({ what }, seconds, test)

    private fun shell(command: String): String =
        test.uiAutomation.executeShellCommand(command).use { ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() }.toString(Charsets.UTF_8)

    private fun all(v: View, out: MutableList<View> = ArrayList()): MutableList<View> {
        out.add(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), out)
        return out
    }
    private fun views(): List<View> = main { all(act.window.decorView) }

    private fun route(): String? = main { act.routeNow() }
    private fun size(): Pair<Int, Int> = main { act.window.decorView.let { it.width to it.height } }
    private fun wideWhen(landscape: Boolean) = landscape != portraitIsWide

    /** A new MainActivity instance (not `old`) is up, laid out, and has a route. */
    private fun waitNewInstance(old: MainActivity, tag: String, seconds: Int = 20): MainActivity {
        waitFor("$tag: no new activity instance appeared within $seconds s", seconds) {
            val a = test.liveMain
            a != null && a !== old && main { a.window.decorView.let { it.isAttachedToWindow && it.width > 0 } && a.routeNow() != null }
        }
        Thread.sleep(800)
        return act
    }

    private fun sameInstance(before: MainActivity, tag: String) =
        check(act === before) { "$tag: the activity was recreated (a new instance), but a rotation here is handled in place" }

    private fun near(a: Int, b: Int) = Math.abs(a - b) <= Math.max(8, (Math.max(a, b) * 0.12).toInt())

    /** Rotates the display and waits until the decor view has the other shape; fails if the display did not turn. */
    private fun rotate(landscape: Boolean, tag: String) {
        val previous = lastSize
        val want = wideWhen(landscape)
        check(test.uiAutomation.setRotation(if (landscape) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0)) { "$tag: setRotation was refused" }
        waitForMsg({ "$tag: the display did not rotate to ${if (landscape) "landscape" else "portrait"}: setRotation does not rotate on this device (decor view is ${size()}, was $previous)" }, 15) {
            val z = size(); z.first > 0 && z.second > 0 && (z.first > z.second) == want
        }
        Thread.sleep(900)
        val z = size()
        check(near(z.first, previous.second) && near(z.second, previous.first)) { "$tag: the decor view did not swap its width and height: $previous -> $z" }
        lastSize = z
    }

    private fun clickWhere(what: String, seconds: Int = 15, match: (View) -> Boolean) {
        var done = false
        waitFor("Missing: $what", seconds) {
            done = main { val v = all(act.window.decorView).firstOrNull { it.isShown && match(it) }; v?.performClick() == true }
            done
        }
    }
    private fun clickDescription(d: String, seconds: Int = 15) = clickWhere("a view described \"$d\"", seconds) { it.contentDescription?.toString() == d }

    private fun bottomBar(tag: String) {
        val expected = listOf("Home", "eBooks", "Audiobooks") + (if (main { act.comicScreens.enabled }) listOf("Comics") else emptyList())
        var last = ""
        waitForMsg({ "$tag: every bottom-bar label must be on one line: $last" }, 10) {
            val lines = main {
                expected.map { label ->
                    val cell = all(act.window.decorView).firstOrNull { it is LinearLayout && it.isClickable && it.isShown && it.contentDescription?.toString() == label } as? ViewGroup
                    val text = cell?.let { cc -> (0 until cc.childCount).map { cc.getChildAt(it) }.filterIsInstance<TextView>().firstOrNull { it.text.toString() == label } }
                    label to (text?.lineCount ?: -1)
                }
            }
            last = lines.joinToString { "${it.first}=${it.second}" } + " (-1 means the tab was not found)"
            lines.all { it.second == 1 }
        }
    }

    private fun topIcons(tag: String, names: List<String>) {
        var last = ""
        waitForMsg({ "$tag: the top bar's icons must be fully inside the screen's width: $last" }, 8) {
            val found = main {
                val width = act.window.decorView.width
                names.map { n ->
                    val v = all(act.window.decorView).firstOrNull { it is ImageButton && it.isShown && it.contentDescription?.toString() == n }
                    if (v == null) "$n missing" else { val xy = IntArray(2); v.getLocationOnScreen(xy); if (xy[0] >= 0 && xy[0] + v.width <= width) "$n ok" else "$n at ${xy[0]}..${xy[0] + v.width} of $width" }
                }
            }
            last = found.joinToString()
            found.all { it.endsWith(" ok") }
        }
    }

    private fun back(tag: String) = main { act.onBackPressedDispatcher.onBackPressed() }

    // ---- accessibility-window helpers for dialogs ----
    private fun nodes(n: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo> = ArrayList()): MutableList<AccessibilityNodeInfo> {
        if (n == null) return out
        out.add(n)
        for (i in 0 until n.childCount) nodes(n.getChild(i), out)
        return out
    }
    private fun dialogField(): AccessibilityNodeInfo? = nodes(test.uiAutomation.rootInActiveWindow).firstOrNull { it.className?.toString() == "android.widget.EditText" }
    private fun dialogText(): String? = dialogField()?.text?.toString()

    // ---- reader helpers ----
    /** Only on the main thread. */
    private fun web(): FormattedReader = act.readerView() ?: error("The ebook reader is not open")

    private fun js(code: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        test.runOnMainSync { web().evaluateJavascript(code) { out = it; latch.countDown() } }
        check(latch.await(5, TimeUnit.SECONDS)) { "The reader did not answer a script within 5 s" }
        return out
    }

    private fun firstSentence(): Int {
        val latch = CountDownLatch(1)
        var r = -1
        test.runOnMainSync { act.readerFirstSentence { r = it; latch.countDown() } }
        latch.await(5, TimeUnit.SECONDS)
        return r
    }

    /** Waits until the stored place and the page's first sentence stay the same for 1.5 s. */
    private fun settled(tag: String): Pair<Int, Int> {
        var previous: Pair<Int, Int>? = null; var stable = 0
        val end = now() + 25000
        while (now() < end) {
            val cur = s.passage(book.id) to firstSentence()
            if (cur == previous && cur.second >= 0) { stable++; if (stable >= 3) return cur } else stable = 0
            previous = cur
            Thread.sleep(500)
        }
        error("$tag: the page did not settle within 25 s (place and first sentence kept changing: $previous)")
    }

    private fun resizeReport(landscape: Boolean, tag: String): JSONObject {
        var out: JSONObject? = null
        var lastRaw = "null"
        val want = wideWhen(landscape)
        waitForMsg({ "$tag: the reader reported no resize to ${if (landscape) "landscape" else "portrait"} within 10 s (last report: $lastRaw)" }, 10) {
            val latch = CountDownLatch(1)
            var raw = "null"
            test.runOnMainSync { val r = act.readerView(); if (r == null) latch.countDown() else r.lastResize { raw = it; latch.countDown() } }
            latch.await(3, TimeUnit.SECONDS)
            lastRaw = raw
            val o = runCatching { JSONObject(JSONTokener(raw).nextValue().toString()) }.getOrNull()
            if (o != null && o.has("w") && (o.optDouble("w") > o.optDouble("h")) == want) { out = o; true } else false
        }
        return out!!
    }

    private fun readerGeometry(): FloatArray {
        val xy = IntArray(2); var w = 0; var h = 0
        test.runOnMainSync { val v = web(); v.getLocationOnScreen(xy); w = v.width; h = v.height }
        return floatArrayOf(xy[0].toFloat(), xy[1].toFloat(), w.toFloat(), h.toFloat())
    }

    private fun swipeForward() {
        val g = readerGeometry()
        val time = SystemClock.uptimeMillis()
        val x1 = .85f; val x2 = .2f
        fun event(action: Int, x: Float, elapsed: Long) {
            val e = MotionEvent.obtain(time, time + elapsed, action, g[0] + x * g[2], g[1] + g[3] * .5f, 0)
            test.uiAutomation.injectInputEvent(e, true); e.recycle()
        }
        event(MotionEvent.ACTION_DOWN, x1, 0)
        for (step in 1..6) event(MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * step / 6, step * 30L)
        event(MotionEvent.ACTION_UP, x2, 220)
        Thread.sleep(3500)
    }

    private fun tapReader() {
        val g = readerGeometry()
        val time = SystemClock.uptimeMillis()
        for ((action, elapsed) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 60L)) {
            val e = MotionEvent.obtain(time, time + elapsed, action, g[0] + g[2] * .5f, g[1] + g[3] * .5f, 0)
            test.uiAutomation.injectInputEvent(e, true); e.recycle()
        }
        Thread.sleep(900)
    }

    private fun playingNow() = PlaybackService.playingBook() == book.id && PlaybackService.playing()
    private fun live(): Long { var p = -1L; test.runOnMainSync { p = PlaybackService.livePosition() }; return p }
    private fun pause() {
        test.runOnMainSync { PlaybackService.send(c, "pause", book.id) }
        waitFor("The book did not pause", 10) { !PlaybackService.playing() }
    }

    fun run() {
        book = Library(c).use { it.load(s.active) } ?: error("Step 0: this install has no active book")
        check(book.passages.isNotEmpty() && book.tracks.isNotEmpty()) { "Step 0: the active book (${book.title}) needs text and audio" }
        val anchor = Library(c).use { db -> db.anchors(book.id).firstOrNull { it.passage > 40 } } ?: error("Step 0: the active book has no aligned sentence after the 40th")
        anchorPassage = anchor.passage; anchorStart = anchor.start
        s.select(book.id, anchorPassage)
        val originalScale = shell("settings get system font_scale").trim()
        var scaleChanged = false
        try {
            // 1. Start.
            val started = test.startActivitySync(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            test.liveMain = started
            waitFor("Step 1: the app did not start", 20) { main { !act.isFinishing && act.window.decorView.isAttachedToWindow && act.routeNow() != null } }
            check(test.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)) { "Step 1: setRotation was refused" }
            Thread.sleep(1200)
            lastSize = size()
            portraitIsWide = lastSize.first > lastSize.second
            check(route() == "library") { "Step 1: the app opened on '${route()}', expected the library (is the install signed in or standalone?)" }
            report("Started: ${book.title}, screen ${lastSize.first}x${lastSize.second}")

            // 2. Home.
            clickDescription("Home")
            waitFor("Step 2: Home did not show", 10) { route() == "library" }
            Thread.sleep(800)
            val home = act
            bottomBar("Step 2 (portrait)")
            rotate(true, "Step 2 (landscape)")
            sameInstance(home, "Step 2 (landscape)")
            check(route() == "library") { "Step 2 (landscape): the route is '${route()}', expected library" }
            bottomBar("Step 2 (landscape)")
            rotate(false, "Step 2 (back to portrait)")
            sameInstance(home, "Step 2 (back to portrait)")
            check(route() == "library") { "Step 2 (back to portrait): the route is '${route()}', expected library" }
            bottomBar("Step 2 (back to portrait)")
            check(views().any { it is ImageButton && it.isShown && it.contentDescription?.toString() == "Journal" }) { "Step 2: no \"Journal\" icon in the top bar" }
            clickDescription("Journal")
            waitFor("Step 2: Journal did not open (route '${route()}')", 10) { route() == "journal" }
            val journal = act
            rotate(true, "Step 2 (Journal, landscape)")
            sameInstance(journal, "Step 2 (Journal, landscape)")
            check(route() == "journal") { "Step 2 (Journal, landscape): the route is '${route()}'" }
            rotate(false, "Step 2 (Journal, back to portrait)")
            sameInstance(journal, "Step 2 (Journal, back to portrait)")
            check(route() == "journal") { "Step 2 (Journal, back to portrait): the route is '${route()}'" }
            back("Step 2")
            waitFor("Step 2: Back from Journal did not return to the library (route '${route()}')", 10) { route() == "library" }
            report("Home and Journal: same activity through both rotations, route kept, bottom-bar labels on one line in both orientations, Back returns to the library")

            // 3. A list keeps its place.
            listPlace()

            // 4. Typed text and a dialog.
            typedText()

            // 5. The ebook reader.
            readerRotation()

            // 6. Playback.
            playbackRotation()

            // 7. The owner's font size.
            scaleChanged = true
            fontScale(originalScale) { scaleChanged = false }

            // 8. Comics.
            comics()

            check(test.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)) { "The final setRotation to portrait was refused" }
            Thread.sleep(1000)
        } finally {
            runCatching { test.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE) }
            runCatching { if (PlaybackService.playing()) pause() }
            if (scaleChanged) runCatching {
                val old = test.liveMain
                restoreScale(originalScale)
                if (old != null) waitNewInstance(old, "Restoring the font size", 20)
            }
            Thread.sleep(800)
            for (n in notes) report("NOTE: $n")
        }
    }

    private fun restoreScale(original: String) {
        if (original.isBlank() || original == "null") shell("settings delete system font_scale") else shell("settings put system font_scale $original")
    }

    private fun scrollInfo(): Triple<Int, Int, Int> = main { val sv = act.screenScroll; if (sv == null) Triple(0, 0, 0) else Triple(sv.scrollY, sv.height, sv.getChildAt(0)?.height ?: 0) }

    private fun listPlace() {
        clickDescription("eBooks")
        waitFor("Step 3: eBooks did not show", 10) { main { all(act.window.decorView).any { it.contentDescription?.toString() == "All tab" } } }
        clickDescription("All tab")
        Thread.sleep(500)
        runCatching { clickDescription("Filter All", 3) }
        // The list is drawn from the device and then from the server's list: give it time to grow.
        var scrollable = false
        val end = now() + 15000
        while (now() < end) { val (_, h, total) = scrollInfo(); if (h > 0 && total > h * 1.6) { scrollable = true; break }; Thread.sleep(500) }
        if (!scrollable) { notes.add("Step 3 skipped: the eBooks list does not scroll on this install (${scrollInfo()})"); return }
        val list = act
        val (_, vh, total) = scrollInfo()
        main { list.screenScroll!!.scrollTo(0, ((total - vh) * 0.55).toInt()) }
        Thread.sleep(1000)
        val viewport = Rect()
        // A row of text that is fully visible, nearest the middle of the viewport.
        val noted = main {
            val sv = list.screenScroll!!
            sv.getGlobalVisibleRect(viewport)
            val r = Rect()
            val candidates = all(sv.getChildAt(0)).filterIsInstance<TextView>().filter { t ->
                t.isShown && t.text.toString().trim().length >= 4 && t.getGlobalVisibleRect(r) && r.height() == t.height && r.width() == t.width && r.top >= viewport.top && r.bottom <= viewport.bottom
            }
            candidates.minByOrNull { t -> t.getGlobalVisibleRect(r); Math.abs((r.top + r.bottom) / 2 - (viewport.top + viewport.bottom) / 2) }?.text?.toString()
        } ?: error("Step 3: no fully visible row of text after scrolling the list")
        fun keeps(tag: String) {
            var last = ""
            waitForMsg({ "$tag: the row \"$noted\" is not within one row of the viewport after the rotation ($last)" }, 8) {
                main {
                    val sv = act.screenScroll!!
                    val vp = Rect(); sv.getGlobalVisibleRect(vp)
                    val tol = dp(110)
                    val hits = all(sv.getChildAt(0)).filterIsInstance<TextView>().filter { it.text.toString() == noted }
                    last = "scrollY ${sv.scrollY}, ${hits.size} matching views, viewport ${vp.top}..${vp.bottom}"
                    hits.any { t -> val xy = IntArray(2); t.getLocationOnScreen(xy); xy[1] + t.height >= vp.top - tol && xy[1] <= vp.bottom + tol }
                }
            }
        }
        rotate(true, "Step 3 (landscape)")
        sameInstance(list, "Step 3 (landscape)")
        keeps("Step 3 (landscape)")
        rotate(false, "Step 3 (back to portrait)")
        sameInstance(list, "Step 3 (back to portrait)")
        keeps("Step 3 (back to portrait)")
        report("eBooks, All: scrolled to $noted's row; it stayed within a row of the viewport through both rotations")
    }

    private fun typedText() {
        val library = act
        main { library.screenScroll?.scrollTo(0, 0) }
        Thread.sleep(500)
        val typed = "rotation check"
        fun fieldNow(): EditText = all(act.window.decorView).filterIsInstance<EditText>().firstOrNull { it.contentDescription?.toString() == "Search the library" } ?: error("Step 4: no library search field on the screen (route '${route()}')")
        main { fieldNow().setText(typed) }
        Thread.sleep(600)
        rotate(true, "Step 4 (search, landscape)")
        sameInstance(library, "Step 4 (search, landscape)")
        check(main { fieldNow().text.toString() } == typed) { "Step 4: the search field holds '${main { fieldNow().text.toString() }}' after the rotation to landscape, expected '$typed'" }
        rotate(false, "Step 4 (search, back to portrait)")
        sameInstance(library, "Step 4 (search, back to portrait)")
        check(main { fieldNow().text.toString() } == typed) { "Step 4: the search field holds '${main { fieldNow().text.toString() }}' after the rotation back, expected '$typed'" }
        main { fieldNow().setText("") }
        Thread.sleep(600)
        report("Search field kept its text through both rotations")

        val client = Server.client(s)
        if (client == null || s.serverUrl.isBlank()) { notes.add("Step 4's New collection dialog skipped: this install is not signed in to a server"); return }
        clickDescription("Journal")
        waitFor("Step 4: Journal did not open (route '${route()}')", 10) { route() == "journal" }
        val name = "Rotation check ${SystemClock.elapsedRealtime() % 100000}"
        clickWhere("the New collection button (Journal lists load from the server)", 20) { it is TextView && it.text.toString() == "New collection" && it.isClickable }
        waitFor("Step 4: the New collection dialog did not open", 10) { dialogField() != null }
        val journal = act
        val field = dialogField()!!
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name) }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) { "Step 4: the dialog's field refused the typed name" }
        waitFor("Step 4: the dialog's field does not show '$name' (shows '${dialogText()}')", 5) { dialogText() == name }
        rotate(true, "Step 4 (dialog, landscape)")
        sameInstance(journal, "Step 4 (dialog, landscape)")
        waitFor("Step 4: after the rotation to landscape the dialog is gone or lost its text (shows '${dialogText()}')", 8) { dialogText() == name }
        rotate(false, "Step 4 (dialog, back to portrait)")
        sameInstance(journal, "Step 4 (dialog, back to portrait)")
        waitFor("Step 4: after the rotation back the dialog is gone or lost its text (shows '${dialogText()}')", 8) { dialogText() == name }
        val cancel = nodes(test.uiAutomation.rootInActiveWindow).firstOrNull { it.text?.toString() == "Cancel" } ?: error("Step 4: no Cancel button in the dialog")
        check(cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Step 4: Cancel could not be pressed" }
        waitFor("Step 4: the dialog did not close on Cancel", 8) { dialogField() == null }
        Thread.sleep(1000)
        val names = runCatching { client.collections().map { it.name } }.getOrNull()
        if (names == null) notes.add("Step 4: could not ask the server whether '$name' was created")
        else check(name !in names) { "Step 4: Cancel created the collection '$name'" }
        back("Step 4")
        waitFor("Step 4: Back from Journal did not return to the library (route '${route()}')", 10) { route() == "library" }
        report("New collection dialog kept its text through both rotations; Cancel created nothing")
    }

    private fun readerRotation() {
        // Home first, so the reader opens from a known screen.
        main { act.open("reader:${book.id}") }
        waitFor("Step 5: the reader did not open (route '${route()}')", 20) { main { act.readerView() != null } }
        var body = ""
        waitForMsg({ "Step 5: the formatted reader showed no chapter text within 30 s ($body)" }, 30) { body = js("document.querySelector('foliate-view')?.renderer?.getContents()?.[0]?.doc?.body?.innerText?.length"); (body.toIntOrNull() ?: 0) > 1000 }
        Thread.sleep(1500)
        val reader = act
        val routeBefore = route()
        check(routeBefore == "reader:${book.id}") { "Step 5: the route is '$routeBefore', expected reader:${book.id}" }
        val placeAtOpen = s.passage(book.id)
        swipeForward(); swipeForward()
        val (place0, first0) = settled("Step 5 (after two turns)")
        check(place0 != placeAtOpen) { "Step 5: two page turns left the stored place at $placeAtOpen (the swipes did nothing?)" }
        val controls0 = main { act.readerControlsShown() }
        report("Reader open on ${book.title}: place $place0, first sentence $first0, controls ${if (controls0) "shown" else "hidden"}")
        fun roundTrip(n: Int) {
            rotate(true, "Step 5 round $n (landscape)")
            val l = resizeReport(true, "Step 5 round $n (landscape)")
            sameInstance(reader, "Step 5 round $n (landscape)")
            Thread.sleep(1500)
            check(main { act.readerBookId() } == book.id) { "Step 5 round $n (landscape): the reader is no longer open on this book (route '${route()}')" }
            check(s.passage(book.id) == place0) { "Step 5 round $n (landscape): the stored place changed from $place0 to ${s.passage(book.id)}" }
            check(l.optBoolean("anchorOnPage")) { "Step 5 round $n (landscape): the anchor sentence is not on the page: $l" }
            check(main { act.readerControlsShown() } == controls0) { "Step 5 round $n (landscape): the controls changed from ${if (controls0) "shown" else "hidden"}" }
            rotate(false, "Step 5 round $n (back to portrait)")
            val p = resizeReport(false, "Step 5 round $n (back to portrait)")
            sameInstance(reader, "Step 5 round $n (back to portrait)")
            Thread.sleep(1500)
            val (placeNow, firstNow) = settled("Step 5 round $n (back to portrait)")
            check(firstNow == first0) { "Step 5 round $n: after the round trip the first sentence is $firstNow, was $first0 (landscape report $l, portrait report $p)" }
            check(placeNow == place0) { "Step 5 round $n: after the round trip the stored place is $placeNow, was $place0" }
            check(main { act.readerBookId() } == book.id && route() == routeBefore) { "Step 5 round $n: the reader or route changed (route '${route()}')" }
            check(p.optBoolean("anchorOnPage")) { "Step 5 round $n (back to portrait): the anchor sentence is not on the page: $p" }
        }
        roundTrip(1)
        roundTrip(2)
        if (!main { act.readerControlsShown() }) { tapReader(); waitFor("Step 5: a tap on the page did not show the controls", 6) { main { act.readerControlsShown() } } }
        val before = s.passage(book.id)
        rotate(true, "Step 5 (controls shown, landscape)")
        sameInstance(reader, "Step 5 (controls shown, landscape)")
        Thread.sleep(2000)
        check(main { act.readerControlsShown() }) { "Step 5: the controls were hidden by the rotation" }
        rotate(false, "Step 5 (controls shown, back to portrait)")
        Thread.sleep(2000)
        check(main { act.readerControlsShown() }) { "Step 5: the controls were hidden by the rotation back" }
        check(s.passage(book.id) == before) { "Step 5: the stored place changed with the controls shown, from $before to ${s.passage(book.id)}" }
        report("Reader: two round trips kept the first sentence ($first0), the stored place ($place0) and the controls; controls shown stayed shown")
    }

    private fun playbackRotation() {
        val reader = act
        val speed = s.speed(book.id).toDouble().takeIf { it > 0.0 } ?: 1.0
        test.runOnMainSync { PlaybackService.send(c, "play", book.id, anchorStart) }
        waitFor("Step 6: the book did not start playing", 25) { playingNow() }
        Thread.sleep(2000)
        var position = live(); var at = now()
        check(position >= 0) { "Step 6: no live playback position" }
        fun verify(tag: String) {
            val pos = live(); val t = now()
            val elapsed = t - at
            val moved = pos - position
            check(playingNow()) { "$tag: playback is not playing (book ${PlaybackService.playingBook()}, playing ${PlaybackService.playing()})" }
            val low = (elapsed * speed * 0.5).toLong(); val high = (elapsed * speed).toLong() + 2000
            check(moved in low..high) { "$tag: the position moved $moved ms in $elapsed ms at speed $speed (allowed $low..$high): it stopped, restarted or jumped" }
            position = pos; at = t
        }
        rotate(true, "Step 6 (landscape)")
        sameInstance(reader, "Step 6 (landscape)")
        Thread.sleep(2000)
        verify("Step 6 (landscape)")
        rotate(false, "Step 6 (back to portrait)")
        Thread.sleep(2000)
        verify("Step 6 (back to portrait)")
        check(main { act.open("player:${book.id}") }) { "Step 6: the player route could not be opened" }
        waitFor("Step 6: the player did not show (route '${route()}')", 10) { route() == "player:${book.id}" }
        Thread.sleep(1500)
        verify("Step 6 (player opened)")
        val player = act
        rotate(true, "Step 6 (player, landscape)")
        sameInstance(player, "Step 6 (player, landscape)")
        check(route() == "player:${book.id}") { "Step 6 (player, landscape): the route is '${route()}'" }
        Thread.sleep(2000)
        verify("Step 6 (player, landscape)")
        rotate(false, "Step 6 (player, back to portrait)")
        sameInstance(player, "Step 6 (player, back to portrait)")
        check(route() == "player:${book.id}") { "Step 6 (player, back to portrait): the route is '${route()}'" }
        Thread.sleep(2000)
        verify("Step 6 (player, back to portrait)")
        pause()
        report("Playback: kept playing at speed $speed through rotations in the reader and in the player; paused")
    }

    private fun fontScale(original: String, restored: () -> Unit) {
        // A screen with the bottom bar and the top bar.
        main { act.open("library") }
        waitFor("Step 7: the library did not show", 10) { route() == "library" }
        clickDescription("Home")
        Thread.sleep(800)
        val route0 = route()
        val old = act
        shell("settings put system font_scale 1.5")
        val big = waitNewInstance(old, "Step 7 (font scale 1.5)")
        waitFor("Step 7: after the font size change the route is '${route()}', expected $route0", 10) { route() == route0 }
        bottomBar("Step 7 (1.5, portrait)")
        topIcons("Step 7 (1.5, portrait)", listOf("Journal", "Settings"))
        rotate(true, "Step 7 (1.5, landscape)")
        sameInstance(big, "Step 7 (1.5, landscape)")
        bottomBar("Step 7 (1.5, landscape)")
        topIcons("Step 7 (1.5, landscape)", listOf("Journal", "Settings"))
        rotate(false, "Step 7 (1.5, back to portrait)")
        sameInstance(big, "Step 7 (1.5, back to portrait)")
        bottomBar("Step 7 (1.5, back to portrait)")
        topIcons("Step 7 (1.5, back to portrait)", listOf("Journal", "Settings"))
        restoreScale(original)
        restored()
        waitNewInstance(big, "Step 7 (font size put back)")
        report("Font scale 1.5: bottom-bar labels on one line and Journal and Settings inside the width, in both orientations; the font size is back")
    }

    private fun comics() {
        if (!main { act.comicScreens.enabled }) { notes.add("Step 8 skipped: this install's server has no comics"); return }
        main { act.open("comics") }
        waitFor("Step 8: the Comics screen did not show (route '${route()}')", 15) { route() == "comics" }
        Thread.sleep(1000)
        val first = act
        rotate(true, "Step 8 (landscape)")
        val second = waitNewInstance(first, "Step 8 (landscape)", 15)
        check(second !== first) { "Step 8 (landscape): expected a new activity instance (the comic screens are recreated)" }
        waitFor("Step 8 (landscape): the route is '${route()}', expected comics", 10) { route() == "comics" }
        rotate(false, "Step 8 (back to portrait)")
        val third = waitNewInstance(second, "Step 8 (back to portrait)", 15)
        check(third !== second) { "Step 8 (back to portrait): expected a new activity instance" }
        waitFor("Step 8 (back to portrait): the route is '${route()}', expected comics", 10) { route() == "comics" }
        main { act.open("library") }
        report("Comics: each rotation made a new activity instance and the route stayed comics")
    }
}
