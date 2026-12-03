package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerRefusalTest {
    @Test fun theServersOwnErrorCarriesItsMessage() {
        val r = ServerRefusal.of(404, "/api/comics/issues/x/position", """{"message":"Unknown issue"}""")
        assertEquals(404, r.status)
        assertTrue(r.ownJson)
        assertEquals("Unknown issue", r.detail)
        assertTrue(r.message!!.startsWith("Server answered 404 for /api/comics/issues/x/position"))
    }

    @Test fun aProxysPageOrAnEmptyBodyIsNotTheServersOwn() {
        assertFalse(ServerRefusal.of(404, "/p", "<html><body>404 Not Found</body></html>").ownJson)
        assertFalse(ServerRefusal.of(404, "/p", "").ownJson)
        assertFalse(ServerRefusal.of(404, "/p", """{"error":"nope"}""").ownJson)
    }
}
