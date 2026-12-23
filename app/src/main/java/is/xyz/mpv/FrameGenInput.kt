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

    // Same identifiers as the per-frame checks in vf_anvil.c.
    fun restrictionCode(lsfg: Boolean): String? = when {
        hdr -> "hdr"
        interlaced -> "interlaced"
        fps > 31.0 -> "fps"
        width == null || height == null -> null
        width == 1920 && height == 1080 -> null
        lsfg && (width == 1280 && height == 720 || width == 2560 && height == 1440 ||
            width == 3840 && height == 2160) -> null
        else -> "size"
    }

    fun restriction(lsfg: Boolean): String? = when (restrictionCode(lsfg)) {
        "hdr" -> "HDR 视频保留原色深，按原帧率播放"
        "interlaced" -> "隔行视频暂不支持补帧"
        "fps" -> "片源帧率超过 31 帧/秒，按原帧率播放"
        "size" -> if (lsfg) "分辨率 ${width}×$height 不支持，LSFG 支持 16:9 的 720p、1080p、1440p 和 2160p"
            else "分辨率 ${width}×$height 不支持，ANVIL 仅支持 1920×1080"
        else -> null
    }
}

internal data class FrameGenPlan(
    val reason: String = "", val switchTo: String? = null, val waiting: Boolean = false
)

/** Keep the user's normal playback choice separate from per-file recovery. */
internal class FrameGenDecoder {
    companion object {
        const val COPY = "mediacodec-copy"
        fun initial(preferred: String, requested: Boolean) =
            if (requested && preferred != "no") COPY else preferred
    }

    var preferred = "mediacodec"
    private var failed: String? = null
    private var softwareOnly = false

    fun retry() {
        failed = null
        softwareOnly = false
    }

    fun choose(decoder: String) {
        retry()
        preferred = decoder
    }

    fun conversionFailed(active: String?) {
        if (active == COPY) softwareOnly = true
        else failed = "像素格式转换失败，已恢复原始画面"
    }

    fun plan(input: FrameGenInput, requested: Boolean, lsfg: Boolean, option: String,
             active: String?, engineError: String? = null): FrameGenPlan {
        fun original(reason: String) = FrameGenPlan(reason, preferred.takeIf { option != it })
        if (!requested) return original("")
        val blocked = input.restriction(lsfg) ?: engineError ?: failed
        if (blocked != null) {
            // A restored hardware surface can omit the original frame metadata.
            if (input.hdr || input.interlaced) failed = blocked
            return original(blocked)
        }

        // Don't bounce back into copy mode during reconfiguration of a blocked video.
        if (!input.ready) return FrameGenPlan("等待视频信息", waiting = true)
        val target = if (softwareOnly) "no" else initial(preferred, true)
        if (option != target) {
            return FrameGenPlan(if (target == COPY) "正在切换到硬解回读" else "正在切换到软件解码", target, waiting = true)
        }
        // During reinit mpv has no hwdec-current until a decoder produces a frame.
        // "no" is a real software frame, including mpv's own automatic fallback.
        if (active == null) return FrameGenPlan("等待视频信息", waiting = true)
        if (active != "no" && active != target) return FrameGenPlan("正在等待解码器切换", waiting = true)
        if (active == "no" && input.pixel == "mediacodec") return FrameGenPlan("正在等待软件解码输出", waiting = true)

        if (!input.supported) {
            if (active == COPY) {
                softwareOnly = true
                return FrameGenPlan("正在切换到软件解码", "no", waiting = true)
            }
            // Remember this until a retry or file change. Restoring MediaCodec must
            // not start an endless hardware -> software -> hardware loop.
            val reason = "不支持的像素格式：${input.format}，按原帧率播放"
            failed = reason
            return original(reason)
        }
        return FrameGenPlan()
    }
}
