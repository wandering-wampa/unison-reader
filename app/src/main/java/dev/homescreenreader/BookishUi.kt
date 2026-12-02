package dev.homescreenreader

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.graphics.Rect
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.graphics.PathParser
import com.google.android.material.button.MaterialButton

/** Small native design system shared by the library and reading sheets. */
/**
 * The Unison look, as tokens. Light is the Reading Room: cream paper, ink text, one deep-blue action
 * colour; dark is the Night room: blue-black paper, cream text, teal actions. Teal means "live or in
 * sync" and nothing else; the active tab is ink on cream rather than a second blue; headings are the
 * brand's ink. The reading page keeps its own papers (ReadingColors) and borrows the teal band.
 */
class BookishUi(val context: Context) {
    private val night = ReadingColors.dark(context)
    private fun c(light: String, dark: String) = Color.parseColor(if (night) dark else light)
    val paper = c("#FBF6EA", "#0B2231")
    val surface = c("#F3EDDE", "#0F2D40")
    val surfaceHigh = c("#EAE2CF", "#173B4D")
    val line = c("#E6DECB", "#1E4056")
    val ink = c("#1E2B33", "#F3EEDF")
    val heading = c("#062F47", "#F3EEDF")
    val muted = c("#5F6E78", "#A6B4BE")
    val accent = c("#064D73", "#00B7BC")
    val onAccent = c("#FFFFFF", "#062F47")
    val selected = c("#062F47", "#FFF5DE")
    val onSelected = c("#FFF5DE", "#062F47")
    val live = Color.parseColor("#00B7BC")
    val liveText = c("#0B5F62", "#5FD3D6")
    val highlight = c("#B3E3E0", "#125657")
    val warn = Color.parseColor("#E0A83A")
    val error = c("#B4412B", "#F0A090")
    /** The old names, kept so every call site reads the same colour: the accent and its text. */
    val olive get() = accent
    val onOlive get() = onAccent
    val serif: Typeface = Typeface.createFromAsset(context.assets, "fonts/Literata-Regular.ttf")
    fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    fun shape(color: Int, radius: Int = 16) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    /** A filled shape that answers a touch with a ripple, for a button whose background is its own colour. */
    fun pressable(color: Int, radius: Int = 16, ripple: Int = ink) =
        android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(ripple, 60)), shape(color, radius), shape(Color.WHITE, radius))
    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    /** Equal columns that fit the width the view is given (see [ColumnsLayout]); `minCell` is in dp. */
    fun columns(minCell: Int, gap: Int = 24, rowGap: Int = 0) = ColumnsLayout(context, dp(minCell), dp(gap), dp(rowGap))
    /** Two children beside each other from `threshold` dp of width, stacked below it (see [SideBySideLayout]). */
    fun sideBySide(threshold: Int, firstWidth: Int = 0, gap: Int = 24, centerStacked: Boolean = false, centerSide: Boolean = false, stackGap: Int = 0) =
        SideBySideLayout(context, dp(threshold), dp(firstWidth), dp(gap), centerStacked, centerSide, dp(stackGap))
    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    /** Buttons in a row that stacks when a label would not fit on one line (see [ButtonRow]). */
    fun buttonRow(equal: Boolean, minHeight: Int = 0, gap: Int = 8) = ButtonRow(context, dp(gap), equal, dp(minHeight))
    /** A label with its figures (see [LabelFiguresLayout]). */
    fun labelFigures(gap: Int = 12, group: FigureGroup? = null) = LabelFiguresLayout(context, dp(gap), group)
    fun text(value: String, size: Float = 16f, literary: Boolean = false) = TextView(context).apply {
        text = value; textSize = size; setTextColor(if (literary) heading else ink)
        typeface = if (literary) serif else Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }
    /** Text made of parts joined by a middle dot, broken only between parts (see [DottedText]). Give it `maxLines` above 1. */
    fun dotted(value: String, size: Float = 16f) = DottedText(context).apply {
        text = value; textSize = size; setTextColor(ink)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }
    fun caption(value: String) = text(value, 11f).apply { letterSpacing = .13f; setTextColor(muted) }
    fun space(parent: LinearLayout, height: Int) { parent.addView(View(context), LinearLayout.LayoutParams(1, dp(height))) }
    fun rule(parent: LinearLayout) { parent.addView(View(context).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(-1, dp(1))) }
    fun button(value: String, primary: Boolean = false, action: () -> Unit): MaterialButton =
        RowButton(context).apply {
            text = value; isAllCaps = false; textSize = 14f
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48)  // a touch area of at least 48 dp each way; only a label narrower than that (the "All" tab) draws wider
            insetTop = dp(3); insetBottom = dp(3); cornerRadius = dp(14)
            setPadding(dp(16), 0, dp(16), 0)
            backgroundTintList = ColorStateList.valueOf(if (primary) olive else surface)
            setTextColor(if (primary) onOlive else ink)
            setOnClickListener { action() }
            touchTarget()
        }
    /** The name shown on a cover with no picture: serif, centred, no word broken inside itself (the size steps down to 9 sp to fit the longest), cut by whole lines. `maxLines` 0 means as many as fit. */
    fun coverTitle(value: String, size: Float, padH: Int, padV: Int, maxLines: Int) = FitWordsText(context, size, maxLines).apply {
        text = value; setTextColor(heading); typeface = serif; includeFontPadding = false
        gravity = Gravity.CENTER; setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    /** A thin progress bar, 3 dp tall when given `LinearLayout.LayoutParams(-1, dp(3))`. */
    fun progressBar(percent: Int) = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100; progress = percent.coerceIn(0, 100); progressTintList = ColorStateList.valueOf(olive); progressBackgroundTintList = ColorStateList.valueOf(line)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * One card of Home's "continue" stack: paper, a hairline border, 14 dp corners and 12 dp inside. The cover (76 dp wide) is at
     * the left; beside it a small label, the title (two lines at most), a muted line under it, the bar, `figures` (the line
     * under the bar) and `button`. `wide`, when given, goes across the card's whole width under the cover and the text.
     */
    fun continueCard(cover: View, label: String, title: String, under: String, percent: Int, figures: View, button: View?, wide: View? = null, squeeze: Squeeze? = null): LinearLayout {
        // With a [Squeeze] the gaps and the card's own top and bottom padding can give way (never the text, the cover or the button).
        fun gap(parent: LinearLayout, natural: Int, min: Int) { if (squeeze != null) squeeze.space(parent, natural, min) else space(parent, natural) }
        val card = column().apply {
            background = GradientDrawable().apply { setColor(paper); cornerRadius = dp(14).toFloat(); setStroke(dp(1), line) }
            // With a [Squeeze] the top and bottom 12 dp are two gaps that can give way instead of padding.
            setPadding(dp(12), if (squeeze != null) 0 else dp(12), dp(12), if (squeeze != null) 0 else dp(12))
        }
        squeeze?.space(card, 12, 7)
        val top = row().apply { gravity = Gravity.TOP }
        top.addView(cover)
        val info = column().apply { setPadding(dp(12), 0, 0, 0) }
        info.addView(caption(label))
        gap(info, 3, 2)
        info.addView(text(title, 16f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (under.isNotBlank()) { gap(info, 2, 1); info.addView(text(under, 12f).apply { setTextColor(muted); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }) }
        gap(info, 9, 5)
        info.addView(progressBar(percent), LinearLayout.LayoutParams(-1, dp(3)))
        gap(info, 5, 3)
        info.addView(figures)
        if (button != null) { gap(info, 10, 6); info.addView(button, LinearLayout.LayoutParams(-1, -2)) }
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(top, LinearLayout.LayoutParams(-1, -2))
        if (wide != null) { gap(card, 10, 6); card.addView(wide, LinearLayout.LayoutParams(-1, -2)) }
        squeeze?.space(card, 12, 7)
        return card
    }

    /** A button for a continue card: 12 dp at the sides, a label on one line. */
    fun cardButton(value: String, primary: Boolean, description: String, action: () -> Unit) =
        button(value, primary, action).apply {
            setPadding(dp(12), 0, dp(12), 0); maxLines = 1; contentDescription = description
            // On a narrow card (a small phone at a large font) the long label would wrap: it gives way to its short form, never the text size.
            val short = when (value) { "Continue listening" -> "Listen"; "Continue reading" -> "Read"; "Continue issue" -> "Continue"; else -> null }
            if (short != null) addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val b = v as MaterialButton
                if (b.text.toString() == value && b.layout != null && (b.lineCount > 1 || b.layout.getLineWidth(0) > b.width - b.paddingLeft - b.paddingRight - b.iconPadding)) b.post { if (b.text.toString() == value) b.text = short }
            }
        }

    fun icon(name: String, label: String, color: Int = ink, action: () -> Unit) =
        android.widget.ImageButton(context).apply {
            setImageDrawable(BookishIcon(name, color))
            contentDescription = label; tooltipText = label
            setPadding(dp(13), dp(13), dp(13), dp(13))
            val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
            background = attrs.getDrawable(0); attrs.recycle()
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { action() }
        }
    /**
     * A book's cover in a slot of the given size (the slot never changes size, so no row or layout moves). A loaded image
     * gives the rounded, shadowed card its own shape, between square and 2:3 (width:height) at the slot's width; [gravity]
     * says where the card sits in the slot. No image, or a portrait cover, fills the slot as it always did. A shadow set
     * with `elevation` lands on the card.
     */
    fun cover(book: Book, width: Int, height: Int, gravity: Int = Gravity.CENTER, fitHeight: Boolean = false, listening: Boolean = false): CoverSlot {
        val slot = CoverSlot(this, width, height, gravity, fitHeight).apply { contentDescription = "Cover of ${book.title}" }
        // `listening`: where the audiobook is being played, its own picture comes first (see Book.listeningCover).
        val path = if (listening) book.listeningCover else book.cover
        val bitmap = if (path.isNotBlank()) coverBitmap(path, dp(width)) else null
        if (bitmap != null) slot.showBitmap(bitmap)
        else slot.showPlaceholder(coverTitle(book.title, 18f, 12, 16, 0))
        return slot
    }
}

/**
 * The slot a cover is drawn in: a transparent frame of fixed size holding the card (rounded corners, surface colour, the
 * shadow). The card is the whole slot until an image is shown; then it takes the image's shape, so no band of the card's
 * colour shows above or below a square cover. An image can arrive after the view is built: show it with [showFile] or [showBitmap].
 */
class CoverSlot(private val ui: BookishUi, widthDp: Int, heightDp: Int, private val place: Int, fitHeight: Boolean = false) : FrameLayout(ui.context) {
    private val slotWidth = ui.dp(widthDp); private val slotHeight = ui.dp(heightDp)
    private val card = FrameLayout(ui.context).apply { background = ui.shape(ui.surface, 5); clipToOutline = true }
    init {
        clipChildren = false; clipToPadding = false
        // With `fitHeight` (the Home hero, alone) the slot is as tall as its card; every list row keeps a fixed slot so rows stay aligned.
        layoutParams = LinearLayout.LayoutParams(slotWidth, if (fitHeight) -2 else slotHeight)
        addView(card, LayoutParams(slotWidth, slotHeight, place))
    }
    override fun setElevation(elevation: Float) { card.elevation = elevation }
    override fun getElevation() = card.elevation
    private fun cardHeight(height: Int) { (card.layoutParams as LayoutParams).height = height; card.requestLayout() }
    fun showPlaceholder(label: View) { card.removeAllViews(); cardHeight(slotHeight); card.addView(label, LayoutParams(-1, -1)) }
    fun showBitmap(bitmap: Bitmap) = show(ImageView(context).apply { setImageBitmap(bitmap) }, bitmap.width, bitmap.height)
    /** An image file; a file that cannot be read leaves what was shown. */
    fun showFile(file: java.io.File) {
        // Downsampled and cached like every other cover, never a full-size decode on the main thread.
        showBitmap(coverBitmap(file.path, slotWidth) ?: return)
    }
    private fun show(image: ImageView, imageWidth: Int, imageHeight: Int) {
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        val shape = (imageWidth.toFloat() / imageHeight.coerceAtLeast(1)).coerceIn(2f / 3f, 1f)
        card.removeAllViews(); card.addView(image, LayoutParams(-1, -1))
        cardHeight(minOf(slotHeight, (slotWidth / shape).toInt()))
    }
}

/** Original geometric line icons, rendered sharply at Android density. */
class BookishIcon(private val name: String, private val tint: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint; style = Paint.Style.STROKE; strokeWidth = 1.65f
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        val data = when (name) {
            "back" -> "M15 5 L8 12 L15 19"
            "close" -> "M6 6 L18 18 M18 6 L6 18"
            "plus" -> "M12 5 V19 M5 12 H19"
            "search" -> "M16 16 L21 21 M18 10 A8 8 0 1 1 2 10 A8 8 0 1 1 18 10"
            "book" -> "M12 5 C9 3 5 3 3 4 V20 C6 19 9 19 12 21 C15 19 18 19 21 20 V4 C18 3 15 3 12 5 V21"
            "headphones" -> "M4 14 V11 A8 8 0 0 1 20 11 V14 M4 12 H7 V20 H4 Z M17 12 H20 V20 H17 Z"
            "play" -> "M8 4 L20 12 L8 20 Z"
            "pause" -> "M8 5 V19 M16 5 V19"
            "contents" -> "M8 6 H21 M8 12 H21 M8 18 H21 M3 6 H3.1 M3 12 H3.1 M3 18 H3.1"
            "journal" -> "M5 4 H19 V20 H5 Z M9 9 H15 M9 13 H15"
            "more" -> ""   // three filled dots, drawn below: a zero-length stroke is only a speck beside the line icons
            "settings" -> "M10.34 4.79 L10.33 2.55 L13.67 2.55 L13.66 4.79 A7.4 7.4 0 0 1 15.92 5.72 L17.51 4.14 L19.86 6.49 L18.28 8.08 A7.4 7.4 0 0 1 19.21 10.34 L21.45 10.33 L21.45 13.67 L19.21 13.66 A7.4 7.4 0 0 1 18.28 15.92 L19.86 17.51 L17.51 19.86 L15.92 18.28 A7.4 7.4 0 0 1 13.66 19.21 L13.67 21.45 L10.33 21.45 L10.34 19.21 A7.4 7.4 0 0 1 8.08 18.28 L6.49 19.86 L4.14 17.51 L5.72 15.92 A7.4 7.4 0 0 1 4.79 13.66 L2.55 13.67 L2.55 10.33 L4.79 10.34 A7.4 7.4 0 0 1 5.72 8.08 L4.14 6.49 L6.49 4.14 L8.08 5.72 A7.4 7.4 0 0 1 10.34 4.79 Z M15 12 A3 3 0 1 1 9 12 A3 3 0 1 1 15 12"
            "chevron" -> "M9 5 L16 12 L9 19"
            "down" -> "M5 9 L12 16 L19 9"
            "download" -> "M12 4 V15 M7 10 L12 15 L17 10 M5 19 H19"
            "check" -> "M5 12 L10 17 L19 7"
            "home" -> "M4 11 L12 4 L20 11 V20 H14 V14 H10 V20 H4 Z"
            "comics" -> "M3 4h8v7H3zM13 4h8v4h-8zM13 10h8v10h-8zM3 13h8v7H3z"
            "library" -> "M5 4 V20 M10 4 V20 M14 6 L19 20 M3 20 H21"
            "previous" -> "M6 5 V19 M19 5 L9 12 L19 19 Z"
            "next" -> "M18 5 V19 M5 5 L15 12 L5 19 Z"
            "moon" -> "M19 15 A8 8 0 0 1 9 4 A9 9 0 1 0 19 15"
            "chart" -> "M5 20 V11 M10 20 V5 M15 20 V13 M20 20 V8"
            "phone" -> "M7 3 H17 A1 1 0 0 1 18 4 V20 A1 1 0 0 1 17 21 H7 A1 1 0 0 1 6 20 V4 A1 1 0 0 1 7 3 M11 18 H13"
            "folder" -> "M3 6 A1 1 0 0 1 4 5 H9 L11 7 H20 A1 1 0 0 1 21 8 V18 A1 1 0 0 1 20 19 H4 A1 1 0 0 1 3 18 Z"
            "devices" -> "M3 5 H15 V14 H3 Z M1 17 H16 M18 9 H22 V19 H18 Z"
            "people" ->"M9 11 A3 3 0 1 0 9 5 A3 3 0 1 0 9 11 M3 19 C3 14 15 14 15 19 M16 5 A3 3 0 0 1 16 11 M18 14 C20 15 21 16.5 21 19"
            "lock" -> "M6 11 H18 V20 H6 Z M8 11 V8 A4 4 0 0 1 16 8 V11"
            "swap" -> "M4 8 H18 M14 4 L18 8 L14 12 M20 16 H6 M10 12 L6 16 L10 20"
            "doc" -> "M6 3 H14 L18 7 V21 H6 Z M14 3 V7 H18 M9 12 H15 M9 16 H15"
            "server" -> "M4 4 H20 V10 H4 Z M4 14 H20 V20 H4 Z M8 7 H8.1 M8 17 H8.1"
            else -> "M5 19 L12 5 L19 19 M8 14 H16"
        }
        if (name == "more") {
            // As heavy as the strokes of the icons beside it: a dot as wide as two strokes.
            val fill = Paint(paint).apply { style = Paint.Style.FILL }
            for (x in floatArrayOf(5f, 12f, 19f)) canvas.drawCircle(x, 12f, 1.9f, fill)
        } else PathParser.createPathFromPathData(data)?.let { canvas.drawPath(it, paint) }
        canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * A ring turning round a button, drawn over it (the view's foreground) while what was pressed is on its way. It keeps
 * itself turning for as long as it is shown; with the phone's animations switched off it is a still, open ring.
 */
class BookishRing(tint: Int, private val inset: Int, private val stroke: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint; style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND }
    private val box = RectF()
    override fun draw(canvas: Canvas) {
        val side = minOf(bounds.width(), bounds.height()) - 2f * inset - stroke
        if (side <= 0) return
        box.set(bounds.exactCenterX() - side / 2, bounds.exactCenterY() - side / 2, bounds.exactCenterX() + side / 2, bounds.exactCenterY() + side / 2)
        val turning = android.animation.ValueAnimator.areAnimatorsEnabled()
        canvas.drawArc(box, if (turning) (android.os.SystemClock.uptimeMillis() % 1000) * .36f else -60f, 250f, false, paint)
        if (turning && isVisible) invalidateSelf()
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * Lays its children out in equal columns, top-aligned, in reading order (left to right, then the next row). The number of
 * columns comes from the width it is given each time it is measured: as many as fit with every cell at least `minCell` wide
 * and `gap` between them (never fewer than one). A row is as tall as its tallest cell. One child is one item. Margins are
 * honoured; weights and gravity are not. Always as wide as it is offered, so a rotation in place only needs a new layout.
 */
class ColumnsLayout(context: Context, private val minCell: Int, private val gap: Int, private val rowGap: Int = 0) : android.view.ViewGroup(context) {
    var columnCount = 1; private set
    private var cell = 0

    private fun margins(c: View) = c.layoutParams as MarginLayoutParams
    override fun generateDefaultLayoutParams() = MarginLayoutParams(MarginLayoutParams.MATCH_PARENT, MarginLayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val mode = MeasureSpec.getMode(widthSpec)
        val inner = ((if (mode == MeasureSpec.UNSPECIFIED) minCell else MeasureSpec.getSize(widthSpec)) - paddingLeft - paddingRight).coerceAtLeast(0)
        columnCount = ((inner + gap) / (minCell + gap).coerceAtLeast(1)).coerceAtLeast(1)
        cell = ((inner - gap * (columnCount - 1)) / columnCount).coerceAtLeast(0)
        var total = paddingTop + paddingBottom
        var rowHeight = 0; var inRow = 0; var rows = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            val lp = margins(c)
            val w = MeasureSpec.makeMeasureSpec((cell - lp.leftMargin - lp.rightMargin).coerceAtLeast(0), MeasureSpec.EXACTLY)
            val h = getChildMeasureSpec(heightSpec, paddingTop + paddingBottom + lp.topMargin + lp.bottomMargin, lp.height)
            c.measure(w, h)
            rowHeight = maxOf(rowHeight, c.measuredHeight + lp.topMargin + lp.bottomMargin)
            if (++inRow == columnCount) { total += rowHeight + (if (rows > 0) rowGap else 0); rows++; rowHeight = 0; inRow = 0 }
        }
        if (inRow > 0) total += rowHeight + (if (rows > 0) rowGap else 0)
        setMeasuredDimension(if (mode == MeasureSpec.UNSPECIFIED) inner + paddingLeft + paddingRight else MeasureSpec.getSize(widthSpec), resolveSize(total, heightSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var y = paddingTop; var rowHeight = 0; var inRow = 0; var rows = 0
        var rowTop = y
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            val lp = margins(c)
            if (inRow == 0) rowTop = y + (if (rows > 0) rowGap else 0)
            val left = paddingLeft + inRow * (cell + gap) + lp.leftMargin
            val top = rowTop + lp.topMargin
            c.layout(left, top, left + c.measuredWidth, top + c.measuredHeight)
            rowHeight = maxOf(rowHeight, c.measuredHeight + lp.topMargin + lp.bottomMargin)
            if (++inRow == columnCount) { y = rowTop + rowHeight; rows++; rowHeight = 0; inRow = 0 }
        }
    }
}

/**
 * Two children: beside each other when the width it is given is at least `threshold`, otherwise stacked, one above the other,
 * each laid out as in a vertical LinearLayout (so the stacked form is the page as it was before). Beside each other, the first
 * child takes `firstWidth` (or its own width, or half of the room when it asks to fill), the second the rest, `gap` apart, both
 * top-aligned (or centred up and down with `centerSide`). `centerStacked` centres the first child across the width when stacked.
 * Any other number of visible children is always stacked, with `stackGap` between them. Margins are honoured; weights and gravity are not.
 */
class SideBySideLayout(context: Context, private val threshold: Int, private val firstWidth: Int = 0, private val gap: Int = 0,
                       private val centerStacked: Boolean = false, private val centerSide: Boolean = false, private val stackGap: Int = 0) : android.view.ViewGroup(context) {
    var beside = false; private set

    private fun margins(c: View) = c.layoutParams as MarginLayoutParams
    private fun shown() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != GONE }
    override fun generateDefaultLayoutParams() = MarginLayoutParams(MarginLayoutParams.MATCH_PARENT, MarginLayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams

    private fun heightFor(c: View, heightSpec: Int, used: Int): Int {
        val lp = margins(c)
        val spec = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) heightSpec
            else MeasureSpec.makeMeasureSpec((MeasureSpec.getSize(heightSpec) - used).coerceAtLeast(0), MeasureSpec.AT_MOST)
        return getChildMeasureSpec(spec, lp.topMargin + lp.bottomMargin, lp.height)
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val mode = MeasureSpec.getMode(widthSpec); val size = MeasureSpec.getSize(widthSpec)
        val kids = shown()
        beside = mode != MeasureSpec.UNSPECIFIED && kids.size == 2 && size >= threshold
        if (!beside) {
            var total = paddingTop + paddingBottom; var widest = 0
            for ((i, c) in kids.withIndex()) {
                val lp = margins(c)
                if (i > 0) total += stackGap
                c.measure(getChildMeasureSpec(widthSpec, paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin, lp.width), heightFor(c, heightSpec, total))
                total += c.measuredHeight + lp.topMargin + lp.bottomMargin
                widest = maxOf(widest, c.measuredWidth + lp.leftMargin + lp.rightMargin)
            }
            setMeasuredDimension(resolveSize(widest + paddingLeft + paddingRight, widthSpec), resolveSize(total, heightSpec))
            return
        }
        val inner = size - paddingLeft - paddingRight
        val first = kids[0]; val second = kids[1]
        val la = margins(first); val lb = margins(second)
        val room = inner - gap - la.leftMargin - la.rightMargin - lb.leftMargin - lb.rightMargin
        val specFirst = when {
            firstWidth > 0 -> MeasureSpec.makeMeasureSpec(firstWidth, MeasureSpec.EXACTLY)
            la.width > 0 -> MeasureSpec.makeMeasureSpec(la.width, MeasureSpec.EXACTLY)
            la.width == MarginLayoutParams.WRAP_CONTENT -> MeasureSpec.makeMeasureSpec((room / 2).coerceAtLeast(0), MeasureSpec.AT_MOST)
            else -> MeasureSpec.makeMeasureSpec((room / 2).coerceAtLeast(0), MeasureSpec.EXACTLY)
        }
        first.measure(specFirst, heightFor(first, heightSpec, paddingTop + paddingBottom))
        second.measure(MeasureSpec.makeMeasureSpec((room - first.measuredWidth).coerceAtLeast(0), MeasureSpec.EXACTLY), heightFor(second, heightSpec, paddingTop + paddingBottom))
        val tall = maxOf(first.measuredHeight + la.topMargin + la.bottomMargin, second.measuredHeight + lb.topMargin + lb.bottomMargin)
        setMeasuredDimension(size, resolveSize(tall + paddingTop + paddingBottom, heightSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val kids = shown()
        if (kids.isEmpty()) return
        if (!beside) {
            var y = paddingTop
            val inner = (r - l) - paddingLeft - paddingRight
            for ((i, c) in kids.withIndex()) {
                val lp = margins(c)
                if (i > 0) y += stackGap
                val left = if (centerStacked && i == 0) paddingLeft + (inner - c.measuredWidth) / 2 else paddingLeft + lp.leftMargin
                c.layout(left, y + lp.topMargin, left + c.measuredWidth, y + lp.topMargin + c.measuredHeight)
                y += lp.topMargin + c.measuredHeight + lp.bottomMargin
            }
            return
        }
        val tall = (b - t) - paddingTop - paddingBottom
        var x = paddingLeft
        for (c in kids) {
            val lp = margins(c)
            val own = c.measuredHeight + lp.topMargin + lp.bottomMargin
            val top = paddingTop + lp.topMargin + (if (centerSide) ((tall - own) / 2).coerceAtLeast(0) else 0)
            val left = x + lp.leftMargin
            c.layout(left, top, left + c.measuredWidth, top + c.measuredHeight)
            x = left + c.measuredWidth + lp.rightMargin + gap
        }
    }
}

/**
 * The Now listening page's two parts: the cover box (first child) and everything under the cover (second child).
 * Narrower than `threshold` they stack exactly as a vertical LinearLayout with the cover box weighted 1 did: the second part has
 * its own height and the cover box takes what is left of the height it is given (when that height is fixed), or its own height
 * (when it is not, as inside a scrolling page). From `threshold` wide they stand side by side: the cover box on the left, up to
 * 40% of the width and at most `maxCover`, as tall as the room the page shows (so the cover is never cut), and the second part on
 * the right, centred up and down when it fits and scrolling on its own (it should be a ScrollView) when it does not. The room is
 * the height it is given, or, inside a scrolling page that offers none, the page's own height less [above] (the view over it in the
 * page): a scrolling page passes its height down in the size of its unspecified measure spec. With no room known the pair is as
 * tall as the second part, so the page scrolls instead.
 */
class ListeningStage(context: Context, private val threshold: Int, private val gap: Int, private val maxCover: Int) : android.view.ViewGroup(context) {
    var beside = false; private set
    var above: View? = null
    private val minRoom = (150 * context.resources.displayMetrics.density).toInt()
    override fun generateDefaultLayoutParams() = MarginLayoutParams(MarginLayoutParams.MATCH_PARENT, MarginLayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val size = MeasureSpec.getSize(widthSpec); val heightMode = MeasureSpec.getMode(heightSpec); val heightSize = MeasureSpec.getSize(heightSpec)
        if (childCount < 2) { setMeasuredDimension(size, resolveSize(paddingTop + paddingBottom, heightSpec)); return }
        val cover = getChildAt(0); val info = getChildAt(1)
        val inner = (size - paddingLeft - paddingRight).coerceAtLeast(0)
        beside = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && size >= threshold
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        if (beside) {
            val coverWidth = minOf((inner * 0.4f).toInt(), maxCover)
            val roomHeight = when (heightMode) {
                MeasureSpec.UNSPECIFIED -> if (heightSize > 0) heightSize - (above?.let { a -> (a.layoutParams as? MarginLayoutParams)?.let { a.measuredHeight + it.topMargin + it.bottomMargin } ?: a.measuredHeight } ?: 0) else 0
                else -> heightSize
            }
            val room = if (roomHeight > 0) maxOf(roomHeight, minRoom) else 0
            val width = MeasureSpec.makeMeasureSpec((inner - gap - coverWidth).coerceAtLeast(0), MeasureSpec.EXACTLY)
            if (room > 0) info.measure(width, MeasureSpec.makeMeasureSpec((room - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.AT_MOST))
            else info.measure(width, unbounded)
            val total = if (room > 0) room else info.measuredHeight + paddingTop + paddingBottom
            cover.measure(MeasureSpec.makeMeasureSpec(coverWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((total - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.EXACTLY))
            setMeasuredDimension(size, total)
        } else {
            val exactWidth = MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY)
            info.measure(exactWidth, unbounded)
            if (heightMode == MeasureSpec.EXACTLY) {
                cover.measure(exactWidth, MeasureSpec.makeMeasureSpec((heightSize - paddingTop - paddingBottom - info.measuredHeight).coerceAtLeast(0), MeasureSpec.EXACTLY))
                setMeasuredDimension(size, heightSize)
            } else {
                cover.measure(exactWidth, unbounded)
                setMeasuredDimension(size, cover.measuredHeight + info.measuredHeight + paddingTop + paddingBottom)
            }
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount < 2) return
        val cover = getChildAt(0); val info = getChildAt(1)
        cover.layout(paddingLeft, paddingTop, paddingLeft + cover.measuredWidth, paddingTop + cover.measuredHeight)
        if (beside) {
            val left = paddingLeft + cover.measuredWidth + gap
            val top = paddingTop + ((b - t - paddingTop - paddingBottom - info.measuredHeight) / 2).coerceAtLeast(0)
            info.layout(left, top, left + info.measuredWidth, top + info.measuredHeight)
        } else {
            val top = paddingTop + cover.measuredHeight
            info.layout(paddingLeft, top, paddingLeft + info.measuredWidth, top + info.measuredHeight)
        }
    }
}

/**
 * The Now listening page's author and narrator: one above the other as two lines, or, when [oneLine] says so and both fit,
 * on a single line with a dot between them. Decided each time it is measured. Children: author, narrator (the dot is its own).
 */
class NamesLine(context: Context, private val author: TextView, private val narrator: TextView, private val dot: TextView, private val gap: Int, private val oneLine: () -> Boolean) : android.view.ViewGroup(context) {
    private var single = false
    init { addView(author); addView(narrator); addView(dot) }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec); val inner = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED); val atMost = MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST)
        author.measure(atMost, free); narrator.measure(atMost, free); dot.measure(free, free)
        single = oneLine() && author.measuredWidth + dot.measuredWidth + narrator.measuredWidth <= inner
        val wanted = if (single) View.VISIBLE else View.GONE
        if (dot.visibility != wanted) dot.visibility = wanted
        val high = if (single) maxOf(author.measuredHeight, narrator.measuredHeight) else author.measuredHeight + gap + narrator.measuredHeight
        setMeasuredDimension(width, high + paddingTop + paddingBottom)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val inner = (r - l) - paddingLeft - paddingRight
        if (single) {
            val total = author.measuredWidth + dot.measuredWidth + narrator.measuredWidth
            var x = paddingLeft + (inner - total) / 2; val mid = paddingTop + (b - t - paddingTop - paddingBottom) / 2
            for (v in listOf(author, dot, narrator)) { v.layout(x, mid - v.measuredHeight / 2, x + v.measuredWidth, mid - v.measuredHeight / 2 + v.measuredHeight); x += v.measuredWidth }
        } else {
            author.layout(paddingLeft + (inner - author.measuredWidth) / 2, paddingTop, paddingLeft + (inner + author.measuredWidth) / 2, paddingTop + author.measuredHeight)
            val y = paddingTop + author.measuredHeight + gap
            narrator.layout(paddingLeft + (inner - narrator.measuredWidth) / 2, y, paddingLeft + (inner + narrator.measuredWidth) / 2, y + narrator.measuredHeight)
        }
    }
}

/**
 * A line of parts joined by a middle dot ("Synced on your server · tap to add"). Give it the whole line as text, parts split on
 * the dots; it keeps every part whole: all on one line with the dots when they fit the width it is measured at, otherwise broken
 * only between parts, the dot dropped at each break. A part wider than the line wraps (or ellipsizes, with maxLines) as any text.
 * Decided again whenever the width changes, so a rotation re-flows it. Set `maxLines` above 1 where a break may happen.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class DottedText(context: Context) : TextView(context) {
    private var source: String? = null
    private var inside = false
    private var parts: List<String> = emptyList()
    private var glue = " \u00B7 "
    override fun setText(text: CharSequence?, type: BufferType?) {
        if (inside) { super.setText(text, type); return }
        val s = text?.toString() ?: ""
        if (s == source && type != null) return  // the same line again (a live line is set every second): leave what is laid out
        source = s
        parts = s.split("\u00B7").map { it.trim(' ', '\u00A0') }.filter { it.isNotEmpty() }
        glue = if (s.contains("  \u00B7  ")) "  \u00B7  " else " \u00B7 "
        super.setText(if (parts.size > 1) parts.joinToString(glue) else text, type)
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (parts.size > 1) {
            val room = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(widthSpec) - compoundPaddingLeft - compoundPaddingRight
            val one = parts.joinToString(glue)
            val wanted = if (room <= 0 || paint.measureText(one) <= room) one else {
                val lines = ArrayList<String>(); var line = ""
                for (p in parts) {
                    val joined = if (line.isEmpty()) p else line + glue + p
                    if (line.isNotEmpty() && paint.measureText(joined) > room) { lines += line; line = p } else line = joined
                }
                lines += line; lines.joinToString("\n")
            }
            if (text.toString() != wanted) { inside = true; super.setText(wanted, BufferType.NORMAL); inside = false }
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}

/**
 * Rows of one group (see [LabelFiguresLayout]) that decide together where their figures go: if any row needs them under its
 * label, every row puts them under, so the rows of a group never alternate.
 */
class FigureGroup { internal val rows = ArrayList<LabelFiguresLayout>() }

/**
 * A label and its figures: the label keeps its natural width on one line, the figures go beside it (at the right edge) when both fit
 * and under it (at the left edge) when they do not. With a [group] the rows decide together: all beside, or all under as soon as one
 * row's figures do not fit beside its label. Exactly two children; padding is honoured, margins are not.
 */
class LabelFiguresLayout(context: Context, private val gap: Int, private val group: FigureGroup? = null) : android.view.ViewGroup(context) {
    private var beside = true
    init { group?.rows?.add(this) }
    private val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
    /** Whether, at this width, the figures do not fit beside the label. */
    internal fun needsUnder(widthSpec: Int): Boolean {
        if (childCount < 2) return false
        val inner = (MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        val atMost = MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST)
        val label = getChildAt(0); val figures = getChildAt(1)
        label.measure(atMost, free); figures.measure(atMost, free)
        return label.measuredWidth + gap + figures.measuredWidth > inner
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val inner = (MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (childCount < 2) { setMeasuredDimension(MeasureSpec.getSize(widthSpec), paddingTop + paddingBottom); return }
        val label = getChildAt(0); val figures = getChildAt(1)
        val atMost = MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST)
        beside = !(group?.rows?.any { it.needsUnder(widthSpec) } ?: needsUnder(widthSpec))
        label.measure(atMost, free); figures.measure(atMost, free)
        val tall = if (beside) maxOf(label.measuredHeight, figures.measuredHeight) else label.measuredHeight + figures.measuredHeight
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), tall + paddingTop + paddingBottom)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount < 2) return
        val label = getChildAt(0); val figures = getChildAt(1)
        if (beside) {
            val h = (b - t) - paddingTop - paddingBottom
            label.layout(paddingLeft, paddingTop + (h - label.measuredHeight) / 2, paddingLeft + label.measuredWidth, paddingTop + (h - label.measuredHeight) / 2 + label.measuredHeight)
            val right = (r - l) - paddingRight
            figures.layout(right - figures.measuredWidth, paddingTop + (h - figures.measuredHeight) / 2, right, paddingTop + (h - figures.measuredHeight) / 2 + figures.measuredHeight)
        } else {
            label.layout(paddingLeft, paddingTop, paddingLeft + label.measuredWidth, paddingTop + label.measuredHeight)
            figures.layout(paddingLeft, paddingTop + label.measuredHeight, paddingLeft + figures.measuredWidth, paddingTop + label.measuredHeight + figures.measuredHeight)
        }
    }
}

/** Two texts on one line: the second keeps its natural width, the first takes what is left (and gives way, ellipsised), and the second follows it directly. Padding is honoured. */
class GivingWayRow(context: Context) : android.view.ViewGroup(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val inner = (MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (childCount < 2) { setMeasuredDimension(MeasureSpec.getSize(widthSpec), paddingTop + paddingBottom); return }
        val first = getChildAt(0); val second = getChildAt(1); val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        second.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), free)
        first.measure(MeasureSpec.makeMeasureSpec((inner - second.measuredWidth).coerceAtLeast(0), MeasureSpec.AT_MOST), free)
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), maxOf(first.measuredHeight, second.measuredHeight) + paddingTop + paddingBottom)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount < 2) return
        val first = getChildAt(0); val second = getChildAt(1)
        first.layout(paddingLeft, paddingTop, paddingLeft + first.measuredWidth, paddingTop + first.measuredHeight)
        second.layout(paddingLeft + first.measuredWidth, paddingTop, paddingLeft + first.measuredWidth + second.measuredWidth, paddingTop + second.measuredHeight)
    }
}

/** A vertical space that is `nominal` tall, or a quarter of it while `compact` says so (asked each time it is measured). */
class ShrinkingGap(context: Context, private val nominal: Int, private val compact: () -> Boolean) : View(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(1, if (compact()) nominal / 4 else nominal)
}

/**
 * The app's text field. Where the keyboard would take the whole screen for itself (a phone on its side) it asks Android not to:
 * typing happens in the field, on the page, and the keyboard only covers the lower part.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class PlainEditText(context: Context) : EditText(context) {
    init { ellipsize = android.text.TextUtils.TruncateAt.END; (48 * context.resources.displayMetrics.density).toInt().let { minHeight = it; minimumHeight = it } }  // a field is a tap target: at least 48 dp tall
    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        outAttrs.imeOptions = outAttrs.imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return connection
    }
}

/** Cover images already decoded, by file, date and width: lists redraw often (every search keystroke) and must not decode each cover again. */
private val coverCache = object : android.util.LruCache<String, android.graphics.Bitmap>(24 * 1024 * 1024) {
    override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
}

/** A cover decoded at about the width it is shown at (never the full-size file), or null when the file cannot be read. */
internal fun coverBitmap(path: String, widthPx: Int): android.graphics.Bitmap? {
    val file = java.io.File(path)
    val key = path + "|" + file.lastModified() + "|" + widthPx
    coverCache.get(key)?.let { return it }
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= widthPx) sample *= 2
    val bitmap = android.graphics.BitmapFactory.decodeFile(path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    coverCache.put(key, bitmap)
    return bitmap
}

/**
 * A button whose label can change after it is on screen ("Want to read" becoming "✓ Want to read"). A view with a fixed width and
 * height does not ask its parent to measure again when its text changes, so a [ButtonRow] kept the side-by-side layout it had chosen
 * for the shorter label and the longer one wrapped and was cut. The button and its row are asked to measure again whenever the label changes.
 */
class RowButton(context: Context) : MaterialButton(context) {
    override fun setText(text: CharSequence?, type: android.widget.TextView.BufferType?) {
        super.setText(text, type)
        // forceLayout: without it the row's loose measuring of this button is answered from the size cached for the old label.
        (parent as? ButtonRow)?.let { forceLayout(); it.requestLayout() }
    }
}

/**
 * Buttons side by side while every label fits on one line, one under the other when it does not (large text, a narrow screen).
 * [equal]: side by side each takes an equal share of the width (and stacked each takes the whole width); otherwise each is as
 * wide as its label and they stay to the left. Every button is as tall as the tallest, at least [minHeight]. The children's own
 * layout parameters are not used.
 */
class ButtonRow(context: Context, private val gap: Int, private val equal: Boolean, private val minHeight: Int = 0) : android.view.ViewGroup(context) {
    private fun kids() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
    private var stacked = false

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val kids = kids()
        val avail = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE / 4 else MeasureSpec.getSize(widthSpec)
        if (kids.isEmpty()) { setMeasuredDimension(if (MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY) avail else 0, 0); return }
        val loose = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        kids.forEach { it.measure(loose, loose) }
        val share = (avail - gap * (kids.size - 1)) / kids.size
        stacked = if (equal) kids.any { it.measuredWidth > share } else kids.sumOf { it.measuredWidth } + gap * (kids.size - 1) > avail
        fun exact(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)
        var height: Int
        if (stacked) {
            height = gap * (kids.size - 1)
            for (k in kids) {
                val w = if (equal) avail else minOf(k.measuredWidth, avail)
                k.measure(exact(w), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                k.measure(exact(w), exact(maxOf(k.measuredHeight, minHeight)))
                height += k.measuredHeight
            }
        } else {
            height = maxOf(minHeight, kids.maxOf { it.measuredHeight })
            for (k in kids) k.measure(exact(if (equal) share else k.measuredWidth), exact(height))
        }
        val width = when (MeasureSpec.getMode(widthSpec)) {
            MeasureSpec.EXACTLY -> avail
            else -> if (stacked) kids.maxOf { it.measuredWidth } else kids.sumOf { it.measuredWidth } + gap * (kids.size - 1)
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        var x = 0; var y = 0
        for (k in kids()) {
            if (stacked) { k.layout(0, y, k.measuredWidth, y + k.measuredHeight); y += k.measuredHeight + gap }
            else { k.layout(x, 0, x + k.measuredWidth, k.measuredHeight); x += k.measuredWidth + gap }
        }
    }
}

/**
 * The name on a cover with no picture. It stands in for a picture, so its size is in dp and ignores the system font scale. The
 * side padding is at most a tenth of the width. The size starts at `startSp` (read as dp) and steps down by 1 dp to a floor of
 * 7 dp until the longest word fits the room. A word is never broken: if the longest still does not fit at the floor, the title is
 * one line cut with an ellipsis; otherwise it wraps only between words (never hyphenated) and is cut by whole lines.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class FitWordsText(context: Context, private val startSp: Float, private val lineCap: Int) : TextView(context) {
    private var wantedPad = -1
    init { hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE; breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE; ellipsize = android.text.TextUtils.TruncateAt.END }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (wantedPad < 0) wantedPad = paddingLeft
        val width = MeasureSpec.getSize(widthSpec)
        val pad = minOf(wantedPad, width / 10)
        if (paddingLeft != pad || paddingRight != pad) setPadding(pad, paddingTop, pad, paddingBottom)
        val room = width - 2 * pad
        val parts = text.toString().split(Regex("(?<=-)|\\s+")).filter { it.isNotEmpty() }
        val density = resources.displayMetrics.density
        val probe = android.text.TextPaint(paint)
        fun fits(dp: Float): Boolean { probe.textSize = dp * density; return parts.all { probe.measureText(it) <= room } }
        var dp = startSp
        while (dp > 7f && !fits(dp)) dp -= 1f
        dp = maxOf(dp, minOf(7f, startSp))
        val wordFits = parts.isEmpty() || fits(dp)
        if (textSize != dp * density) setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp * density)
        var lines = if (lineCap > 0) lineCap else Int.MAX_VALUE
        if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) lines = minOf(lines, maxOf(1, (MeasureSpec.getSize(heightSpec) - paddingTop - paddingBottom) / maxOf(1, lineHeight)))
        // A word that does not fit even at the floor is never wrapped inside itself: one line, cut with an ellipsis.
        maxLines = if (wordFits) lines else 1
        super.onMeasure(widthSpec, heightSpec)
    }
}

/**
 * A touch area of at least 48 dp each way for a control drawn smaller, without changing how it looks. The parent gets a
 * [TouchDelegate] that hands a touch landing in the margin around the control (inside the parent) to it; the margin is worked out
 * at touch time, so it follows the control's size at any font scale. A touch that a sibling's own bounds take goes to the sibling
 * first, as the parent only sees touches no child took.
 */
fun View.touchTarget(minDp: Int = 48) {
    fun attach() {
        val group = parent as? ViewGroup ?: return
        val existing = group.touchDelegate
        if (existing == null) group.touchDelegate = TouchTargets(group, minDp).also { it.add(this) }
        else if (existing is TouchTargets) existing.add(this)
    }
    if (parent != null) attach()
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = attach()
        override fun onViewDetachedFromWindow(v: View) {}
    })
}

class TouchTargets(private val group: ViewGroup, private val minDp: Int) : TouchDelegate(Rect(), group) {
    private val views = ArrayList<View>()
    private var target: View? = null
    fun add(v: View) { if (v !in views) views.add(v) }

    private fun reach(v: View, x: Int, y: Int): Boolean {
        if (!v.isShown || !v.isEnabled || v.alpha == 0f || v.parent !== group) return false  // hidden here or in any ancestor, disabled or fully transparent: no touch through the enlarged area
        val min = (minDp * v.resources.displayMetrics.density).toInt()
        val dx = ((min - v.width) / 2).coerceAtLeast(0); val dy = ((min - v.height) / 2).coerceAtLeast(0)
        return x >= v.left - dx && x < v.right + dx && y >= v.top - dy && y < v.bottom + dy
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x.toInt(); val y = event.y.toInt()
            target = views.filter { reach(it, x, y) }.minByOrNull { Math.abs(x - (it.left + it.right) / 2) + Math.abs(y - (it.top + it.bottom) / 2) }
        }
        val v = target ?: return false
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) target = null
        val e = MotionEvent.obtain(event)
        val inside = event.x >= v.left && event.x < v.right && event.y >= v.top && event.y < v.bottom
        // Outside the control's own bounds the touch is placed at its middle, so the control does not read it as moved away.
        if (inside) e.offsetLocation(-v.left.toFloat(), -v.top.toFloat()) else e.setLocation(v.width / 2f, v.height / 2f)
        val handled = v.dispatchTouchEvent(e)
        e.recycle()
        return handled
    }
}

/**
 * The spacing of a stack of cards that can give way together, from natural (`t` = 0) to its minimum (`t` = 1), and a little
 * past natural for a negative `t`: gaps between things and the top and bottom space of a card. Text, covers and buttons never
 * change size. Everything registered moves by the same `t`, so the stack's height is a steady function of it ([ContinueFit]
 * finds the `t` that makes the stack fit). A change here only edits layout parameters and marks the parents for measuring; it
 * never asks for a layout pass by itself, so it is safe inside a measure pass.
 */
class Squeeze(private val ui: BookishUi) {
    private val parts = ArrayList<(Float) -> Unit>()
    private val parents = LinkedHashSet<View>()

    private val shared = ArrayList<View>()
    private val bonus = HashMap<View, Int>()

    /** A gap of `natural` dp that can go down to `min` dp. A `share` gap also takes its part of the pixels that rounding leaves over ([spread]). */
    fun space(parent: LinearLayout, natural: Int, min: Int, share: Boolean = false): View {
        val v = View(ui.context)
        parent.addView(v, LinearLayout.LayoutParams(1, ui.dp(natural)))
        parents.add(parent)
        if (share) shared.add(v)
        parts.add { f -> (v.layoutParams as LinearLayout.LayoutParams).height = at(natural, min, f) + (bonus[v] ?: 0) }
        return v
    }

    fun clearSpread() { bonus.clear() }

    /** Gives `px` pixels, one at a time, to the shared gaps and `last` (the gap after the stack) alike. */
    fun spread(px: Int, last: View) {
        val all = shared + last
        all.forEachIndexed { i, v -> bonus[v] = px / all.size + if (i < px % all.size) 1 else 0 }
    }

    fun bonusOf(v: View) = bonus[v] ?: 0

    /** What the piece does by itself, for a part that is not a plain gap (the stack's last gap). */
    fun part(set: (Float) -> Unit) { parts.add(set) }

    fun at(natural: Int, min: Int, f: Float): Int = Math.max(0, Math.round(ui.dp(natural) - f * (ui.dp(natural) - ui.dp(min))))

    fun apply(f: Float) {
        parts.forEach { it(f) }
        // Every ancestor up to the scroller is measured again: a row between a card and its gaps would otherwise keep its old height.
        parents.forEach { var p: View? = it; while (p != null && p !is ScrollView) { p.forceLayout(); p = p.parent as? View } }
    }
}

/**
 * Makes the continue cards of Home fit the height there is, as a property of the layout: [FitColumn] works it out in every
 * measure pass from the sizes the cards have in that pass, so late content (a title, a cover, a refresh), a rotation, a font
 * scale or a change of the scroller's height all end in a correct fit with nothing to remember to redo. [tail] is the space
 * after the last card (22 dp when the stack fits; one gap when it was fitted) and [squeeze] holds the spaces that can give way.
 * With the next block (the statistics line) whole above the bottom the spacing is natural and the page goes on. Otherwise the
 * spacing is moved from natural (tighter when the cards overrun, wider when the room left cannot show the next block whole;
 * found by halving) until the stack ends exactly one gap above the bottom, so nothing is cut or half shown at the bar and
 * the gap under the last card equals the gaps between the cards. If even the tightest
 * spacing does not fit (a short screen, a phone on its side) nothing changes and the page scrolls.
 */
class ContinueFit(private val content: LinearLayout, private val tail: View, private val squeeze: Squeeze, private val gapDp: Int, private val tailDp: Int, private val ui: BookishUi) {
    /** The `t` the last fit used (negative: more room than natural), meaningful when [engaged]. */
    var chosen = 0f; private set
    /** Whether the last fit changed the spacing (false: natural, tail as usual, or it cannot fit and the page scrolls). */
    var engaged = false; private set
    /** True when even the tightest spacing does not show the third card whole above the bottom (the page scrolls). */
    var cannotFit = false; private set
    /** The overrun at the natural size in px (negative: room left), for tests and reports. */
    var naturalOverrunPx = 0; private set
    /** The block after the tail (the statistics line), for tests; null when there is none. */
    var next: View? = null; private set

    fun usable(body: LinearLayout) = tail.parent === content && content.parent === body

    private fun set(engaged: Boolean, f: Float) {
        squeeze.apply(f)
        val h = if (engaged) squeeze.at(gapDp, 6, f) + squeeze.bonusOf(tail) else ui.dp(tailDp)
        (tail.layoutParams as LinearLayout.LayoutParams).height = h
        content.forceLayout()
    }

    /** The bottom of [view] in [parent] as measured (px); needs `parent` measured and everything before `view` too. */
    private fun bottomIn(parent: LinearLayout, view: View): Int {
        var y = parent.paddingTop
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i)
            if (c.visibility == View.GONE) { if (c === view) break; continue }
            val lp = c.layoutParams as LinearLayout.LayoutParams
            if (c === content && view !== content) return y + lp.topMargin + bottomIn(content, view)
            y += lp.topMargin + c.measuredHeight + lp.bottomMargin
            if (c === view) break
        }
        return y
    }

    /**
     * Measures [body] through [measure] at the spacing that fits [avail] px, and measures it again at that spacing. The next block
     * shown whole above the bottom at natural spacing: natural, the page goes on. Otherwise the spacing tightens (cards overrun)
     * or grows (the room left is too small for the next block) until the stack ends exactly one gap above the bottom, so the gap
     * under the third card equals the gaps between the cards and nothing is cut at the bar.
     */
    fun fit(body: LinearLayout, avail: Int, measure: () -> Unit) {
        fun over(engaged: Boolean, f: Float): Int { set(engaged, f); measure(); return bottomIn(body, tail) - avail }
        squeeze.clearSpread()
        naturalOverrunPx = over(false, 0f)
        engaged = false; cannotFit = false
        val index = content.indexOfChild(tail)
        next = (index + 1 until content.childCount).map { content.getChildAt(it) }.firstOrNull { it.visibility != View.GONE }
        val nextBottom = next?.let { bottomIn(body, it) } ?: bottomIn(body, tail)
        if (nextBottom <= avail) return
        if (over(true, 1f) > 0) { over(false, 0f); cannotFit = true; return }
        var lo = -8f; var hi = 1f
        repeat(12) { val mid = (lo + hi) / 2; if (over(true, mid) > 0) lo = mid else hi = mid }
        // Rounding to pixels moves equal parts together and can leave a few pixels: they are shared out evenly over the gaps.
        val left = -over(true, hi)
        if (left > 0) { squeeze.spread(left, tail); over(true, hi) }
        chosen = hi; engaged = true
    }
}

/** A column that gives its [ContinueFit] the chance to set the spacing in every measure pass. */
class FitColumn(context: android.content.Context) : LinearLayout(context) {
    var fit: ContinueFit? = null

    init { orientation = VERTICAL }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val f = fit
        val avail = (parent as? FitScrollView)?.available ?: 0
        if (f == null || avail <= 0 || !f.usable(this)) { super.onMeasure(widthMeasureSpec, heightMeasureSpec); return }
        f.fit(this, avail) { super.onMeasure(widthMeasureSpec, heightMeasureSpec) }
    }
}

/** A scroller that tells its content how much height it has, and has the content measured again when that changes. */
class FitScrollView(context: android.content.Context) : ScrollView(context) {
    var available = 0; private set

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
        val known = MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED
        val now = if (known) h else 0
        if (now != available) { available = now; getChildAt(0)?.forceLayout() }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
