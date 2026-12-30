package dev.homescreenreader

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.graphics.ColorUtils
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager
import com.google.android.material.button.MaterialButton
import kotlin.math.abs

/** Reuse the cover request, including artwork that arrives after the first layout. */
internal fun BookishUi.backdrop(cover: CoverSlot, detail: Boolean = false): ImageView {
    val shade = if (detail || !isDark) paper else ColorUtils.blendARGB(paper, Color.BLACK, .28f)
    return object : AppCompatImageView(context) {
        // Portrait artwork must not contribute its intrinsic height to a scrolling page.
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),
                if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec) else 0)
        }
        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            val image = drawable ?: return
            if (image.intrinsicWidth <= 0 || image.intrinsicHeight <= 0) return
            val scale = maxOf(width.toFloat() / image.intrinsicWidth, height.toFloat() / image.intrinsicHeight)
            imageMatrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate((width - image.intrinsicWidth * scale) / 2f, (height - image.intrinsicHeight * scale) * .19f)
            }
        }
    }.apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ImageView.ScaleType.MATRIX
        setBackgroundColor(if (detail || !isDark) surface else ColorUtils.blendARGB(surface, accent, .18f))
        foreground = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            ColorUtils.setAlphaComponent(shade, if (detail) 140 else if (isDark) 48 else 160),
            ColorUtils.setAlphaComponent(shade, if (detail) 225 else if (isDark) 205 else 235), shade
        ))
        cover.onArtwork { setImageBitmap(it); requestLayout() }
    }
}

/** The buttons carry the original handlers for local, server, comic and podcast progress. */
internal fun BookishUi.featureCard(
    cover: CoverSlot, label: String, title: String, under: String, percent: Int,
    figures: View, button: View?, wide: View?, compact: Boolean,
): View {
    val darkCard = isDark
    val heroAccent = accent
    val heroOnAccent = onAccent
    val heroTitle = if (darkCard) Color.WHITE else ink
    val heroSub = if (darkCard) Color.rgb(219, 228, 233) else muted
    val heroMeta = if (darkCard) Color.rgb(211, 219, 223) else muted
    val shortScreen = context.resources.displayMetrics.heightPixels < dp(540)
    val frame = FullFrame(context)
    val art = backdrop(cover)
    if (compact) {
        val base = if (darkCard) ColorUtils.blendARGB(paper, Color.BLACK, .28f) else surface
        art.foreground = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(
            ColorUtils.setAlphaComponent(base, if (darkCard) 0x43 else 0xB8),
            ColorUtils.setAlphaComponent(base, if (darkCard) 0xD9 else 0xEA),
            ColorUtils.setAlphaComponent(base, 0xFC)
        ))
    }
    frame.addView(art, FrameLayout.LayoutParams(-1, -1))
    // Keep the source attached for async loaders and delegate Details to its existing action.
    cover.visibility = View.GONE
    cover.visibilityTarget = frame
    frame.addView(cover, FrameLayout.LayoutParams(0, 0))
    val topPad = when {
        shortScreen -> if (compact) 28 else 44
        compact -> 100
        else -> 142
    }
    val copy = column().apply {
        if (compact) setPadding(dp(16), dp(topPad), dp(16), dp(14))
        else setPadding(dp(24), dp(topPad), dp(24), dp(18))
    }
    frame.addView(copy, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    val listening = label == "LISTENING"
    val iconName = when {
        listening -> "headphones"
        label == "COMICS" -> "comics"
        else -> "book"
    }
    val eyebrow = when (label) {
        "READING" -> "CONTINUE READING"
        "LISTENING" -> "CONTINUE LISTENING"
        else -> label
    }
    copy.addView(caption(eyebrow).apply {
        setTextColor(heroAccent); typeface = sansMedium
        val icon = BookishIcon(iconName, heroAccent)
        icon.setBounds(0, 0, dp(17), dp(17))
        setCompoundDrawables(icon, null, null, null)
        compoundDrawablePadding = dp(8)
    })
    space(copy, if (compact || shortScreen) 4 else 10)
    copy.addView(text(title, if (compact || shortScreen) 21f else 34f).apply {
        setTextColor(heroTitle); typeface = Typeface.DEFAULT_BOLD; letterSpacing = -.04f
        maxLines = if (compact || shortScreen) 2 else 3; ellipsize = TextUtils.TruncateAt.END
    })
    if (under.isNotBlank()) {
        space(copy, if (compact || shortScreen) 4 else 10)
        copy.addView(text(if (compact || shortScreen) under.substringBefore('\n') else under, if (compact || shortScreen) 13f else 14f).apply {
            setTextColor(heroSub); maxLines = if (compact || shortScreen) 1 else 2; ellipsize = TextUtils.TruncateAt.END
        })
    }
    space(copy, if (compact || shortScreen) 8 else 18)
    val progress = progressBar(percent).apply {
        progressTintList = ColorStateList.valueOf(heroAccent)
        progressBackgroundTintList = ColorStateList.valueOf(if (darkCard) 0x44FFFFFF else edge)
    }
    fun tintFigures(v: View) {
        if (v is TextView) v.setTextColor(heroMeta)
        if (v is LinearLayout) for (i in 0 until v.childCount) tintFigures(v.getChildAt(i))
    }
    tintFigures(figures)
    if (!compact && figures is TextView && label == "READING") {
        val line = row()
        line.addView(progress, LinearLayout.LayoutParams(0, dp(4), 1f).apply { marginEnd = dp(16) })
        line.addView(figures)
        copy.addView(line)
    } else {
        copy.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))
        space(copy, 6)
        copy.addView(figures)
    }
    space(copy, if (compact || shortScreen) 8 else 14)
    val actions = wide as? ButtonRow ?: buttonRow(equal = false, minHeight = 48, gap = 10)
    if (button != null) actions.addView(button)
    if (label != "COMICS") actions.addView(button("Details") { cover.performClick() }.apply {
        contentDescription = "Details for $title"
    })
    for (i in 0 until actions.childCount) {
        val action = actions.getChildAt(i) as MaterialButton
        val primary = action.backgroundTintList?.defaultColor == accent
        if (primary && wide == null) {
            action.icon = BookishIcon(iconName, heroOnAccent)
            action.iconSize = dp(18)
            action.iconTint = ColorStateList.valueOf(heroOnAccent)
            action.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        val inset = dp(if (compact) 10 else 18)
        action.setPadding(inset, 0, inset, 0)
        action.backgroundTintList = ColorStateList.valueOf(if (primary) heroAccent else if (darkCard) 0x24FFFFFF else surface)
        action.setTextColor(if (primary) heroOnAccent else heroTitle)
        action.strokeColor = ColorStateList.valueOf(if (darkCard) 0x44FFFFFF else edge)
        action.strokeWidth = if (primary) 0 else dp(1)
        action.cornerRadius = dp(buttonRadiusDp)
    }
    copy.addView(actions, LinearLayout.LayoutParams(-1, -2))
    return frame
}

internal fun continuePageDelta(dx: Float, dy: Float, width: Int, slop: Int, maxDistance: Int): Int {
    val threshold = minOf(width * .12f, maxDistance.toFloat()).coerceAtLeast(slop.toFloat())
    return when {
        abs(dx) < threshold || abs(dx) <= abs(dy) -> 0
        dx > 0 -> 1
        else -> -1
    }
}

/** Decide the axis before the surrounding scroll view or pull-to-refresh can
 * take a diagonal drag. The pager still handles the actual drag and flings. */
private class ContinuePager(ui: BookishUi) : ViewPager(ui.context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val maxDistance = ui.dp(52)
    private var startX = 0f
    private var startY = 0f
    private var startPage = 0
    private var horizontal: Boolean? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                startPage = currentItem
                horizontal = null
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (horizontal == null) {
                val dx = abs(event.x - startX)
                val dy = abs(event.y - startY)
                if (maxOf(dx, dy) > slop) {
                    horizontal = dx > dy
                    if (horizontal == false) parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> horizontal = false
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
            // A slow, short swipe should advance too. Never advance twice after a fling.
            if (event.actionMasked == MotionEvent.ACTION_UP && horizontal == true && currentItem == startPage) {
                val delta = continuePageDelta(startX - event.x, startY - event.y, width, slop, maxDistance)
                if (delta != 0) setCurrentItem(startPage + delta, true)
            }
        }
        return handled
    }

    // Let taps reach the buttons, but take over a sideways drag starting on one.
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        if (event.actionMasked == MotionEvent.ACTION_MOVE) horizontal == true
        else super.onInterceptTouchEvent(event)
}

/** Use a native pager only when the cards cannot share a row. Measure every
 * title at the page width before sizing the pager so switching never moves the shelf. */
internal class ShelfFeature(
    private val ui: BookishUi,
    private val labels: List<String>,
    private val onVisible: (Int?) -> Unit,
) : LinearLayout(ui.context) {
    val compact = labels.size > 1
    val cards = mutableListOf<View>()
    private val gap = ui.dp(10)
    private var paged: Boolean? = null
    private var selected = 0
    private val tabs = ui.row()
    private val pager = ContinuePager(ui).apply {
        pageMargin = gap
        offscreenPageLimit = labels.size
        addOnPageChangeListener(object : ViewPager.SimpleOnPageChangeListener() {
            override fun onPageSelected(position: Int) { select(position) }
        })
    }
    private val pages = object : PagerAdapter() {
        override fun getCount() = cards.size
        override fun isViewFromObject(view: View, item: Any) = view === item
        override fun instantiateItem(container: ViewGroup, position: Int): View =
            cards[position].also { container.addView(it) }
        override fun destroyItem(container: ViewGroup, position: Int, item: Any) {
            container.removeView(item as View)
        }
    }

    init {
        orientation = VERTICAL
        if (compact) {
            setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0)
            labels.forEachIndexed { i, label ->
                val tab = ui.text(label, 13f).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    minHeight = ui.dp(48)
                    typeface = ui.sansMedium
                    background = ui.pressable(0, 8)
                    isFocusable = true
                    ui.remoteFocus(this)
                    setOnClickListener { pager.currentItem = i }
                }
                tabs.addView(tab, LayoutParams(0, -2, 1f))
            }
        }
    }

    private fun select(index: Int, notify: Boolean = true) {
        selected = index
        for (i in 0 until tabs.childCount) {
            val tab = tabs.getChildAt(i) as TextView
            tab.isSelected = index == i
            tab.setTextColor(if (tab.isSelected) ui.accent else ui.muted)
            tab.background = if (tab.isSelected) android.graphics.drawable.LayerDrawable(arrayOf(
                android.graphics.drawable.ColorDrawable(ui.accent)
            )).apply {
                setLayerGravity(0, Gravity.BOTTOM or Gravity.FILL_HORIZONTAL)
                setLayerHeight(0, ui.dp(2))
            } else ui.pressable(0, 8)
            tab.invalidate()
        }
        if (notify) onVisible(index)
    }

    fun addCard(card: View) {
        if (compact) {
            card.background = ui.shape(if (ui.isDark) ColorUtils.blendARGB(ui.paper, Color.BLACK, .28f) else ui.surface, ui.cardRadiusDp)
            card.clipToOutline = true
        }
        cards.add(card)
    }

    private fun arrange(swipe: Boolean) {
        if (swipe == paged) return
        pager.adapter = null
        removeAllViews()
        paged = swipe
        if (swipe) {
            orientation = VERTICAL
            addView(pager, LayoutParams(-1, -2))
            addView(tabs, LayoutParams(-1, -2))
            pager.adapter = pages
            pager.setCurrentItem(selected, false)
            select(selected, notify = false)
            post { if (paged == true) onVisible(selected) }
        } else {
            orientation = HORIZONTAL
            cards.forEachIndexed { i, card ->
                addView(card, LayoutParams(-1, -2).apply { if (i > 0) marginStart = gap })
            }
            post { if (paged == false) onVisible(null) }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (cards.isEmpty()) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val available = (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val cell = (available - gap * (cards.size - 1)) / cards.size
        val swipe = compact && cell < ui.dp(334)
        arrange(swipe)
        val width = if (swipe) available else cell
        val height = cards.maxOf {
            it.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            it.measuredHeight
        }
        if (swipe) pager.layoutParams.height = height
        else cards.forEach { it.layoutParams.width = width; it.layoutParams.height = height }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
