package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ContinueRulesTest {
    private val hour = 3_600_000L
    private val now = 1_800_000_000_000L

    private fun c(id: String, ebook: Boolean, audio: Boolean, passage: Boolean = ebook, place: Boolean = audio, read: Long = 0, listen: Long = 0) =
        ContinueRules.Candidate(id, ebook, audio, passage, place, read, listen)

    private fun kinds(items: List<ContinueRules.Item>) = items.map { it.kind }

    @Test fun nothingBegunGivesNothing() {
        assertTrue(ContinueRules.pick(emptyList()).isEmpty())
        assertTrue(ContinueRules.pick(listOf(c("a", true, false, passage = false, read = now))).isEmpty())
    }

    @Test fun oneKindGivesOneReadingItem() {
        val items = ContinueRules.pick(listOf(c("a", true, false, read = now - hour)))
        assertEquals(listOf("reading"), kinds(items))
        assertEquals(now - hour, items.single().updated)
    }

    @Test fun twoKindsOnDifferentWorks() {
        val items = ContinueRules.pick(listOf(c("book", true, false, read = now - 3 * hour), c("tape", false, true, listen = now - hour)))
        assertEquals(listOf("reading", "listening"), kinds(items))
        assertEquals(listOf("book", "tape"), items.map { it.id })
    }

    @Test fun largestTimeWinsInEachKind() {
        val items = ContinueRules.pick(listOf(
            c("old", true, false, read = now - 5 * hour), c("new", true, false, read = now - hour),
            c("tape", false, true, listen = now - 2 * hour)))
        assertEquals(listOf("new", "tape"), items.map { it.id })
    }

    @Test fun aPairedBookNewestInBothIsOneBoth() {
        val items = ContinueRules.pick(listOf(c("pair", true, true, read = now - hour, listen = now - hour)))
        assertEquals(listOf("both"), kinds(items))
        assertEquals(now - hour, items.single().updated)
    }

    @Test fun aPairedBookListenedToAndAnotherEbookReadMoreRecently() {
        val items = ContinueRules.pick(listOf(
            c("pair", true, true, read = now - 4 * hour, listen = now - 2 * hour),
            c("other", true, false, read = now - 3 * hour)))
        assertEquals(listOf("other", "pair"), items.map { it.id })
        assertEquals(listOf("reading", "listening"), kinds(items))
        assertEquals(now - 3 * hour, items[0].updated); assertEquals(now - 2 * hour, items[1].updated)
    }

    @Test fun aPairedBookWithOnlyListeningKeepsBothButtons() {
        val items = ContinueRules.pick(listOf(c("pair", true, true, listen = now - hour)))
        assertEquals(listOf("both"), kinds(items))
        assertEquals(now - hour, items.single().updated)
    }

    @Test fun aSingleFormatBookIsNeverBoth() {
        assertEquals(listOf("listening"), kinds(ContinueRules.pick(listOf(c("tape", false, true, listen = now)))))
        assertEquals(listOf("reading"), kinds(ContinueRules.pick(listOf(c("book", true, false, read = now)))))
    }

    @Test fun aTimeCountsOnlyWithAFormatAndAPlaceInIt() {
        val items = ContinueRules.pick(listOf(c("pair", true, true, passage = false, place = true, read = now, listen = now - hour)))
        assertEquals(listOf("listening"), kinds(items))
    }

    @Test fun continueBooksParsesRemoteBookItemsAndSkipsComics() {
        val json = """
            {
              "items": [
                {"kind":"listening","updated":200,"book":{"work":"w1","title":"Book One","author":"Author A","hasEbook":true,"hasAudio":true,"audioCover":true,"passage":100,"passages":200,"audio":50000,"duration":100000,"percent":50,"readAt":0,"listenAt":200},"comic":null},
                {"kind":"reading","updated":150,"book":{"work":"w2","title":"Book Two","author":"Author B","hasEbook":true,"hasAudio":false,"audioCover":false,"passage":10,"passages":1000,"audio":0,"duration":0,"percent":1,"readAt":150,"listenAt":0},"comic":null},
                {"kind":"comic","updated":100,"book":null,"comic":{"issue":"c1"}}
              ]
            }
        """.trimIndent()
        val books = ServerClient.continueBooks(json)
        assertEquals(listOf("w1", "w2"), books.map { it.work })
        assertEquals(true, books[0].audioCover)
        assertEquals(50000L, books[0].audio)
        assertEquals(150L, books[1].readAt)

        val picked = ContinueRules.pick(books.map { ContinueRules.Candidate(it.work, it.hasEbook, it.hasAudio, it.passage > 0, it.audio > 0, it.readAt, it.listenAt) })
        assertEquals(listOf("w2", "w1"), picked.map { it.id })
        assertEquals(listOf("reading", "listening"), kinds(picked))
    }
}
