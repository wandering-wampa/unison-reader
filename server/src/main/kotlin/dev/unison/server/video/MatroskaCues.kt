package dev.unison.server.video

import java.io.File
import java.io.RandomAccessFile

/** Reads the indexed video cues without walking clusters or loading the media into memory. */
internal object MatroskaCues {
    private const val HEADER_LIMIT = 256L * 1024
    private const val CUES_LIMIT = 6L * 1024 * 1024
    private const val SEGMENT = 0x18538067L
    private const val CUES = 0x1C53BB6BL
    private data class Element(val id: Long, val start: Long, val end: Long)

    fun read(file: File, durationMs: Long): List<Long>? = runCatching {
        require(durationMs > 0)
        RandomAccessFile(file, "r").use { raw ->
            val input = Window(raw)
            val parser = Parser(input)
            val fileEnd = input.length()
            var segment: Element? = null
            while (input.filePointer < minOf(fileEnd, HEADER_LIMIT)) {
                val e = parser.element(fileEnd, allowUnknownSegment = true)
                if (e.id == SEGMENT) { segment = e; break }
                require(e.end <= HEADER_LIMIT)
                input.seek(e.end)
            }
            val body = requireNotNull(segment)
            val scanEnd = minOf(body.end, body.start + HEADER_LIMIT)
            var cuesOffset: Long? = null
            var scale = 1_000_000L
            var videoTrack: Long? = null
            var sawInfo = false
            var sawTracks = false
            while (input.filePointer < scanEnd) {
                val e = parser.element(body.end)
                when (e.id) {
                    0x114D9B74L -> { // SeekHead
                        require(e.end <= scanEnd)
                        parser.children(e) { seek ->
                            if (seek.id == 0x4DBBL) {
                                var target: Long? = null
                                var position: Long? = null
                                parser.children(seek) { field ->
                                    when (field.id) {
                                        0x53ABL -> { require(target == null); target = parser.uint(field, 4) }
                                        0x53ACL -> { require(position == null); position = parser.uint(field) }
                                    }
                                }
                                require(target != null && position != null)
                                if (target == CUES) {
                                    val offset = requireNotNull(position)
                                    require(offset < body.end - body.start)
                                    val absolute = body.start + offset
                                    require(cuesOffset == null || cuesOffset == absolute)
                                    cuesOffset = absolute
                                }
                            }
                        }
                    }
                    0x1549A966L -> { // Info
                        require(!sawInfo && e.end <= scanEnd)
                        sawInfo = true
                        var sawScale = false
                        parser.children(e) { field ->
                            if (field.id == 0x2AD7B1L) {
                                require(!sawScale)
                                sawScale = true
                                scale = parser.uint(field)
                                require(scale > 0)
                            }
                        }
                    }
                    0x1654AE6BL -> { // Tracks: subtitle and audio entries may come first.
                        require(!sawTracks && e.end <= scanEnd)
                        sawTracks = true
                        val trackNumbers = HashSet<Long>()
                        parser.children(e) { entry ->
                            if (entry.id == 0xAEL) {
                                var number: Long? = null
                                var type: Long? = null
                                parser.children(entry) { field ->
                                    when (field.id) {
                                        0xD7L -> { require(number == null); number = parser.uint(field) }
                                        0x83L -> { require(type == null); type = parser.uint(field) }
                                    }
                                }
                                val trackNumber = requireNotNull(number)
                                require(trackNumber > 0 && trackNumbers.add(trackNumber) && requireNotNull(type) > 0)
                                if (type == 1L && videoTrack == null) videoTrack = number
                            }
                        }
                    }
                }
                input.seek(e.end)
            }
            require(sawInfo && sawTracks)
            val track = requireNotNull(videoTrack)
            input.seek(requireNotNull(cuesOffset))
            val cues = parser.element(body.end)
            require(cues.id == CUES && cues.end - cues.start <= CUES_LIMIT)
            val times = ArrayList<Long>()
            parser.children(cues) { point ->
                if (point.id == 0xBBL) {
                    var time: Long? = null
                    var video = false
                    parser.children(point) { field ->
                        when (field.id) {
                            0xB3L -> { require(time == null); time = parser.uint(field) }
                            0xB7L -> {
                                var cueTrack: Long? = null
                                var cluster: Long? = null
                                parser.children(field) { position ->
                                    when (position.id) {
                                        0xF7L -> { require(cueTrack == null); cueTrack = parser.uint(position) }
                                        0xF1L -> { require(cluster == null); cluster = parser.uint(position) }
                                    }
                                }
                                require(requireNotNull(cueTrack) > 0)
                                require(requireNotNull(cluster) < body.end - body.start)
                                if (cueTrack == track) video = true
                            }
                        }
                    }
                    val ticks = requireNotNull(time)
                    // BigInteger avoids overflow before conversion from nanoseconds to milliseconds.
                    val millis = java.math.BigInteger.valueOf(ticks)
                        .multiply(java.math.BigInteger.valueOf(scale)).divide(java.math.BigInteger.valueOf(1_000_000))
                    require(millis <= java.math.BigInteger.valueOf(durationMs))
                    if (video) times += millis.longValueExact()
                }
            }
            require(times.isNotEmpty())
            times.distinct().sorted()
        }
    }.getOrNull()

    // EBML uses small fields. Avoid a separate filesystem call per byte on the NAS.
    private class Window(private val raw: RandomAccessFile) {
        private val bytes = ByteArray(32 * 1024)
        private var offset = -1L
        private var count = 0
        var filePointer = 0L
            private set

        fun length() = raw.length()
        fun seek(position: Long) { filePointer = position }
        fun readUnsignedByte(): Int {
            if (filePointer < offset || filePointer >= offset + count) {
                offset = filePointer
                raw.seek(offset)
                count = raw.read(bytes)
                require(count > 0)
            }
            return bytes[(filePointer++ - offset).toInt()].toInt() and 255
        }
    }

    private class Parser(private val input: Window) {
        private var elements = 0
        fun element(limit: Long, allowUnknownSegment: Boolean = false): Element {
            require(++elements <= 300_000)
            fun vint(id: Boolean): Long {
                require(input.filePointer < limit)
                val first = input.readUnsignedByte()
                require(first != 0)
                val width = Integer.numberOfLeadingZeros(first) - 24 + 1
                require(width in 1..(if (id) 4 else 8))
                require(width - 1 <= limit - input.filePointer)
                var value = if (id) first.toLong() else (first and (0xFF ushr width)).toLong()
                repeat(width - 1) { value = (value shl 8) or input.readUnsignedByte().toLong() }
                return if (!id && value == (1L shl (7 * width)) - 1) -1 else value
            }
            val id = vint(true)
            val size = vint(false)
            val start = input.filePointer
            val end = if (size == -1L) {
                require(allowUnknownSegment && id == SEGMENT)
                limit
            } else {
                require(size <= limit - start)
                start + size
            }
            return Element(id, start, end)
        }

        fun children(parent: Element, visit: (Element) -> Unit) {
            input.seek(parent.start)
            while (input.filePointer < parent.end) {
                val child = element(parent.end)
                visit(child)
                input.seek(child.end)
            }
        }

        fun uint(e: Element, maxBytes: Int = 8): Long {
            val length = e.end - e.start
            require(length in 1..maxBytes.toLong())
            input.seek(e.start)
            var value = 0L
            repeat(length.toInt()) {
                val byte = input.readUnsignedByte()
                require(value <= (Long.MAX_VALUE - byte) / 256)
                value = value * 256 + byte
            }
            return value
        }
    }
}
