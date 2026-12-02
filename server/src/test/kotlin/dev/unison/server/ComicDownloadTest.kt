package dev.unison.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.*

/** The issue download: every container is repacked as a stored zip of its pages alone, in reading order, named by index. */
class ComicDownloadTest {
    private fun jpeg(tag: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(40) { (tag + it).toByte() }
    private fun png(tag: Int) = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(40) { (tag * 3 + it).toByte() }
    private fun webp(tag: Int) = "RIFF".toByteArray() + byteArrayOf(40, 0, 0, 0) + "WEBP".toByteArray() + ByteArray(40) { (tag * 5 + it).toByte() }

    private fun zip(file: File, entries: List<Pair<String, ByteArray>>, deflate: Boolean = true) {
        file.parentFile.mkdirs()
        ZipOutputStream(file.outputStream()).use { z ->
            if (!deflate) z.setMethod(ZipOutputStream.STORED)
            for ((name, bytes) in entries) {
                val e = ZipEntry(name)
                if (!deflate) { e.size = bytes.size.toLong(); e.compressedSize = bytes.size.toLong(); e.crc = CRC32().also { it.update(bytes) }.value }
                z.putNextEntry(e); z.write(bytes); z.closeEntry()
            }
        }
    }

    private fun issueOf(file: File, listing: ComicListing) =
        ComicIssue("x", "s", "", null, "", "", "", "", 0, 0, file.path, 0, listing.kind, listing.pages.size, listing.pages, "ready", "", null, "ltr", 0, 0)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("unison-download-").toFile()
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun archives(dir: File) = ComicArchives(ComicCache(File(dir, "cache"), 50L shl 20, null), null)

    private fun entries(bytes: ByteArray): List<Pair<ZipEntry, ByteArray>> =
        ZipInputStream(ByteArrayInputStream(bytes)).use { z -> generateSequence { z.nextEntry }.map { it to z.readBytes() }.toList() }

    @Test fun `a zip issue comes out as a stored zip of its pages alone, in reading order, named by index`() = withDir { dir ->
        val p1 = jpeg(1); val p2 = png(2); val p10 = webp(3); val p11 = jpeg(4)
        val file = File(dir, "a.cbz")
        zip(file, listOf(
            "ComicInfo.xml" to "<ComicInfo/>".toByteArray(), "notes.txt" to "hi".toByteArray(), "Thumbs.db" to ByteArray(9),
            "p11.jpg" to p11, "sub/p10.webp" to p10, "p2.png" to p2, "p1.jpg" to p1, "__MACOSX/p1.jpg" to ByteArray(5),
        ))
        val archives = archives(dir)
        val listing = archives.list(file)
        val issue = issueOf(file, listing)
        val out = ByteArrayOutputStream()
        archives.repack(issue, out)
        // Read back with the random-access reader too, which only a complete zip with a closing directory allows.
        val written = File(dir, "out.zip").apply { writeBytes(out.toByteArray()) }
        ZipFile(written).use { z -> assertEquals(4, z.size()); z.entries().asSequence().forEach { assertEquals(ZipEntry.STORED, it.method, it.name); assertEquals(it.size, it.compressedSize) } }
        val got = entries(out.toByteArray())
        assertEquals(listOf("p1.jpg", "p2.png", "p11.jpg", "sub/p10.webp"), listing.pages)
        assertEquals(listOf("0000.jpg", "0001.png", "0002.jpg", "0003.webp"), got.map { it.first.name })
        for ((n, e) in got.withIndex()) archives.open(issue, n).use { assertContentEquals(it.input!!.readBytes(), e.second, "page $n") }
        assertContentEquals(p1, got[0].second); assertContentEquals(p2, got[1].second); assertContentEquals(p11, got[2].second); assertContentEquals(p10, got[3].second)
    }

    @Test fun `names follow the sniffed type, not the entry's extension`() = withDir { dir ->
        val file = File(dir, "b.cbz")
        zip(file, listOf("a.jpg" to png(1), "b.png" to webp(2), "c.gif" to jpeg(3), "d.jpeg" to ByteArray(30) { 7 }))
        val archives = archives(dir)
        val out = ByteArrayOutputStream()
        archives.repack(issueOf(file, archives.list(file)), out)
        assertEquals(listOf("0000.png", "0001.webp", "0002.jpg", "0003.jpg"), entries(out.toByteArray()).map { it.first.name })
    }

    @Test fun `an issue of more than ten thousand pages would still be named with four digits at least`() {
        assertEquals("0007.jpg", ComicFiles.pageEntryName(7, io.ktor.http.ContentType.Image.JPEG, "x.png"))
        assertEquals("12345.webp", ComicFiles.pageEntryName(12345, io.ktor.http.ContentType.parse("image/webp"), "x.png"))
        assertEquals("0001.gif", ComicFiles.pageEntryName(1, io.ktor.http.ContentType.Application.OctetStream, "x.GIF"))
    }

    @Test fun `a page over the cap fails the repack, and what was written is no complete zip`() = withDir { dir ->
        val archives = archives(dir)
        val file = File(dir, "big.cbz")
        zip(file, listOf("p1.jpg" to jpeg(1), "p2.jpg" to (jpeg(2) + ByteArray(ComicFiles.MAX_PAGE_BYTES.toInt()))))
        val issue = issueOf(file, archives.list(file))
        val out = ByteArrayOutputStream()
        assertFailsWith<ComicArchives.PageTooLarge> { archives.repack(issue, out) }
        val partial = File(dir, "partial.zip").apply { writeBytes(out.toByteArray()) }
        assertFailsWith<Exception> { ZipFile(partial).use { it.size() } }
    }

    @Test fun `a stored RAR4 issue is repacked like a zip`() = withDir { dir ->
        val p1 = jpeg(1); val p2 = png(2)
        val file = File(dir, "r.cbr")
        rar4(file, listOf("p10.png" to p2, "p2.jpg" to p1, "ComicInfo.xml" to "<ComicInfo/>".toByteArray()))
        val archives = archives(dir)
        val listing = archives.list(file)
        assertEquals("rar4", listing.kind)
        val out = ByteArrayOutputStream()
        archives.repack(issueOf(file, listing), out)
        val got = entries(out.toByteArray())
        assertEquals(listOf("0000.jpg", "0001.png"), got.map { it.first.name })
        assertContentEquals(p1, got[0].second); assertContentEquals(p2, got[1].second)
    }

    /** With UNISON_TEST_COMICS naming a folder of real comics (zip, RAR4, RAR5): entry N of the download is page N as `open` gives it (skipped otherwise). */
    @Test fun `real comic files from UNISON_TEST_COMICS download as their pages`() {
        val folder = System.getenv("UNISON_TEST_COMICS")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        withDir { dir ->
            val bsdtar = Bsdtar.find()
            val archives = ComicArchives(ComicCache(File(dir, "cache"), 2048L shl 20, bsdtar), bsdtar)
            val files = folder.walkTopDown().filter { ComicFiles.isComicFile(it) }.toList()
            assertTrue(files.isNotEmpty(), "no comic files under $folder")
            for (f in files) {
                val listing = archives.list(f)
                val issue = issueOf(f, listing).let { ComicIssue("x${f.name.hashCode()}", it.series, "", null, "", "", "", "", 0, 0, f.path, 0, listing.kind, listing.pages.size, listing.pages, "ready", "", null, "ltr", 0, 0) }
                val zipFile = File(dir, "out.zip")
                zipFile.outputStream().use { archives.repack(issue, it) }
                ZipFile(zipFile).use { z ->
                    assertEquals(listing.pages.size, z.size(), f.name)
                    for (n in listing.pages.indices) {
                        val e = z.entries().asSequence().elementAt(n)
                        assertEquals(ZipEntry.STORED, e.method, "${f.name} $n")
                        val want = archives.open(issue, n).use { it.file?.readBytes() ?: it.input!!.readBytes() }
                        assertContentEquals(want, z.getInputStream(e).readBytes(), "${f.name} page $n")
                    }
                }
            }
        }
    }

    /** A RAR4 archive with stored files (the same builder as in ComicsTest). */
    private fun rar4(file: File, entries: List<Pair<String, ByteArray>>) {
        fun le(n: Long, bytes: Int) = ByteArray(bytes) { ((n shr (8 * it)) and 0xFF).toByte() }
        fun crc(b: ByteArray) = CRC32().also { it.update(b) }.value
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        fun block(body: ByteArray) { out.write(le(crc(body) and 0xFFFF, 2)); out.write(body) }
        block(byteArrayOf(0x73) + le(0, 2) + le(13, 2) + le(0, 2) + le(0, 4))
        for ((name, data) in entries) {
            val n = name.toByteArray()
            val body = byteArrayOf(0x74) + le(0x8000, 2) + le(32L + n.size, 2) + le(data.size.toLong(), 4) + le(data.size.toLong(), 4) +
                byteArrayOf(0) + le(crc(data), 4) + le(0x5A210000, 4) + byteArrayOf(20, 0x30) + le(n.size.toLong(), 2) + le(0x20, 4) + n
            block(body); out.write(data)
        }
        out.write(byteArrayOf(0xC4.toByte(), 0x3D, 0x7B, 0x00, 0x40, 0x07, 0x00))
        file.parentFile.mkdirs(); file.writeBytes(out.toByteArray())
    }
}
