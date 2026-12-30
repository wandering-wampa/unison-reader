package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue

class PreviewCatalogTest {
    private class Fixture : AutoCloseable {
        val temp = Files.createTempDirectory("preview-catalog-test").toFile()
        val root = File(temp, "media").apply { mkdirs() }
        val store = VideoStore(File(temp, "video.db"))
        val links = mutableListOf<Path>()

        fun catalog(vararg rows: JSONObject): PreviewCatalog {
            val manifest = File(temp, "manifest.json").apply { writeText(JSONArray(rows.toList()).toString()) }
            return PreviewCatalog(manifest, root, store)
        }

        fun media(path: String, bytes: ByteArray = byteArrayOf(1, 2, 3)): File = File(root, path).apply {
            parentFile.mkdirs()
            writeBytes(bytes)
        }

        fun link(path: String, target: Path): Boolean {
            val link = root.toPath().resolve(path)
            Files.createDirectories(link.parent)
            return runCatching {
                Files.createSymbolicLink(link, target)
                links.add(link)
                true
            }.getOrDefault(false)
        }

        override fun close() {
            store.close()
            links.asReversed().forEach { Files.deleteIfExists(it) }
            temp.deleteRecursively()
        }
    }

    private fun movie(id: String = "1", path: String = "Movies/movie.mkv", title: String = "A Movie") = JSONObject()
        .put("kind", "movie").put("tmdb", id).put("title", title).put("path", path)
        .put("year", 2020).put("overview", "Movie overview").put("genres", JSONArray(listOf("Drama")))
        .put("poster", "/api/video/acquisition/image/poster.jpg")
        .put("backdrop", "/api/video/acquisition/image/backdrop.jpg")
        .put("durationMs", 120_000).put("width", 1920).put("height", 1080)
        .put("video", "hevc").put("audio", "eac3").put("channels", 6).put("bitrateKbps", 2500)

    private fun episode(season: Int, number: Int, path: String = "TV/show/s${season}e$number.mkv") = movie("2", path, "A Show")
        .put("kind", "episode").put("season", season).put("episode", number)
        .put("episodeTitle", "Episode $number").put("summary", "Plot $number")

    @Test
    fun missingFirstPosterUsesAnotherVersionOrEpisode() {
        Fixture().use { f ->
            val expected = "/api/video/acquisition/image/poster.jpg"
            val catalog = f.catalog(movie().put("poster", ""), movie(path = "Movies/other.mp4"),
                episode(1, 1).put("poster", ""), episode(1, 2))
            for (item in catalog.titles.values) {
                assertEquals(expected, item.poster)
                assertEquals(expected, catalog.itemDetail(item.id)?.poster)
            }
            assertEquals(expected, catalog.seasons("show:tmdb:2").single().poster)
        }
    }

    @Test
    fun groupsVersionsAndExposesManifestMetadataWithoutFilesystemPaths() {
        Fixture().use { f ->
            val catalog = f.catalog(movie().put("size", 42), movie(path = "Movies/alternate.webm"))
            assertEquals(1, catalog.libraries().first { it.kind == "movie" }.count)
            val detail = assertNotNull(catalog.itemDetail("movie:tmdb:1"))
            assertEquals(2, detail.versions.size)
            assertEquals("Movie overview", detail.summary)
            assertEquals("1", detail.externalIds.tmdb)
            assertEquals("/api/video/acquisition/image/poster.jpg", detail.poster)
            assertEquals(listOf("Drama"), detail.genres)
            val version = detail.versions.first()
            assertEquals(version.id, version.partId)
            assertTrue(version.id.matches(Regex("[0-9a-f]{16}")))
            assertEquals("mkv", version.container)
            assertEquals("1080p", version.resolution)
            assertEquals("hevc", version.videoCodec)
            assertEquals("eac3", version.audioCodec)
            assertEquals(6, version.audioChannels)
            assertEquals(2500, version.bitrateKbps)
            assertEquals(42L, version.sizeBytes)
            assertEquals(120_000L, version.durationMs)
            assertFalse(detail.toString().contains("Movies/"))
            assertNull(catalog.file(version.partId)) // Browsing permits files that are currently offline.
        }
    }

    @Test
    fun browsingIsReadOnlyAndDetailRegistersOnlyRequestedIdentities() {
        Fixture().use { f ->
            val catalog = f.catalog(movie(), episode(1, 1), episode(1, 2))
            catalog.libraries()
            catalog.listItems("show", VideoListQuery())
            catalog.search("A")
            catalog.recentlyAdded()
            catalog.seasons("show:tmdb:2")
            catalog.episodes("show:tmdb:2", 1)
            assertNull(f.store.identity("movie:tmdb:1"))
            assertNull(f.store.identity("show:tmdb:2"))
            assertNull(f.store.identity("ep:tmdb:2:s1e1"))
            catalog.itemDetail("ep:tmdb:2:s1e1")
            assertNotNull(f.store.identity("show:tmdb:2"))
            val identity = assertNotNull(f.store.identity("ep:tmdb:2:s1e1"))
            assertEquals("show:tmdb:2", identity.showCanonical)
            assertEquals(1, identity.seasonNum)
            assertEquals(1, identity.episodeNum)
            assertNull(f.store.identity("ep:tmdb:2:s1e2"))
            assertNull(f.store.identity("movie:tmdb:1"))
        }
    }

    @Test
    fun episodeVersionsDoNotInflateCountsAndNavigationCrossesSeasons() {
        Fixture().use { f ->
            val catalog = f.catalog(episode(2, 1), episode(1, 2), episode(1, 1),
                episode(1, 2, "TV/show/s1e2-version.mp4"))
            val show = assertNotNull(catalog.itemDetail("show:tmdb:2"))
            assertEquals(2, show.seasonCount)
            assertEquals(3, show.episodeCount)
            assertEquals(listOf(1, 2), catalog.seasons(show.id).map { it.seasonNum })
            assertEquals(listOf(2, 1), catalog.seasons(show.id).map { it.episodeCount })
            assertEquals(listOf(1, 2), catalog.episodes(show.id, 1).map { it.episodeNum })
            val middle = assertNotNull(catalog.itemDetail("ep:tmdb:2:s1e2"))
            assertEquals(2, middle.versions.size)
            assertEquals("ep:tmdb:2:s1e1", middle.prevEpisode?.id)
            assertEquals("ep:tmdb:2:s2e1", middle.nextEpisode?.id)
            assertEquals("Plot 2", middle.summary)
            assertEquals(show.id, middle.showId)
            assertNull(catalog.itemDetail("ep:tmdb:2:s1e1")?.prevEpisode)
            assertNull(catalog.itemDetail("ep:tmdb:2:s2e1")?.nextEpisode)
        }
    }

    @Test
    fun listFilteringSortingAndPaginationUseUniqueItems() {
        Fixture().use { f ->
            val catalog = f.catalog(movie("1", title = "Zulu").put("added", 10),
                movie("3", "Movies/alpha.mp4", "Alpha").put("year", 2024).put("added", 20), episode(1, 1))
            val page = catalog.listItems("movie", VideoListQuery(offset = 1, limit = 1))
            assertEquals(2, page.total)
            assertEquals("Zulu", page.items.single().title)
            assertEquals("Alpha", catalog.listItems("movie", VideoListQuery(sort = "added")).items.first().title)
            assertEquals("Alpha", catalog.listItems("movie", VideoListQuery(sort = "year")).items.first().title)
            assertEquals(1, catalog.listItems("movie", VideoListQuery(query = "ALP", genre = "drama")).total)
            assertEquals(0, catalog.listItems("movie", VideoListQuery(libraryId = "tv")).total)
            assertEquals(0, catalog.listItems("movie", VideoListQuery(genre = "Comedy")).total)
            assertEquals(listOf("show"), catalog.search("show").map { it.kind })
            assertTrue(catalog.recentlyAdded(-1).isEmpty())
        }
    }

    @Test
    fun rejectsEscapesWrongLibraryAndNonVideoManifestEntries() {
        Fixture().use { f ->
            val badPaths = listOf("../outside.mkv", "Movies/../../outside.mkv", "/Movies/absolute.mkv",
                "C:/Movies/absolute.mkv", "C:\\Movies\\absolute.mkv", "//server/Movies/file.mkv",
                "Movies/../Movies/file.mkv", "TV/wrong.mkv", "Movies2/wrong.mkv", "movie.mkv",
                "Movies/secrets.txt", "Movies/fake.mkv.exe", "Movies")
            val rows = badPaths.mapIndexed { index, path -> movie((index + 10).toString(), path) } +
                episode(1, 1, "Movies/wrong.mkv") + movie("90", "Movies/negative.mkv").put("size", -1)
            val catalog = f.catalog(*rows.toTypedArray())
            assertTrue(catalog.libraries().all { it.count == 0 })
            assertTrue(catalog.search("").isEmpty())
            assertNull(catalog.file("Movies/secrets.txt"))
            assertNull(catalog.itemDetail("movie:tmdb:90"))
        }
    }

    @Test
    fun fileLookupChecksSizeWhenPresentAndDoesNotRequireItWhenAbsent() {
        Fixture().use { f ->
            val actual = f.media("Movies/movie.mkv")
            val catalog = f.catalog(movie().put("size", 3), movie("3", "Movies/unknown.avi"),
                movie("4", "Movies/empty.m4v").put("size", 0))
            f.media("Movies/unknown.avi")
            f.media("Movies/empty.m4v", byteArrayOf())
            fun part(id: String) = assertNotNull(catalog.itemDetail("movie:tmdb:$id")).versions.single().partId
            val knownPart = part("1")
            assertEquals(actual.toPath().toRealPath().toFile(), catalog.file(knownPart))
            assertNotNull(catalog.file(part("3")))
            assertNotNull(catalog.file(part("4")))
            actual.appendBytes(byteArrayOf(4))
            assertNull(catalog.file(knownPart))
            assertNull(catalog.file("unknown-part"))
            assertNull(catalog.file("../movie.mkv"))
        }
    }

    @Test
    fun rejectsSymbolicLinkFilesAndDirectoriesEvenWhenTargetsAreInsideRoot() {
        Fixture().use { f ->
            val inside = f.media("Movies/real/movie.mkv")
            val outside = File(f.temp, "outside.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assumeTrue("Symbolic links require OS support and permission", f.link("Movies/inside.mkv", inside.toPath()))
            assumeTrue(f.link("Movies/outside.mkv", outside.toPath()))
            assumeTrue(f.link("Movies/alias", inside.parentFile.toPath()))
            val catalog = f.catalog(movie("1", "Movies/inside.mkv"), movie("3", "Movies/outside.mkv"),
                movie("4", "Movies/alias/movie.mkv"))
            for (id in listOf("1", "3", "4")) {
                val part = assertNotNull(catalog.itemDetail("movie:tmdb:$id")).versions.single().partId
                assertNull(catalog.file(part))
            }
        }
    }

    @Test
    fun acceptsColonInLinuxFilename() {
        assumeTrue("Colon filenames are supported on Unix filesystems", File.separatorChar == '/')
        Fixture().use { f ->
            val actual = f.media("Movies/Title: Subtitle.mkv")
            val catalog = f.catalog(movie(path = "Movies/Title: Subtitle.mkv"))
            val part = assertNotNull(catalog.itemDetail("movie:tmdb:1")).versions.single().partId
            assertEquals(actual.toPath().toRealPath().toFile(), catalog.file(part))
        }
    }
}
