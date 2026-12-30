package dev.unison.server

import java.io.File
import java.nio.file.Files
import kotlin.test.*
import org.json.JSONObject

class AcquisitionTest {
    @Test fun artworkUsesImageSignatureEvenForMisnamedCacheEntries() {
        assertEquals("image/jpeg", artworkType(byteArrayOf(-1, -40, -1, -32)).toString())
        assertEquals("image/png", artworkType(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)).toString())
        assertEquals("image/webp", artworkType("RIFF1234WEBPVP8 ".encodeToByteArray()).toString())
        for (invalid in listOf("", "RIFF1234WAVE", "<svg/>", "https://example.org/poster.jpg")) {
            assertFailsWith<IllegalStateException> { artworkType(invalid.encodeToByteArray()) }
        }
    }

    private class FakeBackend : AcquisitionBackend {
        val movie = DiscoveryCard("movie", "42", "North", 2024)
        var owned = emptyList<DiscoveryCard>()
        var state = RequestStatus("requested")
        val submissions = mutableListOf<Pair<String, String>>()

        override fun library() = owned
        override fun discover(kind: String, row: String, q: String) = listOf(movie)
        override fun submit(kind: String, tmdb: String): Long {
            submissions.add(kind to tmdb)
            return 17L
        }
        override fun status(id: Long): RequestStatus {
            assertEquals(17L, id)
            return state
        }
        override fun image(size: String, file: String): ByteArray = error("Unexpected image request")
    }

    private fun withData(test: (File) -> Unit) {
        val data = Files.createTempDirectory("unison-acquisition").toFile()
        try {
            test(data)
        } finally {
            data.deleteRecursively()
        }
    }

    @Test
    fun onlyExactPlaybackMatchesOfferTheaterLinks() = withData { data ->
        val backend = FakeBackend()
        val service = AcquisitionService(backend, data) { setOf("movie:tmdb:42", "show:tmdb:43") }
        val card = service.browse(1, "movie", "popular", "").single()
        assertEquals("movie:tmdb:42", card.playId)
        assertEquals("available", service.request(1, "movie", "42").status)
        assertTrue(backend.submissions.isEmpty())
    }

    @Test
    fun mapsApprovalProgressAndImport() {
        val ask = JSONObject().put("state", "asked")
        assertEquals(RequestStatus("pending"), HolyArrs.parseStatus(ask))
        val download = JSONObject().put("phase", "downloading").put("progress", 0.419)
        ask.put("state", "approved").put("download", download)
        assertEquals(RequestStatus("downloading", 42), HolyArrs.parseStatus(ask))
        download.put("phase", "importing")
        assertEquals(RequestStatus("processing"), HolyArrs.parseStatus(ask))
        download.put("phase", "needs_a_decision")
        assertEquals(RequestStatus("review"), HolyArrs.parseStatus(ask))
        assertEquals(RequestStatus("declined"), HolyArrs.parseStatus(ask.put("state", "turned_down")))
    }

    @Test
    fun videoDefaultsToAcquisitionOff() = withData { data ->
        val config = Config(data, data, data, File(data, "model"), "test", 1, 0,
            videoBackend = "folder", videoFolder = data)
        assertNotNull(VideoService.open(config)).use { assertNull(it.acquisition) }
    }

    @Test
    fun undiscoveredTitleCannotBeSubmitted() = withData { data ->
        val backend = FakeBackend()
        val service = AcquisitionService(backend, data)
        assertFails { service.request(1, "movie", "42") }
        assertTrue(backend.submissions.isEmpty())
    }

    @Test
    fun duplicateRequestsShareOneSubmissionAndEachUserHasTheirOwnHistory() = withData { data ->
        val backend = FakeBackend()
        val service = AcquisitionService(backend, data)
        service.browse(1, "movie", "popular", "")
        service.request(1, "movie", "42")
        service.request(1, "movie", "42")
        assertEquals("North", service.requests(1).single().title)
        assertTrue(service.requests(2).isEmpty())

        service.browse(2, "movie", "popular", "")
        service.request(2, "movie", "42")
        assertEquals(listOf("movie" to "42"), backend.submissions)
        backend.state = RequestStatus("downloading", 64)
        val reopened = AcquisitionService(backend, data)
        for (user in listOf(1L, 2L)) {
            val card = reopened.requests(user).single()
            assertEquals("downloading", card.status)
            assertEquals(64, card.progress)
        }
    }

    @Test
    fun availableTitlesSkipSubmissionAndLibraryFiltersByKindAndTitle() = withData { data ->
        val backend = FakeBackend()
        backend.owned = listOf(
            backend.movie.copy(status = "available"),
            DiscoveryCard("movie", "43", "South", status = "available"),
            DiscoveryCard("tv", "44", "North Coast", status = "available"),
        )
        val service = AcquisitionService(backend, data)
        val matches = service.browse(1, "movie", "library", "north")
        assertEquals("42", matches.single().tmdb)
        service.browse(1, "movie", "popular", "")
        assertEquals("available", service.request(1, "movie", "42").status)
        assertTrue(backend.submissions.isEmpty())
    }
}
