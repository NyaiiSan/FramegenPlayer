package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenHardwareTest {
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
