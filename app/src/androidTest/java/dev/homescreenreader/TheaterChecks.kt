package dev.homescreenreader

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Exercises the actual Theater routes without an account or playback history on a real server. */
class TheaterChecks(private val runner: Instrumentation, private val report: (String) -> Unit) {
    @Volatile private var started = false
    private val movie = """{"id":"film","kind":"movie","title":"Feature film","year":1995}"""
    private val episode = """{"id":"ep","kind":"episode","showTitle":"Series name","title":"Pilot","subtitle":"S1 E1 · Pilot"}"""

    private fun response(path: String): String = when (path.substringBefore('?')) {
        "/api/video" -> """{"enabled":true,"backend":"folder","libraries":[]}"""
        "/api/video/home" -> {
            val card = if (started) """{"id":"film","kind":"movie","title":"Feature film","percent":25,"updated":2}""" else "null"
            """{"continueMovie":$card,"recentlyAdded":[$episode,$movie],"collectionCount":3}"""
        }
        "/api/video/movies" -> """{"items":[$movie],"total":1,"offset":0,"limit":120}"""
        "/api/video/items/film" -> """{"id":"film","kind":"movie","title":"Feature film","summary":"Film synopsis","versions":[{"id":"v","label":"1080p"}]}"""
        else -> "{}"
    }

    fun run() {
        val ctx = runner.targetContext
        val state = ReadingState(ctx)
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true, name = "theater-test-fixture") {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        val request = input.readLine() ?: return@use
                        while (!input.readLine().isNullOrEmpty()) { /* consume HTTP headers */ }
                        val path = request.substringAfter(' ').substringBefore(' ')
                        val body = response(path).toByteArray()
                        val status = if (path == "/api/me/appearance") "404 Not Found" else "200 OK"
                        val out = it.getOutputStream()
                        out.write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                        out.write(body)
                    }
                }
            }
            state.serverUrl = "http://127.0.0.1:${server.localPort}"
            val originalMode = state.appTheme
            try {
                for (mode in listOf("light", "dark", "system")) {
                    state.appTheme = mode
                    state.serverToken = ""
                    runner.runOnMainSync { ReaderApplication.applyTheme(mode) }
                    val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val activity = runner.startActivitySync(intent) as MainActivity
                    try {
                        state.serverToken = "fixture"
                        activity.videoScreens.store.refresh(state)
                        for (theme in ReadingState.UI_THEMES) {
                            runner.runOnMainSync {
                                state.uiTheme = theme
                                activity.refreshUi()
                                check(activity.ui.style == theme)
                                if (mode != "system") check(activity.ui.isDark == (mode == "dark"))
                            }
                            started = false
                            val browse = screen(activity, "watchHome", "Series name")
                            check(browse.indexOf("Series name") < browse.indexOf("This week") && "Continue watching" !in browse)
                            checkSwitch(activity, toTheater = false)
                            checkSwitch(activity, toTheater = true)
                            started = true
                            val resume = screen(activity, "watchHome", "Continue watching")
                            check(resume.indexOf("Continue watching") < resume.indexOf("Recently added"))
                            // The poster shows the episode number and exposes the full caption to TalkBack.
                            val recent = screen(activity, "watchRecent", "S1 E1")
                            check("Series name" in recent && "S1 E1 · Pilot" in recent)
                            check("Filters" in screen(activity, "watchMovies", "Feature film"))
                            val details = screen(activity, "watchDetail:film", "Mark watched")
                            check(details.indexOf("Play") in 0 until details.indexOf("Film synopsis"))
                            check(details.indexOf("Film synopsis") < details.indexOf("Mark watched"))
                            report("$theme / $mode: browse, resume, recent titles, grid and details")
                        }
                    } finally {
                        runner.runOnMainSync { activity.finish() }
                        runner.waitForIdleSync()
                    }
                }
            } finally {
                runner.runOnMainSync { ReaderApplication.applyTheme(originalMode) }
            }
        }
    }

    private fun checkSwitch(activity: MainActivity, toTheater: Boolean) {
        val settled = CountDownLatch(1)
        var moved = false
        val target = if (toTheater) 1f else 0f
        val animate = android.animation.ValueAnimator.areAnimatorsEnabled()
        runner.runOnMainSync {
            val root = activity.window.decorView
            fun tab(theater: Boolean): View {
                val matches = ArrayList<View>()
                val name = if (theater) "Theater" else "Library"
                root.findViewsWithText(matches, "Switch to $name mode", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                return matches.single()
            }
            val button = tab(toTheater)
            check(!button.isSelected && button.performClick())
            val selected = tab(toTheater)
            check(selected.isSelected)
            val switch = selected.parent as LibraryModeSwitch
            check(switch.background == null && selected.background == null) { "Mode tabs should only have an underline" }
            check(switch.position == if (animate) 1f - target else target)
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (switch.position > 0f && switch.position < 1f) moved = true
                    if (switch.position == target) {
                        root.viewTreeObserver.removeOnPreDrawListener(this)
                        settled.countDown()
                    }
                    return true
                }
            })
        }
        check(settled.await(5, TimeUnit.SECONDS)) { "Mode switch did not settle at $target" }
        check(!animate || moved) { "Mode switch jumped to $target" }
    }

    private fun screen(activity: MainActivity, route: String, expected: String): List<String> {
        runner.runOnMainSync { activity.open(route) }
        val deadline = SystemClock.elapsedRealtime() + 8000
        var labels = emptyList<String>()
        while (SystemClock.elapsedRealtime() < deadline) {
            runner.runOnMainSync {
                labels = buildList {
                    fun visit(view: View) {
                        if (view.visibility != View.VISIBLE) return
                        if (view is TextView) add(view.text.toString())
                        if (view.tag == "poster-meta" || view is android.widget.ImageButton) {
                            view.contentDescription?.let { add(it.toString()) }
                        }
                        if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
                    }
                    visit(activity.window.decorView)
                }
            }
            if (expected in labels) return labels
            SystemClock.sleep(60)
        }
        error("$route did not show '$expected': $labels")
    }
}
