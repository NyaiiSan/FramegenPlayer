package `is`.xyz.mpv

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import androidx.core.view.ancestors

/** History and favorites share one open delete action. Outside taps still reach their target. */
class HomeScrollView(context: Context, attrs: AttributeSet?) : ScrollView(context, attrs) {
    private var active: SwipeDeleteRow? = null
    private val location = IntArray(2)

    internal fun reveal(row: SwipeDeleteRow) {
        if (active !== row) active?.close()
        active = row
    }

    internal fun forget(row: SwipeDeleteRow) {
        if (active === row) active = null
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val row = active
        if (row != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            row.getLocationOnScreen(location)
            val x = event.rawX - location[0]
            val y = event.rawY - location[1]
            if (x < 0 || x >= row.width || y < 0 || y >= row.height) row.close()
        }
        return super.dispatchTouchEvent(event)
    }

    override fun requestChildFocus(child: View, focused: View) {
        val row = active
        if (row != null && focused.ancestors.none { it === row }) row.close()
        super.requestChildFocus(child, focused)
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        if (t != oldt) active?.close()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) active?.close()
    }
}
