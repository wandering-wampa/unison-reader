package dev.unison.server

import java.io.File
import java.nio.file.Files
import org.slf4j.LoggerFactory

/** Everything the comics feature is made of, built once at start when a comics folder is set. */
class ComicLibrary(val config: Config, val comics: Comics, val archives: ComicArchives, val scanner: ComicScanner, val covers: ComicCovers, val panels: ComicPanels) {
    companion object {
        fun open(config: Config, catalog: Catalog): ComicLibrary {
            val comics = Comics(catalog.connection)
            val bsdtar = Bsdtar.find()
            LoggerFactory.getLogger("Comics").info("Comics: bsdtar ${if (bsdtar != null) "found (${bsdtar.command})" else "not found, RAR5 files cannot be read"}")
            val megabytes = System.getenv("UNISON_COMIC_CACHE_MB")?.toLongOrNull()?.takeIf { it > 0 } ?: 2048L
            val cache = ComicCache(File(config.data, "comic-cache").apply { mkdirs() }, megabytes shl 20, bsdtar)
            val archives = ComicArchives(cache, bsdtar)
            val covers = ComicCovers(File(config.data, "comic-covers").apply { mkdirs() }, archives)
            val scanner = ComicScanner(config.comics!!, comics, catalog, archives, covers)
            val mode = PanelMode.parse(System.getenv("UNISON_COMIC_PANELS"))
            val hybrid = if (mode == PanelMode.OFF) null else HybridPanelDetector.open(File(config.data, "models/" + HybridPanelDetector.FILE))
            val panels = ComicPanels(catalog.connection, comics, archives, mode,
                detect = if (hybrid != null) hybrid::detect else PanelDetector::detect,
                version = if (hybrid != null) HybridPanelDetector.VERSION else PanelDetector.VERSION,
                scanning = { scanner.scanning })
            scanner.panels = panels
            panels.start()
            return ComicLibrary(config, comics, archives, scanner, covers, panels)
        }
    }
}

/**
 * Reads the comics folder and keeps the comics tables in step with it. The folder is read-only to the server: nothing is written inside it.
 * A file is opened only when its size or time changed (or it moved); an archive that cannot be read is kept with its reason and tried
 * again when the file changes. The guard is the books' own: an unreadable or unexpectedly empty folder changes nothing, and a pass that would
 * hide many issues at once is held back until an admin accepts it.
 */
class ComicScanner(
    private val root: File, private val comics: Comics, private val catalog: Catalog, private val archives: ComicArchives, private val covers: ComicCovers,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger("Comics")

    /** One comic file with where it sits: the series folder it belongs to, the publisher above it (or ""), and the group path below the series ("" for the main run). */
    class Found(val file: File, val seriesFolder: String, val seriesDir: String, val publisher: String, val grp: String)

    @Volatile var unreadable = false; private set
    @Volatile var emptied = false; private set
    @Volatile var partial: String? = null; private set
    @Volatile var scanned = false; private set
    /** True while a pass runs: the panels' background walk waits for it. */
    @Volatile var scanning = false; private set
    /** Where an issue's panels are dropped when the issue is deleted or its file changes. */
    @Volatile var panels: ComicPanels? = null

    /** Plain words for the admin page, like the books'. */
    fun notes(): List<String> = listOfNotNull(
        if (unreadable) "The comics folder could not be read at the last check. Nothing was removed." else null,
        if (emptied) "The comics folder is empty, but the server knows comics from it. Nothing was removed." else null,
        partial,
    )
    /** The names an admin can accept (`POST /api/scan/accept-empty?library=`). */
    fun waiting(): List<String> = listOfNotNull(COMICS.takeIf { emptied }, PARTIAL.takeIf { partial != null })

    fun acceptEmpty(library: String): Boolean {
        if (library == PARTIAL) { if (partial == null) return false; catalog.setAcceptedEmpty(PARTIAL, true); return true }
        if (library != COMICS || !emptied) return false
        catalog.setAcceptedEmpty(COMICS, true)
        return true
    }

    @Synchronized
    fun scan(): Int = try { scanning = true; pass() } finally { scanning = false; scanned = true }

    private fun isGroupName(name: String) = GROUP_NAMES.matches(ComicNames.norm(name))

    private fun skipped(f: File) = f.name.startsWith(".") || f.name == "__MACOSX" || f.name == "@eaDir" || f.name == "#recycle"

    /** Every comic file under the root with its series, or null when any folder could not be listed (a half-read library is not a library). */
    internal fun discover(): List<Found>? {
        var complete = true
        fun list(d: File): List<File> = d.listFiles()?.sortedWith(Scanner.naturalOrder) ?: run { complete = false; emptyList() }
        fun files(d: File) = list(d).filter { !skipped(it) && ComicFiles.isComicFile(it) }
        fun dirs(d: File) = list(d).filter { it.isDirectory && !skipped(it) && !Files.isSymbolicLink(it.toPath()) }
        val found = ArrayList<Found>()
        fun walk(dir: File, folder: String, seriesDir: String, publisher: String, grp: String) {
            files(dir).forEach { found += Found(it, folder, seriesDir, publisher, grp) }
            dirs(dir).forEach { walk(it, folder, seriesDir, publisher, if (grp.isEmpty()) it.name else "$grp/${it.name}") }
        }
        for (f in files(root)) {
            val series = ComicNames.parse(f.name).series.ifBlank { f.nameWithoutExtension }
            found += Found(f, series, "file:" + ComicNames.norm(series), "", "")
        }
        for (d in dirs(root)) {
            if (files(d).isNotEmpty()) { walk(d, d.name, d.path, "", ""); continue }
            // No files of its own: a publisher, and each folder below it is a series; a folder below that holds the files itself when its own folder has none.
            for (c in dirs(d)) {
                if (files(c).isNotEmpty()) { walk(c, c.name, c.path, d.name, ""); continue }
                val holders = dirs(c).filter { files(it).isNotEmpty() }
                // Folders named for what they are (Extras, Collected Editions) are groups of the series above them; any other name is a series of its own.
                if (holders.isNotEmpty() && holders.all { isGroupName(it.name) }) walk(c, c.name, c.path, d.name, "")
                else for (s in holders) walk(s, s.name, s.path, d.name, "")
            }
        }
        return if (complete) found else null
    }

    private fun pass(): Int {
        var changed = 0
        unreadable = false; emptied = false; partial = null
        val readable = root.isDirectory && root.listFiles() != null
        val files = if (readable) discover() else null
        val known = comics.presentCount()
        val emptyAccepted = files != null && files.isEmpty() && known > 0 && catalog.acceptedEmpty(COMICS)
        when (Scanner.guard(catalog, COMICS, files != null, files?.size ?: 0, known)) {
            Scanner.Companion.Guard.OK -> {}
            Scanner.Companion.Guard.UNREADABLE -> { unreadable = true; log.warn("The comics folder could not be read; nothing was changed in this pass"); return 0 }
            Scanner.Companion.Guard.EMPTY -> { emptied = true; log.warn("The comics folder is empty though comics are known from it; nothing was changed in this pass"); return 0 }
        }
        files!!
        val now = clock()
        // Series ids come from the series folder's name with its year; a second folder that would take the same id adds its publisher.
        val seriesIds = HashMap<String, String>()
        val taken = HashMap<String, String>()
        for (f in files) seriesIds.getOrPut(f.seriesDir) {
            val base = Scanner.sha("comic-series|" + ComicNames.norm(f.seriesFolder))
            if (taken[base] == null || taken[base] == f.seriesDir) base.also { taken[it] = f.seriesDir }
            else Scanner.sha("comic-series|" + ComicNames.norm(f.seriesFolder) + "|" + ComicNames.norm(f.publisher + f.seriesDir)).also { taken[it] = f.seriesDir }
        }
        val seen = HashSet<String>()
        // What is stored, loaded once and without the page names: an unchanged library is compared against this and written nowhere.
        val have = comics.knownIssues().associateBy { it.id }
        val haveSeries = comics.knownSeries()
        val claimed = HashSet<String>()
        for (f in files.sortedWith { a, b -> Scanner.compareNatural(a.file.path, b.file.path) }) {
            val series = seriesIds[f.seriesDir]!!
            val (name, year) = ComicNames.splitYear(f.seriesFolder)
            if (haveSeries[series] != Triple(name, year, f.publisher)) { comics.putSeries(ComicSeries(series, name, year, f.publisher, "ltr"), now); haveSeries[series] = Triple(name, year, f.publisher) }
            val parsed = ComicNames.parse(f.file.name)
            var id = Scanner.sha("comic|$series|${f.grp}|${ComicNames.issueKey(parsed, f.file.name)}")
            // Two files with the same key in one scan: the first in name order keeps the id, the others add their own name.
            if (!claimed.add(id)) {
                id = Scanner.sha("comic|$series|${f.grp}|${ComicNames.issueKey(parsed, f.file.name)}|${ComicNames.norm(f.file.nameWithoutExtension)}")
                claimed.add(id)
            }
            seen += id
            val length = f.file.length()
            val stamp = f.file.lastModified() * 31 + length
            val old = have[id]
            val retry = old != null && old.status == "unsupported" && archives.bsdtar != null
            if (old != null && old.stamp == stamp && old.path == f.file.path && old.series == series && old.grp == f.grp && !retry) {
                if (old.size != length) comics.setSize(id, length)
                if (old.missingSince != null) { comics.relocate(id, series, f.grp, f.file.path); changed++ }
                continue
            }
            comics.putIssue(open(id, series, f, parsed, stamp, length, old?.added, now))
            if (old != null) { covers.forget(id); archives.cache.drop(id); panels?.forget(id) }
            changed++
        }
        // Issues whose files are gone are hidden first, with everything they had; only after the grace period are they deleted.
        val vanishing = have.values.filter { it.id !in seen && it.missingSince == null }
        if (!emptyAccepted && Scanner.holdBack(vanishing.size, known)) {
            if (catalog.acceptedEmpty(PARTIAL)) catalog.setAcceptedEmpty(PARTIAL, false)
            else {
                partial = "${vanishing.size} of the $known comics the server knows were not found at the last check. Nothing was hidden."
                log.warn("${vanishing.size} of $known comics were not found in this pass; nothing was hidden until an admin accepts it")
                comics.tidySeries()
                return changed
            }
        } else if (catalog.acceptedEmpty(PARTIAL)) catalog.setAcceptedEmpty(PARTIAL, false)
        for (i in have.values) if (i.id !in seen) {
            val since = i.missingSince
            if (since == null) { comics.markMissing(i.id, now); changed++ }
            else if (now - since > Scanner.MISSING_GRACE_MS) { comics.delete(i.id); covers.forget(i.id); archives.cache.drop(i.id); panels?.forget(i.id); changed++ }
        }
        comics.tidySeries()
        return changed
    }

    private fun open(id: String, series: String, f: Found, parsed: ComicNames.Parsed, stamp: Long, size: Long, added: Long?, now: Long): ComicIssue {
        fun row(kind: String, pages: List<String>, status: String, error: String, info: ComicNames.Info?): ComicIssue {
            val number = info?.number?.toDoubleOrNull() ?: parsed.number
            val label = info?.number?.let { ComicNames.label(it) } ?: parsed.label
            return ComicIssue(
                id, series, f.grp, number, if (number == null) "" else label, info?.title?.takeIf { it.isNotBlank() } ?: parsed.title, info?.summary.orEmpty(), info?.writers.orEmpty(),
                info?.year ?: 0, info?.month ?: 0, f.file.path, stamp, kind, pages.size, pages, status, error, null, if (info?.manga == true) "rtl" else "ltr", added ?: now, now, size,
            )
        }
        return try {
            val listing = archives.list(f.file)
            if (listing.pages.isEmpty()) row(listing.kind, emptyList(), "unreadable", "The archive holds no pages", listing.info)
            else row(listing.kind, listing.pages, "ready", "", listing.info)
        } catch (e: ComicArchives.Unsupported) {
            log.info("${f.file.name}: ${e.message}")
            row("rar5", emptyList(), "unsupported", e.message.orEmpty(), null)
        } catch (e: Throwable) {
            log.warn("${f.file.name} could not be read: ${e.message}")
            row(ComicFiles.kindOf(f.file) ?: "", emptyList(), "unreadable", (e.message ?: e.javaClass.simpleName).lineSequence().first().take(200), null)
        }
    }

    companion object {
        /** The names an admin's acceptance is stored under (beside "ebook" and "audiobook" in accepted_empty). */
        const val COMICS = "comics"
        const val PARTIAL = "comics-partial"
        /** Folder names (letters and digits only) that describe a part of a series rather than name one. */
        private val GROUP_NAMES = Regex("(bonus|extras?|specials?|annuals?|oneshots?|collected(editions?)?|collections?|omnibus(es)?|tpbs?|trades|tradepaperbacks|variants?(covers)?|sketchbooks?|artbooks?|art|supplements?)")
    }
}
