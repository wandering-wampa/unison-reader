package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue

class PreviewScanTest {
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("preview-scan-test").toFile()
        var time = 1_000_000L
        val scanner = PreviewScan(root) { time }
        var rows = JSONArray()
        var state = JSONObject()
        val calls = mutableListOf<String>()
        val priorRows = mutableListOf<JSONObject?>()

        init {
            File(root, "Movies").mkdirs()
            File(root, "TV").mkdirs()
        }

        fun file(path: String, size: Int = 3): File = File(root, path).apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(size) { 1 })
            check(setLastModified(time - 60_000))
        }

        fun scan(resolve: (String, JSONObject?) -> List<JSONObject> = { path, prior ->
            calls.add(path)
            priorRows.add(prior)
            listOf(movie(path).put("durationMs", 120_000))
        }): JSONObject = scanner.scan(rows, state, resolve).also {
            rows = it.getJSONArray("rows")
            state = it.getJSONObject("state")
        }

        override fun close() { root.deleteRecursively() }
    }

    private companion object {
        fun movie(path: String) = JSONObject().put("kind", "movie").put("tmdb", "1")
            .put("title", "A Movie").put("path", path)
    }

    @Test
    fun newFilesNeedTwoStableObservationsAndResolveGetsRelativePath() {
        Fixture().use { f ->
            f.file("Movies/A/movie.mkv")
            f.file("TV/Show/episode.mp4", 5)
            f.file("other/ignored.mkv")
            assertEquals(2, f.scan().getInt("deferred"))
            assertTrue(f.calls.isEmpty())
            val result = f.scan()
            assertEquals(2, result.getInt("added"))
            assertEquals(2, result.getInt("files"))
            assertEquals(8L, result.getLong("bytes"))
            assertEquals(listOf("Movies/A/movie.mkv", "TV/Show/episode.mp4"), f.calls)
            assertTrue(f.priorRows.all { it == null })
            assertEquals(3L, f.rows.getJSONObject(0).getLong("size"))
            assertEquals(f.time, f.rows.getJSONObject(0).getLong("added"))
            f.scan()
            assertEquals(2, f.calls.size)
        }
    }

    @Test
    fun preservesSeedMetadataAndMultipleRowsForOneFile() {
        Fixture().use { f ->
            f.file("TV/Show/combined.mkv")
            val a = movie("TV/Show/combined.mkv").put("size", 3).put("episode", 1).put("added", 42)
            val b = JSONObject(a.toString()).put("episode", 2)
            f.rows = JSONArray(listOf(a, b))
            val beforeRows = f.rows.toString()
            val inputState = f.state
            val result = f.scan()
            assertEquals(beforeRows, f.rows.toString())
            assertEquals("{}", inputState.toString())
            assertEquals(1, result.getInt("unchanged"))
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun changingOrRecentCopyIsDeferredThenReplacesMetadataAndKeepsAddedTime() {
        Fixture().use { f ->
            val file = f.file("Movies/movie.mkv")
            f.rows = JSONArray(listOf(movie("Movies/movie.mkv").put("size", 3).put("added", 42)))
            f.scan()
            file.appendBytes(byteArrayOf(2))
            check(file.setLastModified(f.time))
            f.scan()
            assertEquals(1, f.scan().getInt("deferred"))
            assertTrue(f.calls.isEmpty())
            f.time += 31_000
            val result = f.scan()
            assertEquals(1, result.getInt("changed"))
            assertEquals(3L, f.priorRows.single()!!.getLong("size"))
            assertEquals(4L, f.rows.getJSONObject(0).getLong("size"))
            assertEquals(42L, f.rows.getJSONObject(0).getLong("added"))
        }
    }

    @Test
    fun individualRemovalRequiresConsecutiveHealthyScansAndRetainsBothEpisodeRows() {
        Fixture().use { f ->
            val missing = f.file("Movies/missing.mkv")
            f.file("Movies/remaining.mkv")
            f.rows = JSONArray(listOf(movie("Movies/missing.mkv").put("size", 3),
                movie("Movies/missing.mkv").put("size", 3).put("episode", 2),
                movie("Movies/remaining.mkv").put("size", 3)))
            f.scan()
            assertTrue(missing.delete())
            assertEquals(0, f.scan().getInt("removed"))
            assertEquals(3, f.rows.length())
            val result = f.scan()
            assertFalse(result.getBoolean("protected"))
            assertEquals(1, result.getInt("removed"))
            assertEquals(1, f.rows.length())
        }
    }

    @Test
    fun emptyShareMissingLibraryAndMassDeletionNeverEraseCatalog() {
        Fixture().use { f ->
            repeat(6) { index ->
                f.file("Movies/$index.mkv")
                f.rows.put(movie("Movies/$index.mkv").put("size", 3))
            }
            f.scan()
            repeat(3) { assertTrue(File(f.root, "Movies/$it.mkv").delete()) }
            repeat(3) {
                assertTrue(f.scan().getBoolean("protected"))
                assertEquals(6, f.rows.length())
            }
            File(f.root, "Movies").deleteRecursively()
            repeat(3) {
                assertTrue(f.scan().getBoolean("protected"))
                assertEquals(6, f.rows.length())
            }
            File(f.root, "Movies").mkdirs()
            assertTrue(f.scan().getBoolean("protected"))
            assertEquals(6, f.rows.length())
        }
    }

    @Test
    fun twentyPercentGuardAppliesToEachLibraryAndTrailerTitlesArePreserved() {
        Fixture().use { f ->
            repeat(15) { index ->
                val path = "Movies/$index.mkv"
                f.file(path)
                f.rows.put(movie(path).put("size", 3))
            }
            repeat(30) { index ->
                val path = "TV/Show/$index.mkv"
                f.file(path)
                f.rows.put(movie(path).put("size", 3))
            }
            for (title in listOf("Trailer", "Trailers", "The Trailer Park")) {
                val path = "Movies/$title.mkv"
                f.file(path)
                f.rows.put(movie(path).put("size", 3))
            }
            assertEquals(48, f.scan().getInt("unchanged"))
            repeat(4) { assertTrue(File(f.root, "Movies/$it.mkv").delete()) }
            repeat(2) {
                val result = f.scan()
                assertTrue(result.getBoolean("protected"))
                assertEquals(0, result.getInt("removed"))
                assertEquals(48, f.rows.length())
                assertEquals("safety", result.getJSONArray("issues").getJSONObject(0).getString("type"))
            }
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun subtitleSidecarsAreCountedWithoutReprobingWhileExtrasAreIgnored() {
        Fixture().use { f ->
            f.file("Movies/Movie/movie.mkv")
            val subtitle = f.file("Movies/Movie/movie.en.srt")
            f.file("Movies/Movie/poster.jpg")
            f.file("Movies/Movie/Extras/interview.mkv")
            f.file("Movies/Movie/featurette/interview.mkv")
            f.file("TV/Show/Shorts/short.mkv")
            f.file("TV/Show/Deleted Scenes/deleted.mkv")
            f.file("TV/Show/Behind The Scenes/behind.mkv")
            f.file("TV/Show/Featurettes/featurette.mkv")
            f.file("Movies/Movie/movie-sample.mkv")
            f.file("TV/Show/Samples/sample.mkv")
            f.scan()
            val first = f.scan()
            assertEquals(1, first.getInt("files"))
            assertEquals(1, first.getInt("sidecars"))
            subtitle.appendText("changed")
            f.scan()
            assertEquals(1, f.calls.size)
            assertEquals(0, f.scan().getInt("changed"))
            assertEquals(1, f.calls.size)
            assertEquals(1, f.state.getJSONObject("sidecars").length())
        }
    }

    @Test
    fun unmatchedAndFailedProbesAreVisibleAndWorkIsBounded() {
        Fixture().use { f ->
            repeat(23) { f.file("Movies/$it.mkv") }
            f.scan()
            var calls = 0
            val result = f.scan { _, _ -> calls++; emptyList() }
            assertEquals(20, calls)
            assertEquals(3, result.getInt("deferred"))
            assertEquals(21, result.getJSONArray("issues").length())
            assertEquals(0, f.rows.length())
            val next = f.scan { _, _ -> calls++; throw IllegalStateException("fake probe failure") }
            assertEquals(23, calls)
            assertEquals(3, next.getInt("deferred"))
            assertEquals(24, next.getJSONArray("issues").length())
        }
    }

    @Test
    fun fileChangingDuringProbeCannotPublishResult() {
        Fixture().use { f ->
            val file = f.file("Movies/movie.mkv")
            f.scan()
            val result = f.scan { path, _ ->
                file.appendBytes(byteArrayOf(9))
                listOf(movie(path))
            }
            assertEquals(1, result.getInt("deferred"))
            assertEquals(0, f.rows.length())
        }
    }

    @Test
    fun neverFollowsSymbolicLinks() {
        Fixture().use { f ->
            val target = f.file("other/movie.mkv")
            val link = File(f.root, "Movies/link.mkv").toPath()
            assumeTrue("Symbolic links require OS support and permission", runCatching {
                Files.createSymbolicLink(link, target.toPath())
                true
            }.getOrDefault(false))
            try {
                repeat(2) { assertEquals(0, f.scan().getInt("files")) }
                assertTrue(f.calls.isEmpty())
            } finally {
                Files.deleteIfExists(link)
            }
        }
    }

    @Test
    fun extrasFolderNamesCanBeActualMovieAndShowNames() {
        Fixture().use { f ->
            for (name in listOf("Shorts", "Deleted Scenes", "Behind The Scenes", "Featurettes")) {
                f.file("Movies/$name/movie.mkv")
                f.file("TV/$name/episode.mkv")
            }
            f.scan()
            assertEquals(8, f.scan().getInt("added"))
        }
    }
}
