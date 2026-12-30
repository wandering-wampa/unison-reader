package dev.unison.server.video

import kotlin.test.*
import org.json.JSONArray
import org.json.JSONObject

class PreviewChaptersTest {
    private fun chapter(start: Any, end: Any?, title: String? = null): JSONObject = JSONObject().apply {
        put("start_time", start)
        if (end != null) put("end_time", end)
        if (title != null) put("tags", JSONObject().put("title", title))
    }

    @Test fun sortsBoundsMergesDuplicatesAndInfersEnds() {
        val parsed = PreviewChapters.parse(JSONArray().put(chapter("60", "120", "Second"))
            .put(chapter("0", "", "Opening"))
            .put(chapter("60.2", "180", "Better duplicate")), 300_000)
        assertEquals(listOf("Opening", "Second"), parsed.map { it.title })
        assertEquals(0L, parsed[0].startMs)
        assertEquals(60_000L, parsed[0].endMs)
        assertEquals(60_000L, parsed[1].startMs)
        assertEquals(120_000L, parsed[1].endMs)
    }

    @Test fun malformedAndUntitledDataGetsBoundedHonestSeekPoints() {
        val parsed = PreviewChapters.parse(JSONArray().put("nope")
            .put(chapter("NaN", 10, "Bad"))
            .put(chapter("0", "", "")), 1_000_000)
        assertEquals(listOf("Beginning", "At 5:00", "At 10:00"), parsed.map { it.title })
        assertEquals(0L, parsed.first().startMs)
        assertEquals(1_000_000L, parsed.last().endMs)
        assertTrue(PreviewChapters.parse(null, 0).isEmpty())
    }

    @Test fun onlyClearRecapOpeningAndCreditsNamesCreateMarkers() {
        val chapters = listOf(
            VideoChapter("Previously On", 0, 90_000),
            VideoChapter("Studio Logo", 90_000, 110_000),
            VideoChapter("Title Sequence", 110_000, 200_000),
            VideoChapter("Credits", 5_000_000, 5_500_000),
            VideoChapter("Post Credits Scene", 5_500_000, 5_700_000),
        )
        val markers = PreviewChapters.markers(chapters, 5_700_000)
        assertEquals(listOf("recap", "intro", "credits"), markers.map { it.type })
        assertEquals(0L, markers.first().startMs)
        assertEquals(90_000L, markers.first().endMs)
        assertEquals(110_000L, markers[1].startMs)
        assertTrue(PreviewChapters.markers(listOf(VideoChapter("Previously On", 800_000, 820_000),
            VideoChapter("A recap of the concert", 0, 60_000)), 5_700_000).isEmpty())
        assertEquals(5_500_000L, markers.last().endMs)
        assertFalse(markers.last().final)
    }

    @Test fun recognizesRealCreditsLabelsForFeatureLengthMovies() {
        val markers = PreviewChapters.markers(listOf(
            VideoChapter("End Credits", 6_000_000, 7_500_000),
            VideoChapter("Credits", 7_500_000, 8_000_000),
        ), 8_000_000)
        assertEquals(2, markers.size)
        assertTrue(markers.all { it.type == "credits" })
        assertTrue(markers.last().final)
    }
}
