package dev.unison.server

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Snapshots unified JSON state files (`theater-activity.json`, `wanted.json`, `library-index.json`,
 * `discovery-ratings.json`) and optional `UNISON_MOVIE_RECEIPTS` JSON files alongside SQLite backups,
 * and lists all catalog and video backup snapshots for the admin API.
 */
internal object Backups {
    private val stateLock = Any()
    private val DATA_FILES = listOf("theater-activity.json", "wanted.json", "library-index.json", "discovery-ratings.json")

    fun snapshotState(
        dataDir: File,
        backupDir: File,
        receiptsDir: File? = AccountMovies.defaultDir,
        stamp: String = LocalDate.now().toString(),
    ): File? = synchronized(stateLock) {
        val entries = LinkedHashMap<String, File>()
        for (name in DATA_FILES) {
            val f = File(dataDir, name)
            if (f.isFile && !Files.isSymbolicLink(f.toPath())) entries[name] = f
        }
        if (receiptsDir != null && receiptsDir.isDirectory && !Files.isSymbolicLink(receiptsDir.toPath())) {
            receiptsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !Files.isSymbolicLink(f.toPath()) }
                ?.sortedBy { it.name }
                ?.forEach { f -> entries["receipts/${f.name}"] = f }
        }
        if (entries.isEmpty()) return@synchronized null
        backupDir.mkdirs()
        val target = File(backupDir, "state-$stamp.zip")
        val tmp = File.createTempFile("state-$stamp-", ".zip.tmp", backupDir)
        try {
            ZipOutputStream(tmp.outputStream()).use { z ->
                for ((entryName, file) in entries) {
                    z.putNextEntry(ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(z) }
                    z.closeEntry()
                }
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        backupDir.listFiles { f -> f.isFile && f.name.startsWith("state-") && f.name.endsWith(".zip") }
            ?.sortedByDescending { it.name }
            ?.drop(7)
            ?.forEach { it.delete() }
        target
    }

    fun list(dir: File): List<BackupInfo> {
        val catalogs = dir.listFiles { f -> f.isFile && f.name.startsWith("catalog-") && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name }
            .orEmpty()
        val videos = dir.listFiles { f -> f.isFile && f.name.startsWith("video-") && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name }
            .orEmpty()
        val videoByStamp = videos.associateBy { it.name.removePrefix("video-").removeSuffix(".db") }
        val stateByStamp = dir.listFiles { f -> f.isFile && f.name.startsWith("state-") && f.name.endsWith(".zip") }
            ?.associateBy { it.name.removePrefix("state-").removeSuffix(".zip") }
            .orEmpty()

        val out = ArrayList<BackupInfo>(catalogs.size + videos.size)
        for (c in catalogs) {
            val stamp = c.name.removePrefix("catalog-").removeSuffix(".db")
            out += BackupInfo(c.name, c.length(), c.lastModified(), videoByStamp[stamp]?.name, stateByStamp[stamp]?.name)
        }
        for (v in videos) {
            val stamp = v.name.removePrefix("video-").removeSuffix(".db")
            out += BackupInfo(v.name, v.length(), v.lastModified(), v.name, stateByStamp[stamp]?.name)
        }
        return out.sortedWith(
            compareByDescending<BackupInfo> { it.name.substringAfter('-').substringBefore('.') }
                .thenBy { if (it.name.startsWith("catalog-")) 0 else 1 },
        )
    }
}
