package dev.unison.server.video

import dev.unison.server.HouseholdPolicy
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class PreviewProfileTest {
    private fun fixture(test: (PreviewProfiles, VideoStore) -> Unit) {
        val temp = Files.createTempDirectory("preview-prefs").toFile()
        try {
            val manifest = File(temp, "catalog.json").apply { writeText("""[
                {"kind":"movie","title":"A","tmdb":"1","genres":["Comedy"],"path":"Movies/A.mkv"},
                {"kind":"movie","title":"B","tmdb":"2","genres":["Drama"],"path":"Movies/B.mkv"},
                {"kind":"episode","title":"C","tmdb":"3","season":1,"episode":1,"path":"TV/C.mkv"}
            ]""") }
            VideoStore(File(temp, "video.db")).use { store ->
                test(PreviewProfiles(store, PreviewCatalog(manifest, temp, store)), store)
            }
        } finally { temp.deleteRecursively() }
    }

    @Test fun restrictedCatalogScopesSearchListsArtworkAndRelatedTitles() {
        val root = Files.createTempDirectory("preview-visibility").toFile()
        try {
            val manifest = File(root, "library.json").apply { writeText("""[
              {"kind":"movie","title":"Family","tmdb":"1","rating":"PG","collection":"Pair","path":"Movies/A.mp4"},
              {"kind":"movie","title":"Hidden","tmdb":"2","rating":"R","collection":"Pair","path":"Movies/B.mp4",
               "genres":["Horror"],"poster":"/api/video/acquisition/image/w342/hidden.jpg"},
              {"kind":"episode","title":"Hidden show","tmdb":"3","rating":"TV-MA","path":"TV/C.mp4","episode":1},
              {"kind":"episode","title":"Family show","tmdb":"4","rating":"TV-G","path":"TV/D.mp4","episode":1,
               "still":"/api/video/acquisition/image/w342/frame.jpg"},
              {"kind":"movie","title":"Unknown","tmdb":"5","path":"Movies/E.mp4"}
            ]""") }
            VideoStore(File(root, "video.db")).use { store ->
                val player = PreviewVideoBackend(root, manifest, store)
                try {
                    val kids = HouseholdPolicy(kids = true)
                    val hidden = "movie:tmdb:2"
                    val allowed = "movie:tmdb:1"
                    val show = "show:tmdb:4"
                    val catalog = player.catalog
                    player.profiles.saved(1, hidden, PreviewSaved(true))
                    player.profiles.dismiss(1, hidden, PreviewDismissed(true))
                    store.savePosition(1, hidden, "desk", "Web", 30000, 120000)
                    val filtered = catalog.visible(kids)
                    assertTrue(filtered.search("Hidden").isEmpty())
                    assertNull(filtered.itemDetail(hidden))
                    assertTrue(filtered.episodes("show:tmdb:3", 1).isEmpty())
                    assertFalse(catalog.allowedArt("/api/video/acquisition/image/w342/hidden.jpg", kids))
                    assertTrue(catalog.allowedArt("/api/video/acquisition/image/w342/frame.jpg", kids))
                    assertFalse(catalog.allowed("ep:tmdb:4:s1e1", kids.copy(deny = listOf("show:4"))))
                    assertTrue(catalog.allowed(hidden, kids.copy(allow = listOf("movie:2"))))
                    assertNull(filtered.itemDetail("movie:tmdb:5"))
                    val scoped = player.profilesFor(kids)
                    val page = scoped.browse(1, "Kid")
                    assertEquals(setOf(allowed, show), page.titles.map { it.id }.toSet())
                    assertTrue(page.dismissed.isEmpty() && page.myList.isEmpty() && page.continueWatching.isEmpty())
                    assertTrue("Horror" !in page.genres)
                    assertTrue(scoped.cinema(1, "Kid", allowed).franchise.none { it.id == hidden })
                    assertFailsWith<IllegalArgumentException> { scoped.saved(1, hidden) }
                    assertTrue(player.profiles.saved(1, hidden).saved)
                } finally { player.close() }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun profileIsolationAndValidation() = fixture { p, store ->
        store.saveUserPrefs(1, VideoUserPrefs(autoNextEpisode = false, subStyleJson = "style", homeRows = listOf("rail")))
        p.update(1, "a", PreviewProfileUpdate(profileName = "Movie fan", subtitleMode = "sidecar",
            subtitleLanguage = "EN", favoriteGenres = listOf("drama"), autoSkipIntro = true))
        p.update(1, "a", PreviewProfileUpdate(hideWatched = true))
        val a = p.get(1, "a")
        assertEquals("Movie fan", a.profileName)
        assertTrue(a.autoSkipIntro && a.hideWatched && !a.autoNextEpisode)
        assertEquals(listOf("Drama"), a.favoriteGenres)
        assertEquals("style", store.userPrefs(1).subStyleJson)
        assertEquals(listOf("rail"), store.userPrefs(1).homeRows)
        assertEquals("sidecar", a.subtitleMode)
        assertEquals("en", a.subtitleLanguage)
        assertEquals("off", p.get(2, "b").subtitleMode)
        assertFalse(p.get(2, "b").autoSkipIntro)
        for (patch in listOf(PreviewProfileUpdate(subtitleMode = "burn"), PreviewProfileUpdate(subtitleLanguage = "xyz"),
            PreviewProfileUpdate(favoriteGenres = listOf("Missing")))) {
            assertFailsWith<IllegalArgumentException> { p.update(1, "a", patch) }
            assertEquals(a, p.get(1, "a"))
        }
        assertEquals("movie:tmdb:2", p.browse(1, "a").featured.first().id)
    }

    @Test fun discoverAndHdrSurvivePartialUpdates() = fixture { p, _ ->
        val patch = PreviewProfileUpdate(hdrMode = "sdr", discoverDefault = "personal", subtitleMode = "sidecar")
        p.update(1, "First", patch)
        val updated = p.update(1, "First", PreviewProfileUpdate(autoSkipRecap = true))
        assertEquals("sidecar", updated.subtitleMode)
        assertEquals("sdr", updated.hdrMode)
        assertEquals("personal", updated.discoverDefault)
        assertEquals("auto", p.get(2, "Second").hdrMode)
        assertEquals("trending", p.get(2, "Second").discoverDefault)
        assertFailsWith<IllegalArgumentException> { p.update(1, "First", patch.copy(hdrMode = "force")) }
        assertFailsWith<IllegalArgumentException> { p.update(1, "First", patch.copy(discoverDefault = "unknown")) }
        assertEquals(updated, p.get(1, "First"))
    }

    @Test fun listResumeAndWatchedArePersonal() = fixture { p, store ->
        val id = "movie:tmdb:1"
        val ep = "ep:tmdb:3:s1e1"
        assertFailsWith<IllegalArgumentException> { p.saved(1, ep, PreviewSaved(true)) }
        assertFailsWith<IllegalArgumentException> { p.saved(1, "movie:tmdb:999", PreviewSaved(true)) }
        repeat(2) { p.saved(1, id, PreviewSaved(true)) }
        assertTrue(p.saved(1, id).saved)
        assertFalse(p.saved(2, id).saved)
        store.savePosition(1, ep, "desk", "Web", 30000, 120000)
        store.setWatched(1, id, true)
        p.update(1, "a", PreviewProfileUpdate(hideWatched = true))
        val page = p.browse(1, "a")
        assertEquals(id, page.myList.single().id)
        assertTrue(page.myList.single().watched)
        assertTrue((page.featured + page.rails.flatMap { it.items }).none { it.id == id })
        assertEquals(25, page.continueWatching.single().percent)
        assertEquals(ep, page.continueWatching.single().id)
        assertTrue(p.browse(2, "b").continueWatching.isEmpty())
        assertTrue(p.browse(2, "b").myList.isEmpty())
        assertFalse(p.saved(1, id, PreviewSaved(false)).saved)
        p.saved(1, "show:tmdb:3", PreviewSaved(true))
        store.resetUser(1)
        assertTrue(p.browse(1, "a").myList.isEmpty())
        assertFalse(p.get(1, "a").hideWatched)
    }

    @Test fun preferFullSidecarsAndNeverAutoBurn() {
        val p = PreviewProfile("a", emptyList(), subtitleMode = "sidecar")
        val en = VideoStreamTrack("sc1", "subtitle", "webvtt", language = "en-US", canDirectRenderWeb = true)
        val fr = en.copy(id = "sc2", language = "fr")
        val embedded = en.copy(id = "emb1", language = "eng")
        val bitmap = en.copy(id = "emb2", codec = "pgs", canDirectRenderWeb = false)
        val pool = listOf(embedded, bitmap, fr, en.copy(id = "sc3", isForced = true),
            en.copy(id = "sc4", title = "English SDH"), en)
        assertEquals(en, p.chooseSubtitle(pool) { true })
        assertNull(p.copy(subtitleMode = "off").chooseSubtitle(pool) { true })
        assertNull(p.chooseSubtitle(pool) { false })
        assertEquals(fr, p.chooseSubtitle(pool) { it == "sc2" })
        assertEquals(fr, p.copy(subtitleLanguage = "fr").chooseSubtitle(pool) { true })
        assertEquals(embedded, p.copy(subtitleMode = "text").chooseSubtitle(pool) { false })
        assertNull(p.copy(subtitleMode = "text").chooseSubtitle(listOf(bitmap)) { true })
    }
}
