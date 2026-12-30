package dev.homescreenreader

import android.content.Context
import android.graphics.Rect
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ScrollView

/** Positions in the original list, including incomplete rows and non-Latin titles. */
internal class TitleIndex {
    val starts = linkedMapOf<String, Int>()
    private var indexed = 0
    fun extend(size: Int, title: (Int) -> String) {
        while (indexed < size) {
            val initial = title(indexed).trimStart().firstOrNull()?.takeIf { it.isLetter() }?.uppercase() ?: "#"
            starts.getOrPut(initial) { indexed }
            indexed++
        }
    }
    fun adjacent(position: Int, down: Boolean): Int? =
        if (down) starts.values.firstOrNull { it > position }
        else starts.values.lastOrNull { it < position }
}

internal fun browseWindow(count: Int, columns: Int, stride: Int, start: Int, height: Int): IntRange {
    if (count == 0) return IntRange.EMPTY
    val last = (count - 1) / columns
    return maxOf(0, start / stride - 2)..minOf(last, (start + height) / stride + 2)
}

/** Fits the existing page scroller. Only mount the visible rows and a small D-pad buffer.
 * Cards in a grid have the same height, measured with the current font and screen width. */
internal class BrowseGrid(
    context: Context,
    private val columns: (Int) -> Int,
    private val gap: Int,
    private val rowGap: Int,
    private val title: ((Int) -> String)?,
    private val cell: (Int) -> View
) : ViewGroup(context), ViewTreeObserver.OnScrollChangedListener {
    private val mounted = sortedMapOf<Int, View>()
    private val letters = TitleIndex()
    private var count = 0
    private var cols = 1
    private var stride = 1
    private var cellWidth = 1
    private var measuredCellWidth = 0
    private var window = IntRange.EMPTY
    private var target: Int? = null
    private var lastJump = 0L
    private var scroll: ScrollView? = null
    private val origin = Rect()

    init { clipChildren = false }

    fun appended(size: Int) {
        count = size
        title?.let { letters.extend(size, it) }
        requestLayout()
    }

    fun indexOf(match: (String) -> Boolean): Int =
        (0 until count).firstOrNull { match(title?.invoke(it).orEmpty()) } ?: -1

    val focusedIndex: Int?
        get() = mounted.entries.firstOrNull { it.value.hasFocus() }?.key

    fun chooseLetter() {
        val keys = letters.starts.keys.toTypedArray()
        UnisonDialogBuilder(context).setTitle("Jump to letter").setItems(keys) { _, index ->
            jumpTo(letters.starts.getValue(keys[index]))
        }.show()
    }

    fun jumpTo(index: Int) {
        if (index !in 0 until count) return
        target = index
        requestLayout()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (event.action == KeyEvent.ACTION_DOWN && (down || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) &&
            event.repeatCount > 0 && event.eventTime - event.downTime >= 450 && letters.starts.size > 1) {
            val index = focusedIndex
            if (index != null) {
                val next = letters.adjacent(index, down)
                if (next != null) {
                    if (event.eventTime - lastJump >= 230) {
                        lastJump = event.eventTime
                        jumpTo(next)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scroll = generateSequence(parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull()
        viewTreeObserver.addOnScrollChangedListener(this)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnScrollChangedListener(this)
        scroll = null
        super.onDetachedFromWindow()
    }

    private fun gridTop(host: ScrollView): Int {
        origin.setEmpty()
        host.offsetDescendantRectToMyCoords(this, origin)
        return origin.top
    }

    private fun visibleRows(): IntRange {
        val host = scroll ?: return 0..(count - 1) / cols
        val start = host.scrollY - gridTop(host)
        return browseWindow(count, cols, stride, start, host.height)
    }

    override fun onScrollChanged() {
        if (visibleRows() != window) requestLayout()
    }

    private fun mount(index: Int): View = mounted.getOrPut(index) {
        cell(index).also { addViewInLayout(it, -1, LayoutParams(cellWidth, -2), true) }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        cols = columns(width).coerceAtLeast(1)
        cellWidth = ((width - gap * (cols - 1)) / cols).coerceAtLeast(1)
        if (count > 0 && cellWidth != measuredCellWidth) {
            measuredCellWidth = cellWidth
            val sample = mounted.values.firstOrNull() ?: mount(0)
            sample.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), 0)
            stride = (sample.measuredHeight + rowGap).coerceAtLeast(1)
        }
        setMeasuredDimension(width, ((count + cols - 1) / cols) * stride)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (count == 0) return
        window = visibleRows()
        val jump = target
        val iterator = mounted.iterator()
        while (iterator.hasNext()) {
            val (index, view) = iterator.next()
            if (index / cols !in window && index != jump && !view.hasFocus()) {
                removeViewInLayout(view)
                iterator.remove()
            }
        }
        for (row in window) for (i in row * cols until minOf(count, (row + 1) * cols)) mount(i)
        if (jump != null) mount(jump)
        for ((i, view) in mounted) {
            val x = (i % cols) * (cellWidth + gap)
            val y = (i / cols) * stride
            view.measure(MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY), 0)
            view.layout(x, y, x + cellWidth, y + view.measuredHeight)
        }
        if (jump != null) post {
            if (target == jump && isAttachedToWindow) {
                target = null
                val view = mounted.getValue(jump)
                scroll?.let { it.scrollTo(0, gridTop(it) + view.top) }
                view.requestFocus()
            }
        }
    }
}
