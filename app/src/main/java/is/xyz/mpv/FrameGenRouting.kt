package `is`.xyz.mpv

/** A failed GPU trial may not overwrite preferences or start a retry loop. */
internal class GpuTrial {
    private data class Choice(val lsfg: Boolean, val mult: Int)
    private var pending: Choice? = null
    private val failed = mutableSetOf<Choice>()
    private var temporaryLsfgMult: Int? = null

    fun start(mult: Int, backend: FrameGenBackend, model: LsfgModel, enabled: Boolean): Boolean {
        val choice = Choice(backend.lsfg, mult)
        if (!enabled || backend.gpu || mult !in 2..4 || pending != null || choice in failed) return false
        if (backend.lsfg && (!model.usable || model.npuOnly || model.gpuOnly)) return false
        pending = choice
        return true
    }

    fun applies(lsfg: Boolean, mult: Int) = pending == Choice(lsfg, mult)

    fun finish(lsfg: Boolean, mult: Int, success: Boolean): Boolean {
        if (!applies(lsfg, mult)) return false
        if (!success) failed.add(Choice(lsfg, mult))
        cancel()
        return true
    }

    // A disabled hybrid choice uses the factory default only until it is re-enabled.
    // A successful trial on that default must not replace the saved choice.
    fun keyToSave(lsfg: Boolean, mult: Int, saved: String?): String? {
        if (lsfg && saved == FrameGenHardware.HYBRID.value) {
            temporaryLsfgMult = mult
            return null
        }
        return FrameGen.hardwareKey(lsfg, mult)
    }

    fun temporaryGpu(mult: Int, saved: String?, hybridEnabled: Boolean) =
        temporaryLsfgMult == mult && saved == FrameGenHardware.HYBRID.value && !hybridEnabled

    fun cancel() { pending = null }
    fun reset() {
        cancel()
        failed.clear()
        temporaryLsfgMult = null
    }
}

internal enum class FrameGenBackend(val lsfg: Boolean, val gpu: Boolean) {
    ANVIL_NPU(false, false),
    ANVIL_GPU(false, true),
    LSFG_NPU(true, false),
    LSFG_GPU(true, true),
    LSFG_HYBRID(true, true),
    LSFG4_GPU(true, true);

    val label get() = when (this) {
        ANVIL_NPU -> "ANVIL · NPU"
        ANVIL_GPU -> "ANVIL · GPU"
        LSFG_NPU -> "LSFG 3 · NPU"
        LSFG_GPU -> "LSFG 3 · GPU"
        LSFG_HYBRID -> "LSFG 3 · 混合"
        LSFG4_GPU -> "LSFG 4 · GPU"
    }

    fun filter(mult: Int, flowWidth: Int = 1280): String {
        require(mult in 2..4)
        val flow = when {
            this == LSFG4_GPU -> ":fourth=yes:flow=$flowWidth"
            this == LSFG_HYBRID -> ":hybrid=yes:flow=$flowWidth"
            lsfg -> ":flow=$flowWidth"
            else -> ""
        }
        return "@framegen:anvil=mult=$mult:lsfg=${if (lsfg) "yes" else "no"}:gpu=${if (gpu) "yes" else "no"}$flow"
    }
}

/** Pure backend arbitration shared by the home screen and the player. */
internal object FrameGenRouting {
    // A full QHD/UHD motion pyramid exceeds the tested 8 MiB Hexagon
    // working set. Preserve native motion detail using the GPU for this file.
    fun needsNativeGpu(hardware: FrameGenHardware, flow: Int, width: Int?, height: Int?): Boolean =
        hardware != FrameGenHardware.GPU && flow == -1 &&
            (width == 2560 && height == 1440 || width == 3840 && height == 2160)

    fun requestedHz(fps: Double, mult: Int): Float =
        if (mult in 2..4 && fps > 0 && fps <= 31.0) (fps * mult).toFloat() else 0f

    fun select(
        anvilHardware: FrameGenHardware,
        lsfgHardware: FrameGenHardware,
        lsfgEnabled: Boolean,
        lsfgDllInstalled: Boolean,
        lsfgFailed: Boolean = false,
        fourth: Boolean = false,
    ): FrameGenBackend {
        val lsfgSelected = lsfgEnabled && lsfgDllInstalled && !lsfgFailed
        return when {
            lsfgSelected && fourth -> FrameGenBackend.LSFG4_GPU
            lsfgSelected && lsfgHardware == FrameGenHardware.HYBRID -> FrameGenBackend.LSFG_HYBRID
            lsfgSelected && lsfgHardware == FrameGenHardware.GPU -> FrameGenBackend.LSFG_GPU
            lsfgSelected -> FrameGenBackend.LSFG_NPU
            anvilHardware == FrameGenHardware.GPU -> FrameGenBackend.ANVIL_GPU
            else -> FrameGenBackend.ANVIL_NPU
        }
    }
}
