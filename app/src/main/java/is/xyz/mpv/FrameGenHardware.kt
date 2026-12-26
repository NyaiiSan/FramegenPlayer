package `is`.xyz.mpv

/** Independent hardware preference for each engine. */
internal enum class FrameGenHardware(val value: String) {
    NPU("npu"),
    HYBRID("hybrid"),
    GPU("gpu");

    val label get() = if (this == HYBRID) "混合" else name

    companion object {
        fun from(value: String?, mult: Int, allowHybrid: Boolean = false): FrameGenHardware {
            if (value == HYBRID.value && !allowHybrid) return from(null, mult)
            if (value == null && mult in 3..4) return GPU
            return entries.firstOrNull { it.value == value } ?: NPU
        }
    }
}

/** Off has no preference. A single-backend model displays its hardware without changing saved choices. */
internal data class HomeHardware(val selected: FrameGenHardware?, val key: String?) {
    companion object {
        fun resolve(mult: Int, lsfg: Boolean, model: LsfgModel, available: Boolean,
                    fourth: Boolean = false, npuAvailable: Boolean = true,
                    preference: () -> FrameGenHardware): HomeHardware {
            if (!available || mult !in 2..4) return HomeHardware(null, null)
            if (!npuAvailable || lsfg && fourth) return HomeHardware(FrameGenHardware.GPU, null)
            if (lsfg && model.npuOnly) return HomeHardware(FrameGenHardware.NPU, null)
            if (lsfg && model.gpuOnly) return HomeHardware(FrameGenHardware.GPU, null)
            return HomeHardware(preference(), FrameGen.hardwareKey(lsfg, mult))
        }
    }
}
