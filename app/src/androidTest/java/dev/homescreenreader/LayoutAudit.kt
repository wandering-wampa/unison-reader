package dev.homescreenreader

import android.graphics.Insets
import android.graphics.Rect
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebView
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/**
 * The layout rules of the audit (`-e mode layout`, see `LayoutChecks`), applied to the view trees of the windows showing.
 * No device access: it only reads views, so it can be given any tree. Rules, by the name printed in a failure line:
 *
 *  - `one-line`: a label that must be on one line has `lineCount > 1`. Recognised from outside by: a `Button` (every button and
 *    every chip and sub-view tab is a MaterialButton made by `BookishUi.button`); a bottom-bar label (a TextView whose parent is a
 *    clickable column with the same text as its content description, `MainActivity.bottomBar`); a caption (`BookishUi.caption`
 *    is the only text with letter spacing .13: the top-bar and page-header captions and the section heads); a counter (text that
 *    is a number and one word, such as "12 books", `MainActivity.sectionHead`).
 *  - `text-cut`: a line ellipsized, a line wider than the room it has, text longer than its last allowed line, or a text layout
 *    taller than the room the view has for it. Unless an entry of [allowed] says it may.
 *  - `out-of-bounds`: a text or control beyond the screen's width, beyond its parent's width, under a system bar or cutout, or
 *    (outside a vertical scroller) beyond the screen's height.
 *  - `overlap`: two clickable views, neither an ancestor of the other, whose visible rectangles intersect by more than 2 dp both ways.
 *  - `tap-target`: a clickable view under 48 dp in width or height (its own size, unless its parent has a TouchDelegate).
 *
 * Views below the fold of a scroller are audited too (their layout does not depend on the scroll position): sizes and lines
 * use the view's own rectangle, and overlap uses the unclipped rectangles of two views in the same scroller and the visible
 * ones otherwise.
 */
class LayoutAudit(
    private val density: Float,
    private val screenW: Int,
    private val screenH: Int,
    /** True when a text is library data (a title, author, series, narrator, genre, chapter or name the audit fetched). */
    private val isLibraryText: (String) -> Boolean,
) {
    class Failure(val rule: String, val what: String)

    class Node(
        val view: View, val rect: Rect, val parentRect: Rect?, val scrollH: Boolean, val scrollV: Boolean,
        val group: View?, val window: Int, val insets: Insets,
    )

    /**
     * A finding that is allowed, and why. Written here, never skipped quietly: `applies(node, other)` is given the view that
     * failed (and, for an overlap, the other view).
     */
    class Allowed(val rules: Set<String>, val reason: String, val date: String, val applies: (Node, View?) -> Boolean)

    val allowed: List<Allowed> = listOf(
        Allowed(
            setOf("text-cut"),
            "a book, series, author, narrator, genre, chapter or other text that comes from the library has no natural limit and may ellipsize or wrap to a cut line",
            "2026-12-01",
        ) { n, _ -> (n.view as? TextView)?.let { isLibraryText(norm(it.text)) } == true },
        Allowed(
            setOf("out-of-bounds"),
            "a row of chips or tabs inside a horizontal scroller is meant to run past the edge and scroll sideways",
            "2026-12-01",
        ) { n, _ -> n.scrollH },
        Allowed(
            setOf("overlap"),
            "the ebook reader's page is a WebView that fills the screen under the controls drawn over it",
            "2026-12-01",
        ) { n, o -> n.view is WebView || o is WebView },
    )

    /** How many findings each allowed entry excused in this audit, by its reason. */
    val excused = LinkedHashMap<String, Int>()

    private fun norm(cs: CharSequence?): String = cs?.toString()?.replace(' ', ' ')?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    private fun dp(px: Int) = String.format(Locale.ROOT, "%.1f", px / density)
    private fun dp(px: Float) = String.format(Locale.ROOT, "%.1f", px / density)
    private val bigger = (48 * density).toInt()
    private val twoDp = (2 * density).toInt().coerceAtLeast(1)

    private fun name(v: View): String {
        val t = (v as? TextView)?.takeIf { it !is EditText }?.let { norm(it.text) }
        val d = v.contentDescription?.toString()?.let { norm(it) }
        return buildString {
            append(v.javaClass.simpleName)
            if (!t.isNullOrBlank()) append(" \"").append(t.take(60)).append('"')
            if (!d.isNullOrBlank() && d != t) append(" [description \"").append(d.take(50)).append("\"]")
        }
    }

    /** The plain `View` a sheet or dialog dims the screen with and takes a tap outside the sheet on: it is meant to cover the whole screen and lie under the sheet. */
    private fun isScrim(v: View) = v.javaClass == View::class.java && v.width >= screenW * 0.9 && v.height >= screenH * 0.5

    private fun isVerticalScroller(v: View) = v is ScrollView || v is androidx.core.widget.NestedScrollView || v is AbsListView

    private fun collect(root: View, window: Int, out: MutableList<Node>) {
        val insets = root.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) ?: Insets.NONE
        fun walk(v: View, parentRect: Rect?, scrollH: Boolean, scrollV: Boolean, group: View?, alpha: Float) {
            if (v.visibility != View.VISIBLE) return
            val a = alpha * v.alpha
            val xy = IntArray(2); v.getLocationOnScreen(xy)
            val rect = Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
            if (v.width > 0 && v.height > 0 && v.isLaidOut && a > 0.02f && !isScrim(v)) out.add(Node(v, rect, parentRect, scrollH, scrollV, group, window, insets))
            if (v is ViewGroup && v !is WebView) {
                val h = v is HorizontalScrollView
                val vs = isVerticalScroller(v)
                for (i in 0 until v.childCount) walk(v.getChildAt(i), rect, scrollH || h, scrollV || vs, if (h || vs) v else group, a)
            }
        }
        walk(root, null, false, false, null, 1f)
    }

    private fun isAncestor(a: View, b: View): Boolean {
        var p = b.parent
        while (p != null) { if (p === a) return true; p = p.parent }
        return false
    }

    /** What a view that must be on one line is, or null when it has no such need. */
    private fun oneLineKind(n: Node, tv: TextView): String? {
        val text = norm(tv.text)
        val parent = tv.parent as? ViewGroup
        return when {
            tv is Button -> if (generateSequence(tv.parent) { it.parent }.take(3).any { it is HorizontalScrollView }) "chip or tab" else "button"
            parent != null && parent.isClickable && !parent.contentDescription.isNullOrBlank() && norm(parent.contentDescription) == text -> "bottom-bar label"
            Math.abs(tv.letterSpacing - 0.13f) < 0.006f -> "caption"
            Regex("^\\d[\\d.,]*\\s\\p{L}+$").matches(text) -> "counter"
            Regex("^\\d+(-\\d+)? / \\d+$").matches(text) -> "counter"
            else -> null
        }
    }

    fun audit(roots: List<View>): List<Failure> {
        val nodes = ArrayList<Node>()
        roots.forEachIndexed { i, r -> collect(r, i, nodes) }
        val out = ArrayList<Failure>()
        fun fail(rule: String, n: Node, other: View?, what: String) {
            val excuse = allowed.firstOrNull { rule in it.rules && it.applies(n, other) }
            if (excuse != null) { excused[excuse.reason] = (excused[excuse.reason] ?: 0) + 1; return }
            out.add(Failure(rule, what))
        }

        for (n in nodes) {
            val v = n.view
            val tv = v as? TextView
            val hasText = tv != null && v !is EditText && !tv.text.isNullOrBlank() && tv.layout != null
            val clickable = v.isClickable && v !is WebView

            if (tv != null && hasText) {
                val layout = tv.layout
                // one-line
                val kind = oneLineKind(n, tv)
                if (kind != null && tv.lineCount > 1)
                    fail("one-line", n, null, "${name(v)} is a $kind and has ${tv.lineCount} lines (${dp(tv.width)} x ${dp(tv.height)} dp, text ${dp(tv.textSize)} dp)")
                // text-cut
                val room = tv.width - tv.compoundPaddingLeft - tv.compoundPaddingRight
                val roomHeight = tv.height - tv.compoundPaddingTop - tv.compoundPaddingBottom
                var ellipsis = -1
                for (line in 0 until layout.lineCount) if (layout.getEllipsisCount(line) > 0) { ellipsis = line; break }
                if (ellipsis >= 0) {
                    fail("text-cut", n, null, "${name(v)} is ellipsized on line ${ellipsis + 1} of ${layout.lineCount} (${layout.getEllipsisCount(ellipsis)} characters hidden, ${dp(tv.width)} x ${dp(tv.height)} dp)")
                } else if (tv.ellipsize != TextUtils.TruncateAt.MARQUEE) {
                    val last = layout.lineCount - 1
                    var widest = 0f
                    for (line in 0..last) widest = Math.max(widest, layout.getLineMax(line))  // without the trailing space a wrapped line ends in
                    if (widest > room + 1.5f)
                        fail("text-cut", n, null, "${name(v)} has a line ${dp(widest)} dp wide in ${dp(room)} dp of room (the end is cut)")
                    else if (last >= 0 && layout.getLineEnd(last) < tv.text.length && tv.text.substring(layout.getLineEnd(last)).isNotBlank())
                        fail("text-cut", n, null, "${name(v)} shows ${layout.getLineEnd(last)} of ${tv.text.length} characters on ${layout.lineCount} lines (max ${tv.maxLines}, no ellipsis)")
                    else if (layout.height > roomHeight + 1)
                        fail("text-cut", n, null, "${name(v)} has a text layout ${dp(layout.height)} dp tall in ${dp(roomHeight)} dp of room (lines are clipped)")
                }
            }

            // out-of-bounds, for texts and controls
            if (hasText || clickable) {
                val r = n.rect
                if (r.left < -1 || r.right > screenW + 1)
                    fail("out-of-bounds", n, null, "${name(v)} goes beyond the screen's width: ${dp(r.left)}..${dp(r.right)} dp of ${dp(screenW)} dp")
                n.parentRect?.let { p ->
                    if (r.left < p.left - 1 || r.right > p.right + 1)
                        fail("out-of-bounds", n, null, "${name(v)} goes beyond its parent's width: ${dp(r.left)}..${dp(r.right)} dp, parent ${dp(p.left)}..${dp(p.right)} dp")
                }
                if (!n.scrollV && (r.top < -1 || r.bottom > screenH + 1))
                    fail("out-of-bounds", n, null, "${name(v)} goes beyond the screen's height outside a scroller: ${dp(r.top)}..${dp(r.bottom)} dp of ${dp(screenH)} dp")
                val vis = Rect()
                if (v.getGlobalVisibleRect(vis)) {
                    val i = n.insets
                    val zones = listOf(
                        "the top system bar or cutout" to Rect(0, 0, screenW, i.top),
                        "the bottom system bar or cutout" to Rect(0, screenH - i.bottom, screenW, screenH),
                        "the left system bar or cutout" to Rect(0, 0, i.left, screenH),
                        "the right system bar or cutout" to Rect(screenW - i.right, 0, screenW, screenH),
                    )
                    for ((label, zone) in zones) {
                        val x = Rect()
                        if (!zone.isEmpty && x.setIntersect(vis, zone) && x.width() > 1 && x.height() > 1)
                            fail("out-of-bounds", n, null, "${name(v)} is under $label: visible ${dp(vis.left)},${dp(vis.top)}..${dp(vis.right)},${dp(vis.bottom)} dp, bar ${dp(zone.left)},${dp(zone.top)}..${dp(zone.right)},${dp(zone.bottom)} dp")
                    }
                }
            }

            // tap-target
            if (clickable && (v.width < bigger || v.height < bigger) && (v.parent as? View)?.touchDelegate == null)
                fail("tap-target", n, null, "${name(v)} is ${dp(v.width)} x ${dp(v.height)} dp, under 48 dp")
        }

        // overlap
        val clickables = nodes.filter { it.view.isClickable && it.view !is WebView }
        for (i in clickables.indices) for (j in i + 1 until clickables.size) {
            val a = clickables[i]; val b = clickables[j]
            if (a.window != b.window) continue
            if (isAncestor(a.view, b.view) || isAncestor(b.view, a.view)) continue
            val ra: Rect; val rb: Rect
            if (a.group === b.group) { ra = a.rect; rb = b.rect }
            else {
                ra = Rect(); rb = Rect()
                if (!a.view.getGlobalVisibleRect(ra) || !b.view.getGlobalVisibleRect(rb)) continue
            }
            val x = Rect()
            if (x.setIntersect(ra, rb) && x.width() > twoDp && x.height() > twoDp)
                fail("overlap", a, b.view, "${name(a.view)} and ${name(b.view)} overlap by ${dp(x.width())} x ${dp(x.height())} dp")
        }
        return out
    }
}
