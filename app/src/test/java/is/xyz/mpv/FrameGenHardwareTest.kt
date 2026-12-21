package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenHardwareTest {
    @Test fun homeFollowsEachEngineAndMultiplierWithoutChangingOtherChoices() {
        val saved = mutableMapOf<String, FrameGenHardware>()
        fun read(lsfg: Boolean, mult: Int) = HomeHardware.resolve(mult, lsfg, LsfgModel(3), true) {
            saved[FrameGen.hardwareKey(lsfg, mult)] ?: FrameGenHardware.NPU
        }
        saved[requireNotNull(read(false, 3).key)] = FrameGenHardware.GPU
        saved[requireNotNull(read(true, 2).key)] = FrameGenHardware.GPU
        assertEquals(FrameGenHardware.NPU, read(false, 2).selected)
        assertEquals(FrameGenHardware.GPU, read(false, 3).selected)
        assertEquals(FrameGenHardware.NPU, read(false, 4).selected)
        assertEquals(FrameGenHardware.NPU, read(true, 3).selected)
        assertEquals(FrameGenHardware.GPU, read(true, 2).selected)
        assertEquals(HomeHardware(null, null), read(false, 1))
        assertEquals(FrameGenHardware.GPU, read(false, 3).selected)
    }

    @Test fun unavailableHardwareNeverProvidesAWritableKey() {
        fun locked(bits: Int, available: Boolean) =
            HomeHardware.resolve(2, true, LsfgModel(bits), available) { error("No preference needed") }
        assertEquals(HomeHardware(null, null), locked(3, false))
        assertEquals(HomeHardware(FrameGenHardware.GPU, null), locked(1, true))
        assertEquals(HomeHardware(FrameGenHardware.NPU, null), locked(2, true))
    }

    @Test fun gpuFallbackIsBoundToTheTestedMultiplier() {
        val trial = GpuTrial()
        val both = LsfgModel(3)
        assertEquals(false, trial.start(3, FrameGenBackend.LSFG_NPU, both, false))
        for (model in 0..2) assertEquals(false, trial.start(3, FrameGenBackend.LSFG_NPU, LsfgModel(model), true))
        assertEquals(true, trial.start(3, FrameGenBackend.LSFG_NPU, both, true))
        assertEquals(false, trial.finish(true, 2, true))
        assertEquals(true, trial.finish(true, 3, false))
        assertEquals(false, trial.start(3, FrameGenBackend.LSFG_NPU, both, true))
        assertEquals(true, trial.start(4, FrameGenBackend.LSFG_NPU, both, true))
        trial.cancel()
        assertEquals(false, trial.finish(true, 4, true))
        trial.reset()
        assertEquals(true, trial.start(3, FrameGenBackend.LSFG_NPU, both, true))
        assertEquals(true, trial.finish(true, 3, true))
        assertEquals(false, trial.finish(true, 3, true))
        assertEquals(listOf("framegen_lsfg_hardware_2x", "framegen_lsfg_hardware_3x",
            "framegen_lsfg_hardware_4x"), (2..4).map { FrameGen.hardwareKey(true, it) })
    }

    @Test fun anvilTrialsDoNotNeedADllOrChangeLsfgPreferences() {
        val trial = GpuTrial()
        val absent = LsfgModel(0)
        val npu = FrameGenBackend.ANVIL_NPU
        assertEquals(false, trial.start(3, npu, absent, false))
        assertEquals(true, trial.start(3, npu, absent, true))
        assertEquals(false, trial.finish(true, 3, true))
        assertEquals(false, trial.finish(false, 2, true))
        assertEquals(true, trial.finish(false, 3, false))
        assertEquals(false, trial.start(3, npu, absent, true))
        assertEquals(true, trial.start(3, FrameGenBackend.LSFG_NPU, LsfgModel(3), true))
        trial.cancel()
        assertEquals(true, trial.start(4, npu, absent, true))
        assertEquals(true, trial.finish(false, 4, true))
        assertEquals("framegen_hardware_4x", FrameGen.hardwareKey(false, 4))
        assertEquals(6, listOf(true, false).flatMap { engine ->
            (2..4).map { FrameGen.hardwareKey(engine, it) }
        }.distinct().size)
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
