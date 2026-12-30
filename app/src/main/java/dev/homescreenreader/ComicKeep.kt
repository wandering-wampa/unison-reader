package dev.homescreenreader

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Comic issues kept on this phone, so they read with no connection. Process-wide: a download goes on in its own worker when the
 * screen that asked for it is left or the activity is recreated, and the screens only listen ([listen]).
 *
 * Layout: `filesDir/comics/issues/<issueId>/` holds `meta.json`, `cover.jpg` and `pages/<n>` (page `n` from 0, the file as the
 * server sent it, no extension). The download is one zip read as it arrives and written entry by entry into `<issueId>.part/`,
 * renamed to `<issueId>/` only when every page came; a failure or a cancel deletes the `.part` folder, and leftovers of a
 * process that died are removed when the store is first used after a start ([start]).
 *
 * What is kept is not personal (it is the server's library), so sign-out and a change of account or server leave it where it is,
 * as they leave downloaded audiobooks; [cancelAll] stops what is queued or running. Kept issues are listed in Settings, where each
 * can be removed. Sizes drawn in lists come from the metas held in memory; nothing here walks a folder on the main thread.
 *
 * Threads: [state], [listen] listeners and every read accessor are quick and for the main thread (or any); downloads and deletions
 * run on two daemon workers. A kept issue being read when it is removed loses its page files: [ComicPageSource.file] then throws
 * IOException.
 */
object ComicKeep {
    /** One kept issue as `meta.json` holds it: enough to open and describe it with no answer from the server. `bytes` is the size of its files. */
    class Meta(
        val issue: String, val series: String, val seriesName: String, val numberLabel: String, val numbered: Boolean, val title: String,
        val pages: Int, val direction: String, val bytes: Long, val kept: Long,
    ) {
        /** "#14", or the label as it is when the issue is not numbered, or blank. */
        val no: String get() = ComicShelfRules.issueLabel(numberLabel, numbered)
        /** "#14 The Innocents"; the number alone when there is no title. */
        val text: String get() = listOf(no, title.takeIf { it.isNotBlank() && !it.equals(no, true) }.orEmpty()).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Issue" }

        internal fun json() = JSONObject().put("issue", issue).put("series", series).put("seriesName", seriesName).put("numberLabel", numberLabel)
            .put("numbered", numbered).put("title", title).put("pages", pages).put("direction", direction).put("bytes", bytes).put("kept", kept)
    }

    /** What is going on for an issue that is not kept (yet): queued, running with a percent, or failed with a one-line reason. */
    sealed class State {
        object Waiting : State()
        class Running(val percent: Int) : State()
        class Failed(val reason: String) : State()
    }

    /** Called on the main thread when anything kept or any state changed; read what you draw again. */
    fun interface Listener { fun changed() }

    private const val MARGIN = 64L shl 20
    private const val PANELS_LIMIT = 8 shl 20
    private val started = AtomicBoolean(false)
    @Volatile private var app: Context? = null
    @Volatile private var loaded = false
    private val loadedLatch = CountDownLatch(1)
    private val index = ConcurrentHashMap<String, Meta>()
    private val states = ConcurrentHashMap<String, State>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val fsLock = Any()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "comic-keep").apply { isDaemon = true } }
    private val cleaner = Executors.newSingleThreadExecutor { r -> Thread(r, "comic-clean").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<WeakReference<Listener>>()
    private val posting = AtomicBoolean(false)

    // ---- Setup and listening

    /** Makes the store ready (idempotent, quick): reads the metas of what is kept and clears leftovers, on a worker. Call from anything that draws comics. */
    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        app = context.applicationContext
        cleaner.execute {
            try { load() } finally { loaded = true; loadedLatch.countDown(); changed() }
        }
    }

    /**
     * Listens for changes, on the main thread. Only a weak reference is held, so a screen that is gone is never kept alive by this
     * object: the caller keeps the returned listener for as long as it wants to hear (a field of the screen), and may [unlisten] earlier.
     */
    fun listen(listener: Listener): Listener { listeners.add(WeakReference(listener)); return listener }
    fun unlisten(listener: Listener) { listeners.removeAll { it.get() == null || it.get() === listener } }

    private fun changed() {
        if (!posting.compareAndSet(false, true)) return
        main.post {
            posting.set(false)
            listeners.removeAll { it.get() == null }
            for (ref in listeners) ref.get()?.changed()
        }
    }

    // ---- What is kept

    private fun safe(id: String) = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
    private fun root() = File(app!!.filesDir, "comics/issues")
    private fun dir(safeId: String) = File(root(), safeId)

    fun isKept(issueId: String): Boolean = index.containsKey(safe(issueId))

    /** Bytes the kept issue takes (from its meta), 0 when it is not kept. */
    fun keptBytes(issueId: String): Long = index[safe(issueId)]?.bytes ?: 0L

    /** Every kept issue, by series name then number then name. */
    fun kept(): List<Meta> = index.values.sortedWith(compareBy<Meta, String>(String.CASE_INSENSITIVE_ORDER) { it.seriesName }.thenBy { it.series }.thenBy { it.numberLabel.toDoubleOrNull() ?: Double.MAX_VALUE }.thenBy { it.numberLabel }.thenBy { it.issue })

    /**
     * What the reader needs of a kept issue with no answer from the server: page count, direction, names. Null when it is not kept.
     * Quick; right after a cold start it waits (at most 1.5 s) for the metas to be read.
     */
    fun meta(issueId: String): Meta? {
        if (!loaded && started.get()) loadedLatch.await(1500, TimeUnit.MILLISECONDS)
        return index[safe(issueId)]
    }

    /** What is going on for this issue (see [State]); null when nothing is, which includes being kept already. */
    fun state(issueId: String): State? = states[safe(issueId)]

    /** The kept pages as a page source, or null when the issue is not kept. `file(n)` throws IOException for a page that is missing. */
    fun source(context: Context, issueId: String): ComicPageSource? {
        start(context)
        val m = meta(issueId) ?: return null
        val pages = File(dir(safe(issueId)), "pages")
        return object : ComicPageSource {
            override val count: Int = m.pages
            override fun file(n: Int): File {
                if (n !in 0 until count) throw IOException("No page $n")
                return File(pages, n.toString()).takeIf { it.isFile } ?: throw IOException("Page $n of a kept issue is missing")
            }
        }
    }

    /** The kept `panels.json` of an issue (the server's panels answer, saved with the download), or null when the issue is not kept. The file may not be there. */
    fun panelsFile(issueId: String): File? = if (isKept(issueId)) File(dir(safe(issueId)), "panels.json") else null

    /** Keeps [text] (a complete panels answer) as the kept issue's `panels.json`; false when the issue is not kept or the file could not be written. */
    fun savePanels(issueId: String, text: String): Boolean {
        val f = panelsFile(issueId) ?: return false
        val tmp = File(f.path + ".part")
        return try {
            tmp.writeText(text)
            (tmp.renameTo(f) || (f.delete() && tmp.renameTo(f))).also { if (!it) tmp.delete() }
        } catch (_: Exception) { tmp.delete(); false }
    }

    /** The kept cover of an issue, or null when none (a file read is not done here). */
    fun coverFile(issueId: String): File? = if (isKept(issueId)) File(dir(safe(issueId)), "cover.jpg") else null

    // ---- Keeping, cancelling, removing

    private class Job(val id: String, val issue: ServerClient.ComicIssueRow, val series: ServerClient.ComicSeriesRow) : Runnable {
        @Volatile var cancelled = false
        @Volatile var abort: (() -> Unit)? = null
        override fun run() = download(this)
    }

    private class Stopped : RuntimeException(null, null, false, false)
    private class Refused(message: String) : RuntimeException(message, null, false, false)

    /**
     * Queues keeping an issue on this phone (one download at a time, the others wait). False when it cannot be done: not ready, no
     * pages, already kept or already queued. A failed attempt may be asked for again.
     */
    fun keep(context: Context, issue: ServerClient.ComicIssueRow, series: ServerClient.ComicSeriesRow): Boolean {
        start(context)
        val id = safe(issue.id)
        if (id.isEmpty() || issue.status != "ready" || issue.pages <= 0 || index.containsKey(id)) return false
        val job = Job(id, issue, series)
        if (jobs.putIfAbsent(id, job) != null) return false
        states[id] = State.Waiting
        changed()
        worker.execute(job)
        return true
    }

    /** Stops a queued or running download and deletes what it had written. */
    fun cancel(issueId: String) {
        val id = safe(issueId)
        val job = jobs.remove(id) ?: return
        synchronized(job) { job.cancelled = true }
        job.abort?.invoke()
        states.remove(id)
        changed()
    }

    /** Stops what is queued or running (sign-out, another account). Kept issues stay. */
    fun cancelAll() { for (id in jobs.keys.toList()) cancel(id) }

    /** Removes a kept issue from this phone (and cancels its download if one is going). Its place is not touched. */
    fun remove(issueId: String) {
        val id = safe(issueId)
        cancel(id)
        states.remove(id)
        if (index.remove(id) == null) { changed(); return }
        changed()
        cleaner.execute { discard(dir(id)) }
    }

    /** Removes every kept issue. */
    fun removeAll() { for (id in index.keys.toList()) remove(id) }

    /** Takes a folder out of the way at once (a rename) and deletes it. */
    private fun discard(folder: File) {
        val gone = synchronized(fsLock) {
            if (!folder.exists()) return
            File(folder.parentFile, folder.name + ".gone-" + System.nanoTime()).takeIf { folder.renameTo(it) } ?: folder
        }
        gone.deleteRecursively()
    }

    private fun load() {
        val folders = root().listFiles().orEmpty()
        for (f in folders) {
            if (f.name.endsWith(".part") || f.name.contains(".gone-")) { f.deleteRecursively(); continue }
            val meta = runCatching { parse(File(f, "meta.json").readText()) }.getOrNull()
            if (meta == null || safe(meta.issue) != f.name || !File(f, "pages").isDirectory) { f.deleteRecursively(); continue }
            index[f.name] = meta
        }
    }

    private fun parse(text: String): Meta = JSONObject(text).let {
        Meta(it.getString("issue"), it.optString("series"), it.optString("seriesName"), it.optString("numberLabel"), it.optBoolean("numbered"), it.optString("title"),
            it.getInt("pages"), it.optString("direction", "ltr").ifBlank { "ltr" }, it.optLong("bytes"), it.optLong("kept"))
    }

    // ---- The download

    /** Counts the bytes that came off the network, whatever the zip does with them. */
    private class Counting(input: InputStream, val onBytes: (Long) -> Unit) : FilterInputStream(input) {
        var total = 0L
        override fun read(): Int = super.read().also { if (it >= 0) { total++; onBytes(total) } }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) { total += it; onBytes(total) } }
    }

    private fun current(job: Job) = jobs[job.id] === job

    private fun setState(job: Job, s: State) { synchronized(job) { if (job.cancelled || !current(job)) return; states[job.id] = s }; changed() }

    private fun download(job: Job) {
        val context = app ?: return
        val id = job.id
        val part = File(root(), "$id.part")
        try {
            // Removals asked for before this download began have finished by now (and the first read of the metas).
            cleaner.submit(Runnable {}).get()
            synchronized(job) { if (job.cancelled || !current(job)) throw Stopped() }
            setState(job, State.Running(0))
            val client = Server.client(ReadingState(context)) ?: throw Refused("Not connected to a server")
            val size = job.issue.size
            val free = context.filesDir.usableSpace
            if (free < size + MARGIN) throw Refused("Not enough space on this phone")
            part.deleteRecursively()
            val pages = File(part, "pages").also { check(it.mkdirs()) { "Could not make a folder to keep it in" } }
            var written = 0L
            var shown = 0
            var panelsText: String? = null
            client.streamComicIssue(job.issue.id, { cancel -> job.abort = cancel; if (job.cancelled) cancel() }, panels = true) { input ->
                val counted = Counting(input) { got ->
                    val percent = if (size > 0) (got * 100 / size).toInt().coerceIn(0, 99) else 0
                    if (percent != shown) { shown = percent; setState(job, State.Running(percent)) }
                }
                val zip = ZipInputStream(counted)
                val buf = ByteArray(1 shl 16)
                var next = 0
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    // The last entry of a download that asked for panels: the server's panels answer. An older server sends none.
                    if (entry.name == "panels.json") {
                        val bytes = java.io.ByteArrayOutputStream().use { out ->
                            val chunk = ByteArray(8192)
                            while (out.size() <= PANELS_LIMIT) {
                                val n = zip.read(chunk, 0, minOf(chunk.size, PANELS_LIMIT + 1 - out.size()))
                                if (n < 0) break
                                out.write(chunk, 0, n)
                            }
                            out.toByteArray()
                        }
                        if (bytes.size <= PANELS_LIMIT) panelsText = bytes.toString(Charsets.UTF_8)
                        continue
                    }
                    // The entry name is only read for its leading digits: the page number, which must be the next one in order.
                    val number = entry.name.takeWhile { it in '0'..'9' }.toIntOrNull()
                    if (number == null || number != next || next >= job.issue.pages) throw IOException("The archive is not the issue's pages in order")
                    File(pages, next.toString()).outputStream().use { out ->
                        while (true) {
                            if (job.cancelled) throw Stopped()
                            val n = zip.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); written += n
                            if (written > free - MARGIN / 2) throw Refused("Not enough space on this phone")
                        }
                    }
                    next++
                }
                if (next != job.issue.pages) throw IOException("The download was incomplete")
            }
            synchronized(job) { if (job.cancelled) throw Stopped() }
            // Panels: kept only when the answer reads and is complete; the issue is kept without them otherwise (they come later, see ComicPanelTopUp).
            panelsText?.let { t -> if (runCatching { ComicPanelRules.parse(t).complete }.getOrDefault(false)) File(part, "panels.json").writeText(t) }
            // The cover: the one already fetched for the screens, else fetched now; the issue is kept without it if that fails.
            val cover = File(part, "cover.jpg")
            val cached = Comics.of(context).coverFile(id)
            if (cached.isFile && cached.length() > 0) runCatching { cached.copyTo(cover, overwrite = true) }
            else runCatching { client.downloadComicCover(id, cover) }
            if (cover.length() == 0L) cover.delete()
            File(cover.path + ".part").delete()
            val bytes = part.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val meta = Meta(job.issue.id, job.series.id, job.series.name, job.issue.numberLabel, job.issue.number != null, job.issue.title, job.issue.pages,
                job.series.direction.ifBlank { "ltr" }, bytes, System.currentTimeMillis())
            File(part, "meta.json").writeText(meta.json().toString())
            synchronized(job) {
                if (job.cancelled) throw Stopped()
                synchronized(fsLock) {
                    val final = dir(id)
                    if (final.exists()) final.deleteRecursively()
                    check(part.renameTo(final)) { "Could not place the kept issue" }
                }
                index[id] = meta
                jobs.remove(id, job); states.remove(id)
            }
            changed()
        } catch (e: Throwable) {
            part.deleteRecursively()
            val stopped = job.cancelled || e is Stopped
            synchronized(job) {
                if (current(job)) {
                    jobs.remove(job.id, job)
                    if (stopped) states.remove(job.id) else states[job.id] = State.Failed(reason(e))
                }
            }
            changed()
        }
    }

    /** One line a person can read for a failed download. */
    private fun reason(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            e is Refused -> m
            "No space left" in m || "ENOSPC" in m -> "Not enough space on this phone"
            e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException -> "Could not reach your server"
            e is ServerRefusal && e.status == 401 -> "Your sign-in has expired"
            e is ServerRefusal && e.status == 404 -> "The server does not have this issue any more"
            e is ServerRefusal -> "Server answered ${e.status}"
            e is IOException && m.isBlank() -> "The connection was lost"
            else -> m.take(80).ifBlank { "Could not keep it" }
        }
    }

    // ---- Words for the screens

    /** "45 MB": no decimals from 10 MB up, one below. */
    fun mb(bytes: Long): String {
        val m = bytes / 1048576.0
        return if (m >= 10) "${Math.round(m)} MB" else "%.1f MB".format(m.coerceAtLeast(0.1))
    }
}
