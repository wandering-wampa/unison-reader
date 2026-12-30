package dev.unison.server

import com.github.junrar.Archive
import io.ktor.http.ContentType
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.slf4j.LoggerFactory

/** What was found in one archive: its real container, the image entries in reading order, and its ComicInfo.xml when it has one. */
class ComicListing(val kind: String, val pages: List<String>, val info: ComicNames.Info?)

/** One page opened for sending: from a file in the cache (`file`) or as a stream whose type was read from its first bytes. */
class OpenedPage(val type: ContentType, val length: Long, val file: File?, val input: InputStream?, private val closer: Closeable?) : Closeable {
    override fun close() { runCatching { input?.close() }; runCatching { closer?.close() } }
}

/** The archive formats and how their entries are named and recognised. Everything is decided from the bytes, never from the extension. */
object ComicFiles {
    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")
    const val MAX_PAGE_BYTES = 64L shl 20
    const val MAX_INFO_BYTES = 1L shl 20

    fun isComicFile(f: File) = f.isFile && f.extension.lowercase() in ComicNames.COMIC_EXTENSIONS

    /** "zip", "rar4", "rar5", or null when the first bytes are none of them. */
    fun kindOf(file: File): String? {
        val head = ByteArray(8)
        val n = file.inputStream().use { it.read(head) }
        fun starts(vararg b: Int) = n >= b.size && b.indices.all { head[it] == b[it].toByte() }
        return when {
            starts(0x50, 0x4B, 0x03, 0x04) || starts(0x50, 0x4B, 0x05, 0x06) -> "zip"
            starts(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) -> "rar5"
            starts(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00) -> "rar4"
            else -> null
        }
    }

    /** An entry that is a picture a reader would show: an image extension, not in a dot-folder, not a dot-file, not under `__MACOSX`. */
    fun isPage(entry: String): Boolean {
        if (entry.endsWith("/")) return false
        val parts = entry.split('/')
        if (parts.any { it.startsWith(".") || it == "__MACOSX" }) return false
        return parts.last().substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
    }

    fun isInfo(entry: String) = entry.substringAfterLast('/').equals("ComicInfo.xml", true)

    /** The ComicInfo entry to read: the shortest path, unless its name starts with "-", which an external program would take for an option. */
    fun infoEntry(names: List<String>): String? = names.filter { isInfo(it) }.minByOrNull { it.length }?.takeIf { !it.startsWith("-") }

    /** bsdtar takes the names after its options as patterns (no option turns that off), so `*`, `?`, `[`, `]` and `\` in an entry name are escaped to match themselves. */
    fun literalPattern(name: String): String = buildString { for (c in name) { if (c in "*?[]\\") append('\\'); append(c) } }

    /** Case-insensitive natural order of the whole entry path: "p2.jpg" before "p10.jpg". */
    fun inReadingOrder(names: List<String>) = names.sortedWith { a, b -> Scanner.compareNatural(a, b).takeIf { it != 0 } ?: a.compareTo(b) }

    /** The type of an image from its first bytes; the extension only when they say nothing. */
    fun imageType(head: ByteArray, n: Int, name: String): ContentType {
        fun at(i: Int, text: String) = n >= i + text.length && text.indices.all { head[i + it] == text[it].code.toByte() }
        return when {
            n >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> ContentType.Image.JPEG
            n >= 4 && head[0] == 0x89.toByte() && at(1, "PNG") -> ContentType.Image.PNG
            at(0, "GIF8") -> ContentType.Image.GIF
            at(0, "RIFF") && at(8, "WEBP") -> ContentType.parse("image/webp")
            at(4, "ftyp") && (at(8, "avif") || at(8, "avis")) -> ContentType.parse("image/avif")
            else -> when (name.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg" -> ContentType.Image.JPEG; "png" -> ContentType.Image.PNG; "gif" -> ContentType.Image.GIF
                "webp" -> ContentType.parse("image/webp"); "avif" -> ContentType.parse("image/avif")
                else -> ContentType.Application.OctetStream
            }
        }
    }

    /** The entry name of page `n` in a download: four digits at least, and the extension its type gives (the entry's own extension when the bytes say nothing). */
    fun pageEntryName(n: Int, type: ContentType, entry: String): String {
        val ext = when (type.withoutParameters().toString()) {
            "image/jpeg" -> "jpg"; "image/png" -> "png"; "image/gif" -> "gif"; "image/webp" -> "webp"; "image/avif" -> "avif"
            else -> entry.substringAfterLast('.', "").lowercase().takeIf { it in IMAGE_EXTENSIONS } ?: "jpg"
        }
        return "%04d.%s".format(n, ext)
    }

    fun sniff(file: File): ContentType {
        val head = ByteArray(16)
        val n = file.inputStream().use { it.read(head).coerceAtLeast(0) }
        return imageType(head, n, "")
    }
}

/** bsdtar from libarchive: found once, and run with a time limit. */
class Bsdtar(val command: String) {
    private val log = LoggerFactory.getLogger("Comics")

    /** Runs it, returns the exit code and what it wrote to stdout (kept up to `keep` bytes; the rest is read and dropped). stderr is drained and dropped. */
    fun run(args: List<String>, keep: Long = Long.MAX_VALUE, seconds: Long = 120): Pair<Int, ByteArray> {
        val process = ProcessBuilder(listOf(command) + args).redirectErrorStream(false).start()
        process.outputStream.close()
        val out = ByteArrayOutputStream()
        val reader = Thread { runCatching { process.inputStream.use { s -> val buf = ByteArray(65536); while (true) { val n = s.read(buf); if (n < 0) break; val room = keep - out.size(); if (room > 0) out.write(buf, 0, minOf(n.toLong(), room).toInt()) } } } }.apply { isDaemon = true; start() }
        val drain = Thread { runCatching { process.errorStream.use { it.copyTo(OutputStream.nullOutputStream()) } } }.apply { isDaemon = true; start() }
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
            process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS)
            log.warn("bsdtar timed out after $seconds s on ${args.lastOrNull()}")
            throw IllegalStateException("bsdtar timed out")
        }
        reader.join(5000); drain.join(5000)
        return process.exitValue() to out.toByteArray()
    }

    companion object {
        /** `bsdtar` on the path, else a `tar` that says it is bsdtar (Windows ships one as System32\tar.exe). Null when there is none. */
        fun find(): Bsdtar? {
            val candidates = buildList {
                add("bsdtar"); add("tar")
                System.getenv("WINDIR")?.let { add(File(it, "System32\\tar.exe").path) }
            }
            for (c in candidates) {
                val said = runCatching {
                    val p = ProcessBuilder(c, "--version").redirectErrorStream(true).start()
                    p.outputStream.close()
                    val text = p.inputStream.bufferedReader().readText()
                    if (p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0) text else { p.destroyForcibly(); "" }
                }.getOrDefault("")
                if (said.contains("bsdtar", true)) return Bsdtar(c)
            }
            return null
        }
    }
}

/**
 * Pages extracted from archives that cannot be streamed one entry at a time (solid RAR, RAR5) are kept under `data/comic-cache/<issue id>/`,
 * one file per page named by its index, until the folder's total passes its limit; then the least recently used issues go first.
 */
class ComicCache(val root: File, private val maxBytes: Long, private val bsdtar: Bsdtar?, private val freeSpace: (File) -> Long = { it.usableSpace }) {
    private val log = LoggerFactory.getLogger("Comics")
    private val locks = ConcurrentHashMap<String, Any>()
    private val uses = ConcurrentHashMap<String, Int>()
    /** Open leases per issue. Changed under the issue's lock, so a folder with a reader is never deleted by [evict] or [drop]. */
    private val readers = ConcurrentHashMap<String, Int>()
    /** Issues whose drop was deferred while a reader held an active lease; deleted as soon as the last lease closes. */
    private val pendingDrops = ConcurrentHashMap.newKeySet<String>()

    fun dir(issue: String) = File(root, issue)
    fun page(issue: String, n: Int) = File(dir(issue), n.toString())
    fun isCached(issue: String) = File(dir(issue), ".done").isFile
    private fun archiveStamp(archive: File): String = "${archive.lastModified()}:${archive.length()}"
    private fun isFresh(issue: String, archive: File): Boolean {
        if (!archive.isFile) return false
        val done = File(dir(issue), ".done")
        if (!done.isFile) return false
        return runCatching { done.readText().trim() == archiveStamp(archive) }.getOrDefault(false)
    }

    /** How many times `ensure` has been called for the issue since the server started. */
    fun uses(issue: String): Int = uses[issue] ?: 0

    /** Drops the issue's folder only when `ensure` has been called exactly `expected` times, so nobody else has asked for it since. */
    fun dropIfUses(issue: String, expected: Int): Boolean = synchronized(locks.computeIfAbsent(issue) { Any() }) {
        if (uses(issue) != expected) return false
        drop(issue)
    }

    /** The folder of the issue's pages, extracting the archive first when it is not there. `names` are the pages' entry names in reading order. The folder is not marked in use: see [lease]. */
    fun ensure(issue: String, archive: File, kind: String, names: List<String>): File = unpack(issue, archive, kind, names, hold = false)

    /** A folder that is being read. Closing it (any number of times) releases the mark; while it is held the folder is never evicted. */
    class Lease(val dir: File, private val release: () -> Unit) : Closeable {
        private val released = AtomicBoolean(false)
        override fun close() { if (released.compareAndSet(false, true)) release() }
    }

    /** Like [ensure], but the folder is marked in use from inside the issue's lock until the returned lease is closed. Close it on every path. */
    fun lease(issue: String, archive: File, kind: String, names: List<String>): Lease {
        val dir = unpack(issue, archive, kind, names, hold = true)
        return Lease(dir) {
            synchronized(locks.computeIfAbsent(issue) { Any() }) {
                val remaining = (readers[issue] ?: 1) - 1
                if (remaining <= 0) {
                    readers.remove(issue)
                    if (pendingDrops.remove(issue)) dir(issue).deleteRecursively()
                } else {
                    readers[issue] = remaining
                }
            }
        }
    }

    private fun unpack(issue: String, archive: File, kind: String, names: List<String>, hold: Boolean): File {
        var unpacked = false
        val dir = synchronized(locks.computeIfAbsent(issue) { Any() }) {
            uses.merge(issue, 1, Int::plus)
            val dir = dir(issue)
            if (!archive.isFile) {
                if ((readers[issue] ?: 0) > 0) pendingDrops.add(issue)
                else dir.deleteRecursively()
                throw IllegalStateException("The comic archive is missing")
            }
            if (!isFresh(issue, archive)) {
                if ((readers[issue] ?: 0) > 0) {
                    pendingDrops.add(issue)
                    throw IllegalStateException("The comic archive changed while in use; retry shortly")
                }
                root.mkdirs()
                val needed = archive.length() * 2 + RESERVE_BYTES
                if (freeSpace(root) < needed) throw IllegalStateException("Not enough free space to unpack this comic (about ${needed shr 20} MB needed)")
                dir.deleteRecursively(); dir.mkdirs()
                val tmp = File(dir, ".tmp").apply { mkdirs() }
                try {
                    var done = false
                    if (kind == "rar4") done = runCatching { extractWithJunrar(archive, tmp, names) }.onFailure { log.info("junrar could not extract ${archive.name}: ${it.message}") }.isSuccess
                    if (!done) {
                        val tar = bsdtar ?: throw IllegalStateException(if (kind == "rar5") "RAR5 archives need bsdtar (libarchive-tools), which was not found" else "This RAR archive could not be read")
                        tmp.listFiles()?.forEach { it.deleteRecursively() }
                        extractWithBsdtar(tar, archive, tmp, names, dir)
                    }
                    File(dir, ".done").writeText(archiveStamp(archive))
                    pendingDrops.remove(issue)
                } catch (e: Throwable) { dir.deleteRecursively(); throw e }
                finally { File(dir, ".tmp").deleteRecursively() }
                unpacked = true
            }
            dir.setLastModified(System.currentTimeMillis())
            if (hold) readers.merge(issue, 1, Int::plus)
            dir
        }
        // Other issues' folders go only after this issue's lock is released: each is deleted under its own lock, and never two locks at once.
        if (unpacked) evict(except = issue)
        return dir
    }

    /** Each image entry into `<tmp>/<index>`, in the archive's own order (a solid archive must be read from the start, so every entry is decoded and only the pictures kept). */
    private fun extractWithJunrar(archive: File, tmp: File, names: List<String>) {
        val index = names.withIndex().associate { it.value to it.index }
        Archive(archive).use { a ->
            for (h in a.fileHeaders) {
                if (h.isDirectory) continue
                val i = index[h.fileName.replace('\\', '/')]
                if (i == null) { a.extractFile(h, OutputStream.nullOutputStream()); continue }
                File(tmp, i.toString()).outputStream().use { a.extractFile(h, it) }
            }
        }
        for (i in names.indices) if (!File(tmp, i.toString()).isFile) throw IllegalStateException("page $i was not extracted")
        moveUp(tmp, tmp.parentFile)
    }

    private fun extractWithBsdtar(tar: Bsdtar, archive: File, tmp: File, names: List<String>, dir: File) {
        val (code, _) = tar.run(listOf("-x", "-f", archive.path, "-C", tmp.path))
        if (code != 0) throw IllegalStateException("bsdtar could not extract the archive (exit $code)")
        val real = tmp.toPath().toRealPath()
        val found = HashMap<String, java.nio.file.Path>()
        Files.walk(tmp.toPath()).use { walk ->
            walk.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.forEach { p ->
                if (!p.toRealPath(LinkOption.NOFOLLOW_LINKS).startsWith(real)) return@forEach
                found[tmp.toPath().relativize(p).joinToString("/") { it.toString() }] = p
            }
        }
        for ((rel, i) in assignAll(names, found.keys.toList())) Files.move(found[rel]!!, File(dir, i.toString()).toPath())
    }

    private fun moveUp(tmp: File, dir: File) {
        tmp.listFiles()?.forEach { Files.move(it.toPath(), File(dir, it.name).toPath()) }
    }

    companion object {
        /** Room kept free beside twice the archive's size when unpacking. */
        const val RESERVE_BYTES = 256L shl 20

        /**
         * Which extracted file is which page: by name. When any page has no file of that name (the listing and the files disagree on how a
         * non-ASCII name is spelled) and the extracted pictures, in reading order, are exactly as many as the pages, by position instead.
         * Returns the extracted name for each page's index that has one.
         */
        fun assign(pages: List<String>, extracted: List<String>): Map<String, Int> {
            val byName = pages.withIndex().associate { it.value to it.index }
            val matched = extracted.filter { it in byName }
            if (matched.size == pages.size) return matched.associateWith { byName.getValue(it) }
            val pictures = ComicFiles.inReadingOrder(extracted.filter { ComicFiles.isPage(it) })
            return if (pictures.size == pages.size) pictures.withIndex().associate { it.value to it.index } else matched.associateWith { byName.getValue(it) }
        }

        /** [assign], but an extraction that leaves any page without a file fails: an incomplete folder is never marked done. */
        fun assignAll(pages: List<String>, extracted: List<String>): Map<String, Int> {
            val found = assign(pages, extracted)
            if (found.values.toSet().size != pages.size) throw IllegalStateException("${pages.size - found.values.toSet().size} of ${pages.size} pages were not found in the extracted files")
            return found
        }
    }

    /** Removes the issue's folder when no reader holds a lease; if leased, defers deletion until the last lease closes. */
    fun drop(issue: String): Boolean = synchronized(locks.computeIfAbsent(issue) { Any() }) {
        if ((readers[issue] ?: 0) > 0) {
            pendingDrops.add(issue)
            return@synchronized false
        }
        pendingDrops.remove(issue)
        dir(issue).deleteRecursively()
        true
    }

    /** A folder another thread is unpacking or deleting may vanish while it is walked; what is gone counts as nothing. */
    private fun size(d: File) = runCatching { d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)

    /** The least recently used issue folders go until the total fits; the one in use, and any that is being read, stays even when it alone is over. */
    private fun evict(except: String) {
        val dirs = root.listFiles { f -> f.isDirectory }?.toList().orEmpty()
        var total = dirs.sumOf { size(it) }
        for (d in dirs.filter { it.name != except }.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            synchronized(locks.computeIfAbsent(d.name) { Any() }) {
                if ((readers[d.name] ?: 0) > 0) return@synchronized
                total -= size(d); d.deleteRecursively()
            }
        }
    }
}

/** Lists archives and opens single pages from them. */
class ComicArchives(val cache: ComicCache, val bsdtar: Bsdtar?) {
    private val log = LoggerFactory.getLogger("Comics")

    class Unsupported(message: String) : Exception(message)

    fun list(file: File): ComicListing {
        val kind = ComicFiles.kindOf(file) ?: throw IllegalStateException("Not a ZIP or RAR archive")
        return when (kind) {
            "zip" -> listZip(file)
            "rar4" -> runCatching { listJunrar(file) }.getOrElse { e ->
                val tar = bsdtar ?: throw IllegalStateException("The RAR archive could not be read: ${e.message}")
                log.info("junrar could not list ${file.name} (${e.message}); using bsdtar")
                listBsdtar(tar, file, "rar4")
            }
            else -> listBsdtar(bsdtar ?: throw Unsupported("RAR5 archives need bsdtar (libarchive-tools), which was not found on this server"), file, "rar5")
        }
    }

    private fun zip(file: File): ZipFile =
        try { ZipFile(file) } catch (e: IllegalArgumentException) { ZipFile(file, charset("Cp437")) } catch (e: java.util.zip.ZipException) { ZipFile(file, charset("Cp437")) }

    private fun listZip(file: File): ComicListing = zip(file).use { z ->
        val names = z.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList()
        val infoName = names.filter { ComicFiles.isInfo(it) }.minByOrNull { it.length }
        val info = infoName?.let { n -> val e = z.getEntry(n); if (e.size in 0..ComicFiles.MAX_INFO_BYTES) z.getInputStream(e).use { it.readBytes() }.let(ComicNames::parseInfo) else null }
        ComicListing("zip", ComicFiles.inReadingOrder(names.filter { ComicFiles.isPage(it) }), info)
    }

    private fun listJunrar(file: File): ComicListing = Archive(file).use { a ->
        if (a.isEncrypted) throw IllegalStateException("The archive is password protected")
        val headers = a.fileHeaders.filter { !it.isDirectory }
        val names = headers.map { it.fileName.replace('\\', '/') }
        val infoHeader = headers.filter { ComicFiles.isInfo(it.fileName.replace('\\', '/')) }.minByOrNull { it.fileName.length }
        val info = infoHeader?.takeIf { it.fullUnpackSize in 0..ComicFiles.MAX_INFO_BYTES }?.let { h -> ByteArrayOutputStream().also { a.extractFile(h, it) }.toByteArray().let(ComicNames::parseInfo) }
        ComicListing("rar4", ComicFiles.inReadingOrder(names.filter { ComicFiles.isPage(it) }), info)
    }

    internal fun listBsdtar(tar: Bsdtar, file: File, kind: String): ComicListing {
        val (code, out) = tar.run(listOf("-t", "-f", file.path))
        if (code != 0) throw IllegalStateException("bsdtar could not list the archive (exit $code)")
        val names = String(out, Charsets.UTF_8).lines().map { it.trimEnd('\r').replace('\\', '/') }.filter { it.isNotEmpty() && !it.endsWith("/") }
        val infoName = ComicFiles.infoEntry(names)
        val info = infoName?.let { n -> tar.run(listOf("-x", "-O", "-f", file.path, ComicFiles.literalPattern(n)), keep = ComicFiles.MAX_INFO_BYTES).takeIf { it.first == 0 }?.second?.let(ComicNames::parseInfo) }
        return ComicListing(kind, ComicFiles.inReadingOrder(names.filter { ComicFiles.isPage(it) }), info)
    }

    /** Page `n` of an issue, ready to send. Throws when the archive or page cannot be read. */
    fun open(issue: ComicIssue, n: Int): OpenedPage {
        val file = File(issue.path)
        val name = issue.pageNames[n]
        when (issue.kind) {
            "zip" -> {
                val z = zip(file)
                try {
                    val e = z.getEntry(name) ?: throw IllegalStateException("The page is missing from the archive")
                    if (e.size > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
                    return streamed(z.getInputStream(e), e.size, name, z)
                } catch (t: Throwable) { z.close(); throw t }
            }
            "rar4" -> {
                val a = Archive(file)
                try {
                    if (!a.mainHeader.isSolid) {
                        val h = a.fileHeaders.firstOrNull { !it.isDirectory && it.fileName.replace('\\', '/') == name }
                        if (h != null) {
                            if (h.fullUnpackSize > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
                            return streamed(a.getInputStream(h), h.fullUnpackSize, name, a)
                        }
                    }
                } catch (t: PageTooLarge) { a.close(); throw t } catch (t: Throwable) { a.close(); log.info("junrar could not stream ${file.name}: ${t.message}") }
                a.close()
                return cached(issue, n)
            }
            else -> return cached(issue, n)
        }
    }

    /** The archive as a whole cannot be read (no room to unpack, no bsdtar, a broken file): nothing can be said about any of its pages. */
    class ArchiveFailure(message: String) : Exception(message)

    /**
     * The bytes of the pages in `order`, the archive opened once for all of them. `visit` gets the page number and its bytes, or no bytes and
     * the reason when that one page cannot be read; `stop` is asked before each page and ends the run when it says so. A page that does not
     * fit under the size cap is a page that cannot be read. Throws [ArchiveFailure] before the first page when the archive itself fails.
     */
    fun readPages(issue: ComicIssue, order: List<Int>, stop: () -> Boolean, visit: (Int, ByteArray?, String?) -> Unit) {
        val file = File(issue.path)
        fun deliver(n: Int, read: () -> ByteArray) {
            val bytes = try { read() } catch (e: PageTooLarge) { visit(n, null, e.message.orEmpty()); return } catch (e: Throwable) { visit(n, null, (e.message ?: e.javaClass.simpleName).lineSequence().first().take(200)); return }
            visit(n, bytes, null)
        }
        when (issue.kind) {
            "zip" -> {
                val z = try { zip(file) } catch (e: Throwable) { throw ArchiveFailure(e.message ?: "The archive could not be opened") }
                z.use {
                    for (n in order) {
                        if (stop()) return
                        deliver(n) {
                            val e = z.getEntry(issue.pageNames[n]) ?: throw IllegalStateException("The page is missing from the archive")
                            if (e.size > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
                            z.getInputStream(e).use { readCapped(it) }
                        }
                    }
                    return
                }
            }
            "rar4" -> {
                val a = try { Archive(file) } catch (e: Throwable) { null }
                if (a != null) {
                    var streamable = false
                    try {
                        streamable = !a.mainHeader.isSolid
                        if (streamable) {
                            val headers = HashMap<String, com.github.junrar.rarfile.FileHeader>()
                            for (h in a.fileHeaders) if (!h.isDirectory) headers.putIfAbsent(h.fileName.replace('\\', '/'), h)
                            for (n in order) {
                                if (stop()) return
                                deliver(n) {
                                    val h = headers[issue.pageNames[n]] ?: throw IllegalStateException("The page is missing from the archive")
                                    if (h.fullUnpackSize > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
                                    a.getInputStream(h).use { readCapped(it) }
                                }
                            }
                            return
                        }
                    } finally { a.close() }
                }
            }
        }
        // RAR5 and solid RAR4 go through the page cache, which unpacks the whole issue once.
        val lease = try { cache.lease(issue.id, file, issue.kind, issue.pageNames) } catch (e: Throwable) { throw ArchiveFailure((e.message ?: e.javaClass.simpleName).lineSequence().first().take(200)) }
        lease.use {
            for (n in order) {
                if (stop()) return
                deliver(n) {
                    val f = File(lease.dir, n.toString())
                    if (!f.isFile) throw IllegalStateException("The page was not found after extracting")
                    if (f.length() > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
                    f.inputStream().use { readCapped(it) }
                }
            }
        }
    }

    /**
     * The issue's pages as one stored (uncompressed) zip written to `out`, one entry per page in reading order, named by index (`0000.jpg`, `0001.webp`, ...)
     * so entry N is page N of the page route. Nothing else goes in, whatever the container. One page is held in memory at a time. The stream is
     * finished, not closed, and a failure part-way leaves it without the zip's closing directory, so the result is never a valid shorter archive.
     */
    fun repack(issue: ComicIssue, out: OutputStream, onPage: ((Int, ByteArray) -> Unit)? = null, last: ((ZipOutputStream) -> Unit)? = null) {
        val zip = ZipOutputStream(out)
        zip.setMethod(ZipOutputStream.STORED)
        // The archive is opened once for all the pages; a page that cannot be read fails the whole download.
        readPages(issue, (0 until issue.pages).toList(), { false }) { n, bytes, why ->
            if (bytes == null) throw if (why == PageTooLarge.MESSAGE) PageTooLarge() else IllegalStateException(why ?: "The page could not be read")
            val type = ComicFiles.imageType(bytes, minOf(16, bytes.size), issue.pageNames[n])
            val entry = ZipEntry(ComicFiles.pageEntryName(n, type, issue.pageNames[n]))
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong(); entry.compressedSize = bytes.size.toLong()
            entry.crc = CRC32().also { it.update(bytes) }.value
            zip.putNextEntry(entry); zip.write(bytes); zip.closeEntry()
            onPage?.invoke(n, bytes)
        }
        // A caller may add one more entry after the pages (the panels' file), before the directory is written.
        last?.invoke(zip)
        zip.finish()
    }

    private fun readCapped(input: InputStream): ByteArray {
        val bytes = input.readNBytes(ComicFiles.MAX_PAGE_BYTES.toInt() + 1)
        if (bytes.size > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
        return bytes
    }

    class PageTooLarge : Exception(MESSAGE) { companion object { const val MESSAGE = "The page is larger than 64 MB" } }

    private fun cached(issue: ComicIssue, n: Int): OpenedPage {
        val lease = cache.lease(issue.id, File(issue.path), issue.kind, issue.pageNames)
        try {
            val f = File(lease.dir, n.toString())
            if (!f.isFile) throw IllegalStateException("The page was not found after extracting")
            if (f.length() > ComicFiles.MAX_PAGE_BYTES) throw PageTooLarge()
            return OpenedPage(ComicFiles.sniff(f).let { if (it == ContentType.Application.OctetStream) ComicFiles.imageType(ByteArray(0), 0, issue.pageNames[n]) else it }, f.length(), f, null, lease)
        } catch (t: Throwable) { lease.close(); throw t }
    }

    private fun streamed(raw: InputStream, length: Long, name: String, owner: Closeable): OpenedPage {
        val input = BufferedInputStream(raw, 16)
        input.mark(16)
        val head = ByteArray(16)
        val read = input.read(head).coerceAtLeast(0)
        input.reset()
        return OpenedPage(ComicFiles.imageType(head, read, name), length, null, input, owner)
    }
}
