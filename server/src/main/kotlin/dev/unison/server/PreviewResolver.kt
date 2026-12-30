package dev.unison.server

import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Conservative identity resolution through the existing member metadata backend only. */
internal class PreviewResolver(private val source: AcquisitionBackend, previous: JSONArray) {
    private val known = (0 until previous.length()).mapNotNull { previous.optJSONObject(it) }.filter(::identity)
    private val details = mutableMapOf<Pair<String, String>, DiscoveryDetails?>()
    private val searches = mutableMapOf<Pair<String, String>, List<DiscoveryCard>>()
    private val seasons = mutableMapOf<Pair<String, Int>, List<DiscoveryEpisode>?>()
    private val fields = listOf("kind", "tmdb", "title", "year", "overview", "poster", "backdrop", "genres",
        "rating", "cast", "directors", "trailerKey", "collection", "season", "episode", "episodeTitle", "summary", "still", "needsMetadata")
    private data class Name(val title: String, val year: Int?)
    private data class Parsed(val kind: String, val folder: String?, val name: Name, val tmdb: String?,
        val season: Int = 0, val episodes: List<Int> = emptyList())

    fun resolve(path: String, prior: JSONObject?): List<JSONObject> {
        val parsed = parse(path) ?: return emptyList()
        val candidates = (listOfNotNull(prior).filter(::identity) + known.filter {
            it.optString("kind") == parsed.kind && parsed.folder != null && folder(it.optString("path")) == parsed.folder
        }).filter { it.optString("kind") == parsed.kind }
        val ids = candidates.map { it.optString("tmdb") }.distinct()
        // Conflicting previously identified folders are never resolved by picking the first row.
        if (ids.size > 1 || parsed.tmdb != null && ids.any { it != parsed.tmdb }) return emptyList()
        val base = candidates.firstOrNull()
        val card: DiscoveryCard?
        val id = parsed.tmdb ?: ids.singleOrNull()
        if (id == null) {
            val kind = if (parsed.kind == "episode") "show" else "movie"
            val found = searches.getOrPut(kind to parsed.name.title) {
                source.discover(kind, "search", parsed.name.title)
            }.filter { it.kind == kind && validId(it.tmdb) && normalize(it.title) == normalize(parsed.name.title) &&
                (parsed.name.year == null || it.year == parsed.name.year) }.distinctBy { it.tmdb }
            card = found.singleOrNull() ?: return emptyList()
        } else card = null
        val tmdb = id ?: card!!.tmdb
        val seed = base?.let(::metadata) ?: card?.let(::metadata) ?: JSONObject()
        seed.put("kind", parsed.kind).put("tmdb", tmdb)
        val reusable = base != null && !base.optBoolean("needsMetadata", false)
        val fetched = if (reusable) null else fetch(parsed.kind, tmdb)
        if (fetched != null) merge(seed, metadata(fetched))
        check(seed.optString("title").isNotBlank()) { "Metadata unavailable for $tmdb" }
        if (parsed.kind == "movie") return listOf(seed.put("needsMetadata", fetched == null && !reusable))
        return parsed.episodes.map { number ->
            val row = metadata(seed).put("season", parsed.season).put("episode", number)
            // Episode text is reusable only for this exact episode, never from a sibling episode.
            listOf("episodeTitle", "summary", "still").forEach(row::remove)
            val existing = candidates.firstOrNull { it.optInt("season", -1) == parsed.season && it.optInt("episode", -1) == number }
            existing?.let { old -> listOf("episodeTitle", "summary", "still").forEach { if (old.has(it)) row.put(it, old.get(it)) } }
            episode(row, fetched != null || reusable, existing != null && !existing.optBoolean("needsMetadata", false))
        }
    }

    /** Keep technical probe fields and identity intact while retrying unavailable metadata. */
    fun enrich(row: JSONObject): JSONObject {
        val result = JSONObject(row.toString())
        if (!identity(row)) return result.put("needsMetadata", true)
        val detail = fetch(row.optString("kind"), row.optString("tmdb")) ?: return result.put("needsMetadata", true)
        merge(result, metadata(detail))
        return if (row.optString("kind") == "episode") episode(result, true, false)
        else result.put("needsMetadata", false)
    }

    private fun fetch(kind: String, id: String): DiscoveryDetails? {
        val type = if (kind == "episode") "show" else "movie"
        val key = type to id
        if (!details.containsKey(key)) details[key] = runCatching { source.details(type, id) }.getOrNull()
            ?.takeIf { it.card.kind == type && it.card.tmdb == id && it.card.title.isNotBlank() }
        return details[key]
    }

    private fun episode(row: JSONObject, showComplete: Boolean, complete: Boolean): JSONObject {
        if (complete) return row.put("needsMetadata", false)
        val key = row.optString("tmdb") to row.optInt("season")
        if (!seasons.containsKey(key)) seasons[key] = runCatching { source.season(key.first, key.second) }.getOrNull()
        val episodes = seasons[key]
        val ep = episodes?.singleOrNull { it.season == key.second && it.episode == row.optInt("episode") }
        ep?.let {
            if (it.title.isNotBlank()) row.put("episodeTitle", it.title)
            if (it.summary.isNotBlank()) row.put("summary", it.summary)
            if (it.still.isNotBlank()) row.put("still", it.still)
        }
        if (row.optString("episodeTitle").isBlank()) row.put("episodeTitle", "Episode ${row.optInt("episode")}")
        return row.put("needsMetadata", !showComplete || ep == null || ep.title.isBlank())
    }

    private fun metadata(row: JSONObject) = JSONObject().also { out -> fields.forEach { if (row.has(it)) out.put(it, row.get(it)) } }
    private fun metadata(card: DiscoveryCard) = JSONObject().put("title", card.title).put("year", card.year)
        .put("overview", card.overview).put("poster", card.poster).put("backdrop", card.backdrop)
        .put("genres", JSONArray(card.genres)).put("rating", card.rating)
    private fun metadata(detail: DiscoveryDetails) = metadata(detail.card)
        .put("cast", JSONArray(detail.cast.map { actor -> JSONObject().put("name", actor.name).put("role", actor.role).put("photo", actor.photo) }))
        .put("directors", JSONArray(detail.directors))
        .put("trailerKey", detail.trailer?.substringAfter("https://www.youtube.com/watch?v=", "")
            ?.takeIf { Regex("[A-Za-z0-9_-]{11}").matches(it) }.orEmpty())
    private fun merge(target: JSONObject, incoming: JSONObject) {
        incoming.keySet().forEach { key ->
            val value = incoming.get(key)
            if (value is String && value.isBlank() || value is JSONArray && value.length() == 0 || key == "year" && value == 0) return@forEach
            target.put(key, value)
        }
    }
    private fun validId(id: String) = id.toLongOrNull()?.let { it > 0 } == true
    private fun identity(row: JSONObject) = row.optString("kind") in setOf("movie", "episode") && validId(row.optString("tmdb")) && row.optString("title").isNotBlank()
    private fun folder(path: String): String? = path.replace('\\', '/').split('/').let { parts ->
        if (parts.size >= 3 && parts[0] in setOf("Movies", "TV")) parts.take(2).joinToString("/") else null
    }
    private fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}"), "").lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "").trim()

    private fun name(raw: String): Name {
        val cleaned = raw.replace(Regex("(?i)[{\\[]tmdb[-=:]?[0-9]+[}\\]]"), " ")
            .replace(Regex("(?i)[{\\[]edition-[^}\\]]+[}\\]]"), " ").replace('.', ' ').replace('_', ' ')
        val year = Regex("(?:^|[ (\\[])(19[0-9]{2}|20[0-9]{2})(?=$|[ )\\]])").findAll(cleaned)
            .firstOrNull { cleaned.substring(0, it.range.first).trim(' ', '(', '[').isNotBlank() }
        val title = (year?.let { cleaned.substring(0, it.range.first) } ?: cleaned
            .split(Regex("(?i)(?:^|[ -])(?:2160p|1080p|720p|480p|bluray|blu-ray|web-dl|webrip|hdtv|dvdrip|remux)(?:$|[ -])"), limit = 2).first())
            .trim(' ', '-', '(', '[', ')', ']')
        return Name(title, year?.groupValues?.get(1)?.toInt())
    }

    private fun parse(path: String): Parsed? {
        val normalized = path.replace('\\', '/')
        val parts = normalized.split('/')
        if (parts.size < 2 || parts.any { it.isBlank() || it == "." || it == ".." || '\u0000' in it } ||
            parts[0] !in setOf("Movies", "TV") || parts.last().substringAfterLast('.').lowercase(Locale.ROOT) !in setOf("mkv", "mp4", "m4v", "avi", "webm")) return null
        val stem = parts.last().substringBeforeLast('.')
        val tags = Regex("(?i)[{\\[]tmdb[-=:]?([0-9]+)[}\\]]").findAll(normalized).map { it.groupValues[1] }.distinct().toList()
        if (tags.size > 1 || tags.any { !validId(it) }) return null
        val folder = folder(normalized)
        if (parts[0] == "Movies") {
            val name = name(if (folder != null) parts[1] else stem)
            return name.takeIf { it.title.isNotBlank() }?.let { Parsed("movie", folder, it, tags.singleOrNull()) }
        }
        val ep = Regex("(?i)(?:^|[^a-z0-9])s([0-9]{1,2})e([0-9]{1,3})((?:-?e[0-9]{1,3})*|-[0-9]{1,3})(?=$|[^a-z0-9])").find(stem)
            ?: Regex("(?i)(?:^|[^a-z0-9])([0-9]{1,2})x([0-9]{1,3})(?=$|[^a-z0-9])").find(stem) ?: return null
        val season = ep.groupValues[1].toInt()
        val seasonFolders = parts.drop(2).dropLast(1).mapNotNull {
            Regex("(?i)^Season[ ._-]*([0-9]{1,2})$").matchEntire(it)?.groupValues?.get(1)?.toInt()
        }
        if (seasonFolders.any { it != season }) return null
        val first = ep.groupValues[2].toInt()
        val suffix = ep.groupValues.getOrElse(3) { "" }
        val extras = Regex("[0-9]+").findAll(suffix).map { it.value.toInt() }.toList()
        val episodes = if (suffix.startsWith('-') && extras.size == 1) {
            val last = extras.single()
            if (last <= first || last - first > 20) return null
            (first..last).toList()
        } else listOf(first) + extras
        if (episodes.any { it <= 0 } || episodes.distinct().size != episodes.size) return null
        val name = name(if (folder != null) parts[1] else stem.substring(0, ep.range.first))
        return name.takeIf { it.title.isNotBlank() }?.let { Parsed("episode", folder, it, tags.singleOrNull(), season, episodes) }
    }
}
