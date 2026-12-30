package dev.unison.server

import kotlin.test.*
import org.json.JSONObject

class AccountMoviesTest {
    private val grant = JSONObject("""{"enabled":true,"member":3,"requesters":[
        {"requester":21,"created":100,"since":200},{"requester":22,"created":150,"since":300}]}""")

    private fun allowed(id: Long, policy: HouseholdPolicy = HouseholdPolicy(), kind: String = "movie",
                        fourK: Boolean = false, seasons: List<Int> = emptyList(), now: Long = 300) =
        AccountMovies.permits(grant, id, policy, kind, fourK, seasons, now)

    @Test fun grantsOnlyListedUsersFromTheirOwnCutover() {
        assertTrue(allowed(21, now = 200))
        assertFalse(allowed(22, now = 299))
        assertTrue(allowed(22))
        assertFalse(allowed(23, HouseholdPolicy(approve = true)))
        assertFalse(allowed(22, HouseholdPolicy(kids = true)))
        assertFalse(allowed(22, HouseholdPolicy(movies = false)))
        assertFalse(allowed(22, kind = "show"))
        assertFalse(allowed(22, fourK = true))
        assertFalse(allowed(22, seasons = listOf(1)))
        grant.put("enabled", false)
        assertFalse(allowed(21))
    }

    @Test fun ambiguousOrInvalidGrantsStayLocal() {
        val list = grant.getJSONArray("requesters")
        list.getJSONObject(1).put("requester", 21)
        assertFalse(allowed(21))
        list.getJSONObject(1).put("requester", "22")
        assertFalse(allowed(22))
        list.getJSONObject(1).put("requester", 22)
        grant.put("requester", 21)
        assertFalse(allowed(21))
        grant.remove("requesters")
        grant.put("created", 100).put("since", 200)
        assertTrue(allowed(21))
        assertFalse(allowed(22))
    }
}
