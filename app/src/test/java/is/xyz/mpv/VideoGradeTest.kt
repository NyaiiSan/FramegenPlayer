package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VideoGradeTest {
    @get:Rule val cache = TemporaryFolder()

    @Test fun settingsSyncWhilePlayingAndCancelRestoresTheLatestPreference() {
        val preview = GradePreview(VideoGrade())
        val input = FrameGenInput(1920, 1080, 24.0, "yuv420p", "bt.1886", "bt.709", false)
        preview.input = input
        val amber = VideoGrade(VideoLook.AMBER, 45)
        preview.sync(amber, editing = false)
        assertEquals(amber, preview.target)
        val draft = VideoGrade(VideoLook.MIST, 30)
        preview.selection = draft
        val updated = amber.copy(strength = 80)
        preview.sync(updated, editing = true)
        assertEquals(draft, preview.target)
        preview.dismiss()
        assertEquals(updated, preview.target)
        preview.input = input.copy(transfer = "pq")
        preview.sync(draft, editing = false)
        assertEquals(VideoGrade(), preview.target)
        preview.input = input
        assertEquals(draft, preview.target)
        preview.sync(VideoGrade(), editing = false)
        assertEquals(VideoGrade(), preview.target)
    }

    @Test fun previewRestoresOnCancelAndTracksSdrWithoutRequiringInterpolation() {
        val input = FrameGenInput(3840, 2160, 60.0, "mediacodec", "bt.1886", "bt.709", false)
        val saved = VideoGrade(VideoLook.SILVER, 85)
        val preview = GradePreview(saved)
        preview.input = input
        preview.selection = VideoGrade(VideoLook.AMBER, 65)
        assertEquals(VideoLook.AMBER, preview.target.look)
        preview.dismiss()
        assertEquals(saved, preview.target)
        preview.selection = VideoGrade(VideoLook.CRIMSON, 55)
        val confirmed = preview.commit(preview.target, preview.target)
        preview.dismiss()
        for (next in listOf(null, input.copy(transfer = "hlg"), input.copy(transfer = "pq"),
                input.copy(matrix = "dolbyvision"))) {
            preview.input = next
            assertEquals(VideoGrade(), preview.target)
        }
        preview.input = input
        assertEquals(confirmed, preview.target)
        preview.selection = preview.selection.copy(strength = 0)
        assertEquals(VideoGrade(), preview.commit(VideoGrade(), VideoGrade()))
        preview.dismiss()
        assertEquals(VideoGrade(), preview.selection)
    }

    @Test fun applyWhileScrubbingOnlySavesTheTappedStrengthAfterItLoads() {
        val previous = VideoGrade(VideoLook.DUSK, 80)
        val preview = GradePreview(previous)
        preview.input = FrameGenInput(1920, 1080, 24.0, "yuv420p", "bt.1886", "bt.709", false)
        val tapped = previous.copy(strength = 55)
        preview.selection = tapped
        assertTrue(preview.available)
        assertEquals(null, preview.commit(tapped, previous))
        preview.selection = previous.copy(strength = 35)
        assertEquals(null, preview.commit(tapped, tapped))
        preview.dismiss()
        assertEquals(previous, preview.selection)
        preview.selection = tapped
        assertEquals(tapped, preview.commit(tapped, tapped))
        preview.dismiss()
        assertEquals(tapped, preview.selection)
        preview.input = null
        assertEquals(null, preview.commit(VideoGrade(), VideoGrade()))
    }

    @Test fun bypassDoesNotOverwriteSavedSelection() {
        val grade = VideoGrade(VideoLook.DUSK, 75)
        assertEquals(VideoGrade(), grade.effective(false))
        assertEquals(grade, grade.effective(true))
        assertEquals(VideoGrade(), grade.copy(strength = 0).effective(true))
        assertEquals(VideoGrade(), VideoGrade(VideoLook.ORIGINAL, 50).effective(true))
        assertEquals(VideoLook.ORIGINAL, VideoLook.fromKey("removed"))
        assertEquals(VideoLook.ORIGINAL, VideoLook.fromKey(null))
    }

    @Test fun neutralAndHalfStrengthUseRedFastestCubeOrder() {
        val rgb = ByteArray(17*17*17*3)
        val grade = VideoGrade(VideoLook.DUSK, 50)
        val lines = grade.cube(rgb).lines()
        assertEquals("LUT_3D_SIZE 17", lines.first())
        assertEquals(17*17*17 + 2, lines.size)
        assertEquals("0.5000 0.0000 0.0000", lines[1 + 16])
        assertEquals("0.0000 0.5000 0.0000", lines[1 + 16*17])
        assertEquals("0.0000 0.0000 0.5000", lines[1 + 16*17*17])
        assertEquals("1.0000 1.0000 1.0000", grade.copy(strength = 0).cube(rgb).lines()[4913])
        val path = grade.materialize(cache.root, rgb)
        assertEquals(lines, path.readText().lines())
        assertNotEquals(path, grade.copy(strength = 75).materialize(cache.root, rgb))
        rgb[0] = 255.toByte()
        assertNotEquals(path, grade.materialize(cache.root, rgb))
    }

    @Test fun shippedTablesAreValidAndPreserveTheirColorSignatures() {
        val colors = VideoLook.entries.drop(1).associateWith { look ->
            val data = File("src/main/assets/grades/${look.key}.rgb").readBytes()
            val cube = VideoGrade(look).cube(data).lines()
            assertEquals(17*17*17*3, data.size)
            assertEquals(look, VideoLook.fromKey(look.key))
            fun sample(r: Int, g: Int, b: Int) =
                cube[1 + r + 17*g + 289*b].split(" ").map { it.toDouble() }
            if (look == VideoLook.SILVER) {
                assertTrue(data.asList().chunked(3).all { (r,g,b) -> r == g && g == b })
            }
            if (look == VideoLook.CRIMSON) {
                val (r, g, _) = sample(11, 5, 3)
                assertTrue(r - g > 0.45)
            }
            if (look == VideoLook.EMBER) {
                val (r, g, b) = sample(14, 11, 6)
                assertTrue(r > g && g > b)
            }
            sample(8, 8, 8)
        }
        assertEquals(6, colors.values.distinct().size)
        assertTrue(colors.getValue(VideoLook.DUSK)[2] > 0.50)
        assertTrue(colors.getValue(VideoLook.AMBER)[0] < 0.40)
        assertTrue(colors.getValue(VideoLook.MIST).min() > 0.60)
    }
}
