package dev.unison.server.video

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MatroskaCuesTest {
    private fun bytes(vararg values: Int) = values.map { it.toByte() }.toByteArray()
    private fun uint(value: Int): ByteArray = bytes(value ushr 24, value ushr 16, value ushr 8, value)
    private fun element(id: ByteArray, body: ByteArray): ByteArray =
        id + bytes(0x40 or (body.size ushr 8), body.size) + body
    private fun field(id: Int, value: Int) = element(bytes(id), uint(value))
    private fun track(number: Int, type: Int) = element(bytes(0xAE), field(0xD7, number) + field(0x83, type))
    private fun point(time: Int, vararg tracks: Int) = element(bytes(0xBB), field(0xB3, time) +
        tracks.map { element(bytes(0xB7), field(0xF7, it) + field(0xF1, 0)) }
            .fold(byteArrayOf()) { a, b -> a + b })

    private fun movie(unknown: Boolean = false, badOffset: Boolean = false, malformed: Boolean = false): ByteArray {
        val cuesId = bytes(0x1C, 0x53, 0xBB, 0x6B)
        val info = element(bytes(0x15, 0x49, 0xA9, 0x66), element(bytes(0x2A, 0xD7, 0xB1), uint(2_000_000)))
        val tracks = element(bytes(0x16, 0x54, 0xAE, 0x6B), track(1, 17) + track(2, 2) + track(3, 1))
        fun seek(offset: Int) = element(bytes(0x11, 0x4D, 0x9B, 0x74), element(bytes(0x4D, 0xBB),
            element(bytes(0x53, 0xAB), cuesId) + element(bytes(0x53, 0xAC), uint(offset))))
        val offset = seek(0).size + info.size + tracks.size
        val cues = element(cuesId, point(1000, 1) + point(4000, 3) + point(0, 1, 3) + point(1000, 3))
        val body = seek(if (badOffset) Int.MAX_VALUE else offset) + info + tracks + cues
        val segmentId = bytes(0x18, 0x53, 0x80, 0x67)
        val result = if (unknown) segmentId + bytes(0xFF) + body else element(segmentId, body)
        return if (malformed) result.copyOf(result.size - 1) else result
    }

    private fun read(data: ByteArray, duration: Long = 10_000): List<Long>? {
        val file = Files.createTempFile("matroska-cues-", ".mkv").toFile()
        return try { file.writeBytes(data); MatroskaCues.read(file, duration) } finally { file.delete() }
    }

    @Test fun filtersSubtitleCuesAndSortsVideoTimesWithTimestampScale() {
        assertEquals(listOf(0L, 2000L, 8000L), read(movie()))
    }

    @Test fun acceptsUnknownSegmentSize() {
        assertEquals(listOf(0L, 2000L, 8000L), read(movie(unknown = true)))
    }

    @Test fun rejectsTruncationBadOffsetsAndOutOfDurationTimes() {
        assertNull(read(movie(malformed = true)))
        assertNull(read(movie(badOffset = true)))
        assertNull(read(movie(), duration = 1000))
        assertNull(read(bytes(0)))
    }
}
