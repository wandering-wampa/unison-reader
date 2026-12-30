package dev.unison.server.video

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PreviewProfileUpdate(
    val avatar: String? = null,
    val homeRows: List<String>? = null,
    val audioLanguage: String? = null,
    val quality: String? = null,
    val hdrMode: String? = null,
    val discoverDefault: String? = null,
    val subtitleFont: String? = null,
    val subtitleSize: Int? = null,
    val subtitleColor: String? = null,
    val subtitleBackground: String? = null,
    val subtitlePosition: String? = null,
    val countdownSeconds: Int? = null,
    val stillWatchingAfter: Int? = null,
    val autoSkipRecap: Boolean? = null,
    val profileName: String? = null,
    val subtitleMode: String? = null, val subtitleLanguage: String? = null,
    val spoilerBlur: Boolean? = null, val autoSkipIntro: Boolean? = null, val autoNextEpisode: Boolean? = null,
    val favoriteGenres: List<String>? = null, val hideWatched: Boolean? = null,
)

@Serializable
internal data class PreviewProfile(
    val profileName: String, val genres: List<String>,
    val avatar: String = "teal",
    val homeRows: List<String> = emptyList(),
    val audioLanguage: String = "",
    val quality: String = "original",
    val hdrMode: String = "auto",
    val discoverDefault: String = "trending",
    val subtitleFont: String = "sans",
    val subtitleSize: Int = 100,
    val subtitleColor: String = "white",
    val subtitleBackground: String = "shadow",
    val subtitlePosition: String = "bottom",
    val countdownSeconds: Int = 8,
    val stillWatchingAfter: Int = 0,
    val autoSkipRecap: Boolean = false,
    val subtitleMode: String = "off", val subtitleLanguage: String = "en",
    val favoriteGenres: List<String> = emptyList(), val hideWatched: Boolean = false,
    val spoilerBlur: Boolean = true, val autoSkipIntro: Boolean = false, val autoNextEpisode: Boolean = true,
) {
    fun applySettings(patch: PreviewProfileUpdate): PreviewProfile = copy(
        avatar = patch.avatar ?: avatar,
        homeRows = patch.homeRows ?: homeRows,
        audioLanguage = patch.audioLanguage?.trim()?.lowercase() ?: audioLanguage,
        quality = patch.quality ?: quality,
        hdrMode = patch.hdrMode ?: hdrMode,
        discoverDefault = patch.discoverDefault ?: discoverDefault,
        subtitleFont = patch.subtitleFont ?: subtitleFont,
        subtitleSize = patch.subtitleSize ?: subtitleSize,
        subtitleColor = patch.subtitleColor ?: subtitleColor,
        subtitleBackground = patch.subtitleBackground ?: subtitleBackground,
        subtitlePosition = patch.subtitlePosition ?: subtitlePosition,
        countdownSeconds = patch.countdownSeconds ?: countdownSeconds,
        stillWatchingAfter = patch.stillWatchingAfter ?: stillWatchingAfter,
        autoSkipRecap = patch.autoSkipRecap ?: autoSkipRecap,
    ).also {
        require(it.avatar in setOf("teal", "sunset", "violet", "ocean", "forest", "rose"))
        require(it.hdrMode in setOf("auto", "sdr"))
        require(it.discoverDefault in setOf("trending", "popular", "upcoming", "personal"))
        require(it.quality in setOf("original", "adaptive", "1080p", "720p", "480p"))
        require(it.audioLanguage.isEmpty() || (it.audioLanguage.length == 2 && SidecarSubtitles.languageCode(it.audioLanguage) == it.audioLanguage))
        require(it.subtitleFont in setOf("sans", "serif", "mono") && it.subtitleSize in 75..175)
        require(it.subtitleColor in setOf("white", "yellow", "cyan"))
        require(it.subtitleBackground in setOf("none", "shadow", "black"))
        require(it.subtitlePosition in setOf("bottom", "middle", "top"))
        require(it.countdownSeconds in 3..30 && (it.stillWatchingAfter == 0 || it.stillWatchingAfter in 2..6))
        require(it.homeRows.distinct() == it.homeRows && it.homeRows.all { key ->
            key in setOf("continue", "next", "list", "picks", "recent", "series", "collections", "genres")
        })
    }

    fun settings() = PreviewProfileUpdate(
        avatar = avatar,
        homeRows = homeRows,
        audioLanguage = audioLanguage,
        quality = quality,
        hdrMode = hdrMode,
        discoverDefault = discoverDefault,
        subtitleFont = subtitleFont,
        subtitleSize = subtitleSize,
        subtitleColor = subtitleColor,
        subtitleBackground = subtitleBackground,
        subtitlePosition = subtitlePosition,
        countdownSeconds = countdownSeconds,
        stillWatchingAfter = stillWatchingAfter,
        autoSkipRecap = autoSkipRecap,
    )

    fun chooseAudio(tracks: List<VideoStreamTrack>, requested: String?): VideoStreamTrack? =
        tracks.find { it.id == requested } ?: tracks.find {
            audioLanguage.isNotEmpty() && SidecarSubtitles.languageCode(it.language) == audioLanguage
        } ?: tracks.find { it.isDefault } ?: tracks.firstOrNull()

    fun chooseSubtitle(tracks: List<VideoStreamTrack>, readable: (String) -> Boolean): VideoStreamTrack? {
        if (subtitleMode == "off") return null
        return tracks.filter { it.canDirectRenderWeb && (it.id.startsWith("sc") || subtitleMode == "text") }
            .sortedWith(compareBy<VideoStreamTrack> { !it.id.startsWith("sc") }
                .thenBy { it.isForced }
                .thenBy {
                    val lang = SidecarSubtitles.languageCode(it.language)
                    when {
                        subtitleLanguage.isEmpty() || lang == subtitleLanguage -> 0
                        lang.isEmpty() -> 1
                        else -> 2
                    }
                }
                .thenBy { it.title.contains("SDH", true) }
                .thenBy { !it.isDefault })
            .firstOrNull { !it.id.startsWith("sc") || readable(it.id) }
    }
}

@Serializable internal data class PreviewSaved(val saved: Boolean)
@Serializable internal data class PreviewDismissed(val dismissed: Boolean)
@Serializable internal data class PreviewBrowse(
    val profileName: String, val featured: List<VideoSummary>, val rails: List<VideoHomeRail>,
    val myList: List<VideoSummary>, val continueWatching: List<VideoSummary>, val genres: List<String>,
    val titles: List<VideoSummary>,
    val profile: PreviewProfile, val nextUp: List<VideoSummary>, val dismissed: List<String>,
    val revision: Long = 0,
)

/** Share VideoStore's connection and monitor. Only the preview constructs this extension. */
internal class PreviewProfiles(private val store: VideoStore, private val catalog: PreviewCatalog, private val revision: Long = 0, initialize: Boolean = true) {
    private val db get() = store.connection

    init {
        if (initialize) synchronized(store) {
            db.createStatement().use {
                it.execute("""CREATE TABLE IF NOT EXISTS preview_profiles (
                    user_id INTEGER PRIMARY KEY, subtitle_mode TEXT NOT NULL, subtitle_language TEXT NOT NULL,
                    genres_json TEXT NOT NULL, hide_watched INTEGER NOT NULL, display_name TEXT NOT NULL)""")
                it.execute("""CREATE TABLE IF NOT EXISTS preview_my_list (
                    user_id INTEGER NOT NULL, canonical_id TEXT NOT NULL, saved_ms INTEGER NOT NULL,
                    PRIMARY KEY(user_id, canonical_id))""")
                it.execute("""CREATE TABLE IF NOT EXISTS preview_dismissed (
                    user_id INTEGER NOT NULL, canonical_id TEXT NOT NULL, PRIMARY KEY(user_id,canonical_id))""")
                val hasSettings = it.executeQuery("SELECT 1 FROM pragma_table_info('preview_profiles') WHERE name='settings_json'").use { rs -> rs.next() }
                if (!hasSettings) it.execute("ALTER TABLE preview_profiles ADD COLUMN settings_json TEXT NOT NULL DEFAULT '{}'")
            }
        }
    }

    fun get(uid: Long, name: String): PreviewProfile = synchronized(store) { read(uid, name) }

    private fun read(uid: Long, name: String, keepUnavailable: Boolean = false): PreviewProfile {
        val legacy = store.userPrefs(uid)
        val base = PreviewProfile(name, catalog.availableGenres, spoilerBlur = legacy.spoilerBlur,
            autoSkipIntro = legacy.autoSkipIntro, autoNextEpisode = legacy.autoNextEpisode)
        return db.prepareStatement("SELECT subtitle_mode,subtitle_language,genres_json,hide_watched,display_name,settings_json FROM preview_profiles WHERE user_id=?").use {
            it.setLong(1, uid)
            it.executeQuery().use { rs ->
                if (!rs.next()) base else base.copy(
                    profileName = rs.getString(5).ifBlank { name },
                    subtitleMode = rs.getString(1), subtitleLanguage = rs.getString(2),
                    favoriteGenres = Json.decodeFromString<List<String>>(rs.getString(3)).filter { keepUnavailable || it in base.genres },
                    hideWatched = rs.getBoolean(4)).applySettings(Json.decodeFromString<PreviewProfileUpdate>(rs.getString(6)))
            }
        }
    }

    fun update(uid: Long, name: String, patch: PreviewProfileUpdate): PreviewProfile = synchronized(store) {
        val old = read(uid, name, keepUnavailable = true)
        val settings = old.applySettings(patch).settings()
        val displayName = (patch.profileName ?: old.profileName).trim().ifBlank { name }
        require(displayName.length <= 80 && displayName.none { it.isISOControl() }) { "Invalid profile name" }
        val mode = patch.subtitleMode ?: old.subtitleMode
        require(mode in setOf("off", "sidecar", "text")) { "Invalid subtitle mode" }
        val lang = patch.subtitleLanguage?.trim()?.lowercase() ?: old.subtitleLanguage
        require(lang.isEmpty() || (lang.length == 2 && SidecarSubtitles.languageCode(lang) == lang)) { "Invalid subtitle language" }
        val genres = patch.favoriteGenres?.map { value ->
            requireNotNull(old.genres.find { it.equals(value, true) }) { "Unknown genre" }
        }?.distinct() ?: old.favoriteGenres
        require(genres.size <= 5) { "Choose up to five genres" }
        val legacy = store.userPrefs(uid)
        db.autoCommit = false
        try {
            db.prepareStatement("INSERT OR REPLACE INTO preview_profiles (user_id,subtitle_mode,subtitle_language,genres_json,hide_watched,display_name,settings_json) VALUES(?,?,?,?,?,?,?)").use {
                it.setLong(1, uid)
                it.setString(2, mode)
                it.setString(3, lang)
                it.setString(4, Json.encodeToString(genres))
                it.setBoolean(5, patch.hideWatched ?: old.hideWatched)
                it.setString(6, displayName)
                it.setString(7, Json.encodeToString(settings))
                it.executeUpdate()
            }
            store.saveUserPrefs(uid, legacy.copy(spoilerBlur = patch.spoilerBlur ?: legacy.spoilerBlur,
                autoSkipIntro = patch.autoSkipIntro ?: legacy.autoSkipIntro,
                autoNextEpisode = patch.autoNextEpisode ?: legacy.autoNextEpisode))
            db.commit()
        } catch (e: Exception) {
            db.rollback()
            throw e
        } finally {
            db.autoCommit = true
        }
        get(uid, name)
    }

    fun saved(uid: Long, id: String, change: PreviewSaved? = null): PreviewSaved = synchronized(store) {
        require(id in catalog.titles) { "Choose a movie or series in your library" }
        if (change != null) {
            val sql = if (change.saved) "INSERT OR IGNORE INTO preview_my_list(user_id,canonical_id,saved_ms) VALUES(?,?,?)"
                else "DELETE FROM preview_my_list WHERE user_id=? AND canonical_id=?"
            db.prepareStatement(sql).use {
                it.setLong(1, uid)
                it.setString(2, id)
                if (change.saved) it.setLong(3, System.currentTimeMillis())
                it.executeUpdate()
            }
            change
        } else PreviewSaved(id in savedIds(uid))
    }

    fun dismiss(uid: Long, id: String, change: PreviewDismissed): PreviewDismissed = synchronized(store) {
        require(id in catalog.titles) { "Choose a movie or series in your library" }
        val sql = if (change.dismissed) "INSERT OR IGNORE INTO preview_dismissed(user_id,canonical_id) VALUES(?,?)"
            else "DELETE FROM preview_dismissed WHERE user_id=? AND canonical_id=?"
        db.prepareStatement(sql).use {
            it.setLong(1, uid)
            it.setString(2, id)
            it.executeUpdate()
        }
        change
    }

    private fun savedIds(uid: Long) = ids("SELECT canonical_id FROM preview_my_list WHERE user_id=? ORDER BY saved_ms DESC,rowid DESC", uid)
    private fun ids(sql: String, uid: Long): List<String> = db.prepareStatement(sql).use {
        it.setLong(1, uid)
        it.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }

    fun cinema(uid: Long, name: String, id: String): PreviewCinema {
        val episode = if (id.startsWith("ep:")) catalog.playableSummary(id) else null
        val target = episode?.showId ?: id
        require(target in catalog.titles) { "Title not in your library" }
        val page = browse(uid, name)
        val title = page.titles.first { it.id == target }
        val info = catalog.cinema(target)
        val franchise = if (info.collection.isBlank()) emptyList() else page.titles.filter {
            catalog.cinema(it.id).collection == info.collection
        }.sortedBy { it.year }
        val pool = page.titles.filter {
            it.id !in page.dismissed && (!page.profile.hideWatched || !it.watched) && it !in franchise
        }
        val next = title.resumeId?.let { key ->
            catalog.playableSummary(key)?.copy(positionMs = title.resumeMs)
        }
        return info.copy(next = next, summary = episode?.summary ?: title.summary, genres = title.genres,
            dismissed = target in page.dismissed, franchise = franchise, related = catalog.similarTo(title, pool))
    }

    fun browse(uid: Long, name: String, policy: dev.unison.server.HouseholdPolicy): PreviewBrowse =
        PreviewProfiles(store, catalog.visible(policy), revision, initialize = false).browse(uid, name)

    fun browse(uid: Long, name: String, householdAvatar: String? = null): PreviewBrowse {
        val savedProfile = get(uid, name)
        val profile = if (householdAvatar == null) savedProfile else savedProfile.copy(profileName = name, avatar = householdAvatar)
        val (saved, places, dismissed) = synchronized(store) {
            val history = ids("SELECT canonical_id FROM video_progress WHERE user_id=?1 UNION SELECT canonical_id FROM video_watched WHERE user_id=?1", uid)
            Triple(savedIds(uid), store.placesForUser(uid, history),
                ids("SELECT canonical_id FROM preview_dismissed WHERE user_id=?", uid))
        }
        val watched = places.filterValues { it.watched }.keys
        fun withPlace(item: VideoSummary): VideoSummary {
            val p = places[item.id] ?: return if (item.kind == "show" && catalog.completedShow(item.id, watched))
                item.copy(watched = true, percent = 100) else item
            val duration = p.durationMs.takeIf { it > 0 } ?: item.durationMs
            return item.copy(watched = p.watched, positionMs = p.positionMs, durationMs = duration,
                percent = VideoHelpers.percent(p.positionMs, duration, p.watched))
        }
        val activity = places.entries.filter { it.value.watched || it.value.positionMs > 0 }
            .sortedByDescending { it.value.updated }.mapNotNull { (id, p) ->
                val item = catalog.playableSummary(id) ?: return@mapNotNull null
                (item.showId ?: id) to p
            }.distinctBy { it.first }.toMap()
        val targets = catalog.series.mapValues { (_, episodes) -> previewNext(episodes, places)?.let(::withPlace) }
        val nextUp = activity.keys.mapNotNull { targets[it] }.filter { it.positionMs == 0L }
        val titles = catalog.titles.mapValues { (id, item) ->
            val target = targets[id] ?: return@mapValues withPlace(item)
            val label = when {
                target.positionMs > 0 -> "Resume"
                id in activity -> "Next"
                else -> "Play"
            }
            item.copy(resumeId = target.id, resumeMs = target.positionMs,
                resumeLabel = "$label S" + target.seasonNum + " E" + target.episodeNum)
        }
        val myList = saved.mapNotNull { titles[it] }
        val resume = places.entries.sortedByDescending { it.value.updated }.asSequence()
            .filter { !it.value.watched && it.value.positionMs > 0 }
            .mapNotNull { catalog.playableSummary(it.key) }
            .filter { it.showId == null || it.seasonNum == 0 || targets[it.showId]?.id == it.id }
            .distinctBy { it.showId ?: it.id }
            .take(24).map(::withPlace).toList()
        val affinity = (myList + resume + activity.keys.mapNotNull { titles[it] }).filterNot { it.id in dismissed }
            .flatMap { it.genres }.groupingBy { it }.eachCount()
        val candidates = titles.values.filter { it.id !in dismissed && (!profile.hideWatched || !it.watched) }
        val day = System.currentTimeMillis() / 86_400_000L
        val ranked = candidates.sortedWith(compareByDescending<VideoSummary> { item ->
            item.genres.count { it in profile.favoriteGenres }
        }.thenBy { it.watched }.thenByDescending { item ->
            item.genres.sumOf { affinity[it] ?: 0 }
        }.thenBy { (it.id + day).hashCode() xor (it.id.hashCode() * 31) })
        val featured = ranked.filter { !it.backdrop.isNullOrBlank() && it.summary.isNotBlank() }.take(6)
            .ifEmpty { ranked.take(6) }
        val rails = mutableListOf<VideoHomeRail>()
        val used = mutableSetOf<String>()
        fun rail(key: String, title: String, kind: String, source: List<VideoSummary>) {
            val items = source.filterNot { it.id in used }.take(16)
            if (items.isNotEmpty()) {
                rails.add(VideoHomeRail(key, title, kind, items))
                used.addAll(items.map { it.id })
            }
        }
        val movies = ranked.filter { it.kind == "movie" }
        val anchor = activity.entries.firstOrNull { it.value.watched && it.key !in dismissed }?.key?.let { titles[it] }
        if (anchor != null) {
            rail("because-" + anchor.id, "Because you watched " + anchor.title, "recommendation",
                catalog.similarTo(anchor, ranked.filterNot { it.watched || it.id in activity }))
        }
        val cutoff = System.currentTimeMillis() - 90L * 86_400_000L
        rail("rediscover", "Watch again", "recommendation", ranked.filter {
            it.watched && (activity[it.id]?.updated ?: Long.MAX_VALUE) < cutoff
        }.sortedBy { activity[it.id]?.updated })
        val collections = movies.groupBy { catalog.cinema(it.id).collection }.filter { it.key.isNotBlank() && it.value.size >= 2 }
        collections.entries.sortedByDescending { it.value.size }.take(3).forEachIndexed { i, entry ->
            rail("collection-$i", entry.key, "movie", entry.value.sortedBy { it.year })
        }
        rail("picks", if (profile.favoriteGenres.isEmpty() && affinity.isEmpty()) "Movie night" else "Picks for " + profile.profileName,
            "movie", movies.filterNot { it.id in saved || it.positionMs > 0 || it in featured })
        rail("recent", "Recently added movies", "movie", movies.sortedByDescending { it.addedAt })
        rail("series", "TV shows", "show", ranked.filter { it.kind == "show" })
        rail("uhd", "In 4K", "movie", movies.filter { it.badge.startsWith("4K") })
        val bySize = movies.flatMap { it.genres }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
        for (genre in (profile.favoriteGenres + bySize.map { it.key }).distinct()) {
            if (rails.count { it.id.startsWith("genre-") } >= 6) break
            val pool = movies.filter { genre in it.genres && it.id !in used }
            if (pool.size >= 5 || genre in profile.favoriteGenres) rail("genre-" + genre.lowercase(), genre, "movie", pool)
        }
        return PreviewBrowse(profile.profileName, featured, rails, myList, resume, profile.genres,
            titles.values.sortedBy { it.title.lowercase() }, profile, nextUp, dismissed.filter { it in titles }, revision)
    }
}
