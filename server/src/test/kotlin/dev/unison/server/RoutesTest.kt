package dev.unison.server

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The real application module on Ktor's test host, over a temporary data folder, an empty book library and a small generated comics folder:
 * who may call what, the status codes the routes promise, and the comics' shelf, places and page images over HTTP.
 */
class RoutesTest {
    private class World(val root: File) {
        val audio = File(root, "audio").apply { mkdirs() }
        val ebooks = File(root, "ebooks").apply { mkdirs() }
        val library = File(root, "comics").apply { mkdirs() }
        val data = File(root, "data").apply { mkdirs() }
        val model = File(root, "model.onnx").apply { writeBytes(ByteArray(4)) }
        val config = Config(audio, ebooks, data, model, "test-setup-key", 1, 0, library)
        val catalog = Catalog(File(data, "catalog.db"))
        val users = Users(catalog.connection, "test-setup-key")
        val scanner = Scanner(config, catalog)
        val sync = SyncService(config, catalog, scanner)
        val stats = Stats(catalog.connection)
        val lists = Lists(catalog.connection)
        val comics = Comics(catalog.connection)
        val archives = ComicArchives(ComicCache(File(data, "comic-cache"), 50L shl 20, null), null)
        val comicScanner = ComicScanner(library, comics, catalog, archives, ComicCovers(File(data, "comic-covers").apply { mkdirs() }, archives))
        val lib = ComicLibrary(config, comics, archives, comicScanner, ComicCovers(File(data, "comic-covers"), archives), ComicPanels(catalog.connection, comics, archives, PanelMode.OFF))
        lateinit var admin: String
        lateinit var ann: String
        lateinit var ben: String
        var annId = 0L
        var benId = 0L

        fun png(shade: Int): ByteArray {
            val image = BufferedImage(8, 12, BufferedImage.TYPE_INT_RGB)
            for (x in 0 until 8) for (y in 0 until 12) image.setRGB(x, y, (shade * 40 + x + y) and 0xFFFFFF)
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }

        fun comic(relative: String, pages: Int) {
            val file = File(library, relative).apply { parentFile.mkdirs() }
            ZipOutputStream(file.outputStream()).use { z -> for (n in 1..pages) { z.putNextEntry(ZipEntry("p%02d.png".format(n))); z.write(png(n)); z.closeEntry() } }
        }

        /** A comic whose one page is a byte over the cap: stored deflated, so the file is small. */
        fun hugePage(relative: String) {
            val file = File(library, relative).apply { parentFile.mkdirs() }
            ZipOutputStream(file.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("p01.png"))
                val chunk = ByteArray(1 shl 20)
                repeat(64) { z.write(chunk) }
                z.write(0)
                z.closeEntry()
            }
        }

        init {
            assertTrue(users.setUp("an admin password"))
            admin = users.issue(1, "Test admin")
            val a = users.create("ann", "ann's password", "member"); val b = users.create("ben", "ben's password", "member")
            ann = users.issue(a.id, "Ann's phone"); ben = users.issue(b.id, "Ben's phone"); annId = a.id; benId = b.id
            comic("Night Owl (2020)/Night Owl 001.cbz", 3); comic("Night Owl (2020)/Night Owl 002.cbz", 4)
            comic("Moon Walk/Moon Walk 001.cbz", 2)
            hugePage("Big Book (2021)/Big Book 001.cbz")
            File(library, "Broken (2022)").mkdirs(); File(library, "Broken (2022)/Broken 001.cbz").writeText("not an archive")
            comicScanner.scan()
            catalog.upsertWork("w1", "A Book", "An Author", "a book", "an author")
        }

        fun close() { catalog.connection.close(); root.deleteRecursively() }
        fun seriesId(name: String) = comics.visibleSeries().first { it.name == name }.id
        fun issueId(series: String, file: String) = comics.issues(seriesId(series)).first { File(it.path).name == file }.id
    }

    private fun world(block: suspend ApplicationTestBuilder.(World) -> Unit) {
        val w = World(Files.createTempDirectory("unison-routes-").toFile())
        try {
            testApplication {
                application { unisonModule(w.config, w.catalog, w.scanner, w.sync, w.users, w.stats, w.lists, {}, w.lib) }
                block(w)
            }
        } finally { w.close() }
    }

    private suspend fun HttpClient.call(method: HttpMethod, path: String, token: String? = null, body: String? = null, cookie: String? = null, device: String? = null): HttpResponse =
        request(path) {
            this.method = method
            if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
            if (cookie != null) header(HttpHeaders.Cookie, "unison=$cookie")
            if (device != null) header("X-Device", device)
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText())

    // ---- every route needs a session, bar the three that say so

    /** Every `/api` route in the application's routing tree, as (method, path with example values). */
    private suspend fun ApplicationTestBuilder.apiRoutes(): List<Pair<HttpMethod, String>> {
        startApplication()
        val routing = application.routing { }
        val found = routing.getAllRoutes().mapNotNull { r ->
            val text = r.toString()
            val m = Regex("^(.*)/\\(method:([A-Z]+)\\)$").matchEntire(text) ?: return@mapNotNull null
            val path = m.groupValues[1].replace("{year?}", "2026").replace(Regex("\\{n\\}"), "0").replace(Regex("\\{[^}]+\\}"), "x")
            HttpMethod.parse(m.groupValues[2]) to path
        }.filter { it.second.startsWith("/api") }.distinct()
        return found
    }

    private val open = setOf("/api/health", "/api/login", "/api/setup")

    @Test fun `every api route but health, login and setup answers 401 without a session`() = world { w ->
        val routes = apiRoutes()
        assertTrue(routes.size > 80, "the walk found only ${routes.size} routes")
        // Spot checks that the walk sees every group the audit named, so a changed route tree cannot hide one.
        for (needle in listOf("/api/works", "/api/me/shelf", "/api/me/continue", "/api/me/comics/shelf", "/api/comics", "/api/comics/panels", "/api/comics/issues/x/cover", "/api/comics/issues/x/pages/0", "/api/works/x/cover", "/api/users", "/api/requests"))
            assertTrue(routes.any { it.second == needle }, "no route $needle in the tree")
        var checked = 0
        for ((method, path) in routes) {
            if (path in open) continue
            val r = client.call(method, path, body = if (method == HttpMethod.Get || method == HttpMethod.Delete) null else "{}")
            assertEquals(HttpStatusCode.Unauthorized, r.status, "$method $path answered ${r.status} without a session")
            checked++
        }
        assertTrue(checked > 80)
        // The public ones really are public.
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Get, "/api/health").status)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Get, "/api/setup").status)
        // An invented path and a wrong token are refused alike, and a path nothing serves is 404 only for a signed-in caller.
        assertEquals(HttpStatusCode.Unauthorized, client.call(HttpMethod.Get, "/api/nothing-here").status)
        assertEquals(HttpStatusCode.Unauthorized, client.call(HttpMethod.Get, "/api/works", token = "0".repeat(64)).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/nothing-here", token = w.admin).status)
    }

    // ---- who may do what

    @Test fun `a member is refused the admin routes with 403 and an admin is not`() = world { w ->
        val adminRoutes = listOf(
            HttpMethod.Get to "/api/users", HttpMethod.Get to "/api/users/audit", HttpMethod.Get to "/api/users/backups", HttpMethod.Post to "/api/users/backup",
            HttpMethod.Get to "/api/users/overview", HttpMethod.Put to "/api/users/${w.benId}/role", HttpMethod.Delete to "/api/users/${w.benId}/data",
            HttpMethod.Delete to "/api/users/${w.benId}/tokens", HttpMethod.Post to "/api/users", HttpMethod.Delete to "/api/users/${w.benId}",
            HttpMethod.Post to "/api/users/${w.benId}/password", HttpMethod.Get to "/api/pairing", HttpMethod.Post to "/api/scan", HttpMethod.Post to "/api/scan/accept-empty",
            HttpMethod.Put to "/api/requests/1", HttpMethod.Get to "/api/works/w1/meta", HttpMethod.Put to "/api/works/w1/meta", HttpMethod.Get to "/api/works/w1/meta/lookup",
            HttpMethod.Get to "/api/works/w1/meta/image", HttpMethod.Put to "/api/works/w1/audio-only", HttpMethod.Delete to "/api/works/w1/audio-only",
            HttpMethod.Delete to "/api/works/w1/pair", HttpMethod.Put to "/api/works/w1/pair", HttpMethod.Post to "/api/works/w1/sync?restart=true", HttpMethod.Delete to "/api/works/w1/sync",
            HttpMethod.Put to "/api/comics/series/${w.seriesId("Night Owl")}/direction",
        )
        for ((method, path) in adminRoutes) {
            val body = if (method == HttpMethod.Get || method == HttpMethod.Delete) null else "{}"
            val member = client.call(method, path, token = w.ann, body = body)
            assertEquals(HttpStatusCode.Forbidden, member.status, "$method $path for a member: ${member.bodyAsText()}")
            assertEquals("Only an admin can do that", member.json().jsonObject["message"]!!.jsonPrimitive.content)
        }
        // For an admin the same routes get past the role check (whatever they then answer about the body).
        for ((method, path) in adminRoutes.take(3)) assertEquals(HttpStatusCode.OK, client.call(method, path, token = w.admin).status, "$method $path")
        // Starting a sync is the household's; a work with neither form cannot sync.
        assertEquals(HttpStatusCode.Conflict, client.call(HttpMethod.Post, "/api/works/w1/sync", token = w.ann).status)
        assertEquals(HttpStatusCode.BadRequest, client.call(HttpMethod.Post, "/api/works/missing/sync", token = w.ann).status)
    }

    @Test fun `a person's shelf, places and continue answer are their own`() = world { w ->
        val owl = w.seriesId("Night Owl"); val one = w.issueId("Night Owl", "Night Owl 002.cbz") // four pages: page 2 is not the end
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Put, "/api/me/comics/shelf/series/$owl", token = w.ann).status)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Put, "/api/comics/issues/$one/position", token = w.ann, body = """{"page":2}""").status)
        // Ben sees none of it.
        val shelf = client.call(HttpMethod.Get, "/api/me/comics/shelf", token = w.ben).json().jsonObject
        assertEquals(0, shelf["entries"]!!.jsonArray.size)
        assertTrue(client.call(HttpMethod.Get, "/api/comics/continue", token = w.ben).json().jsonObject["item"] is kotlinx.serialization.json.JsonNull)
        assertEquals("0", client.call(HttpMethod.Get, "/api/comics/issues/$one/position", token = w.ben).json().jsonObject["page"]!!.jsonPrimitive.content)
        assertEquals(0, client.call(HttpMethod.Get, "/api/me/continue", token = w.ben).json().jsonObject.let { (it["items"] ?: it["cards"] ?: JsonArray(emptyList())).jsonArray.size })
        // Ben's own changes leave Ann's as they were.
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Put, "/api/comics/issues/$one/position", token = w.ben, body = """{"page":1}""", device = "Ben's phone").status)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Delete, "/api/me/comics/shelf/series/$owl", token = w.ben).status)
        assertEquals("2", client.call(HttpMethod.Get, "/api/comics/issues/$one/position", token = w.ann).json().jsonObject["page"]!!.jsonPrimitive.content)
        assertEquals(1, client.call(HttpMethod.Get, "/api/me/comics/shelf", token = w.ann).json().jsonObject["entries"]!!.jsonArray.size)
        val ann = client.call(HttpMethod.Get, "/api/comics/continue", token = w.ann).json().jsonObject["item"]!!.jsonObject
        assertEquals(one, ann["issue"]!!.jsonPrimitive.content); assertEquals("2", ann["page"]!!.jsonPrimitive.content)
        // The series list counts reading per person.
        val annList = client.call(HttpMethod.Get, "/api/comics", token = w.ann).json().jsonObject["series"]!!.jsonArray.first { it.jsonObject["id"]!!.jsonPrimitive.content == owl }.jsonObject
        val benList = client.call(HttpMethod.Get, "/api/comics", token = w.ben).json().jsonObject["series"]!!.jsonArray.first { it.jsonObject["id"]!!.jsonPrimitive.content == owl }.jsonObject
        assertEquals("1", annList["reading"]!!.jsonPrimitive.content)
        assertEquals("1", benList["reading"]!!.jsonPrimitive.content, "Ben's own place, page 1, is his own")
    }

    // ---- comics over HTTP

    @Test fun `the comics shelf puts, deletes and reads back`() = world { w ->
        val owl = w.seriesId("Night Owl"); val moon = w.seriesId("Moon Walk"); val two = w.issueId("Night Owl", "Night Owl 002.cbz")
        suspend fun entries() = client.call(HttpMethod.Get, "/api/me/comics/shelf", token = w.ann).json().jsonObject["entries"]!!.jsonArray
        assertEquals(0, entries().size)
        val put = client.call(HttpMethod.Put, "/api/me/comics/shelf/series/$owl", token = w.ann).json().jsonObject
        assertEquals(true, put["enabled"]!!.jsonPrimitive.content.toBoolean()); assertEquals(1, put["entries"]!!.jsonArray.size)
        assertEquals(1, entries().size)
        assertEquals("series", entries()[0].jsonObject["kind"]!!.jsonPrimitive.content)
        // A single issue of a series that is shelved is already shown there; one of an unshelved series is its own entry.
        client.call(HttpMethod.Put, "/api/me/comics/shelf/issues/$two", token = w.ann)
        assertEquals(1, entries().size)
        client.call(HttpMethod.Put, "/api/me/comics/shelf/series/$moon", token = w.ann)
        assertEquals(2, entries().size)
        assertEquals(1, client.call(HttpMethod.Delete, "/api/me/comics/shelf/series/$owl", token = w.ann).json().jsonObject["entries"]!!.jsonArray.size)
        assertEquals(1, entries().size)
        client.call(HttpMethod.Delete, "/api/me/comics/shelf/series/$moon", token = w.ann)
        assertEquals(0, entries().size)
        // An unknown series or issue is a 404; unshelving what was never shelved is harmless.
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/me/comics/shelf/series/nope", token = w.ann).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/me/comics/shelf/issues/nope", token = w.ann).status)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Delete, "/api/me/comics/shelf/series/nope", token = w.ann).status)
    }

    @Test fun `unknown ids and unready issues are 404, a stale save is 409, an oversized page is 413`() = world { w ->
        val one = w.issueId("Night Owl", "Night Owl 001.cbz")
        for (path in listOf("/api/comics/series/nope", "/api/comics/issues/nope", "/api/comics/issues/nope/pages/0", "/api/comics/issues/nope/cover", "/api/comics/issues/nope/download", "/api/comics/issues/nope/panels", "/api/comics/issues/nope/position"))
            assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, path, token = w.ann).status, path)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/comics/issues/nope/position", token = w.ann, body = """{"page":1}""").status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/comics/issues/nope/read", token = w.ann).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Delete, "/api/comics/issues/nope/read", token = w.ann).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/3", token = w.ann).status, "past the last page")
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/-1", token = w.ann).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/abc", token = w.ann).status)
        // The file that is no archive is listed (as unreadable) but has no pages to send.
        val broken = w.comics.issues(w.seriesId("Broken")).single()
        assertEquals("unreadable", broken.status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/issues/${broken.id}/pages/0", token = w.ann).status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/issues/${broken.id}/download", token = w.ann).status)
        // Another device saved since the client's last look: 409 with that place, and nothing is written.
        val first = client.call(HttpMethod.Put, "/api/comics/issues/$one/position", token = w.ann, body = """{"page":1}""", device = "Phone")
        assertEquals(HttpStatusCode.OK, first.status)
        val updated = first.json().jsonObject["updated"]!!.jsonPrimitive.content.toLong()
        val stale = client.call(HttpMethod.Put, "/api/comics/issues/$one/position?base=${updated - 1}", token = w.ann, body = """{"page":2}""", device = "Web")
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("1", stale.json().jsonObject["page"]!!.jsonPrimitive.content)
        assertEquals("1", client.call(HttpMethod.Get, "/api/comics/issues/$one/position", token = w.ann, device = "Web").json().jsonObject["page"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Put, "/api/comics/issues/$one/position?base=$updated", token = w.ann, body = """{"page":2}""", device = "Web").status)
        // A negative page is a 400.
        assertEquals(HttpStatusCode.BadRequest, client.call(HttpMethod.Put, "/api/comics/issues/$one/position", token = w.ann, body = """{"page":-1}""").status)
        // A page over 64 MB is 413 and says so.
        val big = w.comics.issues(w.seriesId("Big Book")).single()
        assertTrue(big.ready)
        val huge = client.call(HttpMethod.Get, "/api/comics/issues/${big.id}/pages/0", token = w.ann)
        assertEquals(HttpStatusCode.PayloadTooLarge, huge.status)
        assertTrue(huge.bodyAsText().contains("64 MB"))
    }

    @Test fun `a series' reading direction takes ltr, rtl or blank and refuses anything else`() = world { w ->
        val owl = w.seriesId("Night Owl")
        suspend fun set(value: String, token: String = w.admin) = client.call(HttpMethod.Put, "/api/comics/series/$owl/direction", token = token, body = """{"direction":"$value"}""")
        // Household-wide direction is admin-only; members are refused with 403.
        assertEquals(HttpStatusCode.Forbidden, set("rtl", w.ann).status)
        val rtl = set("rtl")
        assertEquals(HttpStatusCode.OK, rtl.status); assertEquals("rtl", rtl.json().jsonObject["direction"]!!.jsonPrimitive.content)
        assertEquals("rtl", client.call(HttpMethod.Get, "/api/comics/series/$owl", token = w.ben).json().jsonObject["series"]!!.jsonObject["direction"]!!.jsonPrimitive.content)
        assertEquals("ltr", set("ltr").json().jsonObject["direction"]!!.jsonPrimitive.content)
        assertEquals("ltr", set("").json().jsonObject["direction"]!!.jsonPrimitive.content, "blank follows the files, which say left to right")
        for (bad in listOf("up", "RTL", " rtl", "left")) {
            val r = set(bad)
            assertEquals(HttpStatusCode.BadRequest, r.status, bad)
            assertEquals("Direction is ltr, rtl or empty", r.json().jsonObject["message"]!!.jsonPrimitive.content)
        }
        assertEquals(HttpStatusCode.BadRequest, client.call(HttpMethod.Put, "/api/comics/series/$owl/direction", token = w.admin, body = """{"nothing":1}""").status)
        assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/comics/series/nope/direction", token = w.admin, body = """{"direction":"rtl"}""").status)
        assertTrue(w.users.auditLog().any { it.action == "comic direction set" })
    }

    @Test fun `a device id and name sent with a place are cut to sixty characters`() = world { w ->
        val one = w.issueId("Night Owl", "Night Owl 001.cbz")
        val long = "d".repeat(500)
        val r = client.call(HttpMethod.Put, "/api/comics/issues/$one/position", token = w.ann, body = """{"page":1,"device":"$long","name":"${"n".repeat(500)}"}""")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(60, r.json().jsonObject["by"]!!.jsonPrimitive.content.length)
        val stored = w.catalog.connection.createStatement().use { s -> s.executeQuery("SELECT device, name FROM comic_progress").use { it.next(); it.getString(1) to it.getString(2) } }
        assertEquals(60, stored.first.length); assertEquals(60, stored.second.length)
    }

    @Test fun `the browser's cookie opens comic page images and covers and nothing else`() = world { w ->
        val one = w.issueId("Night Owl", "Night Owl 001.cbz")
        val login = client.call(HttpMethod.Post, "/api/login", body = """{"name":"ann","password":"ann's password","device":"Web","web":true}""")
        assertEquals(HttpStatusCode.OK, login.status)
        val setCookie = login.headers.getAll(HttpHeaders.SetCookie).orEmpty().single { it.startsWith("unison=") }
        assertTrue("HttpOnly" in setCookie && "SameSite=Strict" in setCookie)
        val cookie = setCookie.substringAfter("unison=").substringBefore(';')
        val page = client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/1", cookie = cookie)
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals(ContentType.Image.PNG, page.contentType()?.withoutParameters())
        assertContentEquals(w.png(2), page.bodyAsBytes())
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Get, "/api/comics/issues/$one/cover", cookie = cookie).status)
        // The same cookie is no key to the JSON routes, to the downloads, or to anything that changes state.
        for ((method, path) in listOf(
            HttpMethod.Get to "/api/comics", HttpMethod.Get to "/api/comics/issues/$one", HttpMethod.Get to "/api/comics/issues/$one/download", HttpMethod.Get to "/api/comics/issues/$one/panels",
            HttpMethod.Get to "/api/comics/issues/$one/position", HttpMethod.Put to "/api/comics/issues/$one/position", HttpMethod.Put to "/api/comics/issues/$one/read",
            HttpMethod.Get to "/api/me/comics/shelf", HttpMethod.Get to "/api/me", HttpMethod.Get to "/api/me/continue", HttpMethod.Get to "/api/works",
        )) assertEquals(HttpStatusCode.Unauthorized, client.call(method, path, cookie = cookie, body = if (method == HttpMethod.Put) """{"page":1}""" else null).status, "$method $path")
        // A made-up cookie, and a cookie that has been signed out, open nothing.
        assertEquals(HttpStatusCode.Unauthorized, client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/1", cookie = "0".repeat(64)).status)
        w.users.revokeAll(w.annId)
        assertEquals(HttpStatusCode.Unauthorized, client.call(HttpMethod.Get, "/api/comics/issues/$one/pages/1", cookie = cookie).status)
    }

    @Test fun `a download is a zip with no ETag, since it is never stored`() = world { w ->
        val one = w.issueId("Night Owl", "Night Owl 001.cbz")
        val r = client.call(HttpMethod.Get, "/api/comics/issues/$one/download", token = w.ann)
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(ContentType.Application.Zip, r.contentType()?.withoutParameters())
        assertNull(r.headers[HttpHeaders.ETag])
        assertEquals("private, no-store", r.headers[HttpHeaders.CacheControl])
        assertTrue(r.headers[HttpHeaders.ContentDisposition]!!.contains("issue-$one.zip"))
        val names = java.util.zip.ZipInputStream(r.bodyAsBytes().inputStream()).use { z -> generateSequence { z.nextEntry }.map { it.name }.toList() }
        assertEquals(listOf("0000.png", "0001.png", "0002.png"), names)
    }

    @Test fun `with no comics folder the list says off and the rest is not there`() {
        val w = World(Files.createTempDirectory("unison-routes-off-").toFile())
        try {
            testApplication {
                application { unisonModule(w.config, w.catalog, w.scanner, w.sync, w.users, w.stats, w.lists, {}, null) }
                assertEquals(false, client.call(HttpMethod.Get, "/api/comics", token = w.ann).json().jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
                assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Get, "/api/comics/continue", token = w.ann).status)
                assertEquals(false, client.call(HttpMethod.Get, "/api/me/comics/shelf", token = w.ann).json().jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())
                assertEquals(HttpStatusCode.NotFound, client.call(HttpMethod.Put, "/api/me/comics/shelf/series/x", token = w.ann).status)
                assertEquals(HttpStatusCode.Unauthorized, client.call(HttpMethod.Get, "/api/comics").status)
            }
        } finally { w.close() }
    }

    @Test fun `the lists load no page names and a single issue still has them`() = world { w ->
        val owl = w.seriesId("Night Owl")
        assertTrue(w.comics.issues(owl).all { it.pageNames.isEmpty() })
        assertTrue(w.comics.issuesBySeries().values.flatten().all { it.pageNames.isEmpty() })
        assertEquals(3, w.comics.issue(w.issueId("Night Owl", "Night Owl 001.cbz"))!!.pageNames.size)
        // What is built from a list is complete without them.
        assertEquals(2, w.comics.issuesBySeries()[owl]!!.size)
        assertEquals(HttpStatusCode.OK, client.call(HttpMethod.Get, "/api/comics", token = w.ann).status)
    }
}
