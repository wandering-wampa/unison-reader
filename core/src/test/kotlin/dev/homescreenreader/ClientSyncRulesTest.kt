package dev.homescreenreader

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject

class ClientSyncRulesTest {

    // ---- #7 Identity & shared-viewer keys

    @Test fun aliceToBobToAliceNeverTreatsSameTrue() {
        val alice = IdentityRules.accountKey("https://unison.example.org/", "Alice", accountId = 1L, viewerId = 1L)
        val bob = IdentityRules.accountKey("https://unison.example.org", "Bob", accountId = 1L, viewerId = 2L)
        assertFalse(IdentityRules.isSameAccount(bob, alice, switchInProgress = false))
        // Even if serverUser hadn't changed yet, viewerId != accountId keeps keys disjoint.
        val bobSameName = IdentityRules.accountKey("https://unison.example.org", "Alice", accountId = 1L, viewerId = 2L)
        assertFalse(IdentityRules.isSameAccount(bobSameName, alice, switchInProgress = false))
    }

    @Test fun samePrimaryAccountReSignInKeepsOfflineEditsUnlessSwitchInProgress() {
        val before = IdentityRules.accountKey("unison.example.org", "Alice", accountId = 1L, viewerId = 0L)
        val after = IdentityRules.accountKey("https://unison.example.org/", "alice", accountId = 1L, viewerId = 1L)
        assertTrue(IdentityRules.isSameAccount(before, after, switchInProgress = false))
        assertFalse(IdentityRules.isSameAccount(before, after, switchInProgress = true))
    }

    // ---- #20 & #22 & #24 Error classification

    @Test fun detectsChooseViewer403AndUnauthorized401() {
        val locked = ServerRefusal.of(403, "/api/video/movies", """{"message":"Choose a user first"}""")
        assertTrue(ClientErrors.isChooseViewerRequired(locked))
        assertFalse(ClientErrors.isUnauthorized(locked))

        val other403 = ServerRefusal.of(403, "/api/me/password", """{"message":"Account settings require the primary profile."}""")
        assertFalse(ClientErrors.isChooseViewerRequired(other403))
        assertEquals("Account settings require the primary profile.", ClientErrors.passwordChangeError(other403))

        val blank403 = ServerRefusal.of(403, "/api/me/password", "")
        assertEquals("The current password is wrong. Nothing was changed.", ClientErrors.passwordChangeError(blank403))

        val unauth = ServerRefusal.of(401, "/api/video/home", """{"message":"Expired"}""")
        assertTrue(ClientErrors.isUnauthorized(unauth))
        assertFalse(ClientErrors.isChooseViewerRequired(unauth))

        val quota403 = ServerRefusal.of(403, "/api/video/acquisition/requests", """{"message":"Weekly request limit reached"}""")
        assertEquals("Weekly request limit reached", ClientErrors.discoveryRequestError(quota403))
    }

    // ---- #16 Base=0 query serialization

    @Test fun positionQueryEmitsBaseZeroWhenBaselineFetched() {
        assertEquals("?base=0", PositionQuery.baseQuery(0L))
        assertEquals("?base=12345", PositionQuery.baseQuery(12345L))
        assertEquals("", PositionQuery.baseQuery(null))

        assertEquals(0L, PositionQuery.resolveBase(force = false, lastServerUpdated = 0L, baselineFetched = true))
        assertEquals(9000L, PositionQuery.resolveBase(force = false, lastServerUpdated = 9000L, baselineFetched = true))
        assertNull(PositionQuery.resolveBase(force = false, lastServerUpdated = 0L, baselineFetched = false))
        assertNull(PositionQuery.resolveBase(force = true, lastServerUpdated = 9000L, baselineFetched = true))
    }

    @Test fun serverClientSavePodcastPositionSendsBaseZeroAndOmitsWhenForced() {
        val seenPaths = mutableListOf<String>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                repeat(3) {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        val reqLine = reader.readLine().orEmpty()
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        if (contentLength > 0) reader.read(CharArray(contentLength))
                        seenPaths += reqLine.substringAfter(' ').substringBefore(' ')
                        val body = """{"position":12000,"finished":false,"updated":555,"by":"phone"}""".toByteArray()
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                        out.write(body)
                    }
                }
            }
            val client = ServerClient("http://127.0.0.1:${server.localPort}", "tok", "dev-1")
            val r0 = client.savePodcastPosition("ep1", 12000L, false, base = 0L)
            assertTrue(r0.saved)
            val r1 = client.savePodcastPosition("ep1", 12000L, false, base = 555L)
            assertTrue(r1.saved)
            val rForced = client.savePodcastPosition("ep1", 12000L, false, base = null)
            assertTrue(rForced.saved)
            worker.join(5000)
        }
        assertEquals(
            listOf(
                "/api/podcasts/episodes/ep1/position?base=0",
                "/api/podcasts/episodes/ep1/position?base=555",
                "/api/podcasts/episodes/ep1/position",
            ),
            seenPaths,
        )
    }

    // ---- #8 VideoConflictMachine overlapping 409s

    @Test fun overlapping409ConflictsNeverClearUnresolvedConflictOrAdvanceBaseline() {
        val m = VideoConflictMachine(thresholdMs = 120_000L)
        m.onBaselineFetched(remoteUpdated = 1000L)
        assertEquals(1000L, m.baseForSave(force = false))

        // First far 409 opens dialog and holds conflict.
        assertEquals(
            VideoConflictMachine.ConflictAction.OPEN_DIALOG,
            m.onConflict(localPosMs = 60_000L, remotePosMs = 600_000L, remoteUpdated = 2000L),
        )
        assertTrue(m.conflictOpen)
        assertTrue(m.unresolvedConflict)
        assertTrue(m.shouldSkipSave(force = false))
        assertTrue(m.shouldSkipDestroySave())
        assertEquals(1000L, m.lastServerUpdated)

        // Second overlapping far 409 MUST stay held, never clear unresolvedConflict or advance lastServerUpdated.
        assertEquals(
            VideoConflictMachine.ConflictAction.KEEP_HELD,
            m.onConflict(localPosMs = 65_000L, remotePosMs = 600_000L, remoteUpdated = 2000L),
        )
        assertTrue(m.conflictOpen)
        assertTrue(m.unresolvedConflict)
        assertEquals(1000L, m.lastServerUpdated)

        // Even a close 409 arriving while dialog is open must not wipe unresolvedConflict.
        assertEquals(
            VideoConflictMachine.ConflictAction.KEEP_HELD,
            m.onConflict(localPosMs = 590_000L, remotePosMs = 600_000L, remoteUpdated = 2000L),
        )
        assertTrue(m.unresolvedConflict)

        // Dismissing with Back closes dialog but preserves unresolvedConflict so destroy still skips save.
        m.onDialogDismissed()
        assertFalse(m.conflictOpen)
        assertTrue(m.unresolvedConflict)
        assertTrue(m.shouldSkipDestroySave())

        // Explicit resolution clears both and updates baseline.
        m.onResolved(remoteUpdated = 2000L)
        assertFalse(m.conflictOpen)
        assertFalse(m.unresolvedConflict)
        assertFalse(m.shouldSkipDestroySave())
        assertEquals(2000L, m.lastServerUpdated)
    }

    @Test fun conflictMachineFirstPlayBaselineZeroAndResetForEpisode2() {
        val m = VideoConflictMachine()
        m.onBaselineFetched(remoteUpdated = 0L)
        assertEquals(0L, m.baseForSave(force = false))
        m.onConflict(localPosMs = 10_000L, remotePosMs = 300_000L, remoteUpdated = 500L)
        assertTrue(m.unresolvedConflict)

        m.resetForNewItem()
        assertFalse(m.conflictOpen)
        assertFalse(m.unresolvedConflict)
        assertFalse(m.baselineFetched)
        assertEquals(0L, m.lastServerUpdated)
        assertNull(m.baseForSave(force = false))
    }

    // ---- #20 Plex transcode offset math

    @Test fun plexTranscodeAddsStartMsOffsetWhilePreviewAndDirectDoNot() {
        // Non-preview Plex transcode starting at 10 minutes
        assertTrue(VideoTimelineMath.isRelativeTranscode("transcode", "plex"))
        assertEquals(630_000L, VideoTimelineMath.timelinePositionMs(30_000L, "transcode", "plex", 600_000L))
        assertEquals(1_800_000L, VideoTimelineMath.effectiveDurationMs(1_200_000L, 1_800_000L, "transcode", "plex", 600_000L))
        // Seeking after startMs maps to relative offset; seeking before startMs returns null (must reload playback)
        assertEquals(45_000L, VideoTimelineMath.exoSeekTargetMs(645_000L, "transcode", "plex", 600_000L, 1_200_000L))
        assertNull(VideoTimelineMath.exoSeekTargetMs(590_000L, "transcode", "plex", 600_000L, 1_200_000L))

        // Preview HLS VOD exposes full timeline (offset 0)
        assertFalse(VideoTimelineMath.isRelativeTranscode("transcode", "preview"))
        assertEquals(30_000L, VideoTimelineMath.timelinePositionMs(30_000L, "transcode", "preview", 600_000L))
        assertEquals(590_000L, VideoTimelineMath.exoSeekTargetMs(590_000L, "transcode", "preview", 600_000L))

        // Direct play exposes full timeline
        assertFalse(VideoTimelineMath.isRelativeTranscode("direct", "plex"))
        assertEquals(30_000L, VideoTimelineMath.timelinePositionMs(30_000L, "direct", "plex", 600_000L))
    }

    // ---- #6 Podcast save snapshot, epoch gating & auto-advance

    @Test fun podcastSnapshotCapturesBaseBeforeMutationAndRejectsStaleEpoch() {
        val snap = PodcastSyncRules.snapshot(
            episodeId = "ep-1",
            position = 95_000L,
            finished = false,
            serverUpdated = 7777L,
            baselineKnown = true,
            epoch = 3L,
            force = false,
        )
        assertEquals(7777L, snap.base)
        assertTrue(PodcastSyncRules.isEpochCurrent(snap.epoch, currentEpoch = 3L))
        assertFalse(PodcastSyncRules.isEpochCurrent(snap.epoch, currentEpoch = 4L))

        val firstPlaySnap = PodcastSyncRules.snapshot(
            episodeId = "ep-2",
            position = 15_000L,
            finished = null,
            serverUpdated = 0L,
            baselineKnown = true,
            epoch = 4L,
            force = false,
        )
        assertEquals(0L, firstPlaySnap.base)

        assertTrue(PodcastSyncRules.isFarConflict(10_000L, 80_000L, remoteFinished = false))
        assertTrue(PodcastSyncRules.isFarConflict(10_000L, 20_000L, remoteFinished = true))
        assertFalse(PodcastSyncRules.isFarConflict(10_000L, 40_000L, remoteFinished = false))

        assertEquals(42_000L, PodcastSyncRules.autoAdvanceStartPos(42_000L, finished = false))
        assertEquals(0L, PodcastSyncRules.autoAdvanceStartPos(42_000L, finished = true))
    }

    // ---- #21 Marks RMW merge under lock

    @Test fun marksMergeRespectsOwedEntriesAndSeededState() {
        val local = JSONArray()
            .put(JSONObject().put("passage", 10).put("kind", "highlight").put("note", "local edit").put("text", "t10").put("created", 100L))
            .put(JSONObject().put("passage", 20).put("kind", "bookmark").put("note", "").put("text", "t20").put("created", 200L))
            .put(JSONObject().put("passage", 30).put("kind", "highlight").put("note", "only local").put("text", "t30").put("created", 300L))

        val remote = JSONArray()
            .put(JSONObject().put("passage", 10).put("kind", "highlight").put("note", "stale server note").put("text", "t10").put("created", 100L))
            .put(JSONObject().put("passage", 40).put("kind", "bookmark").put("note", "from web").put("text", "t40").put("created", 400L))

        // Passage 10 is owed locally (must NOT be overwritten by stale server note).
        // Passage 20 is NOT in remote; when seeded=true it is removed, when seeded=false it becomes newlyOwed.
        val unseeded = MarksMergeRules.merge(local, remote, owed = setOf(10 to "highlight"), seeded = false, nowMs = 999L)
        assertTrue(unseeded.changed)
        assertEquals(listOf(20 to "bookmark", 30 to "highlight"), unseeded.newlyOwed)
        val unseededByKey = (0 until unseeded.merged.length()).map { unseeded.merged.getJSONObject(it) }
            .associateBy { it.getInt("passage") to it.getString("kind") }
        assertEquals("local edit", unseededByKey[10 to "highlight"]?.getString("note"))
        assertEquals("from web", unseededByKey[40 to "bookmark"]?.getString("note"))
        assertTrue((20 to "bookmark") in unseededByKey)

        val seeded = MarksMergeRules.merge(local, remote, owed = setOf(10 to "highlight"), seeded = true, nowMs = 999L)
        assertTrue(seeded.changed)
        assertTrue(seeded.newlyOwed.isEmpty())
        val seededByKey = (0 until seeded.merged.length()).map { seeded.merged.getJSONObject(it) }
            .associateBy { it.getInt("passage") to it.getString("kind") }
        assertEquals("local edit", seededByKey[10 to "highlight"]?.getString("note"))
        assertFalse((20 to "bookmark") in seededByKey)
        assertFalse((30 to "highlight") in seededByKey)
        assertTrue((40 to "bookmark") in seededByKey)
    }
}
