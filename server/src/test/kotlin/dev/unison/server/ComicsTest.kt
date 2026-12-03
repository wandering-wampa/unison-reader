package dev.unison.server

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.test.*

/** The comics library: how folders and files become series and issues, what the guard does, and the places people keep. All on temp folders built here. */
class ComicsTest {
    private val day = 24L * 60 * 60 * 1000

    private class Env(val root: File, bsdtar: Bsdtar? = null) {
        var now = 1_000_000_000_000L
        val library = File(root, "comics").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val store = Comics(catalog.connection)
        val cache = ComicCache(File(data, "comic-cache"), 50L shl 20, bsdtar)
        val archives = ComicArchives(cache, bsdtar)
        val covers = ComicCovers(File(data, "comic-covers").apply { mkdirs() }, archives)
        val scanner = ComicScanner(library, store, catalog, archives, covers) { now }
        fun close() { catalog.connection.close(); root.deleteRecursively() }

        /** The visible issues with their page names (the store's lists leave those out). */
        fun issues(): List<ComicIssue> = store.visibleSeries().flatMap { store.issues(it.id) }.map { store.issue(it.id)!! }
        fun byName(name: String) = store.everyIssue().first { File(it.path).name == name }
        fun series(name: String) = store.visibleSeries().first { it.name == name }
    }

    private fun env(block: (Env) -> Unit) {
        val e = Env(Files.createTempDirectory("unison-comics-").toFile())
        try { block(e) } finally { e.close() }
    }

    // ---- fixtures

    private fun png(width: Int = 8, height: Int = 12, shade: Int = 0): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, (shade * 40 + x + y) and 0xFFFFFF)
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private fun zip(file: File, entries: List<Pair<String, ByteArray>>) {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { z -> for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() } }
    }

    private fun comic(file: File, pages: Int = 3, extra: List<Pair<String, ByteArray>> = emptyList()) =
        zip(file, (1..pages).map { "page%02d.png".format(it) to png(shade = it) } + extra)

    private fun at(e: Env, relative: String) = File(e.library, relative)

    // ---- folder layouts

    @Test fun `a folder of issues is a series with no publisher, its year moved to the year`() = env { e ->
        comic(at(e, "Night Owl (2020)/Night Owl 001 (2020).cbz")); comic(at(e, "Night Owl (2020)/Night Owl 002 (2020).cbz"))
        e.scanner.scan()
        val s = e.series("Night Owl")
        assertEquals("2020", s.year); assertEquals("", s.publisher)
        assertEquals(listOf("1", "2"), e.store.issues(s.id).map { it.numberLabel })
        assertTrue(e.store.issues(s.id).all { it.status == "ready" && it.pages == 3 && it.grp == "" })
    }

    @Test fun `a folder with no files of its own is a publisher, its folders are series`() = env { e ->
        comic(at(e, "Fable House/Night Owl (2020)/Night Owl 001.cbz")); comic(at(e, "Fable House/Moon Walk/Moon Walk 01.cbz"))
        e.scanner.scan()
        assertEquals(listOf("Moon Walk", "Night Owl"), e.store.visibleSeries().map { it.name })
        assertEquals("Fable House", e.series("Night Owl").publisher); assertEquals("Fable House", e.series("Moon Walk").publisher)
    }

    @Test fun `folders below a series are groups, nested ones by path`() = env { e ->
        comic(at(e, "Night Owl (2020)/Night Owl 001.cbz"))
        comic(at(e, "Night Owl (2020)/Extras/Night Owl - Sketchbook.cbz"))
        comic(at(e, "Night Owl (2020)/Collected Editions/Night Owl - Omnibus v01.cbz"))
        comic(at(e, "Night Owl (2020)/Extras/Variant Covers/Night Owl 001 (variant).cbz"))
        e.scanner.scan()
        val issues = e.store.issues(e.series("Night Owl").id)
        assertEquals(listOf("", "Collected Editions", "Extras", "Extras/Variant Covers"), issues.map { it.grp })
        assertEquals(1, e.store.visibleSeries().size)
    }

    @Test fun `a series folder with no files of its own has subfolders named like groups as groups and any other as series`() = env { e ->
        comic(at(e, "Fable House/Night Owl (2020)/Collected Editions/Night Owl - Omnibus v01.cbz"))
        comic(at(e, "Fable House/Night Owl (2020)/Extras/Night Owl - Sketchbook.cbz"))
        comic(at(e, "Fable House/Moon Walk Line/Book One/Moon Walk One 01.cbz"))
        comic(at(e, "Fable House/Moon Walk Line/Book Two/Moon Walk Two 01.cbz"))
        e.scanner.scan()
        assertEquals(setOf("Night Owl", "Book One", "Book Two"), e.store.visibleSeries().map { it.name }.toSet())
        assertEquals(listOf("Collected Editions", "Extras"), e.store.issues(e.series("Night Owl").id).map { it.grp })
        assertEquals("2020", e.series("Night Owl").year)
        assertEquals("Fable House", e.series("Book One").publisher)
    }

    @Test fun `a file in the root belongs to the series its name gives`() = env { e ->
        comic(at(e, "Night Owl 001 (2020).cbz")); comic(at(e, "Night Owl 002 (2020).cbz"))
        e.scanner.scan()
        assertEquals(listOf("Night Owl"), e.store.visibleSeries().map { it.name })
        assertEquals(2, e.store.issues(e.series("Night Owl").id).size)
    }

    // ---- containers and pages

    @Test fun `the container is decided by its first bytes, not its extension`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbr"))
        File(e.library, "Night Owl/Night Owl 002.cbz").writeText("this is not an archive at all")
        e.scanner.scan()
        val one = e.byName("Night Owl 001.cbr"); val two = e.byName("Night Owl 002.cbz")
        assertEquals("zip", one.kind); assertEquals("ready", one.status); assertEquals(3, one.pages)
        assertEquals("unreadable", two.status); assertTrue(two.error.isNotBlank())
        assertEquals("zip", ComicFiles.kindOf(at(e, "Night Owl/Night Owl 001.cbr")))
    }

    @Test fun `RAR4 and RAR5 are told apart by their signatures`() = env { e ->
        val rar4 = File(e.root, "a.bin").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00, 0, 0, 0)) }
        val rar5 = File(e.root, "b.bin").apply { writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00, 0, 0)) }
        assertEquals("rar4", ComicFiles.kindOf(rar4)); assertEquals("rar5", ComicFiles.kindOf(rar5))
    }

    @Test fun `a RAR5 issue with no bsdtar is unsupported with a reason and the scan goes on`() = env { e ->
        File(e.library, "Night Owl").mkdirs()
        File(e.library, "Night Owl/Night Owl 001.cbr").writeBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00) + ByteArray(64))
        comic(at(e, "Night Owl/Night Owl 002.cbz"))
        e.scanner.scan()
        val a = e.byName("Night Owl 001.cbr")
        assertEquals("unsupported", a.status); assertTrue(a.error.contains("bsdtar"))
        assertEquals("ready", e.byName("Night Owl 002.cbz").status)
    }

    @Test fun `pages are in natural order and leave out junk, and ComicInfo is read`() = env { e ->
        val info = """<ComicInfo><Number>12</Number><Title>Moonlight</Title><Summary>Owls.</Summary><Writer>Ann Writer</Writer><Year>2021</Year><Month>4</Month></ComicInfo>"""
        zip(
            at(e, "Night Owl/Night Owl 012.cbz"),
            listOf("p10.png", "p2.png", "P1.png", "sub/p3.png", "__MACOSX/p4.png", ".hidden.png", "notes.txt", "dir/.thumb.jpg", "ComicInfo.xml")
                .map { it to (if (it == "ComicInfo.xml") info.toByteArray() else png()) },
        )
        e.scanner.scan()
        val i = e.byName("Night Owl 012.cbz")
        assertEquals(listOf("P1.png", "p2.png", "p10.png", "sub/p3.png"), i.pageNames)
        assertEquals("Moonlight", i.title); assertEquals("Owls.", i.summary); assertEquals("Ann Writer", i.writers)
        assertEquals(2021, i.year); assertEquals(4, i.month); assertEquals(12.0, i.number)
    }

    @Test fun `ComicInfo's Manga flag makes the series read right to left`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"), extra = listOf("ComicInfo.xml" to "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray()))
        comic(at(e, "Moon Walk/Moon Walk 001.cbz"))
        e.scanner.scan()
        assertEquals("rtl", e.series("Night Owl").direction); assertEquals("ltr", e.series("Moon Walk").direction)
    }

    @Test fun `an archive with no pages is unreadable`() = env { e ->
        zip(at(e, "Night Owl/Night Owl 001.cbz"), listOf("readme.txt" to "hi".toByteArray()))
        e.scanner.scan()
        assertEquals("unreadable", e.byName("Night Owl 001.cbz").status)
    }

    // ---- identity

    @Test fun `ids survive a rename, changed bracket tags and a cbr to cbz conversion`() = env { e ->
        comic(at(e, "Night Owl (2020)/Night Owl 001 (2020).cbz")); comic(at(e, "Night Owl (2020)/Night Owl 002 (2020).cbr"))
        e.scanner.scan()
        val before = e.issues().associate { it.numberLabel to it.id }
        assertEquals(2, before.size)
        at(e, "Night Owl (2020)/Night Owl 001 (2020).cbz").renameTo(at(e, "Night Owl (2020)/Night Owl 001 (2020) (Digital) (Some-Group).cbz"))
        at(e, "Night Owl (2020)/Night Owl 002 (2020).cbr").renameTo(at(e, "Night Owl (2020)/Night Owl 002.cbz"))
        e.scanner.scan()
        assertEquals(before, e.issues().associate { it.numberLabel to it.id })
        assertEquals(2, e.store.everyIssue().size)
    }

    @Test fun `ids follow the series folder's name, the group and the number`() = env { e ->
        comic(at(e, "Night Owl (2020)/Night Owl 001.cbz")); comic(at(e, "Night Owl (2020)/Extras/Night Owl 001.cbz"))
        e.scanner.scan()
        val series = Scanner.sha("comic-series|" + ComicNames.norm("Night Owl (2020)"))
        assertEquals(series, e.series("Night Owl").id)
        val ids = e.store.issues(series).associate { it.grp to it.id }
        assertEquals(Scanner.sha("comic|$series||n1"), ids[""]); assertEquals(Scanner.sha("comic|$series|Extras|n1"), ids["Extras"])
    }

    @Test fun `two files with one key in one scan keep distinct ids, the first in name order keeps the plain one`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz")); comic(at(e, "Night Owl/Night Owl 001 (2024).cbz"))
        e.scanner.scan()
        val series = e.series("Night Owl").id
        val a = e.byName("Night Owl 001 (2024).cbz"); val b = e.byName("Night Owl 001.cbz")
        assertNotEquals(a.id, b.id)
        assertEquals(Scanner.sha("comic|$series||n1"), a.id)
        e.scanner.scan()
        assertEquals(setOf(a.id, b.id), e.issues().map { it.id }.toSet())
    }

    @Test fun `a numberless file is keyed by its cleaned name`() = env { e ->
        comic(at(e, "Night Owl/Night Owl - Introduction (2008) (Digital).cbz"))
        e.scanner.scan()
        val i = e.issues().single()
        assertNull(i.number); assertEquals("", i.numberLabel); assertEquals("Introduction", i.title)
        at(e, "Night Owl/Night Owl - Introduction (2008) (Digital).cbz").renameTo(at(e, "Night Owl/Night Owl - Introduction.cbz"))
        e.scanner.scan()
        assertEquals(i.id, e.issues().single().id)
    }

    @Test fun `numbered issues come first, the rest by name`() = env { e ->
        for (n in listOf("Night Owl - Introduction.cbz", "Night Owl 010.cbz", "Night Owl 002.cbz", "Night Owl - Afterword.cbz")) comic(at(e, "Night Owl/$n"))
        e.scanner.scan()
        assertEquals(listOf("Night Owl 002.cbz", "Night Owl 010.cbz", "Night Owl - Afterword.cbz", "Night Owl - Introduction.cbz"), e.store.issues(e.series("Night Owl").id).map { File(it.path).name })
    }

    // ---- scanning

    @Test fun `a file whose size and time did not change is not opened again`() = env { e ->
        val f = at(e, "Night Owl/Night Owl 001.cbz")
        comic(f)
        e.scanner.scan()
        val time = f.lastModified(); val size = f.length()
        // Same size, same time, different bytes: only a re-opening would notice.
        f.writeBytes(ByteArray(size.toInt())); f.setLastModified(time)
        assertEquals(0, e.scanner.scan())
        assertEquals("ready", e.byName("Night Owl 001.cbz").status)
        // A change of time opens it again, and the broken file is then unreadable.
        f.setLastModified(time + 5000)
        e.scanner.scan()
        assertEquals("unreadable", e.byName("Night Owl 001.cbz").status)
    }

    @Test fun `a corrupt archive is unreadable, the rest of the pass goes on, and it is tried again when it changes`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"))
        val bad = at(e, "Night Owl/Night Owl 002.cbz")
        val good = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use { z -> z.putNextEntry(ZipEntry("a.png")); z.write(png()); z.closeEntry() } }.toByteArray()
        bad.writeBytes(good.copyOf(good.size / 2))
        comic(at(e, "Night Owl/Night Owl 003.cbz"))
        e.scanner.scan()
        assertEquals("unreadable", e.byName("Night Owl 002.cbz").status)
        assertEquals(listOf("ready", "ready"), listOf(e.byName("Night Owl 001.cbz"), e.byName("Night Owl 003.cbz")).map { it.status })
        // Unchanged: left alone. Replaced: read again.
        e.scanner.scan(); assertEquals("unreadable", e.byName("Night Owl 002.cbz").status)
        comic(bad); bad.setLastModified(bad.lastModified() + 10_000)
        e.scanner.scan()
        assertEquals("ready", e.byName("Night Owl 002.cbz").status)
    }

    @Test fun `a series with no present issue is not listed`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz")); comic(at(e, "Moon Walk/Moon Walk 001.cbz"))
        e.scanner.scan()
        at(e, "Moon Walk/Moon Walk 001.cbz").delete()
        e.scanner.scan()
        assertEquals(listOf("Night Owl"), e.store.visibleSeries().map { it.name })
    }

    // ---- the guard

    @Test fun `a comics folder that cannot be read changes nothing`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"))
        e.scanner.scan()
        e.library.deleteRecursively()
        assertEquals(0, e.scanner.scan())
        assertTrue(e.scanner.unreadable); assertTrue(e.scanner.notes().isNotEmpty())
        assertEquals(1, e.issues().size)
        assertFalse(e.scanner.acceptEmpty(ComicScanner.COMICS), "an unreadable folder cannot be accepted as empty")
        comic(at(e, "Night Owl/Night Owl 001.cbz"))
        e.scanner.scan()
        assertFalse(e.scanner.unreadable); assertEquals(1, e.issues().size)
    }

    @Test fun `an emptied folder is held until an admin accepts it`() = env { e ->
        for (n in 1..3) comic(at(e, "Night Owl/Night Owl 00$n.cbz"))
        e.scanner.scan()
        File(e.library, "Night Owl").deleteRecursively()
        assertEquals(0, e.scanner.scan())
        assertTrue(e.scanner.emptied); assertEquals(listOf(ComicScanner.COMICS), e.scanner.waiting())
        assertEquals(3, e.issues().size)
        assertTrue(e.scanner.acceptEmpty(ComicScanner.COMICS))
        e.scanner.scan()
        assertEquals(0, e.issues().size); assertEquals(3, e.store.everyIssue().count { it.missingSince != null })
        assertFalse(e.scanner.emptied)
    }

    @Test fun `a pass that would hide many at once is held back until accepted`() = env { e ->
        for (n in 1..6) comic(at(e, "Night Owl/Night Owl 00$n.cbz"))
        e.scanner.scan()
        for (n in 1..5) at(e, "Night Owl/Night Owl 00$n.cbz").delete()
        e.scanner.scan()
        assertNotNull(e.scanner.partial); assertEquals(listOf(ComicScanner.PARTIAL), e.scanner.waiting())
        assertEquals(6, e.issues().size)
        assertTrue(e.scanner.acceptEmpty(ComicScanner.PARTIAL))
        e.scanner.scan()
        assertNull(e.scanner.partial); assertEquals(1, e.issues().size)
    }

    @Test fun `a vanished issue is hidden, deleted after 30 days with its place, and comes back untouched if the file returns`() = env { e ->
        val f = at(e, "Night Owl/Night Owl 001.cbz"); val keep = at(e, "Night Owl/Night Owl 002.cbz")
        comic(f); comic(keep)
        e.scanner.scan()
        val id = e.byName("Night Owl 001.cbz").id
        e.store.savePlace(1, e.store.issue(id)!!, "phone", "Pixel", 1, null, e.now)
        val copy = File(e.root, "copy.cbz").also { f.copyTo(it) }
        f.delete()
        e.scanner.scan()
        assertEquals(1, e.issues().size); assertNotNull(e.store.issue(id)!!.missingSince)
        e.now += 29 * day; e.scanner.scan()
        assertNotNull(e.store.issue(id), "still kept after 29 days")
        copy.copyTo(f); f.setLastModified(copy.lastModified())
        e.scanner.scan()
        assertNull(e.store.issue(id)!!.missingSince); assertEquals(2, e.issues().size)
        assertEquals(1, e.store.place(1, id)!!.page, "the place came back with it")
        f.delete(); e.scanner.scan()
        e.now += 31 * day; e.scanner.scan()
        assertNull(e.store.issue(id)); assertNull(e.store.place(1, id))
    }

    // ---- places

    @Test fun `a place is saved per device, the newest wins, and a stale base is refused with the newer place`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"), pages = 5)
        e.scanner.scan()
        val i = e.issues().single()
        val (ok1, p1) = e.store.savePlace(1, i, "phone", "Pixel", 2, null, 1000)
        assertTrue(ok1); assertEquals(2, p1.page); assertFalse(p1.done); assertEquals("Pixel", p1.by)
        // The web last saw the server's time 1000, then the phone moved on.
        e.store.savePlace(1, i, "phone", "Pixel", 3, null, 2000)
        val (ok2, newer) = e.store.savePlace(1, i, "web", "Web", 1, 1000, 3000)
        assertFalse(ok2); assertEquals(3, newer.page); assertEquals(2000, newer.updated)
        assertEquals(3, e.store.place(1, i.id)!!.page, "nothing was written by the refused save")
        val (ok3, p3) = e.store.savePlace(1, i, "web", "Web", 1, 2000, 4000)
        assertTrue(ok3); assertEquals(1, p3.page)
        assertNull(e.store.place(2, i.id), "another person has no place")
        assertEquals(1, e.store.places(1).size)
    }

    @Test fun `reaching the last page marks it read, and read and unread work`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"), pages = 4); comic(at(e, "Night Owl/Night Owl 002.cbz"), pages = 4)
        e.scanner.scan()
        val (one, two) = e.issues()
        assertFalse(e.store.savePlace(1, one, "phone", "", 2, null, 10).second.done)
        assertTrue(e.store.savePlace(1, one, "phone", "", 3, null, 20).second.done)
        assertEquals(3, e.store.savePlace(1, one, "phone", "", 99, null, 30).second.page, "past the end stops at the last page")
        assertTrue(e.store.markRead(1, two, "phone", "", 40).done)
        val places = e.store.places(1)
        assertTrue(places[one.id]!!.done && places[two.id]!!.done)
        val back = e.store.markUnread(1, one, "web", "Web", 50)
        assertFalse(back.done); assertEquals(0, back.page)
        assertFalse(e.store.place(1, one.id)!!.done); assertTrue(e.store.place(1, two.id)!!.done)
    }

    // ---- covers

    @Test fun `a cover is a JPEG at most 480 px wide, made once per stamp`() = env { e ->
        zip(at(e, "Night Owl/Night Owl 001.cbz"), listOf("a.png" to png(1500, 2200), "b.png" to png()))
        e.scanner.scan()
        val i = e.issues().single()
        val cover = assertNotNull(e.covers.cover(i))
        val image = ImageIO.read(cover)
        assertTrue(image.width <= 480 && image.width > 100, "width ${image.width}")
        assertEquals(0xFF.toByte(), cover.readBytes()[0]); assertEquals(0xD8.toByte(), cover.readBytes()[1])
        assertEquals(cover, e.covers.cover(i))
        assertEquals(1, e.covers.let { File(e.data, "comic-covers").listFiles()!!.size })
    }

    @Test fun `a page that ImageIO cannot read gives no cover and is sent as it is`() = env { e ->
        val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray() + ByteArray(40)
        zip(at(e, "Night Owl/Night Owl 001.cbz"), listOf("a.webp" to webp))
        e.scanner.scan()
        val i = e.issues().single()
        assertNull(e.covers.cover(i))
        e.archives.open(i, 0).use { page -> assertEquals("image/webp", page.type.toString()); assertContentEquals(webp, page.input!!.readBytes()) }
    }

    @Test fun `a page keeps its own bytes and the type comes from them`() = env { e ->
        val data = png()
        zip(at(e, "Night Owl/Night Owl 001.cbz"), listOf("a.jpg" to data))
        e.scanner.scan()
        e.archives.open(e.issues().single(), 0).use { page -> assertEquals("image/png", page.type.toString()); assertContentEquals(data, page.input!!.readBytes()) }
    }

    // ---- review fixes

    @Test fun `a ComicInfo entry whose name starts with a dash is never handed to bsdtar`() {
        assertEquals("ComicInfo.xml", ComicFiles.infoEntry(listOf("a.png", "sub/ComicInfo.xml", "ComicInfo.xml")))
        assertNull(ComicFiles.infoEntry(listOf("-ComicInfo.xml", "a.png")))
        assertNull(ComicFiles.infoEntry(listOf("a.png")))
    }

    @Test fun `extracted files are matched to pages by name, else by position when the counts agree`() {
        val pages = listOf("a/p1.jpg", "a/p2.jpg", "a/p10.jpg")
        assertEquals(mapOf("a/p1.jpg" to 0, "a/p2.jpg" to 1, "a/p10.jpg" to 2), ComicCache.assign(pages, listOf("a/p10.jpg", "a/p1.jpg", "a/p2.jpg", "readme.txt")))
        // The listing spelled a name another way than the file system did: positions, in reading order, ignoring non-pictures.
        val listed = listOf("café/p1.jpg", "café/p2.jpg", "café/p10.jpg")
        val onDisk = listOf("cafÃ©/p10.jpg", "cafÃ©/p1.jpg", "cafÃ©/p2.jpg", "ComicInfo.xml", ".hidden.png")
        assertEquals(mapOf("cafÃ©/p1.jpg" to 0, "cafÃ©/p2.jpg" to 1, "cafÃ©/p10.jpg" to 2), ComicCache.assign(listed, onDisk))
        // Counts that disagree: only what matches by name.
        assertEquals(mapOf("a/p1.jpg" to 0), ComicCache.assign(pages, listOf("a/p1.jpg", "x.jpg")))
    }

    @Test fun `an extraction that leaves a page without a file fails instead of being marked done`() {
        val pages = listOf("a/p1.jpg", "a/p2.jpg", "a/p10.jpg")
        assertEquals(3, ComicCache.assignAll(pages, listOf("a/p10.jpg", "a/p1.jpg", "a/p2.jpg", "readme.txt")).size)
        val error = assertFailsWith<IllegalStateException> { ComicCache.assignAll(pages, listOf("a/p1.jpg", "x.jpg")) }
        assertTrue(error.message!!.contains("2 of 3 pages"))
    }

    @Test fun `dropping an issue's folder waits for an unpacking that holds its lock`() = env { e ->
        val archive = File(e.root, "slow.cbr").apply { writeBytes(ByteArray(10)) }
        val inside = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        // The free-space check runs inside the lock `ensure` holds, so holding it there stands for a slow unpacking.
        val cache = ComicCache(File(e.root, "slow-cache"), 1L shl 30, null) { inside.countDown(); release.await(); 10L shl 30 }
        val unpacking = Thread { runCatching { cache.ensure("x", archive, "rar5", listOf("a.png")) } }.apply { start() }
        assertTrue(inside.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val dropped = Thread { cache.drop("x") }.apply { start() }
        dropped.join(400)
        assertTrue(dropped.isAlive, "drop must wait while the issue is being unpacked")
        release.countDown(); unpacking.join(5000); dropped.join(5000)
        assertFalse(dropped.isAlive)
    }

    @Test fun `an archive is not unpacked when the cache volume is short of room`() = env { e ->
        val archive = File(e.root, "big.cbr").apply { writeBytes(ByteArray(1000)) }
        val small = ComicCache(File(e.root, "c1"), 1L shl 30, null) { 100L shl 20 }
        val error = assertFailsWith<IllegalStateException> { small.ensure("x", archive, "rar5", listOf("a.png")) }
        assertTrue(error.message!!.contains("free space"))
        assertFalse(File(e.root, "c1/x").exists())
        // With room the check passes (and the unpack then fails only for want of bsdtar).
        val roomy = ComicCache(File(e.root, "c2"), 1L shl 30, null) { 10L shl 30 }
        assertTrue(assertFailsWith<IllegalStateException> { roomy.ensure("x", archive, "rar5", listOf("a.png")) }.message!!.contains("bsdtar"))
    }

    @Test fun `a second pass over an unchanged folder writes nothing`() = env { e ->
        comic(at(e, "Fable House/Night Owl (2020)/Night Owl 001.cbz")); comic(at(e, "Fable House/Night Owl (2020)/Extras/Night Owl - Sketchbook.cbz"))
        comic(at(e, "Moon Walk/Moon Walk 001.cbz"), extra = listOf("ComicInfo.xml" to "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray()))
        File(e.library, "Moon Walk/Moon Walk 002.cbz").writeText("broken")
        e.scanner.scan()
        fun changes() = e.catalog.connection.createStatement().use { s -> s.executeQuery("SELECT total_changes()").use { it.next(); it.getLong(1) } }
        val before = changes()
        assertEquals(0, e.scanner.scan())
        assertEquals(before, changes())
    }

    // ---- what readers add: direction, continue, session keys, reset

    private fun changes(e: Env) = e.catalog.connection.createStatement().use { s -> s.executeQuery("SELECT total_changes()").use { it.next(); it.getLong(1) } }

    @Test fun `a reader's direction wins over the files, clears back to them, and survives scans and tidying`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"), extra = listOf("ComicInfo.xml" to "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray()))
        comic(at(e, "Moon Walk/Moon Walk 001.cbz"))
        e.scanner.scan()
        val owl = e.series("Night Owl").id; val moon = e.series("Moon Walk").id
        assertEquals("rtl", e.store.series(owl)!!.direction)
        assertTrue(e.store.setDirection(owl, "ltr")); assertTrue(e.store.setDirection(moon, "rtl"))
        assertEquals("ltr", e.store.series(owl)!!.direction); assertEquals("rtl", e.store.series(moon)!!.direction)
        assertEquals("ltr", e.store.visibleSeries().first { it.id == owl }.direction)
        // A pass over an unchanged folder writes nothing and keeps the choice; so does tidying after the files change.
        val before = changes(e)
        assertEquals(0, e.scanner.scan()); assertEquals(before, changes(e))
        comic(at(e, "Moon Walk/Moon Walk 002.cbz"), extra = listOf("ComicInfo.xml" to "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray()))
        e.scanner.scan(); e.store.tidySeries()
        assertEquals("ltr", e.store.series(owl)!!.direction); assertEquals("rtl", e.store.series(moon)!!.direction)
        // Cleared, a series follows its files again.
        assertTrue(e.store.setDirection(owl, "")); assertTrue(e.store.setDirection(moon, ""))
        assertEquals("rtl", e.store.series(owl)!!.direction); assertEquals("rtl", e.store.series(moon)!!.direction)
        assertFalse(e.store.setDirection("nope", "rtl"))
        assertFailsWith<IllegalArgumentException> { e.store.setDirection(owl, "up") }
    }

    @Test fun `the direction column is added to a database made before it existed`() {
        val dir = Files.createTempDirectory("unison-comicdb-").toFile()
        try {
            val catalog = Catalog(File(dir, "catalog.db"))
            catalog.connection.createStatement().use {
                it.execute("CREATE TABLE comic_series (id TEXT PRIMARY KEY, name TEXT NOT NULL, year TEXT NOT NULL DEFAULT '', publisher TEXT NOT NULL DEFAULT '', summary TEXT NOT NULL DEFAULT '', direction TEXT NOT NULL DEFAULT 'ltr', updated INTEGER NOT NULL DEFAULT 0)")
                it.execute("INSERT INTO comic_series (id, name, direction) VALUES ('s', 'Old', 'rtl')")
            }
            val store = Comics(catalog.connection)
            assertEquals("rtl", store.series("s")!!.direction)
            assertTrue(store.setDirection("s", "ltr")); assertEquals("ltr", store.series("s")!!.direction)
            Comics(catalog.connection)
            catalog.connection.close()
        } finally { dir.deleteRecursively() }
    }

    private fun readingEnv(block: (Env, List<ComicIssue>) -> Unit) = env { e ->
        for (n in 1..3) comic(at(e, "Night Owl/Night Owl 00$n.cbz"), pages = 8)
        comic(at(e, "Moon Walk/Moon Walk 001.cbz"), pages = 8)
        e.scanner.scan()
        block(e, e.store.issues(e.series("Night Owl").id))
    }

    @Test fun `continue offers the issue in progress at its page`() = readingEnv { e, owl ->
        e.store.savePlace(1, owl[1], "phone", "", 2, null, 100)
        val item = e.store.continueFor(1)!!
        assertEquals(owl[1].id, item.issue); assertEquals(2, item.page); assertEquals(8, item.pages); assertEquals(100, item.updated)
        assertEquals("Night Owl", item.seriesName); assertEquals(owl[1].series, item.series)
        assertNull(e.store.continueFor(2), "another person has nothing")
    }

    @Test fun `continue goes through places newest first`() = readingEnv { e, owl ->
        val moon = e.store.issues(e.series("Moon Walk").id).single()
        e.store.savePlace(1, owl[0], "phone", "", 3, null, 100); e.store.savePlace(1, moon, "web", "", 4, null, 200)
        assertEquals(moon.id, e.store.continueFor(1)!!.issue)
        e.store.savePlace(1, owl[0], "phone", "", 5, null, 300)
        assertEquals(owl[0].id, e.store.continueFor(1)!!.issue)
    }

    @Test fun `a finished issue offers the next one, with its own page, and the finished place's time`() = readingEnv { e, owl ->
        e.store.markRead(1, owl[0], "phone", "", 100)
        val next = e.store.continueFor(1)!!
        assertEquals(owl[1].id, next.issue); assertEquals(0, next.page); assertEquals(100, next.updated)
        // The next issue has a place of its own, not finished: that page is offered.
        e.store.savePlace(1, owl[1], "web", "", 0, null, 50)
        assertEquals(0, e.store.continueFor(1)!!.page)
        e.store.savePlace(1, owl[1], "web", "", 4, null, 50)
        assertEquals(owl[1].id, e.store.continueFor(1)!!.issue); assertEquals(4, e.store.continueFor(1)!!.page)
    }

    @Test fun `when the next issue is done too the offer moves on, and when the last is done there is none`() = readingEnv { e, owl ->
        e.store.markRead(1, owl[0], "phone", "", 100); e.store.markRead(1, owl[1], "phone", "", 200)
        assertEquals(owl[2].id, e.store.continueFor(1)!!.issue)
        e.store.markRead(1, owl[2], "phone", "", 300)
        assertNull(e.store.continueFor(1))
        e.store.markUnread(1, owl[1], "phone", "", 400)
        assertEquals(owl[1].id, e.store.continueFor(1)!!.issue, "unread leaves a page 0 place, and the finished first issue points at it")
    }

    @Test fun `a place on page 0 alone offers nothing, and a hidden or unready issue is passed over`() = readingEnv { e, owl ->
        e.store.savePlace(1, owl[0], "phone", "", 0, null, 100)
        assertNull(e.store.continueFor(1))
        e.store.savePlace(1, owl[1], "phone", "", 3, null, 200); e.store.markRead(1, owl[2], "phone", "", 150)
        e.store.markMissing(owl[1].id, 1000)
        assertNull(e.store.continueFor(1), "the hidden issue is skipped, and the finished last issue has no next")
        e.store.markRead(1, owl[0], "phone", "", 300)
        assertNull(e.store.continueFor(1), "the next ready issue after the first is the finished last one")
    }

    @Test fun `a finished issue before an unready one offers the ready one after it`() = env { e ->
        comic(at(e, "Night Owl/Night Owl 001.cbz"), pages = 8); File(e.library, "Night Owl/Night Owl 002.cbz").writeText("broken"); comic(at(e, "Night Owl/Night Owl 003.cbz"), pages = 8)
        e.scanner.scan()
        val all = e.store.issues(e.series("Night Owl").id)
        val ready = all.filter { it.ready }
        assertEquals(2, ready.size)
        e.store.markRead(1, ready[0], "phone", "", 100)
        assertEquals(ready[1].id, e.store.continueFor(1)!!.issue)
    }

    @Test fun `a comic session is kept with its series, an unknown or hidden issue is dropped and books pass through`() = readingEnv { e, owl ->
        val s = { work: String -> SessionIn(work, "read", 1000, 9000, pages = 5) }
        val out = e.store.sessionsWithSeries(listOf(s("comic:${owl[0].id}"), s("comic:nope"), s("bookid"), s("comic:${owl[1].id}")))
        assertEquals(listOf("comic:${owl[0].series}:${owl[0].id}", "bookid", "comic:${owl[1].series}:${owl[1].id}"), out.map { it.work })
        e.store.markMissing(owl[1].id, 1000)
        assertEquals(listOf("bookid"), e.store.sessionsWithSeries(listOf(s("comic:${owl[1].id}"), s("bookid"))).map { it.work })
        assertEquals(setOf("comic:${owl[0].series}"), e.store.seriesTitles(listOf("comic:${owl[0].series}", "comic:gone", "book")).keys)
        assertEquals("Night Owl" to "", e.store.seriesTitles(listOf("comic:${owl[0].series}")).values.single())
    }

    @Test fun `clearing a person's places removes theirs only and counts them`() = readingEnv { e, owl ->
        e.store.savePlace(1, owl[0], "phone", "", 2, null, 100); e.store.savePlace(1, owl[0], "web", "", 3, null, 110); e.store.savePlace(1, owl[1], "web", "", 1, null, 120)
        e.store.savePlace(2, owl[0], "phone", "", 2, null, 100)
        assertEquals(3, e.store.clearPlaces(1))
        assertTrue(e.store.places(1).isEmpty()); assertEquals(1, e.store.places(2).size)
        assertNull(e.store.continueFor(1))
    }

    // ---- My shelf

    @Test fun `a series is shelved once, absorbs its single issues, and an issue of a shelved series adds nothing`() = readingEnv { e, owl ->
        e.store.shelveIssue(1, owl[1], 10)
        assertEquals(listOf("issue"), e.store.shelfEntries(1).map { it.kind })
        e.store.shelveSeries(1, owl[0].series, 20)
        val entries = e.store.shelfEntries(1)
        assertEquals(listOf("series"), entries.map { it.kind }, "the single issue was absorbed")
        assertEquals(0, e.store.shelfRows(1).count { it.kind == "issue" })
        e.store.shelveIssue(1, owl[2], 30)
        assertEquals(1, e.store.shelfRows(1).size, "an issue of a shelved series adds no entry")
        assertTrue(e.store.shelfEntries(2).isEmpty(), "another person's shelf is their own")
        e.store.shelveSeries(1, owl[0].series, 40)
        assertEquals(1, e.store.shelfRows(1).size, "twice is once")
    }

    @Test fun `a series with one issue is shelved as the series`() = readingEnv { e, _ ->
        val moon = e.store.issues(e.series("Moon Walk").id).single()
        e.store.shelveIssue(1, moon, 10)
        val entry = e.store.shelfEntries(1).single()
        assertEquals("series", entry.kind); assertEquals(moon.series, entry.id)
    }

    @Test fun `removing takes an entry off and a reset takes them all`() = readingEnv { e, owl ->
        e.store.shelveSeries(1, owl[0].series, 10); e.store.shelveSeries(2, owl[0].series, 10)
        e.store.unshelve(1, "series", owl[0].series)
        assertTrue(e.store.shelfEntries(1).isEmpty()); assertEquals(1, e.store.shelfEntries(2).size)
        assertEquals(1, e.store.clearShelf(2)); assertTrue(e.store.shelfEntries(2).isEmpty())
    }

    @Test fun `a series is added, in progress, finished and back in progress when an issue arrives`() = readingEnv { e, owl ->
        e.store.shelveSeries(1, owl[0].series, 10)
        var s = e.store.shelfEntries(1).single()
        assertEquals("queued", s.state); assertEquals(1, s.nextIndex); assertEquals(3, s.issues); assertEquals(owl[0].id, s.next); assertNull(s.finishedAt)
        e.store.savePlace(1, owl[0], "phone", "", 2, null, 100)
        assertEquals("reading", e.store.shelfEntries(1).single().state, "begun counts")
        e.store.markRead(1, owl[0], "phone", "", 200)
        s = e.store.shelfEntries(1).single()
        assertEquals("reading", s.state); assertEquals(2, s.nextIndex); assertEquals(1, s.read); assertEquals(owl[1].id, s.next)
        e.store.markRead(1, owl[1], "phone", "", 300); e.store.markRead(1, owl[2], "phone", "", 400)
        s = e.store.shelfEntries(1).single()
        assertEquals("finished", s.state); assertEquals(400L, s.finishedAt); assertEquals(0, s.nextIndex)
        comic(at(e, "Night Owl/Night Owl 004.cbz"), pages = 8); e.scanner.scan()
        s = e.store.shelfEntries(1).single()
        assertEquals("reading", s.state, "a new issue brings a finished series back"); assertEquals(4, s.nextIndex); assertEquals(4, s.issues); assertNull(s.finishedAt)
    }

    @Test fun `two unread shelved issues of a series are one folder and one stays an issue`() = readingEnv { e, owl ->
        e.store.shelveIssue(1, owl[2], 10)
        assertEquals(listOf("issue"), e.store.shelfEntries(1).map { it.kind })
        e.store.shelveIssue(1, owl[0], 20)
        val f = e.store.shelfEntries(1).single()
        assertEquals("issues", f.kind); assertEquals(owl[0].series, f.id); assertEquals("Night Owl", f.seriesName); assertEquals(2, f.issues); assertEquals(20L, f.added)
        assertEquals("queued", f.state); assertNull(f.finishedAt)
        assertEquals(listOf(owl[0].id, owl[2].id), f.members.map { it.id }, "in issue order, not the order shelved")
        assertEquals(listOf("#1", "#3"), f.members.map { it.issueLabel })
        assertEquals(owl[0].id, f.cover); assertEquals(owl[0].id, f.next)
        e.store.shelveIssue(1, owl[1], 30)
        assertEquals(3, e.store.shelfEntries(1).single().issues, "another issue joins the folder")
        e.store.savePlace(1, owl[1], "phone", "", 2, null, 100)
        val b = e.store.shelfEntries(1).single()
        assertEquals("reading", b.state); assertEquals(owl[1].id, b.next, "the begun issue is next"); assertEquals(owl[1].id, b.cover)
    }

    @Test fun `read issues leave the shelf folder for a Finished folder of their own`() = readingEnv { e, owl4 ->
        comic(at(e, "Night Owl/Night Owl 004.cbz"), pages = 8); e.scanner.scan()
        val owl = e.store.issues(owl4[0].series)
        for (i in owl) e.store.shelveIssue(1, i, 10)
        assertEquals(listOf("issues"), e.store.shelfEntries(1).map { it.kind })
        e.store.markRead(1, owl[0], "phone", "", 100); e.store.markRead(1, owl[1], "phone", "", 200)
        val two = e.store.shelfEntries(1)
        assertEquals(listOf("issues", "issues"), two.map { it.kind })
        val shelf = two.single { it.state != "finished" }; val done = two.single { it.state == "finished" }
        assertEquals(listOf(owl[2].id, owl[3].id), shelf.members.map { it.id }); assertEquals(listOf(owl[0].id, owl[1].id), done.members.map { it.id })
        assertEquals(200L, done.finishedAt); assertEquals(2, done.issues); assertEquals(owl[0].id, done.cover); assertNull(done.next)
        assertEquals(owl[2].id, shelf.next)
        e.store.markRead(1, owl[2], "phone", "", 300)
        val three = e.store.shelfEntries(1)
        assertEquals(listOf("issue", "issues"), three.sortedBy { it.kind }.map { it.kind }, "one left on the shelf is a plain issue")
        assertEquals(owl[3].id, three.single { it.kind == "issue" }.id); assertEquals(3, three.single { it.kind == "issues" }.issues)
        assertEquals(300L, three.single { it.kind == "issues" }.finishedAt)
        e.store.markRead(1, owl[3], "phone", "", 400)
        val all = e.store.shelfEntries(1).single()
        assertEquals("issues", all.kind); assertEquals("finished", all.state); assertEquals(4, all.issues)
    }

    @Test fun `removing the shelf folder's members leaves the Finished folder, a member leaves an issue, and adding the series absorbs them`() = readingEnv { e, owl4 ->
        comic(at(e, "Night Owl/Night Owl 004.cbz"), pages = 8); e.scanner.scan()
        val owl = e.store.issues(owl4[0].series)
        for (i in owl) e.store.shelveIssue(1, i, 10)
        e.store.markRead(1, owl[0], "phone", "", 100); e.store.markRead(1, owl[1], "phone", "", 200)
        e.store.unshelve(1, "issue", owl[2].id)
        assertEquals(listOf("finished", "queued"), e.store.shelfEntries(1).map { it.state }.sorted(), "a folder of two read and the one left unread as an issue")
        assertEquals(listOf("issue"), e.store.shelfEntries(1).filter { it.state != "finished" }.map { it.kind })
        e.store.unshelve(1, "issue", owl[3].id)
        val left = e.store.shelfEntries(1).single()
        assertEquals("finished", left.state); assertEquals(2, left.issues)
        e.store.shelveIssue(1, owl[2], 20); e.store.shelveIssue(1, owl[3], 21)
        e.store.shelveSeries(1, owl[0].series, 40)
        assertEquals(listOf("series"), e.store.shelfEntries(1).map { it.kind }); assertEquals(1, e.store.shelfRows(1).size)
    }

    @Test fun `a single issue is added, in progress or finished by its own place`() = readingEnv { e, owl ->
        e.store.shelveIssue(1, owl[1], 10)
        var i = e.store.shelfEntries(1).single()
        assertEquals("queued", i.state); assertEquals("#2", i.issueLabel); assertEquals("Night Owl", i.seriesName); assertEquals(owl[1].id, i.cover)
        e.store.savePlace(1, owl[1], "phone", "", 3, null, 100)
        i = e.store.shelfEntries(1).single(); assertEquals("reading", i.state); assertEquals(3, i.page); assertEquals(8, i.pages)
        e.store.markRead(1, owl[1], "phone", "", 250)
        i = e.store.shelfEntries(1).single(); assertEquals("finished", i.state); assertEquals(250L, i.finishedAt)
    }

    @Test fun `an entry for a hidden issue is left out and one for a gone series is dropped`() = readingEnv { e, owl ->
        e.store.shelveIssue(1, owl[1], 10); e.store.shelveSeries(1, e.series("Moon Walk").id, 20)
        e.store.markMissing(owl[1].id, 500)
        assertEquals(listOf("series"), e.store.shelfEntries(1).map { it.kind }, "hidden, not deleted")
        assertEquals(2, e.store.shelfRows(1).size)
        e.store.delete(owl[1].id)
        e.store.shelfEntries(1)
        assertEquals(1, e.store.shelfRows(1).size, "gone for good: dropped quietly")
    }

    // ---- the feature is off

    @Test fun `with no comics folder the config is as before and the list says off`() {
        val c = Config(File("a"), File("e"), File("d"), File("m"), "", 0, 0)
        assertNull(c.comics)
        assertEquals("""{"enabled":false,"series":[]}""", kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(ComicList.serializer(), ComicList(false, emptyList())))
        val dir = Files.createTempDirectory("unison-nocomics-").toFile()
        try {
            val catalog = Catalog(File(dir, "catalog.db"))
            val tables = catalog.connection.createStatement().use { s -> s.executeQuery("SELECT name FROM sqlite_master WHERE name LIKE 'comic%'").use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toList() } }
            assertEquals(emptyList(), tables, "the comics tables exist only when the feature is on")
            catalog.connection.close()
        } finally { dir.deleteRecursively() }
    }

    // ---- RAR

    /** A RAR4 archive with stored (uncompressed) files: marker, main header, one file header and its data each, end block. */
    private fun rar4(file: File, entries: List<Pair<String, ByteArray>>) {
        fun le(n: Long, bytes: Int) = ByteArray(bytes) { ((n shr (8 * it)) and 0xFF).toByte() }
        fun crc(b: ByteArray) = CRC32().also { it.update(b) }.value
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        fun block(body: ByteArray) { out.write(le(crc(body) and 0xFFFF, 2)); out.write(body) }
        block(byteArrayOf(0x73) + le(0, 2) + le(13, 2) + le(0, 2) + le(0, 4))
        for ((name, data) in entries) {
            val n = name.toByteArray()
            val body = byteArrayOf(0x74) + le(0x8000, 2) + le(32L + n.size, 2) + le(data.size.toLong(), 4) + le(data.size.toLong(), 4) +
                byteArrayOf(0) + le(crc(data), 4) + le(0x5A210000, 4) + byteArrayOf(20, 0x30) + le(n.size.toLong(), 2) + le(0x20, 4) + n
            block(body); out.write(data)
        }
        out.write(byteArrayOf(0xC4.toByte(), 0x3D, 0x7B, 0x00, 0x40, 0x07, 0x00))
        file.parentFile.mkdirs(); file.writeBytes(out.toByteArray())
    }

    @Test fun `junrar lists and streams a stored RAR4 archive`() = env { e ->
        val first = png(shade = 1); val second = png(shade = 2)
        rar4(at(e, "Night Owl/Night Owl 001.cbr"), listOf("p10.png" to second, "p2.png" to first, "ComicInfo.xml" to "<ComicInfo><Title>In a RAR</Title></ComicInfo>".toByteArray()))
        e.scanner.scan()
        val i = e.issues().single()
        assertEquals("ready", i.status, i.error); assertEquals("rar4", i.kind); assertEquals(listOf("p2.png", "p10.png"), i.pageNames); assertEquals("In a RAR", i.title)
        e.archives.open(i, 0).use { assertContentEquals(first, it.input!!.readBytes()) }
        e.archives.open(i, 1).use { assertContentEquals(second, it.input!!.readBytes()) }
        // A solid or unreadable-by-streaming archive goes through the cache; the cache path reads the same pages.
        val dir = e.cache.ensure(i.id, File(i.path), i.kind, i.pageNames)
        assertContentEquals(first, File(dir, "0").readBytes()); assertContentEquals(second, File(dir, "1").readBytes())
    }

    /** With UNISON_TEST_COMICS naming a folder of real comics: every file lists, has pages, and its first and last pages open (skipped otherwise). */
    @Test fun `real comic files from UNISON_TEST_COMICS list and open`() {
        val folder = System.getenv("UNISON_TEST_COMICS")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        val dir = Files.createTempDirectory("unison-realcomics-").toFile()
        try {
            val bsdtar = Bsdtar.find()
            val cache = ComicCache(File(dir, "cache"), 2048L shl 20, bsdtar)
            val archives = ComicArchives(cache, bsdtar)
            val files = folder.walkTopDown().filter { ComicFiles.isComicFile(it) }.toList()
            assertTrue(files.isNotEmpty(), "no comic files under $folder")
            for (f in files) {
                val listing = archives.list(f)
                assertTrue(listing.pages.isNotEmpty(), "${f.name}: no pages")
                val issue = ComicIssue("x${f.name.hashCode()}", "s", "", null, "", "", "", "", 0, 0, f.path, 0, listing.kind, listing.pages.size, listing.pages, "ready", "", null, "ltr", 0, 0)
                for (n in listOf(0, listing.pages.size - 1)) archives.open(issue, n).use { page ->
                    assertTrue(page.type.toString().startsWith("image/"), "${f.name} page $n: ${page.type}")
                    val bytes = page.file?.readBytes() ?: page.input!!.readBytes()
                    assertTrue(bytes.size > 100, "${f.name} page $n is empty")
                }
            }
        } finally { dir.deleteRecursively() }
    }
}
