package dev.homescreenreader

import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

/** Pure identity key rules so shared-viewer switches never alias different viewers to the same local account. */
object IdentityRules {
    fun accountKey(serverUrl: String, userName: String, accountId: Long = 0L, viewerId: Long = 0L): String {
        val normUrl = ServerClient.normalize(serverUrl).lowercase()
        val who = userName.trim().lowercase()
        if (normUrl.isBlank() || who.isBlank()) return ""
        val base = "$normUrl|$who"
        return if (viewerId > 0L && (accountId <= 0L || viewerId != accountId)) "$base|v:$viewerId" else base
    }

    fun isSameAccount(beforeKey: String, newKey: String, switchInProgress: Boolean): Boolean =
        !switchInProgress && beforeKey.isNotBlank() && beforeKey == newKey
}

/** Shared HTTP refusal classification and user-facing error detail formatting. */
object ClientErrors {
    fun isChooseViewerRequired(e: Throwable?): Boolean {
        val r = e as? ServerRefusal ?: return false
        return r.status == 403 && r.detail.contains("Choose a user first", ignoreCase = true)
    }

    fun isUnauthorized(e: Throwable?): Boolean = (e as? ServerRefusal)?.status == 401

    fun passwordChangeError(e: Throwable?): String {
        val r = e as? ServerRefusal
        if (r != null && r.status == 403) {
            return r.detail.ifBlank { "The current password is wrong. Nothing was changed." }
        }
        val m = e?.message.orEmpty()
        return "Couldn't change it: ${m.substringAfter(": ", m)}"
    }

    fun discoveryRequestError(e: Throwable?): String {
        val r = e as? ServerRefusal
        if (r != null && r.detail.isNotBlank()) return r.detail
        return "Could not confirm request. Check My requests."
    }
}

/** Query parameter formatting for optimistic-concurrency position saves (`?base=0` when baseline is fetched at 0). */
object PositionQuery {
    fun baseQuery(baseMs: Long?): String = if (baseMs != null && baseMs >= 0L) "?base=$baseMs" else ""

    fun resolveBase(force: Boolean, lastServerUpdated: Long, baselineFetched: Boolean): Long? = when {
        force -> null
        lastServerUpdated > 0L -> lastServerUpdated
        baselineFetched -> 0L
        else -> null
    }
}

/** Pure timeline math for direct, preview VOD, and non-preview relative-offset transcode streams (Plex). */
object VideoTimelineMath {
    fun isRelativeTranscode(mode: String, backend: String): Boolean =
        mode == "transcode" && backend != "preview"

    fun streamOffsetMs(mode: String, backend: String, startMs: Long): Long =
        if (isRelativeTranscode(mode, backend)) startMs.coerceAtLeast(0L) else 0L

    fun timelinePositionMs(exoPosMs: Long, mode: String, backend: String, startMs: Long): Long =
        (exoPosMs.coerceAtLeast(0L) + streamOffsetMs(mode, backend, startMs)).coerceAtLeast(0L)

    fun effectiveDurationMs(exoDurMs: Long, sessionDurMs: Long, mode: String, backend: String, startMs: Long): Long {
        val validExo = exoDurMs.takeIf { it > 0L } ?: 0L
        return when {
            backend == "preview" -> maxOf(sessionDurMs, validExo)
            isRelativeTranscode(mode, backend) -> {
                val offset = startMs.coerceAtLeast(0L)
                maxOf(sessionDurMs, if (validExo > 0L) validExo + offset else 0L)
            }
            validExo > 0L -> validExo
            else -> sessionDurMs
        }
    }

    /**
     * Returns the seek position in ExoPlayer coordinates, or `null` when a relative transcode stream
     * must be reopened from `targetMs` (because `targetMs` precedes the transcoded stream's `sessionStartMs`).
     */
    fun exoSeekTargetMs(targetMs: Long, mode: String, backend: String, sessionStartMs: Long, exoDurMs: Long = -1L): Long? {
        val clamped = targetMs.coerceAtLeast(0L)
        if (!isRelativeTranscode(mode, backend)) return clamped
        val offset = sessionStartMs.coerceAtLeast(0L)
        if (clamped < offset) return null
        val rel = clamped - offset
        if (exoDurMs > 0L && rel > exoDurMs) return null
        return rel
    }
}

/** UI-thread state machine for video 409 conflict handling across overlapping saves and episode switches. */
class VideoConflictMachine(private val thresholdMs: Long = 120_000L) {
    var conflictOpen: Boolean = false
        private set
    var unresolvedConflict: Boolean = false
        private set
    var lastServerUpdated: Long = 0L
        private set
    var baselineFetched: Boolean = false
        private set

    enum class ConflictAction { OPEN_DIALOG, KEEP_HELD, ACCEPT_CLOSE }

    fun resetForNewItem() {
        conflictOpen = false
        unresolvedConflict = false
        lastServerUpdated = 0L
        baselineFetched = false
    }

    fun onBaselineFetched(remoteUpdated: Long) {
        baselineFetched = true
        if (lastServerUpdated == 0L && remoteUpdated > 0L) {
            lastServerUpdated = remoteUpdated
        }
    }

    fun baseForSave(force: Boolean): Long? = PositionQuery.resolveBase(force, lastServerUpdated, baselineFetched)

    fun shouldSkipSave(force: Boolean): Boolean = !force && unresolvedConflict

    fun shouldSkipDestroySave(): Boolean = conflictOpen || unresolvedConflict

    fun onSaved(remoteUpdated: Long) {
        lastServerUpdated = remoteUpdated
        unresolvedConflict = false
    }

    fun onConflict(localPosMs: Long, remotePosMs: Long, remoteUpdated: Long): ConflictAction {
        val diff = abs(remotePosMs - localPosMs)
        return if (diff > thresholdMs) {
            unresolvedConflict = true
            if (!conflictOpen) {
                conflictOpen = true
                ConflictAction.OPEN_DIALOG
            } else {
                ConflictAction.KEEP_HELD
            }
        } else if (conflictOpen || unresolvedConflict) {
            ConflictAction.KEEP_HELD
        } else {
            lastServerUpdated = remoteUpdated
            unresolvedConflict = false
            ConflictAction.ACCEPT_CLOSE
        }
    }

    fun onDialogDismissed() {
        conflictOpen = false
    }

    fun onResolved(remoteUpdated: Long) {
        conflictOpen = false
        unresolvedConflict = false
        lastServerUpdated = remoteUpdated
    }
}

/** Snapshot and epoch gating rules for asynchronous podcast position saves and auto-advance. */
object PodcastSyncRules {
    data class SaveSnapshot(
        val episodeId: String,
        val position: Long,
        val finished: Boolean?,
        val base: Long?,
        val epoch: Long,
        val force: Boolean,
    )

    fun snapshot(
        episodeId: String,
        position: Long,
        finished: Boolean?,
        serverUpdated: Long,
        baselineKnown: Boolean,
        epoch: Long,
        force: Boolean,
    ): SaveSnapshot = SaveSnapshot(
        episodeId = episodeId,
        position = position.coerceAtLeast(0L),
        finished = finished,
        base = PositionQuery.resolveBase(force, serverUpdated, baselineKnown),
        epoch = epoch,
        force = force,
    )

    fun isEpochCurrent(snapshotEpoch: Long, currentEpoch: Long): Boolean = snapshotEpoch == currentEpoch

    fun isFarConflict(localPosMs: Long, remotePosMs: Long, remoteFinished: Boolean, thresholdMs: Long = 60_000L): Boolean =
        remoteFinished || abs(remotePosMs - localPosMs) > thresholdMs

    fun autoAdvanceStartPos(positionMs: Long, finished: Boolean): Long =
        if (finished) 0L else positionMs.coerceAtLeast(0L)
}

/** Atomic merge helper for `$id.marks` reconciliation under a caller-held lock. */
object MarksMergeRules {
    data class MergeResult(
        val merged: JSONArray,
        val newlyOwed: List<Pair<Int, String>>,
        val changed: Boolean,
    )

    fun merge(
        local: JSONArray,
        remote: JSONArray,
        owed: Set<Pair<Int, String>>,
        seeded: Boolean,
        nowMs: Long,
    ): MergeResult {
        val mine = LinkedHashMap<Pair<Int, String>, JSONObject>()
        for (i in 0 until local.length()) {
            val m = local.getJSONObject(i)
            mine[m.getInt("passage") to m.getString("kind")] = JSONObject(m.toString())
        }
        val theirs = LinkedHashMap<Pair<Int, String>, JSONObject>()
        for (i in 0 until remote.length()) {
            val m = remote.getJSONObject(i)
            theirs[m.getInt("passage") to m.getString("kind")] = m
        }

        var changed = false
        for ((key, m) in theirs) {
            if (key in owed) continue
            val here = mine[key]
            if (here == null || here.optString("note") != m.optString("note")) {
                val created = m.optLong("created").takeIf { it > 0L }
                    ?: here?.optLong("created")?.takeIf { it > 0L }
                    ?: nowMs
                val text = m.optString("text").ifBlank { here?.optString("text").orEmpty() }.take(600)
                mine[key] = JSONObject()
                    .put("passage", key.first)
                    .put("kind", key.second)
                    .put("note", m.optString("note"))
                    .put("text", text)
                    .put("created", created)
                changed = true
            }
        }

        val newlyOwed = ArrayList<Pair<Int, String>>()
        val toRemove = ArrayList<Pair<Int, String>>()
        for (key in mine.keys) {
            if (key in theirs || key in owed) continue
            if (seeded) {
                toRemove.add(key)
                changed = true
            } else {
                newlyOwed.add(key)
            }
        }
        for (key in toRemove) mine.remove(key)

        val out = JSONArray()
        for (obj in mine.values) out.put(obj)
        return MergeResult(out, newlyOwed, changed)
    }
}
