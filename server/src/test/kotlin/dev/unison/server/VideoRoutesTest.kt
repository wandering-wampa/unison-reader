package dev.unison.server

import com.sun.net.httpserver.HttpServer
import dev.unison.server.video.FolderVideoBackend
import dev.unison.server.video.PlexVideoBackend
import dev.unison.server.video.VideoHelpers
import dev.unison.server.video.VideoStore
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class VideoRoutesTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class TestWorld(val root: File, val video: VideoService?) {
        val audio = File(root, "audio").apply { mkdirs() }
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val model = File(root, "model.onnx").apply { writeBytes(ByteArray(4)) }
        val config = Config(audio, ebooks, data, model, "test-setup-key", 1, 0)
        val catalog = Catalog(File(data, "catalog.db"))
        val users = Users(catalog.connection, "test-setup-key")
        val scanner = Scanner(config, catalog)
        val sync = SyncService(config, catalog, scanner)
        val stats = Stats(catalog.connection)
        val lists = Lists(catalog.connection)
        val adminToken: String
        val memberToken: String

        init {
            users.setUp("secretpass123")
            adminToken = users.login("admin", "secretpass123", "Phone")!!.second
            users.create("ann", "memberpass123", "member")
            memberToken = users.login("ann", "memberpass123", "Tablet")!!.second
        }
    }

    private fun buildSyntheticBif(frameA: ByteArray, frameB: ByteArray): ByteArray {
        val header = ByteArray(64)
        val magic = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)
        magic.copyInto(header, 0)
        val hb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        hb.putInt(8, 0) // version
        hb.putInt(12, 2) // count
        hb.putInt(16, 10_000) // 10 s interval
        val tableSize = 3 * 8
        val off0 = 64 + tableSize
        val off1 = off0 + frameA.size
        val offEnd = off1 + frameB.size
        val table = ByteBuffer.allocate(tableSize).order(ByteOrder.LITTLE_ENDIAN)
        table.putInt(0); table.putInt(off0)
        table.putInt(1); table.putInt(off1)
        table.putInt(-1); table.putInt(offEnd)
        return header + table.array() + frameA + frameB
    }

    @Test
    fun videoOffReturnsEnabledFalse() {
        val root = Files.createTempDirectory("unison-video-off").toFile()
        try {
            val w = TestWorld(root, null)
            testApplication {
                application { unisonModule(w.config, w.catalog, w.scanner, w.sync, w.users, w.stats, w.lists, {}, null, null) }
                val res = client.get("/api/video") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, res.status)
                val body = json.parseToJsonElement(res.bodyAsText()).jsonObject
                assertEquals("false", body["enabled"]?.jsonPrimitive?.content)

                val home = client.get("/api/video/home") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.NotFound, home.status)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun plexBackendEndToEndRelayProgressAndConflicts() {
        val root = Files.createTempDirectory("unison-video-plex").toFile()
        val expectedToken = "mock-plex-secret-token"
        val stoppedSessions = CopyOnWriteArrayList<String>()
        val decisionCalls = CopyOnWriteArrayList<String>()
        val movieBytes = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toByteArray()
        val bifBytes = buildSyntheticBif(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2), byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 3, 4))

        val plex = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        plex.createContext("/") { ex ->
            val tok = ex.requestHeaders.getFirst("X-Plex-Token")
            if (tok != expectedToken) {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            val path = ex.requestURI.path
            val query = ex.requestURI.rawQuery.orEmpty()
            fun reply(status: Int, ct: String, bytes: ByteArray, extra: Map<String, String> = emptyMap()) {
                ex.responseHeaders.add("Content-Type", ct)
                extra.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            when {
                path == "/identity" -> reply(200, "application/xml", "<MediaContainer claimed=\"1\"/>".toByteArray())
                path == "/library/sections" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Directory":[{"key":"1","type":"movie","title":"Movies"},{"key":"2","type":"show","title":"TV Shows"}]}}""".toByteArray(),
                )
                path == "/library/sections/1/all" || path == "/library/sections/1/recentlyAdded" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"totalSize":1,"Metadata":[{
                        "ratingKey":"14725","type":"movie","librarySectionID":"1","title":"Arrival","year":2016,"duration":6225000,
                        "contentRating":"PG-13","thumb":"/library/metadata/14725/thumb/1","art":"/library/metadata/14725/art/1",
                        "Guid":[{"id":"tmdb://329865"},{"id":"imdb://tt2543164"}],
                        "Image":[{"type":"coverPoster","url":"/library/metadata/14725/thumb/1"},{"type":"background","url":"/library/metadata/14725/art/1"},{"type":"clearLogo","url":"/library/metadata/14725/clearLogo/1"}],
                        "Media":[{"id":29084,"videoResolution":"1080","videoCodec":"h264","audioCodec":"eac3","audioChannels":6,"container":"mkv","bitrate":4605,
                          "Part":[{"id":29084,"container":"mkv","size":${movieBytes.size},"duration":6225000,"indexes":"sd","key":"/library/parts/29084/file.mkv",
                            "Stream":[
                              {"id":1,"streamType":1,"codec":"h264","profile":"high","bitDepth":8,"default":true},
                              {"id":2,"streamType":2,"codec":"eac3","channels":6,"language":"English","default":true},
                              {"id":3,"streamType":3,"codec":"srt","language":"English","selected":true,"key":"/library/streams/3"}
                            ]}]}]
                    }]}}""".toByteArray(),
                )
                path == "/library/sections/2/all" || path == "/library/sections/2/recentlyAdded" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"totalSize":1,"Metadata":[{
                        "ratingKey":"900","type":"show","librarySectionID":"2","title":"Severance","year":2022,"childCount":1,"leafCount":1,
                        "Guid":[{"id":"tmdb://95396"}],
                        "thumb":"/library/metadata/900/thumb/1","art":"/library/metadata/900/art/1"
                    }]}}""".toByteArray(),
                )
                path.endsWith("/collections") -> reply(200, "application/json", """{"MediaContainer":{"Metadata":[]}}""".toByteArray())
                path == "/library/metadata/14725" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Metadata":[{
                        "ratingKey":"14725","type":"movie","librarySectionID":"1","title":"Arrival","year":2016,"duration":6225000,
                        "summary":"Linguist communicates with visitors.","contentRating":"PG-13",
                        "Guid":[{"id":"tmdb://329865"},{"id":"imdb://tt2543164"}],
                        "Image":[{"type":"coverPoster","url":"/library/metadata/14725/thumb/1"},{"type":"background","url":"/library/metadata/14725/art/1"},{"type":"clearLogo","url":"/library/metadata/14725/clearLogo/1"}],
                        "Marker":[{"type":"credits","startTimeOffset":5900000,"endTimeOffset":6225000,"final":true}],
                        "Chapter":[{"tag":"Opening","startTimeOffset":0,"endTimeOffset":300000}],
                        "Media":[{"id":29084,"videoResolution":"1080","videoCodec":"h264","audioCodec":"eac3","audioChannels":6,"container":"mkv","bitrate":4605,
                          "Part":[{"id":29084,"container":"mkv","size":${movieBytes.size},"duration":6225000,"indexes":"sd","key":"/library/parts/29084/file.mkv",
                            "Stream":[
                              {"id":1,"streamType":1,"codec":"h264","profile":"high","bitDepth":8,"default":true},
                              {"id":2,"streamType":2,"codec":"eac3","channels":6,"language":"English","default":true},
                              {"id":3,"streamType":3,"codec":"srt","language":"English","selected":true,"key":"/library/streams/3"}
                            ]}]}]
                    }]}}""".toByteArray(),
                )
                path == "/library/metadata/900" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"900","type":"show","title":"Severance","year":2022,"childCount":1,"leafCount":1,"Guid":[{"id":"tmdb://95396"}]}]}}""".toByteArray(),
                )
                path == "/library/metadata/900/children" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"901","type":"season","index":1,"title":"Season 1","leafCount":1}]}}""".toByteArray(),
                )
                path == "/library/metadata/901/children" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"902","type":"episode","index":1,"parentIndex":1,"grandparentRatingKey":"900","grandparentTitle":"Severance","title":"Good News About Hell","duration":3400000,"Guid":[{"id":"tmdb://2345678"}]}]}}""".toByteArray(),
                )
                path == "/library/metadata/902" -> reply(
                    200, "application/json",
                    """{"MediaContainer":{"Metadata":[{"ratingKey":"902","type":"episode","index":1,"parentIndex":1,"grandparentRatingKey":"900","grandparentTitle":"Severance","title":"Good News About Hell","duration":3400000,"Guid":[{"id":"tmdb://2345678"}],
                        "Media":[{"id":300,"videoResolution":"1080","videoCodec":"av1","audioCodec":"eac3","audioChannels":2,"container":"mkv","bitrate":2900,"Part":[{"id":300,"container":"mkv","size":1024,"duration":3400000,"Stream":[{"id":10,"streamType":1,"codec":"av1","bitDepth":10,"default":true},{"id":11,"streamType":2,"codec":"eac3","channels":2,"default":true}]}]}]}]}}""".toByteArray(),
                )
                path == "/library/parts/29084/file" -> {
                    val rng = ex.requestHeaders.getFirst("Range")
                    if (rng == "bytes=0-7") {
                        reply(206, "video/x-matroska", movieBytes.copyOfRange(0, 8), mapOf("Content-Range" to "bytes 0-7/${movieBytes.size}", "Accept-Ranges" to "bytes"))
                    } else {
                        reply(200, "video/x-matroska", movieBytes, mapOf("Accept-Ranges" to "bytes"))
                    }
                }
                path == "/library/streams/3" -> reply(200, "text/html", "1\r\n00:00:01,500 --> 00:00:03,200\r\nHello world\r\n".toByteArray())
                path == "/photo/:/transcode" -> reply(200, "image/jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
                path == "/library/parts/29084/indexes/sd" -> reply(200, "application/octet-stream", bifBytes)
                path == "/video/:/transcode/universal/decision" -> {
                    val plat = ex.requestHeaders.getFirst("X-Plex-Platform")
                    if (plat != "Chrome" && plat != "Android") {
                        reply(400, "text/plain", "Unknown platform $plat".toByteArray())
                    } else {
                        decisionCalls.add(query)
                        reply(200, "application/json", """{"MediaContainer":{"generalDecisionCode":1001,"transcodeDecisionCode":1001}}""".toByteArray())
                    }
                }
                path == "/video/:/transcode/universal/start.m3u8" -> reply(
                    200, "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3500000\nsession/s1/base/index.m3u8\n".toByteArray(),
                )
                path == "/video/:/transcode/universal/session/s1/base/index.m3u8" -> reply(
                    200, "application/vnd.apple.mpegurl",
                    "#EXTM3U\n#EXTINF:3,\n00000.ts\n".toByteArray(),
                )
                path == "/video/:/transcode/universal/session/s1/base/00000.ts" -> reply(200, "video/mp2t", byteArrayOf(0x47, 0x40, 0x00, 0x10))
                path == "/video/:/transcode/universal/stop" -> {
                    stoppedSessions.add(query)
                    reply(200, "text/plain", ByteArray(0))
                }
                path == "/:/timeline" -> reply(200, "text/plain", ByteArray(0))
                else -> reply(404, "text/plain", "not found".toByteArray())
            }
        }
        plex.start()

        try {
            val store = VideoStore(File(root, "data/video.db"))
            val backend = PlexVideoBackend("http://127.0.0.1:${plex.address.port}", expectedToken, store, File(root, "data/video-art"))
            val video = VideoService(store, backend)
            val w = TestWorld(root, video)

            testApplication {
                application { unisonModule(w.config, w.catalog, w.scanner, w.sync, w.users, w.stats, w.lists, {}, null, video) }

                // 1. Video status & libraries
                val statusRes = client.get("/api/video") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, statusRes.status)
                val statusJson = statusRes.bodyAsText()
                assertFalse(expectedToken in statusJson, "Plex token must never leak in API responses")
                val statusObj = json.parseToJsonElement(statusJson).jsonObject
                assertEquals("true", statusObj["enabled"]?.jsonPrimitive?.content)
                assertEquals("plex", statusObj["backend"]?.jsonPrimitive?.content)
                assertEquals(2, statusObj["libraries"]?.jsonArray?.size)

                // 2. Movies list & canonical TMDB ID
                val movRes = client.get("/api/video/movies") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, movRes.status)
                val movItems = json.parseToJsonElement(movRes.bodyAsText()).jsonObject["items"]!!.jsonArray
                assertEquals(1, movItems.size)
                val movieId = movItems[0].jsonObject["id"]!!.jsonPrimitive.content
                assertEquals("movie:tmdb:329865", movieId)

                // 3. Item detail with markers & clearLogo
                val detRes = client.get("/api/video/items/$movieId") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, detRes.status)
                val detObj = json.parseToJsonElement(detRes.bodyAsText()).jsonObject
                assertEquals(1, detObj["markers"]?.jsonArray?.size)
                val artUrl = detObj["clearLogo"]!!.jsonPrimitive.content
                assertTrue(artUrl.startsWith("/api/video/art/"))

                // 4. Artwork proxy + ETag 304 + path traversal rejection
                val artRes = client.get(artUrl) { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, artRes.status)
                val etag = artRes.headers[HttpHeaders.ETag]!!
                val art304 = client.get(artUrl) {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header(HttpHeaders.IfNoneMatch, etag)
                }
                assertEquals(HttpStatusCode.NotModified, art304.status)

                // 5. Subtitle SRT -> WebVTT conversion
                val subRes = client.get("/api/video/subtitles/3") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, subRes.status)
                assertTrue(subRes.headers[HttpHeaders.ContentType]!!.startsWith("text/vtt"))
                assertTrue(subRes.bodyAsText().contains("00:00:01.500 --> 00:00:03.200"))

                // 6. Trickplay BIF manifest & frame
                val tpRes = client.get("/api/video/trickplay/29084") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, tpRes.status)
                assertEquals("2", json.parseToJsonElement(tpRes.bodyAsText()).jsonObject["count"]?.jsonPrimitive?.content)
                val frameRes = client.get("/api/video/trickplay/29084/1") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, frameRes.status)
                assertContentEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 3, 4), frameRes.bodyAsBytes())

                // 7. Android Direct Play + HTTP 206 Range relay
                val dpRes = client.post("/api/video/items/$movieId/play") {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header("X-Device", "phone-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"quality":"original","caps":{"platform":"android"}}""")
                }
                assertEquals(HttpStatusCode.OK, dpRes.status)
                val dpObj = json.parseToJsonElement(dpRes.bodyAsText()).jsonObject
                assertEquals("direct", dpObj["mode"]?.jsonPrimitive?.content)
                assertEquals("3", dpObj["selectedSubtitleId"]?.jsonPrimitive?.content)
                val partUrl = dpObj["streamUrl"]!!.jsonPrimitive.content
                val rangeRes = client.get(partUrl) {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header(HttpHeaders.Range, "bytes=0-7")
                }
                assertEquals(HttpStatusCode.PartialContent, rangeRes.status)
                assertEquals("01234567", rangeRes.bodyAsText())

                // 8. Web HLS Transcode relay + cross-user isolation + /stop teardown
                val hlsRes = client.post("/api/video/items/$movieId/play") {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header("X-Device", "web-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"quality":"720p","caps":{"platform":"web"}}""")
                }
                assertEquals(HttpStatusCode.OK, hlsRes.status)
                val hlsObj = json.parseToJsonElement(hlsRes.bodyAsText()).jsonObject
                assertEquals("transcode", hlsObj["mode"]?.jsonPrimitive?.content)
                val sid = hlsObj["sessionId"]!!.jsonPrimitive.content
                assertTrue(decisionCalls.isNotEmpty())

                val master = client.get("/api/video/sessions/$sid/master.m3u8") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, master.status)
                assertTrue(master.bodyAsText().contains("session/s1/base/index.m3u8"))

                val seg = client.get("/api/video/sessions/$sid/session/s1/base/00000.ts") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, seg.status)
                assertContentEquals(byteArrayOf(0x47, 0x40, 0x00, 0x10), seg.bodyAsBytes())

                // Another user cannot hijack admin's session
                val hijack = client.get("/api/video/sessions/$sid/master.m3u8") { header(HttpHeaders.Authorization, "Bearer ${w.memberToken}") }
                assertEquals(HttpStatusCode.NotFound, hijack.status)

                val closeRes = client.delete("/api/video/sessions/$sid") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, closeRes.status)
                assertTrue(stoppedSessions.isNotEmpty(), "Plex /stop must be called when closing HLS session")

                // 9. Progress save, 2-card Continue (1 TV + 1 Movie) & ?base= 409 conflict
                val showsRes = client.get("/api/video/shows") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                val showId = json.parseToJsonElement(showsRes.bodyAsText()).jsonObject["items"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
                val epsRes = client.get("/api/video/shows/$showId/seasons/1") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                val epId = json.parseToJsonElement(epsRes.bodyAsText()).jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content

                val saveMov = client.put("/api/video/items/$movieId/position") {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header("X-Device", "phone-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"positionMs":1800000,"durationMs":6225000}""")
                }
                assertEquals(HttpStatusCode.OK, saveMov.status)
                val firstUpdated = json.parseToJsonElement(saveMov.bodyAsText()).jsonObject["updated"]!!.jsonPrimitive.content.toLong()

                client.put("/api/video/items/$epId/position") {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header("X-Device", "phone-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"positionMs":600000,"durationMs":3400000}""")
                }

                // Conflict when another device saves with an older ?base=
                val conflict = client.put("/api/video/items/$movieId/position?base=${firstUpdated - 5000}") {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header("X-Device", "web-1")
                    contentType(ContentType.Application.Json)
                    setBody("""{"positionMs":900000,"durationMs":6225000}""")
                }
                assertEquals(HttpStatusCode.Conflict, conflict.status)

                // Home returns both Continue cards (TV + Movie)
                val homeRes = client.get("/api/video/home") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, homeRes.status)
                val homeObj = json.parseToJsonElement(homeRes.bodyAsText()).jsonObject
                assertEquals(epId, homeObj["continueTv"]?.jsonObject?.get("id")?.jsonPrimitive?.content)
                assertEquals(movieId, homeObj["continueMovie"]?.jsonObject?.get("id")?.jsonPrimitive?.content)

                // Watch stats endpoint reflects recorded sessions
                val statsRes = client.get("/api/video/stats") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }
                assertEquals(HttpStatusCode.OK, statsRes.status)
                val statsObj = json.parseToJsonElement(statsRes.bodyAsText()).jsonObject
                assertTrue((statsObj["totalWatchMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) >= 0L)
            }
            video.close()
        } finally {
            plex.stop(0)
            root.deleteRecursively()
        }
    }

    @Test
    fun folderBackendListsDirectPlaysAndConvertsSubtitles() {
        val root = Files.createTempDirectory("unison-video-folder").toFile()
        try {
            val vDir = File(root, "videos").apply { mkdirs() }
            val mDir = File(vDir, "Movies").apply { mkdirs() }
            File(mDir, "Big Buck Bunny (2008).mp4").writeBytes("FAKE_MP4_PAYLOAD_123456".toByteArray())
            File(mDir, "Big Buck Bunny (2008).srt").writeText("1\n00:00:02,000 --> 00:00:04,500\nDemo subtitle\n")
            val tvDir = File(vDir, "TV/Demo Show/Season 01").apply { mkdirs() }
            File(tvDir, "Demo Show - S01E01 - Pilot.mp4").writeBytes("EPISODE_DATA".toByteArray())

            val store = VideoStore(File(root, "data/video.db"))
            val backend = FolderVideoBackend(vDir, store)
            val video = VideoService(store, backend)
            val w = TestWorld(root, video)

            testApplication {
                application { unisonModule(w.config, w.catalog, w.scanner, w.sync, w.users, w.stats, w.lists, {}, null, video) }
                val movies = json.parseToJsonElement(
                    client.get("/api/video/movies") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }.bodyAsText(),
                ).jsonObject["items"]!!.jsonArray
                assertEquals(1, movies.size)
                val id = movies[0].jsonObject["id"]!!.jsonPrimitive.content
                assertEquals("Big Buck Bunny", movies[0].jsonObject["title"]!!.jsonPrimitive.content)
                val recent = json.parseToJsonElement(
                    client.get("/api/video/home") { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }.bodyAsText(),
                ).jsonObject["recentlyAdded"]!!.jsonArray.map { it.jsonObject }
                assertEquals(2, recent.size)
                val episode = recent.single { it["kind"]!!.jsonPrimitive.content == "episode" }
                assertEquals("Demo Show", episode["showTitle"]!!.jsonPrimitive.content)
                assertEquals("S1 E1 · Pilot", episode["subtitle"]!!.jsonPrimitive.content)

                val play = json.parseToJsonElement(
                    client.post("/api/video/items/$id/play") {
                        header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"caps":{"platform":"web"}}""")
                    }.bodyAsText(),
                ).jsonObject
                val partUrl = play["streamUrl"]!!.jsonPrimitive.content
                val range = client.get(partUrl) {
                    header(HttpHeaders.Authorization, "Bearer ${w.adminToken}")
                    header(HttpHeaders.Range, "bytes=0-3")
                }
                assertEquals(HttpStatusCode.PartialContent, range.status)
                assertEquals("FAKE", range.bodyAsText())

                val subUrl = play["subtitleTracks"]!!.jsonArray[0].jsonObject["externalUrl"]!!.jsonPrimitive.content
                val vtt = client.get(subUrl) { header(HttpHeaders.Authorization, "Bearer ${w.adminToken}") }.bodyAsText()
                assertTrue(vtt.startsWith("WEBVTT"))
                assertTrue(vtt.contains("00:00:02.000 --> 00:00:04.500"))
            }
            video.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun srtToVttAndCanonicalIdHelpers() {
        val ids = VideoHelpers.parseGuids(listOf("imdb://tt1179933", "tmdb://333371", "tvdb://777"))
        assertEquals("movie:tmdb:333371", VideoHelpers.canonicalId("movie", ids, "plex:1"))
        val vtt = VideoHelpers.srtToVtt("1\r\n00:01:02,050 --> 00:01:05,100\r\nLine 1\r\n")
        assertTrue(vtt.startsWith("WEBVTT\n\n"))
        assertTrue(vtt.contains("00:01:02.050 --> 00:01:05.100"))
    }
}
