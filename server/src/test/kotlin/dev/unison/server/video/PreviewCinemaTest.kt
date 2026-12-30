package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import kotlin.test.*

class PreviewCinemaTest {
    private fun fixture(test: (PreviewProfiles, VideoStore) -> Unit) {
        val root = Files.createTempDirectory("preview-cinema").toFile()
        try {
            val manifest = File(root, "catalog.json").apply { writeText("""[
              {"kind":"movie","tmdb":"1","path":"Movies/a.mp4","title":"One","genres":["Drama"],"collection":"Pair","year":2004,
               "cast":[{"name":"A","photo":"https://wrong.example/x.jpg"}],"directors":["B"],"trailerKey":"12345678901"},
              {"kind":"movie","tmdb":"2","path":"Movies/b.mp4","title":"Two","genres":["Drama"],"collection":"Pair","year":2005},
              {"kind":"movie","tmdb":"3","path":"Movies/c.mp4","title":"Three","genres":["Drama"],"trailerKey":"https://wrong.example/"},
              {"kind":"episode","tmdb":"4","path":"TV/s0.mp4","title":"Show","season":0,"episode":1},
              {"kind":"episode","tmdb":"4","path":"TV/s1.mp4","title":"Show","season":1,"episode":1},
              {"kind":"episode","tmdb":"4","path":"TV/s1.mp4","title":"Show","season":1,"episode":2},
              {"kind":"episode","tmdb":"4","path":"TV/s2.mp4","title":"Show","season":2,"episode":1}
            ]""") }
            VideoStore(File(root, "video.db")).use { store ->
                store.connection.createStatement().use {
                    it.execute("CREATE TABLE preview_profiles(user_id INTEGER PRIMARY KEY,subtitle_mode TEXT,subtitle_language TEXT,genres_json TEXT,hide_watched INTEGER,display_name TEXT)")
                    it.execute("INSERT INTO preview_profiles VALUES(1,'sidecar','en','[]',0,'Existing')")
                }
                test(PreviewProfiles(store, PreviewCatalog(manifest, root, store)), store)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun upgradedPreferencesArePrivateAndSurvivePartialWrites() = fixture { p, store ->
        assertEquals("sidecar", p.get(1,"a").subtitleMode)
        val patch = PreviewProfileUpdate(avatar="ocean", homeRows=listOf("next","picks"), subtitleSize=140,
            audioLanguage="FR", quality="adaptive", countdownSeconds=4, stillWatchingAfter=3, autoSkipRecap=true)
        val saved = p.update(1,"a",patch)
        assertEquals("Existing", saved.profileName)
        assertEquals("ocean", saved.avatar)
        assertEquals("fr", saved.audioLanguage)
        assertEquals("sidecar", saved.subtitleMode)
        assertEquals("teal", p.get(2,"b").avatar)
        val en = VideoStreamTrack("a0","audio","aac",language="eng",isDefault=true)
        val fr = en.copy(id="a1",language="fra",isDefault=false)
        assertEquals(fr,saved.chooseAudio(listOf(en,fr),null))
        assertEquals(en,saved.chooseAudio(listOf(en,fr),"a0"))
        assertEquals(saved.settings(),p.update(1,"a",PreviewProfileUpdate(autoNextEpisode=false)).settings())
        for (invalid in listOf(patch.copy(homeRows=listOf("list","list")),patch.copy(subtitleSize=1011),
            patch.copy(quality="bad"),patch.copy(countdownSeconds=0),patch.copy(audioLanguage="xyz"),
            patch.copy(subtitleColor="rgb"),patch.copy(stillWatchingAfter=1))) {
            assertFailsWith<IllegalArgumentException> { p.update(1,"a",invalid) }
        }
        assertEquals(saved.settings(),p.get(1,"a").settings())
        store.resetUser(1)
        assertEquals("off",p.get(1,"a").subtitleMode)
    }

    @Test fun episodeTransitionsAndResumeArePersonal() = fixture { p, store ->
        val id="show:tmdb:4"
        val first="ep:tmdb:4:s1e1"
        val second="ep:tmdb:4:s2e1"
        assertEquals(first,p.cinema(1,"a",id).next?.id)
        assertTrue(p.browse(1,"a").nextUp.isEmpty())
        store.savePosition(1,first,"pc","Web",30000,100000)
        assertEquals(30000L,p.browse(1,"a").titles.first { it.id==id }.resumeMs)
        assertEquals(30000L,p.cinema(1,"a",id).next?.positionMs)
        assertTrue(p.browse(1,"a").nextUp.isEmpty())
        store.setWatched(1,first,true)
        assertEquals(second,p.browse(1,"a").nextUp.single().id)
        assertEquals(first,p.cinema(2,"b",id).next?.id)
        store.setWatched(1,second,true)
        assertNull(p.cinema(1,"a",id).next)
        assertTrue(p.browse(1,"a").nextUp.isEmpty())
    }

    @Test fun suggestionsAndCreditsRespectOwnershipAndDismissal() = fixture { p,store ->
        val id="movie:tmdb:1"
        val other="movie:tmdb:3"
        val film=p.cinema(1,"a",id)
        assertEquals("https://www.youtube.com/watch?v=12345678901",film.trailer)
        assertNull(film.cast.single().photo)
        assertEquals(listOf("B"),film.directors)
        assertEquals(listOf(2004,2005),film.franchise.map { it.year })
        assertEquals(other,film.related.single().id)
        assertNull(p.cinema(1,"a",other).trailer)
        store.setWatched(1,id,true)
        assertTrue(p.browse(1,"a").rails.any { it.id.startsWith("because-") })
        p.dismiss(1,other,PreviewDismissed(true))
        assertFalse(p.cinema(2,"b",other).dismissed)
        assertTrue(p.cinema(1,"a",id).related.isEmpty())
        val b=p.browse(1,"a")
        assertTrue(b.titles.any { it.id==other })
        assertTrue((b.featured+b.rails.flatMap { it.items }).none { it.id==other })
        p.dismiss(1,other,PreviewDismissed(false))
        assertFalse(p.cinema(1,"a",other).dismissed)
        assertFailsWith<IllegalArgumentException> { p.dismiss(1,"missing",PreviewDismissed(true)) }
    }
}
