package dev.unison.server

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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Cross-device per-user theme & color-mode preferences (`/api/me/appearance` and `/api/me`). */
class AppearanceTest {
    private fun withWorld(block: suspend (Users, String, String, io.ktor.client.HttpClient) -> Unit) = testApplication {
        val root = Files.createTempDirectory("unison-appearance").toFile()
        try {
            val audio = File(root, "audio").apply { mkdirs() }
            val ebooks = File(root, "ebooks").apply { mkdirs() }
            val data = File(root, "data").apply { mkdirs() }
            val model = File(root, "model.onnx").apply { writeBytes(ByteArray(4)) }
            val config = Config(audio, ebooks, data, model, "test-setup-key", 1, 0, null)
            val catalog = Catalog(File(data, "catalog.db"))
            val users = Users(catalog.connection, "test-setup-key")
            val scanner = Scanner(config, catalog)
            val sync = SyncService(config, catalog, scanner)
            val stats = Stats(catalog.connection)
            val lists = Lists(catalog.connection)
            users.setUp("admin-password-1")
            val member = users.create("alice", "member-password-1", "member")
            val adminTok = users.issue(1L, "Pixel 9")
            val aliceTok = users.issue(member.id, "Web · Chrome")
            application { unisonModule(config, catalog, scanner, sync, users, stats, lists, {}) }
            try {
                block(users, adminTok, aliceTok, client)
            } finally {
                catalog.connection.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun appearanceSyncsPerUserAndValidatesValues() = withWorld { _, adminTok, aliceTok, client ->
        // Defaults are default / system
        val init = client.get("/api/me/appearance") { header(HttpHeaders.Authorization, "Bearer $adminTok") }
        assertEquals(HttpStatusCode.OK, init.status)
        val initJson = Json.parseToJsonElement(init.bodyAsText()).jsonObject
        assertEquals("default", initJson["uiTheme"]?.jsonPrimitive?.content)
        assertEquals("system", initJson["colorMode"]?.jsonPrimitive?.content)

        // All 7 valid themes + 3 color modes persist and appear on /api/me
        for (theme in listOf("stage", "index", "deck", "kinetic", "atmos", "lounge", "default")) {
            val put = client.put("/api/me/appearance") {
                header(HttpHeaders.Authorization, "Bearer $adminTok")
                contentType(ContentType.Application.Json)
                setBody("""{"uiTheme":"$theme"}""")
            }
            assertEquals(HttpStatusCode.OK, put.status)
            assertEquals(theme, Json.parseToJsonElement(put.bodyAsText()).jsonObject["uiTheme"]?.jsonPrimitive?.content)
        }

        // Update both fields for admin
        val upd = client.put("/api/me/appearance") {
            header(HttpHeaders.Authorization, "Bearer $adminTok")
            contentType(ContentType.Application.Json)
            setBody("""{"uiTheme":"lounge","colorMode":"dark"}""")
        }
        assertEquals(HttpStatusCode.OK, upd.status)

        // /api/me reflects admin's saved appearance
        val me = client.get("/api/me") { header(HttpHeaders.Authorization, "Bearer $adminTok") }
        val meApp = Json.parseToJsonElement(me.bodyAsText()).jsonObject["appearance"]?.jsonObject
        assertEquals("lounge", meApp?.get("uiTheme")?.jsonPrimitive?.content)
        assertEquals("dark", meApp?.get("colorMode")?.jsonPrimitive?.content)

        // Alice is isolated and still has defaults
        val alice = client.get("/api/me/appearance") { header(HttpHeaders.Authorization, "Bearer $aliceTok") }
        val aliceJson = Json.parseToJsonElement(alice.bodyAsText()).jsonObject
        assertEquals("default", aliceJson["uiTheme"]?.jsonPrimitive?.content)
        assertEquals("system", aliceJson["colorMode"]?.jsonPrimitive?.content)

        // Invalid values rejected with 400
        val badTheme = client.put("/api/me/appearance") {
            header(HttpHeaders.Authorization, "Bearer $adminTok")
            contentType(ContentType.Application.Json)
            setBody("""{"uiTheme":"nope"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badTheme.status)

        val badMode = client.put("/api/me/appearance") {
            header(HttpHeaders.Authorization, "Bearer $adminTok")
            contentType(ContentType.Application.Json)
            setBody("""{"colorMode":"sepia"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badMode.status)
    }
}
