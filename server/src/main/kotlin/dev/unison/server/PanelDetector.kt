package dev.unison.server

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A rectangle in fractions of the page: the top-left corner, the width and the height, each 0..1. */
data class PanelRect(val x: Double, val y: Double, val w: Double, val h: Double)

/** What the detector says about one page. `panels` is in left-to-right reading order, and empty when the page is to be shown whole (`note` says why). */
class PanelPage(val width: Int, val height: Int, val panels: List<PanelRect>, val confidence: Double, val note: String)

/**
 * Panels found by classical image analysis. The page is read at about 1000 px on its long side. The background (the gutter colour: the colour of the
 * page's frame, white or black) is flooded in from the page's edges through channels at least five pixels wide, so a gap in a hand-drawn border
 * cannot let it into a panel; what the flood did not reach is panel. Its connected pieces, cut apart where only a thin bridge joins them, are the
 * panels. A page with fewer than two panels, or whose pieces are not rectangles, is shown whole: a wrong split is worse than none.
 */
object PanelDetector {
    const val VERSION = 1

    /** The long side the analysis works at. */
    internal const val WORK = 1000
    /** Readers that cannot subsample (WebP) would hold the whole bitmap: above this many pixels the page is not analysed. */
    internal const val MAX_UNSUBSAMPLED_PIXELS = 40_000_000L

    private const val TOLERANCE = 40
    /** The second try's tolerance: scanned pages darken towards their edges. */
    private const val LOOSE = 80
    /** A row or column this uniform is a line; one that stays uniform for more than this many pixels is a band of art. */
    private const val FLAT_TOLERANCE = 28
    private const val CONTRAST = 45
    private const val MAX_LINE = 14
    private const val EARLY = 0.9
    /** A rectangle narrower than this share of the page width, beside a neighbour, is part of that panel; the same for a short one above or below. */
    private const val STRIP_WIDE = 0.07
    private const val STRIP_HIGH = 0.05
    private const val STRIP_GAP = 0.02
    private const val PROBE = 2
    private const val OPEN = 2
    private const val MIN_CONFIDENCE = 0.6
    private const val MAX_PANELS = 16

    /** The panels of one page from its file bytes. Never throws: a page that cannot be decoded gives width 0, height 0, no panels and a note. */
    fun detect(bytes: ByteArray): PanelPage = try { analyse(decode(bytes)) } catch (e: Throwable) { PanelPage(0, 0, emptyList(), 0.0, "undecodable") }

    /** A page read at working size: the real pixel size, and the pixels of the working copy (null with a note when there are none). */
    internal class Decoded(val width: Int, val height: Int, val w: Int, val h: Int, val rgb: IntArray?, val note: String)

    internal fun decode(bytes: ByteArray): Decoded {
        val input = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return Decoded(0, 0, 0, 0, null, "undecodable")
        input.use {
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) return Decoded(0, 0, 0, 0, null, "undecodable")
            val reader = readers.next()
            try {
                reader.setInput(input, true, true)
                val w0 = reader.getWidth(0)
                val h0 = reader.getHeight(0)
                if (w0 <= 0 || h0 <= 0) return Decoded(0, 0, 0, 0, null, "undecodable")
                val format = reader.formatName.lowercase()
                if (format != "jpeg" && format != "png" && w0.toLong() * h0 > MAX_UNSUBSAMPLED_PIXELS) return Decoded(w0, h0, 0, 0, null, "too large")
                val step = (max(w0, h0) / WORK).coerceAtLeast(1)
                val param = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                val read = reader.read(0, param)
                val scale = min(1.0, WORK.toDouble() / max(read.width, read.height))
                val w = max(1, Math.round(read.width * scale).toInt())
                val h = max(1, Math.round(read.height * scale).toInt())
                val rgb = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
                val g = rgb.createGraphics()
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g.drawImage(read, 0, 0, w, h, java.awt.Color.WHITE, null)
                } finally { g.dispose() }
                return Decoded(w0, h0, w, h, rgb.getRGB(0, 0, w, h, null, 0, w), "")
            } finally { reader.dispose() }
        }
    }

    internal fun analyse(d: Decoded): PanelPage {
        val rgb = d.rgb ?: return PanelPage(d.width, d.height, emptyList(), 0.0, d.note)
        if (d.w < 120 || d.h < 120) return PanelPage(d.width, d.height, emptyList(), 0.0, "tiny")
        var best: Result? = null
        val found = candidates(rgb, d.w, d.h)
        var strictCount = -1
        // the page frame's colour first, then white, then black
        search@ for (colour in found.filter { it != 0xFFFFFF && it != 0x000000 } + found.filter { it == 0xFFFFFF || it == 0x000000 }) for (tolerance in intArrayOf(TOLERANCE, LOOSE)) {
            val background = ByteArray(d.w * d.h) { if (distance(rgb[it], colour) <= tolerance) 1 else 0 }
            val count = background.sumOf { it.toInt() }
            // the loose mask is the strict one when no pixel lies between the two tolerances
            if (tolerance == LOOSE && count == strictCount) continue
            if (tolerance == TOLERANCE) strictCount = count
            // the widest probe never reaches more than the thinnest: when even that finds no gutter, none of them will
            if (flood(background, d.w, d.h).sumOf { it.toInt() } < d.w.toLong() * d.h * 0.02) continue
            var lastGutter = -1L
            for (probe in intArrayOf(PROBE, 1, 0)) {
                val r = segment(rgb, d.w, d.h, colour, background, tolerance, probe, lastGutter)
                if (r == null) continue
                lastGutter = r.gutter
                val b = best
                if (b == null || r.better(b)) best = r
                // a clean result from the setting that is preferred most is final
                if (r.panels.isNotEmpty() && r.confidence >= EARLY && tolerance == TOLERANCE && probe == PROBE) { best = r; break@search }
            }
        }
        if (best == null) best = none("splash", 0.0, 0.0)
        val r = best!!
        val wide = d.width > d.height
        return if (r.panels.isEmpty()) PanelPage(d.width, d.height, emptyList(), r.confidence, r.note)
        else PanelPage(d.width, d.height, PanelOrder.order(r.panels, rtl = false, wide = wide), r.confidence, "")
    }

    // ---- the result of one try

    private class Result(val panels: List<PanelRect>, val confidence: Double, val note: String, val rank: Double, val gutter: Long = 0) {
        fun better(o: Result) = rank > o.rank
    }

    private class Box(var x0: Int, var y0: Int, var x1: Int, var y1: Int, var pixels: Int) {
        val w get() = x1 - x0 + 1
        val h get() = y1 - y0 + 1
        val area get() = w.toLong() * h
        fun union(o: Box) { x0 = min(x0, o.x0); y0 = min(y0, o.y0); x1 = max(x1, o.x1); y1 = max(y1, o.y1); pixels += o.pixels }
        fun intersection(o: Box): Long {
            val iw = min(x1, o.x1) - max(x0, o.x0) + 1
            val ih = min(y1, o.y1) - max(y0, o.y0) + 1
            return if (iw <= 0 || ih <= 0) 0 else iw.toLong() * ih
        }
    }

    // ---- gutter colours

    private fun candidates(rgb: IntArray, w: Int, h: Int): List<Int> {
        val list = arrayListOf(0xFFFFFF, 0x000000)
        val t = max(2, (min(w, h) * 0.015).toInt())
        val hist = HashMap<Int, Int>()
        var n = 0
        fun at(x: Int, y: Int) = rgb[y * w + x] and 0xFFFFFF
        fun add(x: Int, y: Int) { val c = at(x, y); hist.merge(((c shr 20) and 15) shl 8 or (((c shr 12) and 15) shl 4) or ((c shr 4) and 15), 1, Int::plus); n++ }
        for (y in 0 until h) for (x in 0 until w) if (x < t || y < t || x >= w - t || y >= h - t) add(x, y)
        val top = hist.maxByOrNull { it.value } ?: return list
        if (top.value < n * 0.5) return list
        var sr = 0L; var sg = 0L; var sb = 0L; var m = 0
        for (y in 0 until h) for (x in 0 until w) if (x < t || y < t || x >= w - t || y >= h - t) {
            val c = at(x, y)
            val key = ((c shr 20) and 15) shl 8 or (((c shr 12) and 15) shl 4) or ((c shr 4) and 15)
            if (key == top.key) { sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; m++ }
        }
        if (m == 0) return list
        val mean = ((sr / m).toInt() shl 16) or ((sg / m).toInt() shl 8) or (sb / m).toInt()
        var inside = 0
        for (y in 0 until h) for (x in 0 until w) if ((x < t || y < t || x >= w - t || y >= h - t) && distance(at(x, y), mean) <= TOLERANCE) inside++
        if (inside < n * 0.6) return list
        if (list.none { distance(it, mean) <= 24 }) list.add(mean)
        return list
    }

    private fun distance(a: Int, b: Int) = max(abs(((a shr 16) and 255) - ((b shr 16) and 255)), max(abs(((a shr 8) and 255) - ((b shr 8) and 255)), abs((a and 255) - (b and 255))))

    // ---- binary masks (1 = set); outside the page counts as set when eroding

    /** Set where every pixel within `r` (a square) is set. */
    private fun erode(m: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        if (r <= 0) return m.copyOf()
        val horizontal = ByteArray(w * h)
        val pre = IntArray(w + 1)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) pre[x + 1] = pre[x] + (1 - m[row + x])
            for (x in 0 until w) horizontal[row + x] = if (pre[min(x + r + 1, w)] - pre[max(x - r, 0)] == 0) 1 else 0
        }
        val out = ByteArray(w * h)
        val zeros = IntArray(w)
        for (y in 0 until min(r, h)) for (x in 0 until w) zeros[x] += 1 - horizontal[y * w + x]
        for (y in 0 until h) {
            val add = y + r
            if (add < h) for (x in 0 until w) zeros[x] += 1 - horizontal[add * w + x]
            val drop = y - r - 1
            if (drop >= 0) for (x in 0 until w) zeros[x] -= 1 - horizontal[drop * w + x]
            val row = y * w
            for (x in 0 until w) out[row + x] = if (zeros[x] == 0) 1 else 0
        }
        return out
    }

    private fun invert(m: ByteArray) = ByteArray(m.size) { (1 - m[it]).toByte() }

    /** Set where any pixel within `r` is set (the page's outside does not count). */
    private fun dilate(m: ByteArray, w: Int, h: Int, r: Int) = invert(erode(invert(m), w, h, r))

    /** The mask with what is thinner than 2r+1 px removed. */
    private fun open(m: ByteArray, w: Int, h: Int, r: Int) = dilate(erode(m, w, h, r), w, h, r)

    /** The pixels reachable from the page's edge through set pixels (4-connected). */
    private fun flood(m: ByteArray, w: Int, h: Int): ByteArray {
        val seen = ByteArray(w * h)
        val queue = IntArray(w * h)
        var head = 0; var tail = 0
        fun push(i: Int) { if (m[i].toInt() == 1 && seen[i].toInt() == 0) { seen[i] = 1; queue[tail++] = i } }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (head < tail) {
            val i = queue[head++]
            val x = i % w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (i >= w) push(i - w)
            if (i < w * (h - 1)) push(i + w)
        }
        return seen
    }

    // ---- one try: a gutter colour and a probe thickness

    private fun segment(rgb: IntArray, w: Int, h: Int, colour: Int, background: ByteArray, tolerance: Int, probe: Int, lastGutter: Long): Result? {
        val whole = w.toLong() * h
        val reached0 = flood(erode(background, w, h, probe), w, h)
        val grown = dilate(reached0, w, h, probe)
        val reached = ByteArray(w * h) { (grown[it].toInt() and background[it].toInt()).toByte() }
        // the flood's own pixels count even where the dilation (limited to background) misses an edge pixel
        for (i in reached.indices) if (reached0[i].toInt() == 1) reached[i] = 1
        var gutter = 0L
        for (b in reached) gutter += b
        // the same gutters as the probe before it, and the same opening: the same answer
        if (probe == 0 && gutter == lastGutter) return null
        if (gutter < whole * 0.02) return none("splash", 0.0, 0.0, gutter)
        val panelMask = invert(reached)
        var ink = 0L
        for (b in panelMask) ink += b
        if (ink < whole * 0.02) return none("blank", 0.0, 0.0, gutter)
        val opened = open(panelMask, w, h, if (probe >= 2) OPEN else 1)

        // connected pieces
        val label = IntArray(w * h)
        val pieces = ArrayList<Box>()
        val queue = IntArray(w * h)
        for (start in 0 until w * h) {
            if (opened[start].toInt() == 0 || label[start] != 0) continue
            val id = pieces.size + 1
            var head = 0; var tail = 0
            label[start] = id; queue[tail++] = start
            val box = Box(w, h, 0, 0, 0)
            while (head < tail) {
                val i = queue[head++]
                val x = i % w; val y = i / w
                box.pixels++
                if (x < box.x0) box.x0 = x
                if (x > box.x1) box.x1 = x
                if (y < box.y0) box.y0 = y
                if (y > box.y1) box.y1 = y
                if (x > 0 && opened[i - 1].toInt() == 1 && label[i - 1] == 0) { label[i - 1] = id; queue[tail++] = i - 1 }
                if (x < w - 1 && opened[i + 1].toInt() == 1 && label[i + 1] == 0) { label[i + 1] = id; queue[tail++] = i + 1 }
                if (y > 0 && opened[i - w].toInt() == 1 && label[i - w] == 0) { label[i - w] = id; queue[tail++] = i - w }
                if (y < h - 1 && opened[i + w].toInt() == 1 && label[i + w] == 0) { label[i + w] = id; queue[tail++] = i + w }
            }
            pieces.add(box)
        }
        if (pieces.isEmpty()) return none("blank", 0.0, 0.0, gutter)

        // split a piece where only a thin bridge joins its parts
        val minSide = max(5.0, 0.012 * max(w, h))
        val leaves = ArrayList<Box>()
        for ((index, piece) in pieces.withIndex()) {
            if (piece.area < whole * 0.02) { leaves.add(piece); continue }
            split(label, rgb, w, index + 1, piece, true, leaves)
        }
        val small = leaves.filter { it.area < whole * 0.012 }
        var boxes = leaves.filter { it.area >= whole * 0.012 }.map { Box(it.x0, it.y0, it.x1, it.y1, it.pixels) }
        if (boxes.isEmpty()) return none("unsure", 0.0, 0.0, gutter)

        // a small piece next to a panel (a caption or a sound effect in the gutter) joins it when that hardly grows the panel; otherwise it is dropped
        val reach = max(3.0, 0.012 * max(w, h)).toInt()
        for (s in small) {
            if (s.area < whole * 0.0015) continue
            val near = boxes.filter { gap(it, s) <= reach }.minByOrNull { gap(it, s) } ?: continue
            val grown2 = Box(min(near.x0, s.x0), min(near.y0, s.y0), max(near.x1, s.x1), max(near.y1, s.y1), 0)
            if (grown2.w <= near.w * 1.06 + minSide && grown2.h <= near.h * 1.06 + minSide) near.union(s)
        }

        // boxes that overlap much become one, a box wholly inside another is absorbed
        boxes = mergeOverlaps(boxes)
        snap(boxes, w, h)
        boxes = mergeOverlaps(boxes)
        boxes = mergeStrips(boxes, w, h)

        // judge
        val rectangularity = boxes.sumOf { it.pixels.toDouble() } / boxes.sumOf { it.area.toDouble() }
        var heavy = 0
        var covered = 0L
        val inside = ByteArray(w * h)
        for ((i, a) in boxes.withIndex()) {
            for (j in i + 1 until boxes.size) {
                val b = boxes[j]
                if (a.intersection(b) > 0.25 * min(a.area, b.area)) heavy++
            }
            for (y in a.y0..a.y1) java.util.Arrays.fill(inside, y * w + a.x0, y * w + a.x1 + 1, 1)
        }
        for (b in inside) covered += b
        var outside = 0L
        for (i in 0 until w * h) if (panelMask[i].toInt() == 1 && inside[i].toInt() == 0) outside++
        val inkOutside = outside.toDouble() / ink
        val biggest = boxes.maxOf { it.area }.toDouble() / whole
        val gutterScore = gutterScore(boxes, reached, w, h)
        val rectScore = ((rectangularity - 0.6) / 0.35).coerceIn(0.0, 1.0)
        val inkScore = (1 - inkOutside / 0.15).coerceIn(0.0, 1.0)
        val confidence = (0.45 * rectScore + 0.3 * gutterScore + 0.25 * inkScore).coerceIn(0.0, 1.0)
        val list = boxes.map { PanelRect(it.x0.toDouble() / w, it.y0.toDouble() / h, it.w.toDouble() / w, it.h.toDouble() / h) }

        val note = when {
            boxes.size < 2 -> if (biggest >= 0.6) "splash" else "unsure"
            biggest >= 0.8 -> "splash"
            boxes.size > MAX_PANELS -> "unsure"
            rectangularity < 0.8 -> "borderless"
            heavy >= max(1, boxes.size / 4) -> "unsure"
            inkOutside > 0.15 -> "unsure"
            covered < whole * 0.35 -> "unsure"
            confidence < MIN_CONFIDENCE -> "unsure"
            else -> ""
        }
        return if (note.isEmpty()) Result(list, confidence, "", 1 + confidence + 0.03 * probe + (if (tolerance == TOLERANCE) 0.03 else 0.0), gutter) else none(note, confidence, confidence * 0.5, gutter)
    }

    private fun none(note: String, confidence: Double, rank: Double, gutter: Long = 0) = Result(emptyList(), confidence, note, rank, gutter)

    private fun gap(a: Box, b: Box): Int {
        val dx = max(0, max(a.x0, b.x0) - min(a.x1, b.x1))
        val dy = max(0, max(a.y0, b.y0) - min(a.y1, b.y1))
        return max(dx, dy)
    }

    /** XY-cut inside one piece: rows (then columns) that are nearly all background, away from the piece's sides, are cut. Leaves keep their pixel counts. */
    private fun split(label: IntArray, rgb: IntArray, w: Int, id: Int, region: Box, rows: Boolean, out: MutableList<Box>) {
        val tight = tighten(label, w, id, region)
        if (tight == null) return
        for (attempt in 0..1) {
            val byRows = if (attempt == 0) rows else !rows
            val cuts = findCuts(label, rgb, w, id, tight, byRows)
            if (cuts.isNotEmpty()) {
                var from = if (byRows) tight.y0 else tight.x0
                val end = if (byRows) tight.y1 else tight.x1
                val parts = ArrayList<Box>()
                for ((a, b) in cuts + listOf((end + 1) to (end + 1))) {
                    if (a - 1 >= from) parts.add(if (byRows) Box(tight.x0, from, tight.x1, a - 1, 0) else Box(from, tight.y0, a - 1, tight.y1, 0))
                    from = b + 1
                }
                for (p in parts) split(label, rgb, w, id, p, byRows, out)
                return
            }
        }
        out.add(tight)
    }

    /** The region cut to the piece's own pixels, with their count. */
    private fun tighten(label: IntArray, w: Int, id: Int, r: Box): Box? {
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = -1; var y1 = -1; var n = 0
        for (y in r.y0..r.y1) { val row = y * w; for (x in r.x0..r.x1) if (label[row + x] == id) { n++; if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y } }
        return if (n == 0) null else Box(x0, y0, x1, y1, n)
    }

    private fun findCuts(label: IntArray, rgb: IntArray, w: Int, id: Int, r: Box, byRows: Boolean): List<Pair<Int, Int>> {
        val length = if (byRows) r.h else r.w
        val across = if (byRows) r.w else r.h
        if (length < 24 || across < 24) return emptyList()
        val count = IntArray(length)
        val edgeHit = BooleanArray(length)
        val flat = BooleanArray(length)
        val rowMean = IntArray(length)
        val margin = (across * 0.05).toInt().coerceAtLeast(2)
        for (a in 0 until length) {
            var sr = 0; var sg = 0; var sb = 0
            for (b in 0 until across) {
                val x = if (byRows) r.x0 + b else r.x0 + a
                val y = if (byRows) r.y0 + a else r.y0 + b
                val c = rgb[y * w + x]
                sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255
                if (label[y * w + x] == id) { count[a]++; if (b < margin || b >= across - margin) edgeHit[a] = true }
            }
            val mean = ((sr / across) shl 16) or ((sg / across) shl 8) or (sb / across)
            rowMean[a] = mean
            var near = 0
            for (b in 0 until across) {
                val x = if (byRows) r.x0 + b else r.x0 + a
                val y = if (byRows) r.y0 + a else r.y0 + b
                if (distance(rgb[y * w + x], mean) <= FLAT_TOLERANCE) near++
            }
            flat[a] = near >= across * 0.94
        }
        val background = BooleanArray(length) { count[it] <= across * 0.03 && !edgeHit[it] }
        // a flat line across the whole piece (a thin drawn gutter or border) is a cut too, but a long flat band is just art
        val line = BooleanArray(length) { flat[it] && !background[it] }
        var i = 0
        while (i < length) {
            if (!line[i]) { i++; continue }
            var j = i
            while (j + 1 < length && line[j + 1]) j++
            // it must also stand out from the picture beside it on at least one side
            val before = rowMean[max(0, i - 3)]; val after = rowMean[min(length - 1, j + 3)]
            val own = rowMean[(i + j) / 2]
            if (j - i + 1 > MAX_LINE || (distance(own, before) < CONTRAST && distance(own, after) < CONTRAST)) for (k in i..j) line[k] = false
            i = j + 1
        }
        val clear = BooleanArray(length) { background[it] || line[it] }
        val minRun = max(4, (length * 0.006).toInt())
        val side = max(6, (length * 0.04).toInt())
        val cuts = ArrayList<Pair<Int, Int>>()
        var a = 0
        while (a < length) {
            if (!clear[a]) { a++; continue }
            var b = a
            while (b + 1 < length && clear[b + 1]) b++
            val hasBackground = (a..b).any { background[it] }
            // the cut must leave something worth having on both sides
            if (b - a + 1 >= (if (hasBackground) minRun else 2) && a >= side && b < length - side) {
                val o = if (byRows) r.y0 else r.x0
                cuts.add((a + o) to (b + o))
            }
            a = b + 1
        }
        return cuts
    }

    /** A narrow strip standing right beside a panel (or a short one right above or below it) is a piece of that panel, not a stop of its own. */
    private fun mergeStrips(input: List<Box>, w: Int, h: Int): List<Box> {
        val boxes = input.toMutableList()
        var changed = true
        while (changed && boxes.size > 1) {
            changed = false
            for (s in boxes) {
                val vertical = s.w < w * STRIP_WIDE
                val horizontal = s.h < h * STRIP_HIGH
                val near = boxes.filter { n ->
                    n !== s && n.area > s.area && when {
                        vertical && overlap(s.y0, s.y1, n.y0, n.y1) >= 0.8 * s.h && gapBetween(s.x0, s.x1, n.x0, n.x1) <= w * STRIP_GAP -> true
                        horizontal && overlap(s.x0, s.x1, n.x0, n.x1) >= 0.8 * s.w && s.w >= 0.8 * n.w && s.w <= 1.25 * n.w && gapBetween(s.y0, s.y1, n.y0, n.y1) <= h * STRIP_GAP * 0.5 -> true
                        else -> false
                    }
                }.minByOrNull { n -> if (vertical && overlap(s.y0, s.y1, n.y0, n.y1) >= 0.8 * s.h) gapBetween(s.x0, s.x1, n.x0, n.x1) else gapBetween(s.y0, s.y1, n.y0, n.y1) } ?: continue
                near.union(s); boxes.remove(s); changed = true; break
            }
        }
        return boxes
    }

    private fun overlap(a0: Int, a1: Int, b0: Int, b1: Int) = max(0, min(a1, b1) - max(a0, b0) + 1)
    private fun gapBetween(a0: Int, a1: Int, b0: Int, b1: Int) = max(0, max(a0, b0) - min(a1, b1) - 1)

    private fun mergeOverlaps(input: List<Box>): List<Box> {
        val boxes = input.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            loop@ for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val a = boxes[i]; val b = boxes[j]
                if (a.intersection(b) >= 0.5 * min(a.area, b.area)) {
                    a.union(b); boxes.removeAt(j); changed = true; break@loop
                }
            }
        }
        return boxes
    }

    /** Edges that are almost aligned become equal, moving outwards so nothing is cut. */
    private fun snap(boxes: List<Box>, w: Int, h: Int) {
        val tx = max(2, (w * 0.012).toInt()); val ty = max(2, (h * 0.012).toInt())
        fun cluster(values: List<Int>, tol: Int, outward: (List<Int>) -> Int): Map<Int, Int> {
            val sorted = values.distinct().sorted()
            val map = HashMap<Int, Int>()
            var group = ArrayList<Int>()
            fun close() { if (group.isNotEmpty()) { val v = outward(group); group.forEach { map[it] = v } } }
            for (v in sorted) { if (group.isNotEmpty() && v - group.last() > tol) { close(); group = ArrayList() }; group.add(v) }
            close()
            return map
        }
        val l = cluster(boxes.map { it.x0 }, tx) { it.min() }
        val r = cluster(boxes.map { it.x1 }, tx) { it.max() }
        val t = cluster(boxes.map { it.y0 }, ty) { it.min() }
        val b = cluster(boxes.map { it.y1 }, ty) { it.max() }
        for (box in boxes) { box.x0 = l.getValue(box.x0); box.x1 = r.getValue(box.x1); box.y0 = t.getValue(box.y0); box.y1 = b.getValue(box.y1) }
    }

    /** How much of the strip just outside each panel's sides is flooded background: the gutters round the panels are flat and continuous. */
    private fun gutterScore(boxes: List<Box>, reached: ByteArray, w: Int, h: Int): Double {
        var seen = 0L; var good = 0L
        for (b in boxes) {
            for (d in 1..2) {
                for (x in b.x0..b.x1) {
                    if (b.y0 - d >= 0) { seen++; good += reached[(b.y0 - d) * w + x] }
                    if (b.y1 + d < h) { seen++; good += reached[(b.y1 + d) * w + x] }
                }
                for (y in b.y0..b.y1) {
                    if (b.x0 - d >= 0) { seen++; good += reached[y * w + b.x0 - d] }
                    if (b.x1 + d < w) { seen++; good += reached[y * w + b.x1 + d] }
                }
            }
        }
        return if (seen == 0L) 0.0 else good.toDouble() / seen
    }
}
