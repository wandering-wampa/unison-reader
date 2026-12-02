package dev.unison.server

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import org.slf4j.LoggerFactory

/**
 * Covers: a JPEG at most 480 px wide made from an issue's first page and kept under `data/comic-covers/<issue>-<stamp>.jpg`, so a changed file
 * gets a new one. Pages can be enormous (13330 x 10801 px was seen), so the page is read with source subsampling and never at full size.
 * A page ImageIO cannot read (WebP, AVIF) gives no cover file; the caller sends the page itself.
 */
class ComicCovers(private val dir: File, private val archives: ComicArchives) {
    private val log = LoggerFactory.getLogger("Comics")

    fun file(issue: ComicIssue) = File(dir, "${issue.id}-${issue.stamp}.jpg")

    /** Removes every cover of the issue (it was deleted or its file changed). */
    fun forget(id: String) { dir.listFiles { f -> f.name.startsWith("$id-") }?.forEach { it.delete() } }

    /** The cover file for the issue, made when it is not there yet; null when its first page cannot be decoded. */
    @Synchronized
    fun cover(issue: ComicIssue): File? {
        val target = file(issue)
        if (target.isFile) return target
        val source = File(dir, "${issue.id}.page.tmp")
        val out = File(dir, "${issue.id}.jpg.tmp")
        try {
            archives.open(issue, 0).use { page ->
                if (page.file != null) Files.copy(page.file.toPath(), source.toPath(), StandardCopyOption.REPLACE_EXISTING)
                else source.outputStream().use { o -> page.input!!.copyTo(o) }
            }
            val image = thumbnail(source) ?: return null
            write(image, out)
            forget(issue.id)
            Files.move(out.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return target
        } catch (e: Throwable) {
            log.info("No cover could be made for ${File(issue.path).name}: ${e.message}")
            return null
        } finally { source.delete(); out.delete() }
    }

    companion object {
        const val MAX_WIDTH = 480

        /** The picture at most `maxWidth` wide, or null when no reader understands it. */
        fun thumbnail(source: File, maxWidth: Int = MAX_WIDTH): BufferedImage? {
            ImageIO.createImageInputStream(source)?.use { input ->
                val readers = ImageIO.getImageReaders(input)
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.setInput(input, true, true)
                    val step = (reader.getWidth(0) / maxWidth).coerceAtLeast(1)
                    val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                    val read = reader.read(0, param)
                    val width = minOf(read.width, maxWidth)
                    val height = (read.height.toLong() * width / read.width).toInt().coerceAtLeast(1)
                    val rgb = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                    val g = rgb.createGraphics()
                    try {
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        g.drawImage(read, 0, 0, width, height, java.awt.Color.WHITE, null)
                    } finally { g.dispose() }
                    return rgb
                } finally { reader.dispose() }
            }
            return null
        }

        fun write(image: BufferedImage, target: File) {
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            try {
                val param = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.82f }
                ImageIO.createImageOutputStream(target)!!.use { o -> writer.output = o; writer.write(null, IIOImage(image, null, null), param) }
            } finally { writer.dispose() }
        }
    }
}
