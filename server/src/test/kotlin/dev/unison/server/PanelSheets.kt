package dev.unison.server

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * A development tool, not shipped: runs the panel detector over every page of the comics under a folder and draws contact sheets of ten pages
 * (five columns, two rows) with the rectangles numbered in reading order. Run it with
 * `.\gradlew.bat :server:panelSheets -Pcomics=<folder> -Pout=<folder>`.
 */
private val COLOURS = listOf(Color(230, 25, 25), Color(20, 90, 235), Color(0, 160, 60), Color(255, 140, 0), Color(190, 30, 200), Color(0, 170, 190))
private const val CELL_W = 320
private const val CELL_H = 480
private const val LABEL_H = 36

private class PageRow(val issue: Int, val page: Int, val result: PanelPage, val thumb: BufferedImage?, val format: String, val readMs: Double, val decodeMs: Double, val detectMs: Double)

private fun formatOf(b: ByteArray): String = when {
    b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "JPEG"
    b.size > 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "PNG"
    b.size > 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "WebP"
    else -> "other"
}

private fun ms(from: Long) = (System.nanoTime() - from) / 1e6

fun main(args: Array<String>) {
    val comics = File(args[0])
    val out = File(args[1]).apply { mkdirs() }
    val work = File(args[2]).apply { deleteRecursively(); mkdirs() }
    val bsdtar = Bsdtar.find()
    val archives = ComicArchives(ComicCache(File(work, "cache"), 8L shl 30, bsdtar), bsdtar)
    val files = comics.walkTopDown().filter { ComicFiles.isComicFile(it) }.sortedBy { it.path }.toList()
    val index = StringBuilder()
    val csv = StringBuilder("issue,page,width,height,panels,confidence,note,read_ms,decode_ms,detect_ms\n")
    val all = ArrayList<PageRow>()
    for ((n, file) in files.withIndex()) {
        val k = n + 1
        index.append("$k\t${file.name}\n")
        val listing = archives.list(file)
        val issue = ComicIssue("sheet$k", "", "", null, "", "", "", "", 0, 0, file.path, file.lastModified(), listing.kind, listing.pages.size, listing.pages, "ready", "", null, "ltr", 0, 0)
        val rows = ArrayList<PageRow>()
        for (p in listing.pages.indices) {
            val t0 = System.nanoTime()
            val bytes = try { archives.open(issue, p).use { page -> if (page.file != null) page.file.readBytes() else page.input!!.readBytes() } } catch (e: Throwable) { ByteArray(0) }
            val read = ms(t0)
            val t1 = System.nanoTime()
            val decoded = try { PanelDetector.decode(bytes) } catch (e: Throwable) { PanelDetector.Decoded(0, 0, 0, 0, null, "undecodable") }
            val dec = ms(t1)
            val t2 = System.nanoTime()
            val result = try { PanelDetector.analyse(decoded) } catch (e: Throwable) { PanelPage(0, 0, emptyList(), 0.0, "undecodable") }
            val det = ms(t2)
            val thumb = decoded.rgb?.let { rgb -> BufferedImage(decoded.w, decoded.h, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, decoded.w, decoded.h, rgb, 0, decoded.w) } }
            rows.add(PageRow(k, p, result, thumb, formatOf(bytes), read, dec, det))
            csv.append("$k,$p,${result.width},${result.height},${result.panels.size},${"%.2f".format(result.confidence)},${result.note},${"%.0f".format(read)},${"%.0f".format(dec)},${"%.0f".format(det)}\n")
        }
        for ((s, chunk) in rows.chunked(10).withIndex()) ImageIO.write(sheet(chunk), "jpg", File(out, "issue$k-${"%02d".format(s + 1)}.jpg"))
        all.addAll(rows)
        println("issue $k (${listing.kind}): ${rows.size} pages, ${rows.count { it.result.panels.isNotEmpty() }} with panels, ${rows.count { it.result.panels.isEmpty() }} whole")
    }
    File(out, "index.txt").writeText(index.toString())
    File(out, "pages.csv").writeText(csv.toString())
    for (format in listOf("JPEG", "PNG", "WebP")) {
        val of = all.filter { it.format == format }
        if (of.isEmpty()) continue
        fun stats(name: String, v: List<Double>): String {
            val s = v.sorted()
            return "$name mean %.0f median %.0f p95 %.0f".format(s.average(), s[s.size / 2], s[((s.size - 1) * 0.95).toInt()])
        }
        println("$format (${of.size} pages): ${stats("decode", of.map { it.decodeMs })}; ${stats("detect", of.map { it.detectMs })} ms")
    }
}

private fun sheet(rows: List<PageRow>): BufferedImage {
    val img = BufferedImage(CELL_W * 5, (CELL_H + LABEL_H) * 2, BufferedImage.TYPE_INT_RGB)
    val g = img.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.color = Color(70, 70, 70); g.fillRect(0, 0, img.width, img.height)
    for ((i, row) in rows.withIndex()) {
        val cx = (i % 5) * CELL_W
        val cy = (i / 5) * (CELL_H + LABEL_H)
        val t = row.thumb
        if (t != null) {
            val scale = minOf((CELL_W - 8).toDouble() / t.width, (CELL_H - 8).toDouble() / t.height)
            val w = (t.width * scale).toInt(); val h = (t.height * scale).toInt()
            val x0 = cx + (CELL_W - w) / 2; val y0 = cy + 4
            g.drawImage(t, x0, y0, w, h, null)
            for ((n, r) in row.result.panels.withIndex()) {
                val c = COLOURS[n % COLOURS.size]
                val rx = x0 + (r.x * w).toInt(); val ry = y0 + (r.y * h).toInt(); val rw = (r.w * w).toInt(); val rh = (r.h * h).toInt()
                g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.18f); g.color = c; g.fillRect(rx, ry, rw, rh)
                g.composite = AlphaComposite.SrcOver
                g.stroke = BasicStroke(3f); g.drawRect(rx, ry, rw, rh)
                g.font = Font(Font.SANS_SERIF, Font.BOLD, 40)
                val label = "${n + 1}"
                val fm = g.fontMetrics
                val lx = rx + rw / 2 - fm.stringWidth(label) / 2; val ly = ry + rh / 2 + fm.ascent / 2 - 4
                g.color = Color.WHITE; for (dx in -2..2) for (dy in -2..2) g.drawString(label, lx + dx, ly + dy)
                g.color = c.darker(); g.drawString(label, lx, ly)
            }
        }
        g.color = Color.WHITE
        g.font = Font(Font.SANS_SERIF, Font.BOLD, 16)
        val what = if (row.result.panels.isNotEmpty()) "${row.result.panels.size} panels" else row.result.note.ifEmpty { "whole" }
        g.drawString("#${row.page}  $what  ${"%.2f".format(row.result.confidence)}", cx + 8, cy + CELL_H + 24)
    }
    g.dispose()
    return img
}
