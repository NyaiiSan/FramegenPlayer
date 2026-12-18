package `is`.xyz.mpv

/** Hardware used by the ANVIL frame generator. LSFG keeps using Hexagon. */
internal enum class FrameGenHardware(val value: String) {
    NPU("npu"),
    GPU("gpu");

    companion object {
        fun from(value: String?): FrameGenHardware =
            entries.firstOrNull { it.value == value } ?: NPU
    }
}
