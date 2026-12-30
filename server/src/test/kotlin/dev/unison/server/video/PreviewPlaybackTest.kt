package dev.unison.server.video

import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.test.*

class PreviewPlaybackTest {
    @Test fun partialReadsAndSuffixesAreBounded() {
        val file = Files.createTempFile("test-preview", ".mp4").toFile()
        try {
            file.writeText("0123456789")
            for ((header, expected) in listOf(null to "0123456789", "bytes=3-4" to "34", "bytes=-3" to "789", "bytes=8-99" to "89", "bytes=9-" to "9")) {
                rangedVideo(file, header).use {
                    assertEquals(if (header == null) 200 else 206, it.status)
                    assertEquals(expected.length.toLong(), it.contentLength)
                    assertEquals(expected, it.body.readBytes().decodeToString())
                }
            }
            for (header in listOf("bytes=-0", "bytes=12-", "bytes=3-2", "bytes=0-1,3-4", "bytes=--")) {
                rangedVideo(file, header).use {
                    assertEquals(416, it.status)
                    assertEquals("bytes */10", it.contentRange)
                    assertEquals(-1, it.body.read())
                }
            }
        } finally { file.delete() }
    }

    @Test fun previewIsSeekableAndOnlyAcceptsNumberedSegments() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            val session = PreviewSession(42, 26050, 720, 0, Semaphore(1), executor) { error("Unexpected media access") }
            val text = assertNotNull(session.asset("index.m3u8")).use { it.body.readBytes().decodeToString() }
            assertTrue(text.startsWith("#EXTM3U"))
            assertTrue(text.contains("#EXTINF:2.050,\n6.ts"))
            assertTrue(text.trim().endsWith("#EXT-X-ENDLIST"))
            for (path in listOf("../0.ts", "7.ts", "-1.ts", "encoder.log", "0.ts.tmp", "batch.m3u8")) assertNull(session.asset(path))
            session.close()
            assertNull(session.asset("index.m3u8"))
        } finally { executor.shutdownNow() }
    }
}
