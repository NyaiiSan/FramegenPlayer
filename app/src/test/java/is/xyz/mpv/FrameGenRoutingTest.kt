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
            FrameGenBackend.LSFG_GPU,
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

    @Test fun gpuFailureUsesAnvilPreference() {
        assertEquals(
            FrameGenBackend.ANVIL_GPU,
            FrameGenRouting.select(FrameGenHardware.GPU, FrameGenHardware.GPU, true, true, lsfgFailed = true),
        )
    }

    @Test fun highRefreshRequestsKeepTheSourceCadence() {
        assertEquals(72f, FrameGenRouting.requestedHz(24.0, 3))
        assertEquals(96f, FrameGenRouting.requestedHz(24.0, 4))
        assertEquals(90f, FrameGenRouting.requestedHz(30.0, 3))
        assertEquals(120f, FrameGenRouting.requestedHz(30.0, 4))
        assertEquals(119.88f, FrameGenRouting.requestedHz(29.97, 4), 0.001f)
        assertEquals(0f, FrameGenRouting.requestedHz(24.0, 1))
        assertEquals(0f, FrameGenRouting.requestedHz(Double.NaN, 4))
        assertEquals(0f, FrameGenRouting.requestedHz(60.0, 4))
    }

    @Test fun allFourNativeBackendsRemainDistinctAtEachMultiplier() {
        for (mult in 2..4) {
            val prefix = "@framegen:anvil=mult=$mult:"
            assertEquals(prefix + "lsfg=no:gpu=no", FrameGenBackend.ANVIL_NPU.filter(mult))
            assertEquals(prefix + "lsfg=no:gpu=yes", FrameGenBackend.ANVIL_GPU.filter(mult))
            assertEquals(prefix + "lsfg=yes:gpu=no", FrameGenBackend.LSFG_NPU.filter(mult))
            assertEquals(prefix + "lsfg=yes:gpu=yes", FrameGenBackend.LSFG_GPU.filter(mult))
        }
    }
}
