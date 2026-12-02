package dev.homescreenreader

/** A sentence of the book. `block` groups the sentences of one paragraph; -1 when unknown (older catalogs). */
data class Passage(val text: String, val html: String, val section: Int, val offset: Int, val block: Int = -1)

data class Track(val uri: String, val name: String, val duration: Long)

data class Chapter(val title: String, val start: Long)

data class Book(
    val id: String,
    val title: String,
    val author: String,
    val narrator: String = "",
    val passages: List<Passage> = emptyList(),
    val toc: List<Pair<String, Int>> = emptyList(),
    val tracks: List<Track> = emptyList(),
    val chapters: List<Chapter> = emptyList(),
    val cover: String = "",
    val ebookUri: String = "",
    val ebookFormat: String = "epub",
    /** The audiobook's own picture (usually square), kept beside the cover; empty when the server has none or the book is not from it. */
    val audioCover: String = "",
) {
    /** The cover to show while the audiobook is being played: the audio picture when its file exists, else the cover. */
    val listeningCover: String
        get() = audioCover.takeIf { it.isNotBlank() && java.io.File(it).isFile } ?: cover

    val duration
        get() = tracks.sumOf { it.duration }

    fun reordered(ordered: List<Track>): Book {
        require(ordered.map { it.uri }.sorted() == tracks.map { it.uri }.sorted())
        val original = mutableMapOf<String, Long>()
        var offset = 0L
        tracks.forEach {
            original[it.uri] = offset
            offset += it.duration
        }
        offset = 0
        val moved =
            ordered.flatMap { track ->
                val start = original.getValue(track.uri)
                val result =
                    chapters
                        .filter { it.start >= start && it.start < start + track.duration }
                        .map { it.copy(start = offset + it.start - start) }
                offset += track.duration
                result
            }
        return copy(tracks = ordered, chapters = moved)
    }
}

data class Anchor(val passage: Int, val start: Long, val end: Long, val confidence: Double)
