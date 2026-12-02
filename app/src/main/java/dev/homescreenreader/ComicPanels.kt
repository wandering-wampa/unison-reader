package dev.homescreenreader

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.homescreenreader.ComicPanelRules.Panels
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * What the phone knows of the panels of comic issues (the server's rectangles for each page, see [ComicPanelRules]): in memory
 * for this run, in a cache file beside the cached pages for an issue read online, and in `panels.json` in the folder of a kept
 * issue. Nothing here is personal; it is the server's library data.
 */
internal object ComicPanelStore {
    private val memory = ConcurrentHashMap<String, Panels>()
    private fun safe(id: String) = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }

    private fun cacheFile(context: Context, issue: String) = File(context.cacheDir, "comic-pages/" + safe(issue) + "/panels.json")

    private fun read(f: File?): Panels? = f?.takeIf { it.isFile && it.length() > 0 }?.let { runCatching { ComicPanelRules.parse(it.readText()) }.getOrNull() }

    /** What is known now: memory, else the kept `panels.json`, else the cache file (a disk read: not for the main thread). Null when nothing is. */
    fun load(context: Context, issue: String): Panels? {
        memory[safe(issue)]?.let { return it }
        val p = read(ComicKeep.panelsFile(issue)) ?: read(cacheFile(context, issue)) ?: return null
        memory[safe(issue)] = p
        return p
    }

    /** What memory holds (quick, for the main thread). */
    fun peek(issue: String): Panels? = memory[safe(issue)]

    /** Takes an answer: memory, and for a complete one the files too (the kept issue's `panels.json`, else the cache file). */
    fun put(context: Context, issue: String, text: String, p: Panels) {
        val key = safe(issue)
        val old = memory[key]
        // An incomplete answer never replaces a complete one of the same detector run.
        if (old != null && old.complete && !p.complete && old.version == p.version && old.stamp == p.stamp) return
        memory[key] = p
        if (!p.complete || !p.enabled) return
        if (ComicKeep.isKept(issue)) { ComicKeep.savePanels(issue, text); return }
        val f = cacheFile(context, issue)
        runCatching {
            f.parentFile?.mkdirs()
            if (f.isFile && f.readText() == text) return
            val tmp = File(f.path + ".part")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }
}

/**
 * The asking for one open reader. Online: once when the issue opens (with the page it opens on), then, while the answer is not
 * complete and the reader is in front, again after 1, 1, 1, 2, 3, 5 seconds and every 10 after, with the page on screen; it stops
 * at a complete answer or when the server has panels off. A complete answer is kept ([ComicPanelStore.put]) and what was kept is
 * delivered first, at once, while one request checks it. Answers are handed to [onData] on the main thread; the reader decides
 * what to do with them (it never moves the picture for them).
 */
internal class ComicPanelFeed(private val context: Context, private val issue: String, private val client: ServerClient?, private val page: () -> Int, private val onData: (Panels) -> Unit, private val onFirst: () -> Unit = {}) {
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var front = true
    private var due = false
    private var asking = false
    private var tries = 0
    private var failures = 0
    private var finished = false
    private var firstSaid = false

    /** The first word on what is known: said once, after the kept or cached answer, else after the first answer (or failure) from the server, else at once when nothing can be asked. */
    private fun first() { if (!firstSaid) { firstSaid = true; onFirst() } }

    /** Reads what is kept (off the main thread), delivers it, then asks the server once for the page the reader opens on. */
    fun start(from: Int) {
        kotlin.concurrent.thread(isDaemon = true) {
            val local = ComicPanelStore.load(context, issue)
            handler.post {
                if (closed) return@post
                local?.let(onData)
                if (local != null || client == null) first()
                ask(from)
            }
        }
    }

    fun close() { closed = true; handler.removeCallbacksAndMessages(null) }

    /** The reader is not in front: no asking until it is. */
    fun pause() { front = false }

    fun resume() {
        if (closed || front) return
        front = true
        if (due) { due = false; ask(page()) }
    }

    private fun ask(from: Int) {
        val c = client
        if (c == null || closed || asking || finished) return
        asking = true
        kotlin.concurrent.thread(isDaemon = true) {
            var gone = false
            val text = try { c.comicPanelsJson(issue, from) } catch (e: Exception) { gone = e.message.orEmpty().startsWith("Server answered 404"); null }
            val p = text?.let { runCatching { ComicPanelRules.parse(it) }.getOrNull() }
            if (p != null && text != null) ComicPanelStore.put(context, issue, text, p)
            handler.post {
                asking = false
                if (closed) return@post
                if (p != null) { failures = 0; ComicPanelStore.peek(issue)?.let(onData) }
                else { failures++; if (gone || failures >= 3) finished = true }
                first()
                if (p != null && (p.complete || !p.enabled)) finished = true
                if (!finished) schedule()
            }
        }
    }

    private fun schedule() {
        val wait = intArrayOf(1, 1, 1, 2, 3, 5).getOrElse(tries) { 10 } * 1000L
        tries++
        handler.postDelayed({
            if (closed || finished) return@postDelayed
            if (front) ask(page()) else due = true
        }, wait)
    }
}

/**
 * Kept issues whose `panels.json` is missing or from an older detector get it when the server can be reached: a few per refresh
 * of the comics data, one request each, no timer. The request itself moves the issue to the front of the server's queue, so the
 * next refresh finds it complete.
 */
internal object ComicPanelTopUp {
    private const val PER_REFRESH = 3

    /** Blocking. */
    fun run(client: ServerClient) {
        if (ComicKeep.kept().isEmpty()) return
        val overview = runCatching { JSONObject(client.comicPanelsOverviewJson()) }.getOrNull() ?: return
        if (!overview.optBoolean("enabled")) return
        val version = overview.optInt("version")
        var asked = 0
        for (m in ComicKeep.kept()) {
            if (asked >= PER_REFRESH) break
            val f = ComicKeep.panelsFile(m.issue) ?: continue
            val have = f.takeIf { it.isFile }?.let { runCatching { ComicPanelRules.parse(it.readText()) }.getOrNull() }
            if (have != null && have.complete && have.version >= version) continue
            asked++
            val text = runCatching { client.comicPanelsJson(m.issue, 0) }.getOrNull() ?: continue
            val p = runCatching { ComicPanelRules.parse(text) }.getOrNull() ?: continue
            if (p.complete && p.enabled) ComicKeep.savePanels(m.issue, text)
        }
    }
}
