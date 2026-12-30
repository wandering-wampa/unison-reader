package dev.unison.server.video

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.test.*
import org.json.JSONObject

class PreviewSubtitlesTest {
    private fun stream(codec: String) = JSONObject()
        .put("index", 5).put("codec_name", codec)
        .put("tags", JSONObject().put("language", "eng").put("title", "Commentary"))
        .put("disposition", JSONObject().put("forced",1).put("hearing_impaired",1))

    @Test fun mapsOnlyKnownCodecsAndPreservesFlags() {
        for (codec in listOf("subrip", "mov_text", "ass", "ssa", "webvtt")) {
            val track = PreviewSubtitles.link("one", assertNotNull(PreviewSubtitles.embedded(stream(codec))))
            assertEquals("en",track.language)
            assertEquals("webvtt",track.codec)
            assertEquals("/api/video/sessions/one/subs/emb5/window.vtt",track.externalUrl)
            assertTrue(track.isForced && track.title.contains("SDH") && track.title.contains("Commentary"))
        }
        val pgs = PreviewSubtitles.link("one", assertNotNull(PreviewSubtitles.embedded(stream("hdmv_pgs_subtitle"))))
        assertFalse(pgs.canDirectRenderWeb)
        assertNull(pgs.externalUrl)
        assertNull(PreviewSubtitles.embedded(stream("unknown")))
        assertNull(PreviewSubtitles.embedded(stream("subrip").put("index", -1)))
    }

    @Test fun limitsAccessToThePlaybackAndTrackType() {
        val dir = Files.createTempDirectory("preview-captions").toFile()
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            val media = File(dir,"Film.mp4").apply { writeText("Fixture") }
            File(dir,"Film.en.srt").writeText("1\n00:00:01,000 --> 00:00:03,000\nCaption\n")
            val sidecar = PreviewSubtitles.link("sid",SidecarSubtitles.tracks(media).single())
            val sub = PreviewSubtitles.link("sid", assertNotNull(PreviewSubtitles.embedded(stream("subrip"))))
            val session = PreviewSession(42, 80000, 720, 0, Semaphore(1),timer,listOf(sidecar,sub),direct=true) { media }
            assertNull(session.asset("index.m3u8"))
            assertNull(session.captions("missing","full.vtt",null))
            assertNull(session.captions(sidecar.id,"window.vtt",0))
            assertNull(session.captions(sub.id,"full.vtt",null))
            for (at in listOf(-60,10,120,Int.MAX_VALUE)) assertNull(session.captions(sub.id,"window.vtt",at))
            assertTrue(assertNotNull(session.captions(sidecar.id,"full.vtt",null)).decodeToString().contains("Caption"))
            session.close()
            assertNull(session.captions(sidecar.id,"full.vtt",null))
        } finally { timer.shutdownNow(); dir.deleteRecursively() }
    }
}
