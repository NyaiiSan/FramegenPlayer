package `is`.xyz.mpv

import org.junit.Assert.*
import org.junit.Test

class PlaybackToolsTest {
    @Test fun everyTapAfterFirstAddsTenSeconds() {
        val taps = TapSeries()
        for (side in listOf(-1, 1)) {
            taps.clear()
            for (i in 0..5) {
                val steps = taps.tap(side, 1000L + i * 240L)
                assertEquals(i, steps)
                assertEquals(100.0 + side * i * 10, taps.position(100.0, side * steps, 200.0), 0.01)
            }
        }
        assertEquals(0, taps.tap(-1, 2300))
        assertEquals(0, taps.tap(-1, 2650))
        assertEquals(0.0, taps.position(4.0, -1, 35.0), 0.0)
        assertEquals(35.0, taps.position(30.0, 2, 35.0), 0.0)
    }

    @Test fun countersUseElapsedTimeAndLabelFallback() {
        val meter = FrameMeter()
        assertEquals("帧率采样中…", meter.sample("0 0 0 1", 10))
        assertEquals("解码 24   呈现 90 FPS", meter.sample("36 144 135 1", 1510))
        assertEquals("解码 30   提交 60 FPS", meter.sample("66 204 135 0", 2510))
        assertEquals("解码 0   提交 0 FPS", meter.sample("66 204 135 0", 3510))
        meter.reset()
        assertEquals("帧率采样中…", meter.sample("1 1 1 1", 4010))
        assertEquals("帧率统计不可用", meter.sample(null, 5010))
    }

    @Test fun directoryFiltersAndOrdersEpisodes() {
        val names = listOf("S2/第10集.mkv", "S2/第2集.MP4", "S10/第1集.mov", "封面.jpeg", "字幕.srt")
        val videos = names.filter { VideoFiles.accepts(it) }.sortedBy(VideoFiles::sortKey)
        assertEquals(listOf(names[1], names[0], names[2]), videos)
        assertTrue(VideoFiles.accepts("no suffix", "video/x-matroska"))
        assertFalse(VideoFiles.label("foo\nhttps://example.org\r.mp4").contains('\n'))
    }
}
