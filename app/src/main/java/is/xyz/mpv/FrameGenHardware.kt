package `is`.xyz.mpv

/**
 * Hardware choice persisted independently for ANVIL and LSFG. ANVIL maps
 * GPU directly to its Vulkan backend. LSFG's GPU choice currently maps to the
 * Vulkan ANVIL compatibility backend because this build has no LSFG GPU chain.
 */
internal enum class FrameGenHardware(val value: String) {
    NPU("npu"),
    GPU("gpu");

    companion object {
        fun from(value: String?): FrameGenHardware =
            entries.firstOrNull { it.value == value } ?: NPU
    }
}
