package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameGenHardwareTest {
    @Test fun successfulTrialOnDisabledHybridIsOnlyForThisFileAndMultiplier() {
        val trial = GpuTrial()
        val saved = FrameGenHardware.HYBRID.value
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from(saved, 2, false))
        assertEquals(true, trial.start(2, FrameGenBackend.LSFG_NPU, LsfgModel(3), true))
        assertEquals(true, trial.finish(true, 2, true))
        assertEquals(null, trial.keyToSave(true, 2, saved))
        assertEquals(true, trial.temporaryGpu(2, saved, false))
        assertEquals(false, trial.temporaryGpu(3, saved, false))
        assertEquals(false, trial.temporaryGpu(2, saved, true))
        assertEquals(false, trial.temporaryGpu(2, "npu", false))
        assertEquals(FrameGen.hardwareKey(false, 2), trial.keyToSave(false, 2, null))
        assertEquals(FrameGen.hardwareKey(true, 3), trial.keyToSave(true, 3, "npu"))
        trial.reset()
        assertEquals(false, trial.temporaryGpu(2, saved, false))
    }

    @Test fun homeFollowsEachEngineAndMultiplierWithoutChangingOtherChoices() {
        val saved = mutableMapOf<String, String>()
        fun read(lsfg: Boolean, mult: Int) = HomeHardware.resolve(mult, lsfg, LsfgModel(3), true) {
            FrameGenHardware.from(saved[FrameGen.hardwareKey(lsfg, mult)], mult)
        }
        for (lsfg in listOf(false, true)) {
            assertEquals(FrameGenHardware.NPU, read(lsfg, 2).selected)
            assertEquals(FrameGenHardware.GPU, read(lsfg, 3).selected)
            assertEquals(FrameGenHardware.GPU, read(lsfg, 4).selected)
        }
        saved[requireNotNull(read(false, 3).key)] = "npu"
        saved[requireNotNull(read(true, 2).key)] = "gpu"
        assertEquals(FrameGenHardware.NPU, read(false, 2).selected)
        assertEquals(FrameGenHardware.NPU, read(false, 3).selected)
        assertEquals(FrameGenHardware.GPU, read(false, 4).selected)
        assertEquals(FrameGenHardware.GPU, read(true, 3).selected)
        assertEquals(FrameGenHardware.GPU, read(true, 2).selected)
        assertEquals(HomeHardware(null, null), read(false, 1))
        assertEquals(FrameGenHardware.NPU, read(false, 3).selected)
    }

    @Test fun unavailableHardwareNeverProvidesAWritableKey() {
        fun locked(bits: Int, available: Boolean) =
            HomeHardware.resolve(2, true, LsfgModel(bits), available) { error("No preference needed") }
        assertEquals(HomeHardware(null, null), locked(3, false))
        assertEquals(HomeHardware(FrameGenHardware.GPU, null), locked(1, true))
        assertEquals(HomeHardware(FrameGenHardware.NPU, null), locked(2, true))
    }

    @Test fun gpuOnlyDeviceLocksAllEnginesWithoutWritingPreferences() {
        val model = LsfgModel(3 or 4 or 64)
        for (mult in 1..4) {
            for ((lsfg, fourth) in listOf(false to false, true to false, true to true)) {
                val choice = HomeHardware.resolve(mult, lsfg, model, true, fourth, npuAvailable = false) {
                    error("A fixed GPU selection should not consult stored hardware")
                }
                assertEquals(HomeHardware(if (mult == 1) null else FrameGenHardware.GPU, null), choice)
            }
        }
    }

    @Test fun gpuOnlyDeviceIgnoresCachedDspResultsFromAnotherApk() {
        val cached = LsfgModel(3 or 4 or 64)
        val gpu = cached.forDevice(false)
        assertEquals(true, gpu.gpuOnly)
        assertEquals(true, gpu.fourthGpu)
        assertEquals(false, gpu.message(false).contains("NPU"))
        for (saved in FrameGenHardware.entries) {
            assertEquals(FrameGenHardware.GPU, gpu.hardware(saved))
            assertEquals(saved, cached.forDevice(true).hardware(saved))
        }
        assertEquals(false, LsfgModel(2).forDevice(false).usable)
        assertEquals(true, LsfgModel(2 or 4 or 64).forDevice(false).useFourth(false))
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

    @Test fun savedHardwareOverridesFactoryDefaultsAtEveryMultiplier() {
        for (mult in 2..4) {
            assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("npu", mult))
            assertEquals(FrameGenHardware.GPU, FrameGenHardware.from("gpu", mult))
        }
    }

    @Test fun unknownPersistedValuesFailSafeToNpu() {
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("", 2))
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("GPU", 3))
        assertEquals(FrameGenHardware.NPU, FrameGenHardware.from("vulkan", 4))
    }

    @Test fun anvilAndLsfgHardwareUseIndependentPreferenceKeys() {
        assertEquals("framegen_hardware", FrameGen.HARDWARE)
        assertEquals("framegen_lsfg_hardware", FrameGen.LSFG_HARDWARE)
    }
}
