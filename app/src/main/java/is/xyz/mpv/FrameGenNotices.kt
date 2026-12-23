package `is`.xyz.mpv

/** File-scoped. mpv can report the same configuration on several different callbacks. */
internal class FrameGenNotices {
    private var lastRoute: String? = null
    private var lastMult = 1
    private var trialActive = false
    private var trialFailed = false
    private var decoderOverride: String? = null
    private val skippedSegments = mutableSetOf<String>()
    private var recentSegment: String? = null
    private var inputChanges: String? = null

    fun skippedSegment(code: String): String? {
        val reason = when (code) {
            "hdr" -> "HDR"
            "interlaced" -> "隔行"
            "fps" -> "超过 31 帧/秒的"
            "size" -> "分辨率不支持补帧的"
            else -> return null
        }
        if (!skippedSegments.add(code)) return null
        recentSegment = code
        return "${reason}片段按原帧率播放"
    }

    fun conversion(input: FrameGenInput, flowWidth: Int): String? {
        val current = listOfNotNull(
            "10 位画面转为 8 位".takeIf { input.tenBit },
            "720p 运动分析改用 1024×576".takeIf { input.width == 1280 && flowWidth > 1024 }
        ).joinToString("，")
        if (current == inputChanges) return null
        inputChanges = current
        return current.takeIf { it.isNotEmpty() }
    }

    fun trialFailed() { trialFailed = true }

    fun trialSucceeded() {
        trialActive = false
        lastRoute = null
    }

    fun route(plan: FrameGenPlan, mult: Int, backend: FrameGenBackend,
              cause: String?, trial: Boolean, restriction: String? = null): String? {
        // Reconfiguration briefly clears the filter. Wait for a real destination.
        if (plan.waiting) return null
        val previous = lastRoute
        val sameRate = mult == lastMult
        lastMult = mult
        val alreadyReported = restriction != null && restriction == recentSegment
        recentSegment = null
        val trialEnd = when {
            trialFailed -> "GPU 试用失败"
            trialActive && !trial -> "GPU 试用结束"
            else -> null
        }
        trialFailed = false
        trialActive = trial
        if (mult == 1 || plan.reason.isNotEmpty()) inputChanges = null
        val destination = "${backend.label} $mult×"
        lastRoute = when {
            mult == 1 -> null
            plan.reason.isNotEmpty() -> {
                val reason = plan.reason.substringBefore("，")
                val failure = cause?.takeIf { !backend.lsfg }
                if (failure != null) "$failure，ANVIL 也不可用，按原帧率播放"
                else "$reason，按原帧率播放"
            }
            trial -> "NPU 持续超时，正在试用 $destination"
            cause != null -> "$cause，临时使用 $destination"
            else -> null
        }
        return when {
            trialEnd != null && mult == 1 -> "$trialEnd，已关闭补帧"
            trialEnd != null && plan.reason.isNotEmpty() -> "$trialEnd，按原帧率播放"
            trialEnd != null -> "$trialEnd，切换至 $destination"
            previous == lastRoute || alreadyReported -> null
            lastRoute != null -> lastRoute
            mult > 1 && sameRate -> "已恢复 $destination"
            else -> null
        }
    }

    fun decoder(plan: FrameGenPlan, preferred: String, active: String?): String? {
        if (plan.waiting || plan.switchTo != null || active == null) return null
        val previous = decoderOverride
        decoderOverride = when {
            active == "no" && preferred != "no" -> "no"
            active == FrameGenDecoder.COPY && preferred == "mediacodec" -> FrameGenDecoder.COPY
            active == preferred -> null
            else -> return null // A stale frame during decoder restart.
        }
        if (decoderOverride == previous) return null
        return when (decoderOverride) {
            "no" -> "硬解不兼容，已临时切换到软件解码"
            FrameGenDecoder.COPY -> "补帧临时使用硬解回读"
            else -> if (preferred == FrameGenDecoder.COPY) "已恢复硬解回读" else "已恢复硬件解码"
        }
    }

    fun resetDecoder() { decoderOverride = null }

    companion object {
        fun lsfgCause(backend: FrameGenBackend, wantedFourth: Boolean, saved: FrameGenHardware,
                      hybridEnabled: Boolean, nativeGpu: Boolean, failed: FrameGenBackend?,
                      gpuFallback: Boolean, temporaryGpu: Boolean = false): String? = when {
            !backend.lsfg -> failed?.let { "${it.label} 不可用" } ?: "LSFG 模型不可用"
            backend == FrameGenBackend.LSFG4_GPU -> if (!wantedFourth) "LSFG 3 不可用" else null
            temporaryGpu && backend == FrameGenBackend.LSFG_GPU -> "GPU 试用成功，已保留混合偏好"
            gpuFallback -> if (saved == FrameGenHardware.HYBRID && hybridEnabled)
                "混合补帧不可用" else "NPU 补帧不可用"
            nativeGpu && backend == FrameGenBackend.LSFG_GPU -> "高分辨率原图分析超出 NPU 内存"
            wantedFourth -> "LSFG 4 不可用"
            saved == FrameGenHardware.HYBRID && !hybridEnabled -> "混合计算已关闭"
            backend == FrameGenBackend.LSFG_GPU && saved != FrameGenHardware.GPU -> "模型仅支持 GPU"
            backend == FrameGenBackend.LSFG_NPU && saved != FrameGenHardware.NPU -> "模型仅支持 NPU"
            else -> null
        }
    }
}
