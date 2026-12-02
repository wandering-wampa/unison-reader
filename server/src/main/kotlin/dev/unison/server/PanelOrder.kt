package dev.unison.server

/**
 * The reading order of panel rectangles, from the rectangles alone: recursive cuts. A set is split into rows by horizontal lines that cross no
 * rectangle, else into columns by vertical lines that cross none, and each part is ordered the same way. A set that neither cut splits
 * (a pinwheel) is sorted by top, then by x. The rectangles are shrunk a few percent first, so boxes that overlap a little still split.
 */
object PanelOrder {
    private const val SHRINK = 0.04
    private const val ROW_TOLERANCE = 0.05
    private const val MIDDLE_FROM = 0.40
    private const val MIDDLE_TO = 0.60

    /** The rectangles in reading order; `rtl` reads each row from the right. `wide` is true for a page wider than tall (a double-page spread in one image). */
    fun order(panels: List<PanelRect>, rtl: Boolean, wide: Boolean): List<PanelRect> = indices(panels, rtl, wide).map { panels[it] }

    /** For a list already in left-to-right order: the indices of that list in right-to-left order. */
    fun rtlIndices(ltr: List<PanelRect>, wide: Boolean): List<Int> = indices(ltr, true, wide)

    private fun indices(p: List<PanelRect>, rtl: Boolean, wide: Boolean): List<Int> {
        val all = p.indices.toList()
        if (all.size <= 1) return all
        if (wide) {
            val cut = middleCut(p)
            if (cut != null) {
                val left = all.filter { p[it].x + p[it].w / 2 < cut }
                val right = all.filter { p[it].x + p[it].w / 2 >= cut }
                if (left.isNotEmpty() && right.isNotEmpty()) return (if (rtl) listOf(right, left) else listOf(left, right)).flatMap { arrange(p, it, rtl) }
            }
        }
        return arrange(p, all, rtl)
    }

    /** The x of the middle of the widest strip near the page's middle that no rectangle crosses, or null. */
    private fun middleCut(p: List<PanelRect>): Double? {
        val spans = p.map { shrunkX(it) }.filter { it.second > MIDDLE_FROM && it.first < MIDDLE_TO }.sortedBy { it.first }
        var best: Pair<Double, Double>? = null
        var at = MIDDLE_FROM
        fun gap(from: Double, to: Double) { if (to > from && (best == null || to - from > best!!.second - best!!.first)) best = from to to }
        for ((a, b) in spans) { gap(at, minOf(a, MIDDLE_TO)); at = maxOf(at, b) }
        gap(at, MIDDLE_TO)
        return best?.let { (it.first + it.second) / 2 }
    }

    private fun shrunkX(r: PanelRect) = (r.x + r.w * SHRINK) to (r.x + r.w * (1 - SHRINK))
    private fun shrunkY(r: PanelRect) = (r.y + r.h * SHRINK) to (r.y + r.h * (1 - SHRINK))

    /** The ids split at every line that crosses none of their (shrunk) intervals, in ascending order of the interval. */
    private fun groups(p: List<PanelRect>, ids: List<Int>, span: (PanelRect) -> Pair<Double, Double>): List<List<Int>> {
        val sorted = ids.sortedBy { span(p[it]).first }
        val out = ArrayList<MutableList<Int>>()
        var reach = Double.NEGATIVE_INFINITY
        for (i in sorted) {
            val (a, b) = span(p[i])
            if (out.isEmpty() || a >= reach) out.add(mutableListOf(i)) else out.last().add(i)
            reach = maxOf(reach, b)
        }
        return out
    }

    private fun arrange(p: List<PanelRect>, ids: List<Int>, rtl: Boolean): List<Int> {
        if (ids.size <= 1) return ids
        val rows = groups(p, ids, ::shrunkY)
        if (rows.size > 1) return rows.flatMap { arrange(p, it, rtl) }
        val cols = groups(p, ids, ::shrunkX)
        if (cols.size > 1) return (if (rtl) cols.reversed() else cols).flatMap { arrange(p, it, rtl) }
        // Neither cut splits the set: by top with a tolerance, then by x.
        val byTop = ids.sortedBy { p[it].y }
        val result = ArrayList<Int>()
        var row = ArrayList<Int>()
        var rowTop = 0.0
        fun flush() { result.addAll(if (rtl) row.sortedByDescending { p[it].x + p[it].w } else row.sortedBy { p[it].x }); row = ArrayList() }
        for (i in byTop) {
            if (row.isNotEmpty() && p[i].y - rowTop > ROW_TOLERANCE) flush()
            if (row.isEmpty()) rowTop = p[i].y
            row.add(i)
        }
        flush()
        return result
    }
}
