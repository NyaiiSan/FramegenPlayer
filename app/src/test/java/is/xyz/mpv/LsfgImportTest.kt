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
        for (bits in listOf(0, 3)) {
            for (hw in FrameGenHardware.entries) assertEquals(hw, LsfgModel(bits).hardware(hw))
        }
    }
}
