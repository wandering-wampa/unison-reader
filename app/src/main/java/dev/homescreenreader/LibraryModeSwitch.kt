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

/** One moving underline below two stationary labels in the Library and Theater masthead. */
internal class LibraryModeSwitch(
    private val ui: BookishUi,
    inTheater: Boolean,
    from: Float?,
    onSwitch: (Float) -> Unit,
) : LinearLayout(ui.context) {
    private val index = ui.style == "index"
    private val kinetic = ui.style == "kinetic"
    private val inset = ui.dp(if (index || kinetic) 6 else 9)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ui.accent }
    private val activeText = ui.accent
    private val target = if (inTheater) 1f else 0f
    var position = if (ValueAnimator.areAnimatorsEnabled()) from ?: target else target
        private set
    private var slide: ValueAnimator? = null

    init {
        gravity = Gravity.CENTER_VERTICAL
        setWillNotDraw(false)
        for (theater in listOf(false, true)) {
            val name = if (theater) "Theater" else "Library"
            val label = when {
                kinetic -> if (theater) "THT" else "LIB"
                index -> name.uppercase()
                else -> name
            }
            val tab = ui.text(label, if (kinetic || index) 11f else 15f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                minWidth = ui.dp(48)
                minHeight = ui.dp(48)
                setPadding(inset, 0, inset, ui.dp(2))
                setAutoSizeTextTypeUniformWithConfiguration(10, if (kinetic || index) 11 else 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                typeface = if (index || kinetic) ui.mono else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                contentDescription = "Switch to $name mode"
                isSelected = theater == inTheater
                isFocusable = true
                ui.remoteFocus(this)
                setOnClickListener { if (!isSelected) onSwitch(position) }
            }
            addView(tab, LayoutParams(-2, -2, 1f))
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
        canvas.drawRect(left, height - ui.dp(8).toFloat(), right, height - ui.dp(5).toFloat(), paint)
    }

    override fun onDetachedFromWindow() {
        slide?.cancel()
        super.onDetachedFromWindow()
    }
}
