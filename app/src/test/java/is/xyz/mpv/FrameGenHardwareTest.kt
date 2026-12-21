package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenHardwareTest {
    @Test fun gpuFallbackIsBoundToTheTestedMultiplier() {
        val trial = LsfgGpuTrial()
        val both = LsfgModel(3)
        assertEquals(false, trial.start(3, both, false))
        for (model in 0..2) assertEquals(false, trial.start(3, LsfgModel(model), true))
        assertEquals(true, trial.start(3, both, true))
        assertEquals(false, trial.finish(2, true))
        assertEquals(true, trial.finish(3, false))
        assertEquals(false, trial.start(3, both, true))
        assertEquals(true, trial.start(4, both, true))
        trial.cancel()
        assertEquals(false, trial.finish(4, true))
        trial.reset()
        assertEquals(true, trial.start(3, both, true))
        assertEquals(true, trial.finish(3, true))
        assertEquals(false, trial.finish(3, true))
        assertEquals(listOf("framegen_lsfg_hardware_2x", "framegen_lsfg_hardware_3x",
            "framegen_lsfg_hardware_4x"), (2..4).map(FrameGen::lsfgKey))
    }

    @Test fun defaultsToNpuAndParsesPersistedGpuChoice() {
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from(null))
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from(""))
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("npu"))
        assertEquals(FrameGenHardware.GPU, FrameGenHardware.from("gpu"))
    }

    @Test fun unknownPersistedValuesFailSafeToNpu() {
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("GPU"))
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("vulkan"))
    }

    @Test fun anvilAndLsfgHardwareUseIndependentPreferenceKeys() {
        assertEquals("framegen_hardware", FrameGen.HARDWARE)
        assertEquals("framegen_lsfg_hardware", FrameGen.LSFG_HARDWARE)
    }
}
