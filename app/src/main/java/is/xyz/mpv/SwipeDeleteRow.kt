package `is`.xyz.mpv

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.core.view.ancestors
import kotlin.math.abs

/** Swipe only reveals the action. Deletion always requires a separate tap. */
class SwipeDeleteRow(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val card by lazy { findViewById<View>(R.id.contentCard) }
    private val button by lazy { findViewById<View>(R.id.confirmDelete) }
    private val distance get() = (button.width + (button.layoutParams as LayoutParams).rightMargin).toFloat()
    private var home: HomeScrollView? = null
    private var downX = 0f
    private var downY = 0f
    private var start = 0f
    private var open = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        home = ancestors.filterIsInstance<HomeScrollView>().firstOrNull()
    }

    override fun onDetachedFromWindow() {
        home?.forget(this)
        home = null
        open = false
        card.animate().cancel()
        button.animate().cancel()
        card.translationX = 0f
        button.visibility = View.INVISIBLE
        super.onDetachedFromWindow()
    }

    internal fun close() = settle(false)

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                start = card.translationX
                // A tap on the displaced card closes it instead of starting playback.
                return open && downX >= button.x + button.width
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                return (if (open) -dx else dx) > slop && abs(dx) > abs(event.y - downY)
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val dx = event.x - downX
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (abs(dx) > slop && abs(dx) > abs(event.y - downY)) {
                    parent.requestDisallowInterceptTouchEvent(true)
                    card.animate().cancel()
                    button.animate().cancel()
                    button.visibility = View.VISIBLE
                    card.translationX = (start + dx).coerceIn(0f, distance)
                    button.translationX = card.translationX - distance
                }
            }
            MotionEvent.ACTION_UP -> settle(if (open) dx > slop else dx > distance * 0.35f)
            MotionEvent.ACTION_CANCEL -> close()
        }
        return true
    }

    private fun settle(reveal: Boolean) {
        open = reveal
        if (reveal) home?.reveal(this) else home?.forget(this)
        card.animate().cancel()
        button.animate().cancel()
        button.translationX = card.translationX - distance
        button.visibility = View.VISIBLE
        button.isEnabled = reveal
        val offset = if (reveal) distance else 0f
        card.animate().translationX(offset).setDuration(150).start()
        button.animate().translationX(offset - distance).setDuration(150).withEndAction {
            if (!open) button.visibility = View.INVISIBLE
        }.start()
    }
}
