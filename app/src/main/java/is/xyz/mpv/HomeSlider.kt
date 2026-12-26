package `is`.xyz.mpv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.PathInterpolator
import android.widget.RadioGroup
import com.google.android.material.color.MaterialColors
import kotlin.math.abs

/** Native radio buttons keep keyboard and accessibility actions. Only user clicks write preferences. */
class HomeSlider(context: Context, attrs: AttributeSet) : RadioGroup(context, attrs) {
    private val track = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface)
    private val thumb = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer)
    private val radius = resources.getDimension(R.dimen.home_corner)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    private var center = Float.NaN
    private var motion: ValueAnimator? = null
    private var visibleSegments = 0
    private val easing = PathInterpolator(0.2f, 0f, 0f, 1f)

    init {
        setOnCheckedChangeListener { _, _ -> settle(isLaidOut) }
    }

    fun showChoice(index: Int?, editable: Boolean = true) {
        isEnabled = editable
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.isEnabled = editable
            // The parent already dims the entire slider when interpolation is off.
            child.alpha = if (!editable && index != null && i != index) 0.38f else 1f
        }
        val id = index?.let { getChildAt(it).id } ?: NO_ID
        if (id == checkedRadioButtonId) return
        dragging = false
        check(id)
    }

    private fun buttonCenter(i: Int) = getChildAt(i).let { (it.left + it.right) * 0.5f }

    private fun settle(animate: Boolean) {
        motion?.cancel()
        val chosen = if (checkedRadioButtonId == NO_ID) -1 else indexOfChild(findViewById(checkedRadioButtonId))
        val target = if (chosen < 0) Float.NaN else buttonCenter(chosen)
        if (!animate || !center.isFinite() || !target.isFinite() || center == target) {
            center = target
            invalidate()
            return
        }
        // A second selection starts at the current visual position, even mid-transition.
        motion = ValueAnimator.ofFloat(center, target).apply {
            duration = 240
            interpolator = easing
            addUpdateListener {
                center = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val count = (0 until childCount).count { getChildAt(it).visibility != GONE }
        if (changed || !center.isFinite() || count != visibleSegments) settle(false)
        visibleSegments = count
    }

    override fun dispatchDraw(canvas: Canvas) {
        paint.color = track
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
        if (center.isFinite()) {
            val half = (width - paddingLeft - paddingRight) / (2f * visibleSegments.coerceAtLeast(1))
            val inset = paddingLeft.toFloat()
            paint.color = thumb
            canvas.drawRoundRect(center - half, inset, center + half, height - inset,
                radius - inset, radius - inset, paint)
        }
        super.dispatchDraw(canvas)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - startX)
                if (dx > slop && dx > abs(event.y - startY)) {
                    parent.requestDisallowInterceptTouchEvent(true)
                    motion?.cancel()
                    dragging = true
                    moveTo(event.x)
                    return true
                }
            }
        }
        return false
    }

    private fun moveTo(x: Float) {
        val first = buttonCenter(0)
        val last = buttonCenter(childCount - 1)
        center = x.coerceIn(minOf(first, last), maxOf(first, last))
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> moveTo(event.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                if (event.actionMasked == MotionEvent.ACTION_UP && isEnabled) {
                    val closest = (0 until childCount).filter { getChildAt(it).visibility != GONE }
                        .minBy { abs(event.x - buttonCenter(it)) }
                    val child = getChildAt(closest)
                    if (child.id != checkedRadioButtonId) {
                        child.performClick()
                        return true
                    }
                }
                settle(true)
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        dragging = false
        motion?.cancel()
        super.onDetachedFromWindow()
    }
}
