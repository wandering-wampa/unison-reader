package dev.unison.server.video

import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.test.*

class SidecarSubtitlesTest {
    private val srt = "1\r\n00:00:01,250 --> 00:00:03,000\r\nHello\r\n"

    private fun inFolder(block: (File, File) -> Unit) {
        val folder = Files.createTempDirectory("sidecar-test").toFile()
        try {
            val video = File(folder, "Film.mkv").apply { writeText("video") }.canonicalFile
            block(folder, video)
        } finally {
            // Do not traverse any symlink created by a security test.
            folder.listFiles()?.forEach { Files.deleteIfExists(it.toPath()) }
            folder.delete()
        }
    }

    @Test fun discoversOnlySameFolderAndMatchingStemWithoutPrefixCollisions() = inFolder { folder, video ->
        for (name in listOf("Film.srt", "Film.en.srt", "Film.fr.vtt", "Film2.srt", "Film 2.en.srt", "Other.srt", "Film.en.txt")) {
            File(folder, name).writeText(srt)
        }
        File(folder, "Film.extended.mkv").writeText("video")
        File(folder, "Film.extended.en.srt").writeText(srt)
        val tracks = SidecarSubtitles.tracks(video)
        assertEquals(3, tracks.size)
        assertEquals(setOf("", "en", "fr"), tracks.map { it.language }.toSet())
        assertTrue(tracks.all { Regex("sc[0-9a-f]{16}").matches(it.id) })
        assertTrue(tracks.all { it.codec == "webvtt" && it.canDirectRenderWeb && it.externalUrl == null })
        assertEquals(tracks, SidecarSubtitles.tracks(video))
    }

    @Test fun labelsLanguagesAccessibilityAndFormats() = inFolder { folder, video ->
        for (name in listOf("Film.en.hi.srt", "Film.eng.forced.vtt", "Film.fr.default.srt", "Film.hi.srt", "Film.en.commentary.srt")) {
            File(folder, name).writeText(srt)
        }
        val tracks = SidecarSubtitles.tracks(video)
        assertTrue(tracks.any { it.language == "en" && it.title.contains("English") && it.title.contains("SDH") })
        assertTrue(tracks.any { it.language == "en" && it.isForced && it.title.contains("Forced") })
        assertTrue(tracks.any { it.language == "fr" && it.isDefault })
        assertTrue(tracks.any { it.language == "hi" && it.title.contains("Hindi") && !it.title.contains("SDH") })
        assertTrue(tracks.any { it.title.contains("commentary") && it.title.contains("SRT") })
        assertEquals(tracks.size, tracks.map { it.title }.toSet().size)
    }

    @Test fun convertsSrtAndNormalizesVttWithUtf8Bom() = inFolder { folder, video ->
        File(folder, "Film.en.srt").writeText("\uFEFF$srt")
        val vtt = "WEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nBonjour\r\n"
        File(folder, "Film.fr.vtt").writeText("\uFEFF$vtt")
        val tracks = SidecarSubtitles.tracks(video)
        val english = assertNotNull(SidecarSubtitles.read(video, tracks.first { it.language == "en" }.id)).decodeToString()
        assertEquals("WEBVTT\n\n1\n00:00:01.250 --> 00:00:03.000\nHello\n", english)
        val french = assertNotNull(SidecarSubtitles.read(video, tracks.first { it.language == "fr" }.id)).decodeToString()
        assertEquals(vtt.replace("\r\n", "\n"), french)
    }

    @Test fun decodesLegacyWindowsTextAndUtf16Bom() = inFolder { folder, video ->
        File(folder, "Film.fr.srt").writeBytes(srt.replace("Hello", "Café — oui").toByteArray(Charset.forName("windows-1252")))
        File(folder, "Film.en.srt").writeBytes(("\uFEFF" + srt).toByteArray(Charsets.UTF_16LE))
        val tracks = SidecarSubtitles.tracks(video)
        assertTrue(assertNotNull(SidecarSubtitles.read(video, tracks.first { it.language == "fr" }.id)).decodeToString().contains("Café — oui"))
        assertTrue(assertNotNull(SidecarSubtitles.read(video, tracks.first { it.language == "en" }.id)).decodeToString().contains("Hello"))
    }

    @Test fun rejectsPathsOversizedFilesDirectoriesAndChangedFiles() = inFolder { folder, video ->
        val file = File(folder, "Film.en.srt").apply { writeText(srt) }
        val id = SidecarSubtitles.tracks(video).single().id
        for (bad in listOf(file.absolutePath, "../Film.en.srt", "sc0000000000000000", id.uppercase(), "$id/extra")) {
            assertNull(SidecarSubtitles.read(video, bad))
        }
        file.delete()
        assertNull(SidecarSubtitles.read(video, id))
        file.mkdir()
        assertTrue(SidecarSubtitles.tracks(video).isEmpty())
        assertNull(SidecarSubtitles.read(video, id))
        file.delete()
        file.writeBytes(ByteArray(4 * 1024 * 1024 + 1))
        assertTrue(SidecarSubtitles.tracks(video).isEmpty())
        assertNull(SidecarSubtitles.read(video, id))
    }

    @Test fun doesNotFollowSymlinksIncludingAfterDiscovery() = inFolder { folder, video ->
        val target = File(folder, "unrelated.srt").apply { writeText(srt) }
        val sidecar = File(folder, "Film.en.srt").apply { writeText(srt) }
        val id = SidecarSubtitles.tracks(video).single().id
        sidecar.delete()
        // Windows accounts without symlink privileges cannot exercise this platform feature.
        val created = runCatching { Files.createSymbolicLink(sidecar.toPath(), target.toPath()) }.isSuccess
        if (created) {
            assertTrue(SidecarSubtitles.tracks(video).isEmpty())
            assertNull(SidecarSubtitles.read(video, id))
        }
    }

    @Test fun rejectsMalformedAndBinarySubtitleContent() = inFolder { folder, video ->
        val sidecar = File(folder, "Film.en.srt").apply { writeText("not timed subtitles") }
        val id = SidecarSubtitles.tracks(video).single().id
        assertNull(SidecarSubtitles.read(video, id))
        sidecar.writeText(srt + '\u0000')
        assertNull(SidecarSubtitles.read(video, id))
        sidecar.delete()
        File(folder, "Film.en.vtt").writeText("WEBVTTgarbage\n")
        assertNull(SidecarSubtitles.read(video, SidecarSubtitles.tracks(video).single().id))
    }
}
