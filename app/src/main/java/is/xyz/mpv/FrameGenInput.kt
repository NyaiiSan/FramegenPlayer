package `is`.xyz.mpv

/** Decisions are based on the decoder input to vf, never its converted output. */
internal data class FrameGenInput(
    val width: Int?, val height: Int?, val fps: Double, val format: String?,
    val transfer: String?, val matrix: String?, val interlaced: Boolean
) {
    // mpv strips the native endian suffix (yuv420p10le -> yuv420p10).
    val pixel = format?.removeSuffix("le")
    val tenBit get() = pixel in setOf("yuv420p10", "yuv422p10", "yuv444p10", "p010")
    val supported get() = tenBit || pixel in setOf("yuv420p", "yuv422p", "yuv444p", "nv12", "nv21")
    val ready get() = width != null && height != null && !format.isNullOrBlank()

    val hdr get() = transfer in setOf("pq", "hlg") ||
        matrix in setOf("dolbyvision", "bt.2100-pq", "bt.2100-hlg")

    fun restriction(lsfg: Boolean): String? = when {
        hdr -> "HDR 视频保留原色深，按原帧率播放"
        interlaced -> "隔行视频暂不支持补帧"
        fps > 31.0 -> "片源帧率超过 31 帧/秒，按原帧率播放"
        width == null || height == null -> null
        width == 1920 && height == 1080 || lsfg && width == 1280 && height == 720 -> null
        lsfg -> "分辨率 ${width}×$height 不支持，LSFG 仅支持 720p 和 1080p"
        else -> "分辨率 ${width}×$height 不支持，ANVIL 仅支持 1920×1080"
    }
}

internal data class FrameGenPlan(val reason: String = "", val switchTo: String? = null)

/** Remember the normal decoder while interpolation borrows software frames. */
internal class FrameGenDecoder {
    var preferred = "no"
    private var manualHardware = false
    private var failed: String? = null
    private var switching = false

    fun retry() {
        failed = null
        manualHardware = false
        switching = false
    }

    fun choose(decoder: String, requested: Boolean) {
        retry()
        preferred = decoder
        manualHardware = requested && decoder != "no"
    }

    fun fail(reason: String) { failed = reason }

    fun plan(input: FrameGenInput, requested: Boolean, lsfg: Boolean, option: String,
             hwActive: Boolean, engineError: String? = null): FrameGenPlan {
        fun original(reason: String): FrameGenPlan {
            switching = false
            return FrameGenPlan(reason, preferred.takeIf { option != it })
        }
        if (!requested) return original("")
        val blocked = input.restriction(lsfg) ?: engineError ?: failed
        if (blocked != null) {
            // Some hardware surfaces omit HDR metadata after the decoder is restored.
            if (input.hdr) fail(blocked)
            return original(blocked)
        }
        if (manualHardware) return original("已选择硬件解码，重新选择补帧倍率可自动切换到软件解码")
        if (!input.ready) return FrameGenPlan("等待视频信息")

        if (hwActive || input.pixel == "mediacodec") {
            if (option != "no" && !switching) {
                preferred = option
                switching = true
                return FrameGenPlan("正在切换到软件解码", "no")
            }
            return FrameGenPlan("正在等待软件解码输出")
        }
        switching = false
        if (!input.supported) {
            // Remember this until a retry or file change. Restoring MediaCodec must
            // not start an endless hardware -> software -> hardware loop.
            val reason = "不支持的像素格式：${input.format}，按原帧率播放"
            fail(reason)
            return original(reason)
        }
        return FrameGenPlan()
    }
}
