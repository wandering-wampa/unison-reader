package dev.unison.server

import java.io.File
import org.json.JSONObject

/** In account mode all tickets remain local unless explicitly granted at creation.
 * The dispatcher independently verifies the account incarnation before sending. */
internal object AccountMovies {
    internal const val SENDING_STALE_MS = 120_000L

    private val directory = System.getenv("UNISON_MOVIE_RECEIPTS")?.let {
        File(it).also { dir -> require(dir.isAbsolute && dir.isDirectory) }
    }
    val defaultDir: File? get() = directory
    val configured = directory != null

    fun allowed(
        uid: Long,
        policy: HouseholdPolicy,
        kind: String,
        fourK: Boolean,
        seasons: List<Int>,
        userCreated: Long? = null,
        dir: File? = directory,
    ): Boolean {
        val root = dir ?: return false
        return runCatching {
            permits(JSONObject(File(root, "grant.json").readText()), uid, policy, kind, fourK, seasons, System.currentTimeMillis(), userCreated)
        }.getOrDefault(false)
    }

    private fun positive(o: JSONObject, key: String): Long {
        val value = o.get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it > 0) }
    }

    private fun parseGrants(grant: JSONObject): Map<Long, Pair<Long, Long>>? {
        if (grant.opt("enabled") != true) return null
        return runCatching {
            positive(grant, "member")
            val entries = if (grant.has("requesters")) {
                require(!grant.has("requester"))
                val list = grant.getJSONArray("requesters")
                List(list.length()) { list.getJSONObject(it) }
            } else listOf(grant)
            val allowed = mutableMapOf<Long, Pair<Long, Long>>()
            for (entry in entries) {
                val id = positive(entry, "requester")
                val created = positive(entry, "created")
                val since = positive(entry, "since")
                require(created <= since && allowed.put(id, created to since) == null)
            }
            allowed
        }.getOrNull()
    }

    internal fun permits(
        grant: JSONObject,
        uid: Long,
        policy: HouseholdPolicy,
        kind: String,
        fourK: Boolean,
        seasons: List<Int>,
        now: Long,
        userCreated: Long? = null,
    ): Boolean {
        if (!policy.movies || policy.restricted || kind != "movie" || fourK || seasons.isNotEmpty()) return false
        val entry = parseGrants(grant)?.get(uid) ?: return false
        if (userCreated != null && entry.first != userCreated) return false
        return entry.second <= now
    }

    internal fun grantCovers(
        grant: JSONObject,
        uid: Long,
        created: Long,
        policy: HouseholdPolicy? = null,
        userCreated: Long? = null,
    ): Boolean {
        if (policy != null && (!policy.movies || policy.restricted)) return false
        val entry = parseGrants(grant)?.get(uid) ?: return false
        if (userCreated != null && entry.first != userCreated) return false
        return entry.second <= created
    }

    fun hasReceipt(ticket: Long, created: Long, dir: File? = directory): Boolean {
        val root = dir ?: return false
        return File(root, "$ticket-$created.json").isFile
    }

    fun status(
        uid: Long,
        ticket: Long,
        created: Long,
        tmdb: String,
        dir: File? = directory,
        policy: HouseholdPolicy? = null,
        userCreated: Long? = null,
        now: Long = System.currentTimeMillis(),
    ): String {
        val root = dir ?: return "review"
        val file = File(root, "$ticket-$created.json")
        if (!file.exists()) {
            val grantFile = File(root, "grant.json")
            val covered = grantFile.exists() && runCatching {
                grantCovers(JSONObject(grantFile.readText()), uid, created, policy, userCreated)
            }.getOrDefault(false)
            // No receipt yet and no active grant/policy covering this ticket's creation time: the worker will
            // never dispatch it, so surface failed rather than stranding it as pending forever.
            return if (covered) "pending" else "failed"
        }
        return runCatching {
            val r = JSONObject(file.readText())
            require(r.getLong("user")==uid && r.getLong("ticket")==ticket &&
                r.getLong("created")==created && r.getLong("tmdb").toString()==tmdb)
            when (r.getString("state")) {
                "approved" -> if (r.getLong("receipt") > 0) "approved" else "review"
                "sending" -> {
                    val sentAt = if (r.has("sentAt")) r.optLong("sentAt", 0L) else file.lastModified()
                    if (sentAt > 0L && now - sentAt < SENDING_STALE_MS) "pending" else "review"
                }
                else -> "review"
            }
        }.getOrDefault("review")
    }
}
