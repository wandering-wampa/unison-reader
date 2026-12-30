package dev.unison.server

import dev.homescreenreader.Track
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlin.test.*

class PodcastsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val now = 1_700_000_000_000L
    private val hour = 3_600_000L

    private fun withTemp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("unison-podcasts-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `scanner groups seasons under one show in canonical order and supports flat shows`() = withTemp { dir ->
        val root = File(dir, "podcasts").apply { mkdirs() }
        val s1 = File(root, "The Magnus Archives/Season 1").apply { mkdirs() }
        val s2 = File(root, "The Magnus Archives/Season 2").apply { mkdirs() }
        File(s1, "metadata.json").writeText("""{"title":"The Magnus Archives - Season 1","author":"Rusty Quill","genres":["Horror Podcast"]}""")
        File(s1, "MAG002 Do Not Open.mp3").writeBytes(ByteArray(128))
        File(s1, "MAG001 Angler Fish.mp3").writeBytes(ByteArray(128))
        File(s2, "MAG041 Too Deep.mp3").writeBytes(ByteArray(128))
        File(s2, "MAG042 Grifter's Bone.mp3").writeBytes(ByteArray(128))

        val flat = File(root, "Short Stories").apply { mkdirs() }
        File(flat, "02 - Second.mp3").writeBytes(ByteArray(64))
        File(flat, "01 - First.mp3").writeBytes(ByteArray(64))

        val catalog = Catalog(File(dir, "catalog.db"))
        try {
            val podcasts = Podcasts(catalog.connection)
            val coversDir = File(dir, "podcast-covers").apply { mkdirs() }
            var lookups = 0
            val scanner = PodcastScanner(
                root = root,
                podcasts = podcasts,
                catalog = catalog,
                coversDir = coversDir,
                prober = { f ->
                    PodcastScanner.ProbedEpisode(
                        duration = 600_000L,
                        title = PodcastScanner.cleanEpisodeTitle(f.nameWithoutExtension),
                        artist = if (f.parentFile.parentFile.name == "The Magnus Archives") "Rusty Quill" else "Host",
                    )
                },
                artExtractor = { _, _ -> false },
                lookupFn = { title, _ ->
                    lookups++
                    PodcastLookupHit(title, "Rusty Quill", listOf("Fiction", "Horror"), "https://is1-ssl.mzstatic.com/fake.jpg")
                },
                coverFetcher = { _, target ->
                    target.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(1200))
                    target
                },
                allowOnlineLookup = true,
                clock = { now },
            )
            assertTrue(scanner.scan() > 0)
            assertEquals(2, lookups)
            // Second scan should not re-query lookup or mutate unchanged files.
            assertEquals(0, scanner.scan())
            assertEquals(2, lookups)

            val shows = podcasts.visibleShows()
            assertEquals(2, shows.size)
            val mag = shows.first { it.title == "The Magnus Archives" }
            assertEquals("Rusty Quill", mag.author)
            assertNotNull(mag.coverPath)
            assertTrue(File(mag.coverPath!!).isFile)

            val eps = podcasts.episodes(mag.id)
            assertEquals(4, eps.size)
            assertEquals(listOf("Angler Fish", "Do Not Open", "Too Deep", "Grifter's Bone"), eps.map { it.title })
            assertEquals(listOf("Season 1", "Season 1", "Season 2", "Season 2"), eps.map { it.season })
            assertEquals(listOf(0, 1, 2, 3), eps.map { it.sortIndex })

            val shortShow = shows.first { it.title == "Short Stories" }
            val shortEps = podcasts.episodes(shortShow.id)
            assertEquals(listOf("First", "Second"), shortEps.map { it.title })
            assertEquals(listOf("", ""), shortEps.map { it.season })
        } finally {
            catalog.connection.close()
        }
    }

    @Test
    fun `continueFor advances across seasons in order and shares Home Listening card`() = withTemp { dir ->
        val catalog = Catalog(File(dir, "catalog.db"))
        try {
            val users = Users(catalog.connection, "0123456789abcdef0123456789abcdef0123456789abcdef")
            val stats = Stats(catalog.connection, ZoneOffset.UTC) { now }
            val podcasts = Podcasts(catalog.connection)

            podcasts.putShow(PodcastShow("mag", "The Magnus Archives", "Rusty Quill", "", listOf("Horror"), "/p/mag", "/c/mag.jpg", now, "asc", now))
            val ep1 = PodcastEpisode("ep1", "mag", "Season 1", 1, 1.0, "Angler Fish", "", "2016", "/p/1.mp3", 1, 100, 600_000L, 0, now)
            val ep2 = PodcastEpisode("ep2", "mag", "Season 2", 2, 41.0, "Too Deep", "", "2017", "/p/2.mp3", 2, 100, 600_000L, 1, now)
            podcasts.putEpisode(ep1)
            podcasts.putEpisode(ep2)

            // Partially played ep1 -> offered as in progress.
            val (ok1, p1) = podcasts.savePlace(1, ep1, "phone", "Phone", 180_000L, null, null, now - 2 * hour)
            assertTrue(ok1)
            assertFalse(p1.finished)
            val c1 = podcasts.continueFor(1)
            assertNotNull(c1)
            assertEquals("ep1", c1.episodeId)
            assertFalse(c1.upNext)
            assertEquals(30, c1.percent)

            // Conflict check: another device saving after base refuses with 409.
            val (okConflict, remote) = podcasts.savePlace(1, ep1, "web", "Browser", 240_000L, null, now - 3 * hour, now - hour)
            assertFalse(okConflict)
            assertEquals(180_000L, remote.position)

            // Finishing ep1 (within last 15 s) advances Home offer to Season 2's ep2!
            val (okDone, pDone) = podcasts.savePlace(1, ep1, "phone", "Phone", 590_000L, null, null, now - hour)
            assertTrue(okDone)
            assertTrue(pDone.finished)
            val c2 = podcasts.continueFor(1)
            assertNotNull(c2)
            assertEquals("ep2", c2.episodeId)
            assertEquals("Season 2", c2.season)
            assertTrue(c2.upNext)

            // Add a paired audiobook that was read earlier and listened to older than the podcast.
            catalog.upsertWork("w1", "Dune", "Frank Herbert", "dune", "frankherbert")
            catalog.setEbook("w1", "/e/dune.epub", "epub", 1, null, 200)
            catalog.setAudio("w1", "/a/dune", 1, "", listOf(Track("/a/dune/1.mp3", "1", 1_000_000L)), emptyList(), null)
            users.shelve(1, "w1", "reading", null)
            catalog.setPosition(1, "w1", "d", Position(40, 200_000L))
            catalog.connection.prepareStatement("UPDATE positions_v2 SET updated = ? WHERE user = 1 AND work = 'w1'").use {
                it.setLong(1, now - 3 * hour); it.executeUpdate()
            }
            stats.record(1, "d", listOf(
                SessionIn("w1", "read", now - 4 * hour, now - 3 * hour),
                SessionIn("w1", "listen", now - 5 * hour, now - 4 * hour),
            ))

            // Podcast is newer than Dune's listenAt -> Dune stays as `reading`, podcast takes `listening` slot.
            val home = Continue.forUser(1, catalog, users, stats, null, podcasts)
            assertEquals(listOf("podcast", "reading"), home.items.map { it.kind })
            assertEquals("ep2", home.items.first().podcast?.episodeId)
            assertEquals("ep2", home.podcast?.episodeId)

            // Listening to Dune more recently than the podcast gives the Listening slot back to Dune.
            stats.record(1, "d", listOf(SessionIn("w1", "listen", now - 10 * 60_000L, now - 60_000L)))
            val home2 = Continue.forUser(1, catalog, users, stats, null, podcasts)
            assertEquals(listOf("both"), home2.items.map { it.kind })
            assertEquals("ep2", home2.podcast?.episodeId)

            // Stats group podcast sessions under `podcast:<showId>` with the show's title and author.
            val rewritten = podcasts.sessionsWithShow(listOf(SessionIn("podcast:ep1", "listen", now - 600_000L, now - 300_000L)))
            assertEquals(listOf("podcast:mag:ep1"), rewritten.map { it.work })
            assertEquals(1, stats.record(1, "phone", rewritten))
            val report = stats.report(1, 0, ZoneOffset.UTC) { ids -> podcasts.showTitles(ids) }
            val podStat = report.books.firstOrNull { it.work == "podcast:mag" }
            assertNotNull(podStat)
            assertEquals("The Magnus Archives", podStat.title)
            assertEquals("Rusty Quill", podStat.author)
            assertEquals(300_000L, podStat.listenMs)
        } finally {
            catalog.connection.close()
        }
    }

    @Test
    fun `routes answer enabled false when off and stream and track progress when on`() = withTemp { dir ->
        val ebooks = File(dir, "ebooks").apply { mkdirs() }
        val audiobooks = File(dir, "audiobooks").apply { mkdirs() }
        val podRoot = File(dir, "podcasts").apply { mkdirs() }
        val data = File(dir, "data").apply { mkdirs() }
        val model = File(dir, "model.onnx").apply { writeBytes(ByteArray(4)) }
        val showDir = File(podRoot, "Demo Pod/Season 1").apply { mkdirs() }
        val epFile = File(showDir, "EP01 Pilot.mp3").apply { writeBytes("ID3-FAKE-AUDIO".toByteArray()) }

        // 1. Off when Config.podcasts == null
        val catalogOff = Catalog(File(dir, "off.db"))
        try {
            val configOff = Config(audiobooks, ebooks, data, model, "0123456789abcdef0123456789abcdef", 1, 0, null, null)
            val usersOff = Users(catalogOff.connection, configOff.token)
            val tokenOff = usersOff.issue(1, "test")
            testApplication {
                application {
                    unisonModule(configOff, catalogOff, Scanner(configOff, catalogOff), SyncService(configOff, catalogOff, Scanner(configOff, catalogOff)), usersOff, Stats(catalogOff.connection), Lists(catalogOff.connection), {}, null, null, null)
                }
                val r = client.get("/api/podcasts") { header(HttpHeaders.Authorization, "Bearer $tokenOff") }
                assertEquals(HttpStatusCode.OK, r.status)
                val list = json.decodeFromString<PodcastListAnswer>(r.bodyAsText())
                assertFalse(list.enabled)
                assertTrue(list.shows.isEmpty())
            }
        } finally {
            catalogOff.connection.close()
        }

        // 2. Enabled with one show & episode
        val catalog = Catalog(File(dir, "on.db"))
        try {
            val config = Config(audiobooks, ebooks, data, model, "0123456789abcdef0123456789abcdef", 1, 0, null, podRoot)
            val users = Users(catalog.connection, config.token)
            val token = users.issue(1, "test")
            val podcasts = Podcasts(catalog.connection)
            val scanner = PodcastScanner(
                podRoot, podcasts, catalog, File(data, "podcast-covers").apply { mkdirs() },
                prober = { PodcastScanner.ProbedEpisode(120_000L, "Pilot", "First ep", "2026", 1.0, "Host", "Demo Pod", "Tech") },
                artExtractor = { _, _ -> false },
                allowOnlineLookup = false,
                clock = { now },
            )
            scanner.scan()
            val lib = PodcastLibrary(config, podcasts, scanner)
            testApplication {
                application {
                    val sc = Scanner(config, catalog)
                    unisonModule(config, catalog, sc, SyncService(config, catalog, sc), users, Stats(catalog.connection), Lists(catalog.connection), {}, null, null, lib)
                }
                val listResp = client.get("/api/podcasts") { header(HttpHeaders.Authorization, "Bearer $token") }
                assertEquals(HttpStatusCode.OK, listResp.status)
                val list = json.decodeFromString<PodcastListAnswer>(listResp.bodyAsText())
                assertTrue(list.enabled)
                assertEquals(1, list.shows.size)
                val showId = list.shows.first().id

                val showResp = client.get("/api/podcasts/shows/$showId") { header(HttpHeaders.Authorization, "Bearer $token") }
                assertEquals(HttpStatusCode.OK, showResp.status)
                val detail = json.decodeFromString<PodcastShowDetail>(showResp.bodyAsText())
                assertEquals(listOf("Season 1"), detail.seasons)
                val epId = detail.episodes.first().id

                val audioResp = client.get("/api/podcasts/episodes/$epId/audio") { header(HttpHeaders.Authorization, "Bearer $token") }
                assertEquals(HttpStatusCode.OK, audioResp.status)
                assertEquals("ID3-FAKE-AUDIO", audioResp.bodyAsText())

                val posResp = client.put("/api/podcasts/episodes/$epId/position") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"position":45000}""")
                }
                assertEquals(HttpStatusCode.OK, posResp.status)

                val playedResp = client.put("/api/podcasts/episodes/$epId/played") { header(HttpHeaders.Authorization, "Bearer $token") }
                assertEquals(HttpStatusCode.OK, playedResp.status)
                assertTrue(json.decodeFromString<PodcastPlace>(playedResp.bodyAsText()).finished)

                val unplayedResp = client.delete("/api/podcasts/episodes/$epId/played") { header(HttpHeaders.Authorization, "Bearer $token") }
                assertEquals(HttpStatusCode.OK, unplayedResp.status)
                assertFalse(json.decodeFromString<PodcastPlace>(unplayedResp.bodyAsText()).finished)
            }
            assertTrue(epFile.isFile)
        } finally {
            catalog.connection.close()
        }
    }
}
