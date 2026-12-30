package dev.unison.server

import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A pilot is intentionally limited to one reviewer, requester and exact scope.
 * Seerr owns the downstream defaults. No downloader, API key or admin client here. */
internal class SeerrPilot(
    val reviewer: Long, val requester: Long, val key: String, val scope: List<Int>,
    private val origin: URI, private val member: Long, private val credentials: () -> JSONObject
) {
    init {
        require(reviewer > 0 && requester > 0 && member > 1)
        require(Regex("(movie|show):tmdb:[1-9][0-9]{0,11}").matches(key))
        require(scope.isEmpty() || key.startsWith("show:") && scope == scope.distinct().sorted() && scope.all { it in 1..10000 })
        require(origin.host != null && origin.userInfo == null && origin.path.isEmpty() &&
            origin.query == null && origin.fragment == null &&
            (origin.scheme == "https" || origin.scheme == "http" && origin.host == "127.0.0.1"))
    }

    companion object {
        fun configured(env: Map<String, String> = System.getenv()): SeerrPilot? {
            val path = env["UNISON_SEERR_PILOT"] ?: run {
                check(env["UNISON_HOUSEHOLD_SANDBOX"] != "0") { "Missing household pilot configuration" }
                return null
            }
            check(env["UNISON_HOUSEHOLD_SANDBOX"] == "0" && env["UNISON_ACQUISITION_LAB"] != "1" &&
                env["UNISON_PREVIEW_SCAN"] == "1" && env["UNISON_VIDEO_BACKEND"] == "preview")
            val file = File(path)
            val config = JSONObject(file.readText())
            check(config.getBoolean("enabled"))
            val seasons = config.getJSONArray("seasons")
            return SeerrPilot(config.getLong("reviewer"), config.getLong("requester"), config.getString("key"),
                List(seasons.length()) { seasons.getInt(it) }, URI(config.getString("origin")), config.getLong("member")) {
                val login = JSONObject(file.readText())
                check(login.getBoolean("enabled") && login.similar(config))
                JSONObject().put("email", login.getString("email")).put("password", login.getString("password"))
            }
        }
    }

    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    private val cookies = mutableMapOf<String, String>()
    private var verifiedUntil = 0L

    private fun call(path: String, body: JSONObject? = null): JSONObject {
        val req = HttpRequest.newBuilder(origin.resolve("/api/v1/" + path)).timeout(Duration.ofSeconds(8))
            .header("Accept", "application/json")
        if (cookies.isNotEmpty()) req.header("Cookie", cookies.entries.joinToString("; ") { it.key + "=" + it.value })
        if (body != null) {
            cookies["XSRF-TOKEN"]?.let { req.header("X-XSRF-TOKEN", it) }
            req.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        }
        val response = client.send(req.build(), HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { stream ->
            if (response.statusCode() !in 200..299) {
                verifiedUntil = 0
                error("Seerr response " + response.statusCode())
            }
            for (line in response.headers().allValues("Set-Cookie")) {
                val name = line.substringBefore('=')
                if (name in setOf("connect.sid", "XSRF-TOKEN", "_csrf")) {
                    cookies[name] = line.substringAfter('=').substringBefore(';')
                }
            }
            val bytes = stream.readNBytes(1048577)
            check(bytes.size <= 1048576)
            JSONObject(String(bytes, Charsets.UTF_8))
        }
    }

    private fun authenticate() {
        if (verifiedUntil > System.currentTimeMillis()) return
        cookies.clear()
        val auth = credentials()
        call("settings/public")
        call("auth/local", auth)
        check(!cookies["connect.sid"].isNullOrEmpty())
        val me = call("auth/me")
        // REQUEST only. Reject admin, auto-approve, 4K, override and management permissions.
        check(me.getLong("id") == member && me.getLong("permissions") == 32L)
        verifiedUntil = System.currentTimeMillis() + 300000
    }

    private val type get() = if (key.startsWith("show:")) "tv" else "movie"
    private val tmdb get() = key.substringAfterLast(':').toLong()

    private fun verify(request: JSONObject): Long {
        check(request.getString("type") == type && request.getJSONObject("media").getLong("tmdbId") == tmdb)
        check(!request.getBoolean("is4k") && request.getJSONObject("requestedBy").getLong("id") == member)
        if (scope.isNotEmpty()) {
            val seasons = request.getJSONArray("seasons")
            check(List(seasons.length()) { seasons.getJSONObject(it).getInt("seasonNumber") }.sorted() == scope)
        }
        return request.getLong("id").also { check(it > 0) }
    }

    @Synchronized fun submit(): Long {
        verifiedUntil = 0
        authenticate()
        val data = JSONObject().put("mediaType", type).put("mediaId", tmdb).put("is4k", false)
        if (type == "tv") {
            if (scope.isEmpty()) data.put("seasons", "all") else data.put("seasons", scope)
        }
        return verify(call("request", data))
    }

    @Synchronized fun status(id: Long): RequestStatus {
        authenticate()
        val request = call("request/" + id)
        check(verify(request) == id)
        val media = request.getJSONObject("media")
        return when (request.getInt("status")) {
            1 -> RequestStatus("external_pending")
            3 -> RequestStatus("declined")
            4 -> RequestStatus("failed")
            5 -> RequestStatus("processing")
            2 -> transfer(media)
            else -> RequestStatus("review")
        }
    }

    private fun transfer(media: JSONObject): RequestStatus {
        if (media.optInt("status") == 5) return RequestStatus("processing")
        val rows = media.optJSONArray("downloadStatus") ?: return RequestStatus("monitoring")
        if (rows.length() == 0) return RequestStatus("monitoring")
        var size = 0.0
        var left = 0.0
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.optString("status").lowercase() in setOf("warning","error","failed","paused","stalled"))
                return RequestStatus("review")
            // Series queues can contain unrelated seasons. Do not invent per-season percentages.
            if (type == "tv") continue
            val total = row.optDouble("size")
            val remaining = row.optDouble("sizeLeft")
            if (!total.isFinite() || total <= 0 || remaining !in 0.0..total) return RequestStatus("downloading")
            size += total
            left += remaining
        }
        return when {
            type == "tv" -> RequestStatus("series_active")
            left == 0.0 -> RequestStatus("processing")
            else -> RequestStatus("downloading", (100 * (size - left) / size).toInt().coerceIn(0,99))
        }
    }
}
