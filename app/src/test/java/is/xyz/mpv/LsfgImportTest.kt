package `is`.xyz.mpv

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LsfgImportTest {
    @get:Rule val folder = TemporaryFolder()
    private val image = ByteArray(1024).apply { this[0] = 77; this[1] = 90 }

    @Test fun rejectsUnknownOrFourthOnlyWithoutReplacingWorkingFile() {
        val dst = folder.newFile("Lossless.dll").apply { writeText("old") }
        for (flags in listOf(0, 4)) {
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
                val expected = if (hw == FrameGenHardware.NPU) FrameGenBackend.LSFG_NPU else FrameGenBackend.LSFG_GPU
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
