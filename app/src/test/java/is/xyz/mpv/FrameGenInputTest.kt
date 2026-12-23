package `is`.xyz.mpv

import org.junit.Assert.*
import org.junit.Test

class FrameGenInputTest {
    private val anime = FrameGenInput(1920, 1080, 24000.0 / 1001, "yuv420p10", "bt.1886", "bt.709", false)
    private val hardware = anime.copy(format = "mediacodec")

    @Test fun main10AcceptedByBothEnginesWithAndWithoutNativeEndianSuffix() {
        for (lsfg in listOf(false, true)) {
            for (fmt in listOf("yuv420p10", "yuv420p10le", "p010", "p010le", "yuv422p10", "yuv444p10")) {
                val input = anime.copy(format = fmt)
                assertTrue(input.tenBit)
                assertEquals(FrameGenPlan(), FrameGenDecoder().plan(input, true, lsfg, "mediacodec-copy", "mediacodec-copy"))
            }
            for (fmt in listOf("nv12", "nv21", "yuv420p", "yuv422p", "yuv444p")) {
                val input = anime.copy(format = fmt)
                assertFalse(input.tenBit)
                assertTrue(input.supported)
            }
        }
    }

    private val copy = FrameGenDecoder.COPY
    private val nv12 = anime.copy(format = "nv12")

    @Test fun hardwareReadbackFeedsEveryBackendAndRestoresDirectPlayback() {
        for (backend in FrameGenBackend.entries) {
            val policy = FrameGenDecoder()
            assertEquals(copy, FrameGenDecoder.initial(policy.preferred, true))
            assertEquals(copy, policy.plan(hardware, true, backend.lsfg, "mediacodec", "mediacodec").switchTo)
            assertTrue(policy.plan(hardware, true, backend.lsfg, copy, null).waiting)
            assertNull(policy.plan(hardware, true, backend.lsfg, copy, "mediacodec").switchTo)
            for (input in listOf(nv12, anime, anime.copy(format = "p010"))) {
                assertEquals(FrameGenPlan(), policy.plan(input, true, backend.lsfg, copy, copy))
            }
            assertEquals("mediacodec", policy.plan(nv12, false, backend.lsfg, copy, copy).switchTo)
        }
    }

    @Test fun nativeFallbackNotifiesOnceWithoutReopeningSoftwareDecoder() {
        val policy = FrameGenDecoder()
        val notices = FrameGenNotices()
        fun notify(active: String?): String? {
            val plan = policy.plan(anime, true, true, copy, active)
            assertNull(plan.switchTo)
            return notices.decoder(plan, policy.preferred, active)
        }
        assertNull(notify(null))
        assertTrue(notify("no")!!.contains("软件解码"))
        assertNull(notify("no"))
        policy.retry()
        notices.resetDecoder()
        assertNotNull(notify("no"))
    }

    @Test fun unreadableOrFailedHardwareFramesSwitchOnceAndRetryOnNextFile() {
        for (input in listOf(hardware, anime.copy(format = "unknown"), nv12)) {
            val policy = FrameGenDecoder()
            if (input == nv12) policy.conversionFailed(copy)
            assertEquals("no", policy.plan(input, true, false, copy, copy).switchTo)
            assertNull(policy.plan(input, true, false, "no", copy).switchTo)
            val notices = FrameGenNotices()
            val sw = policy.plan(anime, true, false, "no", "no")
            assertNotNull(notices.decoder(sw, policy.preferred, "no"))
            assertNull(notices.decoder(sw, policy.preferred, "no"))
            assertEquals(FrameGenPlan(), policy.plan(anime, true, false, "no", "no"))
            policy.retry()
            assertEquals(copy, policy.plan(anime, true, false, "no", "no").switchTo)
        }
    }

    @Test fun hdrNeverTriggersSoftwareConversionAndRestoresPreferredDecoder() {
        val policy = FrameGenDecoder().apply { preferred = "mediacodec" }
        for (hdr in listOf(anime.copy(transfer = "pq"), anime.copy(transfer = "hlg"),
            anime.copy(matrix = "dolbyvision"), anime.copy(matrix = "bt.2100-pq"))) {
            val sw = policy.plan(hdr, true, true, "no", "no")
            assertTrue(sw.reason.contains("HDR"))
            assertEquals("mediacodec", sw.switchTo)
            assertNull(policy.plan(hdr.copy(format = "mediacodec"), true, true, "mediacodec", "mediacodec").switchTo)
        }
    }

    @Test fun lostHdrMetadataDoesNotRestartConversionUntilNextFile() {
        val policy = FrameGenDecoder().apply { preferred = "mediacodec" }
        policy.plan(anime.copy(transfer = "pq"), true, false, "no", "no")
        val restored = policy.plan(hardware, true, false, "mediacodec", "mediacodec")
        assertNull(restored.switchTo)
        assertTrue(restored.reason.contains("HDR"))
        policy.retry()
        assertEquals(copy, policy.plan(hardware, true, false, "mediacodec", "mediacodec").switchTo)
    }

    @Test fun unsupportedSoftwareOutputDoesNotCauseDecoderLoop() {
        val policy = FrameGenDecoder()
        policy.plan(hardware, true, false, copy, copy)
        val blocked = policy.plan(anime.copy(format = "yuv420p12"), true, false, "no", "no")
        assertTrue(blocked.reason.contains("yuv420p12"))
        assertEquals("mediacodec", blocked.switchTo)
        assertNull(policy.plan(hardware, true, false, "mediacodec", "mediacodec").switchTo)
        policy.retry()
        assertEquals(copy, policy.plan(hardware, true, false, "mediacodec", "mediacodec").switchTo)
    }

    @Test fun manualSoftwareNeverReportsFallbackAndSoftwareFailureStopsRetrying() {
        val policy = FrameGenDecoder()
        policy.choose("no")
        assertEquals("no", FrameGenDecoder.initial(policy.preferred, true))
        assertEquals("no", policy.plan(nv12, true, false, copy, copy).switchTo)
        assertEquals(FrameGenPlan(), policy.plan(anime, true, false, "no", "no"))
        policy.conversionFailed("no")
        assertTrue(policy.plan(anime, true, false, "no", "no").reason.contains("转换失败"))
        policy.choose(copy)
        assertEquals(FrameGenPlan(), policy.plan(nv12, true, false, copy, copy))
        assertEquals(FrameGenPlan(), policy.plan(nv12, false, false, copy, copy))
    }

    @Test fun keepExistingResolutionRateAndProgressiveGates() {
        val small = anime.copy(width = 1280, height = 720)
        assertNull(small.restriction(true))
        assertNotNull(small.restriction(false))
        assertNotNull(anime.copy(interlaced = true).restriction(true))
        assertNotNull(anime.copy(fps = 60.0).restriction(false))
        for ((w, h) in listOf(2560 to 1440, 3840 to 2160)) {
            val large = anime.copy(width = w, height = h)
            assertNull(large.restriction(true))
            assertNotNull(large.restriction(false))
            assertNotNull(large.copy(transfer = "pq").restriction(true))
            assertNotNull(large.copy(fps = 60.0).restriction(true))
        }
        assertNotNull(anime.copy(width = 4096, height = 2160).restriction(true))
        assertFalse(anime.copy(format = null).ready)
    }

    @Test fun blockedVideoAndEngineErrorsNeverReportDecoderFallback() {
        val policy = FrameGenDecoder()
        val unsupported = policy.plan(nv12.copy(interlaced = true), true, false, copy, "no")
        assertEquals("mediacodec", unsupported.switchTo)
        assertNull(FrameGenNotices().decoder(unsupported, policy.preferred, "no"))
        assertNull(policy.plan(hardware, true, false, "mediacodec", "mediacodec").switchTo)
        policy.retry()
        assertEquals(FrameGenPlan("引擎不可用", "mediacodec"),
            policy.plan(nv12, true, false, copy, "no", "引擎不可用"))
        assertNull(policy.plan(nv12.copy(format = null), true, false, "mediacodec", null).switchTo)
    }
}
