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
    var seekFrom = 3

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
            return if (count < seekFrom) null else Action(PropertyChange.SeekFixed, zone * (count - seekFrom + 1))
        }
        clear()
        return if (mode == PropertyChange.Custom) Action(mode, zone) else Action(PropertyChange.PlayPause)
    }

    fun finish(): Action? {
        val action = when (count) {
            1 -> Action(PropertyChange.ToggleControls)
            2 -> if (seekFrom == 3) Action(PropertyChange.PlayPause) else null
            else -> null
        }
        clear()
        return action
    }

    fun position(anchor: Double, steps: Int, duration: Double): Double =
        seekTarget(anchor + 10.0 * steps, duration)
}

internal class HoldRate {
    private val rates = intArrayOf(3, 4, 6, 8, 12, 16)
    private var level = 0
    private var step = 1f
    private var anchor = 0f

    fun start(y: Float, height: Float): Int {
        level = 0
        anchor = y
        // Leave enough travel near the top edge and reject small finger movements.
        step = (y / 6f).coerceIn(height * .045f, height * .08f)
        return rates.first()
    }

    fun move(y: Float): Int? {
        val distance = (anchor - y) / step
        val old = level
        while (level < rates.lastIndex && distance >= level + 1) level++
        // Separate up/down thresholds prevent oscillation at a boundary.
        while (level > 0 && distance < level - .25f) level--
        return rates[level].takeIf { old != level }
    }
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

internal enum class PlaybackStats(val key: String) {
    OFF(""), FPS("native_fps"), VIDEO("video"), TIMING("timing"), BUFFER("buffer");

    companion object {
        fun from(value: String?) = when (value) {
            "lua1" -> VIDEO
            "lua2" -> TIMING
            "lua3" -> BUFFER
            else -> entries.firstOrNull { it.key == value } ?: OFF
        }
    }
}

internal class FrameMeter {
    private var previous: List<Long>? = null
    private var sampledAt = 0L
    private var previousDrops: Int? = null
    fun reset() {
        previous = null
        previousDrops = null
    }

    fun drops(total: Int): String {
        val old = previousDrops
        previousDrops = total
        return if (old == null || total < old) "累计丢帧 $total"
            else "丢帧 +${total - old}   累计 $total"
    }

    fun sample(data: String?, now: Long, compact: Boolean = false): String {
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
        val present = if (counters[3] == 1L && old[3] == 1L) "   呈现 ${fps(2)}" else ""
        if (compact && present.isNotEmpty()) return "解码 ${fps(0)}$present FPS"
        return "解码 ${fps(0)}   提交 ${fps(1)}$present FPS"
    }
}
