package dev.homescreenreader

import android.app.Activity
import android.content.res.ColorStateList
import android.view.*
import android.widget.*
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch

class ReadingAppearance(private val activity: Activity, private val changed: () -> Unit) {
    private val ui = BookishUi(activity)
    private val state = ReadingState(activity)
    private val dialog = BottomSheetDialog(activity).capWidth()
    private var body = ui.column()
    private var fixedFor = -1
    private var tab = 0
    /** As tall as its content needs, up to [sheetHeight]; the body scrolls only past that. */
    private val root = object : LinearLayout(activity) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val room = MeasureSpec.getSize(heightSpec).takeIf { MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED && it > 0 }
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(minOf(sheetHeight(), room ?: Int.MAX_VALUE / 2), MeasureSpec.AT_MOST))
        }
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && w != oldw && dialog.isShowing) post { sameHeight(); requestLayout() }
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(22), ui.dp(12), ui.dp(22), ui.dp(16))
        background = ui.shape(ui.paper, 24)
        clipToOutline = true
    }
    private val tabs = ui.row()
    private val tabsHost = FrameLayout(activity)
    private var tabButtons = emptyList<com.google.android.material.button.MaterialButton>()
    private var bodyScroll: ScrollView? = null
    val isShowing get() = dialog.isShowing

    /** The room the sheet's content has: the sheet's own width once it is laid out (a bottom sheet is narrower than a wide screen), else the screen's, up to the sheet's widest. */
    private fun available() = (if (root.width > 0) root.width else minOf(activity.resources.displayMetrics.widthPixels, dialog.behavior.maxWidth.takeIf { it > 0 } ?: Int.MAX_VALUE)) - ui.dp(44)
    private fun sheetHeight() = (activity.resources.displayMetrics.heightPixels * .76).toInt()

    /** Every tab's content is drawn once off screen at the width it has; the body is never shorter than the tallest, so the sheet is the same height on all three tabs (and the same as the cap, when the tallest is taller). */
    private fun sameHeight() {
        val width = available()
        if (width <= 0 || width == fixedFor) return
        fixedFor = width
        val real = body; val kept = tab
        var tallest = 0
        try {
            for (t in 0..2) {
                body = ui.column(); tab = t; render()
                body.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                tallest = maxOf(tallest, body.measuredHeight)
            }
        } finally { body = real; tab = kept }
        real.minimumHeight = tallest
    }

    private val fullLabels = listOf("Type & layout", "Page turns", "Controls")
    private val shortLabels = listOf("Text", "Turns", "Controls")

    /** The tabs in one row when they fit: with their full names if those fit, else with the short ones; only when even those do not fit, a row that scrolls. */
    private fun layoutTabs() {
        tabsHost.removeAllViews(); tabs.removeAllViews()
        fun widest(labels: List<String>) = labels.maxOf { tabButtons[0].paint.measureText(it).toInt() } + ui.dp(26)
        var labels = fullLabels
        var tabWidth = widest(labels)
        if (tabWidth * tabButtons.size > available()) { labels = shortLabels; tabWidth = widest(labels) }
        tabButtons.forEachIndexed { i, b -> b.text = labels[i]; b.contentDescription = fullLabels[i] }
        val fit = tabWidth * tabButtons.size <= available()
        tabButtons.forEach { tabs.addView(it, LinearLayout.LayoutParams(if (fit) 0 else tabWidth, -2, if (fit) 1f else 0f).apply { marginEnd = ui.dp(3) }) }
        if (fit) tabsHost.addView(tabs, FrameLayout.LayoutParams(-1, -2)) else tabsHost.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = true; addView(tabs) }, FrameLayout.LayoutParams(-1, -2))
    }

    /** The screen was turned while the sheet is open: its height and its rows are drawn again for the new size, where it was (the same tab, the same place in it). */
    fun configurationChanged() {
        if (!dialog.isShowing) return
        root.afterNextLayout {
            val y = bodyScroll?.scrollY ?: 0
            layoutTabs(); fixedFor = -1; sameHeight(); render()
            bodyScroll?.post { bodyScroll?.scrollTo(0, y) }
        }
        root.requestLayout()
    }

    fun show() {
        val heading = ui.row()
        heading.addView(ui.text("Make it yours", 25f, true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(ui.icon("close", "Close reading appearance") { dialog.dismiss() })
        root.addView(heading)
        root.addView(ui.text("Your book. Your way of reading.", 13f).apply { setTextColor(ui.muted) })
        ui.space(root, 14)
        tabButtons = listOf("Type & layout", "Page turns", "Controls").mapIndexed { i, label ->
            ui.button(label, i == tab) { tab = i; render();
                for (n in 0 until tabs.childCount) {
                    (tabs.getChildAt(n) as com.google.android.material.button.MaterialButton).apply {
                        isSelected = n == i
                        ui.edge(this, if (n == i) ui.accent else ui.surface)
                        setTextColor(if (n == i) ui.onAccent else ui.ink)
                    }
                }
            }.apply { textSize = 12f; setSingleLine(true); setPadding(ui.dp(10), 0, ui.dp(10), 0) }
        }
        root.addView(tabsHost)
        ui.space(root, 8)
        root.addView(ScrollView(activity).apply { isFillViewport = false; addView(body); bodyScroll = this }, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(root)
        layoutTabs(); sameHeight()
        dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        render(); dialog.show()
    }

    private fun apply() { changed() }
    private fun title(text: String) { ui.space(body, 16); body.addView(ui.caption(text.uppercase())); ui.space(body, 8) }
    private fun choices(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val available = available()
        val labelPaint = ui.text("", 12f).paint
        val itemWidth = labels.maxOf { labelPaint.measureText(it).toInt() + ui.dp(22) }.coerceAtLeast(ui.dp(48))
        val columns = (available / itemWidth).coerceAtLeast(1).coerceAtMost(if (labels.size > 4) 3 else labels.size.coerceAtMost(4))
        val rows = labels.indices.chunked(columns)
        rows.forEach { indices ->
            val row = ui.row()
            indices.forEach { i -> row.addView(ui.button(labels[i], i == selected) { onSelect(i); apply(); render() }.apply {
                isSelected = i == selected   // said by a screen reader; the colour alone is not
                textSize = 12f; setSingleLine(true); setPadding(ui.dp(7), 0, ui.dp(7), 0)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = ui.dp(4) }) }
            // A wrapped last row keeps the first row's cell width: empty cells fill it out.
            repeat(columns - indices.size) { row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f).apply { marginEnd = ui.dp(4) }) }
            body.addView(row)
        }
    }
    private fun slider(label: String, value: Int, min: Int, max: Int, unit: (Int) -> String, update: (Int) -> Unit) {
        ui.space(body, 14)
        val heading = ui.row()
        heading.addView(ui.text(label, 14f), LinearLayout.LayoutParams(0, -2, 1f))
        val number = ui.text(unit(value), 13f).apply { setTextColor(ui.muted) }
        heading.addView(number); body.addView(heading)
        val bar = SeekBar(activity).apply {
            this.min = min; this.max = max; progress = value; contentDescription = label
            progressTintList = ColorStateList.valueOf(ui.accent); thumbTintList = ColorStateList.valueOf(ui.accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) { update(s.progress); apply() }
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { number.text = unit(v) }
            })
        }
        // The bar keeps room for its thumb at both ends: the margin takes that room back, so the track runs from the label's left edge to the figure's right edge.
        body.addView(bar, LinearLayout.LayoutParams(-1, ui.dp(44)).apply { marginStart = -bar.paddingLeft; marginEnd = -bar.paddingRight })
    }
    private fun toggle(label: String, checked: Boolean, update: (Boolean) -> Unit) {
        body.addView(MaterialSwitch(activity).apply {
            text = label; textSize = 14f; setTextColor(ui.ink); isChecked = checked
            minHeight = ui.dp(54)
            setOnCheckedChangeListener { _, value -> update(value); apply() }
        }, LinearLayout.LayoutParams(-1, -2))
    }
    private fun render() {
        body.removeAllViews()
        when (tab) {
            0 -> {
                title("Page palette")
                val themes = listOf("paper", "white", "night", "black", "system")
                choices(listOf("Paper", "White", "Dusk", "Black", "System"), themes.indexOf(state.theme)) { state.theme = themes[it] }
                title("Typeface")
                val fonts = listOf("literata", "serif", "sans", "publisher")
                choices(listOf("Literata", "Classic", "Sans", "Original"), fonts.indexOf(state.typeface)) { state.typeface = fonts[it] }
                slider("Text size", state.font, 14, 40, { "$it" }) { state.font = it }
                slider("Line spacing", state.lineHeight, 115, 200, { "%.2f".format(it / 100f) }) { state.lineHeight = it }
                slider("Side margins", state.margin, 8, 48, { "$it" }) { state.margin = it }
                slider("Paragraph spacing", state.paragraphSpace, 0, 24, { "$it" }) { state.paragraphSpace = it }
                toggle("Justify paragraphs", state.justify) { state.justify = it }
            }
            1 -> {
                title("Reading mode")
                choices(listOf("Pages", "Continuous scroll"), if (state.scrollMode) 1 else 0) { state.scrollMode = it == 1 }
                title("Turn animation")
                val styles = listOf("curl", "soft-curl", "slide", "vertical", "cover", "cover-vertical", "fade", "none")
                choices(listOf("Paper curl", "Soft curl", "Slide", "Slide up", "Cover", "Cover up", "Fade", "None"), styles.indexOf(state.animation)) { state.animation = styles[it] }
                slider("Turn duration", state.turnDuration, 120, 700, { "$it ms" }) { state.turnDuration = it }
                ui.space(body, 12)
                body.addView(ui.text("Tap the page edges or swipe to turn. Page effects apply in Pages mode.", 13f).apply { setTextColor(ui.muted) })
                ui.space(body, 12)
                toggle("Smooth scroll while following narration", state.followScroll) { state.followScroll = it }
                body.addView(ui.text("While narration is followed, the text scrolls smoothly instead of turning pages, with the same layout, margins and line breaks. Pausing only removes the highlight; pages return with your next page turn, continuing from where the screen ended.", 13f).apply { setTextColor(ui.muted) })
            }
            else -> {
                title("Tap zones")
                val taps = listOf("edges", "right", "off")
                choices(listOf("Left / right", "Right advances", "Swipe only"), taps.indexOf(state.tapLayout)) { state.tapLayout = taps[it] }
                ui.space(body, 8)
                body.addView(ui.text("A center tap shows or hides the reading controls. Long press text to select it.", 13f).apply { setTextColor(ui.muted) })
                ui.space(body, 16)
                toggle("Volume keys turn pages", state.volumeTurns) { state.volumeTurns = it }
                toggle("Left-edge brightness gesture", state.brightnessGesture) { state.brightnessGesture = it }
                toggle("Right-edge text size gesture", state.textSizeGesture) { state.textSizeGesture = it }
                toggle("Keep screen on while reading", state.keepAwake) { state.keepAwake = it }
                toggle("Pause narration when I turn a page", state.pauseOnTurn) { state.pauseOnTurn = it }
            }
        }
        ui.space(body, 20)
    }
}

/** Runs [action] once after this view has next been laid out (a change of size, say), outside the layout pass itself. */
internal fun View.afterNextLayout(action: () -> Unit) {
    addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, oldL: Int, oldT: Int, oldR: Int, oldB: Int) { v.removeOnLayoutChangeListener(this); v.post(action) }
    })
}
