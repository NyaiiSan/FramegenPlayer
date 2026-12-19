package `is`.xyz.mpv

import androidx.core.graphics.Insets
import kotlin.math.roundToInt

// Some devices also report safe distances on edges with no camera opening.
internal fun cameraEdgeInsets(
    safe: Insets, left: Boolean, top: Boolean, right: Boolean, bottom: Boolean
) = Insets.of(
    if (left) safe.left else 0, if (top) safe.top else 0,
    if (right) safe.right else 0, if (bottom) safe.bottom else 0
)

// The OS has already sized the window. Only reserve space for actual navigation
// buttons and a window caption, plus the cutout when explicitly requested.
internal fun playerControlInsets(
    navigation: Insets, tappable: Insets, caption: Insets, cutout: Insets, avoidCutout: Boolean
): Insets {
    val buttons = Insets.of(
        minOf(navigation.left, tappable.left), 0,
        minOf(navigation.right, tappable.right), minOf(navigation.bottom, tappable.bottom)
    )
    val system = Insets.max(buttons, caption)
    return if (avoidCutout) Insets.max(system, cutout) else system
}

internal class TapSeries {
    companion object { const val INTERVAL_MS = 300L }
    data class Action(val change: PropertyChange, val amount: Int = 0)

    private var last = 0L
    private var side = 0
    private var count = 0

    fun clear() { count = 0 }

    // A null result defers the action until the next tap or the end of the burst.
    fun tap(zone: Int, time: Long, mode: PropertyChange?): Action? {
        if (mode == null) {
            clear()
            return Action(PropertyChange.ToggleControls)
        }
        count = if (count > 0 && side == zone && time - last in 0..INTERVAL_MS) count + 1 else 1
        side = zone
        last = time
        if (count == 1) return null
        if (mode == PropertyChange.SeekFixed && zone != 0) {
            // Don't pause and resume speculatively. Only a completed double tap pauses.
            return if (count == 2) null else Action(PropertyChange.SeekFixed, zone * (count - 2))
        }
        clear()
        return if (mode == PropertyChange.Custom) Action(mode, zone) else Action(PropertyChange.PlayPause)
    }

    fun finish(): Action? {
        val action = when (count) {
            1 -> Action(PropertyChange.ToggleControls)
            2 -> Action(PropertyChange.PlayPause)
            else -> null
        }
        clear()
        return action
    }

    fun position(anchor: Double, steps: Int, duration: Double): Double =
        seekTarget(anchor + 10.0 * steps, duration)
}

/**
 * A precise seek to (or past) the container duration leaves mpv without a video frame to
 * display, so it reports EOF at once and a loaded playlist immediately starts the next
 * episode. Stop just short of the end and let the last second play out normally.
 */
internal const val SEEK_END_MARGIN = 1.0

internal fun seekTarget(position: Double, duration: Double): Double {
    val limit = if (duration > 0) maxOf(0.0, duration - SEEK_END_MARGIN) else Double.MAX_VALUE
    return position.coerceIn(0.0, limit)
}

internal class FrameMeter {
    private var previous: List<Long>? = null
    private var sampledAt = 0L
    fun reset() { previous = null }

    fun sample(data: String?, now: Long): String {
        val counters = data?.split(' ')?.mapNotNull { it.toLongOrNull() }
        if (counters == null || counters.size != 4) {
            reset()
            return "帧率统计不可用"
        }
        val old = previous
        val elapsed = now - sampledAt
        previous = counters
        sampledAt = now
        if (old == null || elapsed <= 0 || (0..2).any { counters[it] < old[it] }) return "帧率采样中…"
        fun fps(index: Int) = ((counters[index] - old[index]) * 1000.0 / elapsed).roundToInt()
        val output = if (counters[3] == 1L && old[3] == 1L) "呈现 ${fps(2)}" else "提交 ${fps(1)}"
        return "解码 ${fps(0)}   $output FPS"
    }
}
