package dev.homescreenreader

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Gravity
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.doOnPreDraw
import kotlin.math.abs

/** One moving selection behind two stationary labels in the Library and Theater masthead. */
internal class LibraryModeSwitch(
    private val ui: BookishUi,
    inTheater: Boolean,
    from: Float?,
    onSwitch: (Float) -> Unit,
) : LinearLayout(ui.context) {
    private val index = ui.style == "index"
    private val kinetic = ui.style == "kinetic"
    private val deck = ui.style == "deck"
    private val inset = if (index) ui.dp(8) else 0
    private val radius = ui.dp(if (kinetic) 3 else if (deck) 9 else 24).toFloat()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (index) ui.accent else if (deck) ui.surface else ui.selected
    }
    private val activeText = if (index || deck) ui.heading else ui.onSelected
    private val target = if (inTheater) 1f else 0f
    var position = if (ValueAnimator.areAnimatorsEnabled()) from ?: target else target
        private set
    private var slide: ValueAnimator? = null

    init {
        gravity = Gravity.CENTER_VERTICAL
        if (!index) {
            background = ui.shape(if (deck) ui.surfaceHigh else ui.surface, if (kinetic) 5 else if (deck) 12 else 26).apply {
                if (!deck) setStroke(ui.dp(if (kinetic) 2 else 1), ui.line)
            }
            val pad = ui.dp(3)
            setPadding(pad, pad, pad, pad)
        }
        setWillNotDraw(false)
        for (theater in listOf(false, true)) {
            val name = if (theater) "Theater" else "Library"
            val label = when {
                kinetic -> if (theater) "THT" else "LIB"
                index -> name.uppercase()
                else -> name
            }
            val tab = ui.text(label, if (kinetic || index) 11f else 12f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                minWidth = ui.dp(48)
                minHeight = ui.dp(48)
                val side = if (index) inset else ui.dp(12)
                setPadding(side, 0, side, if (index) ui.dp(5) else 0)
                typeface = if (index || kinetic) ui.mono else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                contentDescription = "Switch to $name mode"
                isSelected = theater == inTheater
                isFocusable = true
                setOnClickListener { if (!isSelected) onSwitch(position) }
            }
            addView(tab, LayoutParams(-2, -2).apply { if (index && theater) marginStart = ui.dp(6) })
        }
        updatePosition(position)
        if (position != target) doOnPreDraw {
            slide = ValueAnimator.ofFloat(position, target).apply {
                duration = (220 * abs(target - position)).toLong()
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { updatePosition(it.animatedValue as Float) }
                start()
            }
        }
    }

    private fun updatePosition(value: Float) {
        position = value
        (getChildAt(0) as TextView).setTextColor(ColorUtils.blendARGB(activeText, ui.muted, value))
        (getChildAt(1) as TextView).setTextColor(ColorUtils.blendARGB(ui.muted, activeText, value))
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val library = getChildAt(0) as TextView
        val theater = getChildAt(1)
        val left = library.left + (theater.left - library.left) * position + inset
        val right = library.right + (theater.right - library.right) * position - inset
        if (index) {
            val y = (library.top + library.bottom + library.lineHeight) / 2f
            canvas.drawRect(left, y, right, y + ui.dp(2), paint)
        } else {
            canvas.drawRoundRect(left, library.top.toFloat(), right, library.bottom.toFloat(), radius, radius, paint)
        }
    }

    override fun onDetachedFromWindow() {
        slide?.cancel()
        super.onDetachedFromWindow()
    }
}
