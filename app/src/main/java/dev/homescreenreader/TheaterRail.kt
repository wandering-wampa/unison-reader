package dev.homescreenreader

import android.graphics.Rect
import android.text.TextUtils
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout

/** Keep real, independently focusable cards. Only the selected slot changes width. */
@Suppress("ViewConstructor") // Created in code with a viewer-specific row.
internal class TheaterRail(
    private val screen: VideoScreens,
    private val items: List<VideoClient.Summary>,
    private val continuing: Boolean,
    remembered: TheaterPosition?,
    private val remember: (TheaterPosition) -> Unit
) : HorizontalScrollView(screen.a) {
    private val row = screen.ui.row()
    private val heightDp = (screen.contentDp() * .18f).toInt().coerceIn(128, 201)
    private val wide = heightDp * 16 / 9
    private val narrow = heightDp * 2 / 3
    private var selected = remembered?.resolve(items) ?: 0
    private class Slot(
        val card: FrameLayout,
        val artHost: FrameLayout,
        val narrowArt: FrameLayout,
        val narrowPath: String?,
        val hide: Boolean,
        var wideArt: FrameLayout? = null
    )
    private val slots = mutableListOf<Slot>()
    private val cards = mutableListOf<FrameLayout>()
    private val heading = screen.videoText("", 17f, true).apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val caption = screen.videoText("", 14f).apply {
        setTextColor(screen.ui.muted)
        setLines(2)
        ellipsize = TextUtils.TruncateAt.END
    }
    var previous: TheaterRail? = null
    var following: TheaterRail? = null
    val current: View get() = cards[selected]

    init {
        isFocusable = false
        isSaveEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        isSmoothScrollingEnabled = false
        addView(row)
    }

    fun mount(parent: LinearLayout, bind: (FrameLayout, VideoClient.Summary) -> Unit) {
        items.forEachIndexed { i, item ->
            val card = FrameLayout(context)
            val artHost = FrameLayout(context)
            val hide = item.kind == "episode" && screen.store.userPrefs.spoilerBlur &&
                !item.watched && item.positionMs == 0L
            val narrowPath = if (hide) item.poster ?: item.backdrop else item.poster ?: item.backdrop ?: item.still
            val title = item.showTitle ?: item.title
            val narrowArt = screen.artView(narrowPath, narrow, heightDp, 9, title, fallback = item.poster)
            artHost.addView(narrowArt, FrameLayout.LayoutParams(-1, -1))
            card.addView(artHost, FrameLayout.LayoutParams(-1, -1))
            if (!item.watched && item.positionMs > 0) card.addView(screen.progressStrip(item.percent),
                FrameLayout.LayoutParams(-1, screen.dp(6), android.view.Gravity.BOTTOM))
            slots.add(Slot(card, artHost, narrowArt, narrowPath, hide))
            cards.add(card)
            row.addView(card, LinearLayout.LayoutParams(screen.dp(narrow), screen.dp(heightDp)).apply {
                marginEnd = screen.dp(12)
            })
            bind(card, item)
            val ring = card.onFocusChangeListener
            card.setOnFocusChangeListener { view, focused ->
                ring?.onFocusChange(view, focused)
                if (focused) {
                    if (selected != i) {
                        val old = selected
                        selected = i
                        paint(old)
                        paint(i)
                    }
                    remember(TheaterPosition(item.id, item.showId, i))
                    post {
                        if (card.hasFocus() && isAttachedToWindow) {
                            align()
                            requestRectangleOnScreen(Rect(0, -screen.dp(38), width,
                                height + heading.height + caption.height + screen.dp(12)), false)
                        }
                    }
                }
            }
            card.setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN) false else when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> cards.getOrNull(i - 1)?.requestFocus() ?: true
                    KeyEvent.KEYCODE_DPAD_RIGHT -> cards.getOrNull(i + 1)?.requestFocus() ?: true
                    KeyEvent.KEYCODE_DPAD_UP -> previous?.current?.requestFocus() ?: false
                    KeyEvent.KEYCODE_DPAD_DOWN -> following?.current?.requestFocus() ?: false
                    else -> false
                }
            }
            paint(i)
        }
        // Allow the final item to reach the same anchor as the first.
        row.addView(View(context), LinearLayout.LayoutParams(screen.dp(screen.contentDp().toInt()), 1))
        parent.addView(this, LinearLayout.LayoutParams(-1, -2))
        screen.ui.space(parent, 8)
        parent.addView(heading)
        parent.addView(caption)
        screen.ui.space(parent, 14)
    }

    private fun paint(index: Int) {
        val item = items[index]
        val slot = slots[index]
        val card = slot.card
        val expanded = index == selected
        val widthDp = if (expanded) wide else narrow
        card.layoutParams = card.layoutParams.apply { width = screen.dp(widthDp) }
        val hide = slot.hide
        val title = item.showTitle ?: item.title
        card.contentDescription = title
        if (expanded) {
            val widePath = if (hide) item.poster ?: item.backdrop else item.still ?: item.backdrop ?: item.poster
            if (widePath != slot.narrowPath) {
                val art = slot.wideArt ?: screen.artView(widePath, wide, heightDp, 9, title, fallback = item.poster).also {
                    slot.wideArt = it
                    slot.artHost.addView(it, FrameLayout.LayoutParams(-1, -1))
                }
                slot.narrowArt.visibility = View.GONE
                art.visibility = View.VISIBLE
            } else {
                slot.narrowArt.visibility = View.VISIBLE
                slot.wideArt?.visibility = View.GONE
            }
        } else {
            slot.narrowArt.visibility = View.VISIBLE
            slot.wideArt?.visibility = View.GONE
        }
        if (expanded) {
            val number = item.seasonNum?.let { season -> item.episodeNum?.let { "S$season E$it" } }
                ?: item.subtitle.takeIf { item.kind == "episode" && !hide }
            val time = when {
                item.positionMs > 0 && item.durationMs > item.positionMs && !item.watched ->
                    Figures.duration((item.durationMs - item.positionMs) / 60000.0) + " left"
                continuing && item.kind == "episode" -> "Next episode"
                item.year > 0 -> item.year.toString()
                else -> ""
            }
            heading.text = listOfNotNull(title, number, time).filter { it.isNotBlank() }.joinToString("   ·   ")
            caption.text = when {
                continuing -> (if (item.positionMs > 0) "Resume" else "Play next") +
                    "   ·   Hold Select for details and options"
                hide -> "Select for details"
                else -> item.summary.ifBlank { item.genres.joinToString("  ·  ") }
            }
            card.contentDescription = listOf(heading.text, caption.text).joinToString(". ")
        }
    }

    private fun align() {
        if (selected in cards.indices) scrollTo((current.left - screen.dp(10)).coerceAtLeast(0), 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        align()
    }
}
