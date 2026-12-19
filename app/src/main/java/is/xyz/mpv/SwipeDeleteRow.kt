package `is`.xyz.mpv

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/** Swipe only reveals the action. Deletion always requires a separate tap. */
class SwipeDeleteRow(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val card by lazy { findViewById<View>(R.id.contentCard) }
    private val button by lazy { findViewById<View>(R.id.confirmDelete) }
    private var downX = 0f
    private var downY = 0f
    private var start = 0f
    private var open = false

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                start = card.translationX
                // A tap on the displaced card closes it instead of starting playback.
                return open && downX >= start
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                return !open && dx > slop && dx > abs(event.y - downY)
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
                    button.visibility = View.VISIBLE
                    card.translationX = (start + dx).coerceIn(0f, button.width.toFloat())
                }
            }
            MotionEvent.ACTION_UP -> settle(if (open) dx > slop else dx > button.width * 0.35f)
            MotionEvent.ACTION_CANCEL -> settle(open)
        }
        return true
    }

    private fun settle(reveal: Boolean) {
        open = reveal
        card.animate().cancel()
        button.visibility = View.VISIBLE
        button.isEnabled = reveal
        card.animate().translationX(if (reveal) button.width.toFloat() else 0f)
            .setDuration(150).withEndAction {
                if (!open) button.visibility = View.INVISIBLE
            }.start()
    }
}
