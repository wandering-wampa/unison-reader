package dev.unison.server

import dev.unison.server.video.PreviewActor
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.*

class PreviewResolverTest {
    private class Fake : AcquisitionBackend {
        var cards = listOf(DiscoveryCard("movie", "42", "A Story", 2024, "Synopsis",
            "/api/video/acquisition/image/w342/poster.jpg", genres = listOf("Drama"), rating = "PG"))
        var fail = false
        var searchFail = false
        var discovers = 0
        var detailCalls = 0
        var seasonCalls = 0
        var episodes = listOf(DiscoveryEpisode(1, 1, "Pilot", "First story", "/api/video/acquisition/image/w1280/still.jpg"))
        override fun library() = error("Unexpected library call")
        override fun discover(kind: String, row: String, q: String): List<DiscoveryCard> { discovers++; check(!searchFail); return cards }
        override fun details(kind: String, tmdb: String): DiscoveryDetails {
            detailCalls++
            check(!fail)
            return DiscoveryDetails(cards.single { it.tmdb == tmdb && it.kind == kind },
                cast = listOf(PreviewActor("Actor", "Character", null)), directors = listOf("Director"),
                trailer = "https://www.youtube.com/watch?v=abcdefghijk")
        }
        override fun season(tmdb: String, number: Int): List<DiscoveryEpisode> { seasonCalls++; check(!fail); return episodes.filter { it.season == number } }
        override fun submit(kind: String, tmdb: String): Long = error("Unexpected request")
        override fun status(id: Long): RequestStatus = error("Unexpected status")
        override fun image(size: String, file: String): ByteArray = error("Unexpected artwork fetch")
    }

    private fun row(kind: String = "movie", path: String = "Movies/A Story (2024)/old.mkv") = JSONObject()
        .put("kind", kind).put("tmdb", "42").put("title", "A Story").put("year", 2024)
        .put("overview", "Saved overview").put("collection", "Saved collection").put("path", path)
        .put("genres", JSONArray(listOf("Drama"))).put("season", 1).put("episode", 1)

    @Test fun exactTitleYearProducesRichMetadata() {
        val fake = Fake()
        val result = PreviewResolver(fake, JSONArray()).resolve("Movies/A.Story.2024.1080p.mkv", null).single()
        assertEquals("42", result.getString("tmdb"))
        assertEquals("Synopsis", result.getString("overview"))
        assertEquals("Drama", result.getJSONArray("genres").getString(0))
        assertEquals("Actor", result.getJSONArray("cast").getJSONObject(0).getString("name"))
        assertEquals("abcdefghijk", result.getString("trailerKey"))
        assertFalse(result.getBoolean("needsMetadata"))
        assertFalse(result.has("path"))
    }

    @Test fun ambiguousTitlesWrongYearsAndLooseMatchesAreRejected() {
        val fake = Fake()
        fake.cards = fake.cards + fake.cards.single().copy(tmdb = "43", year = 2020)
        assertTrue(PreviewResolver(fake, JSONArray()).resolve("Movies/A Story.mkv", null).isEmpty())
        assertTrue(PreviewResolver(fake, JSONArray()).resolve("Movies/A Story (2023).mkv", null).isEmpty())
        assertTrue(PreviewResolver(fake, JSONArray()).resolve("Movies/Story (2024).mkv", null).isEmpty())
        assertEquals(0, fake.detailCalls)
    }

    @Test fun explicitTagBypassesSearchAndConflictingTagsAreRejected() {
        val fake = Fake()
        val resolver = PreviewResolver(fake, JSONArray())
        assertEquals("42", resolver.resolve("Movies/Different name {tmdb-42}/file.mkv", null).single().getString("tmdb"))
        assertEquals(0, fake.discovers)
        assertTrue(resolver.resolve("Movies/A {tmdb-42}/B {tmdb-43}.mkv", null).isEmpty())
    }

    @Test fun alternateMovieVersionUsesOnlyExactKnownFolder() {
        val fake = Fake().apply { fail = true }
        val resolver = PreviewResolver(fake, JSONArray().put(row()))
        val result = resolver.resolve("Movies/A Story (2024)/new-2160p.mkv", null).single()
        assertEquals("Saved collection", result.getString("collection"))
        assertFalse(result.getBoolean("needsMetadata"))
        assertEquals(0, fake.discovers)
        assertEquals(0, fake.detailCalls)
        assertTrue(resolver.resolve("Movies/A Story Other/new.mkv", null).isEmpty())
    }

    @Test fun newSeasonUsesKnownShowWithoutCopyingSiblingEpisodeText() {
        val fake = Fake().apply { episodes = listOf(DiscoveryEpisode(2, 3, "Third", "Third summary")) }
        val old = row("episode", "TV/A Story (2024)/Season 01/S01E01.mkv").put("episodeTitle", "Pilot").put("summary", "Pilot text")
        val result = PreviewResolver(fake, JSONArray().put(old))
            .resolve("TV/A Story (2024)/Season 02/A Story - S02E03.mkv", null).single()
        assertEquals(2, result.getInt("season"))
        assertEquals(3, result.getInt("episode"))
        assertEquals("Third", result.getString("episodeTitle"))
        assertEquals("Third summary", result.getString("summary"))
        assertFalse(result.getBoolean("needsMetadata"))
        assertEquals(0, fake.discovers)
        assertEquals(0, fake.detailCalls)
        assertEquals(1, fake.seasonCalls)
    }

    @Test fun multiEpisodeAndCrossNotationShareCachedSeasonMetadata() {
        val fake = Fake().apply {
            cards = listOf(cards.single().copy(kind = "show"))
            episodes = (1..3).map { DiscoveryEpisode(1, it, "Title $it") }
        }
        val resolver = PreviewResolver(fake, JSONArray())
        val rows = resolver.resolve("TV/A Story (2024)/Season 01/S01E01-E03.mkv", null)
        assertEquals(listOf(1, 2, 3), rows.map { it.getInt("episode") })
        assertEquals("Title 2", resolver.resolve("TV/A Story (2024)/1x02.mp4", null).single().getString("episodeTitle"))
        assertEquals(1, fake.seasonCalls)
        assertTrue(resolver.resolve("TV/A Story (2024)/S01E03-E01.mkv", null).isEmpty())
    }

    @Test fun failedDetailsRetainIdentityAndRetryPreservesTechnicalFields() {
        val fake = Fake().apply { fail = true }
        val partial = PreviewResolver(fake, JSONArray()).resolve("Movies/A Story (2024).mkv", null).single()
        assertTrue(partial.getBoolean("needsMetadata"))
        partial.put("path", "Movies/A Story (2024).mkv").put("width", 1920).put("size", 1234).put("collection", "Saved")
        fake.fail = false
        val enriched = PreviewResolver(fake, JSONArray()).enrich(partial)
        assertFalse(enriched.getBoolean("needsMetadata"))
        assertEquals(1920, enriched.getInt("width"))
        assertEquals(1234, enriched.getInt("size"))
        assertEquals("Saved", enriched.getString("collection"))
        assertTrue(partial.getBoolean("needsMetadata"))
    }

    @Test fun searchAndUnseededExplicitIdFailuresPropagateForScannerRetry() {
        val fake = Fake().apply { searchFail = true }
        assertFailsWith<IllegalStateException> {
            PreviewResolver(fake, JSONArray()).resolve("Movies/A Story (2024).mkv", null)
        }
        fake.searchFail = false
        fake.fail = true
        assertFailsWith<IllegalStateException> {
            PreviewResolver(fake, JSONArray()).resolve("Movies/Anything {tmdb-42}/file.mkv", null)
        }
    }

    @Test fun alternateEpisodeVersionReusesExactEpisodeMetadataWithoutLookup() {
        val fake = Fake().apply { fail = true; searchFail = true }
        val saved = row("episode", "TV/A Story/Season 01/S01E01.mkv").put("episodeTitle", "Pilot").put("summary", "Original")
        val result = PreviewResolver(fake, JSONArray().put(saved)).resolve("TV/A Story/Season 01/A Story S01E01 2160p.mkv", null).single()
        assertEquals("Pilot", result.getString("episodeTitle"))
        assertEquals("Original", result.getString("summary"))
        assertEquals(0, fake.discovers + fake.detailCalls + fake.seasonCalls)
    }

    @Test fun missingEpisodeMetadataIsRetryableAndRetainsShowOverview() {
        val fake = Fake().apply { episodes = emptyList() }
        val previous = row("episode", "TV/A Story/Season 01/S01E01.mkv").put("episodeTitle", "Pilot")
        val result = PreviewResolver(fake, JSONArray().put(previous)).resolve("TV/A Story/Season 02/S02E01.mkv", null).single()
        assertEquals("Episode 1", result.getString("episodeTitle"))
        assertFalse(result.has("summary"))
        assertEquals("Saved overview", result.getString("overview"))
        assertTrue(result.getBoolean("needsMetadata"))
    }

    @Test fun conflictingFolderIdentitiesAndUnsafePathsAreRejected() {
        val fake = Fake()
        val resolver = PreviewResolver(fake, JSONArray().put(row()).put(row().put("tmdb", "43")))
        assertTrue(resolver.resolve("Movies/A Story (2024)/new.mkv", null).isEmpty())
        listOf("Movies/../A Story (2024).mkv", "/Movies/A Story (2024).mkv", "TV/A Story/S01E00.mkv", "Movies/A Story.txt").forEach {
            assertTrue(resolver.resolve(it, null).isEmpty(), it)
        }
        assertEquals(0, fake.discovers)
        assertEquals(0, fake.detailCalls)
    }
}
