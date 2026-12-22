package `is`.xyz.mpv

import kotlin.math.abs
import kotlin.math.roundToInt

internal object PlaybackRefresh {
    const val PREFER_PEAK = "framegen_prefer_peak_refresh"

    data class Mode(val id: Int, val width: Int, val height: Int, val hz: Float)

    // Use the rate reported to this app, never the requested or peak mode.
    // Passing this check only permits a trial after a native NPU timeout.
    fun allowsGpuTrial(targetFps: Float, reportedHz: Float?): Boolean =
        targetFps.isFinite() && targetFps > 0f &&
            reportedHz != null && reportedHz.isFinite() && reportedHz >= targetFps * 0.997f

    // Use the physical dimensions of the current display mode, not the
    // rotated window dimensions. Never lower the resolution to get more Hz.
    fun select(targetFps: Float, preferPeak: Boolean, current: Mode, modes: List<Mode>): Mode? {
        if (!targetFps.isFinite() || targetFps <= 0f || (!preferPeak && targetFps <= 60f))
            return null
        val high = modes.filter {
            it.width == current.width && it.height == current.height &&
                it.id > 0 && it.hz.isFinite() && it.hz > 60.5f
        }.sortedBy { it.hz }
        if (preferPeak) return high.lastOrNull()

        // Prefer even cadence (e.g. 72 fps on 144 Hz). Account for fractional
        // modes like 119.88 Hz and small differences in reported clocks.
        return high.firstOrNull {
            val ratio = it.hz / targetFps
            abs(ratio - ratio.roundToInt()) <= 0.003f
        } ?: high.lastOrNull() // Minimize the display interval for uneven cadence.
    }
}
