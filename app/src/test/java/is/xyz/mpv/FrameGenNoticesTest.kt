package `is`.xyz.mpv

import org.junit.Assert.*
import org.junit.Test

class FrameGenNoticesTest {
    private val notices = FrameGenNotices()
    private val ready = FrameGenPlan()
    private val waiting = FrameGenPlan("等待视频信息", waiting = true)
    private val gpu = FrameGenBackend.LSFG_GPU
    private val npu = FrameGenBackend.LSFG_NPU

    @Test fun mixedContentDoesNotRepeatPerFrameOrOnMetadataRefresh() {
        val input = FrameGenInput(1920, 1080, 24.0, "p010", "pq", "bt.2020", false)
        val blocked = FrameGenPlan(input.restriction(true)!!)
        assertTrue(notices.skippedSegment("hdr")!!.contains("原帧率"))
        assertNull(notices.skippedSegment("hdr"))
        assertNull(notices.route(blocked, 2, gpu, null, false, input.restrictionCode(true)))
        assertNull(notices.route(blocked, 2, gpu, null, false))
        assertNotNull(notices.skippedSegment("interlaced"))
        assertNull(notices.skippedSegment("unknown"))
        assertNotNull(FrameGenNotices().skippedSegment("hdr"))
    }

    @Test fun announcesActualBitDepthAndMotionGridReductions() {
        val source = FrameGenInput(1280, 720, 24.0, "nv12", "bt.1886", "bt.709", false)
        assertNull(notices.conversion(source, -1))
        assertNull(notices.conversion(source, 1024))
        assertTrue(notices.conversion(source, 1280)!!.contains("1024"))
        assertNull(notices.conversion(source, 1280))
        assertTrue(notices.conversion(source.copy(format = "p010"), -1)!!.contains("8 位"))
    }

    @Test fun trialAndReturnAreAnnouncedOnlyOnceForBothEngines() {
        for (lsfg in listOf(true, false)) {
            val test = if (lsfg) gpu else FrameGenBackend.ANVIL_GPU
            val normal = if (lsfg) npu else FrameGenBackend.ANVIL_NPU
            assertTrue(notices.route(ready, 3, test, null, true)!!.contains("试用"))
            assertNull(notices.route(ready, 3, test, null, true))
            notices.trialFailed()
            assertNull(notices.route(waiting, 3, normal, null, false))
            val failed = notices.route(ready, 3, normal, null, false)!!
            assertTrue(failed.contains("失败") && failed.contains(normal.label))
            assertNull(notices.route(ready, 3, normal, null, false))
            assertNotNull(notices.route(ready, 3, test, null, true))
            assertTrue(notices.route(ready, 3, normal, null, false)!!.contains("试用结束"))
        }
    }

    @Test fun savedTrialMustNotAnnounceAReturnToNpu() {
        notices.route(ready, 2, gpu, null, true)
        notices.trialSucceeded()
        assertNull(notices.route(ready, 2, gpu, null, false))
        assertNull(notices.route(ready, 1, gpu, null, false))
    }

    @Test fun temporaryTrialExplicitlyPreservesHybridChoice() {
        notices.route(ready, 2, gpu, null, true)
        notices.trialSucceeded()
        val cause = FrameGenNotices.lsfgCause(gpu, false, FrameGenHardware.HYBRID,
            false, false, null, false, temporaryGpu = true)
        val message = notices.route(ready, 2, gpu, cause, false)!!
        assertTrue(message.contains("保留混合偏好") && message.contains("临时"))
        assertNull(notices.route(ready, 2, gpu, cause, false))
    }

    @Test fun restrictionsAreNotLoadingOrSuccessfulEngineSwitches() {
        val blocked = FrameGenPlan("分辨率不支持，ANVIL 仅支持 1920×1080")
        val fallback = FrameGenBackend.ANVIL_GPU
        fun show(plan: FrameGenPlan) = notices.route(plan, 3, fallback, "LSFG 不可用", false)
        assertNull(show(waiting))
        assertTrue(show(blocked)!!.contains("原帧率"))
        assertNull(show(waiting))
        assertNull(show(blocked))
        assertTrue(show(ready)!!.contains("ANVIL"))
        assertNull(show(ready))
        assertNotNull(show(blocked))
        assertTrue(notices.route(ready, 3, gpu, null, false)!!.contains("恢复"))
        assertNull(notices.route(ready, 3, gpu, null, false))
    }

    @Test fun modelLimitsNativeAndHybridOverridesIdentifyTheActualBackend() {
        fun reason(b: FrameGenBackend, saved: FrameGenHardware = FrameGenHardware.NPU,
                   fourth: Boolean = false, hybrid: Boolean = true, native: Boolean = false,
                   failed: FrameGenBackend? = null, fallback: Boolean = false) =
            FrameGenNotices.lsfgCause(b, fourth, saved, hybrid, native, failed, fallback)
        assertNull(reason(npu))
        assertNull(reason(FrameGenBackend.LSFG4_GPU, fourth = true))
        assertTrue(reason(FrameGenBackend.LSFG4_GPU)!!.contains("LSFG 3"))
        assertTrue(reason(gpu, fourth = true)!!.contains("LSFG 4"))
        assertTrue(reason(gpu)!!.contains("仅支持 GPU"))
        assertTrue(reason(npu, FrameGenHardware.GPU)!!.contains("仅支持 NPU"))
        assertTrue(reason(gpu, FrameGenHardware.HYBRID, hybrid = false)!!.contains("关闭"))
        assertTrue(reason(gpu, FrameGenHardware.HYBRID, fallback = true)!!.contains("混合"))
        assertTrue(reason(FrameGenBackend.ANVIL_NPU, failed = gpu)!!.contains(gpu.label))
        assertTrue(reason(FrameGenBackend.ANVIL_NPU)!!.contains("模型"))
        assertNull(notices.route(ready, 4, gpu, null, false))
        val native = reason(gpu, native = true)
        val message = notices.route(ready, 4, gpu, native, false)!!
        assertTrue(message.contains("原图") && message.contains("GPU"))
        assertNull(notices.route(ready, 4, gpu, native, false))
        assertNotNull(FrameGenNotices().route(ready, 4, gpu, native, false))
    }

    @Test fun decoderFollowsActualOutputEvenWithInterpolationOff() {
        fun decoder(active: String?, plan: FrameGenPlan = ready) =
            notices.decoder(plan, "mediacodec", active)
        assertNull(decoder("mediacodec"))
        assertNull(decoder("no", waiting))
        assertTrue(decoder(FrameGenDecoder.COPY)!!.contains("回读"))
        assertNull(decoder(FrameGenDecoder.COPY))
        assertNull(decoder(null))
        assertTrue(decoder("mediacodec")!!.contains("恢复"))
        assertTrue(decoder("no")!!.contains("软件解码"))
        assertNull(decoder("no"))
        notices.resetDecoder()
        assertNull(notices.decoder(ready, "no", "no"))
    }
}
