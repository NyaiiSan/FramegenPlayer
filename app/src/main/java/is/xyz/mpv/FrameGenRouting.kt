package `is`.xyz.mpv

/** A failed GPU trial may not overwrite preferences or start a retry loop. */
internal class LsfgGpuTrial {
    private var pending = 0
    private val failed = mutableSetOf<Int>()

    fun start(mult: Int, model: LsfgModel, enabled: Boolean): Boolean {
        if (!enabled || mult !in 2..4 || pending != 0 || mult in failed ||
            !model.usable || model.npuOnly || model.gpuOnly) return false
        pending = mult
        return true
    }

    fun applies(mult: Int) = pending != 0 && pending == mult

    fun finish(mult: Int, success: Boolean): Boolean {
        if (!applies(mult)) return false
        pending = 0
        if (!success) failed.add(mult)
        return true
    }

    fun cancel() { pending = 0 }
    fun reset() {
        cancel()
        failed.clear()
    }
}

internal enum class FrameGenBackend(val lsfg: Boolean, val gpu: Boolean) {
    ANVIL_NPU(false, false),
    ANVIL_GPU(false, true),
    LSFG_NPU(true, false),
    LSFG_GPU(true, true);

    fun filter(mult: Int, flowWidth: Int = 1280): String {
        require(mult in 2..4)
        val flow = if (lsfg) ":flow=$flowWidth" else ""
        return "@framegen:anvil=mult=$mult:lsfg=${if (lsfg) "yes" else "no"}:gpu=${if (gpu) "yes" else "no"}$flow"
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
