package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenRoutingTest {
    @Test fun lsfgChoiceDoesNotOverwriteAnvilHardware() {
        assertEquals(
            FrameGenBackend.LSFG_NPU,
            FrameGenRouting.select(FrameGenHardware.GPU, FrameGenHardware.NPU, true, true),
        )
        assertEquals(
            FrameGenBackend.LSFG_GPU_COMPAT,
            FrameGenRouting.select(FrameGenHardware.NPU, FrameGenHardware.GPU, true, true),
        )
    }

    @Test fun missingDllOrFailedHexagonFallsBackToAnvilPreference() {
        assertEquals(
            FrameGenBackend.ANVIL_GPU,
            FrameGenRouting.select(FrameGenHardware.GPU, FrameGenHardware.NPU, true, false),
        )
        assertEquals(
            FrameGenBackend.ANVIL_NPU,
            FrameGenRouting.select(FrameGenHardware.NPU, FrameGenHardware.NPU, true, true, lsfgFailed = true),
        )
    }

    @Test fun hexagonFailureDoesNotBlockLsfgGpuCompatibilityChoice() {
        assertEquals(
            FrameGenBackend.LSFG_GPU_COMPAT,
            FrameGenRouting.select(FrameGenHardware.GPU, FrameGenHardware.GPU, true, true, lsfgFailed = true),
        )
    }
}
