package `is`.xyz.mpv

/** Independent hardware preference for each engine. */
internal enum class FrameGenHardware(val value: String) {
    NPU("npu"),
    GPU("gpu");

    companion object {
        fun from(value: String?): FrameGenHardware =
            entries.firstOrNull { it.value == value } ?: NPU
    }
}
