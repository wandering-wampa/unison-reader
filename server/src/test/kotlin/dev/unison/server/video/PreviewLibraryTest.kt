package dev.unison.server.video

import dev.unison.server.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import org.json.JSONObject

class PreviewLibraryTest {
    private class Catalog : AcquisitionBackend {
        val movie = DiscoveryCard("movie","42","A Story",2024)
        override fun library() = emptyList<DiscoveryCard>()
        override fun discover(kind: String, row: String, q: String) = listOf(movie)
        override fun details(kind: String, tmdb: String) = DiscoveryDetails(movie)
        override fun submit(kind: String, tmdb: String) = 8L
        override fun status(id: Long) = RequestStatus("ready")
        override fun image(size: String, file: String): ByteArray = error("Unexpected image")
    }

    private fun sandbox(block: (File, PreviewVideoBackend, PreviewDesk, PreviewLibrary) -> Unit) {
        val temp = Files.createTempDirectory("unison-arrival").toFile()
        try {
            val root = File(temp, "media").apply { mkdir() }
            File(root,"Movies").mkdir()
            File(root,"TV").mkdir()
            val seed = File(temp, "seed.json").apply { writeText("[]") }
            val fixture = Catalog()
            VideoStore(File(temp,"store.db")).use { store ->
                val player = PreviewVideoBackend(root, seed, store)
                val desk = PreviewDesk(fixture, temp, player).apply { offlinePolicy = { HouseholdPolicy() } }
                val scanner = PreviewLibrary(temp, player, fixture, desk, inspect = {
                    JSONObject().put("video","h264").put("height",1080).put("durationMs",360000)
                })
                try { block(root, player, desk, scanner) }
                finally { scanner.close(); player.close() }
                assertEquals("[]", seed.readText())
            }
        } finally { temp.deleteRecursively() }
    }

    private fun File.arrive(relative: String): File = File(this,relative).apply {
        parentFile.mkdirs()
        writeText("sandbox")
        setLastModified(System.currentTimeMillis()-120_000L)
    }

    @Test fun offlineArrivalTransfersSavedTitleAndSurvivesRestart() = sandbox { root, player, desk, scanner ->
        desk.details(5,"movie","42")
        desk.interest(5,TitleInterest("movie","42",saved=true, following=true))
        desk.request(5,"Test","movie","42",emptyList())
        assertTrue(desk.requests(5).single().playId.isEmpty())
        val file = root.arrive("Movies/A Story (2024)/A Story.mp4")
        scanner.runScan()
        assertTrue(player.catalog.titles.isEmpty())
        scanner.runScan()
        val id = "movie:tmdb:42"
        assertEquals(id, player.profiles.browse(5,"Test").myList.single().id)
        assertEquals(id, desk.requests(5).single().playId)
        assertEquals(id, desk.activity(5,HouseholdPolicy()).fresh.single().playId)
        assertTrue(desk.activity(6,HouseholdPolicy()).notifications.isEmpty())
        assertEquals(file.canonicalFile, player.catalog.file(player.itemDetail(id)!!.versions.single().id))
        scanner.runScan()
        assertEquals(1,desk.activity(5,HouseholdPolicy()).notifications.size)
        val data = root.parentFile
        val fixture = Catalog()
        VideoStore(File(data,"other.db")).use { store ->
            val restarted = PreviewVideoBackend(root, File(data,"seed.json"), store)
            try {
                val d = PreviewDesk(fixture,data,restarted)
                PreviewLibrary(data,restarted,fixture,d).use {
                    assertEquals(id,restarted.catalog.titles.keys.single())
                    assertEquals(1,d.activity(5,HouseholdPolicy()).notifications.size)
                    assertEquals(3,it.dashboard().getJSONArray("history").length())
                }
            } finally { restarted.close() }
        }
    }

    @Test fun versionAndRemovalDoNotForkTitleOrDestroyCatalog() = sandbox { root, player, _, scanner ->
        root.arrive("Movies/A Story (2024)/A Story.mp4")
        val alt = root.arrive("Movies/A Story (2024)/A Story - Extended Edition.mp4")
        repeat(2) { scanner.runScan() }
        val item = player.itemDetail("movie:tmdb:42")!!
        assertEquals(2,item.versions.size)
        assertEquals(1,scanner.dashboard().getInt("versions"))
        assertFalse(PreviewVersions.select(item.versions,VideoPlaybackRequest())!!.label.contains("Extended"))
        val explicit = item.versions.first { "Extended" in it.label }
        assertEquals(explicit, PreviewVersions.select(item.versions,VideoPlaybackRequest(versionId=explicit.id)))
        assertTrue(alt.delete())
        scanner.runScan()
        assertEquals(2,player.itemDetail(item.id)!!.versions.size)
        scanner.runScan()
        assertEquals(1,player.itemDetail(item.id)!!.versions.size)
        assertTrue(File(root,"Movies").renameTo(File(root,"Offline")))
        repeat(2) { scanner.runScan() }
        assertTrue(scanner.dashboard().getBoolean("protected"))
        assertTrue(item.id in player.catalog.titles)
    }

    @Test fun autoVersionHonorsClientAndQualityLimits() {
        val base = VideoMediaVersion("hd","a","1080p","mp4","1080p","h264","aac",2,4000,1,60000)
        val high = base.copy(id="uhd",partId="b",label="4K",resolution="4K",bitrateKbps=15000)
        val versions = listOf(high,base)
        assertEquals(high,PreviewVersions.select(versions,VideoPlaybackRequest()))
        assertEquals(base,PreviewVersions.select(versions,VideoPlaybackRequest(quality="1080p")))
        assertEquals(base,PreviewVersions.select(versions,VideoPlaybackRequest(caps=VideoClientCaps(maxBitrateKbps=5000))))
        assertNull(PreviewVersions.select(versions,VideoPlaybackRequest(versionId="invalid")))
    }

    @Test fun featureLengthSeasonFlagsOrderingInsteadOfFalseGaps() = sandbox { root, player, desk, _ ->
        val show = object : AcquisitionBackend by Catalog() {
            override fun details(kind: String, tmdb: String) = DiscoveryDetails(DiscoveryCard("show","33","Sample Series",2020))
            override fun season(tmdb: String, number: Int) =
                (1..24).map { DiscoveryEpisode(number,it,"Episode $it",airDay="2020-01-01") }
        }
        root.arrive("TV/Example {tmdb-33}/Season 1/Example S01E01.mp4")
        PreviewLibrary(root.parentFile,player,show,desk,inspect={JSONObject().put("durationMs",6_240_000)}).use { scanner ->
            repeat(2) { scanner.runScan() }
            val issues = scanner.dashboard().getJSONArray("issues")
            assertEquals(1, issues.length())
            assertEquals("match", issues.getJSONObject(0).getString("type"))
            assertTrue(issues.getJSONObject(0).getString("detail").contains("104-minute"))
        }
    }

    @Test fun linuxNativeProbeOnSyntheticVideo() = sandbox { root, player, desk, _ ->
        org.junit.Assume.assumeTrue(File("/usr/bin/ffmpeg").canExecute())
        val file = File(root,"Movies/A Story (2024).mp4")
        val process = ProcessBuilder("/usr/bin/ffmpeg","-nostdin","-v","error","-f","lavfi","-i",
            "color=black:size=128x72:duration=1","-an","-threads","1","-c:v","libx264",file.absolutePath).start()
        assertEquals(0,process.waitFor())
        file.setLastModified(System.currentTimeMillis()-120_000)
        PreviewLibrary(root.parentFile,player,Catalog(),desk).use { scanner ->
            repeat(2) { scanner.runScan() }
            val version = player.itemDetail("movie:tmdb:42")!!.versions.single()
            assertEquals("h264",version.videoCodec)
            assertTrue(version.durationMs > 0)
            val playback = player.openPlayback(1,"fixture","movie:tmdb:42",VideoPlaybackRequest(
                caps=VideoClientCaps(containers=listOf("mp4"),videoCodecs=listOf("h264"))))
            assertEquals(1,scanner.dashboard().getJSONArray("sessions").length())
            assertEquals("movie:tmdb:42",playback.itemId)
            val policy = dev.unison.server.HouseholdPolicy()
            assertTrue(player.authorized(playback.sessionId, 1, "fixture", policy))
            assertFalse(player.authorized(playback.sessionId, 1, "other", policy))
            assertFalse(player.authorized(playback.sessionId, 2, "fixture", policy))
            assertFalse(player.authorized(playback.sessionId, 1, "fixture", policy.copy(deny = listOf("movie:42"))))
            assertNull(player.openDirectStream(playback.partId, null))
            assertEquals("/api/video/parts/" + playback.sessionId, playback.streamUrl)
            assertNotNull(player.openDirectStream(playback.sessionId, "bytes=0-7")).use { stream ->
                assertEquals(206, stream.status)
                assertTrue(stream.body.read() >= 0)
                player.revokeDevice("other")
                assertEquals(1, player.deviceStreams("fixture"))
                player.revokeDevice("fixture")
                assertEquals(-1, stream.body.read())
            }
            assertNull(player.openDirectStream(playback.sessionId, null))
            assertEquals(0, player.deviceStreams("fixture"))
        }
    }
}
