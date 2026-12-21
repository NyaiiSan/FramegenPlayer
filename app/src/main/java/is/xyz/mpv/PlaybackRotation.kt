package `is`.xyz.mpv

/** Only a new physical axis can override a manual or startup choice. */
internal class PlaybackRotation {
    private var baseline: Boolean? = null
    private var pending: Boolean? = null

    fun reset() {
        baseline = null
        pending = null
    }

    // A dead band around the diagonals avoids repeated flips near 45°.
    fun sample(degrees: Int, naturalLandscape: Boolean): Boolean {
        val axis = when (degrees) {
            in 0..30, in 150..210, in 330..359 -> naturalLandscape
            in 60..120, in 240..300 -> !naturalLandscape
            else -> null
        }
        if (baseline == null) baseline = axis
        val next = axis?.takeUnless { it == baseline }
        if (next == pending) return false
        pending = next
        return true
    }

    fun settle(): Boolean? = pending?.also {
        baseline = it
        pending = null
    }
}
