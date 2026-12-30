package dev.homescreenreader

import android.content.Context
import java.io.File
import org.json.JSONObject

/**
 * Local cache of the server's podcasts list, show details, cover files and active Continue offer.
 * Cleared on sign-out or account switch via [forget].
 */
class PodcastStore private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("podcasts", Context.MODE_PRIVATE)
    private val lock = Any()

    @Volatile var lastPushAt: Long = 0L

    val enabled: Boolean get() = prefs.getBoolean("enabled", false)

    fun shows(): List<ServerClient.PodcastShowRow> {
        val raw = prefs.getString("shows", null) ?: return emptyList()
        return runCatching { ServerClient.podcastLibrary(raw).shows }.getOrDefault(emptyList())
    }

    fun showDetail(showId: String): ServerClient.PodcastShowDetail? {
        val raw = prefs.getString("show.$showId", null) ?: return null
        return runCatching { ServerClient.podcastShowDetail(raw) }.getOrNull()
    }

    fun continueOffer(): ServerClient.PodcastContinueItem? {
        if (!enabled) return null
        val raw = prefs.getString("continue", null) ?: return null
        return runCatching { ServerClient.podcastContinue(raw) }.getOrNull()
    }

    fun coverFile(showId: String): File = File(context.cacheDir, "podcast-covers/$showId.jpg")

    /** Refreshes the podcast list and Continue offer from the server. True when the cached state changed. */
    fun refresh(client: ServerClient): Boolean {
        val raw = client.podcastsJson() ?: run {
            val was = enabled
            if (was) prefs.edit().putBoolean("enabled", false).remove("shows").remove("continue").apply()
            return was
        }
        val parsed = runCatching { ServerClient.podcastLibrary(raw) }.getOrNull() ?: return false
        var changed = false
        synchronized(lock) {
            if (prefs.getBoolean("enabled", false) != parsed.enabled || prefs.getString("shows", null) != raw) {
                prefs.edit().putBoolean("enabled", parsed.enabled).putString("shows", raw).apply()
                changed = true
            }
        }
        if (parsed.enabled) {
            val cont = runCatching { client.podcastContinueJson() }.getOrNull()
            if (cont != null) {
                synchronized(lock) {
                    if (prefs.getString("continue", null) != cont) {
                        prefs.edit().putString("continue", cont).apply()
                        changed = true
                    }
                }
            }
        } else {
            synchronized(lock) {
                if (prefs.contains("continue")) {
                    prefs.edit().remove("continue").apply()
                    changed = true
                }
            }
        }
        return changed
    }

    fun refreshShow(client: ServerClient, showId: String): ServerClient.PodcastShowDetail {
        val raw = client.podcastShowJson(showId)
        val parsed = ServerClient.podcastShowDetail(raw)
        synchronized(lock) {
            prefs.edit().putString("show.$showId", raw).apply()
        }
        return parsed
    }

    /** Updates cached show detail and Continue offer optimistically after local playback or played toggle. */
    fun noteLocalProgress(
        showId: String,
        showTitle: String,
        showAuthor: String,
        episodeId: String,
        episodeTitle: String,
        season: String,
        position: Long,
        duration: Long,
        finished: Boolean,
        hasCover: Boolean,
        updated: Long = System.currentTimeMillis(),
    ) {
        lastPushAt = updated
        synchronized(lock) {
            // Update cached show JSON if present
            val rawShow = prefs.getString("show.$showId", null)
            if (rawShow != null) {
                runCatching {
                    val obj = JSONObject(rawShow)
                    val eps = obj.optJSONArray("episodes")
                    if (eps != null) {
                        for (i in 0 until eps.length()) {
                            val ep = eps.getJSONObject(i)
                            if (ep.optString("id") == episodeId) {
                                ep.put("position", position).put("finished", finished).put("updated", updated)
                                break
                            }
                        }
                    }
                    prefs.edit().putString("show.$showId", obj.toString()).apply()
                }
            }
            // Update cached continue item for immediate Home screen responsiveness
            val detail = showDetail(showId)
            val nextItem = if (!finished && position > 0L) {
                JSONObject()
                    .put("showId", showId).put("showTitle", showTitle).put("showAuthor", showAuthor)
                    .put("episodeId", episodeId).put("episodeTitle", episodeTitle).put("season", season)
                    .put("position", position).put("duration", duration)
                    .put("percent", Figures.percent(position, duration))
                    .put("upNext", false).put("hasCover", hasCover).put("updated", updated)
            } else if (finished && detail != null) {
                val curIdx = detail.episodes.firstOrNull { it.id == episodeId }?.sortIndex ?: -1
                val next = detail.episodes.firstOrNull { it.sortIndex > curIdx && !it.finished }
                next?.let { n ->
                    val pos = if (!n.finished) n.position else 0L
                    JSONObject()
                        .put("showId", showId).put("showTitle", showTitle).put("showAuthor", showAuthor)
                        .put("episodeId", n.id).put("episodeTitle", n.title).put("season", n.season)
                        .put("position", pos).put("duration", n.duration)
                        .put("percent", if (pos > 0L) Figures.percent(pos, n.duration) else 0)
                        .put("upNext", pos == 0L).put("hasCover", hasCover).put("updated", updated)
                }
            } else null
            if (nextItem != null) {
                prefs.edit().putString("continue", JSONObject().put("item", nextItem).toString()).apply()
            }
        }
    }

    fun forget() {
        synchronized(lock) {
            prefs.edit().clear().commit()
        }
    }

    companion object {
        @Volatile private var inst: PodcastStore? = null
        fun of(context: Context): PodcastStore = inst ?: synchronized(this) {
            inst ?: PodcastStore(context.applicationContext).also { inst = it }
        }
    }
}
