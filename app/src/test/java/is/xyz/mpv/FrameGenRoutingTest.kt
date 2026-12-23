package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenRoutingTest {
    @Test fun nativeFlowUsesGpuOnlyAboveFullHd() {
        for (hw in listOf(FrameGenHardware.NPU, FrameGenHardware.HYBRID)) {
            assertEquals(true, FrameGenRouting.needsNativeGpu(hw, -1, 2560, 1440))
            assertEquals(true, FrameGenRouting.needsNativeGpu(hw, -1, 3840, 2160))
            assertEquals(false, FrameGenRouting.needsNativeGpu(hw, 1280, 3840, 2160))
            assertEquals(false, FrameGenRouting.needsNativeGpu(hw, -1, 1920, 1080))
        }
        assertEquals(false, FrameGenRouting.needsNativeGpu(FrameGenHardware.GPU, -1, 3840, 2160))
    }

    @Test fun hybridIsOptInAndLimitedToLsfg3() {
        val hybrid = FrameGenHardware.HYBRID
        for (mult in 2..4) {
            assertEquals(FrameGenHardware.from(null, mult), FrameGenHardware.from("hybrid", mult))
            assertEquals(hybrid, FrameGenHardware.from("hybrid", mult, true))
            val backend = FrameGenRouting.select(FrameGenHardware.NPU, hybrid, true, true)
            assertEquals(FrameGenBackend.LSFG_HYBRID, backend)
            assertEquals("@framegen:anvil=mult=$mult:lsfg=yes:gpu=yes:hybrid=yes:flow=-1",
                backend.filter(mult, -1))
        }
        assertEquals(FrameGenBackend.LSFG4_GPU,
            FrameGenRouting.select(FrameGenHardware.NPU, hybrid, true, true, fourth = true))
        assertEquals(FrameGenBackend.ANVIL_NPU,
            FrameGenRouting.select(FrameGenHardware.NPU, hybrid, false, true))
        assertEquals(FrameGenHardware.NPU, LsfgModel(2).hardware(hybrid))
        assertEquals(FrameGenHardware.GPU, LsfgModel(1).hardware(hybrid))
    }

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
            assertEquals(prefix + "lsfg=yes:gpu=no:flow=1280", FrameGenBackend.LSFG_NPU.filter(mult))
            assertEquals(prefix + "lsfg=yes:gpu=yes:flow=1280", FrameGenBackend.LSFG_GPU.filter(mult))
            for (width in listOf(1024, 1280, 1536)) {
                for (backend in FrameGenBackend.entries)
                    assertEquals(backend.lsfg, backend.filter(mult, width).endsWith(":flow=$width"))
            }
        }
    }
}
