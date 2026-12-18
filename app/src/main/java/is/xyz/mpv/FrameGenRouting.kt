package `is`.xyz.mpv

internal enum class FrameGenBackend(val lsfg: Boolean, val gpu: Boolean) {
    ANVIL_NPU(false, false),
    ANVIL_GPU(false, true),
    LSFG_NPU(true, false),
    LSFG_GPU(true, true);

    fun filter(mult: Int): String {
        require(mult in 2..4)
        return "@framegen:anvil=mult=$mult:lsfg=${if (lsfg) "yes" else "no"}:gpu=${if (gpu) "yes" else "no"}"
    }
}

/** Pure backend arbitration shared by the home screen and the player. */
internal object FrameGenRouting {
    fun requestedHz(fps: Double, mult: Int): Float =
        if (mult in 2..4 && fps > 0 && fps <= 31.0) (fps * mult).toFloat() else 0f

    fun select(
        anvilHardware: FrameGenHardware,
        lsfgHardware: FrameGenHardware,
        lsfgEnabled: Boolean,
        lsfgDllInstalled: Boolean,
        lsfgFailed: Boolean = false,
    ): FrameGenBackend {
        val lsfgSelected = lsfgEnabled && lsfgDllInstalled && !lsfgFailed
        return when {
            lsfgSelected && lsfgHardware == FrameGenHardware.GPU -> FrameGenBackend.LSFG_GPU
            lsfgSelected -> FrameGenBackend.LSFG_NPU
            anvilHardware == FrameGenHardware.GPU -> FrameGenBackend.ANVIL_GPU
            else -> FrameGenBackend.ANVIL_NPU
        }
    }
}
