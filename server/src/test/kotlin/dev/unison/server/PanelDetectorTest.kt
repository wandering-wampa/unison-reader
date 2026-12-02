package dev.unison.server

import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.test.*

/** Panel detection on pages drawn here: gutters, borders and art like the real thing, encoded as JPEG or PNG. */
class PanelDetectorTest {
    private val tolerance = 0.015

    /** A rectangle in pixels: x, y, width, height. */
    private class R(val x: Int, val y: Int, val w: Int, val h: Int)

    private class Page(val w: Int, val h: Int, background: Color) {
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            color = background; fillRect(0, 0, w, h)
        }
        private val random = Random(7)

        /** Art that is not flat: a gradient with noise, a few dark strokes and blobs. Never near white or black. */
        fun art(r: R, seed: Int = r.x * 31 + r.y) {
            val rnd = Random(seed.toLong())
            val c1 = intArrayOf(60 + rnd.nextInt(100), 60 + rnd.nextInt(100), 60 + rnd.nextInt(100))
            val c2 = intArrayOf(60 + rnd.nextInt(100), 60 + rnd.nextInt(100), 60 + rnd.nextInt(100))
            for (y in r.y until r.y + r.h) for (x in r.x until r.x + r.w) {
                val t = (x - r.x + y - r.y).toDouble() / (r.w + r.h)
                var rgb = 0
                for (k in 0..2) rgb = (rgb shl 8) or ((c1[k] + (c2[k] - c1[k]) * t + random.nextInt(41) - 20).toInt().coerceIn(35, 225))
                image.setRGB(x, y, rgb)
            }
            g.color = Color(30, 30, 30); g.stroke = BasicStroke(3f)
            for (k in 0..3) g.drawLine(r.x + rnd.nextInt(r.w), r.y + rnd.nextInt(r.h), r.x + rnd.nextInt(r.w), r.y + rnd.nextInt(r.h))
        }

        fun rect(r: R, c: Color) { g.color = c; g.fillRect(r.x, r.y, r.w, r.h) }
        fun jpeg(): ByteArray = encode("jpeg")
        fun png(): ByteArray = encode("png")
        private fun encode(format: String): ByteArray {
            val out = ByteArrayOutputStream()
            val writer = ImageIO.getImageWritersByFormatName(format).next()
            val param = writer.defaultWriteParam
            if (param.canWriteCompressed()) { param.compressionMode = ImageWriteParam.MODE_EXPLICIT; param.compressionQuality = 0.85f }
            ImageIO.createImageOutputStream(out).use { writer.output = it; writer.write(null, IIOImage(image, null, null), param) }
            writer.dispose()
            return out.toByteArray()
        }
    }

    /** Rows of equally wide panels separated by gutters inside a margin. */
    private fun grid(w: Int, h: Int, counts: List<Int>, margin: Int = 36, gutter: Int = 26): List<R> {
        val rowH = (h - 2 * margin - gutter * (counts.size - 1)) / counts.size
        return counts.flatMapIndexed { row, n ->
            val colW = (w - 2 * margin - gutter * (n - 1)) / n
            (0 until n).map { c -> R(margin + c * (colW + gutter), margin + row * (rowH + gutter), colW, rowH) }
        }
    }

    private fun draw(w: Int, h: Int, panels: List<R>, background: Color = Color.WHITE): Page = Page(w, h, background).also { p -> panels.forEach { p.art(it) } }

    private fun assertPanels(page: PanelPage, w: Int, h: Int, expected: List<R>, note: String = "") {
        assertEquals(w, page.width, note); assertEquals(h, page.height, note)
        assertEquals(expected.size, page.panels.size, "$note: panels ${page.panels} note '${page.note}'")
        for ((i, e) in expected.withIndex()) {
            val p = page.panels[i]
            val label = "$note panel $i of ${page.panels}"
            assertEquals(e.x.toDouble() / w, p.x, tolerance, label)
            assertEquals(e.y.toDouble() / h, p.y, tolerance, label)
            assertEquals(e.w.toDouble() / w, p.w, tolerance, label)
            assertEquals(e.h.toDouble() / h, p.h, tolerance, label)
        }
        assertTrue(page.confidence > 0.55, "$note: confidence ${page.confidence}")
    }

    private fun assertWhole(page: PanelPage, vararg notes: String) {
        assertTrue(page.panels.isEmpty(), "expected the page whole, got ${page.panels}")
        if (notes.isNotEmpty()) assertTrue(page.note in notes, "note '${page.note}' not in ${notes.toList()}")
        assertTrue(page.note.isNotEmpty())
    }

    @Test fun regularGridWithWhiteGutters() {
        val panels = grid(800, 1200, listOf(2, 2, 2))
        val p = draw(800, 1200, panels)
        assertPanels(PanelDetector.detect(p.jpeg()), 800, 1200, panels, "jpeg")
        assertPanels(PanelDetector.detect(p.png()), 800, 1200, panels, "png")
    }

    @Test fun regularGridWithBlackGutters() {
        val panels = grid(800, 1200, listOf(2, 3))
        assertPanels(PanelDetector.detect(draw(800, 1200, panels, Color.BLACK).jpeg()), 800, 1200, panels)
    }

    @Test fun unevenRows() {
        val panels = grid(800, 1200, listOf(2, 3, 1))
        assertPanels(PanelDetector.detect(draw(800, 1200, panels).jpeg()), 800, 1200, panels)
    }

    @Test fun tallPanelBesideAStack() {
        val left = R(36, 36, 360, 1128)
        val stack = (0..2).map { R(422, 36 + it * (356 + 30), 342, 356) }
        val tallLeft = listOf(left) + stack
        val a = PanelDetector.detect(draw(800, 1200, tallLeft).jpeg())
        assertPanels(a, 800, 1200, tallLeft, "tall on the left")
        val mirrored = stack.map { R(36, it.y, 342, 356) } + R(404, 36, 360, 1128)
        val b = PanelDetector.detect(draw(800, 1200, mirrored).jpeg())
        assertPanels(b, 800, 1200, mirrored, "tall on the right")
        // right-to-left: the tall one first when it is on the right, then the stack
        val rtl = PanelOrder.order(b.panels, rtl = true, wide = false)
        assertEquals(b.panels.last(), rtl.first())
        assertEquals(b.panels.take(3), rtl.drop(1))
    }

    @Test fun insetPanelInsideALargePanel() {
        val top = R(36, 36, 728, 700)
        val bottom = R(36, 762, 728, 402)
        val p = draw(800, 1200, listOf(top, bottom))
        // the inset: a bordered picture on top of the large panel's art
        p.rect(R(450, 70, 280, 220), Color.WHITE); p.art(R(458, 78, 264, 204))
        assertPanels(PanelDetector.detect(p.jpeg()), 800, 1200, listOf(top, bottom))
    }

    @Test fun splashPageIsShownWhole() {
        val p = Page(800, 1200, Color.WHITE).also { it.art(R(0, 0, 800, 1200)) }
        assertWhole(PanelDetector.detect(p.jpeg()), "splash")
    }

    @Test fun borderlessArtIsShownWhole() {
        val p = Page(800, 1200, Color.WHITE)
        val rnd = Random(3)
        p.g.color = Color(90, 70, 120)
        for (k in 0 until 4) p.g.fillOval(60 + rnd.nextInt(300), 80 + k * 270 + rnd.nextInt(40), 250 + rnd.nextInt(250), 190 + rnd.nextInt(40))
        p.g.color = Color(200, 90, 60)
        p.g.fillPolygon(intArrayOf(500, 760, 620), intArrayOf(500, 560, 900), 3)
        assertWhole(PanelDetector.detect(p.jpeg()))
    }

    @Test fun spreadWithAPanelAcrossTheMiddle() {
        val w = 1600; val h = 1000
        val across = R(36, 36, 1528, 380)
        val left = listOf(R(36, 442, 760, 250), R(36, 718, 760, 246))
        val right = listOf(R(822, 442, 742, 160), R(822, 628, 742, 160), R(822, 814, 742, 150))
        val expected = listOf(across) + left + right
        val page = PanelDetector.detect(draw(w, h, expected).jpeg())
        assertPanels(page, w, h, expected)
        // right to left: the right column is read before the left one, the panel across the middle stays first
        val rtl = PanelOrder.order(page.panels, rtl = true, wide = true)
        assertEquals(page.panels.first(), rtl.first())
        assertEquals(page.panels.drop(3), rtl.drop(1).take(3))
    }

    @Test fun spreadWithNothingAcrossReadsTheLeftPageWhole() {
        val w = 1600; val h = 1000
        val left = grid(780, h, listOf(2, 2), 36, 26)
        val right = left.map { R(it.x + 800, it.y, it.w, it.h) }
        val page = PanelDetector.detect(draw(w, h, left + right).jpeg())
        assertPanels(page, w, h, left + right)
        val rtl = PanelOrder.order(page.panels, rtl = true, wide = true)
        assertEquals(page.panels.drop(4).toSet(), rtl.take(4).toSet())
        assertEquals(page.panels[5], rtl[0]) // the top right panel of the right page
        assertEquals(page.panels.take(4).toSet(), rtl.drop(4).toSet())
        assertEquals(page.panels[1], rtl[4])
        // the same page read as a tall one goes row by row
        val row = PanelOrder.order(page.panels, rtl = false, wide = false)
        assertEquals(page.panels[0], row[0]); assertEquals(page.panels[4], row[2])
    }

    @Test fun colouredFlatBackground() {
        val panels = grid(800, 1200, listOf(2, 2, 1))
        val page = PanelDetector.detect(draw(800, 1200, panels, Color(236, 214, 150)).jpeg())
        assertPanels(page, 800, 1200, panels)
        val dark = PanelDetector.detect(draw(800, 1200, panels, Color(40, 70, 110)).png())
        assertPanels(dark, 800, 1200, panels, "dark blue")
    }

    @Test fun whiteInteriorsWithThinBordersDoNotSplit() {
        val panels = grid(800, 1200, listOf(2, 2))
        val p = Page(800, 1200, Color.WHITE)
        for ((i, r) in panels.withIndex()) {
            p.rect(r, Color.BLACK)
            p.rect(R(r.x + 3, r.y + 3, r.w - 6, r.h - 6), Color.WHITE)
            // a gap in the hand-drawn border, on a different side for each panel
            when (i % 4) { 0 -> p.rect(R(r.x + r.w - 3, r.y + 100, 3, 3), Color.WHITE); 1 -> p.rect(R(r.x + 80, r.y, 2, 3), Color.WHITE); 2 -> p.rect(R(r.x, r.y + 150, 3, 2), Color.WHITE); else -> p.rect(R(r.x + 200, r.y + r.h - 3, 3, 3), Color.WHITE) }
            // a balloon-like drawing: dark strokes and a filled figure, the rest of the interior stays white
            p.g.color = Color(40, 40, 40); p.g.stroke = BasicStroke(4f)
            p.g.drawOval(r.x + 50, r.y + 60, 220, 120); p.g.drawLine(r.x + 20, r.y + r.h - 40, r.x + r.w - 20, r.y + r.h - 90)
            p.g.fillOval(r.x + r.w / 2, r.y + r.h / 2, 120, 160)
        }
        assertPanels(PanelDetector.detect(p.jpeg()), 800, 1200, panels)
    }

    @Test fun aBridgeAcrossAGutterDoesNotJoinPanels() {
        val panels = grid(800, 1200, listOf(2, 2))
        val p = draw(800, 1200, panels)
        // a figure's arm crossing the vertical gutter of the top row
        val a = panels[0]; val b = panels[1]
        p.rect(R(a.x + a.w - 12, a.y + 130, b.x - a.x - a.w + 24, 14), Color(120, 80, 60))
        assertPanels(PanelDetector.detect(p.jpeg()), 800, 1200, panels)
    }

    @Test fun aSmallCaptionInTheGutterIsNotAPanel() {
        val panels = grid(800, 1200, listOf(2, 2))
        val p = draw(800, 1200, panels)
        p.g.color = Color.BLACK; p.g.fillRect(396, 590, 8, 8) // a speck between the rows
        p.g.fillRect(380, 1180, 40, 10)                     // a page number in the margin
        assertPanels(PanelDetector.detect(p.jpeg()), 800, 1200, panels)
    }

    @Test fun aNarrowStripBesideAPanelIsPartOfIt() {
        val main = R(36, 36, 664, 560)
        val strip = R(712, 36, 52, 560) // 6.5% of the page, a 12 px gutter away
        val bottom = R(36, 622, 728, 542)
        val page = PanelDetector.detect(draw(800, 1200, listOf(main, strip, bottom)).jpeg())
        assertPanels(page, 800, 1200, listOf(R(36, 36, 728, 560), bottom))
    }

    @Test fun aNarrowPanelStandingAloneStays() {
        val top = R(36, 36, 728, 500)
        val wide = R(36, 562, 664, 602)
        val narrow = R(726, 562, 38, 602) // a normal gutter (26 px) away from its neighbour
        val page = PanelDetector.detect(draw(800, 1200, listOf(top, wide, narrow)).jpeg())
        assertPanels(page, 800, 1200, listOf(top, wide, narrow))
    }

    @Test fun undecodableBytesGiveNoPanels() {
        for (bytes in listOf(ByteArray(0), ByteArray(500) { (it * 7).toByte() }, "not an image".toByteArray())) {
            val page = PanelDetector.detect(bytes)
            assertEquals(0, page.width); assertEquals(0, page.height)
            assertTrue(page.panels.isEmpty()); assertEquals("undecodable", page.note)
        }
        val broken = draw(400, 600, grid(400, 600, listOf(2, 2), 20, 14)).jpeg().let { it.copyOf(it.size / 3) }
        assertTrue(PanelDetector.detect(broken).panels.isEmpty())
    }

    // ---- reading order, on rectangles alone

    private fun r(x: Int, y: Int, w: Int, h: Int) = PanelRect(x / 100.0, y / 100.0, w / 100.0, h / 100.0)

    @Test fun orderGrid() {
        val a = r(0, 0, 48, 30); val b = r(52, 0, 48, 30); val c = r(0, 35, 48, 30); val d = r(52, 35, 48, 30)
        assertEquals(listOf(a, b, c, d), PanelOrder.order(listOf(d, b, a, c), rtl = false, wide = false))
        assertEquals(listOf(b, a, d, c), PanelOrder.order(listOf(d, b, a, c), rtl = true, wide = false))
        assertEquals(listOf(1, 0, 3, 2), PanelOrder.rtlIndices(listOf(a, b, c, d), false))
    }

    @Test fun orderTallPanelAndStack() {
        val tall = r(0, 0, 45, 100); val s1 = r(50, 0, 50, 30); val s2 = r(50, 35, 50, 30); val s3 = r(50, 70, 50, 30)
        assertEquals(listOf(tall, s1, s2, s3), PanelOrder.order(listOf(s3, tall, s1, s2), false, false))
        assertEquals(listOf(s1, s2, s3, tall), PanelOrder.order(listOf(tall, s1, s2, s3), true, false))
        val tallRight = r(55, 0, 45, 100); val l1 = r(0, 0, 50, 30); val l2 = r(0, 35, 50, 30); val l3 = r(0, 70, 50, 30)
        assertEquals(listOf(l1, l2, l3, tallRight), PanelOrder.order(listOf(tallRight, l3, l2, l1), false, false))
        assertEquals(listOf(tallRight, l1, l2, l3), PanelOrder.order(listOf(l1, l2, l3, tallRight), true, false))
        assertEquals(listOf(3, 0, 1, 2), PanelOrder.rtlIndices(listOf(l1, l2, l3, tallRight), false))
    }

    @Test fun orderSlightlyOverlappingBoxesStillSplitIntoRows() {
        val a = r(0, 0, 48, 33); val b = r(52, 0, 48, 33); val c = r(0, 32, 48, 33); val d = r(52, 32, 48, 33)
        assertEquals(listOf(a, b, c, d), PanelOrder.order(listOf(c, d, a, b), false, false))
    }

    @Test fun orderPinwheelFallsBackToTopThenX() {
        val a = r(0, 0, 60, 40); val b = r(62, 0, 38, 60); val c = r(40, 62, 60, 38); val d = r(0, 42, 38, 58)
        val out = PanelOrder.order(listOf(d, c, b, a), false, false)
        assertEquals(listOf(a, b), out.take(2))
        assertEquals(4, out.toSet().size)
    }

    @Test fun orderWideSpreadReadsTheLeftPageFirst() {
        val l1 = r(0, 0, 48, 30); val l2 = r(0, 35, 48, 60); val r1 = r(52, 0, 48, 60); val r2 = r(52, 65, 48, 30)
        // with equal rows a plain top-to-bottom order would interleave the pages; on a wide page it must not
        val ltr = PanelOrder.order(listOf(r2, l2, r1, l1), false, true)
        assertEquals(listOf(l1, l2, r1, r2), ltr)
        assertEquals(listOf(r1, r2, l1, l2), PanelOrder.order(listOf(l1, l2, r1, r2), true, true))
        val across = r(0, 0, 100, 30); val c1 = r(0, 35, 48, 60); val c2 = r(52, 35, 48, 60)
        assertEquals(listOf(across, c1, c2), PanelOrder.order(listOf(c2, c1, across), false, true))
    }

    @Test fun orderOfNothingAndOne() {
        assertTrue(PanelOrder.order(emptyList(), false, false).isEmpty())
        assertEquals(listOf(0), PanelOrder.rtlIndices(listOf(r(0, 0, 100, 100)), true))
    }
}
