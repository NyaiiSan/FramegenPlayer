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
                assertEquals(FrameGenPlan(), FrameGenDecoder().plan(input, true, lsfg, "no", false))
            }
            for (fmt in listOf("nv12", "nv21", "yuv420p", "yuv422p", "yuv444p")) {
                val input = anime.copy(format = fmt)
                assertFalse(input.tenBit)
                assertTrue(input.supported)
            }
        }
    }

    @Test fun switchOnlyOnceAndRestorePreviousDecoderWhenDisabled() {
        for (decoder in listOf("mediacodec", "mediacodec-copy")) {
            val policy = FrameGenDecoder()
            assertEquals("no", policy.plan(hardware, true, false, decoder, true).switchTo)
            assertNull(policy.plan(hardware, true, false, decoder, true).switchTo)
            assertNull(policy.plan(hardware, true, false, "no", true).switchTo)
            assertEquals(FrameGenPlan(), policy.plan(anime, true, false, "no", false))
            assertEquals(decoder, policy.plan(anime, false, false, "no", false).switchTo)
            assertNull(policy.plan(hardware, false, false, decoder, true).switchTo)
        }
    }

    @Test fun hdrNeverTriggersSoftwareConversionAndRestoresPreferredDecoder() {
        val policy = FrameGenDecoder().apply { preferred = "mediacodec" }
        for (hdr in listOf(anime.copy(transfer = "pq"), anime.copy(transfer = "hlg"),
            anime.copy(matrix = "dolbyvision"), anime.copy(matrix = "bt.2100-pq"))) {
            val sw = policy.plan(hdr, true, true, "no", false)
            assertTrue(sw.reason.contains("HDR"))
            assertEquals("mediacodec", sw.switchTo)
            assertNull(policy.plan(hdr.copy(format = "mediacodec"), true, true, "mediacodec", true).switchTo)
        }
    }

    @Test fun lostHdrMetadataDoesNotRestartConversionUntilNextFile() {
        val policy = FrameGenDecoder().apply { preferred = "mediacodec" }
        policy.plan(anime.copy(transfer = "pq"), true, false, "no", false)
        val restored = policy.plan(hardware, true, false, "mediacodec", true)
        assertNull(restored.switchTo)
        assertTrue(restored.reason.contains("HDR"))
        policy.retry()
        assertEquals("no", policy.plan(hardware, true, false, "mediacodec", true).switchTo)
    }

    @Test fun unsupportedSoftwareOutputDoesNotCauseDecoderLoop() {
        val policy = FrameGenDecoder()
        policy.plan(hardware, true, false, "mediacodec", true)
        val blocked = policy.plan(anime.copy(format = "yuv420p12"), true, false, "no", false)
        assertTrue(blocked.reason.contains("yuv420p12"))
        assertEquals("mediacodec", blocked.switchTo)
        assertNull(policy.plan(hardware, true, false, "mediacodec", true).switchTo)
        policy.retry()
        assertEquals("no", policy.plan(hardware, true, false, "mediacodec", true).switchTo)
    }

    @Test fun manualSelectionAndConversionFailureAreRespectedUntilRetry() {
        val policy = FrameGenDecoder()
        policy.choose("mediacodec-copy", true)
        assertNull(policy.plan(hardware, true, false, "mediacodec-copy", true).switchTo)
        policy.retry()
        policy.fail("conversion")
        assertEquals(FrameGenPlan("conversion", "mediacodec-copy"), policy.plan(anime, true, false, "no", false))
        policy.retry()
        assertEquals(FrameGenPlan(), policy.plan(anime, true, false, "no", false))
    }

    @Test fun keepExistingResolutionRateAndProgressiveGates() {
        val small = anime.copy(width = 1280, height = 720)
        assertNull(small.restriction(true))
        assertNotNull(small.restriction(false))
        assertNotNull(anime.copy(interlaced = true).restriction(true))
        assertNotNull(anime.copy(fps = 60.0).restriction(false))
        assertNotNull(anime.copy(width = 3840, height = 2160).restriction(true))
        assertFalse(anime.copy(format = null).ready)
    }
}
