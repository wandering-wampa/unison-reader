package dev.unison.server.video

import kotlinx.serialization.Serializable
import org.json.JSONObject

@Serializable
internal data class PreviewActor(val name: String, val role: String, val photo: String?)

@Serializable
internal data class PreviewCinema(
    val cast: List<PreviewActor> = emptyList(),
    val directors: List<String> = emptyList(),
    val rating: String = "",
    val trailer: String? = null,
    val collection: String = "",
    val related: List<VideoSummary> = emptyList(),
    val franchise: List<VideoSummary> = emptyList(),
    val next: VideoSummary? = null,
    val summary: String = "",
    val genres: List<String> = emptyList(),
    val dismissed: Boolean = false,
) {
    companion object {
        private val profileImage = Regex("/api/video/acquisition/image/w342/[a-zA-Z0-9_-]{1,80}[.]jpg")
        private val videoKey = Regex("[a-zA-Z0-9_-]{11}")
        fun parse(json: JSONObject): PreviewCinema {
            val people = json.optJSONArray("cast")
            val credits = (0 until minOf(people?.length() ?: 0, 16)).mapNotNull { i ->
                val p = people?.optJSONObject(i) ?: return@mapNotNull null
                if (p.optString("name").isBlank()) return@mapNotNull null
                PreviewActor(p.optString("name"), p.optString("role"), p.optString("photo").takeIf(profileImage::matches))
            }
            val key = json.optString("trailerKey").takeIf(videoKey::matches)
            return PreviewCinema(
                cast = credits, directors = json.optJSONArray("directors")?.toList()?.filterIsInstance<String>()?.take(8).orEmpty(),
                rating = json.optString("rating"), trailer = key?.let { "https://www.youtube.com/watch?v=$it" },
                collection = json.optString("collection"),
            )
        }
    }
}

/** Order only available episodes. A gap in the library doesn't create a fake playable episode. */
internal fun previewNext(episodes: List<VideoSummary>, places: Map<String, VideoPlace>): VideoSummary? {
    val regular = episodes.filter { (it.seasonNum ?: 0) > 0 }.ifEmpty { episodes }
    val latest = regular.indices.filter { i ->
        places[regular[i].id]?.let { it.watched || it.positionMs > 0 } == true
    }.maxWithOrNull(compareBy<Int> { places.getValue(regular[it].id).updated }.thenBy { it })
    if (latest == null) return regular.firstOrNull()
    return regular.drop(latest).firstOrNull { places[it.id]?.watched != true }
}

internal fun PreviewCatalog.similarTo(anchor: VideoSummary, pool: List<VideoSummary>): List<VideoSummary> {
    val credit = cinema(anchor.id)
    val actors = credit.cast.map { it.name }.toSet()
    return pool.asSequence().filter { it.id != anchor.id }.mapNotNull { other ->
        val meta = cinema(other.id)
        val common = other.genres.count { it in anchor.genres }
        val directors = meta.directors.count { it in credit.directors }
        val cast = meta.cast.count { it.name in actors }
        val score = common * 3 + directors * 5 + cast * 2
        if (score == 0) null else other to (score + if (other.kind == anchor.kind) 2 else 0)
    }.sortedByDescending { it.second }.take(12).map { it.first }.toList()
}
