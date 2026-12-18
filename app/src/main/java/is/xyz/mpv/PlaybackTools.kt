package `is`.xyz.mpv

import kotlin.math.roundToInt

internal class TapSeries {
    private var last = 0L
    private var side = 0
    private var count = 0

    fun clear() { count = 0 }

    // Count from the preceding release, not from the first tap in the burst.
    fun tap(zone: Int, time: Long): Int {
        count = if (count > 0 && side == zone && time - last in 0..300) count + 1 else 1
        side = zone
        last = time
        return count - 1
    }

    fun position(anchor: Double, steps: Int, duration: Double): Double {
        val target = (anchor + 10.0 * steps).coerceAtLeast(0.0)
        return if (duration > 0) target.coerceAtMost(duration) else target
    }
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
