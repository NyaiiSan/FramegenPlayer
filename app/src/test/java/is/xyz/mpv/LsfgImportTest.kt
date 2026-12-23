package `is`.xyz.mpv

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LsfgImportTest {
    @get:Rule val folder = TemporaryFolder()
    private val image = ByteArray(1024).apply { this[0] = 77; this[1] = 90 }

    @Test fun fourthRequiresDeviceProbeAndKeepsThirdHardwarePreferences() {
        val mixed = LsfgModel(3 or 4 or 64)
        assertTrue(mixed.useFourth(true))
        assertFalse(mixed.useFourth(false))
        assertFalse(LsfgModel(3 or 4 or 128).useFourth(true))
        assertFalse(LsfgModel(64).usable)
        val only = FrameGen.stageDll(folder.newFile("mixed.dll"), image.inputStream()) { 4 or 64 }
        assertTrue(only.usable && only.useFourth(false))
        for (n in 2..4) {
            val locked = HomeHardware.resolve(n, true, mixed, true, true) { error("read LSFG 3 choice") }
            assertEquals(FrameGenHardware.GPU, locked.selected)
            assertNull(locked.key)
            val backend = FrameGenRouting.select(FrameGenHardware.NPU, FrameGenHardware.NPU,
                true, true, fourth = true)
            assertEquals(FrameGenBackend.LSFG4_GPU, backend)
            assertEquals("@framegen:anvil=mult=$n:lsfg=yes:gpu=yes:fourth=yes:flow=1280", backend.filter(n))
            assertEquals(FrameGenBackend.ANVIL_NPU, FrameGenRouting.select(
                FrameGenHardware.NPU, FrameGenHardware.GPU, true, true, lsfgFailed = true, fourth = true))
        }
    }

    @Test fun rejectsUnknownOrFourthOnlyWithoutReplacingWorkingFile() {
        val dst = folder.newFile("Lossless.dll").apply { writeText("old") }
        for (flags in listOf(0, 4, 16, 32, 16 or 32 or 4 or 8)) {
            val result = FrameGen.stageDll(dst, image.inputStream()) { flags }
            assertFalse(result.usable)
            assertEquals("old", dst.readText())
        }
        assertTrue(runCatching {
            FrameGen.stageDll(dst, image.inputStream()) { error("translator failed") }
        }.isFailure)
        assertEquals("old", dst.readText())
        assertEquals(1, folder.root.listFiles()!!.size)
    }

    @Test fun reportDeviceFailuresSeparatelyFromMissingModelResources() {
        val gpuOnly = LsfgModel(1 or 32)
        assertTrue(gpuOnly.gpuOnly)
        assertTrue(gpuOnly.message().contains("NPU · 本机初始化失败"))
        assertTrue(gpuOnly.message().contains("GPU · 初始化通过"))
        val npuOnly = LsfgModel(2 or 16)
        assertTrue(npuOnly.npuOnly)
        assertTrue(npuOnly.message().contains("GPU · 本机初始化失败"))
        assertTrue(LsfgModel(4).message().contains("未找到兼容模型"))
        assertTrue(LsfgModel(4).message().contains("LSFG 4"))
    }

    @Test fun mixedGenerationFileUsesCompatibleGpuChainAndKeepsPreferenceIndependent() {
        val dst = folder.newFile("Lossless.dll").apply { writeText("old") }
        val model = FrameGen.stageDll(dst, image.inputStream()) { name ->
            assertArrayEquals(image, File(name).readBytes())
            assertEquals("old", dst.readText())
            1 or 4 or 8
        }
        assertTrue(model.translated && model.fourthCandidate)
        assertEquals(FrameGenHardware.GPU, model.hardware(FrameGenHardware.NPU))
        assertArrayEquals(image, dst.readBytes())
        assertEquals(1, folder.root.listFiles()!!.size)
        for (bits in listOf(0, 3, 15)) {
            for (hw in FrameGenHardware.entries) assertEquals(hw, LsfgModel(bits).hardware(hw))
        }
    }

    @Test fun dxbcWithBothReadersHonorsHardwareSelectionAtEveryMultiplier() {
        val model = LsfgModel(1 or 2 or 4 or 8)
        assertTrue(model.usable && model.translated && model.fourthCandidate)
        assertFalse(model.gpuOnly || model.npuOnly)
        for (hw in FrameGenHardware.entries) {
            val backend = FrameGenRouting.select(FrameGenHardware.NPU, model.hardware(hw), true, model.usable)
            for (mult in 2..4) {
                val expected = when (hw) {
                    FrameGenHardware.NPU -> FrameGenBackend.LSFG_NPU
                    FrameGenHardware.HYBRID -> FrameGenBackend.LSFG_HYBRID
                    FrameGenHardware.GPU -> FrameGenBackend.LSFG_GPU
                }
                assertEquals(expected.filter(mult), backend.filter(mult))
            }
        }
    }

    @Test fun tierTwoDoesNotDependOnGpuOnlyPasses() {
        val model = LsfgModel(2 or 4)
        assertTrue(model.usable && model.npuOnly)
        assertEquals(FrameGenHardware.NPU, model.hardware(FrameGenHardware.GPU))
    }
}
