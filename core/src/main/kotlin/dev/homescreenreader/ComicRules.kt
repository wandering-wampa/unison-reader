package dev.homescreenreader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The rules of the comic page reader that need no Android types: which pages make the spread at an anchor, snapping,
 * turning directions, the decode size and the pan limits. They follow `comic.js` in the web client. A page's shape is
 * given as `wide(page)`; a page whose header has not been read is passed as not wide (treated as tall).
 */
object ComicRules {
    const val MAX_ZOOM = 5f
    const val DOUBLE_TAP_ZOOM = 2.5f
    /** A page is never decoded to more pixels than this, however far the reader has zoomed. */
    const val MAX_DECODE_PIXELS = 12_000_000L

    /**
     * How many pages (1 or 2) are shown from an anchor. Page 0, a wide page and the last page stand alone; a wide page
     * after the anchor leaves the anchor alone, so pairs restart after it.
     */
    fun spanAt(anchor: Int, count: Int, twoOn: Boolean, wide: (Int) -> Boolean): Int {
        if (!twoOn || anchor <= 0 || anchor + 1 >= count) return 1
        if (wide(anchor) || wide(anchor + 1)) return 1
        return 2
    }

    /** The anchor of the spread before the one at [anchor] (the caller has checked that [anchor] > 0). */
    fun backAnchor(anchor: Int, count: Int, twoOn: Boolean, wide: (Int) -> Boolean): Int =
        if (twoOn && anchor >= 2 && spanAt(anchor - 2, count, twoOn, wide) == 2) anchor - 2 else anchor - 1

    /**
     * A jump lands on the default pairing: with two pages on, an even page that pairs with the one before it is shown as
     * the second of that pair. An odd anchor is never moved, so the same spread comes back.
     */
    fun snap(page: Int, count: Int, twoOn: Boolean, wide: (Int) -> Boolean): Int {
        val a = max(0, min(count - 1, page))
        return if (twoOn && a >= 2 && a % 2 == 0 && spanAt(a - 1, count, twoOn, wide) == 2) a - 1 else a
    }

    /** The pages worth keeping after the ones shown: the next two in reading order, then the one before. */
    fun keepAround(anchor: Int, span: Int, count: Int): List<Int> {
        val last = anchor + span - 1
        return listOf(last + 1, last + 2, anchor - 1).filter { it in 0 until count }
    }

    /** -1 for the left third, 1 for the right third, 0 between. */
    fun tapZone(x: Float, width: Float): Int = if (x < width / 3f) -1 else if (x > width * 2f / 3f) 1 else 0

    /** +1 next, -1 previous, 0 for the middle: left to right turns on the right third, right to left on the left. */
    fun stepForTap(zone: Int, rtl: Boolean): Int = if (rtl) -zone else zone

    /** A swipe or fling that moves the picture left ([dx] < 0) is next when reading left to right; mirrored for right to left. */
    fun stepForSwipe(dx: Float, rtl: Boolean): Int = when {
        dx < 0f -> if (rtl) -1 else 1
        dx > 0f -> if (rtl) 1 else -1
        else -> 0
    }

    /**
     * The scale (screen pixels per content unit) at which the content is shown at zoom 1: all of it inside the view,
     * or, with [fitWidth], filling the width.
     */
    fun fitScale(contentW: Float, contentH: Float, viewW: Float, viewH: Float, fitWidth: Boolean): Float {
        if (contentW <= 0f || contentH <= 0f) return 1f
        val w = viewW / contentW
        return if (fitWidth) w else min(w, viewH / contentH)
    }

    /** The offset of the content's near edge so it cannot be dragged off screen; content smaller than the view is centred. */
    fun clampOffset(content: Float, view: Float, offset: Float): Float =
        if (content <= view) (view - content) / 2f else max(view - content, min(0f, offset))

    fun clampZoom(z: Float): Float = max(1f, min(MAX_ZOOM, z))

    /**
     * The decode reduction (a power of two, 1 = full size) for a source of [srcW] x [srcH] shown at [scale] screen pixels
     * per source pixel: the largest reduction that still has at least the pixels the page occupies, never beyond the
     * source, and reduced further while the result is above [maxPixels] or wider or taller than [maxDim].
     */
    fun sampleSize(srcW: Int, srcH: Int, scale: Float, maxPixels: Long = MAX_DECODE_PIXELS, maxDim: Int = Int.MAX_VALUE): Int {
        if (srcW <= 0 || srcH <= 0) return 1
        var s = 1
        if (scale > 0f) while (s < (1 shl 20) && 2f * s * scale <= 1f) s *= 2
        while (s < (1 shl 20) && (ceilDiv(srcW, s) > maxDim || ceilDiv(srcH, s) > maxDim || ceilDiv(srcW, s).toLong() * ceilDiv(srcH, s) > maxPixels)) s *= 2
        return s
    }

    private fun ceilDiv(a: Int, b: Int) = (a + b - 1) / b

    /** True when a fling's direction is mostly horizontal. */
    fun isHorizontal(vx: Float, vy: Float): Boolean = abs(vx) > 1.5f * abs(vy)
}
