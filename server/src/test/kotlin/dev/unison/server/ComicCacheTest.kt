package dev.unison.server

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

/** The page cache's eviction against readers, and bsdtar's handling of entry names. These unpack through bsdtar (any archive it reads), so they skip where there is none. */
class ComicCacheTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("unison-cache-").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun zip(file: File, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(file.outputStream()).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }

    private val names = listOf("p0.jpg", "p1.jpg")
    private fun archive(dir: File, id: String): File = File(dir, "$id.zip").also { f -> zip(f, names.map { it to ByteArray(600) { i -> (i + id.hashCode()).toByte() } }) }
    private fun ComicCache.lease(id: String, f: File) = lease(id, f, "rar5", names)

    // Each issue is about 1200 bytes; the cap holds one.
    private fun cache(dir: File, tar: Bsdtar) = ComicCache(File(dir, "cache"), 1500, tar)

    @Test fun `a folder being read survives another issue's unpack over the cap and goes once released`() = withDir { dir ->
        val tar = Bsdtar.find() ?: return@withDir
        val cache = cache(dir, tar)
        val held = cache.lease("a", archive(dir, "a"))
        cache.dir("a").setLastModified(1000)
        cache.ensure("b", archive(dir, "b"), "rar5", names)
        assertTrue(cache.isCached("a"), "the folder in use was evicted")
        assertTrue(File(held.dir, "0").isFile)
        held.close(); held.close()
        cache.ensure("c", archive(dir, "c"), "rar5", names)
        assertFalse(cache.dir("a").exists(), "the released folder should have been evicted by the next unpack")
        assertTrue(cache.isCached("c"))
    }

    @Test fun `a page opened from the cache holds its folder until it is closed`() = withDir { dir ->
        val tar = Bsdtar.find() ?: return@withDir
        val cache = cache(dir, tar)
        val archives = ComicArchives(cache, tar)
        val issue = ComicIssue("a", "s", "", null, "", "", "", "", 0, 0, archive(dir, "a").path, 0, "rar5", 2, names, "ready", "", null, "ltr", 0, 0)
        val page = archives.open(issue, 0)
        cache.dir("a").setLastModified(1000)
        cache.ensure("b", archive(dir, "b"), "rar5", names)
        assertTrue(page.file!!.isFile, "the page being sent was evicted")
        page.close()
        cache.ensure("c", archive(dir, "c"), "rar5", names)
        assertFalse(cache.dir("a").exists())
    }

    @Test fun `two issues unpacking at once over the cap both finish`() = withDir { dir ->
        val tar = Bsdtar.find() ?: return@withDir
        val a = archive(dir, "a"); val b = archive(dir, "b")
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(15) { round ->
                val cache = ComicCache(File(dir, "cache$round"), 1500, tar)
                val go = CountDownLatch(1)
                val jobs = listOf("a" to a, "b" to b).map { (id, f) -> pool.submit<File> { go.await(); cache.ensure(id, f, "rar5", names) } }
                go.countDown()
                for (j in jobs) j.get(60, TimeUnit.SECONDS)
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun `a ComicInfo entry with pattern characters in its path is read by bsdtar`() = withDir { dir ->
        val tar = Bsdtar.find() ?: return@withDir
        val file = File(dir, "x.zip")
        val info = "<ComicInfo><Number>7</Number><Title>Moonlight</Title></ComicInfo>".toByteArray()
        for (entry in listOf("[Group] Title/ComicInfo.xml", "Title (2020) *x?/ComicInfo.xml")) {
            zip(file, listOf(entry to info, "$entry-page.jpg".replace("ComicInfo.xml", "p1.jpg") to ByteArray(10)))
            val listing = ComicArchives(ComicCache(File(dir, "cache"), 1500, tar), tar).listBsdtar(tar, file, "rar5")
            assertEquals("Moonlight", listing.info?.title, entry)
        }
    }
}
