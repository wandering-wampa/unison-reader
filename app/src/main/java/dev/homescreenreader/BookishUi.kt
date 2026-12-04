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
    val style: String = ReadingState(context).uiTheme
    val isDark: Boolean = ReadingColors.dark(context)
    private fun c(light: String, dark: String) = Color.parseColor(if (isDark) dark else light)

    private data class Palette(
        val paper: String, val surface: String, val surfaceHigh: String,
        val line: String, val edge: String, val ink: String, val heading: String, val muted: String,
        val accent: String, val onAccent: String, val selected: String, val onSelected: String,
        val live: String, val liveText: String, val highlight: String, val error: String, val gold: String = accent,
    )

    private val pal: Palette = when (style) {
        "stage" -> if (isDark) Palette(
            paper = "#070709", surface = "#131318", surfaceHigh = "#1E1E26",
            line = "#23232C", edge = "#2E2E3A", ink = "#F4F4F7", heading = "#FFFFFF", muted = "#9194A6",
            accent = "#E8B954", onAccent = "#120E04", selected = "#FFFFFF", onSelected = "#070709",
            live = "#E8B954", liveText = "#F0C86B", highlight = "#3D3216", error = "#F07067", gold = "#E8B954",
        ) else Palette(
            paper = "#F5F5F7", surface = "#FFFFFF", surfaceHigh = "#E9EBF0",
            line = "#E1E3EA", edge = "#D0D4DF", ink = "#141418", heading = "#09090C", muted = "#616575",
            accent = "#A67412", onAccent = "#FFFFFF", selected = "#101014", onSelected = "#FFFFFF",
            live = "#A67412", liveText = "#8C600C", highlight = "#F3E4BE", error = "#B83B2E", gold = "#A67412",
        )
        "index" -> if (isDark) Palette(
            paper = "#121110", surface = "#1B1917", surfaceHigh = "#252320",
            line = "#302D28", edge = "#3E3A33", ink = "#EAE5DC", heading = "#F7F5EF", muted = "#9B9488",
            accent = "#F05A43", onAccent = "#121110", selected = "#F7F5EF", onSelected = "#121110",
            live = "#F05A43", liveText = "#F6826F", highlight = "#44221C", error = "#F28070", gold = "#F05A43",
        ) else Palette(
            paper = "#F7F5EF", surface = "#FFFFFF", surfaceHigh = "#ECE8DD",
            line = "#D9D3C5", edge = "#BFB8A8", ink = "#181715", heading = "#0E0D0C", muted = "#6B665D",
            accent = "#CF3721", onAccent = "#FFFFFF", selected = "#0E0D0C", onSelected = "#F7F5EF",
            live = "#CF3721", liveText = "#A82A18", highlight = "#F4D1CA", error = "#B52D1A", gold = "#CF3721",
        )
        "deck" -> if (isDark) Palette(
            paper = "#121614", surface = "#1B221F", surfaceHigh = "#252E2A",
            line = "#2A3430", edge = "#36443E", ink = "#E7E5DE", heading = "#F5F4EE", muted = "#929E97",
            accent = "#6BC09E", onAccent = "#0B1712", selected = "#D7ECE3", onSelected = "#121614",
            live = "#6BC09E", liveText = "#84CFAF", highlight = "#1C3F31", error = "#EC8A7A", gold = "#6BC09E",
        ) else Palette(
            paper = "#ECEAE4", surface = "#FAF9F6", surfaceHigh = "#E2DFD7",
            line = "#DDD9CF", edge = "#CAC5B8", ink = "#1E2421", heading = "#111714", muted = "#616A65",
            accent = "#2A6B53", onAccent = "#FAF9F6", selected = "#1B4435", onSelected = "#FAF9F6",
            live = "#2A6B53", liveText = "#215542", highlight = "#CBE3D9", error = "#B84331", gold = "#2A6B53",
        )
        "kinetic" -> if (isDark) Palette(
            paper = "#101012", surface = "#19191D", surfaceHigh = "#232329",
            line = "#3D3D47", edge = "#50505E", ink = "#F2F2ED", heading = "#FFFFFF", muted = "#9A9AA3",
            accent = "#FF5B29", onAccent = "#101012", selected = "#F2F2ED", onSelected = "#101012",
            live = "#FF5B29", liveText = "#FF7E55", highlight = "#4A2013", error = "#FF6B57", gold = "#FF5B29",
        ) else Palette(
            paper = "#F1F1ED", surface = "#FFFFFF", surfaceHigh = "#E5E5DF",
            line = "#1A1A1A", edge = "#1A1A1A", ink = "#101010", heading = "#080808", muted = "#595954",
            accent = "#FF4D1C", onAccent = "#FFFFFF", selected = "#101010", onSelected = "#FFFFFF",
            live = "#FF4D1C", liveText = "#D6370B", highlight = "#FFD2C4", error = "#C82814", gold = "#FF4D1C",
        )
        "atmos" -> if (isDark) Palette(
            paper = "#090D18", surface = "#141B2D", surfaceHigh = "#1E2842",
            line = "#293654", edge = "#35466B", ink = "#EFF4FF", heading = "#FFFFFF", muted = "#9EADD0",
            accent = "#38BDF8", onAccent = "#03131E", selected = "#1D3B5E", onSelected = "#E5F8FF",
            live = "#5EEAD4", liveText = "#5EEAD4", highlight = "#12344D", error = "#F88078", gold = "#5EEAD4",
        ) else Palette(
            paper = "#E9EFF8", surface = "#F7FAFF", surfaceHigh = "#DDE6F5",
            line = "#CFD9EC", edge = "#B8C7E2", ink = "#131B2E", heading = "#0A1020", muted = "#596682",
            accent = "#2563EB", onAccent = "#FFFFFF", selected = "#1D4ED8", onSelected = "#FFFFFF",
            live = "#0284C7", liveText = "#0369A1", highlight = "#CEE4FE", error = "#C4342B", gold = "#0284C7",
        )
        "lounge" -> if (isDark) Palette(
            paper = "#0E0A0C", surface = "#181215", surfaceHigh = "#241B1F",
            line = "#32252A", edge = "#443239", ink = "#F2EAE7", heading = "#FFF8F5", muted = "#A5949A",
            accent = "#E04E5F", onAccent = "#FFFFFF", selected = "#E04E5F", onSelected = "#FFFFFF",
            live = "#DEB478", liveText = "#DEB478", highlight = "#441A21", error = "#F27B85", gold = "#DEB478",
        ) else Palette(
            paper = "#F8F4F2", surface = "#FFFFFF", surfaceHigh = "#EFE7E4",
            line = "#E2D7D3", edge = "#CFC0BA", ink = "#23191C", heading = "#160E11", muted = "#6F5E64",
            accent = "#A6263A", onAccent = "#FFFFFF", selected = "#23191C", onSelected = "#FFF8F5",
            live = "#8C6126", liveText = "#8C6126", highlight = "#F3D3D8", error = "#A6263A", gold = "#8C6126",
        )
        else -> if (isDark) Palette(
            paper = "#0B2231", surface = "#0F2D40", surfaceHigh = "#173B4D",
            line = "#1E4056", edge = "#1E4056", ink = "#F3EEDF", heading = "#F3EEDF", muted = "#A6B4BE",
            accent = "#00B7BC", onAccent = "#062F47", selected = "#FFF5DE", onSelected = "#062F47",
            live = "#00B7BC", liveText = "#5FD3D6", highlight = "#125657", error = "#F0A090", gold = "#00B7BC",
        ) else Palette(
            paper = "#FBF6EA", surface = "#F3EDDE", surfaceHigh = "#EAE2CF",
            line = "#E6DECB", edge = "#CFC3A6", ink = "#1E2B33", heading = "#062F47", muted = "#5F6E78",
            accent = "#064D73", onAccent = "#FFFFFF", selected = "#062F47", onSelected = "#FFF5DE",
            live = "#00B7BC", liveText = "#0B5F62", highlight = "#B3E3E0", error = "#B4412B", gold = "#064D73",
        )
    }

    val paper = Color.parseColor(pal.paper)
    val surface = Color.parseColor(pal.surface)
    val surfaceHigh = Color.parseColor(pal.surfaceHigh)
    val line = Color.parseColor(pal.line)
    val edge = Color.parseColor(pal.edge)
    val ink = Color.parseColor(pal.ink)
    val heading = Color.parseColor(pal.heading)
    val muted = Color.parseColor(pal.muted)
    val accent = Color.parseColor(pal.accent)
    val onAccent = Color.parseColor(pal.onAccent)
    val selected = Color.parseColor(pal.selected)
    val onSelected = Color.parseColor(pal.onSelected)
    val live = Color.parseColor(pal.live)
    val liveText = Color.parseColor(pal.liveText)
    val highlight = Color.parseColor(pal.highlight)
    val gold = Color.parseColor(pal.gold)
    val warn = Color.parseColor("#E0A83A")
    val error = Color.parseColor(pal.error)

    val cardRadiusDp: Int = when (style) {
        "index" -> 3
        "kinetic" -> 5
        "deck" -> 20
        "atmos" -> 22
        "stage" -> 16
        "lounge" -> 16
        else -> 14
    }
    val posterRadiusDp: Int = when (style) {
        "index" -> 2
        "kinetic" -> 4
        "deck" -> 10
        "atmos" -> 16
        "stage" -> 11
        "lounge" -> 10
        else -> 12
    }
    val buttonRadiusDp: Int = when (style) {
        "index" -> 3
        "kinetic" -> 5
        "deck" -> 12
        "stage", "atmos", "lounge" -> 24
        else -> 14
    }
    val cardStrokeDp: Int = when (style) {
        "deck" -> 0
        "kinetic" -> 2
        else -> 1
    }

    val serif: Typeface = Typeface.createFromAsset(context.assets, "fonts/Literata-Regular.ttf")
    val serifBold: Typeface = runCatching { Typeface.createFromAsset(context.assets, "fonts/Literata-SemiBold.ttf") }.getOrDefault(serif)
    val sansMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val mono: Typeface = Typeface.MONOSPACE
    val displayFace: Typeface = when (style) {
        "stage", "deck", "atmos" -> sansMedium
        "kinetic" -> Typeface.create("sans-serif", Typeface.BOLD)
        "index", "lounge" -> serifBold
        else -> serif
    }
    fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    fun shape(color: Int, radius: Int = cardRadiusDp) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    fun cardBg(fill: Int = surface, radius: Int = cardRadiusDp, stroke: Int = cardStrokeDp) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke > 0) setStroke(dp(stroke), line)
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
    /** A row that spans its page's width, for a page's top bar or a fold header (see [SpanRow]). */
    fun topRow() = SpanRow(context).apply { gravity = Gravity.CENTER_VERTICAL }
    /** A row never wider than `maxDp`, centred by its parent (see [CappedLinear]). */
    fun cappedRow(maxDp: Int) = CappedLinear(context, dp(maxDp)).apply { gravity = Gravity.CENTER_VERTICAL }
    /** Buttons in a row that stacks when a label would not fit on one line (see [ButtonRow]). */
    fun buttonRow(equal: Boolean, minHeight: Int = 0, gap: Int = 8) = ButtonRow(context, dp(gap), equal, dp(minHeight))
    /** A label with its figures (see [LabelFiguresLayout]). */
    fun labelFigures(gap: Int = 12, group: FigureGroup? = null) = LabelFiguresLayout(context, dp(gap), group)
    fun text(value: String, size: Float = 16f, literary: Boolean = false) = TextView(context).apply {
        text = value; textSize = size; setTextColor(if (literary) heading else ink)
        typeface = if (literary) displayFace else Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }
    /** Monospaced technical label (resolutions, timecodes, specs) for Index/Kinetic/Stage themes. */
    fun monoText(value: String, size: Float = 11f, color: Int = muted) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); typeface = mono; includeFontPadding = false
    }
    /** Text made of parts joined by a middle dot, broken only between parts (see [DottedText]). Give it `maxLines` above 1. */
    fun dotted(value: String, size: Float = 16f) = DottedText(context).apply {
        text = value; textSize = size; setTextColor(ink)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }
    /** A small spaced label: one line, its size giving way before it would wrap or be cut (see [FitLineText]). */
    fun caption(value: String) = FitLineText(context).apply {
        text = value; textSize = 11f; setTextColor(muted)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        includeFontPadding = false; letterSpacing = .13f
    }
    fun space(parent: LinearLayout, height: Int) { parent.addView(View(context), LinearLayout.LayoutParams(1, dp(height))) }
    fun rule(parent: LinearLayout) { parent.addView(View(context).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(-1, dp(1))) }
    fun button(value: String, primary: Boolean = false, action: () -> Unit): MaterialButton =
        RowButton(context).apply {
            text = value; isAllCaps = false; textSize = 14f
            minWidth = dp(48); minimumWidth = dp(48); minHeight = dp(48)  // a touch area of at least 48 dp each way; only a label narrower than that (the "All" tab) draws wider
            insetTop = dp(3); insetBottom = dp(3); cornerRadius = dp(buttonRadiusDp)
            setPadding(dp(16), 0, dp(16), 0)
            backgroundTintList = ColorStateList.valueOf(if (primary) accent else surface)
            if (!primary) edge(this, surface)
            setTextColor(if (primary) onAccent else ink)
            setOnClickListener { action() }
            touchTarget()
        }
    /**
     * Tints a button `fill`. A button filled with `surface` gets the 1 dp `line` edge that cards have, so it does not blend into the card
     * in the dark theme; any other fill gets an edge of its own colour, which shows nothing. Used where a button changes between
     * selected and not (the tab rows and chips), so the edge follows the fill.
     */
    fun edge(b: MaterialButton, fill: Int) {
        b.backgroundTintList = ColorStateList.valueOf(fill)
        b.strokeWidth = dp(if (style == "kinetic") 2 else if (style == "deck") 0 else 1)
        b.strokeColor = ColorStateList.valueOf(if (fill == surface) edge else fill)
    }
    /** The name shown on a cover with no picture: serif, centred, no word broken inside itself (the size steps down to 9 sp to fit the longest), cut by whole lines. `maxLines` 0 means as many as fit. */
    fun coverTitle(value: String, size: Float, padH: Int, padV: Int, maxLines: Int) = FitWordsText(context, size, maxLines).apply {
        text = value; setTextColor(heading); typeface = serif; includeFontPadding = false
        gravity = Gravity.CENTER; setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

    /** The title or name under a cover or tile: serif, never broken inside a word (see [CaptionText]); `maxLines` as the caller had it. */
    fun coverCaption(value: String, size: Float = 13f, maxLines: Int = 2) = CaptionText(context).apply {
        text = value; textSize = size; setTextColor(heading); typeface = serif; includeFontPadding = false
        this.maxLines = maxLines
    }

    /** A thin progress bar, 3 dp tall when given `LinearLayout.LayoutParams(-1, dp(3))`. */
    fun progressBar(percent: Int) = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100; progress = percent.coerceIn(0, 100); progressTintList = ColorStateList.valueOf(accent); progressBackgroundTintList = ColorStateList.valueOf(line)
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
            background = when (style) {
                "default" -> GradientDrawable().apply { setColor(paper); cornerRadius = dp(14).toFloat(); setStroke(dp(1), line) }
                "deck" -> shape(surface, 20)
                "index" -> GradientDrawable().apply { setColor(paper); cornerRadius = dp(3).toFloat(); setStroke(dp(1), line) }
                "kinetic" -> GradientDrawable().apply { setColor(surface); cornerRadius = dp(5).toFloat(); setStroke(dp(2), line) }
                else -> cardBg(surface, cardRadiusDp, cardStrokeDp)
            }
            if (style == "deck") elevation = dp(3).toFloat()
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
    /** A cover with no picture gets a 1 dp `edge` outline, so a cream tile does not vanish into a cream page. */
    fun showPlaceholder(label: View) {
        card.removeAllViews(); cardHeight(slotHeight); card.addView(label, LayoutParams(-1, -1))
        card.foreground = GradientDrawable().apply { setColor(0); cornerRadius = ui.dp(5).toFloat(); setStroke(ui.dp(1), ui.edge) }
    }
    fun showBitmap(bitmap: Bitmap) = show(ImageView(context).apply { setImageBitmap(bitmap) }, bitmap.width, bitmap.height)
    /** An image file; a file that cannot be read leaves what was shown. */
    fun showFile(file: java.io.File) {
        // Downsampled and cached like every other cover, never a full-size decode on the main thread.
        showBitmap(coverBitmap(file.path, slotWidth) ?: return)
    }
    private fun show(image: ImageView, imageWidth: Int, imageHeight: Int) {
        image.scaleType = ImageView.ScaleType.FIT_CENTER
        val shape = (imageWidth.toFloat() / imageHeight.coerceAtLeast(1)).coerceIn(2f / 3f, 1f)
        card.removeAllViews(); card.foreground = null; card.addView(image, LayoutParams(-1, -1))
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
            "sliders" -> "M4 7 H13 M17 7 H20 M4 17 H7 M11 17 H20 M15 5 V9 M9 15 V19"
            "download" -> "M12 4 V15 M7 10 L12 15 L17 10 M5 19 H19"
            "check" -> "M5 12 L10 17 L19 7"
            "home" -> "M4 11 L12 4 L20 11 V20 H14 V14 H10 V20 H4 Z"
            "comics" -> "M3 4h8v7H3zM13 4h8v4h-8zM13 10h8v10h-8zM3 13h8v7H3z"
            "watch" -> "M7 5 L19 12 L7 19 Z"
            "movies" -> "M3 5 H21 V19 H3 Z M7 5 V19 M17 5 V19 M3 12 H7 M17 12 H21"
            "tv" -> "M3 6 H21 V18 H3 Z M8 21 H16 M9 3 L12 6 L15 3"
            "collections" -> "M12 4 L21 9 L12 14 L3 9 Z M3 13 L12 18 L21 13 M3 17 L12 22 L21 17"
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
        // One column wider than 640 dp (just under the width that fits a second) stays 640 dp, at the start edge.
        if (columnCount == 1 && minCell >= 200 * resources.displayMetrics.density) cell = minOf(cell, (640 * resources.displayMetrics.density).toInt())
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
 * each laid out as in a vertical LinearLayout (the stacked form is a plain vertical column). Beside each other, the first
 * child takes `firstWidth` (or its own width, or half of the room when it asks to fill), the second the rest, `gap` apart, both
 * top-aligned (or centred up and down with `centerSide`). `centerStacked` centres the first child across the width when stacked.
 * Any other number of visible children is always stacked, with `stackGap` between them. Margins are honoured; weights and gravity are not.
 */
class SideBySideLayout(context: Context, private val threshold: Int, private val firstWidth: Int = 0, private val gap: Int = 0,
                       private val centerStacked: Boolean = false, private val centerSide: Boolean = false, private val stackGap: Int = 0) : android.view.ViewGroup(context) {
    var beside = false; private set
    /** A text field or a button in the block is never wider than this (560 dp), stacked or side by side. */
    private val capPx = (FitColumn.NARROW_DP * context.resources.displayMetrics.density).toInt()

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
                val room = paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin
                val cappedWidth = if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && MeasureSpec.getSize(widthSpec) - room > capPx) MeasureSpec.makeMeasureSpec(capPx + room, MeasureSpec.getMode(widthSpec)) else widthSpec
                c.measure(getChildMeasureSpec(cappedWidth, room, lp.width), heightFor(c, heightSpec, total))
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
        second.measure(MeasureSpec.makeMeasureSpec(minOf((room - first.measuredWidth).coerceAtLeast(0), capPx), MeasureSpec.EXACTLY), heightFor(second, heightSpec, paddingTop + paddingBottom))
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
 * They stand side by side only when the width is at least `threshold` and wider than the room the page shows is tall (decided at
 * every measure, so a rotation in place decides again); otherwise they stack. Stacked, they are one column in the middle, at most
 * 560 dp wide: the second part has its own height and the cover box takes what is left of the room (from 96 dp, so when the rest
 * does not leave that much the page scrolls), at most 340 dp of cover (364 with the box's own padding) in a column that wide,
 * and a column that leaves room over stands in the middle up and down. Side by side the cover box stands on the left, up to
 * 40% of the width and at most `maxCover`, as tall as the room the page shows (so the cover is never cut), and the second part on
 * the right, centred up and down when it fits. When it does not, the gaps of the second part ([gapScale], read by its
 * [ShrinkingGap]s) give way until [keep] (the transport row) is whole above the bottom, and what is left scrolls on its own (it
 * should be a ScrollView). The room is the height it is given, or, inside a scrolling page that offers none, the page's own height
 * less [above] (the view over it in the page): a scrolling page passes its height down in the size of its unspecified measure
 * spec. With no room known the pair is as tall as the second part, so the page scrolls instead.
 */
class ListeningStage(context: Context, private val threshold: Int, private val gap: Int, private val maxCover: Int) : android.view.ViewGroup(context) {
    var beside = false; private set
    var above: View? = null
    /** A view in the second part that must be whole on the first screen when the stage is beside (the transport row). */
    var keep: View? = null
    /** A line of the second part that goes when even the tightest gaps do not leave [keep] whole (the book's own times). */
    var optional: View? = null
    /** 1 for the gaps as they are drawn, down to 0 when the second part has to give way so that [keep] is whole. */
    var gapScale = 1f; private set
    private var stackTop = 0
    private val minRoom = (150 * context.resources.displayMetrics.density).toInt()
    override fun generateDefaultLayoutParams() = MarginLayoutParams(MarginLayoutParams.MATCH_PARENT, MarginLayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams

    private fun aboveHeight() = above?.let { a -> (a.layoutParams as? MarginLayoutParams)?.let { a.measuredHeight + it.topMargin + it.bottomMargin } ?: a.measuredHeight } ?: 0

    /** The room the page shows for the stage (px): its own height when given, the page's less [above] when the page only passes its height down; 0 when unknown. */
    private fun roomOf(heightMode: Int, heightSize: Int) = when (heightMode) {
        MeasureSpec.UNSPECIFIED -> if (heightSize > 0) (heightSize - aboveHeight()).coerceAtLeast(1) else 0
        else -> heightSize
    }

    /** Whether the parts stand side by side in a width of `width` px (page padding left out) and a page that passes down `pageHeight` px. */
    fun besideFor(width: Int, pageHeight: Int): Boolean {
        val room = if (pageHeight > 0) (pageHeight - aboveHeight()).coerceAtLeast(1) else 0
        return width >= threshold && (room <= 0 || width > room)
    }

    /** The factor a [ShrinkingGap] of the second part is drawn at. */
    fun gapFactor() = (if (beside) .25f else 1f) * gapScale

    private fun infoColumn(info: View) = ((info as? ViewGroup)?.getChildAt(0) as? ViewGroup)

    /** Everything in the second part is measured again: a gap's size changed. */
    private fun dirty(info: View) {
        info.forceLayout()
        infoColumn(info)?.let { c -> c.forceLayout(); for (i in 0 until c.childCount) if (c.getChildAt(i) is ShrinkingGap) c.getChildAt(i).forceLayout() }
    }

    /** The bottom of [keep] in the second part as measured (px), 0 when there is none. */
    private fun keepBottom(info: View): Int {
        val column = infoColumn(info) ?: return 0; val k = keep ?: return 0
        var y = column.paddingTop
        for (i in 0 until column.childCount) {
            val c = column.getChildAt(i)
            if (c.visibility == GONE) continue
            val lp = c.layoutParams as? MarginLayoutParams
            y += (lp?.topMargin ?: 0) + c.measuredHeight + (lp?.bottomMargin ?: 0)
            if (c === k) return y
        }
        return 0
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val size = MeasureSpec.getSize(widthSpec); val heightMode = MeasureSpec.getMode(heightSpec); val heightSize = MeasureSpec.getSize(heightSpec)
        if (childCount < 2) { setMeasuredDimension(size, resolveSize(paddingTop + paddingBottom, heightSpec)); return }
        val cover = getChildAt(0); val info = getChildAt(1)
        val inner = (size - paddingLeft - paddingRight).coerceAtLeast(0)
        val room = roomOf(heightMode, heightSize)
        beside = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && size >= threshold && (room <= 0 || inner > room)
        val unbounded = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        stackTop = 0
        if (beside) {
            val coverWidth = minOf((inner * 0.4f).toInt(), maxCover)
            val shown = if (room > 0) maxOf(room, minRoom) else 0
            val width = MeasureSpec.makeMeasureSpec((inner - gap - coverWidth).coerceAtLeast(0), MeasureSpec.EXACTLY)
            val spec = if (shown > 0) MeasureSpec.makeMeasureSpec((shown - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.AT_MOST) else unbounded
            val avail = shown - paddingTop - paddingBottom
            fun measureInfo(scale: Float) { gapScale = scale; dirty(info); info.measure(width, spec) }
            fun fits() = keepBottom(info) <= avail
            optional?.let { if (it.visibility == GONE) it.visibility = VISIBLE }
            measureInfo(1f)
            if (shown > 0 && keep != null && !fits()) {
                // The gaps give way (all together) until the transport row is whole; what is under it scrolls. When even no gap is
                // enough, the optional line goes too, and the gaps are given back as far as the room allows.
                measureInfo(0f)
                val line = optional
                if (!fits() && line != null) { line.visibility = GONE; measureInfo(0f) }
                if (fits()) {
                    var lo = 0f; var hi = 1f
                    repeat(8) { val mid = (lo + hi) / 2; measureInfo(mid); if (fits()) lo = mid else hi = mid }
                    measureInfo(lo)
                }
            }
            val total = if (shown > 0) shown else info.measuredHeight + paddingTop + paddingBottom
            cover.measure(MeasureSpec.makeMeasureSpec(coverWidth, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec((total - paddingTop - paddingBottom).coerceAtLeast(0), MeasureSpec.EXACTLY))
            setMeasuredDimension(size, total)
        } else {
            // Stacked, the parts are never wider than 560 dp, and stand in the middle.
            val column = minOf(inner, (FitColumn.NARROW_DP * resources.displayMetrics.density).toInt())
            val exactWidth = MeasureSpec.makeMeasureSpec(column, MeasureSpec.EXACTLY)
            val density = resources.displayMetrics.density
            optional?.let { if (it.visibility == GONE) it.visibility = VISIBLE }
            gapScale = 1f; dirty(info)
            info.measure(exactWidth, unbounded)
            // The cover takes what is left of the room, from 96 dp of cover (the box adds 24 dp of padding); a column as wide as a
            // tablet's shows at most 340 dp of it, and stands in the middle up and down when it leaves room over.
            val floor = (120 * density).toInt()
            val ceiling = if (column >= (500 * density).toInt()) (364 * density).toInt() else Int.MAX_VALUE
            if (room > 0) {
                val coverHeight = (room - paddingTop - paddingBottom - info.measuredHeight).coerceIn(floor, ceiling)
                cover.measure(exactWidth, MeasureSpec.makeMeasureSpec(coverHeight, MeasureSpec.EXACTLY))
                val total = coverHeight + info.measuredHeight + paddingTop + paddingBottom
                if (heightMode == MeasureSpec.EXACTLY) { stackTop = ((heightSize - total) / 2).coerceAtLeast(0); setMeasuredDimension(size, maxOf(heightSize, total)) }
                else setMeasuredDimension(size, total)
            } else {
                cover.measure(exactWidth, unbounded)
                setMeasuredDimension(size, cover.measuredHeight + info.measuredHeight + paddingTop + paddingBottom)
            }
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (childCount < 2) return
        val cover = getChildAt(0); val info = getChildAt(1)
        val centre = if (beside) 0 else ((r - l) - paddingLeft - paddingRight - cover.measuredWidth) / 2
        cover.layout(paddingLeft + centre, paddingTop + stackTop, paddingLeft + centre + cover.measuredWidth, paddingTop + stackTop + cover.measuredHeight)
        if (beside) {
            val left = paddingLeft + cover.measuredWidth + gap
            val top = paddingTop + ((b - t - paddingTop - paddingBottom - info.measuredHeight) / 2).coerceAtLeast(0)
            info.layout(left, top, left + info.measuredWidth, top + info.measuredHeight)
        } else {
            val top = paddingTop + stackTop + cover.measuredHeight
            info.layout(paddingLeft + centre, top, paddingLeft + centre + info.measuredWidth, top + info.measuredHeight)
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
    /** Set for a line in a fixed place: at its own size on up to `maxLines` lines broken at the dots; only when that does not fit does its size give way, as little as needed, to 10 dp of rendered text. */
    var shrinks = false
    private var nominal = -1f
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
        // A line of fixed width whose new text takes as many lines as the old would be laid out again without a measure pass, and the breaks are made in the measure pass.
        if (parts.size > 1) requestLayout()
    }
    /** The text as lines of whole parts for `room` px at the paint's current size. */
    private fun linesFor(room: Int, p: android.graphics.Paint): List<String> {
        val lines = ArrayList<String>(); var line = ""
        for (part in parts) {
            val joined = if (line.isEmpty()) part else line + glue + part
            if (line.isNotEmpty() && p.measureText(joined) > room) { lines += line; line = part } else line = joined
        }
        lines += line
        return lines
    }

    /**
     * The size (px) a shrinking line is drawn at: its own size when it fits on the most lines allowed (broken at the dots), else the
     * largest size, in half dp steps, at which it does, else the floor.
     */
    private fun shrunk(room: Int): Float {
        val density = resources.displayMetrics.density
        val floor = minOf(10f * density, nominal)
        val probe = android.text.TextPaint(paint)
        val cap = if (maxLines in 1 until Int.MAX_VALUE) maxLines else Int.MAX_VALUE
        fun fits(px: Float): Boolean { probe.textSize = px; val l = linesFor(room, probe); return l.size <= cap && l.all { probe.measureText(it) <= room } }
        var size = nominal
        while (size > floor && !fits(size)) size -= density * .5f
        return maxOf(size, floor)
    }

    override fun setTextSize(unit: Int, size: Float) { super.setTextSize(unit, size); if (!inside) nominal = -1f }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (nominal < 0) nominal = textSize
        if (parts.size > 1) {
            val room = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(widthSpec) - compoundPaddingLeft - compoundPaddingRight
            if (shrinks && room in 1 until Int.MAX_VALUE) {
                val size = shrunk(room)
                if (textSize != size) { inside = true; setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size); inside = false }
            }
            val one = parts.joinToString(glue)
            val wanted = if (room <= 0 || paint.measureText(one) <= room) one else linesFor(room, paint).joinToString("\n")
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

/** A vertical space that is `nominal` tall times the factor `factor` gives (asked each time it is measured). */
class ShrinkingGap(context: Context, private val nominal: Int, private val factor: () -> Float) : View(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(1, (nominal * factor()).toInt())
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

private val WORD_BREAK = Regex("(?<=-)|\\s+")

/**
 * The name on a cover with no picture. It stands in for a picture, so its size is in dp and ignores the system font scale. The
 * side padding is at most a tenth of the width. The size starts at `startSp` (read as dp) and steps down by 1 dp to a floor of
 * 7 dp until the longest word fits the room. A word is never broken: if the longest still does not fit at the floor, the title is
 * one line cut with an ellipsis; otherwise it wraps only between words (never hyphenated) and is cut by whole lines.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class FitWordsText(context: Context, private val startSp: Float, private val lineCap: Int) : TextView(context) {
    private var wantedPad = -1
    /** Measures the title at trial sizes; kept so a measure pass allocates nothing. */
    private val probe = android.text.TextPaint()
    init { hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE; breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE; ellipsize = android.text.TextUtils.TruncateAt.END }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (wantedPad < 0) wantedPad = paddingLeft
        val width = MeasureSpec.getSize(widthSpec)
        val pad = minOf(wantedPad, width / 10)
        if (paddingLeft != pad || paddingRight != pad) setPadding(pad, paddingTop, pad, paddingBottom)
        val room = width - 2 * pad
        val parts = text.toString().split(WORD_BREAK).filter { it.isNotEmpty() }
        val density = resources.displayMetrics.density
        probe.set(paint)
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
 * The top of a page with a grid under it: a block of details (first child) and a block of buttons (second child) that share the
 * page's left and right edges with the grid. From `threshold` of width the details stand at the left and the buttons at the right
 * edge, centred against the details, in a column of 280 to 480 dp (as wide as the longest label needs, from a third of the width);
 * below it they stack, each as wide as the page (always under 680 dp then). The pair spans its page (see [FitColumn]).
 */
class HeadAndActions(context: Context, private val threshold: Int, private val gap: Int, private val stackGap: Int) : android.view.ViewGroup(context) {
    private val density = context.resources.displayMetrics.density
    private var beside = false
    private fun exact(px: Int) = MeasureSpec.makeMeasureSpec(px.coerceAtLeast(0), MeasureSpec.EXACTLY)
    private val loose = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val head = getChildAt(0); val acts = getChildAt(1)
        val mode = MeasureSpec.getMode(widthSpec); val size = MeasureSpec.getSize(widthSpec)
        beside = mode != MeasureSpec.UNSPECIFIED && size >= threshold
        if (!beside) {
            val spec = if (mode == MeasureSpec.UNSPECIFIED) widthSpec else exact(size)
            head.measure(spec, loose); acts.measure(spec, loose)
            val between = if (acts.measuredHeight > 0) stackGap else 0
            setMeasuredDimension(if (mode == MeasureSpec.UNSPECIFIED) maxOf(head.measuredWidth, acts.measuredWidth) else size, head.measuredHeight + between + acts.measuredHeight)
            return
        }
        acts.measure(loose, loose)
        val minHead = (300 * density).toInt(); val most = (480 * density).toInt(); val least = (280 * density).toInt()
        val hi = minOf(most, size - gap - minHead)
        val lo = minOf(least, hi)
        // A button's height is fixed, so a label that wraps is clipped: the column is as wide as its longest label on one line needs,
        // and when the room beside the details is too narrow for that the buttons go under the details instead.
        val need = maxOf(acts.measuredWidth, longestLabel(acts))
        if (need > hi) {
            beside = false
            head.measure(exact(size), loose); acts.measure(exact(minOf(size, (640 * density).toInt())), loose)
            setMeasuredDimension(size, head.measuredHeight + (if (acts.measuredHeight > 0) stackGap else 0) + acts.measuredHeight)
            return
        }
        val a = maxOf(need, size / 3).coerceIn(lo, hi)
        acts.measure(exact(a), loose)
        head.measure(exact(size - gap - a), loose)
        setMeasuredDimension(size, maxOf(head.measuredHeight, acts.measuredHeight))
    }

    /** The width the widest label under `v` needs on one line, with its own padding. */
    private fun longestLabel(v: View): Int = when (v) {
        is android.widget.TextView -> Math.ceil(v.paint.measureText(v.text.toString()).toDouble()).toInt() + v.paddingLeft + v.paddingRight + 1
        is android.view.ViewGroup -> (0 until v.childCount).maxOfOrNull { longestLabel(v.getChildAt(it)) } ?: 0
        else -> 0
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val head = getChildAt(0); val acts = getChildAt(1)
        head.layout(0, 0, head.measuredWidth, head.measuredHeight)
        if (beside) {
            val top = (((b - t) - acts.measuredHeight) / 2).coerceAtLeast(0)
            acts.layout(r - l - acts.measuredWidth, top, r - l, top + acts.measuredHeight)
        } else {
            val top = head.measuredHeight + if (acts.measuredHeight > 0) stackGap else 0
            acts.layout(0, top, acts.measuredWidth, top + acts.measuredHeight)
        }
    }
}

/**
 * The title under a cover. It wraps only between words (and after a hyphen), never inside one. When the longest word is wider
 * than the room, the size steps down by half a dp at a time to a floor of 88% of the size it was given; a word that
 * still does not fit is cut with an ellipsis at the end of its line, so the line count (`maxLines`) is what the caller set.
 * Decided at every measure from the width it is given, not from the font scale.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class CaptionText(context: Context) : TextView(context) {
    private var nominal = -1f
    private var inside = false
    private var full: CharSequence = ""
    private var shown: CharSequence = ""
    private val probe = android.text.TextPaint()
    init { hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE; breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE; ellipsize = android.text.TextUtils.TruncateAt.END }
    override fun setTextSize(unit: Int, size: Float) { super.setTextSize(unit, size); if (!inside) nominal = -1f }
    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        if (!inside) { full = text ?: ""; shown = full; if (described) { contentDescription = null; described = false } }
    }
    /** True while this view's content description is the whole caption, set because a word of it is shown cut. */
    private var described = false
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (nominal < 0) nominal = textSize
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && full.isNotEmpty()) {
            val density = resources.displayMetrics.density
            val room = (MeasureSpec.getSize(widthSpec) - compoundPaddingLeft - compoundPaddingRight).coerceAtLeast(1)
            val words = full.toString().split(WORD_BREAK).filter { it.isNotEmpty() }
            probe.set(paint)
            fun fits(px: Float): Boolean { probe.textSize = px; return words.all { probe.measureText(it) <= room } }
            // Not below 88%: captions in one row of covers must not end up at visibly different sizes.
            val floor = nominal * .88f
            var size = nominal
            while (size > floor && !fits(size)) size -= density * .5f
            size = maxOf(size, floor)
            probe.textSize = size
            // Words still too wide are cut with an ellipsis, each at its own end.
            var cut = full.toString()
            for (w in words) if (probe.measureText(w) > room) cut = cut.replace(w, android.text.TextUtils.ellipsize(w, probe, room.toFloat(), android.text.TextUtils.TruncateAt.END).toString())
            inside = true
            if (textSize != size) setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
            if (cut != shown.toString()) { shown = cut; setText(cut) }
            inside = false
            // A caption shown with a word cut is still read out, and known to the layout audit, by its whole text.
            if (cut != full.toString()) { if (!described) { contentDescription = full; described = true } }
            else if (described) { contentDescription = null; described = false }
        }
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
    touchTargetViews.add(this)
    fun attach(): Boolean {
        val group = parent as? ViewGroup ?: return false
        val existing = group.touchDelegate
        if (existing == null) group.touchDelegate = TouchTargets(group, minDp).also { it.add(this) }
        else if (existing is TouchTargets) existing.add(this)
        return true
    }
    if (attach()) return
    // Not in a parent yet: one listener, gone as soon as the view has been placed.
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { if (attach()) v.removeOnAttachStateChangeListener(this) }
        override fun onViewDetachedFromWindow(v: View) {}
    })
}

/** Views that asked for a touch target, so one taken out of its group and put back (or into another) gets its area again. */
private val touchTargetViews: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

/** The group's one [TouchDelegate] for all its small controls; it forgets a control when the group removes it. */
class TouchTargets(private val group: ViewGroup, private val minDp: Int) : TouchDelegate(Rect(), group) {
    private val views = ArrayList<View>()
    private var target: View? = null
    fun add(v: View) { if (v !in views) views.add(v) }

    init {
        // The group's one hierarchy listener (nothing else in the app sets one on these groups).
        group.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) { if (child != null && child in touchTargetViews) add(child) }
            override fun onChildViewRemoved(parent: View?, child: View?) { views.remove(child); if (target === child) target = null }
        })
    }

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

/**
 * A row that spans the page's width instead of taking a width class of its own: a page's top bar (the wordmark or the back
 * arrow, the title, the icons), or a fold header over the grid it opens. Only [FitColumn] reads the difference.
 */
class SpanRow(context: Context) : LinearLayout(context)

/** A frame that takes the whole page, edge to edge (the comic reader's stage): see [FitColumn]. */
class FullFrame(context: Context) : FrameLayout(context)

/** A row of cells for a grid that adds columns with width (the comic grids): the page takes the full width for it (see [FitColumn]). */
class WideRow(context: Context) : LinearLayout(context)

/**
 * A linear layout that is never wider than `maxWidth` px: given more room it measures at `maxWidth` and its parent (a vertical
 * LinearLayout with a centred `gravity` in the child's layout parameters, or a FrameLayout with one) places it in the middle.
 * For controls drawn in a bar whose background spans the screen.
 */
class CappedLinear(context: Context, private val maxWidth: Int) : LinearLayout(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val mode = MeasureSpec.getMode(widthSpec); val size = MeasureSpec.getSize(widthSpec)
        super.onMeasure(if (mode != MeasureSpec.UNSPECIFIED && size > maxWidth) MeasureSpec.makeMeasureSpec(maxWidth, if (mode == MeasureSpec.EXACTLY) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST) else widthSpec, heightSpec)
    }
}

/**
 * A row of equal cells, none wider than `maxCell`, as a group in the middle of the width it is given: the bottom bar's tabs.
 * `labels` are the tabs' text views: they share one text size, the largest (down to `floorDp` of rendered text) at which every
 * label is on one line in its cell, so one tab never has a smaller label than its neighbours.
 */
class TabRow(context: Context, private val maxCell: Int, private val labels: List<TextView>, private val floorDp: Float = 10f) : android.view.ViewGroup(context) {
    /** Measures the labels at trial sizes; kept so a measure pass allocates nothing. */
    private val probe = android.text.TextPaint()
    private var nominal: List<Float>? = null
    private fun kids() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val kids = kids()
        val width = MeasureSpec.getSize(widthSpec)
        if (kids.isEmpty()) { setMeasuredDimension(width, 0); return }
        val inner = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val cell = minOf(maxCell, inner / kids.size)
        // One size for every label: the largest that fits them all (the floor when none does).
        val density = resources.displayMetrics.density
        val room = (cell - 4 * density).coerceAtLeast(1f)
        val top = (nominal ?: labels.map { it.textSize }.also { nominal = it }).maxOrNull() ?: 0f
        var size = top
        fun fits(px: Float) = labels.all { l -> probe.set(l.paint); probe.textSize = px; probe.measureText(l.text.toString()) <= room }
        val floor = minOf(floorDp * density, top)
        while (size > floor && !fits(size)) size -= density * .5f
        size = maxOf(size, floor)
        for (l in labels) if (l.textSize != size) l.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size)
        var high = 0
        val loose = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (k in kids) { k.measure(MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY), loose); high = maxOf(high, k.measuredHeight) }
        for (k in kids) k.measure(MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(high, MeasureSpec.EXACTLY))
        setMeasuredDimension(width, high + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val kids = kids()
        if (kids.isEmpty()) return
        val total = kids.sumOf { it.measuredWidth }
        var x = paddingLeft + ((r - l) - paddingLeft - paddingRight - total) / 2
        for (k in kids) { k.layout(x, paddingTop, x + k.measuredWidth, paddingTop + k.measuredHeight); x += k.measuredWidth }
    }
}

/**
 * Views in a row, centred, each at its own size; the margins between them give way, all by the same share, when the row is
 * too narrow (down to none), so the buttons keep their size: the transport row of the player.
 */
class SqueezeRow(context: Context) : android.view.ViewGroup(context) {
    private var factor = 1f
    private val padding = java.util.WeakHashMap<View, IntArray>()
    private fun kids() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
    private fun margins(c: View) = c.layoutParams as MarginLayoutParams
    override fun generateDefaultLayoutParams() = MarginLayoutParams(MarginLayoutParams.WRAP_CONTENT, MarginLayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = if (p is MarginLayoutParams) MarginLayoutParams(p) else MarginLayoutParams(p)
    override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val kids = kids()
        val width = MeasureSpec.getSize(widthSpec)
        val inner = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        var widths = 0; var gaps = 0; var high = 0
        fun measureAll() {
            widths = 0; gaps = 0; high = 0
            for (k in kids) {
                val lp = margins(k)
                k.measure(getChildMeasureSpec(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), 0, lp.width), getChildMeasureSpec(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), 0, lp.height))
                widths += k.measuredWidth; gaps += lp.leftMargin + lp.rightMargin; high = maxOf(high, k.measuredHeight + lp.topMargin + lp.bottomMargin)
            }
        }
        // Labelled buttons start at their own side padding.
        val texts = kids.filter { it is TextView }
        for (t in texts) padding[t]?.let { if (t.paddingLeft != it[0] || t.paddingRight != it[1]) t.setPadding(it[0], t.paddingTop, it[1], t.paddingBottom) } ?: run { padding[t] = intArrayOf(t.paddingLeft, t.paddingRight) }
        measureAll()
        // The gaps give way first. When even none is enough the labelled buttons give up side padding (never below 4 dp), the icon buttons stay as they are.
        if (widths + 0 > inner && texts.isNotEmpty()) {
            val room = (4 * resources.displayMetrics.density).toInt()
            val share = ((widths - inner) + texts.size - 1) / texts.size
            for (t in texts) {
                val own = padding[t] ?: continue
                val cut = minOf(share / 2 + 1, (own[0] - room).coerceAtLeast(0), (own[1] - room).coerceAtLeast(0))
                t.setPadding(own[0] - cut, t.paddingTop, own[1] - cut, t.paddingBottom)
            }
            measureAll()
        }
        factor = if (gaps <= 0) 1f else ((inner - widths).toFloat() / gaps).coerceIn(0f, 1f)
        setMeasuredDimension(width, high + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val kids = kids()
        if (kids.isEmpty()) return
        val total = kids.sumOf { k -> val lp = margins(k); k.measuredWidth + ((lp.leftMargin + lp.rightMargin) * factor).toInt() }
        var x = paddingLeft + ((r - l) - paddingLeft - paddingRight - total) / 2
        val mid = paddingTop + ((b - t) - paddingTop - paddingBottom) / 2
        for (k in kids) {
            val lp = margins(k)
            x += (lp.leftMargin * factor).toInt()
            val top = mid - k.measuredHeight / 2
            k.layout(x, top, x + k.measuredWidth, top + k.measuredHeight)
            x += k.measuredWidth + (lp.rightMargin * factor).toInt()
        }
    }
}

/**
 * A label that is one line: it gives up size before it wraps or is cut, down to 10 dp of rendered text, and only then ellipsizes
 * (see the width rules in [FitColumn]'s notes: captions and tab labels). Its nominal size is the one set last from outside.
 */
@android.annotation.SuppressLint("AppCompatCustomView")
class FitLineText(context: Context) : TextView(context) {
    private var nominal = -1f
    private var inside = false
    private val probe = android.text.TextPaint()
    init { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
    override fun setTextSize(unit: Int, size: Float) {
        super.setTextSize(unit, size)
        if (!inside) nominal = -1f
    }
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        if (nominal < 0) nominal = textSize
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && text.isNotEmpty()) {
            val density = resources.displayMetrics.density
            val room = MeasureSpec.getSize(widthSpec) - compoundPaddingLeft - compoundPaddingRight
            probe.set(paint)
            val floor = minOf(10f * density, nominal)
            var size = nominal
            val shown = text.toString()
            // A transformed text (all caps) is measured as it is drawn.
            val measured = transformationMethod?.getTransformation(shown, this)?.toString() ?: shown
            while (size > floor) { probe.textSize = size; if (probe.measureText(measured) <= room) break; size -= density * .5f }
            size = maxOf(size, floor)
            if (textSize != size) { inside = true; setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size); inside = false }
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}

/**
 * A column that gives its [ContinueFit] the chance to set the spacing in every measure pass, and the page's content its widths.
 *
 * Every ordinary page's content goes in one of these, and the widths are decided here, from the width the column is measured at
 * (never from the screen or its orientation), for each direct child and, through plain vertical columns, for what they hold.
 * One width per page:
 *  - a page with no grid has one width and every child (top bar, two-part block, rules, link rows, text, buttons) has it, so they
 *    share their left and right edges: 560 dp, 680 dp when it holds a [SideBySideLayout], 840 dp when it holds a [ListeningStage]
 *    that stands its parts side by side. Centred when there is more room;
 *  - a page whose widest child is a grid or list that adds columns ([ColumnsLayout], [WideRow], a horizontal scroller) is
 *    the full width. A [SpanRow] (the top bar, a head row over a grid with its label at the left and its count at the right, a
 *    fold header) and a plain spacer or rule span it; fields, buttons and text are at most 560 dp and a two-part block at most
 *    680 dp, at the start edge.
 * A vertical column counts as the widest class it holds. The widths are set as extra side margins in every measure pass, so a
 * rotation or a change of content needs nothing to be redone.
 */
class FitColumn(context: android.content.Context) : LinearLayout(context) {
    var fit: ContinueFit? = null
    private val density = context.resources.displayMetrics.density
    private val narrowPx = (NARROW_DP * density).toInt()
    private val sidePx = (SIDE_DP * density).toInt()
    private val widePx = (WIDE_DP * density).toInt()
    /** Per layout parameters: the margins the code gave them (left, right) and the ones written here (left, right). */
    private val written = java.util.WeakHashMap<MarginLayoutParams, IntArray>()
    /** The height a page's stage is offered, as this pass was given it (a scroller passes its own height down). */
    private var heightHint = 0

    companion object {
        const val NARROW_DP = 560
        const val SIDE_DP = 680
        const val WIDE_DP = 840
        private const val FULL = Int.MAX_VALUE
        private const val SPAN = -1
    }

    init { orientation = VERTICAL }

    private fun isColumn(v: View) = v.javaClass == LinearLayout::class.java && (v as LinearLayout).orientation == VERTICAL

    /** The widest a view may be (px), FULL for the whole page, or SPAN for a view that takes the page's width. */
    private fun capOf(v: View, inner: Int): Int = when {
        v is SpanRow || v is HeadAndActions || v.javaClass == View::class.java -> SPAN
        v is ColumnsLayout || v is HorizontalScrollView || v is WideRow || v is FullFrame -> FULL
        v is SideBySideLayout -> sidePx
        v is ListeningStage -> if (v.besideFor(inner, heightHint)) widePx else narrowPx
        isColumn(v) || v is FitColumn -> {
            var widest = narrowPx
            val group = v as ViewGroup
            for (i in 0 until group.childCount) { val c = group.getChildAt(i); if (c.visibility == View.GONE) continue; val k = capOf(c, inner); if (k != SPAN) widest = maxOf(widest, k) }
            widest
        }
        v.javaClass == FrameLayout::class.java && (v as FrameLayout).childCount == 1 && v.getChildAt(0).visibility != View.GONE -> capOf(v.getChildAt(0), inner).let { if (it == SPAN) narrowPx else it }
        else -> narrowPx
    }

    /** `same`: the column is inside a page that has already taken its width (a plain column in a page): every child has all of `inner`. */
    private fun shape(column: LinearLayout, inner: Int, same: Boolean) {
        val kids = (0 until column.childCount).map { column.getChildAt(it) }.filter { it.visibility != View.GONE && it.layoutParams is MarginLayoutParams }
        if (kids.isEmpty()) return
        val bases = IntArray(kids.size * 2)
        val caps = IntArray(kids.size)
        var page = 0; var grid = false
        for ((i, k) in kids.withIndex()) {
            val lp = k.layoutParams as MarginLayoutParams
            val rec = written[lp]
            if (rec != null && lp.leftMargin == rec[2] && lp.rightMargin == rec[3]) { bases[2 * i] = rec[0]; bases[2 * i + 1] = rec[1] }
            else { bases[2 * i] = lp.leftMargin; bases[2 * i + 1] = lp.rightMargin }
            val cap = capOf(k, (inner - bases[2 * i] - bases[2 * i + 1]).coerceAtLeast(0))
            caps[i] = cap
            if (cap == FULL) grid = true
            if (cap != SPAN && cap != FULL) page = maxOf(page, cap.toLong().plus(bases[2 * i] + bases[2 * i + 1]).coerceAtMost(inner.toLong()).toInt())
        }
        if (same) { page = inner; grid = false }
        else if (grid) page = inner
        else page = if (page == 0) minOf(inner, narrowPx) else minOf(page, inner)
        val off = ((inner - page) / 2).coerceAtLeast(0)
        for ((i, k) in kids.withIndex()) {
            val lp = k.layoutParams as MarginLayoutParams
            val bl = bases[2 * i]; val br = bases[2 * i + 1]
            val cap = caps[i]
            val box = if (!grid || cap == SPAN || cap == FULL) page else minOf(page.toLong(), cap.toLong() + bl + br).toInt()
            val left = bl + off
            val right = (br + inner - off - box).coerceAtLeast(br)
            lp.leftMargin = left; lp.rightMargin = right
            written[lp] = intArrayOf(bl, br, left, right)
            if (isColumn(k) && k !is FitColumn) shape(k as LinearLayout, (box - bl - br - k.paddingLeft - k.paddingRight).coerceAtLeast(0), cap != FULL)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        heightHint = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) shape(this, (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0), false)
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

/**
 * Counters (a figure with a caption under it) in one row of equal cells when every cell's content fits its cell on one line,
 * else two to a row, so no caption wraps. The decision is made from the measured text and the width given, again whenever
 * either changes, so it holds on a tablet and on its side too.
 */
class CounterGrid(context: Context, private val gutter: Int) : android.view.ViewGroup(context) {
    private var columns = 1
    private fun kids() = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val cells = kids()
        if (cells.isEmpty()) { setMeasuredDimension(width, 0); return }
        val unlimited = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val natural = cells.maxOf { it.measure(unlimited, unlimited); it.measuredWidth }
        columns = if (natural + gutter <= width / cells.size) cells.size else minOf(2, cells.size)
        val cell = width / columns
        var height = 0
        for (row in cells.chunked(columns)) {
            row.forEach { it.measure(MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)) }
            height += row.maxOf { it.measuredHeight }
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val cell = (r - l) / columns
        var y = 0
        for (row in kids().chunked(columns)) {
            row.forEachIndexed { i, v -> v.layout(i * cell, y, i * cell + cell, y + v.measuredHeight) }
            y += row.maxOf { it.measuredHeight }
        }
    }
}
