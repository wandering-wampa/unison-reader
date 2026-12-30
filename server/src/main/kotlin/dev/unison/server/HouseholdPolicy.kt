package dev.unison.server

import kotlinx.serialization.Serializable

/** Ratings in the preview index may include a separate audience score after a middle dot. */
@Serializable internal data class HouseholdPolicy(
    val kids: Boolean = false,
    val movieRating: String = if (kids) "PG" else "ALL",
    val tvRating: String = if (kids) "TV-PG" else "ALL",
    val unrated: Boolean = !kids,
    val allow: List<String> = emptyList(),
    val deny: List<String> = emptyList(),
    val movies: Boolean = !kids,
    val shows: Boolean = !kids,
    val seasons: Boolean = !kids,
    val fourK: Boolean = false,
    val approve: Boolean = false,
    val weekly: Int = if (kids) 0 else -1,
) {
    val restricted get() = kids || movieRating != "ALL" || tvRating != "ALL" || !unrated || deny.isNotEmpty()

    fun validate() {
        require(movieRating in films && tvRating in series) { "Unknown rating limit" }
        require(!kids || (movieRating != "ALL" && tvRating != "ALL" && !approve)) { "Kids need rating limits and cannot approve requests" }
        require(weekly in -1..10000) { "Invalid weekly limit" }
        require(allow.size + deny.size <= 500 && (allow + deny).all { title.matches(it) }) { "Use movie:123 or show:456 for exceptions" }
        require(allow.intersect(deny.toSet()).isEmpty()) { "A title cannot be both allowed and blocked" }
    }

    fun allows(kind: String, tmdb: String, rating: String?): Boolean {
        if (!restricted) return true
        val movie = when (kind) {
            "movie" -> true
            "show", "episode", "tv", "season", "series" -> false
            else -> return false
        }
        val key = (if (movie) "movie:" else "show:") + tmdb
        if (!title.matches(key) || key in deny) return false
        if (key in allow) return true
        val scale = if (movie) films else series
        val limit = if (movie) movieRating else tvRating
        val cert = rating.orEmpty().substringBefore('·').trim().uppercase()
        val rank = scale.indexOf(if (cert == "TV-Y7-FV") "TV-Y7" else cert)
        return if (rank < 0 || cert == "ALL") unrated else rank <= scale.indexOf(limit)
    }

    companion object {
        private val title = Regex("(movie|show):[1-9][0-9]{0,11}")
        private val films = listOf("G","PG","PG-13","R","NC-17","ALL")
        private val series = listOf("TV-Y","TV-Y7","TV-G","TV-PG","TV-14","TV-MA","ALL")
    }
}
