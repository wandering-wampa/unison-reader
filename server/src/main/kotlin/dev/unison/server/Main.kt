package dev.unison.server

import java.io.File
import java.security.SecureRandom
import org.slf4j.LoggerFactory

/** Where the libraries are, where the server keeps its own data, and how it is reached. All from the environment. */
class Config(
    val audiobooks: File,
    val ebooks: File,
    val data: File,
    val model: File,
    val token: String,
    val workers: Int,
    val port: Int,
    /** The optional comics folder (UNISON_COMICS). Null leaves the feature off: nothing is read, listed or asked for. */
    val comics: File? = null,
    /** The optional podcasts folder (UNISON_PODCASTS). Null leaves the feature off: nothing is read, listed or asked for. */
    val podcasts: File? = null,
    /** Optional video backend ("plex" or "folder"; null leaves video off). */
    val videoBackend: String? = null,
    val plexUrl: String? = null,
    val plexToken: String? = null,
    val videoFolder: File? = null,
) {
    companion object {
        fun fromEnvironment(): Config {
            fun env(name: String, default: String) = System.getenv(name)?.takeIf { it.isNotBlank() } ?: default
            val data = File(env("UNISON_DATA", "/data")).apply { mkdirs() }
            val cores = Runtime.getRuntime().availableProcessors()
            return Config(
                audiobooks = File(env("UNISON_AUDIOBOOKS", "/audiobooks")),
                ebooks = File(env("UNISON_EBOOKS", "/ebooks")),
                data = data,
                model = File(env("UNISON_MODEL", "/app/model.onnx")),
                token = System.getenv("UNISON_TOKEN")?.takeIf { it.isNotBlank() } ?: tokenFile(data),
                workers = env("UNISON_WORKERS", (cores / 3).coerceIn(1, 4).toString()).toInt(),
                port = env("PORT", "8080").toInt(),
                comics = env("UNISON_COMICS", "").takeIf { it.isNotBlank() }?.let(::File),
                podcasts = env("UNISON_PODCASTS", "").takeIf { it.isNotBlank() }?.let(::File),
                videoBackend = System.getenv("UNISON_VIDEO_BACKEND")?.takeIf { it.isNotBlank() },
                plexUrl = System.getenv("UNISON_PLEX_URL")?.takeIf { it.isNotBlank() },
                plexToken = System.getenv("UNISON_PLEX_TOKEN")?.takeIf { it.isNotBlank() },
                videoFolder = System.getenv("UNISON_VIDEO_FOLDER")?.takeIf { it.isNotBlank() }?.let(::File),
            )
        }

        /** A token generated once and kept beside the data, for installs that do not set UNISON_TOKEN. */
        private fun tokenFile(data: File): String {
            val file = File(data, "token")
            if (file.isFile) return file.readText().trim()
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val token = bytes.joinToString("") { "%02x".format(it) }
            file.writeText(token)
            return token
        }
    }
}

fun main() {
    val log = LoggerFactory.getLogger("UnisonServer")
    val config = Config.fromEnvironment()
    // The phone keeps the parser's 100 MB cap; the server has the room for illustrated doorstoppers.
    dev.homescreenreader.Ebooks.maxBytes = (System.getenv("UNISON_MAX_EBOOK_MB")?.toLongOrNull() ?: 400L) shl 20
    require(config.audiobooks.isDirectory) { "Audiobook library not found at ${config.audiobooks}" }
    require(config.ebooks.isDirectory) { "Ebook library not found at ${config.ebooks}" }
    config.comics?.let { require(it.isDirectory) { "Comics folder not found at $it" } }
    config.podcasts?.let { require(it.isDirectory) { "Podcasts folder not found at $it" } }
    require(config.model.isFile) { "Speech model not found at ${config.model}" }
    log.info("UnisonServer ${Version.NAME}: audiobooks=${config.audiobooks} ebooks=${config.ebooks} data=${config.data} workers=${config.workers} port=${config.port}${config.comics?.let { " comics=$it" }.orEmpty()}${config.podcasts?.let { " podcasts=$it" }.orEmpty()}")
    val catalog = Catalog(File(config.data, "catalog.db"))
    val users = Users(catalog.connection, config.token)
    // A file named reset-admin in the data folder, once, for a forgotten admin password (see Setup.resetAdmin).
    Setup.resetAdmin(config, users)
    // A server set up after the first key was ended has no use for the file that start-up has just made again.
    Setup.dropKeyFile(config, users)
    val stats = Stats(catalog.connection)
    val scanner = Scanner(config, catalog)
    val sync = SyncService(config, catalog, scanner)
    val comics = config.comics?.let { ComicLibrary.open(config, catalog) }
    val podcasts = config.podcasts?.let { PodcastLibrary.open(config, catalog) }
    val video = VideoService.open(config)
    Runtime.getRuntime().addShutdownHook(Thread({ runCatching { video?.close() } }, "video-shutdown"))
    val lists = Lists(catalog.connection)
    // The still-wanted requests as a file beside the database, rewritten whenever the list changes, so another
    // program on the same host can act on them without a key to this server. Written whole and moved into place: a
    // reader never sees half a file.
    val wantedFile = File(config.data, "wanted.json")
    // New requests are also said in a Discord channel when a webhook is set (see WantedPost).
    val wantedPost = runCatching { WantedPost.fromEnvironment(lists) }.onFailure { log.warn("Wanted list posting is off: ${it.message}") }.getOrNull()
    log.info("Wanted list posting: ${if (wantedPost != null) "on" else "off"}")
    lists.onRequestsChanged = {
        wantedPost?.flushSoon()
        runCatching {
            synchronized(wantedFile) {
                val tmp = File(config.data, "wanted.json.tmp")
                tmp.writeText(kotlinx.serialization.json.Json.encodeToString(WantedFile.serializer(), lists.wantedFile()))
                java.nio.file.Files.move(tmp.toPath(), wantedFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
        }.onFailure { log.warn("The wanted file was not written: ${it.message}") }
    }
    lists.onRequestsChanged?.invoke()
    // One pass over the libraries, then what follows from it: syncing what is newly paired, and settling
    // the wanted list (a requested book that turned up has arrived).
    val rescan: () -> Unit = {
        val changed = scanner.scan()
        if (changed > 0) log.info("Library scan: $changed works changed")
        sync.queueStale()
        val arrived = lists.settle(catalog.works())
        if (arrived.isNotEmpty()) log.info("Wanted list: ${arrived.size} arrived")
        // A post that failed earlier is tried again with every scan.
        wantedPost?.flushSoon()
        // The comics come after the books, so a slow pass over a large comics folder never delays them.
        comics?.let { c ->
            try {
                val n = c.scanner.scan()
                if (n > 0) log.info("Comics scan: $n issues changed")
            } catch (e: Exception) { log.error("Comics scan failed", e) }
        }
        podcasts?.let { p ->
            try {
                val n = p.scanner.scan()
                if (n > 0) log.info("Podcasts scan: $n items changed")
            } catch (e: Exception) { log.error("Podcasts scan failed", e) }
        }
    }
    // A scan on start and every two minutes (a book that has just landed in the libraries should not wait long to show); anything paired and unsynced is queued as it is found.
    runCatching { sync.rejudgeSynced() }.onFailure { log.warn("Start-up check of synced works failed: ${it.message}") }
    Thread({
        while (true) {
            try {
                rescan()
            } catch (e: Exception) {
                log.error("Library scan failed", e)
            }
            Thread.sleep(2 * 60 * 1000L)
        }
    }, "scanner").apply { isDaemon = true }.start()
    // A consistent copy of the database every night at 02:30, early enough for a host's own nightly
    // backup to carry it off the machine; one at start as well.
    Thread({
        val backupDir = File(config.data, "backups")
        runCatching { catalog.backup(backupDir) }.onFailure { log.warn("Backup failed: ${it.message}") }
        video?.let { v -> runCatching { v.store.backup(backupDir) }.onFailure { log.warn("Video backup failed: ${it.message}") } }
        runCatching { Backups.snapshotState(config.data, backupDir) }.onFailure { log.warn("State backup failed: ${it.message}") }
        while (true) {
            val now = java.time.LocalDateTime.now()
            var next = now.toLocalDate().atTime(2, 30)
            if (!next.isAfter(now)) next = next.plusDays(1)
            Thread.sleep(java.time.Duration.between(now, next).toMillis().coerceAtLeast(1000))
            runCatching { catalog.backup(backupDir) }.onSuccess { log.info("Backup written: ${it.name}") }.onFailure { log.warn("Backup failed: ${it.message}") }
            video?.let { v -> runCatching { v.store.backup(backupDir) }.onSuccess { log.info("Video backup written: ${it.name}") }.onFailure { log.warn("Video backup failed: ${it.message}") } }
            runCatching { Backups.snapshotState(config.data, backupDir) }.onSuccess { it?.let { f -> log.info("State backup written: ${f.name}") } }.onFailure { log.warn("State backup failed: ${it.message}") }
        }
    }, "backup").apply { isDaemon = true }.start()
    api(config, catalog, scanner, sync, users, stats, lists, rescan, comics, video, podcasts)
}

object Version {
    // Kept in step with the app's version at each release.
    const val NAME = "0.19.0"
}
