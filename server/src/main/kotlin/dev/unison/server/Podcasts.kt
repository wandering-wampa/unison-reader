package dev.unison.server

import dev.homescreenreader.Figures
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.Serializable

data class PodcastShow(
    val id: String,
    val title: String,
    val author: String,
    val description: String,
    val genres: List<String>,
    val dir: String,
    val coverPath: String?,
    val lookupChecked: Long,
    val sortOrder: String,
    val updated: Long,
    val missingSince: Long? = null,
)

data class PodcastEpisode(
    val id: String,
    val showId: String,
    val season: String,
    val seasonNum: Int,
    val epNum: Double?,
    val title: String,
    val description: String,
    val published: String,
    val path: String,
    val stamp: Long,
    val size: Long,
    val duration: Long,
    val sortIndex: Int,
    val updated: Long,
    val missingSince: Long? = null,
)

@Serializable
data class PodcastPlace(
    val position: Long,
    val finished: Boolean,
    val updated: Long,
    val by: String = "",
)

@Serializable
data class PodcastContinueItem(
    val showId: String,
    val showTitle: String,
    val showAuthor: String,
    val episodeId: String,
    val episodeTitle: String,
    val season: String,
    val position: Long,
    val duration: Long,
    val percent: Int,
    val upNext: Boolean,
    val hasCover: Boolean,
    val updated: Long,
)

/**
 * The podcasts tables inside `catalog.db`, created only when `UNISON_PODCASTS` is configured.
 * Shows and episodes live apart from works so book scans never hide podcasts and each episode keeps
 * its own per-user, per-device progress and played state.
 */
class Podcasts(private val db: Connection) {
    init {
        synchronized(db) {
            db.createStatement().use { s ->
                s.execute(
                    """
                    CREATE TABLE IF NOT EXISTS podcast_shows (
                        id TEXT PRIMARY KEY,
                        title TEXT NOT NULL,
                        author TEXT NOT NULL DEFAULT '',
                        description TEXT NOT NULL DEFAULT '',
                        genres TEXT NOT NULL DEFAULT '',
                        dir TEXT NOT NULL,
                        cover_path TEXT,
                        lookup_checked INTEGER NOT NULL DEFAULT 0,
                        sort_order TEXT NOT NULL DEFAULT 'asc',
                        updated INTEGER NOT NULL,
                        missing_since INTEGER
                    )
                    """.trimIndent(),
                )
                s.execute(
                    """
                    CREATE TABLE IF NOT EXISTS podcast_episodes (
                        id TEXT PRIMARY KEY,
                        show_id TEXT NOT NULL,
                        season TEXT NOT NULL DEFAULT '',
                        season_num INTEGER NOT NULL DEFAULT 0,
                        ep_num REAL,
                        title TEXT NOT NULL,
                        description TEXT NOT NULL DEFAULT '',
                        published TEXT NOT NULL DEFAULT '',
                        path TEXT NOT NULL,
                        stamp INTEGER NOT NULL,
                        size INTEGER NOT NULL DEFAULT 0,
                        duration INTEGER NOT NULL DEFAULT 0,
                        sort_index INTEGER NOT NULL DEFAULT 0,
                        updated INTEGER NOT NULL,
                        missing_since INTEGER
                    )
                    """.trimIndent(),
                )
                s.execute("CREATE INDEX IF NOT EXISTS podcast_episodes_show ON podcast_episodes (show_id, sort_index)")
                s.execute(
                    """
                    CREATE TABLE IF NOT EXISTS podcast_progress (
                        user INTEGER NOT NULL,
                        episode TEXT NOT NULL,
                        device TEXT NOT NULL,
                        position INTEGER NOT NULL DEFAULT 0,
                        finished INTEGER NOT NULL DEFAULT 0,
                        device_name TEXT NOT NULL DEFAULT '',
                        updated INTEGER NOT NULL,
                        PRIMARY KEY (user, episode, device)
                    )
                    """.trimIndent(),
                )
                s.execute("CREATE INDEX IF NOT EXISTS podcast_progress_user ON podcast_progress (user, updated)")
            }
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, read: (ResultSet) -> T): List<T> = synchronized(db) {
        db.prepareStatement(sql).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeQuery().use { r -> buildList { while (r.next()) add(read(r)) } }
        }
    }

    private fun exec(sql: String, vararg args: Any?): Int = synchronized(db) {
        db.prepareStatement(sql).use { p ->
            args.forEachIndexed { i, a -> p.setObject(i + 1, a) }
            p.executeUpdate()
        }
    }

    private fun <T> transaction(block: () -> T): T = synchronized(db) {
        if (!db.autoCommit) return@synchronized block()
        db.autoCommit = false
        try {
            val r = block()
            db.commit()
            r
        } catch (e: Throwable) {
            runCatching { db.rollback() }
            throw e
        } finally {
            db.autoCommit = true
        }
    }

    private fun readShow(r: ResultSet) = PodcastShow(
        id = r.getString(1),
        title = r.getString(2),
        author = r.getString(3),
        description = r.getString(4),
        genres = r.getString(5).split(SEP).filter { it.isNotBlank() },
        dir = r.getString(6),
        coverPath = r.getString(7),
        lookupChecked = r.getLong(8),
        sortOrder = r.getString(9).ifBlank { "asc" },
        updated = r.getLong(10),
        missingSince = r.getObject(11)?.let { (it as Number).toLong() },
    )

    private fun readEpisode(r: ResultSet) = PodcastEpisode(
        id = r.getString(1),
        showId = r.getString(2),
        season = r.getString(3),
        seasonNum = r.getInt(4),
        epNum = r.getObject(5)?.let { (it as Number).toDouble() },
        title = r.getString(6),
        description = r.getString(7),
        published = r.getString(8),
        path = r.getString(9),
        stamp = r.getLong(10),
        size = r.getLong(11),
        duration = r.getLong(12),
        sortIndex = r.getInt(13),
        updated = r.getLong(14),
        missingSince = r.getObject(15)?.let { (it as Number).toLong() },
    )

    fun presentEpisodeCount(): Int =
        query("SELECT COUNT(*) FROM podcast_episodes WHERE missing_since IS NULL") { it.getInt(1) }.first()

    fun allShowsIncludingMissing(): List<PodcastShow> =
        query("SELECT id, title, author, description, genres, dir, cover_path, lookup_checked, sort_order, updated, missing_since FROM podcast_shows") { readShow(it) }

    fun visibleShows(): List<PodcastShow> =
        query(
            """
            SELECT s.id, s.title, s.author, s.description, s.genres, s.dir, s.cover_path, s.lookup_checked, s.sort_order, s.updated, s.missing_since
            FROM podcast_shows s
            WHERE s.missing_since IS NULL AND EXISTS (SELECT 1 FROM podcast_episodes e WHERE e.show_id = s.id AND e.missing_since IS NULL)
            ORDER BY LOWER(s.title)
            """.trimIndent(),
        ) { readShow(it) }

    fun show(id: String): PodcastShow? =
        query("SELECT id, title, author, description, genres, dir, cover_path, lookup_checked, sort_order, updated, missing_since FROM podcast_shows WHERE id = ?", id) { readShow(it) }.firstOrNull()

    fun putShow(show: PodcastShow) {
        exec(
            """
            INSERT INTO podcast_shows (id, title, author, description, genres, dir, cover_path, lookup_checked, sort_order, updated, missing_since)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
            ON CONFLICT(id) DO UPDATE SET
                title = excluded.title,
                author = excluded.author,
                description = excluded.description,
                genres = excluded.genres,
                dir = excluded.dir,
                cover_path = excluded.cover_path,
                lookup_checked = excluded.lookup_checked,
                updated = excluded.updated,
                missing_since = NULL
            """.trimIndent(),
            show.id, show.title, show.author, show.description, show.genres.joinToString(SEP),
            show.dir, show.coverPath, show.lookupChecked, show.sortOrder, show.updated,
        )
    }

    fun setSortOrder(showId: String, sortOrder: String, now: Long) {
        exec("UPDATE podcast_shows SET sort_order = ?, updated = ? WHERE id = ?", sortOrder, now, showId)
    }

    fun markShowMissing(id: String, since: Long) {
        exec("UPDATE podcast_shows SET missing_since = ? WHERE id = ? AND missing_since IS NULL", since, id)
    }

    fun removeShow(id: String) {
        synchronized(db) {
            exec("DELETE FROM podcast_progress WHERE episode IN (SELECT id FROM podcast_episodes WHERE show_id = ?)", id)
            exec("DELETE FROM podcast_episodes WHERE show_id = ?", id)
            exec("DELETE FROM podcast_shows WHERE id = ?", id)
        }
    }

    fun allEpisodesIncludingMissing(): List<PodcastEpisode> =
        query("SELECT id, show_id, season, season_num, ep_num, title, description, published, path, stamp, size, duration, sort_index, updated, missing_since FROM podcast_episodes") { readEpisode(it) }

    fun episodes(showId: String): List<PodcastEpisode> =
        query(
            "SELECT id, show_id, season, season_num, ep_num, title, description, published, path, stamp, size, duration, sort_index, updated, missing_since FROM podcast_episodes WHERE show_id = ? AND missing_since IS NULL ORDER BY sort_index, LOWER(title)",
            showId,
        ) { readEpisode(it) }

    fun episodesByShow(): Map<String, List<PodcastEpisode>> =
        query("SELECT id, show_id, season, season_num, ep_num, title, description, published, path, stamp, size, duration, sort_index, updated, missing_since FROM podcast_episodes WHERE missing_since IS NULL ORDER BY sort_index, LOWER(title)") { readEpisode(it) }
            .groupBy { it.showId }

    fun episode(id: String): PodcastEpisode? =
        query("SELECT id, show_id, season, season_num, ep_num, title, description, published, path, stamp, size, duration, sort_index, updated, missing_since FROM podcast_episodes WHERE id = ?", id) { readEpisode(it) }.firstOrNull()

    fun putEpisode(ep: PodcastEpisode) {
        exec(
            """
            INSERT INTO podcast_episodes (id, show_id, season, season_num, ep_num, title, description, published, path, stamp, size, duration, sort_index, updated, missing_since)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)
            ON CONFLICT(id) DO UPDATE SET
                show_id = excluded.show_id,
                season = excluded.season,
                season_num = excluded.season_num,
                ep_num = excluded.ep_num,
                title = excluded.title,
                description = excluded.description,
                published = excluded.published,
                path = excluded.path,
                stamp = excluded.stamp,
                size = excluded.size,
                duration = excluded.duration,
                sort_index = excluded.sort_index,
                updated = excluded.updated,
                missing_since = NULL
            """.trimIndent(),
            ep.id, ep.showId, ep.season, ep.seasonNum, ep.epNum, ep.title, ep.description,
            ep.published, ep.path, ep.stamp, ep.size, ep.duration, ep.sortIndex, ep.updated,
        )
    }

    fun updateEpisodeOrder(id: String, season: String, seasonNum: Int, sortIndex: Int, path: String, size: Long) {
        exec("UPDATE podcast_episodes SET season = ?, season_num = ?, sort_index = ?, path = ?, size = ?, missing_since = NULL WHERE id = ?", season, seasonNum, sortIndex, path, size, id)
    }

    fun markEpisodeMissing(id: String, since: Long) {
        exec("UPDATE podcast_episodes SET missing_since = ? WHERE id = ? AND missing_since IS NULL", since, id)
    }

    fun removeEpisode(id: String) {
        synchronized(db) {
            exec("DELETE FROM podcast_progress WHERE episode = ?", id)
            exec("DELETE FROM podcast_episodes WHERE id = ?", id)
        }
    }

    // ---- Progress per user and device

    /** Latest place per episode for one user across all their devices. */
    fun places(user: Long): Map<String, PodcastPlace> {
        val rows = query(
            "SELECT episode, position, finished, updated, device_name FROM podcast_progress WHERE user = ? ORDER BY updated DESC",
            user,
        ) { Triple(it.getString(1), PodcastPlace(it.getLong(2), it.getInt(3) != 0, it.getLong(4), it.getString(5)), it.getInt(3) != 0) }
        val out = LinkedHashMap<String, PodcastPlace>()
        for ((epId, place, _) in rows) {
            if (epId !in out) out[epId] = place
        }
        return out
    }

    fun place(user: Long, episodeId: String): PodcastPlace? =
        query(
            "SELECT position, finished, updated, device_name FROM podcast_progress WHERE user = ? AND episode = ? ORDER BY updated DESC LIMIT 1",
            user, episodeId,
        ) { PodcastPlace(it.getLong(1), it.getInt(2) != 0, it.getLong(3), it.getString(4)) }.firstOrNull()

    fun latestElsewhere(user: Long, episodeId: String, device: String): PodcastPlace? =
        query(
            "SELECT position, finished, updated, device_name FROM podcast_progress WHERE user = ? AND episode = ? AND device != ? ORDER BY updated DESC LIMIT 1",
            user, episodeId, device,
        ) { PodcastPlace(it.getLong(1), it.getInt(2) != 0, it.getLong(3), it.getString(4)) }.firstOrNull()

    /**
     * Saves an episode position. When `base` is set and another device saved after `base`, refuses with
     * `false` and that newer place (HTTP 409). Reaching within 15 s of the end (or 95%) marks the episode finished.
     */
    fun savePlace(user: Long, ep: PodcastEpisode, device: String, deviceName: String, position: Long, finished: Boolean?, base: Long?, now: Long): Pair<Boolean, PodcastPlace> = transaction {
        if (base != null) {
            val newer = latestElsewhere(user, ep.id, device)?.takeIf { it.updated > base }
            if (newer != null) return@transaction false to newer
        }
        val pos = if (ep.duration > 0) position.coerceIn(0, ep.duration) else position.coerceAtLeast(0)
        val autoDone = ep.duration > 0 && ((ep.duration > FINISH_TAIL_MS * 2 && pos >= ep.duration - FINISH_TAIL_MS) || pos * 100 >= ep.duration * FINISH_PCT)
        val isDone = finished ?: autoDone
        val savedPos = if (isDone && ep.duration > 0) ep.duration else pos
        val prevMax = place(user, ep.id)?.updated ?: 0L
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        val stamp = maxOf(now, nextMin)
        exec(
            """
            INSERT INTO podcast_progress (user, episode, device, position, finished, device_name, updated)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user, episode, device) DO UPDATE SET
                position = excluded.position,
                finished = excluded.finished,
                device_name = excluded.device_name,
                updated = excluded.updated
            """.trimIndent(),
            user, ep.id, device, savedPos, if (isDone) 1 else 0, deviceName, stamp,
        )
        true to PodcastPlace(savedPos, isDone, stamp, deviceName)
    }

    fun markPlayed(user: Long, ep: PodcastEpisode, device: String, deviceName: String, now: Long): PodcastPlace = transaction {
        val prevMax = place(user, ep.id)?.updated ?: 0L
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        val stamp = maxOf(now, nextMin)
        exec("DELETE FROM podcast_progress WHERE user = ? AND episode = ?", user, ep.id)
        exec(
            "INSERT INTO podcast_progress (user, episode, device, position, finished, device_name, updated) VALUES (?, ?, ?, ?, 1, ?, ?)",
            user, ep.id, device, ep.duration, deviceName, stamp,
        )
        PodcastPlace(ep.duration, true, stamp, deviceName)
    }

    fun markUnplayed(user: Long, ep: PodcastEpisode): PodcastPlace {
        exec("DELETE FROM podcast_progress WHERE user = ? AND episode = ?", user, ep.id)
        return PodcastPlace(0, false, 0, "")
    }

    fun clearPlaces(user: Long): Int = exec("DELETE FROM podcast_progress WHERE user = ?", user)

    // ---- Continue (Home Listening card)

    /**
     * What Home may offer for podcasts: the most recently active episode if in progress, or if that episode was
     * finished, the next unplayed episode in canonical podcast order (`sort_index`, crossing seasons naturally).
     */
    fun continueFor(user: Long): PodcastContinueItem? {
        val places = places(user)
        if (places.isEmpty()) return null
        val shows = visibleShows().associateBy { it.id }
        if (shows.isEmpty()) return null
        val byShow = episodesByShow()
        val epById = byShow.values.flatten().associateBy { it.id }
        val orderedActivity = places.entries
            .mapNotNull { (epId, place) ->
                val ep = epById[epId] ?: return@mapNotNull null
                val show = shows[ep.showId] ?: return@mapNotNull null
                if (!place.finished && place.position <= 0L) return@mapNotNull null
                Triple(show, ep, place)
            }
            .sortedByDescending { it.third.updated }
        val seenShows = HashSet<String>()
        for ((show, ep, place) in orderedActivity) {
            if (!seenShows.add(show.id)) continue
            if (!place.finished && place.position > 0L) {
                return PodcastContinueItem(
                    showId = show.id,
                    showTitle = show.title,
                    showAuthor = show.author,
                    episodeId = ep.id,
                    episodeTitle = ep.title,
                    season = ep.season,
                    position = place.position,
                    duration = ep.duration,
                    percent = Figures.percent(place.position, ep.duration),
                    upNext = false,
                    hasCover = !show.coverPath.isNullOrBlank(),
                    updated = place.updated,
                )
            }
            // Last episode in this show was finished: advance to the next unplayed episode in canonical order.
            val list = byShow[show.id].orEmpty()
            val next = list.firstOrNull { cand ->
                cand.sortIndex > ep.sortIndex && places[cand.id]?.finished != true
            }
            if (next != null) {
                val np = places[next.id]
                val pos = if (np != null && !np.finished) np.position else 0L
                return PodcastContinueItem(
                    showId = show.id,
                    showTitle = show.title,
                    showAuthor = show.author,
                    episodeId = next.id,
                    episodeTitle = next.title,
                    season = next.season,
                    position = pos,
                    duration = next.duration,
                    percent = if (pos > 0L) Figures.percent(pos, next.duration) else 0,
                    upNext = pos == 0L,
                    hasCover = !show.coverPath.isNullOrBlank(),
                    updated = maxOf(place.updated, np?.updated ?: 0L),
                )
            }
        }
        return null
    }

    // ---- Stats helpers (mirroring Comics.sessionsWithSeries & seriesTitles)

    /** Rewrites `podcast:<episode>` sessions to `podcast:<show>:<episode>`, dropping unknown or hidden episodes. */
    fun sessionsWithShow(sessions: List<SessionIn>): List<SessionIn> = sessions.mapNotNull { s ->
        if (!s.work.startsWith("podcast:")) return@mapNotNull s
        val parts = s.work.split(':')
        val epId = parts.lastOrNull().orEmpty()
        val ep = episode(epId)?.takeIf { it.missingSince == null } ?: return@mapNotNull null
        s.copy(work = "podcast:${ep.showId}:${ep.id}")
    }

    /** Titles and authors for `podcast:<showId>` keys in Stats and Year in Review. */
    fun showTitles(keys: Set<String>): Map<String, Pair<String, String>> {
        val ids = keys.filter { it.startsWith("podcast:") }.map { it.removePrefix("podcast:") }.filter { it.isNotBlank() }
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<String, Pair<String, String>>()
        for (id in ids) {
            show(id)?.let { out["podcast:$id"] = it.title to it.author }
        }
        return out
    }

    companion object {
        private const val SEP = "\u001f"
        private const val FINISH_TAIL_MS = 15_000L
        private const val FINISH_PCT = 95
    }
}
