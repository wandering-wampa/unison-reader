package dev.homescreenreader

import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/**
 * The rules of panel-by-panel comic reading that need no Android types. The web client writes the same rules in JavaScript
 * from the same description, under the same names: [stops], [step], [arrive]. A scene is what is on screen (one page or a
 * two-page spread, pages in reading order, the anchor first); a stop is one rectangle the reader is shown, identified by
 * `(page, index)` where `index` is the rectangle's index in the server's `panels` list of that page (never its position in
 * reading order), or -1 for "this whole page" inside a spread.
 */
object ComicPanelRules {
    /** What [step] answers when the move leaves the scene: the page turns. */
    const val TURN = -2
    /** The stop's index for a whole page inside a spread. */
    const val WHOLE_PAGE = -1
    /** The largest scale of a stop, as a multiple of the whole-page fit scale. */
    const val MAX_STOP_ZOOM = 8f
    /** The margin around a stop, as a fraction of the view's shorter side. */
    const val MARGIN = 0.04f

    /** A rectangle as fractions of its page, 0..1. */
    class Rect(val x: Float, val y: Float, val w: Float, val h: Float)

    /** What the server says of one page: `state` is "ready", "none" or "pending"; `panels` in left-to-right order; `rtl` the indices of `panels` in right-to-left order. */
    class PageData(val page: Int, val state: String, val panels: List<Rect>, val rtl: List<Int>)

    /** The answer for an issue. `complete` false means more is on its way; `enabled` false means the server has panels off. */
    class Panels(val enabled: Boolean, val complete: Boolean, val version: Int, val stamp: Long, val pages: List<PageData>) {
        /** A lookup by page number that is quick for a list of any length. */
        fun lookup(): (Int) -> PageData? { val by = pages.associateBy { it.page }; return { by[it] } }
    }

    class Stop(val page: Int, val index: Int, val rect: Rect)

    /** Reads the panels answer (or `panels.json`). Throws when the text is not an answer. */
    fun parse(json: String): Panels {
        val o = JSONObject(json)
        val arr = o.getJSONArray("pages")
        val pages = ArrayList<PageData>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            val rects = ArrayList<Rect>()
            val pa = p.optJSONArray("panels")
            if (pa != null) for (k in 0 until pa.length()) {
                val r = pa.optJSONArray(k)
                rects += if (r != null && r.length() >= 4) Rect(r.optDouble(0, 0.0).toFloat(), r.optDouble(1, 0.0).toFloat(), r.optDouble(2, 0.0).toFloat(), r.optDouble(3, 0.0).toFloat()) else Rect(0f, 0f, 0f, 0f)
            }
            val ra = p.optJSONArray("rtl")
            val order = ArrayList<Int>()
            if (ra != null) for (k in 0 until ra.length()) order += ra.optInt(k, -1)
            pages += PageData(p.optInt("page", i), p.optString("state"), rects, order)
        }
        return Panels(o.optBoolean("enabled", true), o.optBoolean("complete"), o.optInt("version"), o.optLong("stamp"), pages)
    }

    private fun valid(r: Rect) = r.w > 0f && r.h > 0f && r.x >= 0f && r.y >= 0f && r.x <= 1f && r.y <= 1f && r.x + r.w <= 1.0001f && r.y + r.h <= 1.0001f

    private fun isPermutation(order: List<Int>, n: Int) = order.size == n && order.toSet().let { s -> s.size == n && s.all { it in 0 until n } }

    /** The stops of one page in reading order; empty for a page that is not "ready" or has no usable rectangle. */
    private fun pageStops(d: PageData?, rtl: Boolean): List<Stop> {
        if (d == null || d.state != "ready" || d.panels.isEmpty()) return emptyList()
        val order = if (rtl && isPermutation(d.rtl, d.panels.size)) d.rtl else d.panels.indices.toList()
        return order.filter { valid(d.panels[it]) }.map { Stop(d.page, it, d.panels[it]) }
    }

    /**
     * The stops of a scene. No page with rectangles: empty (the scene is whole and steps as a page). A two-page scene where
     * one page has rectangles and the other has none: the page without gets one stop, the whole page, `(page, -1)`.
     */
    fun stops(scenePages: List<Int>, rtl: Boolean, pageData: (Int) -> PageData?): List<Stop> {
        val per = scenePages.map { pageStops(pageData(it), rtl) }
        if (per.all { it.isEmpty() }) return emptyList()
        val out = ArrayList<Stop>()
        for ((k, p) in scenePages.withIndex()) {
            if (per[k].isNotEmpty()) out += per[k] else out += Stop(p, WHOLE_PAGE, Rect(0f, 0f, 1f, 1f))
        }
        return out
    }

    /** From stop [at] by [dir] (+1 or -1): the new index, or [TURN] when [at] is -1 (whole) or the move would leave 0 until [count]. */
    fun step(count: Int, at: Int, dir: Int): Int = if (at in 0 until count && at + dir in 0 until count) at + dir else TURN

    /**
     * The stop a scene is arrived at: -1 (whole) with no stops or the mode off; the remembered stop's position
     * ([remembered], -1 when none or not in the list) when it is in the list; else the first stop going forward and the
     * last going backward.
     */
    fun arrive(count: Int, modeOn: Boolean, dir: Int, remembered: Int): Int = when {
        count <= 0 || !modeOn -> -1
        remembered in 0 until count -> remembered
        dir >= 0 -> 0
        else -> count - 1
    }

    /** The position of the stop `(page, index)` in [stops], or -1. */
    fun find(stops: List<Stop>, page: Int, index: Int): Int = stops.indexOfFirst { it.page == page && it.index == index }

    /**
     * The stop to enter at for a point on [page] at fractions ([fx], [fy]) of it: the stop of that page nearest the point
     * (one that holds it is at distance 0; of several, the smallest). A page with no stop gives the first. -1 with no stops.
     */
    fun nearest(stops: List<Stop>, page: Int, fx: Float, fy: Float): Int {
        if (stops.isEmpty()) return -1
        var best = -1; var bestD = Float.MAX_VALUE; var bestA = Float.MAX_VALUE
        for ((i, s) in stops.withIndex()) {
            if (s.page != page) continue
            val r = s.rect
            val dx = max(max(r.x - fx, fx - (r.x + r.w)), 0f); val dy = max(max(r.y - fy, fy - (r.y + r.h)), 0f)
            val d = dx * dx + dy * dy; val a = r.w * r.h
            if (d < bestD || (d == bestD && a < bestA)) { best = i; bestD = d; bestA = a }
        }
        return if (best >= 0) best else 0
    }

    /** Where a rectangle sits on screen: [scale] screen pixels per content unit and the offsets of the content's origin. */
    class Fit(val scale: Float, val tx: Float, val ty: Float)

    /**
     * The fit of the content rectangle (cx, cy, cw, ch) into a view of vw x vh: centred, scaled to fit inside the view less a
     * margin of 4 percent of its shorter side on every side, never more than 8 times [wholeScale] (the whole-page fit scale).
     * Nothing is clamped to the page's edges.
     */
    fun fit(cx: Float, cy: Float, cw: Float, ch: Float, vw: Float, vh: Float, wholeScale: Float): Fit {
        val m = MARGIN * min(vw, vh)
        val s = min(min((vw - 2 * m) / max(cw, 1e-6f), (vh - 2 * m) / max(ch, 1e-6f)), MAX_STOP_ZOOM * wholeScale)
        return Fit(s, vw / 2f - (cx + cw / 2f) * s, vh / 2f - (cy + ch / 2f) * s)
    }
}
