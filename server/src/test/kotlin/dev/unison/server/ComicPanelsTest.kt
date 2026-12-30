package dev.unison.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.*
import kotlinx.serialization.json.Json

/**
 * The panels store, the worker that fills it and the answers built from it. The detector is a fake that says which page it was given
 * (the page bytes carry an issue letter and a page number), so nothing here depends on what the real detector finds.
 */
class ComicPanelsTest {
    private class Fake {
        val calls = CopyOnWriteArrayList<String>()
        @Volatile var hook: (String) -> Unit = {}
        @Volatile var none = setOf<String>()
        fun detect(b: ByteArray): PanelPage {
            val tag = "${b[4].toInt().toChar()}${b[5]}"
            calls += tag
            hook(tag)
            val rects = if (tag in none) emptyList() else listOf(PanelRect(0.0, 0.0, 0.5, 0.5), PanelRect(0.5, 0.0, 0.5, 0.5), PanelRect(0.0, 0.5, 1.0, 0.5))
            return PanelPage(100, 200, rects, 0.91234567, if (rects.isEmpty()) "whole" else "")
        }
    }

    private class Env(val root: File) {
        var now = 1_000_000_000_000L
        var scanning = false
        val fake = Fake()
        val library = File(root, "comics").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val store = Comics(catalog.connection)
        val cache = ComicCache(File(data, "comic-cache"), 50L shl 20, null)
        val archives = ComicArchives(cache, null)
        val covers = ComicCovers(File(data, "comic-covers").apply { mkdirs() }, archives)
        val scanner = ComicScanner(library, store, catalog, archives, covers) { now }
        var clock = 0L
        fun service(mode: PanelMode = PanelMode.ALL, version: Int = 1, delay: Long = 0, batch: Int = 3) =
            ComicPanels(catalog.connection, store, archives, mode, fake::detect, version, { scanning }, { clock }, delay, 60_000, batch).also { scanner.panels = it }
        fun rows(issue: String? = null): Int = synchronized(catalog.connection) {
            catalog.connection.createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM comic_panels" + (issue?.let { " WHERE issue = '$it'" } ?: "")).use { it.next(); it.getInt(1) } }
        }
        fun close() { catalog.connection.close(); root.deleteRecursively() }
        fun issue(name: String) = store.everyIssue().first { File(it.path).name == name }
    }

    private fun env(block: (Env) -> Unit) {
        val e = Env(Files.createTempDirectory("unison-panels-").toFile())
        try { block(e) } finally { e.close() }
    }

    private fun page(letter: Char, n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), letter.code.toByte(), n.toByte()) + ByteArray(30)

    private fun comic(e: Env, name: String, letter: Char, pages: Int = 4, series: String = "Night Owl (2020)") {
        val file = File(e.library, "$series/$name").apply { parentFile.mkdirs() }
        ZipOutputStream(file.outputStream()).use { z -> for (n in 0 until pages) { z.putNextEntry(ZipEntry("p%02d.jpg".format(n))); z.write(page(letter, n)); z.closeEntry() } }
    }

    /** A copy of an issue with another stamp, as a file that has changed would give. */
    private fun withStamp(i: ComicIssue, stamp: Long) = ComicIssue(i.id, i.series, i.grp, i.number, i.numberLabel, i.title, i.summary, i.writers, i.year, i.month, i.path, stamp, i.kind, i.pages, i.pageNames, i.status, i.error, i.missingSince, i.direction, i.added, i.updated, i.size)

    private fun drain(p: ComicPanels) { var guard = 0; while (p.step() && guard++ < 100) { } }

    @Test fun `a stored page comes back with its rectangles, four decimals, and both orders`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        p.store(i, mapOf(1 to PanelPage(800, 600, listOf(PanelRect(0.123456, 0.0, 0.5, 1.0), PanelRect(0.6, 0.0, 0.4, 1.0)), 0.987654, "n")))
        val a = p.answer(i)
        assertEquals(4, a.pages.size)
        assertEquals("ready", a.pages[1].state)
        assertEquals(listOf(listOf(0.1235, 0.0, 0.5, 1.0), listOf(0.6, 0.0, 0.4, 1.0)), a.pages[1].panels)
        assertEquals(0.9877, a.pages[1].confidence); assertEquals(800, a.pages[1].width); assertEquals("n", a.pages[1].note)
        assertEquals(listOf(0, 1), a.pages[1].rtl.sorted())
        assertEquals(listOf("pending", "ready", "pending", "pending"), a.pages.map { it.state })
        assertFalse(a.complete)
    }

    @Test fun `a batch that fails part-way leaves no rows, and inside an open transaction the caller decides`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        val good = PanelPage(10, 10, listOf(PanelRect(0.0, 0.0, 1.0, 1.0)), 0.5, "")
        // A trigger refuses page 2, so the batch fails after page 1 was inserted.
        val bad = PanelPage(10, 10, emptyList(), 0.5, "")
        e.catalog.connection.createStatement().use { it.execute("CREATE TEMP TRIGGER refuse BEFORE INSERT ON comic_panels WHEN NEW.page = 2 BEGIN SELECT RAISE(ABORT, 'refused'); END") }
        assertFails { p.store(i, linkedMapOf(1 to good, 2 to bad)) }
        assertEquals(0, e.rows()); assertTrue(e.catalog.connection.autoCommit)
        p.store(i, mapOf(1 to good)); assertEquals(1, e.rows())
        // Inside a transaction the caller opened: nothing is committed here, a rollback takes the rows, and autoCommit stays as it was.
        val db = e.catalog.connection
        db.autoCommit = false
        try {
            p.store(i, mapOf(0 to good)); assertFalse(db.autoCommit)
            assertFails { p.store(i, linkedMapOf(3 to good, 2 to bad)) }
            assertFalse(db.autoCommit)
            db.rollback()
        } finally { db.autoCommit = true }
        assertEquals(1, e.rows())
    }

    @Test fun `pending, none and ready are told apart, and rtl is a permutation of the indices`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        e.fake.none = setOf("A2")
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        assertTrue(p.answer(i).pages.all { it.state == "pending" && it.width == 0 && it.panels.isEmpty() && it.rtl.isEmpty() })
        p.request(i, 0); drain(p)
        val a = p.answer(i)
        assertTrue(a.complete)
        assertEquals(listOf("none", "ready", "none", "ready"), a.pages.map { it.state })
        for (pg in a.pages) assertEquals(pg.panels.indices.toList(), pg.rtl.sorted())
        assertEquals("whole", a.pages[2].note)
    }

    @Test fun `rtl indices are a permutation also for a wide page and many panels`() {
        val rects = (0 until 7).map { PanelRect((it % 3) / 3.0, (it / 3) / 3.0, 0.3, 0.3) }
        for (wide in listOf(false, true)) assertEquals(rects.indices.toList(), PanelOrder.rtlIndices(rects, wide).sorted())
    }

    @Test fun `a changed stamp makes every page pending, and a rescan of a changed file drops the old rows`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        p.request(i, 0); drain(p)
        assertTrue(p.answer(i).complete)
        assertTrue(p.answer(withStamp(i, i.stamp + 1)).pages.all { it.state == "pending" })
        // A changed file goes through the scanner, which forgets the rows.
        val file = File(i.path); comic(e, "Night Owl 001.cbz", 'A', pages = 5); file.setLastModified(file.lastModified() + 5000)
        e.scanner.scan()
        assertEquals(0, e.rows())
        assertEquals(5, p.answer(e.issue("Night Owl 001.cbz")).pages.size)
    }

    @Test fun `a version bump makes every page pending and recomputing replaces the rows`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val v1 = e.service(); val i = e.issue("Night Owl 001.cbz")
        v1.request(i, 0); drain(v1)
        assertEquals(4, e.rows())
        val v2 = e.service(version = 2)
        assertTrue(v2.answer(i).pages.all { it.state == "pending" }); assertEquals(2, v2.answer(i).version)
        e.fake.calls.clear()
        v2.request(i, 0); drain(v2)
        assertEquals(3, e.fake.calls.size)
        assertEquals(4, e.rows())
        assertTrue(v2.answer(i).complete)
        assertEquals(4, v2.status().done)
        assertTrue(v1.answer(i).pages.all { it.state == "pending" })
    }

    @Test fun `an asked-for issue is worked before the background walk and starts at the page given, wrapping round`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Night Owl 002.cbz", 'B'); e.scanner.scan()
        val p = e.service()
        p.request(e.issue("Night Owl 002.cbz"), 2)
        assertTrue(p.step())
        assertEquals(listOf("B2", "B3", "B1"), e.fake.calls.toList())
        drain(p)
        assertEquals(listOf("A1", "A2", "A3"), e.fake.calls.drop(3))
    }

    @Test fun `a request that arrives during the background walk is served at the next page, then the walk goes on`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Night Owl 002.cbz", 'B'); e.scanner.scan()
        val p = e.service()
        e.fake.hook = { tag -> if (tag == "A1") { e.fake.hook = {}; p.request(e.issue("Night Owl 002.cbz"), 0) } }
        assertTrue(p.step())
        assertEquals(listOf("A1"), e.fake.calls.toList())
        drain(p)
        assertEquals(listOf("A1", "B1", "B2", "B3", "A2", "A3"), e.fake.calls.toList())
    }

    @Test fun `a newer request takes over from an older one that is under way`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Night Owl 002.cbz", 'B'); e.scanner.scan()
        val p = e.service()
        p.request(e.issue("Night Owl 001.cbz"), 0)
        e.fake.hook = { tag -> if (tag == "A1") { e.fake.hook = {}; p.request(e.issue("Night Owl 002.cbz"), 1) } }
        drain(p)
        assertEquals(listOf("A1", "B1", "B2", "B3", "A2", "A3"), e.fake.calls.toList())
    }

    @Test fun `the background walk waits for a scan and for the start delay, and starts with series that have a place`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Moon Walk 01.cbz", 'B', series = "Moon Walk"); e.scanner.scan()
        val p = e.service(delay = 120_000)
        assertFalse(p.step()); assertTrue(e.fake.calls.isEmpty())  // the start delay
        e.clock = 120_000; e.scanning = true
        assertFalse(p.step()); assertTrue(e.fake.calls.isEmpty())  // a scan is running
        e.scanning = false
        // A place in Night Owl puts it ahead of Moon Walk, which would come first by name.
        val owl = e.issue("Night Owl 001.cbz")
        e.store.savePlace(1, owl, "d", "n", 1, null, 5)
        assertTrue(p.step())
        assertEquals("A", e.fake.calls.first().take(1)); assertEquals(6, e.fake.calls.size)
        assertFalse(p.step())
        assertTrue(p.status().let { it.pages == 8L && it.done == 8L })
    }

    @Test fun `a scan that starts mid-walk stops it at the next page`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service()
        e.fake.hook = { tag -> if (tag == "A1") e.scanning = true }
        p.step()
        assertEquals(listOf("A1"), e.fake.calls.toList())
        assertEquals(2L, p.status().done)
    }

    @Test fun `mode open works only for asked issues and mode off nothing at all`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Night Owl 002.cbz", 'B'); e.scanner.scan()
        val open = e.service(PanelMode.OPEN)
        assertFalse(open.step()); assertTrue(e.fake.calls.isEmpty())
        open.request(e.issue("Night Owl 002.cbz"), 0); drain(open)
        assertEquals(3, e.fake.calls.size); assertTrue(e.fake.calls.all { it.startsWith("B") })
        val off = e.service(PanelMode.OFF)
        off.request(e.issue("Night Owl 001.cbz"), 0)
        assertFalse(off.step()); assertEquals(3, e.fake.calls.size)
        val s = off.status()
        assertFalse(s.enabled); assertEquals("off", s.mode)
        assertFalse(off.answer(e.issue("Night Owl 001.cbz")).enabled)
        assertEquals("all", e.service().status().mode)
    }

    @Test fun `a page that cannot be read is stored as none with a note and is not tried again`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A', pages = 2); e.scanner.scan()
        val i = e.issue("Night Owl 001.cbz")
        // The listing names a page the archive does not hold.
        e.store.putIssue(ComicIssue(i.id, i.series, i.grp, i.number, i.numberLabel, i.title, i.summary, i.writers, i.year, i.month, i.path, i.stamp, i.kind, 3, i.pageNames + "ghost.jpg", i.status, i.error, null, i.direction, i.added, i.updated))
        val p = e.service(); val now = e.issue("Night Owl 001.cbz")
        p.request(now, 0); drain(p)
        val a = p.answer(now)
        assertTrue(a.complete)
        assertEquals("none", a.pages[2].state); assertEquals("unreadable", a.pages[2].note)
        e.fake.calls.clear(); drain(p); assertTrue(e.fake.calls.isEmpty())
    }

    @Test fun `an archive that fails as a whole stores nothing and is left alone`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val i = e.issue("Night Owl 001.cbz")
        // A RAR5 issue on a server without bsdtar cannot be unpacked.
        e.store.putIssue(ComicIssue(i.id, i.series, i.grp, i.number, i.numberLabel, i.title, i.summary, i.writers, i.year, i.month, i.path, i.stamp, "rar5", i.pages, i.pageNames, i.status, i.error, null, i.direction, i.added, i.updated))
        val p = e.service(); val now = e.issue("Night Owl 001.cbz")
        p.request(now, 0); drain(p)
        assertEquals(1, e.rows()); assertTrue(e.fake.calls.isEmpty())  // only the cover, which needs no reading
        assertFalse(p.step())
        assertTrue(p.answer(now).pages.drop(1).all { it.state == "pending" })
    }

    @Test fun `a cached issue stays cached after the background walk`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A', pages = 2); e.scanner.scan()
        val i = e.issue("Night Owl 001.cbz")
        e.store.putIssue(ComicIssue(i.id, i.series, i.grp, i.number, i.numberLabel, i.title, i.summary, i.writers, i.year, i.month, i.path, i.stamp, "rar5", i.pages, i.pageNames, i.status, i.error, null, i.direction, i.added, i.updated))
        val dir = e.cache.dir(i.id).apply { mkdirs() }
        for (n in 0 until 2) File(dir, n.toString()).writeBytes(page('A', n))
        val srcFile = File(i.path)
        File(dir, ".done").writeText("${srcFile.lastModified()}:${srcFile.length()}")
        val p = e.service(); drain(p)
        assertEquals(listOf("A1"), e.fake.calls.toList())
        assertTrue(e.cache.isCached(i.id))
    }

    @Test fun `the cache drops an issue only when nobody else has used it since`() = env { e ->
        val file = File(e.root, "x.bin").apply { writeBytes(ByteArray(4)) }
        fun fold(id: String) { val d = e.cache.dir(id).apply { mkdirs() }; File(d, "0").writeBytes(ByteArray(3)); File(d, ".done").writeText("${file.lastModified()}:${file.length()}") }
        fold("one")
        assertEquals(0, e.cache.uses("one"))
        e.cache.ensure("one", file, "rar5", listOf("0"))
        assertEquals(1, e.cache.uses("one"))
        e.cache.ensure("one", file, "rar5", listOf("0")) // a reader's request meanwhile
        assertFalse(e.cache.dropIfUses("one", 1)); assertTrue(e.cache.isCached("one"))
        assertTrue(e.cache.dropIfUses("one", 2)); assertFalse(e.cache.isCached("one"))
    }

    @Test fun `a detector that throws gives the note undecodable`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A', pages = 2); e.scanner.scan()
        val p = ComicPanels(e.catalog.connection, e.store, e.archives, PanelMode.ALL, { throw IllegalStateException("/secret/path") }, 1, { false }, { 0L }, 0, 60_000, 3)
        val i = e.issue("Night Owl 001.cbz"); p.request(i, 0); drain(p)
        assertEquals("undecodable", p.answer(i).pages[1].note)
    }

    @Test fun `the cover is stored whole with the note cover and never detected, by the worker and by the download`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        p.request(i, 0); drain(p)
        assertEquals(listOf("A1", "A2", "A3"), e.fake.calls.toList())
        val a = p.answer(i)
        assertTrue(a.complete)
        assertEquals("none", a.pages[0].state); assertEquals("cover", a.pages[0].note); assertTrue(a.pages[0].panels.isEmpty())
        e.fake.calls.clear()
        val j = e.service(version = 2).collector(i)
        ByteArrayOutputStream().also { e.archives.repack(i, it, j::page, j::finish) }
        assertEquals(listOf("A1", "A2", "A3"), e.fake.calls.toList())
        assertEquals("cover", e.service(version = 2).answer(i).pages[0].note)
    }

    @Test fun `a deleted issue's rows go`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); comic(e, "Night Owl 002.cbz", 'B'); e.scanner.scan()
        val p = e.service(); drain(p)
        assertEquals(8, e.rows())
        val gone = e.issue("Night Owl 001.cbz")
        p.forget(gone.id)
        assertEquals(0, e.rows(gone.id)); assertEquals(4, e.rows())
    }

    @Test fun `readPages opens the archive once for the pages asked and stops when told`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A', pages = 5); e.scanner.scan()
        val i = e.issue("Night Owl 001.cbz")
        val seen = ArrayList<Int>()
        e.archives.readPages(i, listOf(3, 4, 0), { seen.size == 2 }) { n, bytes, why -> assertNull(why); assertEquals(n, bytes!![5].toInt()); seen += n }
        assertEquals(listOf(3, 4), seen)
    }

    @Test fun `the download with the panels ends with a complete panels file, and without them is unchanged`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A'); e.scanner.scan()
        val p = e.service(); val i = e.issue("Night Owl 001.cbz")
        val plain = ByteArrayOutputStream().also { e.archives.repack(i, it) }.toByteArray()
        assertEquals(0, e.rows())
        val c = p.collector(i)
        val with = ByteArrayOutputStream().also { e.archives.repack(i, it, c::page, c::finish) }.toByteArray()
        fun entries(b: ByteArray) = ZipInputStream(ByteArrayInputStream(b)).use { z -> generateSequence { z.nextEntry }.map { it.name to z.readBytes() }.toList() }
        val a = entries(plain); val b = entries(with)
        assertEquals(a.map { it.first }, b.dropLast(1).map { it.first })
        a.indices.forEach { assertContentEquals(a[it].second, b[it].second) }
        assertEquals("panels.json", b.last().first)
        assertTrue(a.none { it.first == "panels.json" })
        val sent = Json.decodeFromString(PanelsAnswer.serializer(), String(b.last().second))
        assertTrue(sent.complete); assertEquals(4, sent.pages.size)
        assertEquals(4, e.rows())
        // Equal to what the route answers now (as data).
        assertEquals(Json { encodeDefaults = true }.encodeToString(PanelsAnswer.serializer(), p.answer(i)), String(b.last().second))
        // Pages that have a row are not detected again.
        e.fake.calls.clear()
        val c2 = p.collector(i)
        ByteArrayOutputStream().also { e.archives.repack(i, it, c2::page, c2::finish) }
        assertTrue(e.fake.calls.isEmpty())
    }

    @Test fun `the real thread works an asked issue and stops being busy`() = env { e ->
        comic(e, "Night Owl 001.cbz", 'A', pages = 4); e.scanner.scan()
        val done = CountDownLatch(3)
        e.fake.hook = { done.countDown() }
        val p = e.service(PanelMode.OPEN)
        p.start()
        p.request(e.issue("Night Owl 001.cbz"), 0)
        assertTrue(done.await(20, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 10_000
        while (!p.answer(e.issue("Night Owl 001.cbz")).complete && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(p.answer(e.issue("Night Owl 001.cbz")).complete)
    }
}
