package dev.unison.server

import java.io.File
import java.nio.file.Files
import dev.homescreenreader.Track
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlin.test.*

/** What Home offers to carry on with: the ebook last read, the audiobook last listened to and the comic issue, newest first. */
class ContinueTest {
    private val now = 1_000_000_000_000L
    private val hour = 3_600_000L

    private class Env(val catalog: Catalog, val users: Users, val stats: Stats, val comics: Comics) {
        var next = 0
        fun add(id: String, ebook: Boolean, audio: Boolean, audioCover: Boolean = false, passages: Int = 100, duration: Long = 1_000_000) {
            catalog.upsertWork(id, "Title $id", "Author", "title$id", "author")
            if (ebook) catalog.setEbook(id, "/e/$id.epub", "epub", 1, null, passages)
            if (audio) catalog.setAudio(id, "/a/$id", 1, "", listOf(Track("/a/$id/1.mp3", "1", duration)), emptyList(), null)
            if (audioCover) catalog.setAudioCover(id, "/a/$id/cover.jpg")
        }
        /** Shelves the work as reading and gives it a place saved at `updated`. */
        fun place(id: String, passage: Int, audio: Long, updated: Long, state: String = "reading") {
            users.shelve(1, id, state, null)
            catalog.setPosition(1, id, "d", Position(passage, audio))
            catalog.connection.prepareStatement("UPDATE positions_v2 SET updated = ? WHERE user = 1 AND work = ?").use { it.setLong(1, updated); it.setString(2, id); it.executeUpdate() }
        }
        fun session(id: String, kind: String, ended: Long) { stats.record(1, "d", listOf(SessionIn(id, kind, ended - 60_000, ended))) }
        fun comic(page: Int, updated: Long): String {
            comics.putSeries(ComicSeries("s1", "Night Owl", "", "", "ltr"), updated)
            val i = ComicIssue("i1", "s1", "", 1.0, "1", "", "", "", 0, 0, "/c/1.cbz", 1, "cbz", 8, List(8) { "p$it.png" }, "ready", "", null, "ltr", updated, updated)
            comics.putIssue(i)
            comics.clearPlaces(1)
            comics.savePlace(1, i, "d", "", page, null, updated)
            return i.id
        }
        fun answer(withComics: Boolean = true) = Continue.forUser(1, catalog, users, stats, if (withComics) comics else null)
    }

    private fun env(block: (Env) -> Unit) {
        val dir = Files.createTempDirectory("unison-continue-").toFile()
        val catalog = Catalog(File(dir, "catalog.db"))
        try {
            val users = Users(catalog.connection, "0123456789abcdef0123456789abcdef0123456789abcdef")
            block(Env(catalog, users, Stats(catalog.connection, ZoneOffset.UTC) { now }, Comics(catalog.connection)))
        } finally { catalog.connection.close(); dir.deleteRecursively() }
    }

    private fun kinds(a: ContinueAnswer) = a.items.map { it.kind }

    @Test fun `nothing in progress gives an empty list`() = env { e ->
        e.add("a", ebook = true, audio = false)
        e.users.shelve(1, "a", "reading", null)
        assertTrue(e.answer().items.isEmpty())
    }

    @Test fun `one kind gives one reading item`() = env { e ->
        e.add("a", ebook = true, audio = false, passages = 200)
        e.place("a", 50, 0, now - hour)
        val a = e.answer()
        assertEquals(listOf("reading"), kinds(a))
        val item = a.items.single()
        assertEquals(now - hour, item.updated)
        assertEquals("/api/works/a/cover", item.cover)
        assertEquals(25, item.book!!.percent)
        assertEquals(now - hour, item.book!!.readAt); assertEquals(0, item.book!!.listenAt)
        assertNull(item.comic)
    }

    @Test fun `two kinds on different works come newest first`() = env { e ->
        e.add("book", ebook = true, audio = false); e.add("tape", ebook = false, audio = true, duration = 1000)
        e.place("book", 10, 0, now - 3 * hour); e.place("tape", 0, 500, now - hour)
        val a = e.answer()
        assertEquals(listOf("listening", "reading"), kinds(a))
        assertEquals(50, a.items[0].book!!.percent)
        e.place("book", 10, 0, now - hour / 2)
        assertEquals(listOf("reading", "listening"), kinds(e.answer()))
    }

    @Test fun `three kinds with a comic are ordered by their times in any permutation`() = env { e ->
        e.add("book", ebook = true, audio = false); e.add("tape", ebook = false, audio = true)
        val times = listOf(now - 3 * hour, now - 2 * hour, now - hour)
        val orders = listOf(listOf(0, 1, 2), listOf(2, 0, 1), listOf(1, 2, 0), listOf(2, 1, 0))
        for (o in orders) {
            val t = o.map { times[it] }
            e.place("book", 10, 0, t[0]); e.place("tape", 0, 500, t[1]); e.comic(3, t[2])
            val a = e.answer()
            assertEquals(3, a.items.size)
            assertEquals(a.items.map { it.updated }.sortedDescending(), a.items.map { it.updated })
            assertEquals(t.sortedDescending(), a.items.map { it.updated })
            assertEquals("comic", a.items.first { it.updated == t[2] }.kind)
            assertEquals("/api/comics/issues/i1/cover", a.items.first { it.kind == "comic" }.cover)
            assertEquals("i1", a.items.first { it.kind == "comic" }.comic!!.issue)
        }
    }

    @Test fun `a paired book newest in both is offered once as both`() = env { e ->
        e.add("pair", ebook = true, audio = true)
        e.place("pair", 10, 500, now - hour)
        val a = e.answer()
        assertEquals(listOf("both"), kinds(a))
        assertEquals(now - hour, a.items.single().updated)
        assertEquals("/api/works/pair/cover", a.items.single().cover)
    }

    @Test fun `a paired book listened to and another ebook read more recently give listening and reading`() = env { e ->
        e.add("pair", ebook = true, audio = true); e.add("other", ebook = true, audio = false)
        e.place("pair", 10, 500, now - 5 * hour)
        e.session("pair", "read", now - 4 * hour)
        e.session("pair", "listen", now - 2 * hour)
        e.place("other", 5, 0, now - 3 * hour)
        val a = e.answer()
        assertEquals(listOf("listening", "reading"), kinds(a))
        assertEquals("pair", a.items[0].book!!.work); assertEquals(now - 2 * hour, a.items[0].updated)
        assertEquals("other", a.items[1].book!!.work); assertEquals(now - 3 * hour, a.items[1].updated)
    }

    @Test fun `a paired book with only listening sessions keeps both buttons`() = env { e ->
        e.add("pair", ebook = true, audio = true)
        e.place("pair", 10, 500, now - 5 * hour)
        e.session("pair", "listen", now - hour)
        val item = e.answer().items.single()
        assertEquals("both", item.kind)
        assertEquals(now - hour, item.updated)
        assertEquals(0, item.book!!.readAt); assertEquals(now - hour, item.book!!.listenAt)
    }

    @Test fun `finished and never begun books are not offered`() = env { e ->
        e.add("done", ebook = true, audio = false); e.add("fresh", ebook = true, audio = false); e.add("on", ebook = true, audio = false)
        e.place("done", 90, 0, now - hour, state = "finished")
        e.users.shelve(1, "fresh", "reading", null)
        e.place("on", 3, 0, now - 2 * hour)
        assertEquals(listOf("on"), e.answer().items.map { it.book!!.work })
    }

    @Test fun `times lists every begun unfinished book, winners or not`() = env { e ->
        e.add("win", ebook = true, audio = false); e.add("lose", ebook = true, audio = false); e.add("done", ebook = true, audio = false); e.add("fresh", ebook = true, audio = false)
        e.place("win", 10, 0, now - hour); e.place("lose", 5, 0, now - 3 * hour); e.place("done", 90, 0, now - hour, state = "finished")
        e.users.shelve(1, "fresh", "reading", null)
        assertEquals(mapOf("win" to now - hour, "lose" to now - 3 * hour), e.answer().times.associate { it.work to it.readAt })
    }

    @Test fun `with comics off the books are answered and there is no comic item`() = env { e ->
        e.add("book", ebook = true, audio = false)
        e.place("book", 10, 0, now - hour)
        e.comic(3, now)
        val a = e.answer(withComics = false)
        assertEquals(listOf("reading"), kinds(a))
    }

    @Test fun `the cover is the audio cover for a listening item that has one`() = env { e ->
        e.add("tape", ebook = false, audio = true, audioCover = true); e.add("plain", ebook = false, audio = true)
        e.place("tape", 0, 5, now - hour); e.place("plain", 0, 5, now - 2 * hour)
        val covers = e.answer().items.associate { it.book!!.work to it.cover }
        assertEquals("/api/works/tape/cover?kind=audio", covers["tape"])
        e.place("tape", 0, 5, now - 3 * hour)
        assertEquals("/api/works/plain/cover", e.answer().items.single().cover)
    }

    @Test fun `three shelved books are loaded together and a percent rounds down`() = env { e ->
        e.add("a", ebook = true, audio = false, passages = 36); e.add("b", ebook = false, audio = true, duration = 300)
        e.add("c", ebook = true, audio = false, passages = 36)
        e.place("a", 5, 0, now - hour); e.place("b", 0, 299, now - 2 * hour); e.place("c", 30, 0, now - 3 * hour)
        val a = e.answer(withComics = false)
        assertEquals(listOf("reading", "listening"), kinds(a))
        assertEquals(listOf("a", "b"), a.items.map { it.book!!.work })
        assertEquals(13, a.items[0].book!!.percent)
        assertEquals(99, a.items[1].book!!.percent)
        assertEquals(setOf("a", "b", "c"), a.times.map { it.work }.toSet())
    }

    @Test fun `the comics continue answer keeps its shape`() {
        val json = Json.encodeToString(ComicContinue.serializer(), ComicContinue(null))
        assertEquals("""{"item":null}""", json)
        val item = ComicContinueItem("i", "s", "S", "1", "T", "W", 2, 8, 5)
        assertEquals("""{"item":{"issue":"i","series":"s","seriesName":"S","numberLabel":"1","title":"T","writers":"W","page":2,"pages":8,"updated":5}}""", Json.encodeToString(ComicContinue.serializer(), ComicContinue(item)))
    }
}
