package `is`.xyz.mpv

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import kotlin.math.roundToInt

/** Keep the same video surface attached when switching to and from full screen. */
class PlaybackLayout(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    var aspect: Double = 0.0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val stage = getChildAt(0)
        val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val height = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
        val panel = getChildAt(1)
        val full = panel.visibility == GONE
        stage.layoutParams.height = if (full) LayoutParams.MATCH_PARENT
            else portraitHeight(width, height - panel.paddingBottom, resources.displayMetrics.density, aspect)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

internal fun portraitHeight(width: Int, height: Int, density: Float, aspect: Double): Int {
    val ratio = aspect.takeIf { it.isFinite() && it > 0 } ?: (16.0 / 9)
    // Reserve room for both control rows, and keep the queue reachable for tall videos.
    val minimum = (180 * density).roundToInt().coerceAtMost(height.coerceAtLeast(0))
    val maximum = minOf((height * .56).roundToInt(), height - (276 * density).roundToInt())
    return (width / ratio).roundToInt().coerceIn(minimum, maxOf(minimum, maximum))
}
