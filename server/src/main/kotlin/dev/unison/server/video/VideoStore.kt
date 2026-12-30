package dev.unison.server.video

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Unison-owned video state in its own SQLite database (`data/video.db`, WAL mode) so heavy video
 * lookups and playback heartbeats never contend with `catalog.db`.
 */
class VideoStore(val dbFile: File, private val clock: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val connection: Connection = run {
        dbFile.parentFile?.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").apply {
            createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA synchronous=NORMAL")
                st.execute("PRAGMA busy_timeout=5000")
                st.execute("PRAGMA foreign_keys=ON")
            }
            initSchema(this)
        }
    }

    private fun initSchema(c: Connection) = c.createStatement().use { st ->
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_identities (
                canonical_id   TEXT PRIMARY KEY,
                kind           TEXT NOT NULL,
                show_canonical TEXT,
                season_num     INTEGER,
                episode_num    INTEGER,
                tmdb_id        TEXT,
                tvdb_id        TEXT,
                imdb_id        TEXT,
                plex_key       TEXT,
                title          TEXT NOT NULL,
                subtitle       TEXT NOT NULL DEFAULT '',
                badge          TEXT NOT NULL DEFAULT '',
                artwork        TEXT,
                duration_ms    INTEGER NOT NULL DEFAULT 0,
                updated_ms     INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        st.execute("CREATE INDEX IF NOT EXISTS idx_vid_plex ON video_identities(plex_key)")
        st.execute("CREATE INDEX IF NOT EXISTS idx_vid_show ON video_identities(show_canonical, season_num, episode_num)")
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_progress (
                user_id        INTEGER NOT NULL,
                canonical_id   TEXT NOT NULL,
                device_id      TEXT NOT NULL,
                device_name    TEXT NOT NULL,
                position_ms    INTEGER NOT NULL,
                duration_ms    INTEGER NOT NULL,
                finished       INTEGER NOT NULL DEFAULT 0,
                updated_ms     INTEGER NOT NULL,
                PRIMARY KEY (user_id, canonical_id, device_id)
            )
            """.trimIndent(),
        )
        st.execute("CREATE INDEX IF NOT EXISTS idx_vprog_user ON video_progress(user_id, updated_ms DESC)")
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_watched (
                user_id        INTEGER NOT NULL,
                canonical_id   TEXT NOT NULL,
                watched        INTEGER NOT NULL,
                updated_ms     INTEGER NOT NULL,
                PRIMARY KEY (user_id, canonical_id)
            )
            """.trimIndent(),
        )
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_track_prefs (
                user_id        INTEGER NOT NULL,
                scope_id       TEXT NOT NULL,
                audio_lang     TEXT,
                audio_stream   TEXT,
                sub_lang       TEXT,
                sub_stream     TEXT,
                version_id     TEXT,
                speed          REAL NOT NULL DEFAULT 1.0,
                updated_ms     INTEGER NOT NULL,
                PRIMARY KEY (user_id, scope_id)
            )
            """.trimIndent(),
        )
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_sessions (
                id             INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id        INTEGER NOT NULL,
                canonical_id   TEXT NOT NULL,
                show_canonical TEXT,
                kind           TEXT NOT NULL,
                started_ms     INTEGER NOT NULL,
                ended_ms       INTEGER NOT NULL,
                watched_ms     INTEGER NOT NULL,
                finished       INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        st.execute("CREATE INDEX IF NOT EXISTS idx_vsess_user ON video_sessions(user_id, started_ms)")
        st.execute(
            """
            CREATE TABLE IF NOT EXISTS video_user_prefs (
                user_id         INTEGER PRIMARY KEY,
                spoiler_blur    INTEGER NOT NULL DEFAULT 1,
                auto_skip_intro INTEGER NOT NULL DEFAULT 0,
                auto_next_ep    INTEGER NOT NULL DEFAULT 1,
                sub_style_json  TEXT NOT NULL DEFAULT '',
                home_rows_json  TEXT NOT NULL DEFAULT '[]'
            )
            """.trimIndent(),
        )
    }

    data class IdentityRecord(
        val canonicalId: String,
        val kind: String,
        val showCanonical: String? = null,
        val seasonNum: Int? = null,
        val episodeNum: Int? = null,
        val externalIds: VideoExternalIds = VideoExternalIds(),
        val plexKey: String? = null,
        val title: String,
        val subtitle: String = "",
        val badge: String = "",
        val artwork: String? = null,
        val durationMs: Long = 0,
    )

    sealed class SaveOutcome {
        data class Saved(val place: VideoPlace, val prior: VideoPlace = VideoPlace()) : SaveOutcome()
        data class Conflict(val newer: VideoPlace) : SaveOutcome()
    }

    private fun <T> transaction(block: () -> T): T {
        if (!connection.autoCommit) return block()
        connection.autoCommit = false
        try {
            val r = block()
            connection.commit()
            return r
        } catch (e: Throwable) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    private fun maxUpdated(userId: Long, canonicalId: String): Long {
        val progMax = connection.prepareStatement("SELECT COALESCE(MAX(updated_ms), 0) FROM video_progress WHERE user_id = ? AND canonical_id = ?").use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        val watchMax = watchedState(userId, canonicalId)?.second ?: 0L
        return maxOf(progMax, watchMax)
    }

    private fun nextStamp(userId: Long, canonicalId: String): Long {
        val prevMax = maxUpdated(userId, canonicalId)
        val nextMin = if (prevMax < Long.MAX_VALUE) prevMax + 1L else Long.MAX_VALUE
        return maxOf(clock(), nextMin)
    }

    private fun writeWatched(userId: Long, canonicalId: String, watched: Boolean, stamp: Long) {
        connection.prepareStatement(
            """
            INSERT INTO video_watched (user_id, canonical_id, watched, updated_ms)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(user_id, canonical_id) DO UPDATE SET watched = excluded.watched, updated_ms = excluded.updated_ms
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.setInt(3, if (watched) 1 else 0)
            ps.setLong(4, stamp)
            ps.executeUpdate()
        }
    }

    @Synchronized
    fun upsertIdentity(rec: IdentityRecord) {
        val now = clock()
        connection.prepareStatement(
            """
            INSERT INTO video_identities (
                canonical_id, kind, show_canonical, season_num, episode_num,
                tmdb_id, tvdb_id, imdb_id, plex_key, title, subtitle, badge, artwork, duration_ms, updated_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(canonical_id) DO UPDATE SET
                kind = excluded.kind,
                show_canonical = COALESCE(excluded.show_canonical, video_identities.show_canonical),
                season_num = COALESCE(excluded.season_num, video_identities.season_num),
                episode_num = COALESCE(excluded.episode_num, video_identities.episode_num),
                tmdb_id = COALESCE(excluded.tmdb_id, video_identities.tmdb_id),
                tvdb_id = COALESCE(excluded.tvdb_id, video_identities.tvdb_id),
                imdb_id = COALESCE(excluded.imdb_id, video_identities.imdb_id),
                plex_key = COALESCE(excluded.plex_key, video_identities.plex_key),
                title = excluded.title,
                subtitle = CASE WHEN excluded.subtitle != '' THEN excluded.subtitle ELSE video_identities.subtitle END,
                badge = CASE WHEN excluded.badge != '' THEN excluded.badge ELSE video_identities.badge END,
                artwork = COALESCE(excluded.artwork, video_identities.artwork),
                duration_ms = CASE WHEN excluded.duration_ms > 0 THEN excluded.duration_ms ELSE video_identities.duration_ms END,
                updated_ms = excluded.updated_ms
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, rec.canonicalId)
            ps.setString(2, rec.kind)
            if (rec.showCanonical != null) ps.setString(3, rec.showCanonical) else ps.setNull(3, java.sql.Types.VARCHAR)
            if (rec.seasonNum != null) ps.setInt(4, rec.seasonNum) else ps.setNull(4, java.sql.Types.INTEGER)
            if (rec.episodeNum != null) ps.setInt(5, rec.episodeNum) else ps.setNull(5, java.sql.Types.INTEGER)
            if (rec.externalIds.tmdb != null) ps.setString(6, rec.externalIds.tmdb) else ps.setNull(6, java.sql.Types.VARCHAR)
            if (rec.externalIds.tvdb != null) ps.setString(7, rec.externalIds.tvdb) else ps.setNull(7, java.sql.Types.VARCHAR)
            if (rec.externalIds.imdb != null) ps.setString(8, rec.externalIds.imdb) else ps.setNull(8, java.sql.Types.VARCHAR)
            if (rec.plexKey != null) ps.setString(9, rec.plexKey) else ps.setNull(9, java.sql.Types.VARCHAR)
            ps.setString(10, rec.title)
            ps.setString(11, rec.subtitle)
            ps.setString(12, rec.badge)
            if (rec.artwork != null) ps.setString(13, rec.artwork) else ps.setNull(13, java.sql.Types.VARCHAR)
            ps.setLong(14, rec.durationMs)
            ps.setLong(15, now)
            ps.executeUpdate()
        }
    }

    @Synchronized
    fun backendKeyFor(canonicalId: String): String? =
        connection.prepareStatement("SELECT plex_key FROM video_identities WHERE canonical_id = ?").use { ps ->
            ps.setString(1, canonicalId)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    @Synchronized
    fun canonicalForPlexKey(plexKey: String): String? =
        connection.prepareStatement("SELECT canonical_id FROM video_identities WHERE plex_key = ?").use { ps ->
            ps.setString(1, plexKey)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    @Synchronized
    fun identity(canonicalId: String): IdentityRecord? =
        connection.prepareStatement(
            "SELECT canonical_id, kind, show_canonical, season_num, episode_num, tmdb_id, tvdb_id, imdb_id, plex_key, title, subtitle, badge, artwork, duration_ms FROM video_identities WHERE canonical_id = ?",
        ).use { ps ->
            ps.setString(1, canonicalId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else IdentityRecord(
                    canonicalId = rs.getString(1),
                    kind = rs.getString(2),
                    showCanonical = rs.getString(3),
                    seasonNum = rs.getObject(4)?.let { (it as Number).toInt() },
                    episodeNum = rs.getObject(5)?.let { (it as Number).toInt() },
                    externalIds = VideoExternalIds(rs.getString(6), rs.getString(7), rs.getString(8)),
                    plexKey = rs.getString(9),
                    title = rs.getString(10),
                    subtitle = rs.getString(11),
                    badge = rs.getString(12),
                    artwork = rs.getString(13),
                    durationMs = rs.getLong(14),
                )
            }
        }

    @Synchronized
    fun latestPlace(userId: Long, canonicalId: String): VideoPlace {
        val watchedOverride = watchedState(userId, canonicalId)
        val row = connection.prepareStatement(
            """
            SELECT position_ms, duration_ms, finished, device_id, device_name, updated_ms
            FROM video_progress
            WHERE user_id = ? AND canonical_id = ?
            ORDER BY updated_ms DESC LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else VideoPlace(
                    positionMs = rs.getLong(1),
                    durationMs = rs.getLong(2),
                    finished = rs.getInt(3) != 0,
                    watched = rs.getInt(3) != 0,
                    device = rs.getString(4),
                    deviceName = rs.getString(5),
                    updated = rs.getLong(6),
                )
            }
        }
        if (row == null) {
            return if (watchedOverride != null) VideoPlace(finished = watchedOverride.first, watched = watchedOverride.first, updated = watchedOverride.second)
            else VideoPlace()
        }
        val watched = when {
            watchedOverride != null && watchedOverride.second >= row.updated -> watchedOverride.first
            else -> row.finished
        }
        return row.copy(watched = watched, finished = watched)
    }

    @Synchronized
    fun placesForUser(userId: Long, canonicalIds: Collection<String>): Map<String, VideoPlace> {
        val unique = canonicalIds.distinct()
        if (unique.isEmpty()) return emptyMap()
        val result = HashMap<String, VideoPlace>(unique.size)
        for (chunk in unique.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            connection.prepareStatement(
                """
                SELECT 1 AS has_progress, p.canonical_id, p.position_ms, p.duration_ms, p.finished,
                       p.device_id, p.device_name, p.updated_ms, w.watched, w.updated_ms
                FROM (
                    SELECT canonical_id, position_ms, duration_ms, finished, device_id, device_name, updated_ms,
                           ROW_NUMBER() OVER (PARTITION BY canonical_id ORDER BY updated_ms DESC) AS rn
                    FROM video_progress
                    WHERE user_id = ? AND canonical_id IN ($placeholders)
                ) p
                LEFT JOIN video_watched w ON w.user_id = ? AND w.canonical_id = p.canonical_id
                WHERE p.rn = 1
                UNION ALL
                SELECT 0 AS has_progress, w.canonical_id, 0, 0, 0, '', '', 0, w.watched, w.updated_ms
                FROM video_watched w
                WHERE w.user_id = ? AND w.canonical_id IN ($placeholders)
                  AND NOT EXISTS (
                      SELECT 1 FROM video_progress p
                      WHERE p.user_id = w.user_id AND p.canonical_id = w.canonical_id
                  )
                """.trimIndent(),
            ).use { ps ->
                var idx = 1
                ps.setLong(idx++, userId)
                for (id in chunk) ps.setString(idx++, id)
                ps.setLong(idx++, userId)
                ps.setLong(idx++, userId)
                for (id in chunk) ps.setString(idx++, id)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val hasProgress = rs.getInt(1) != 0
                        val cid = rs.getString(2)
                        val hasWatched = rs.getObject(9) != null
                        val wState = if (hasWatched) rs.getInt(9) != 0 else false
                        val wUpdated = if (hasWatched) rs.getLong(10) else 0L
                        if (!hasProgress) {
                            result[cid] = VideoPlace(finished = wState, watched = wState, updated = wUpdated)
                        } else {
                            val pFinished = rs.getInt(5) != 0
                            val pUpdated = rs.getLong(8)
                            val isWatched = if (hasWatched && wUpdated >= pUpdated) wState else pFinished
                            result[cid] = VideoPlace(
                                positionMs = rs.getLong(3),
                                durationMs = rs.getLong(4),
                                finished = isWatched,
                                watched = isWatched,
                                device = rs.getString(6),
                                deviceName = rs.getString(7),
                                updated = pUpdated,
                            )
                        }
                    }
                }
            }
            for (id in chunk) result.putIfAbsent(id, VideoPlace())
        }
        return result
    }

    @Synchronized
    fun latestElsewhere(userId: Long, canonicalId: String, deviceId: String): VideoPlace? {
        val row = connection.prepareStatement(
            """
            SELECT position_ms, duration_ms, finished, device_id, device_name, updated_ms
            FROM video_progress
            WHERE user_id = ? AND canonical_id = ? AND device_id <> ?
            ORDER BY updated_ms DESC LIMIT 1
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.setString(3, deviceId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else VideoPlace(
                    positionMs = rs.getLong(1),
                    durationMs = rs.getLong(2),
                    finished = rs.getInt(3) != 0,
                    watched = rs.getInt(3) != 0,
                    device = rs.getString(4),
                    deviceName = rs.getString(5),
                    updated = rs.getLong(6),
                )
            }
        } ?: return null
        val watchedOverride = watchedState(userId, canonicalId)
        val watched = when {
            watchedOverride != null && watchedOverride.second >= row.updated -> watchedOverride.first
            else -> row.finished
        }
        return row.copy(watched = watched, finished = watched)
    }

    private fun watchedState(userId: Long, canonicalId: String): Pair<Boolean, Long>? =
        connection.prepareStatement("SELECT watched, updated_ms FROM video_watched WHERE user_id = ? AND canonical_id = ?").use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.executeQuery().use { rs -> if (rs.next()) (rs.getInt(1) != 0) to rs.getLong(2) else null }
        }

    /**
     * Saves a device's watch position with Unison's `?base=` optimistic conflict check.
     * Refuses with Conflict when another device saved after `baseMs`.
     */
    @Synchronized
    fun savePosition(
        userId: Long,
        canonicalId: String,
        deviceId: String,
        deviceName: String,
        positionMs: Long,
        durationMs: Long,
        finishedOverride: Boolean? = null,
        creditsStartMs: Long? = null,
        baseMs: Long? = null,
    ): SaveOutcome = transaction {
        val elsewhere = baseMs?.let { b -> latestElsewhere(userId, canonicalId, deviceId)?.takeIf { it.updated > b } }
        if (elsewhere != null) {
            return@transaction SaveOutcome.Conflict(elsewhere)
        }
        val prior = latestPlace(userId, canonicalId)
        val effectiveDuration = if (durationMs > 0) durationMs else prior.durationMs
        val clampedPos = positionMs.coerceAtLeast(0L).let { if (effectiveDuration > 0) it.coerceAtMost(effectiveDuration) else it }
        val autoFinished = effectiveDuration > 0 && (
            clampedPos * 100L >= effectiveDuration * 92L ||
                (creditsStartMs != null && creditsStartMs > 0 && clampedPos >= creditsStartMs)
            )
        val finished = finishedOverride ?: autoFinished
        val stamp = nextStamp(userId, canonicalId)
        connection.prepareStatement(
            """
            INSERT INTO video_progress (user_id, canonical_id, device_id, device_name, position_ms, duration_ms, finished, updated_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id, canonical_id, device_id) DO UPDATE SET
                device_name = excluded.device_name,
                position_ms = excluded.position_ms,
                duration_ms = excluded.duration_ms,
                finished = excluded.finished,
                updated_ms = excluded.updated_ms
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            ps.setString(3, deviceId)
            ps.setString(4, deviceName)
            ps.setLong(5, clampedPos)
            ps.setLong(6, effectiveDuration)
            ps.setInt(7, if (finished) 1 else 0)
            ps.setLong(8, stamp)
            ps.executeUpdate()
        }
        if (finished) {
            writeWatched(userId, canonicalId, true, stamp)
        } else if (watchedState(userId, canonicalId)?.first == true) {
            writeWatched(userId, canonicalId, false, stamp)
        }
        SaveOutcome.Saved(VideoPlace(clampedPos, effectiveDuration, finished, finished, deviceId, deviceName, stamp), prior)
    }

    @Synchronized
    fun setWatched(userId: Long, canonicalId: String, watched: Boolean, clearProgress: Boolean = true): VideoPlace = transaction {
        val stamp = nextStamp(userId, canonicalId)
        writeWatched(userId, canonicalId, watched, stamp)
        if (clearProgress) {
            if (!watched) {
                connection.prepareStatement("DELETE FROM video_progress WHERE user_id = ? AND canonical_id = ?").use { ps ->
                    ps.setLong(1, userId)
                    ps.setString(2, canonicalId)
                    ps.executeUpdate()
                }
            } else {
                connection.prepareStatement("UPDATE video_progress SET finished = 1, updated_ms = ? WHERE user_id = ? AND canonical_id = ?").use { ps ->
                    ps.setLong(1, stamp)
                    ps.setLong(2, userId)
                    ps.setString(3, canonicalId)
                    ps.executeUpdate()
                }
            }
        }
        latestPlace(userId, canonicalId)
    }

    /**
     * Returns up to two matched Continue cards for Watch Home:
     * the newest unfinished Movie and the newest unfinished TV episode.
     */
    @Synchronized
    fun continueCards(userId: Long): VideoContinueAnswer {
        var movieCard: VideoContinueCard? = null
        var tvCard: VideoContinueCard? = null
        val sql = """
            SELECT p.canonical_id, p.position_ms, p.duration_ms, p.finished, MAX(p.updated_ms) AS latest,
                   i.kind, i.show_canonical, i.title, i.subtitle, i.badge, i.artwork
            FROM video_progress p
            JOIN video_identities i ON i.canonical_id = p.canonical_id
            WHERE p.user_id = ? AND p.position_ms > 0
            GROUP BY p.canonical_id
            ORDER BY latest DESC
            LIMIT 40
        """.trimIndent()
        connection.prepareStatement(sql).use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { rs ->
                while (rs.next() && (movieCard == null || tvCard == null)) {
                    val cid = rs.getString(1)
                    val place = latestPlace(userId, cid)
                    if (place.watched || place.finished || place.positionMs <= 0L) continue
                    val kind = rs.getString(6)
                    val dur = place.durationMs.coerceAtLeast(rs.getLong(3))
                    val pct = VideoHelpers.percent(place.positionMs, dur, false)
                    val rem = (dur - place.positionMs).coerceAtLeast(0L)
                    if (kind == "movie" && movieCard == null) {
                        movieCard = VideoContinueCard(
                            kind = "movie",
                            id = cid,
                            title = rs.getString(8),
                            subtitle = rs.getString(9),
                            badge = rs.getString(10),
                            artwork = rs.getString(11),
                            positionMs = place.positionMs,
                            durationMs = dur,
                            percent = pct,
                            remainingMs = rem,
                            updated = place.updated,
                        )
                    } else if (kind == "episode" && tvCard == null) {
                        tvCard = VideoContinueCard(
                            kind = "tv",
                            id = cid,
                            showId = rs.getString(7),
                            title = rs.getString(8),
                            subtitle = rs.getString(9),
                            badge = rs.getString(10),
                            artwork = rs.getString(11),
                            positionMs = place.positionMs,
                            durationMs = dur,
                            percent = pct,
                            remainingMs = rem,
                            updated = place.updated,
                        )
                    }
                }
            }
        }
        return VideoContinueAnswer(tv = tvCard, movie = movieCard)
    }

    @Synchronized
    fun recordSession(
        userId: Long,
        canonicalId: String,
        showCanonical: String?,
        kind: String,
        startedMs: Long,
        endedMs: Long,
        watchedMs: Long,
        finished: Boolean = false,
    ) {
        val now = clock()
        // Same sanity guard as Stats.kt: ignore sessions over 24h or ending >10 min in the future.
        if (watchedMs < 3_000L || watchedMs > 24L * 3_600_000L || endedMs > now + 10L * 60_000L) return
        connection.prepareStatement(
            """
            INSERT INTO video_sessions (user_id, canonical_id, show_canonical, kind, started_ms, ended_ms, watched_ms, finished)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, canonicalId)
            if (showCanonical != null) ps.setString(3, showCanonical) else ps.setNull(3, java.sql.Types.VARCHAR)
            ps.setString(4, kind)
            ps.setLong(5, startedMs)
            ps.setLong(6, endedMs)
            ps.setLong(7, watchedMs)
            ps.setInt(8, if (finished) 1 else 0)
            ps.executeUpdate()
        }
    }

    @Synchronized
    fun weeklyWatchStats(userId: Long, zone: ZoneId): VideoWeeklyStats {
        val startOfWeek = LocalDate.now(zone).minusDays(6).atStartOfDay(zone).toInstant().toEpochMilli()
        var watchMs = 0L
        val finishedEpisodes = HashSet<String>()
        val finishedMovies = HashSet<String>()
        connection.prepareStatement(
            "SELECT canonical_id, kind, watched_ms, finished FROM video_sessions WHERE user_id = ? AND ended_ms >= ?",
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setLong(2, startOfWeek)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    watchMs += rs.getLong(3)
                    if (rs.getInt(4) != 0) {
                        if (rs.getString(2) == "movie") finishedMovies.add(rs.getString(1))
                        else finishedEpisodes.add(rs.getString(1))
                    }
                }
            }
        }
        return VideoWeeklyStats(watchMs, finishedEpisodes.size, finishedMovies.size)
    }

    @Synchronized
    fun watchStatsReport(userId: Long, zone: ZoneId): VideoStatsReport {
        val weekly = weeklyWatchStats(userId, zone)
        var totalWatchMs = 0L
        val days = HashSet<LocalDate>()
        data class Acc(val id: String, val kind: String, var title: String, var ms: Long, val eps: HashSet<String>)
        val byKey = HashMap<String, Acc>()

        connection.prepareStatement(
            """
            SELECT s.canonical_id, s.show_canonical, s.kind, s.ended_ms, s.watched_ms, COALESCE(i.title, s.canonical_id)
            FROM video_sessions s
            LEFT JOIN video_identities i ON i.canonical_id = s.canonical_id
            WHERE s.user_id = ?
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val cid = rs.getString(1)
                    val showCid = rs.getString(2)
                    val kind = rs.getString(3)
                    val ended = rs.getLong(4)
                    val wms = rs.getLong(5)
                    val title = rs.getString(6)
                    totalWatchMs += wms
                    days.add(Instant.ofEpochMilli(ended).atZone(zone).toLocalDate())
                    val groupId = if (kind == "episode" && !showCid.isNullOrBlank()) showCid else cid
                    val groupKind = if (kind == "episode") "show" else "movie"
                    val acc = byKey.getOrPut(groupId) { Acc(groupId, groupKind, title, 0L, HashSet()) }
                    acc.ms += wms
                    if (kind == "episode") acc.eps.add(cid)
                }
            }
        }

        var moviesFinished = 0
        var episodesFinished = 0
        connection.prepareStatement(
            """
            SELECT COALESCE(i.kind, 'movie'), COUNT(*)
            FROM video_watched w
            LEFT JOIN video_identities i ON i.canonical_id = w.canonical_id
            WHERE w.user_id = ? AND w.watched = 1
            GROUP BY COALESCE(i.kind, 'movie')
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (rs.getString(1) == "episode") episodesFinished = rs.getInt(2)
                    else moviesFinished += rs.getInt(2)
                }
            }
        }

        val top = byKey.values
            .sortedByDescending { it.ms }
            .take(10)
            .map { VideoTopTitle(it.id, it.kind, it.title, it.ms, it.eps.size) }

        return VideoStatsReport(
            totalWatchMs = totalWatchMs,
            weekWatchMs = weekly.watchMs,
            moviesFinished = moviesFinished,
            episodesFinished = episodesFinished,
            activeDays = days.size,
            topTitles = top,
        )
    }

    @Synchronized
    fun userPrefs(userId: Long): VideoUserPrefs =
        connection.prepareStatement("SELECT spoiler_blur, auto_skip_intro, auto_next_ep, sub_style_json, home_rows_json FROM video_user_prefs WHERE user_id = ?").use { ps ->
            ps.setLong(1, userId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) VideoUserPrefs() else VideoUserPrefs(
                    spoilerBlur = rs.getInt(1) != 0,
                    autoSkipIntro = rs.getInt(2) != 0,
                    autoNextEpisode = rs.getInt(3) != 0,
                    subStyleJson = rs.getString(4),
                    homeRows = runCatching { json.decodeFromString<List<String>>(rs.getString(5)) }.getOrDefault(emptyList()),
                )
            }
        }

    @Synchronized
    fun saveUserPrefs(userId: Long, prefs: VideoUserPrefs): VideoUserPrefs {
        connection.prepareStatement(
            """
            INSERT INTO video_user_prefs (user_id, spoiler_blur, auto_skip_intro, auto_next_ep, sub_style_json, home_rows_json)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id) DO UPDATE SET
                spoiler_blur = excluded.spoiler_blur,
                auto_skip_intro = excluded.auto_skip_intro,
                auto_next_ep = excluded.auto_next_ep,
                sub_style_json = excluded.sub_style_json,
                home_rows_json = excluded.home_rows_json
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setInt(2, if (prefs.spoilerBlur) 1 else 0)
            ps.setInt(3, if (prefs.autoSkipIntro) 1 else 0)
            ps.setInt(4, if (prefs.autoNextEpisode) 1 else 0)
            ps.setString(5, prefs.subStyleJson)
            ps.setString(6, json.encodeToString(prefs.homeRows))
            ps.executeUpdate()
        }
        return prefs
    }

    @Synchronized
    fun trackPrefs(userId: Long, scopeId: String): VideoTrackPrefs? =
        connection.prepareStatement("SELECT audio_lang, audio_stream, sub_lang, sub_stream, version_id, speed FROM video_track_prefs WHERE user_id = ? AND scope_id = ?").use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, scopeId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else VideoTrackPrefs(
                    scopeId = scopeId,
                    audioLang = rs.getString(1),
                    audioStream = rs.getString(2),
                    subLang = rs.getString(3),
                    subStream = rs.getString(4),
                    versionId = rs.getString(5),
                    speed = rs.getFloat(6).coerceIn(0.5f, 3.0f),
                )
            }
        }

    @Synchronized
    fun saveTrackPrefs(userId: Long, prefs: VideoTrackPrefs): VideoTrackPrefs {
        val clamped = prefs.copy(speed = prefs.speed.coerceIn(0.5f, 3.0f))
        val now = clock()
        connection.prepareStatement(
            """
            INSERT INTO video_track_prefs (user_id, scope_id, audio_lang, audio_stream, sub_lang, sub_stream, version_id, speed, updated_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id, scope_id) DO UPDATE SET
                audio_lang = excluded.audio_lang,
                audio_stream = excluded.audio_stream,
                sub_lang = excluded.sub_lang,
                sub_stream = excluded.sub_stream,
                version_id = excluded.version_id,
                speed = excluded.speed,
                updated_ms = excluded.updated_ms
            """.trimIndent(),
        ).use { ps ->
            ps.setLong(1, userId)
            ps.setString(2, clamped.scopeId)
            ps.setString(3, clamped.audioLang)
            ps.setString(4, clamped.audioStream)
            ps.setString(5, clamped.subLang)
            ps.setString(6, clamped.subStream)
            ps.setString(7, clamped.versionId)
            ps.setFloat(8, clamped.speed)
            ps.setLong(9, now)
            ps.executeUpdate()
        }
        return clamped
    }

    @Synchronized
    internal fun clearViewingHistory(profile: Long) {
        connection.autoCommit = false
        try {
            for (table in listOf("video_progress", "video_watched", "video_sessions")) {
                connection.prepareStatement("DELETE FROM $table WHERE user_id=?").use {
                    it.setLong(1,profile)
                    it.executeUpdate()
                }
            }
            connection.commit()
        } catch (e: Exception) {
            connection.rollback()
            throw e
        } finally { connection.autoCommit = true }
    }

    @Synchronized
    fun resetUser(userId: Long) {
        if (connection.createStatement().use { st ->
                st.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='preview_profiles'").use { it.next() }
            }) {
            for (table in listOf("preview_profiles", "preview_my_list", "preview_dismissed")) {
                connection.prepareStatement("DELETE FROM $table WHERE user_id = ?").use {
                    it.setLong(1, userId)
                    it.executeUpdate()
                }
            }
        }
        for (table in listOf("video_progress", "video_watched", "video_track_prefs", "video_sessions", "video_user_prefs")) {
            connection.prepareStatement("DELETE FROM $table WHERE user_id = ?").use { ps ->
                ps.setLong(1, userId)
                ps.executeUpdate()
            }
        }
    }

    @Synchronized
    fun backup(dir: File): File {
        dir.mkdirs()
        val stamp = LocalDate.ofInstant(Instant.ofEpochMilli(clock()), ZoneId.systemDefault())
        val out = File(dir, "video-$stamp.db")
        val tmp = File.createTempFile("video-$stamp-", ".db.tmp", dir)
        try {
            tmp.delete()
            connection.createStatement().use { st -> st.execute("VACUUM INTO '${tmp.absolutePath.replace("'", "''")}'") }
            java.sql.DriverManager.getConnection("jdbc:sqlite:${tmp.absolutePath}").use { check ->
                check.createStatement().use { st ->
                    val ok = st.executeQuery("PRAGMA integrity_check").use { rs -> rs.next() && rs.getString(1) == "ok" }
                    check(ok) { "Video backup failed integrity check" }
                }
            }
            try {
                java.nio.file.Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        dir.listFiles { f -> f.isFile && f.name.startsWith("video-") && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name }
            ?.drop(7)
            ?.forEach { it.delete() }
        return out
    }

    override fun close() = connection.close()
}
