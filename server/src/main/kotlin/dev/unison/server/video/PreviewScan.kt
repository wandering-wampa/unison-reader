package dev.unison.server.video

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Read-only inventory. The caller owns persistence of both the manifest and observation state. */
internal class PreviewScan(private val root: File, private val now: () -> Long = System::currentTimeMillis) {
    private data class Entry(val path: Path, val size: Long, val modified: Long)

    fun scan(previous: JSONArray, state: JSONObject, resolve: (String, JSONObject?) -> List<JSONObject>): JSONObject {
        val time = now()
        val issues = JSONArray()
        fun issue(type: String, title: String, detail: String) {
            issues.put(JSONObject().put("type", type).put("title", title).put("detail", detail))
        }
        val base = root.toPath().toAbsolutePath().normalize()
        val media = sortedMapOf<String, Entry>()
        val sidecars = sortedMapOf<String, Entry>()
        val old = linkedMapOf<String, MutableList<JSONObject>>()
        for (i in 0 until previous.length()) previous.optJSONObject(i)?.let { row ->
            val path = row.optString("path").replace('\\', '/')
            if (validPath(path)) old.getOrPut(path) { mutableListOf() }.add(JSONObject(row.toString()))
        }
        var healthy = true
        fun failed(detail: String) {
            healthy = false
            issue("safety", "Library inventory incomplete", detail)
        }
        var component = base.root
        var linkedRoot = false
        for (segment in base) {
            component = component.resolve(segment)
            if (Files.isSymbolicLink(component)) linkedRoot = true
        }
        if (linkedRoot || !Files.isDirectory(base, NOFOLLOW_LINKS)) {
            failed("Media root is missing or is a symbolic link")
        } else for (library in listOf("Movies", "TV")) {
            val directory = base.resolve(library)
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, NOFOLLOW_LINKS)) {
                // An unused library need not exist; a library with catalog entries must remain mounted.
                if (old.keys.any { it.startsWith("$library/") }) failed("$library is missing or is a symbolic link")
                continue
            }
            try {
                Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                        if (attrs.isSymbolicLink || excluded(base.relativize(dir).toString().replace('\\', '/'), directory = true))
                            FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        val path = base.relativize(file).toString().replace('\\', '/')
                        if (!attrs.isRegularFile || attrs.isSymbolicLink || excluded(path)) return FileVisitResult.CONTINUE
                        val entry = Entry(file, attrs.size(), attrs.lastModifiedTime().toMillis())
                        when (file.fileName.toString().substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                            in VIDEO -> media[path] = entry
                            in SIDECAR -> sidecars[path] = entry
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                        failed("Cannot read ${base.relativize(file).toString().replace('\\', '/')}")
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) failed("Cannot finish reading ${base.relativize(dir)}")
                        return FileVisitResult.CONTINUE
                    }
                })
            } catch (_: Exception) {
                failed("Cannot read $library")
            }
        }
        val missing = old.keys.filter { it !in media }
        val massDeletion = listOf("Movies/", "TV/").any { prefix ->
            val count = old.keys.count { it.startsWith(prefix) }
            val absent = missing.count { it.startsWith(prefix) }
            (count > 0 && media.keys.none { it.startsWith(prefix) }) ||
                (absent >= 3 && absent.toLong() * 5 >= count)
        }
        val protected = !healthy || (old.isNotEmpty() && media.isEmpty()) || massDeletion
        if (protected && healthy) issue("safety", "Catalog removal paused",
            if (media.isEmpty()) "The share contains no media" else "${missing.size} of ${old.size} catalog files are missing")

        val prior = state.optJSONObject("observations") ?: JSONObject()
        val observations = JSONObject()
        val rows = JSONArray()
        var added = 0
        var removed = 0
        var changed = 0
        var unchanged = 0
        var deferred = 0
        var probes = 0
        for ((path, file) in media) {
            val existing = old[path].orEmpty()
            val observation = prior.optJSONObject(path)
            val fingerprint = JSONArray(listOf(file.size, file.modified)).toString()
            val record = JSONObject().put("fingerprint", fingerprint).put("missing", 0)
            observations.put(path, record)
            val accepted = observation?.optString("accepted").orEmpty()
            val seed = observation == null && existing.isNotEmpty() && existing.all {
                it.has("size") && !it.isNull("size") && it.optLong("size", -1) == file.size
            }
            val retry = observation?.optLong("retryAt") ?: 0L
            if (observation?.optString("fingerprint") == fingerprint && retry > time && accepted != fingerprint) {
                record.put("retryAt", retry).put("accepted", accepted)
                existing.forEach(rows::put)
                issue("probe", "Retry scheduled", path)
                deferred++
                continue
            }
            if (seed || (accepted == fingerprint && (retry == 0L || time < retry))) {
                record.put("accepted", fingerprint)
                if (observation?.optBoolean("unmatched", false) == true) {
                    record.put("unmatched", true).put("retryAt", retry)
                    issue("unmatched", "Media needs a match", path)
                }
                existing.forEach(rows::put)
                if (existing.isNotEmpty()) unchanged++
                continue
            }
            if (accepted.isNotEmpty()) record.put("accepted", accepted)
            val stable = observation?.optString("fingerprint") == fingerprint &&
                file.size > 0 && file.modified <= time - SETTLE_MS
            if (!stable || probes >= MAX_PROBES) {
                existing.forEach(rows::put)
                deferred++
                continue
            }
            probes++
            try {
                val resolved = resolve(path, existing.firstOrNull()?.let { JSONObject(it.toString()) })
                // A probe can take time: never publish metadata for a file that changed underneath it.
                val after = Files.readAttributes(file.path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!after.isRegularFile || after.isSymbolicLink || after.size() != file.size ||
                    after.lastModifiedTime().toMillis() != file.modified) {
                    existing.forEach(rows::put)
                    record.remove("fingerprint")
                    deferred++
                    continue
                }
                record.put("accepted", fingerprint)
                if (resolved.isEmpty()) {
                    record.put("unmatched", true).put("retryAt", time + 86_400_000L)
                    existing.forEach(rows::put)
                    issue("unmatched", "Media needs a match", path)
                } else {
                    val addedAt = existing.firstOrNull()?.optLong("added", time) ?: time
                    resolved.forEach { row -> rows.put(JSONObject(row.toString()).put("path", path)
                        .put("size", file.size).put("added", addedAt)) }
                    if (existing.isEmpty()) added++ else changed++
                }
            } catch (_: Exception) {
                record.remove("accepted")
                record.put("retryAt", time + 1_800_000L)
                existing.forEach(rows::put)
                deferred++
                issue("probe", "Media inspection failed", path)
            }
        }
        for (path in missing) {
            val count = if (protected) 0 else (prior.optJSONObject(path)?.optInt("missing", 0) ?: 0) + 1
            if (count >= 2) removed++ else {
                old.getValue(path).forEach(rows::put)
                observations.put(path, JSONObject().put("missing", count))
                deferred++
            }
        }
        if (deferred > 0) issue("deferred", "Inventory work deferred", "$deferred files await stability, inspection, or a healthy confirmation scan")
        val subtitleState = JSONObject()
        sidecars.forEach { (path, entry) -> subtitleState.put(path, JSONArray(listOf(entry.size, entry.modified))) }
        return JSONObject().put("rows", rows).put("state", JSONObject().put("observations", observations).put("sidecars", subtitleState))
            .put("issues", issues).put("files", media.size).put("bytes", media.values.sumOf { it.size })
            .put("sidecars", sidecars.size).put("added", added).put("removed", removed).put("deferred", deferred)
            .put("changed", changed).put("protected", protected).put("unchanged", unchanged)
    }

    private fun validPath(path: String): Boolean = path.split('/').let { parts ->
        parts.size >= 2 && parts.first() in setOf("Movies", "TV") &&
            parts.none { it.isBlank() || it == "." || it == ".." || '\u0000' in it } &&
            path.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO && !excluded(path)
    }

    private fun excluded(path: String, directory: Boolean = false): Boolean {
        val parts = path.split('/')
        val folders = if (directory) parts else parts.dropLast(1)
        // Library/title folder names are identities, even when a show is called "Shorts".
        if (folders.drop(2).any { it.lowercase(Locale.ROOT).replace(Regex("[_-]+"), " ") in
                setOf("extras", "extra", "samples", "sample", "featurette", "featurettes", "trailers",
                    "shorts", "deleted scenes", "behind the scenes") }) return true
        return !directory && Regex("(^|[ ._-])sample([ ._-]|$)")
            .containsMatchIn(parts.last().substringBeforeLast('.').lowercase(Locale.ROOT))
    }

    private companion object {
        const val MAX_PROBES = 20
        const val SETTLE_MS = 30_000L
        val VIDEO = setOf("mp4", "m4v", "mkv", "avi", "webm")
        val SIDECAR = setOf("srt", "ass", "ssa", "vtt", "sub", "idx")
    }
}
