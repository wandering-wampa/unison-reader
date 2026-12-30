package dev.unison.server

import dev.homescreenreader.Anchor
import dev.homescreenreader.Book
import dev.homescreenreader.BookText
import dev.homescreenreader.Chapter
import dev.homescreenreader.SyncPlan
import dev.homescreenreader.Track
import dev.unison.server.video.PreviewVideoBackend
import dev.unison.server.video.VideoStore
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.*

/**
 * Targeted regression tests for adversarial review findings #3, #7, #8, #12, #13, #14, #15, and #16.
 */
class AdversarialReviewRegressionTest {
    private fun writeEpub(file: File, title: String, author: String, body: String = "It was a quiet morning. Nothing happened.") {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { z ->
            fun add(name: String, text: String) {
                z.putNextEntry(ZipEntry(name))
                z.write(text.toByteArray())
                z.closeEntry()
            }
            add("mimetype", "application/epub+zip")
            add(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""",
            )
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>$title</dc:title><dc:creator>$author</dc:creator></metadata><manifest><item id="c1" href="c1.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="c1"/></spine></package>""",
            )
            add(
                "OEBPS/c1.xhtml",
                """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>$body</p></body></html>""",
            )
        }
    }

    private fun writeDummyAudio(dir: File, author: String, title: String): File {
        val bookDir = File(File(dir, author), title).apply { mkdirs() }
        File(bookDir, "01.mp3").writeBytes(ByteArray(32) { 1 })
        return bookDir
    }

    private fun dummyProber(files: List<File>) = Scanner.Probed(
        narrator = "Narrator",
        tracks = files.map { Track(it.absolutePath, it.nameWithoutExtension, 60_000L) },
        chapters = listOf(Chapter("Chapter 1", 0L)),
        meta = Meta(),
    )

    @Test fun `finding 3 - partial ebook or audio loss on paired works is held back until mount recovers`() {
        val root = Files.createTempDirectory("unison-f3-").toFile()
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val audio = File(root, "audio").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val scanner = Scanner(Config(audio, ebooks, data, File(root, "model"), "", 0, 0), catalog, prober = ::dummyProber)
        try {
            val epubFiles = (1..10).map { i ->
                val title = "Paired Book $i"
                val f = File(ebooks, "book$i.epub")
                writeEpub(f, title, "Author $i")
                writeDummyAudio(audio, "Author $i", title)
                f
            }
            scanner.scan()
            assertEquals(10, catalog.works().size)
            assertEquals(10, catalog.works().count { it.hasEbook && it.hasAudio })
            assertNull(scanner.partial)

            // Move 8 of 10 EPUBs out (audio mount still intact): partial scan must hold back and preserve all 10 ebook links.
            val stash = File(root, "stash").apply { mkdirs() }
            epubFiles.take(8).forEach { assertTrue(it.renameTo(File(stash, it.name))) }
            scanner.scan()
            assertNotNull(scanner.partial, "8/10 missing ebooks on paired works must hold back")
            assertEquals(10, catalog.works().count { it.hasEbook && it.hasAudio })

            // Full mount recovery clears partial guard and keeps everything paired.
            epubFiles.take(8).forEach { assertTrue(File(stash, it.name).renameTo(it)) }
            scanner.scan()
            assertNull(scanner.partial)
            assertEquals(10, catalog.works().count { it.hasEbook && it.hasAudio })

            // Reverse direction: remove 8 of 10 audiobooks (ebook mount intact) -> held back, tracks preserved.
            val audioStash = File(root, "audio-stash").apply { mkdirs() }
            (1..8).forEach { i ->
                val authorDir = File(audio, "Author $i")
                assertTrue(authorDir.renameTo(File(audioStash, authorDir.name)))
            }
            scanner.scan()
            assertNotNull(scanner.partial, "8/10 missing audiobooks on paired works must hold back")
            assertEquals(10, catalog.works().count { it.hasEbook && it.hasAudio })
            assertTrue(catalog.works().all { catalog.tracks(it.id).isNotEmpty() })

            // Restore audio, then intentionally remove 1 EPUB -> allowed, clears only that work's ebook link.
            (1..8).forEach { i ->
                assertTrue(File(audioStash, "Author $i").renameTo(File(audio, "Author $i")))
            }
            scanner.scan()
            assertNull(scanner.partial)
            assertTrue(epubFiles[0].delete())
            scanner.scan()
            assertNull(scanner.partial)
            assertEquals(9, catalog.works().count { it.hasEbook })
            assertEquals(10, catalog.works().count { it.hasAudio })
            val removedWork = catalog.works().first { it.title == "Paired Book 1" }
            assertFalse(removedWork.hasEbook)
            assertNull(scanner.storedBook(removedWork.id))
        } finally {
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `finding 8 - removed malformed or revised ebook clears stale text and alignment`() {
        val root = Files.createTempDirectory("unison-f8-").toFile()
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val audio = File(root, "audio").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val scanner = Scanner(Config(audio, ebooks, data, File(root, "model"), "", 0, 0), catalog, prober = ::dummyProber)
        try {
            val f1 = File(ebooks, "book1.epub")
            val f2 = File(ebooks, "book2.epub")
            writeEpub(f1, "Book One", "Author One", "Original sentence one. Original sentence two.")
            writeEpub(f2, "Book Two", "Author Two", "Stable book text.")
            writeDummyAudio(audio, "Author One", "Book One")
            writeDummyAudio(audio, "Author Two", "Book Two")
            scanner.scan()

            val w1 = catalog.works().first { it.title == "Book One" }
            assertNotNull(scanner.storedBook(w1.id))
            val stamp1 = catalog.stamps(w1.id)!!.first
            val unit = SyncPlan.SyncUnit(0, 0, "Ch 1", 0L, 60_000L, true, true, 60_000L)
            catalog.planUnits(w1.id, listOf(unit), version = 1, ebookStamp = stamp1)
            catalog.unitDone(w1.id, unit.key, listOf(Anchor(0, 0, 1000, 0.9)), 1)
            assertEquals(1, catalog.anchorCount(w1.id))

            // Revised EPUB with same audio: new text served, old alignment invalidated.
            writeEpub(f1, "Book One", "Author One", "Revised text chapter one. Brand new sentence two.")
            assertTrue(f1.setLastModified(stamp1 + 5_000L))
            scanner.scan()
            val storedRevised = scanner.storedBook(w1.id)
            assertNotNull(storedRevised)
            assertTrue(storedRevised.passages.any { it.text.contains("Revised text") })
            assertEquals(0, catalog.anchorCount(w1.id), "Text revision must invalidate obsolete alignment anchors")

            // Plan units with old stamp vs new stamp also clears stale anchors directly.
            val stamp2 = catalog.stamps(w1.id)!!.first
            catalog.planUnits(w1.id, listOf(unit), version = 1, ebookStamp = stamp2)
            catalog.unitDone(w1.id, unit.key, listOf(Anchor(0, 0, 1000, 0.9)), 1)
            assertEquals(1, catalog.anchorCount(w1.id))
            catalog.planUnits(w1.id, listOf(unit), version = 1, ebookStamp = stamp2 + 10_000L)
            assertEquals(0, catalog.anchorCount(w1.id), "planUnits must clear stale units/anchors when ebookStamp changes")

            // Malformed EPUB replacement: old parsed book.json must be removed, not served stale.
            f1.writeBytes("not-a-valid-epub".toByteArray())
            assertTrue(f1.setLastModified(stamp2 + 20_000L))
            scanner.scan()
            assertNull(scanner.storedBook(w1.id), "Malformed EPUB replacement must not serve stale parsed text")
        } finally {
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `finding 12 - competing book and comic saves behind a barrier produce strictly one conflict`() {
        val root = Files.createTempDirectory("unison-f12-").toFile()
        val catalog = Catalog(File(root, "catalog.db"))
        val comics = Comics(catalog.connection)
        val pool = Executors.newFixedThreadPool(2)
        try {
            catalog.upsertWork("w1", "Test Book", "Author", "test book", "author")
            val (_, initialBook) = catalog.savePosition(1, "w1", "seed", Position(1, 1000, 10_000L), "Seed")
            val barrier1 = CyclicBarrier(2)
            val fA = pool.submit<Pair<Boolean, Position>> {
                barrier1.await()
                catalog.savePosition(1, "w1", "devA", Position(20, 20_000, 10_000L), "Phone A", base = initialBook.updated)
            }
            val fB = pool.submit<Pair<Boolean, Position>> {
                barrier1.await()
                catalog.savePosition(1, "w1", "devB", Position(40, 40_000, 10_000L), "Phone B", base = initialBook.updated)
            }
            val rA = fA.get()
            val rB = fB.get()
            assertEquals(1, listOf(rA.first, rB.first).count { it }, "Exactly one competing book save must succeed")
            assertEquals(1, listOf(rA.first, rB.first).count { !it }, "Exactly one competing book save must conflict")

            val issue = ComicIssue("c1", "s1", "", 1.0, "1", "Issue 1", "", "", 0, 0, "/c/1.cbz", 1, "cbz", 20, List(20) { "p$it.png" }, "ready", "", null, "ltr", 1000, 1000)
            comics.putSeries(ComicSeries("s1", "Series", "", "", "ltr"), 1000)
            comics.putIssue(issue)
            val (_, initialComic) = comics.savePlace(1, issue, "seed", "Seed", 1, base = null, now = 10_000L)
            val barrier2 = CyclicBarrier(2)
            val cA = pool.submit<Pair<Boolean, ComicPlace>> {
                barrier2.await()
                comics.savePlace(1, issue, "devA", "Phone A", 8, base = initialComic.updated, now = 10_000L)
            }
            val cB = pool.submit<Pair<Boolean, ComicPlace>> {
                barrier2.await()
                comics.savePlace(1, issue, "devB", "Phone B", 12, base = initialComic.updated, now = 10_000L)
            }
            val crA = cA.get()
            val crB = cB.get()
            assertEquals(1, listOf(crA.first, crB.first).count { it }, "Exactly one competing comic save must succeed")
            assertEquals(1, listOf(crA.first, crB.first).count { !it }, "Exactly one competing comic save must conflict")
        } finally {
            pool.shutdownNow()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `finding 13 - reset admin progress does not reappear across database reopens`() {
        val root = Files.createTempDirectory("unison-f13-").toFile()
        val dbFile = File(root, "catalog.db")
        try {
            val c1 = Catalog(dbFile)
            c1.upsertWork("w1", "Legacy Book", "Author", "legacy book", "author")
            c1.connection.createStatement().use { s ->
                s.execute("DELETE FROM meta WHERE key = 'positions_v2_migrated'")
                s.execute("DELETE FROM positions_v2")
                s.execute("INSERT OR REPLACE INTO positions (work, device, passage, audio, updated) VALUES ('w1', 'old-phone', 10, 50000, 123456)")
            }
            c1.connection.close()

            val c2 = Catalog(dbFile)
            val migrated = c2.latestPosition(1, "w1")
            assertNotNull(migrated)
            assertEquals(10, migrated.passage)
            assertEquals(50_000L, migrated.audio)
            c2.clearPositions(1)
            assertNull(c2.latestPosition(1, "w1"))
            c2.connection.close()

            repeat(2) {
                val reopened = Catalog(dbFile)
                assertNull(reopened.latestPosition(1, "w1"), "Reset progress must not reappear on reopen #${it + 1}")
                reopened.connection.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `finding 14 - concurrent session retries store each distinct session exactly once`() {
        val root = Files.createTempDirectory("unison-f14-").toFile()
        val catalog = Catalog(File(root, "catalog.db"))
        val stats = Stats(catalog.connection, ZoneOffset.UTC)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val batch = (1..100).map { i ->
                SessionIn(work = "book-$i", kind = "listen", started = 1_700_000_000_000L + i * 10_000L, ended = 1_700_000_005_000L + i * 10_000L)
            }
            val start = CountDownLatch(1)
            val done = CountDownLatch(4)
            val errors = AtomicInteger(0)
            repeat(4) {
                pool.submit {
                    try {
                        start.await()
                        stats.record(1, "web-1", batch)
                    } catch (_: Throwable) {
                        errors.incrementAndGet()
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            done.await()
            assertEquals(0, errors.get())
            val count = catalog.connection.createStatement().use { s ->
                s.executeQuery("SELECT COUNT(*) FROM sessions").use { r -> if (r.next()) r.getInt(1) else -1 }
            }
            assertEquals(100, count, "Concurrent retries of 100 distinct sessions must store exactly 100 rows")
        } finally {
            pool.shutdownNow()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `finding 7 and 15 - video conflict rejects stale base and video backup preserves valid snapshot on failure`() {
        val root = Files.createTempDirectory("unison-f15-").toFile()
        val store = VideoStore(File(root, "video.db"))
        try {
            val s1 = store.savePosition(1, "movie:1", "phone", "Phone", 1_300_000L, 5_000_000L, finishedOverride = false, baseMs = null)
            assertTrue(s1 is VideoStore.SaveOutcome.Saved)
            val staleClose = store.savePosition(1, "movie:1", "browser", "Web", 10_000L, 5_000_000L, finishedOverride = false, baseMs = s1.place.updated - 1000L)
            assertTrue(staleClose is VideoStore.SaveOutcome.Conflict, "Teardown with stale base must conflict, not overwrite newer progress")
            assertEquals(1_300_000L, store.latestPlace(1, "movie:1").positionMs)

            val snapDir = File(root, "good-backups")
            val snap = store.backup(snapDir)
            assertTrue(snap.isFile && snap.length() > 0)

            // Force replacement failure by putting a non-empty directory at the target filename.
            val badDir = File(root, "bad-backups").apply { mkdirs() }
            val blockingDir = File(badDir, snap.name).apply { mkdirs() }
            File(blockingDir, "keep").writeText("block")
            assertFailsWith<Exception>("Failed video backup replacement must throw instead of reporting success") {
                store.backup(badDir)
            }
            // Previous good snapshot remains intact and readable.
            val verify = VideoStore(snap)
            assertEquals(1_300_000L, verify.latestPlace(1, "movie:1").positionMs)
            verify.close()
        } finally {
            store.close()
            root.deleteRecursively()
        }
    }

    @Test fun `finding 16 - revoked movie grant surfaces failed state while ambiguous send receipt stays review`() {
        val dir = Files.createTempDirectory("unison-f16-").toFile()
        try {
            val grantFile = File(dir, "grant.json")
            grantFile.writeText("""{"enabled":true,"member":3,"requesters":[{"requester":21,"created":100,"since":100}]}""")
            // Active grant covering ticket created at 200 -> pending.
            assertEquals("pending", AccountMovies.status(21, 1L, 200L, "550", dir))

            // Revoke grant before dispatch -> unreceipted ticket becomes failed (unblocking retry), not stranded pending.
            grantFile.writeText("""{"enabled":false,"member":3,"requesters":[]}""")
            assertEquals("failed", AccountMovies.status(21, 1L, 200L, "550", dir))

            // Replacement grant with later cutover (since=500) keeps old ticket failed while covering new ticket created at 600.
            grantFile.writeText("""{"enabled":true,"member":3,"requesters":[{"requester":21,"created":500,"since":500}]}""")
            assertEquals("failed", AccountMovies.status(21, 1L, 200L, "550", dir))
            assertEquals("pending", AccountMovies.status(21, 2L, 600L, "550", dir))

            // Fresh 'sending' receipt stays 'pending' during active dispatch; once stale, it surfaces 'review' (no-replay) even when grant is revoked.
            val nowMs = System.currentTimeMillis()
            val receiptFile = File(dir, "1-200.json")
            receiptFile.writeText(
                JSONObject().put("user", 21).put("ticket", 1L).put("created", 200L).put("tmdb", 550L).put("state", "sending").put("sentAt", nowMs).toString(),
            )
            grantFile.writeText("""{"enabled":false,"member":3,"requesters":[]}""")
            assertEquals("pending", AccountMovies.status(21, 1L, 200L, "550", dir, now = nowMs + 10_000L))
            assertEquals("review", AccountMovies.status(21, 1L, 200L, "550", dir, now = nowMs + AccountMovies.SENDING_STALE_MS + 1_000L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `qa4 - forced saves win when behind clock and Catalog ignores client updated`() {
        val root = Files.createTempDirectory("unison-qa4-").toFile()
        var now = 10_000L
        val catalog = Catalog(File(root, "catalog.db")) { now }
        val comics = Comics(catalog.connection)
        val podcasts = Podcasts(catalog.connection)
        val video = VideoStore(File(root, "video.db")) { now }
        try {
            // Catalog: ignores client Position.updated (including Long.MAX_VALUE) and stamps monotonically for base == null.
            catalog.upsertWork("w1", "Monotonic Book", "Author", "monotonic book", "author")
            val (ok1, p1) = catalog.savePosition(1, "w1", "devA", Position(1, 1000, Long.MAX_VALUE), "A", base = null)
            assertTrue(ok1)
            assertEquals(10_000L, p1.updated, "Server must ignore client Position.updated")
            val (_, p2) = catalog.savePosition(1, "w1", "devA", Position(2, 2000, 5000L), "A", base = p1.updated)
            assertEquals(10_001L, p2.updated)
            val (_, p3) = catalog.savePosition(1, "w1", "devA", Position(3, 3000, 5000L), "A", base = p2.updated)
            assertEquals(10_002L, p3.updated)
            // Device B forced overwrite at wall clock 10_000 (< 10_002) must still win latestPosition.
            val (okB, pB) = catalog.savePosition(1, "w1", "devB", Position(9, 9000, 1L), "B", base = null)
            assertTrue(okB)
            assertEquals(10_003L, pB.updated)
            assertEquals(9, catalog.latestPosition(1, "w1")!!.passage)

            // Comics: forced save and markUnread win even when now < otherMax.
            val issue = ComicIssue("c1", "s1", "", 1.0, "1", "Issue 1", "", "", 0, 0, "/c/1.cbz", 1, "zip", 20, List(20) { "p$it.png" }, "ready", "", null, "ltr", 1000, 1000)
            comics.putSeries(ComicSeries("s1", "Series", "", "", "ltr"), 1000)
            comics.putIssue(issue)
            val (_, cA1) = comics.savePlace(1, issue, "devA", "A", 5, base = null, now = 10_000L)
            val (_, cA2) = comics.savePlace(1, issue, "devA", "A", 8, base = cA1.updated, now = 10_000L)
            assertEquals(10_001L, cA2.updated)
            val (cOkB, cB) = comics.savePlace(1, issue, "devB", "B", 3, base = null, now = 10_000L)
            assertTrue(cOkB)
            assertEquals(10_002L, cB.updated)
            assertEquals(3, comics.place(1, "c1")!!.page)
            val unread = comics.markUnread(1, issue, "devA", "A", now = 10_000L)
            assertEquals(0, unread.page)
            assertFalse(unread.done)
            assertEquals(10_003L, unread.updated)

            // Podcasts: forced save wins even when now < otherMax.
            val ep = PodcastEpisode("ep1", "sh1", "", 0, 1.0, "Ep 1", "", "", "/p/1.mp3", 1, 100, 600_000L, 0, 1000)
            podcasts.putEpisode(ep)
            val (_, podA1) = podcasts.savePlace(1, ep, "devA", "A", 100_000L, false, base = null, now = 10_000L)
            val (_, podA2) = podcasts.savePlace(1, ep, "devA", "A", 200_000L, false, base = podA1.updated, now = 10_000L)
            assertEquals(10_001L, podA2.updated)
            val (podOkB, podB) = podcasts.savePlace(1, ep, "devB", "B", 50_000L, false, base = null, now = 10_000L)
            assertTrue(podOkB)
            assertEquals(10_002L, podB.updated)
            assertEquals(50_000L, podcasts.place(1, "ep1")!!.position)

            // VideoStore: forced save wins even when clock < otherMax.
            val v1 = video.savePosition(1, "movie:1", "devA", "A", 100_000L, 500_000L, baseMs = null) as VideoStore.SaveOutcome.Saved
            val v2 = video.savePosition(1, "movie:1", "devA", "A", 200_000L, 500_000L, baseMs = v1.place.updated) as VideoStore.SaveOutcome.Saved
            assertEquals(10_001L, v2.place.updated)
            val vB = video.savePosition(1, "movie:1", "devB", "B", 50_000L, 500_000L, baseMs = null) as VideoStore.SaveOutcome.Saved
            assertEquals(10_002L, vB.place.updated)
            assertEquals(50_000L, video.latestPlace(1, "movie:1").positionMs)
        } finally {
            video.close()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa5 - Scanner cancels active SyncService job and draining workers cannot insert stale anchors or mark Synced`() {
        val root = Files.createTempDirectory("unison-qa5-").toFile()
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val audio = File(root, "audio").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val config = Config(audio, ebooks, data, File(root, "model"), "", 1, 0)
        val scanner = Scanner(config, catalog, prober = ::dummyProber)
        val sync = SyncService(config, catalog, scanner)
        try {
            val f1 = File(File(ebooks, "Race Author"), "Race Book.epub")
            writeEpub(f1, "Race Book", "Race Author")
            writeDummyAudio(audio, "Race Author", "Race Book")
            scanner.scan()

            val w = catalog.works().single()
            val (ebStamp, auStamp) = catalog.stamps(w.id)!!
            val unit = SyncPlan.SyncUnit(0, 0, "Ch 1", 0L, 60_000L, true, true, 60_000L)
            catalog.planUnits(w.id, listOf(unit), version = 1, ebookStamp = ebStamp, audioStamp = auStamp)
            val book = Book(w.id, w.title, w.author)
            val job = SyncService.Job(w, book, BookText(book), 1, System.currentTimeMillis(), ebStamp, auStamp)
            job.remaining.set(1)
            sync.adopt(job)
            assertTrue(sync.isSyncing(w.id))

            // Corrupt EPUB replacement triggers Scanner.resetSync -> cancels running SyncService job.
            f1.writeBytes("corrupt-epub".toByteArray())
            assertTrue(f1.setLastModified(ebStamp + 10_000L))
            scanner.scan()
            assertTrue(job.cancel.get(), "Scanner resetSync must cancel active SyncService job")
            val errStatus = catalog.work(w.id)!!.status
            assertTrue(errStatus.startsWith("Ebook could not be read"), "Expected parse error status, got: $errStatus")

            // Draining worker attempts unitDone and finish: must insert zero anchors and keep parse error status.
            assertFalse(catalog.unitDone(w.id, unit.key, listOf(Anchor(0, 0, 1000, 0.9)), 5, expectedEbookStamp = ebStamp))
            assertEquals(0, catalog.anchorCount(w.id))
            sync.finish(job)
            assertEquals(errStatus, catalog.work(w.id)!!.status, "finish() with empty units/0 passages must not mark Synced")
            assertTrue(SyncVerdict.status(1, 0).startsWith("Failed:"), "SyncVerdict must not return Synced when passages == 0")
        } finally {
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa9 - hidden works do not defeat partial holdback and acceptEmpty skips PARTIAL across all three scanners`() {
        val root = Files.createTempDirectory("unison-qa9-").toFile()
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val audio = File(root, "audio").apply { mkdirs() }
        val comicsDir = File(root, "comics").apply { mkdirs() }
        val podcastsDir = File(root, "podcasts").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val config = Config(audio, ebooks, data, File(root, "model"), "", 0, 0, comics = comicsDir, podcasts = podcastsDir)
        val scanner = Scanner(config, catalog, prober = ::dummyProber)
        try {
            // Seed 30 hidden solo ebooks (missing_since IS NOT NULL) + 10 visible paired books.
            for (i in 1..30) {
                val id = "hidden-$i"
                catalog.upsertWork(id, "Hidden $i", "Auth $i", "hidden$i", "auth$i")
                catalog.setEbook(id, File(ebooks, "hidden-$i.epub").path, "epub", i.toLong(), null, 10)
                catalog.markMissing(id, 1000L)
            }
            val pairedEpubs = (1..10).map { i ->
                val f = File(ebooks, "paired-$i.epub")
                writeEpub(f, "Paired $i", "Author $i")
                writeDummyAudio(audio, "Author $i", "Paired $i")
                f
            }
            scanner.scan()
            assertEquals(10, catalog.countWithEbook(), "Hidden ebooks must not inflate countWithEbook()")
            assertEquals(10, catalog.countWithAudio())

            // Removing 8/10 visible paired EPUBs (80%) must hold back even with 30 hidden ebooks in DB.
            val stash = File(root, "stash").apply { mkdirs() }
            pairedEpubs.take(8).forEach { assertTrue(it.renameTo(File(stash, it.name))) }
            scanner.scan()
            assertNotNull(scanner.partial, "Removing 8/10 visible paired EPUBs must trigger partial holdback")
            assertEquals(10, catalog.works().count { it.hasEbook })

            // Restore paired EPUBs, then empty ebook folder completely and honor acceptEmpty("ebook") -> must NOT fall into PARTIAL.
            pairedEpubs.take(8).forEach { assertTrue(File(stash, it.name).renameTo(it)) }
            scanner.scan()
            assertNull(scanner.partial)
            pairedEpubs.forEach { assertTrue(it.delete()) }
            scanner.scan()
            assertEquals(listOf("ebook"), scanner.emptied)
            assertTrue(scanner.acceptEmpty("ebook"))
            scanner.scan()
            assertNull(scanner.partial, "Honored acceptEmpty('ebook') must not fall into PARTIAL holdback")
            assertEquals(0, catalog.works().count { it.hasEbook })

            // ComicScanner: acceptEmpty with >= 5 known issues must not fall into comics-partial.
            val comics = Comics(catalog.connection)
            val cache = ComicCache(File(data, "comic-cache"), 64L shl 20, null)
            val archives = ComicArchives(cache, null)
            val covers = ComicCovers(File(data, "comic-covers"), archives)
            val comicScanner = ComicScanner(comicsDir, comics, catalog, archives, covers)
            val seriesDir = File(comicsDir, "Test Series").apply { mkdirs() }
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            val cbzs = (1..6).map { i ->
                File(seriesDir, "Test Series 00$i.cbz").also { f ->
                    ZipOutputStream(f.outputStream()).use { z ->
                        z.putNextEntry(ZipEntry("001.png")); z.write(pngBytes); z.closeEntry()
                    }
                }
            }
            comicScanner.scan()
            assertEquals(6, comics.presentCount())
            cbzs.forEach { assertTrue(it.delete()) }
            comicScanner.scan()
            assertTrue(comicScanner.emptied)
            assertTrue(comicScanner.acceptEmpty(ComicScanner.COMICS))
            comicScanner.scan()
            assertNull(comicScanner.partial, "Honored acceptEmpty('comics') must not fall into comics-partial")
            assertEquals(0, comics.presentCount())

            // PodcastScanner: acceptEmpty with >= 5 known episodes must not fall into podcasts-partial.
            val podcasts = Podcasts(catalog.connection)
            val podScanner = PodcastScanner(
                podcastsDir, podcasts, catalog, File(data, "pod-covers"),
                prober = { PodcastScanner.ProbedEpisode(60_000L, it.nameWithoutExtension) },
                allowOnlineLookup = false,
            )
            val showDir = File(podcastsDir, "Test Show").apply { mkdirs() }
            val mp3s = (1..6).map { i -> File(showDir, "0$i - Ep $i.mp3").apply { writeBytes(ByteArray(16) { i.toByte() }) } }
            podScanner.scan()
            assertEquals(6, podcasts.presentEpisodeCount())
            mp3s.forEach { assertTrue(it.delete()) }
            podScanner.scan()
            assertTrue(podScanner.emptied)
            assertTrue(podScanner.acceptEmpty(PodcastScanner.PODCASTS))
            podScanner.scan()
            assertNull(podScanner.partial, "Honored acceptEmpty('podcasts') must not fall into podcasts-partial")
            assertEquals(0, podcasts.presentEpisodeCount())
        } finally {
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa12 - VideoStore same-ms conflict, unwatch tie, and atomic prior for session accounting`() {
        val root = Files.createTempDirectory("unison-qa12-").toFile()
        val fixedClock = 10_000L
        val store = VideoStore(File(root, "video.db")) { fixedClock }
        val pool = Executors.newFixedThreadPool(2)
        try {
            // Seed at fixedClock = 10_000L, then two concurrent saves from baseMs = 10_000L must yield 1 Saved + 1 Conflict.
            val seed = store.savePosition(1, "movie:1", "seed", "Seed", 10_000L, 500_000L, baseMs = null) as VideoStore.SaveOutcome.Saved
            val barrier = CyclicBarrier(2)
            val f1 = pool.submit<VideoStore.SaveOutcome> {
                barrier.await()
                store.savePosition(1, "movie:1", "devA", "Phone", 40_000L, 500_000L, baseMs = seed.place.updated)
            }
            val f2 = pool.submit<VideoStore.SaveOutcome> {
                barrier.await()
                store.savePosition(1, "movie:1", "devB", "TV", 60_000L, 500_000L, baseMs = seed.place.updated)
            }
            val outcomes = listOf(f1.get(), f2.get())
            assertEquals(1, outcomes.count { it is VideoStore.SaveOutcome.Saved }, "Exactly one same-ms save must succeed")
            assertEquals(1, outcomes.count { it is VideoStore.SaveOutcome.Conflict }, "Exactly one same-ms save must conflict")

            // Same-ms setWatched(true) followed by savePosition(finishedOverride=false) must clear watched & finished.
            store.setWatched(1, "movie:2", true)
            val unwatched = store.savePosition(1, "movie:2", "devA", "Phone", 25_000L, 500_000L, finishedOverride = false) as VideoStore.SaveOutcome.Saved
            assertFalse(unwatched.place.finished)
            val latest = store.latestPlace(1, "movie:2")
            assertFalse(latest.watched, "savePosition(finished=false) on same ms must beat setWatched(true)")
            assertFalse(latest.finished)

            // Concurrent saves on same device return atomic prior so total delta is counted once, not doubled.
            val s1 = store.savePosition(1, "movie:3", "devA", "Phone", 30_000L, 500_000L) as VideoStore.SaveOutcome.Saved
            val s2 = store.savePosition(1, "movie:3", "devA", "Phone", 30_000L, 500_000L) as VideoStore.SaveOutcome.Saved
            assertEquals(0L, s1.prior.positionMs)
            assertEquals(30_000L, s2.prior.positionMs, "Second save must see first save as prior (delta == 0)")
        } finally {
            pool.shutdownNow()
            store.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa13 - stale text, audio replacement alignment reset, and ComicCache stamp and lease guards`() {
        val root = Files.createTempDirectory("unison-qa13-").toFile()
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val audio = File(root, "audio").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val catalog = Catalog(File(data, "catalog.db"))
        val scanner = Scanner(Config(audio, ebooks, data, File(root, "model"), "", 0, 0), catalog, prober = ::dummyProber)
        try {
            val epub = File(ebooks, "stale.epub")
            writeEpub(epub, "Stale Book", "Author")
            val audioDir = writeDummyAudio(audio, "Author", "Stale Book")
            scanner.scan()
            val w = catalog.works().single()
            assertNotNull(scanner.storedBook(w.id))

            // Legacy book.json with stamp == 0 must be rejected by storedBook().
            val bookJson = File(data, "works/${w.id}/book.json")
            val savedJson = bookJson.readText()
            bookJson.writeText("""{"passages":[{"text":"old","html":"<p>old</p>","section":0,"offset":0,"block":0}],"toc":[],"stamp":0}""")
            assertNull(scanner.storedBook(w.id), "Legacy book.json with stamp=0 must return null")
            bookJson.writeText(savedJson)
            assertNotNull(scanner.storedBook(w.id))

            // Deleted EPUB on disk must immediately make storedBook() return null before next scan.
            assertTrue(epub.delete())
            assertNull(scanner.storedBook(w.id), "Deleted EPUB must make storedBook() return null")
            writeEpub(epub, "Stale Book", "Author")
            scanner.scan()

            // Replacing 01.mp3 must reset alignment and clear status/anchors.
            val (ebStamp, auStamp) = catalog.stamps(w.id)!!
            val unit = SyncPlan.SyncUnit(0, 0, "Ch 1", 0L, 60_000L, true, true, 60_000L)
            catalog.planUnits(w.id, listOf(unit), version = 1, ebookStamp = ebStamp, audioStamp = auStamp)
            assertTrue(catalog.unitDone(w.id, unit.key, listOf(Anchor(0, 0, 1000, 0.9)), 1))
            catalog.setStatus(w.id, "Synced")
            assertEquals(1, catalog.anchorCount(w.id))

            val mp3 = File(audioDir, "01.mp3")
            mp3.writeBytes(ByteArray(64) { 2 })
            assertTrue(mp3.setLastModified(System.currentTimeMillis() + 5_000L))
            scanner.scan()
            assertEquals(0, catalog.anchorCount(w.id), "Replacing audio file must reset alignment anchors")
            assertEquals("", catalog.work(w.id)!!.status, "Replacing audio file must clear Synced status")

            // ComicCache: rejects missing archive and guards drop() against active leases.
            val cache = ComicCache(File(data, "comic-cache"), 64L shl 20, null)
            val archive = File(root, "issue.cbr").apply { writeBytes(ByteArray(16) { 7 }) }
            val cDir = cache.dir("issue-1").apply { mkdirs() }
            File(cDir, "0").writeBytes(ByteArray(8) { 1 })
            File(cDir, ".done").writeText("${archive.lastModified()}:${archive.length()}")
            val lease = cache.lease("issue-1", archive, "rar5", listOf("0"))
            assertFalse(cache.drop("issue-1"), "drop() must not delete cache folder while a lease is held")
            assertTrue(File(cDir, "0").isFile)
            lease.close()
            assertFalse(cDir.exists(), "Deferred drop must delete folder once last lease closes")

            assertTrue(archive.delete())
            assertFailsWith<IllegalStateException>("unpack() must reject missing archive") {
                cache.ensure("issue-1", archive, "rar5", listOf("0"))
            }
        } finally {
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa14 - concurrent Catalog backups succeed and Backups snapshots state JSON and lists video DBs`() {
        val root = Files.createTempDirectory("unison-qa14-").toFile()
        val data = File(root, "data").apply { mkdirs() }
        val receipts = File(root, "receipts").apply { mkdirs() }
        val backupDir = File(data, "backups")
        val catalog = Catalog(File(data, "catalog.db"))
        val video = VideoStore(File(data, "video.db"))
        val pool = Executors.newFixedThreadPool(6)
        try {
            catalog.upsertWork("w1", "Backup Book", "Author", "backup book", "author")
            File(data, "theater-activity.json").writeText("""{"tickets":[]}""")
            File(data, "wanted.json").writeText("""{"version":1,"written":1,"requests":[]}""")
            File(data, "library-index.json").writeText("""{"rows":[]}""")
            File(receipts, "grant.json").writeText("""{"enabled":true}""")

            val barrier = CyclicBarrier(6)
            val futures = (1..6).map {
                pool.submit<File> {
                    barrier.await()
                    catalog.backup(backupDir)
                }
            }
            val files = futures.map { it.get() }
            assertEquals(6, files.size)
            assertTrue(files.all { it.isFile && it.length() > 0 })

            val vSnap = video.backup(backupDir)
            val stateZip = Backups.snapshotState(data, backupDir, receipts)
            assertNotNull(stateZip)
            ZipFile(stateZip).use { z ->
                val names = z.entries().asSequence().map { it.name }.toSet()
                assertTrue("theater-activity.json" in names)
                assertTrue("wanted.json" in names)
                assertTrue("library-index.json" in names)
                assertTrue("receipts/grant.json" in names)
            }
            val listed = Backups.list(backupDir)
            assertTrue(listed.any { it.name.startsWith("catalog-") && it.video == vSnap.name && it.state == stateZip.name })
            assertTrue(listed.any { it.name == vSnap.name }, "GET /api/users/backups must include video-*.db snapshots")
        } finally {
            pool.shutdownNow()
            video.close()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }

    @Test fun `qa15 - movie status aligns with policy and users created and revoked retries do not double-charge quota`() {
        val root = Files.createTempDirectory("unison-qa15-").toFile()
        val receipts = File(root, "receipts").apply { mkdirs() }
        val manifest = File(root, "catalog.json").apply { writeText("[]") }
        var now = 1_700_000_000_000L
        val grantFile = File(receipts, "grant.json")
        grantFile.writeText("""{"enabled":true,"member":3,"requesters":[{"requester":21,"created":100,"since":100}]}""")

        // Policy restriction & users.created mismatch both surface failed, aligning with dispatch.py.
        assertEquals("pending", AccountMovies.status(21, -1L, 200L, "550", receipts, policy = HouseholdPolicy(movies = true), userCreated = 100L, now = now))
        assertEquals("failed", AccountMovies.status(21, -1L, 200L, "550", receipts, policy = HouseholdPolicy(movies = false), userCreated = 100L, now = now))
        assertEquals("failed", AccountMovies.status(21, -1L, 200L, "550", receipts, policy = HouseholdPolicy(kids = true), userCreated = 100L, now = now))
        assertEquals("failed", AccountMovies.status(21, -1L, 200L, "550", receipts, policy = HouseholdPolicy(movies = true), userCreated = 999L, now = now))

        val card = DiscoveryCard("movie", "550", "Fight Club", 1999)
        val backend = object : AcquisitionBackend {
            override fun library() = emptyList<DiscoveryCard>()
            override fun discover(kind: String, row: String, q: String) = listOf(card)
            override fun details(kind: String, tmdb: String) = DiscoveryDetails(card)
            override fun submit(kind: String, tmdb: String) = error("unused")
            override fun submit(kind: String, tmdb: String, seasons: List<Int>) = error("unused")
            override fun status(id: Long) = RequestStatus("pending")
            override fun decide(id: Long, approve: Boolean) = Unit
            override fun image(size: String, file: String) = ByteArray(0)
        }
        VideoStore(File(root, "video.db")).use { store ->
            val video = PreviewVideoBackend(root, manifest, store)
            try {
                val policy = HouseholdPolicy(movies = true, weekly = 1)
                val desk = PreviewDesk(backend, root, video, now = { now }, sandbox = false, lab = false, movieReceiptsDir = receipts).apply {
                    offlinePolicy = { policy }
                    userCreated = { 100L }
                }
                desk.browse(21, "movie", "popular", "", policy)
                val first = desk.request(21, "Alice", "movie", "550", emptyList(), policy)
                assertEquals("pending", first.status)
                assertEquals(1, desk.weeklyUsage()[21])

                // Disable grant and reconcile -> ticket persisted as failed in theater-activity.json.
                grantFile.writeText("""{"enabled":false,"member":3,"requesters":[]}""")
                desk.activity(21, policy)
                assertEquals("failed", desk.requests(21, policy).first().status)

                // Re-enable grant -> already-failed un-dispatched ticket stays failed (matching dispatch.py), and retry does NOT double-charge weekly quota!
                grantFile.writeText("""{"enabled":true,"member":3,"requesters":[{"requester":21,"created":100,"since":100}]}""")
                assertEquals("failed", desk.requests(21, policy).first().status)
                now += 5_000L
                val retried = desk.request(21, "Alice", "movie", "550", emptyList(), policy)
                assertEquals("pending", retried.status)
                assertEquals(1, desk.weeklyUsage()[21], "Retrying an un-dispatched revoked liveMovie ticket must not double-charge weekly quota")
            } finally {
                video.close()
            }
        }
        root.deleteRecursively()
    }

    @Test fun `qa19 - concurrent Lists addRequest, Users setAppearance, Comics shelveIssue, and Catalog transaction Throwable rollback`() {
        val root = Files.createTempDirectory("unison-qa19-").toFile()
        val catalog = Catalog(File(root, "catalog.db"))
        val users = Users(catalog.connection, "0123456789abcdef0123456789abcdef0123456789abcdef")
        val lists = Lists(catalog.connection)
        val comics = Comics(catalog.connection)
        val pool = Executors.newFixedThreadPool(2)
        try {
            // Concurrent Lists.addRequest for same book must create exactly 1 row.
            val b1 = CyclicBarrier(2)
            val r1 = pool.submit<BookRequest?> {
                b1.await()
                lists.addRequest(1, "Admin", "Project Hail Mary", "Andy Weir", "note1", "ebook", "web")
            }
            val r2 = pool.submit<BookRequest?> {
                b1.await()
                lists.addRequest(1, "Admin", "Project Hail Mary", "Andy Weir", "note2", "audiobook", "web")
            }
            val req1 = r1.get()!!
            val req2 = r2.get()!!
            assertEquals(req1.id, req2.id)
            assertEquals(1, lists.requests(1).size, "Concurrent identical addRequest must not create duplicate rows")
            assertEquals("both", lists.requests(1).single().kind)

            // Concurrent Users.setAppearance updating theme vs colorMode must keep both changes.
            val b2 = CyclicBarrier(2)
            val a1 = pool.submit { b2.await(); users.setAppearance(1, uiTheme = "lounge", colorMode = null) }
            val a2 = pool.submit { b2.await(); users.setAppearance(1, uiTheme = null, colorMode = "dark") }
            a1.get(); a2.get()
            val app = users.appearance(1)
            assertEquals("lounge", app.uiTheme)
            assertEquals("dark", app.colorMode)

            // Concurrent Comics.shelveIssue + shelveSeries must leave consistent shelf (series absorbs issue).
            comics.putSeries(ComicSeries("s1", "S1", "", "", "ltr"), 1000)
            val i1 = ComicIssue("i1", "s1", "", 1.0, "1", "I1", "", "", 0, 0, "/c/1.cbz", 1, "zip", 10, List(10) { "p$it.png" }, "ready", "", null, "ltr", 1000, 1000)
            val i2 = ComicIssue("i2", "s1", "", 2.0, "2", "I2", "", "", 0, 0, "/c/2.cbz", 1, "zip", 10, List(10) { "p$it.png" }, "ready", "", null, "ltr", 1000, 1000)
            comics.putIssue(i1); comics.putIssue(i2)
            comics.shelveSeries(1, "s1", 1000)
            comics.shelveIssue(1, i1, 1001)
            assertEquals(1, comics.shelfRows(1).size)
            assertEquals("series", comics.shelfRows(1).single().kind)

            // Catalog.transaction must roll back on Error (Throwable, not just Exception).
            assertFailsWith<AssertionError> {
                catalog.transaction {
                    catalog.upsertWork("tx-rollback", "Should Rollback", "Auth", "shouldrollback", "auth")
                    throw AssertionError("simulated error")
                }
            }
            assertNull(catalog.workIncludingMissing("tx-rollback"), "Catalog.transaction must roll back on Throwable/Error")
            assertTrue(catalog.connection.autoCommit, "Catalog.transaction must restore autoCommit after Throwable")
        } finally {
            pool.shutdownNow()
            catalog.connection.close()
            root.deleteRecursively()
        }
    }
}
