package dev.unison.server.video

import com.sun.net.httpserver.HttpServer
import dev.unison.server.*
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import kotlin.test.*
import org.json.JSONObject

class SeerrPilotTest {
    private class Fake : AutoCloseable {
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = URI("http://127.0.0.1:" + http.address.port)
        @Volatile var permission = 32
        @Volatile var state = 1
        @Volatile var wrongId = false
        @Volatile var posts = 0
        @Volatile var failPost = false
        @Volatile var body = JSONObject()
        @Volatile var downloads = "[]"
        init {
            http.createContext("/api/v1/") { x ->
                x.use {
                    fun reply(text: String, code: Int = 200) {
                        val bytes = text.toByteArray()
                        x.sendResponseHeaders(code, bytes.size.toLong())
                        x.responseBody.write(bytes)
                    }
                    fun request() = JSONObject().put("id", 73).put("status", state).put("is4k", false)
                        .put("requestedBy", JSONObject().put("id", 9))
                        .put("media", JSONObject().put("tmdbId", if (wrongId) 44 else 42)
                            .put("downloadStatus", org.json.JSONArray(downloads)))
                        .put("type", body.getString("mediaType"))
                        .put("seasons", org.json.JSONArray("""[{"seasonNumber":2}]""")).toString()
                    val path = x.requestURI.path.removePrefix("/api/v1/")
                    when {
                        path == "settings/public" -> reply("{}")
                        path == "auth/local" -> {
                            x.responseHeaders.add("Set-Cookie", "connect.sid=fixture; HttpOnly")
                            reply("{}")
                        }
                        x.requestHeaders.getFirst("Cookie") != "connect.sid=fixture" -> reply("{}",403)
                        path == "auth/me" -> reply("""{"id":9,"permissions":$permission}""")
                        path == "request" && x.requestMethod == "POST" -> {
                            posts++
                            body = JSONObject(x.requestBody.bufferedReader().readText())
                            if (failPost) return@use
                            reply(request(), 201)
                        }
                        path == "request/73" && x.requestMethod == "GET" -> reply(request())
                        else -> reply("{}",404)
                    }
                }
            }
            http.start()
        }
        fun pilot(key: String = "movie:tmdb:42", scope: List<Int> = emptyList()) =
            SeerrPilot(7, 2, key, scope, origin, 9) { JSONObject() }
        override fun close() = http.stop(0)
    }

    private val metadata = object : AcquisitionBackend {
        override fun library() = emptyList<DiscoveryCard>()
        override fun discover(kind: String,row: String,q: String) = emptyList<DiscoveryCard>()
        override fun details(kind: String, tmdb: String) = DiscoveryDetails(DiscoveryCard(kind,tmdb,"Fixture"))
        override fun submit(kind: String,tmdb: String): Long = error("Metadata writes prohibited")
        override fun status(id: Long): RequestStatus = error("Wrong upstream")
        override fun image(size: String,file: String): ByteArray = error("Unexpected image")
    }

    private val reviewer = HouseholdPolicy(approve = true)
    private fun exercise(block: (Fake,File,PreviewVideoBackend) -> Unit) {
        val root = Files.createTempDirectory("pilot").toFile()
        try {
            Fake().use { fake ->
                VideoStore(File(root,"video.db")).use { db ->
                    val video = PreviewVideoBackend(root,File(root,"manifest.json").apply { writeText("[]") },db)
                    try { block(fake, root, video) } finally { video.close() }
                }
            }
        } finally { root.deleteRecursively() }
    }
    private fun desk(fake: Fake, root: File, video: PreviewVideoBackend) =
        PreviewDesk(metadata,root,video,pilot=fake.pilot(),sandbox=false,lab=false).apply {
            offlinePolicy = { HouseholdPolicy() }
        }

    @Test fun existingSandboxTicketRequiresExplicitApprovalAndSurvivesRestart() = exercise { fake, root, video ->
        val sandbox = PreviewDesk(metadata,root,video,sandbox=true)
        sandbox.details(2,"movie","42")
        val old = sandbox.request(2,"Member","movie","42",emptyList())
        val d = desk(fake,root,video)
        assertEquals("pending",d.requests(2).single().status)
        assertEquals(old.requestId,d.request(2,"Member","movie","42",emptyList()).requestId)
        assertEquals(1,d.weeklyUsage()[2L])
        assertFails { d.decide(old.requestId,true,8,reviewer,true) }
        assertFails { d.decide(old.requestId,true,7,HouseholdPolicy()) }
        d.offlinePolicy = { HouseholdPolicy(kids=true) }
        assertFails { d.decide(old.requestId,true,7,reviewer,true) }
        d.offlinePolicy = { HouseholdPolicy() }
        assertFails { d.decide(old.requestId,true,7,reviewer) }
        assertTrue(d.activity(2, HouseholdPolicy()).seerrPilot)
        assertEquals(0,fake.posts)
        assertEquals("external_pending",d.decide(old.requestId,true,7,reviewer,true).status)
        assertEquals(setOf("mediaType","mediaId","is4k"),fake.body.keySet())
        assertEquals("movie",fake.body.getString("mediaType"))
        assertEquals(42,fake.body.getInt("mediaId"))
        assertFalse(fake.body.getBoolean("is4k"))
        fake.state = 2
        fake.downloads = """[{"size":100,"sizeLeft":37}]"""
        val next = desk(fake,root,video)
        val downloading = next.requests(2).single()
        assertEquals("downloading",downloading.status)
        assertEquals(63,downloading.progress)
        assertFails { next.decide(old.requestId,true,7,reviewer,true) }
        fake.state = 5
        val done = desk(fake,root,video).requests(2).single()
        assertEquals("processing",done.status)
        assertEquals("",done.playId)
        val imported = org.json.JSONArray("""[{"kind":"movie","tmdb":"42","title":"Fixture","path":"Movies/a.mp4"}]""")
        video.prepare(imported, 12345L)()
        next.arrivals()
        next.arrivals()
        val restored = desk(fake,root,video)
        assertEquals("movie:tmdb:42",restored.requests(2).single().playId)
        assertEquals(1,restored.activity(2,HouseholdPolicy()).notifications.count { it.text.endsWith("ready to watch") })
        assertTrue(restored.activity(8,HouseholdPolicy()).notifications.isEmpty())
        assertEquals(1,fake.posts)
    }

    @Test fun ambiguousSendCannotReplay() = exercise { fake, root, video ->
        val d = desk(fake,root,video)
        d.details(2,"movie","42")
        val id = d.request(2,"Member","movie","42",emptyList()).requestId
        fake.failPost = true
        assertEquals("review",d.decide(id,true,7,reviewer,true).status)
        val restart = desk(fake,root,video)
        assertEquals("review",restart.requests(2).single().status)
        assertFails { restart.decide(id,true,7,reviewer,true) }
        assertEquals(1,fake.posts)
    }

    @Test fun deniedAndDeclinedNeverSend() = exercise { fake,root,video ->
        val d = desk(fake,root,video)
        d.details(2,"movie","42")
        d.details(3,"movie","42")
        d.details(2,"movie","43")
        assertFails { d.request(3,"Other","movie","42",emptyList()) }
        assertFails { d.request(2,"Member","movie","43",emptyList()) }
        assertFails { d.request(2,"Member","movie","42",emptyList(),HouseholdPolicy(fourK=true),true) }
        val id = d.request(2,"Member","movie","42",emptyList()).requestId
        assertEquals("declined",d.decide(id,false,7,reviewer).status)
        assertEquals(0,fake.posts)
    }

    @Test fun leastPrivilegeAndExactSeason() = Fake().use { fake ->
        val pilot = fake.pilot("show:tmdb:42",listOf(2))
        for (permission in listOf(2,160,48,0)) {
            fake.permission = permission
            assertFails { pilot.submit() }
        }
        assertEquals(0,fake.posts)
        fake.permission = 32
        assertEquals(73L,pilot.submit())
        assertEquals("tv",fake.body.getString("mediaType"))
        assertEquals("[2]",fake.body.getJSONArray("seasons").toString())
        fake.wrongId = true
        assertFails { pilot.status(73) }
        fake.wrongId = false
        fake.state = 3
        assertEquals("declined",pilot.status(73).status)
        fake.state = 4
        assertEquals("failed",pilot.status(73).status)
    }

    @Test fun disabledByDefaultAndRejectsMixedModes() {
        assertNull(SeerrPilot.configured(emptyMap()))
        assertFailsWith<IllegalStateException> { SeerrPilot.configured(mapOf("UNISON_SEERR_PILOT" to "unused",
            "UNISON_HOUSEHOLD_SANDBOX" to "1")) }
        assertFails { SeerrPilot(1,2,"movie:tmdb:42",emptyList(),URI("http://example.org"),9) { JSONObject() } }
    }
}
