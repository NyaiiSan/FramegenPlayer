package `is`.xyz.mpv

internal enum class FrameGenBackend {
    ANVIL_NPU,
    ANVIL_GPU,
    LSFG_NPU,
    LSFG_GPU_COMPAT,
}

/** Pure backend arbitration shared by the home screen and the player. */
internal object FrameGenRouting {
    fun select(
        anvilHardware: FrameGenHardware,
        lsfgHardware: FrameGenHardware,
        lsfgEnabled: Boolean,
        lsfgDllInstalled: Boolean,
        lsfgFailed: Boolean = false,
    ): FrameGenBackend {
        val lsfgSelected = lsfgEnabled && lsfgDllInstalled
        return when {
            // GPU compatibility is independent of the Hexagon failure state.
            lsfgSelected && lsfgHardware == FrameGenHardware.GPU -> FrameGenBackend.LSFG_GPU_COMPAT
            lsfgSelected && !lsfgFailed -> FrameGenBackend.LSFG_NPU
            anvilHardware == FrameGenHardware.GPU -> FrameGenBackend.ANVIL_GPU
            else -> FrameGenBackend.ANVIL_NPU
        }
    }
}
