package dev.unison.server

import kotlin.test.*

/** What a comic's file name says, in the shapes found in real libraries (the series names here are made up). */
class ComicNamesTest {
    private class Case(val file: String, val series: String, val number: Double?, val label: String, val title: String)

    private val cases = listOf(
        Case("Night Owl 001 (2024).cbz", "Night Owl", 1.0, "1", ""),
        Case("Night Owl 004 (2025) (Webrip) (Group-Tag).cbz", "Night Owl", 4.0, "4", ""),
        Case("Night Owl #006 (Writer Name, 2025).cbz", "Night Owl", 6.0, "6", ""),
        Case("Night Owl 006.cbz", "Night Owl", 6.0, "6", ""),
        Case("Night Owl v03 - A Subtitle (2013) (Color Edition).cbr", "Night Owl", 3.0, "3", "A Subtitle"),
        Case("Night Owl v04 (2016) (Digital) (Tag).cbz", "Night Owl", 4.0, "4", ""),
        Case("Night Owl - Vol 001 The Early Years (2012) (Digital).cbr", "Night Owl", 1.0, "1", "The Early Years"),
        Case("Night Owl - A Subtitle v19 (2001) (Digital).cbr", "Night Owl", 19.0, "19", "A Subtitle"),
        Case("Other Press - Night Owl 03 (of 4) (1997).cbz", "Night Owl", 3.0, "3", ""),
        Case("Night Owl - 103.cbz", "Night Owl", 103.0, "103", ""),
        Case("Night Owl 012.5 (2020).cbz", "Night Owl", 12.5, "12.5", ""),
        Case("Night Owl - Omnibus v01 (2019) (Photo cover ONLY).cbr", "Night Owl", 1.0, "1", "Omnibus"),
        Case("Night Owl - Introduction (2008) (Digital).cbr", "Night Owl", null, "", "Introduction"),
        Case("Story Arc - Night Owl 3.cbz", "Night Owl", 3.0, "3", ""),
        Case("Night Owl 2099 001 (1992).cbz", "Night Owl 2099", 1.0, "1", ""),
        Case("Night Owl Vol. 003.cbz", "Night Owl", 3.0, "3", ""),
        Case("Night Owl [Digital] 007 [Group].cbr", "Night Owl", 7.0, "7", ""),
        Case("Night Owl 000.cbz", "Night Owl", 0.0, "0", ""),
    )

    @Test fun `file names give the series, the number as written, and the title`() {
        assertTrue(cases.size >= 15)
        for (c in cases) {
            val p = ComicNames.parse(c.file)
            assertEquals(c.series, p.series, "series of ${c.file}")
            assertEquals(c.number, p.number, "number of ${c.file}")
            assertEquals(c.label, p.label, "label of ${c.file}")
            assertEquals(c.title, p.title, "title of ${c.file}")
        }
    }

    @Test fun `a year in brackets is never the number`() {
        assertNull(ComicNames.parse("Night Owl (2024).cbz").number)
        assertEquals(5.0, ComicNames.parse("Night Owl 005 (2024).cbz").number)
    }

    @Test fun `a series folder's trailing years move to the year`() {
        assertEquals("Night Owl" to "2020", ComicNames.splitYear("Night Owl (2020)"))
        assertEquals("Night Owl" to "2020-2023", ComicNames.splitYear("Night Owl (2020-2023)"))
        assertEquals("Night Owl" to "", ComicNames.splitYear("Night Owl"))
        assertEquals("Night (Owl)" to "", ComicNames.splitYear("Night (Owl)"))
    }

    @Test fun `ComicInfo gives the fields used and rtl for manga`() {
        val xml = """<?xml version="1.0"?><ComicInfo><Series>Other</Series><Number>012.5</Number><Title>The Title</Title><Summary>A summary.</Summary><Writer>Ann Writer</Writer><Year>2021</Year><Month>3</Month><Manga>YesAndRightToLeft</Manga></ComicInfo>"""
        val info = assertNotNull(ComicNames.parseInfo(xml.toByteArray()))
        assertEquals("012.5", info.number); assertEquals("The Title", info.title); assertEquals("A summary.", info.summary)
        assertEquals("Ann Writer", info.writers); assertEquals(2021, info.year); assertEquals(3, info.month); assertTrue(info.manga)
        assertFalse(assertNotNull(ComicNames.parseInfo("<ComicInfo><Manga>No</Manga></ComicInfo>".toByteArray())).manga)
        assertNull(ComicNames.parseInfo("not xml".toByteArray()))
    }
}
