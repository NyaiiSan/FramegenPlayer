package `is`.xyz.mpv

import `is`.xyz.mpv.PlaybackRefresh.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRefreshTest {
    private val base = Mode(1, 1080, 2400, 60f)
    private val hz90 = base.copy(id = 2, hz = 90f)
    private val hz120 = base.copy(id = 3, hz = 120f)
    private val modes = listOf(hz120, base, hz90)

    @Test fun cappedOrUnknownRefreshCannotAuthorizeHardwareChanges() {
        for (mult in 3..4) {
            val target = FrameGenRouting.requestedHz(23.976, mult)
            for (cap in listOf(null, 0f, Float.NaN, Float.POSITIVE_INFINITY, 45f, 60f))
                assertFalse(PlaybackRefresh.allowsGpuTrial(target, cap))
            assertTrue(PlaybackRefresh.allowsGpuTrial(target, 120f))
            // A cap can appear between the NPU timeout and the first GPU output.
            assertFalse(PlaybackRefresh.allowsGpuTrial(target, 60f))
        }
        assertFalse(PlaybackRefresh.allowsGpuTrial(96f, 90f))
        assertFalse(PlaybackRefresh.allowsGpuTrial(0f, 120f))
        assertTrue(PlaybackRefresh.allowsGpuTrial(48f, 60f))
        assertTrue(PlaybackRefresh.allowsGpuTrial(120f, 119.88f))
    }

    @Test fun source24OnA120HzPhone() {
        val normal = Mode(1, 1216, 2640, 60f)
        val peak = normal.copy(id = 3, hz = 120f)
        val available = listOf(normal, normal.copy(id = 2, hz = 90f), peak)
        fun request(mult: Int, preferPeak: Boolean = false) =
            PlaybackRefresh.select(FrameGenRouting.requestedHz(24.0, mult), preferPeak, normal, available)
        assertNull(request(2))
        assertEquals(peak, request(2, true))
        assertEquals(peak, request(3))
        assertEquals(peak, request(4))
    }

    @Test fun automaticallyChoosesModesAbove60() {
        assertEquals(hz90, PlaybackRefresh.select(90f, false, base, modes))
        assertEquals(hz120, PlaybackRefresh.select(96f, false, base, modes))
        assertEquals(hz120, PlaybackRefresh.select(119.88f, false, base, modes))
        assertEquals(hz120, PlaybackRefresh.select(120f, false, hz120, modes))
    }

    @Test fun prioritizesEvenCadenceAndAllowsFractionalRates() {
        val hz144 = base.copy(id = 4, hz = 144f)
        assertEquals(hz144, PlaybackRefresh.select(71.928f, false, base, modes + hz144))
        val fractional = hz120.copy(hz = 119.88f)
        assertEquals(fractional, PlaybackRefresh.select(120f, false, base, listOf(fractional, hz144)))
    }

    @Test fun peakIsOptionalAndNeverChangesResolution() {
        val lowerResolution = Mode(4, 720, 1600, 165f)
        val available = modes + lowerResolution
        assertNull(PlaybackRefresh.select(60f, false, base, available))
        assertEquals(hz120, PlaybackRefresh.select(60f, true, base, available))
        assertEquals(hz120, PlaybackRefresh.select(90f, true, base, available))
        assertNull(PlaybackRefresh.select(0f, true, base, available))
    }

    @Test fun fallsBackToAvailableRefreshWithoutPinning60() {
        assertEquals(hz90, PlaybackRefresh.select(120f, false, base, listOf(base, hz90)))
        assertNull(PlaybackRefresh.select(96f, false, base, listOf(base)))
        assertNull(PlaybackRefresh.select(90f, true, base, emptyList()))
        assertNull(PlaybackRefresh.select(Float.NaN, true, base, modes))
    }
}
