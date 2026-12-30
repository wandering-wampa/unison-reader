package dev.unison.server.video

import dev.unison.server.*
import java.io.File
import java.nio.file.Files
import kotlin.test.*
import org.json.JSONObject

class PreviewDeskTest {
    private val reviewer = HouseholdPolicy(approve = true)
    private class Trial : AcquisitionBackend {
        val movie = DiscoveryCard("movie","42","A Story",2024,poster="/api/video/acquisition/image/w342/poster.jpg",genres=listOf("Comedy"))
        val show = DiscoveryCard("show","42","A Story",2025,genres=listOf("Drama"))
        val submitted = mutableListOf<List<Int>>()
        val statuses = mutableMapOf<Long,RequestStatus>()
        override fun library() = emptyList<DiscoveryCard>()
        override fun discover(kind:String,row:String,q:String) = if (kind == "movie") listOf(movie,movie) else listOf(show)
        override fun details(kind:String,tmdb:String) = if (kind == "movie") DiscoveryDetails(movie)
            else DiscoveryDetails(show, seasons=(1..3).map { DiscoverySeason(it,2,2024) })
        override fun submit(kind:String,tmdb:String) = error("Use scoped request")
        override fun submit(kind:String,tmdb:String,seasons:List<Int>):Long {
            submitted.add(seasons)
            val id = submitted.size.toLong()
            statuses[id] = RequestStatus("pending")
            return id
        }
        override fun status(id:Long) = statuses.getValue(id)
        override fun decide(id:Long,approve:Boolean) {
            statuses[id] = RequestStatus(if (approve) "approved" else "declined")
        }
        override fun image(size:String,file:String):ByteArray = error("Unexpected image")
    }

    private val movie = """{"kind":"movie","tmdb":"42","title":"A Story","path":"Movies/a.mp4"}"""
    private fun episode(number:Int) = """{"kind":"episode","tmdb":"42","title":"A Story","path":"TV/s$number.mp4","season":1,"episode":$number}"""
    private class Fixture(val root:File) {
        var time = 100_000L
        var sandbox = false
        val trial = Trial()
        fun run(vararg rows:String, block:(PreviewDesk)->Unit) {
            val manifest=File(root,"catalog.json").apply { writeText(rows.joinToString(",","[","]")) }
            VideoStore(File(root,"video.db")).use { store ->
                val video = PreviewVideoBackend(root,manifest,store)
                try { block(PreviewDesk(trial,root,video,now={time},sandbox=sandbox)) }
                finally { video.close() }
            }
        }
    }
    private fun fixture(test:Fixture.()->Unit) {
        val dir=Files.createTempDirectory("desk-test").toFile()
        try { Fixture(dir).test() } finally { dir.deleteRecursively() }
    }

    @Test fun acquisitionLabRejectsNonFixtureRequestsEvenWhenKnown() = fixture {
        val manifest = File(root, "empty.json").apply { writeText("[]") }
        VideoStore(File(root, "sandbox.db")).use { store ->
            val video = PreviewVideoBackend(root, manifest, store)
            try {
                val desk = PreviewDesk(trial, root, video, lab=true)
                assertTrue(desk.activity(1,HouseholdPolicy()).lab)
                desk.details(1,"movie","42")
                desk.details(1,"show","42")
                assertFailsWith<IllegalArgumentException> { desk.request(1,"v","movie","42",emptyList()) }
                assertFailsWith<IllegalArgumentException> { desk.request(1,"v","show","42",listOf(1)) }
                assertTrue(trial.submitted.isEmpty())
            } finally { video.close() }
        }
    }

    @Test fun stalePosterCanOnlyUseFreshMetadataForTheSameAllowedTitle() = fixture {
        val stale = "/api/video/acquisition/image/cached/" + "a".repeat(32) + ".jpg"
        run(JSONObject(movie).put("poster", stale).toString()) { desk ->
            assertNull(desk.replacementPoster(stale, HouseholdPolicy(kids = true)))
            assertNull(desk.replacementPoster(stale + "x", HouseholdPolicy()))
            assertEquals("poster.jpg", desk.replacementPoster(stale, HouseholdPolicy()))
        }
    }

    @Test fun searchAndScopes() = fixture {
        run(movie) { d ->
            val items=d.browse(1,"all","trending","story")
            assertEquals(2,items.size)
            assertEquals("movie:tmdb:42",items.first().playId)
            assertEquals("",items.last().playId)
            assertEquals("available",d.request(1,"a","movie","42",emptyList()).status)
            assertFailsWith<IllegalArgumentException> { d.request(2,"b","show","42",listOf(2)) }
            assertFailsWith<IllegalArgumentException> { d.request(1,"a","show","42",listOf(99)) }
            assertFailsWith<IllegalArgumentException> { d.request(1,"a","movie","42",listOf(1)) }
            d.request(1,"a","show","42",listOf(2))
            d.request(1,"a","show","42",listOf(2))
            assertTrue(d.requests(2).isEmpty())
            d.details(2,"show","42")
            d.request(2,"b","show","42",listOf(2))
            assertEquals(listOf("a","b"),d.review(reviewer).items.single().requesters)
            assertTrue(d.details(2,"show","42").seasons[1].requested)
            d.request(2,"b","show","42",listOf(3))
            assertEquals(listOf(listOf(2),listOf(3)),trial.submitted)
            assertEquals(1,d.requests(1).size)
            assertEquals(2,d.requests(2).size)
            assertFailsWith<IllegalArgumentException> { d.decide("777",true,99,reviewer) }
            assertEquals("declined",d.decide("2",false,99,reviewer).status)
            assertEquals("approved",d.decide("1",true,99,reviewer).status)
            assertFailsWith<IllegalArgumentException> { d.decide("1",true,99,reviewer) }
            assertTrue(d.review(reviewer).items.isEmpty())
            assertEquals(1,d.activity(1,HouseholdPolicy()).notifications.size)
            assertEquals(2,d.activity(2,HouseholdPolicy()).notifications.size)
        }
    }

    @Test fun lifecycleAndPersonalNotifications() = fixture {
        run { d ->
            d.browse(1,"movie","upcoming","")
            d.interest(1,TitleInterest("movie","42",saved=true,following=true))
            assertEquals("pending",d.request(1,"a","movie","42",emptyList()).status)
            assertEquals("approved",d.decide("1",true,99,reviewer).status)
            for (phase in listOf("searching","downloading","processing","ready")) {
                trial.statuses[1L]=RequestStatus(phase,if (phase=="downloading") 63 else -1)
                time+=5000
                val card=d.requests(1).single()
                assertEquals(phase,card.status)
                if (phase=="downloading") assertEquals(63,card.progress)
                assertTrue(card.playId.isEmpty())
            }
            assertTrue(d.activity(1,HouseholdPolicy()).fresh.isEmpty())
            assertTrue(d.activity(2,HouseholdPolicy()).saved.isEmpty())
        }
        run(movie) { d ->
            val a=d.activity(1,HouseholdPolicy())
            assertEquals("movie:tmdb:42",a.fresh.single().playId)
            assertTrue(a.following.single().saved)
            assertEquals("available",d.requests(1).single().status)
            val note=a.notifications.first()
            assertFailsWith<IllegalArgumentException> { d.markRead(2,note.id) }
            d.markRead(1,note.id)
            assertTrue(d.activity(1,HouseholdPolicy()).notifications.first().read)
            assertTrue(d.activity(2,HouseholdPolicy()).notifications.isEmpty())
            d.reset(1)
            assertTrue(d.activity(1,HouseholdPolicy()).notifications.isEmpty())
            assertTrue(d.requests(1).isEmpty())
        }
    }

    @Test fun partialSeasonStaysPendingAcrossRestarts() = fixture {
        run(episode(1)) { d ->
            d.details(1,"show","42")
            d.request(1,"one","show","42",listOf(1))
        }
        run(episode(1)) { d ->
            assertTrue(d.requests(1).single().playId.isBlank())
            assertTrue(d.activity(1,HouseholdPolicy()).notifications.isEmpty())
        }
        run(episode(1),episode(2)) { d ->
            assertTrue(d.requests(1).single().playId.isNotBlank())
            assertTrue(d.activity(1,HouseholdPolicy()).notifications.single().text.contains("ready to watch"))
        }
    }

    @Test fun followsOnlyNewEpisodes() = fixture {
        run(episode(1)) { d ->
            d.interest(1,TitleInterest("show","42",following=true))
            assertTrue(d.activity(1,HouseholdPolicy()).notifications.isEmpty())
            assertFalse(d.details(1,"show","42").seasons.first().owned)
        }
        run(episode(1),episode(2)) { d ->
            assertTrue(d.details(1,"show","42").seasons.first().owned)
            repeat(2) { assertTrue(d.activity(1,HouseholdPolicy()).notifications.single().text.contains("1 new episode")) }
            assertTrue(d.activity(2,HouseholdPolicy()).fresh.isEmpty())
        }
    }

    @Test fun sandboxPreservesHistoryAndNeverCallsTheOriginalQueue() = fixture {
        run { d ->
            d.details(1, "movie", "42")
            d.request(1, "a", "movie", "42", emptyList())
        }
        trial.statuses.clear()
        sandbox = true
        run { d ->
            assertEquals("pending", d.requests(1).single().status)
            assertTrue(d.review(reviewer).items.isEmpty())
            assertFailsWith<Forbidden> { d.decide("1", true, 10, reviewer) }
            d.details(2, "movie", "42")
            val id = d.request(2, "b", "movie", "42", emptyList()).requestId
            assertEquals("-1", id)
            assertEquals("approved", d.decide(id, true, 10, reviewer).status)
            assertEquals("pending", d.requests(1).single().status)
            assertTrue(trial.statuses.isEmpty())
            assertEquals(1, trial.submitted.size)
        }
    }

    @Test fun permissionsAndManualDecisionsStayLocalAndSurviveRestart() = fixture {
        sandbox = true
        val restricted = HouseholdPolicy(shows = false, movies = false, seasons = true, weekly = 2)
        val ultra = restricted.copy(fourK = true)
        run { d ->
            d.details(11, "movie", "42")
            d.details(11, "show", "42")
            assertFailsWith<Forbidden> { d.request(11, "p", "movie", "42", emptyList(), restricted) }
            assertFailsWith<Forbidden> { d.request(11, "p", "show", "42", emptyList(), restricted) }
            assertFailsWith<Forbidden> { d.request(11, "p", "show", "42", listOf(1), restricted, fourK = true) }
            assertFailsWith<Forbidden> { d.request(11, "p", "show", "42", listOf(1), HouseholdPolicy(seasons = false)) }
            assertFailsWith<Forbidden> { d.request(11, "p", "show", "42", listOf(1,2,3), ultra) }
            val ticket = d.request(11, "p", "show", "42", listOf(2,1,1), ultra, fourK = true)
            assertTrue(ticket.fourK)
            assertEquals("pending", ticket.status)
            assertEquals(2, d.activity(11, ultra).permissions.used)
            assertFailsWith<Forbidden> { d.review(ultra) }
            assertFailsWith<Forbidden> { d.decide(ticket.requestId, true, 11, ultra) }
            val blocked = reviewer.copy(deny = listOf("show:42"))
            assertTrue(d.review(blocked).items.isEmpty())
            assertFailsWith<Forbidden> { d.decide(ticket.requestId, false, 12, blocked) }
            assertTrue(d.review(reviewer).items.single().card.fourK)
            assertEquals("declined", d.decide(ticket.requestId, false, 12, reviewer).status)
            assertFailsWith<IllegalArgumentException> { d.decide(ticket.requestId, true, 12, reviewer) }
            assertTrue(trial.submitted.isEmpty())
            assertTrue(trial.statuses.isEmpty())
        }
        run { d ->
            assertEquals(2, d.activity(11, ultra).permissions.used)
            assertEquals("declined", d.requests(11).single().status)
            assertTrue(d.requests(12).isEmpty())
            assertEquals(12L, d.review(reviewer).decisions.single().actor)
            d.reset(11)
            assertEquals(2, d.activity(11, ultra).permissions.used)
            assertEquals(1, d.review(reviewer).decisions.size)
        }
    }

    @Test fun concurrentCheckAndSubmitAndMondayReset() = fixture {
        val policy = HouseholdPolicy(weekly = 1)
        time = java.time.Instant.parse("2026-12-27T23:59:59Z").toEpochMilli()
        run { d ->
            d.details(1,"show","42")
            val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
            try {
                val attempts = (1..12).map { n ->
                    pool.submit<String> {
                        try { d.request(1,"a","show","42",listOf(n % 2 + 1),policy).requestId }
                        catch (_: Forbidden) { "limited" }
                    }
                }
                val outcomes = attempts.map { it.get() }.groupingBy { it }.eachCount()
                assertEquals(mapOf("1" to 6, "limited" to 6), outcomes)
            } finally { pool.shutdownNow() }
            val season = d.requests(1).single().seasons.single()
            assertEquals(1, trial.submitted.size)
            d.details(2,"show","42")
            assertFailsWith<Forbidden> { d.request(2,"b","show","42",listOf(season),policy.copy(weekly = 0)) }
            d.request(2,"b","show","42",listOf(season),policy)
            assertEquals(1, d.activity(2,policy).permissions.used)
            assertEquals(1, trial.submitted.size)
            assertEquals(1, d.activity(1,policy).permissions.used)
            time += 1000
            assertEquals(0, d.activity(1,policy).permissions.used)
            d.request(1,"a","show","42",listOf(season),policy)
            assertEquals(0, d.activity(1,policy).permissions.used)
            d.request(1,"a","show","42",listOf(3),policy)
            assertEquals(1, d.activity(1,policy).permissions.used)
            assertEquals(2, d.requests(1).size)
            assertEquals(1, d.requests(2).size)
        }
    }

    @Test fun tightenedRatingsBlockKnownCardsArtworkAndAlerts() = fixture {
        val child = HouseholdPolicy(kids = true, movies = true, weekly = 2)
        val exception = child.copy(allow = listOf("movie:42"))
        run { d ->
            val poster = "/api/video/acquisition/image/w342/poster.jpg"
            assertTrue(d.browse(1,"movie","popular","",child).isEmpty())
            assertFailsWith<Forbidden> { d.details(1,"movie","42",child) }
            assertEquals("42",d.details(1,"movie","42",exception).card.tmdb)
            assertTrue(d.artAllowed(1,poster,exception))
            assertFalse(d.artAllowed(2,poster,exception))
            d.interest(1,TitleInterest("movie","42",saved=true),exception)
            d.request(1,"child","movie","42",emptyList(),exception)
            d.decide("1",true,99,reviewer)
            val alert=d.activity(1,exception).notifications.single()
            assertFalse(d.artAllowed(1,poster,child))
            assertTrue(d.requests(1,child).isEmpty())
            assertTrue(d.activity(1,child).saved.isEmpty())
            assertTrue(d.activity(1,child).notifications.isEmpty())
            assertFailsWith<Forbidden> { d.markRead(1,alert.id,child) }
            assertFailsWith<Forbidden> { d.interest(1,TitleInterest("movie","42",saved=false),child) }
            assertFailsWith<Forbidden> { d.request(1,"child","movie","42",emptyList(),child) }
        }
        run(movie) { d ->
            assertTrue(d.browse(1,"movie","library","",child).isEmpty())
            assertTrue(d.activity(1,child).fresh.isEmpty())
            assertTrue(d.activity(1,exception).fresh.isNotEmpty())
        }
    }

    @Test fun explicitSearchingStatus() {
        val ask=JSONObject().put("state","approved").put("download",JSONObject().put("phase","searching"))
        assertEquals("searching",HolyArrs.parseStatus(ask).status)
        assertFails { requireAdminRole("member") }
        requireAdminRole("admin")
    }
}
