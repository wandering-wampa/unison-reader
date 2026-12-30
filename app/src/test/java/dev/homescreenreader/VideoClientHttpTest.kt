package dev.homescreenreader

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoClientHttpTest {

    private fun withServer(responses: List<Pair<Int, String>>, block: (VideoClient, List<String>) -> Unit) {
        val paths = mutableListOf<String>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val t = thread(isDaemon = true) {
                for ((code, bodyText) in responses) {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        val reqLine = reader.readLine().orEmpty()
                        var len = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                len = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (len > 0) reader.read(CharArray(len))
                        paths += reqLine.substringAfter(' ').substringBefore(' ')
                        val bytes = bodyText.toByteArray(Charsets.UTF_8)
                        val reason = when (code) {
                            200 -> "OK"
                            401 -> "Unauthorized"
                            403 -> "Forbidden"
                            404 -> "Not Found"
                            409 -> "Conflict"
                            else -> "Status"
                        }
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${bytes.size}\r\n\r\n".toByteArray())
                        out.write(bytes)
                    }
                }
            }
            val client = VideoClient("http://127.0.0.1:${server.localPort}", "tok-123", "dev-1")
            block(client, paths)
            t.join(5000)
        }
    }

    @Test fun savePositionSerializesBaseZeroAndHandles409Conflict() {
        val savedJson = """{"positionMs":30000,"durationMs":600000,"finished":false,"watched":false,"device":"dev-1","deviceName":"Phone","updated":1001}"""
        val conflictJson = """{"place":{"positionMs":400000,"durationMs":600000,"finished":false,"watched":false,"device":"tv-1","deviceName":"Fire TV","updated":2002}}"""
        withServer(
            listOf(
                200 to savedJson,
                409 to conflictJson,
                200 to savedJson,
            ),
        ) { client, paths ->
            val r0 = client.savePosition("movie:1", 30_000L, 600_000L, baseMs = 0L)
            assertTrue(r0 is VideoClient.SaveResult.Saved)
            assertEquals(1001L, r0.place.updated)

            val rConflict = client.savePosition("movie:1", 30_000L, 600_000L, baseMs = 1001L)
            assertTrue(rConflict is VideoClient.SaveResult.Conflict)
            assertEquals(400_000L, rConflict.remote.positionMs)
            assertEquals(2002L, rConflict.remote.updated)

            val rForced = client.savePosition("movie:1", 30_000L, 600_000L, baseMs = null)
            assertTrue(rForced is VideoClient.SaveResult.Saved)

            assertEquals(
                listOf(
                    "/api/video/items/movie%3A1/position?base=0",
                    "/api/video/items/movie%3A1/position?base=1001",
                    "/api/video/items/movie%3A1/position",
                ),
                paths,
            )
        }
    }

    @Test fun householdParsesAccountIdAdminOwnAccountAndThrowsRefusalOn401() {
        val hhJson = """{"accountId":7,"activeId":9,"remember":false,"admin":false,"ownAccount":false,"profiles":[{"id":7,"name":"Alice","locked":true},{"id":9,"name":"Bob","locked":false}]}"""
        withServer(
            listOf(
                200 to hhJson,
                404 to """{"message":"Not found"}""",
                401 to """{"message":"Expired"}""",
            ),
        ) { client, _ ->
            val hh = client.household()
            assertEquals(7L, hh?.accountId)
            assertEquals(9L, hh?.activeId)
            assertFalse(hh?.admin ?: true)
            assertFalse(hh?.ownAccount ?: true)
            assertEquals(2, hh?.profiles?.size)

            assertNull(client.household())

            val err = assertFailsWith<ServerRefusal> { client.household() }
            assertEquals(401, err.status)
            assertTrue(ClientErrors.isUnauthorized(err))
        }
    }

    @Test fun discoveryActivityParsesPermissionsAndRequest403SurfacesDetail() {
        val actJson = """{"admin":false,"saved":[],"fresh":[],"following":[],"notifications":[],"permissions":{"movies":false,"shows":true,"seasons":true,"fourK":false,"approve":false,"weekly":5,"used":5}}"""
        val lockedJson = """{"message":"Choose a user first"}"""
        val forbiddenJson = """{"message":"Movie requests are disabled for this profile."}"""
        withServer(
            listOf(
                200 to actJson,
                403 to forbiddenJson,
                403 to lockedJson,
            ),
        ) { client, _ ->
            val activity = client.discoveryActivity()
            assertFalse(activity.permissions.movies)
            assertTrue(activity.permissions.shows)
            assertEquals(5, activity.permissions.weekly)
            assertEquals(5, activity.permissions.used)

            val item = VideoClient.Discovery("movie", "123", "Sample", 2024, "", null, null, "missing", -1, "")
            val reqErr = assertFailsWith<ServerRefusal> { client.requestTitle(item) }
            assertEquals(403, reqErr.status)
            assertEquals("Movie requests are disabled for this profile.", ClientErrors.discoveryRequestError(reqErr))

            val lockedErr = assertFailsWith<ServerRefusal> { client.home() }
            assertTrue(ClientErrors.isChooseViewerRequired(lockedErr))
        }
    }
}
