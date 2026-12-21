package `is`.xyz.mpv

import androidx.core.graphics.Insets
import org.junit.Assert.*
import org.junit.Test

class PlaybackToolsTest {
    @Test fun landscapeCameraNeverPushesControlsDown() {
        val none = Insets.NONE
        val statusAndCamera = Insets.of(135, 135, 135, 0)
        for (onLeft in listOf(true, false)) {
            val cutout = cameraEdgeInsets(statusAndCamera, left = onLeft, top = false,
                right = !onLeft, bottom = false)
            assertEquals(none, playerControlInsets(none, statusAndCamera, none, cutout, false))
            val expected = if (onLeft) Insets.of(135, 0, 0, 0) else Insets.of(0, 0, 135, 0)
            assertEquals(expected, playerControlInsets(none, statusAndCamera, none, cutout, true))
        }
    }

    @Test fun cameraAvoidanceIsOptionalAndIndependentOfNavigation() {
        val none = Insets.NONE
        val portrait = Insets.of(0, 96, 0, 0)
        val gestureBar = Insets.of(0, 0, 0, 48)
        val buttons = Insets.of(0, 0, 0, 120)
        assertEquals(none, playerControlInsets(gestureBar, portrait, none, portrait, false))
        assertEquals(portrait, playerControlInsets(gestureBar, portrait, none, portrait, true))
        assertEquals(buttons, playerControlInsets(buttons, buttons, none, portrait, false))
        // The OS already excluded the camera. A new dispatch must not restore old padding.
        val caption = Insets.of(0, 54, 0, 0)
        assertEquals(caption, playerControlInsets(none, portrait, caption, none, true))
    }

    @Test fun onlyCompletedDoubleTapTogglesPlayback() {
        val taps = TapSeries()
        for (zone in -1..1) {
            val mode = if (zone == 0) PropertyChange.PlayPause else PropertyChange.SeekFixed
            assertNull(taps.tap(zone, 0, mode))
            assertEquals(TapSeries.Action(PropertyChange.ToggleControls), taps.finish())
            assertNull(taps.tap(zone, 1000, mode))
            val second = taps.tap(zone, 1180, mode)
            if (zone != 0) assertNull(second)
            assertEquals(TapSeries.Action(PropertyChange.PlayPause), second ?: taps.finish())
            assertNull(taps.finish())
        }
    }

    @Test fun thirdAndLaterTapsSeekWithoutChangingPlayback() {
        val taps = TapSeries()
        for (side in listOf(-1, 1)) {
            assertNull(taps.tap(side, 0, PropertyChange.SeekFixed))
            assertNull(taps.tap(side, 240, PropertyChange.SeekFixed))
            for (i in 1..5) {
                val result = taps.tap(side, (i + 1) * 240L, PropertyChange.SeekFixed)
                assertEquals(TapSeries.Action(PropertyChange.SeekFixed, side * i), result)
                assertEquals(100.0 + side * i * 10, taps.position(100.0, result!!.amount, 200.0), 0.01)
            }
            assertNull(taps.finish())
        }
        assertEquals(0.0, taps.position(4.0, -1, 35.0), 0.0)
        // A seek must not land exactly on the end of the file: that makes mpv hit
        // EOF at once and advance to the next playlist entry.
        assertEquals(34.0, taps.position(30.0, 2, 35.0), 0.0)
    }

    @Test fun doubleTapSeekingKeepsCenterPauseAndNeverQueuesAnExtraPause() {
        val taps = TapSeries().apply { seekFrom = 2 }
        for (side in listOf(-1, 1)) {
            assertNull(taps.tap(side, 0, PropertyChange.SeekFixed))
            assertEquals(side, taps.tap(side, 120, PropertyChange.SeekFixed)?.amount)
            assertNull(taps.finish())
            assertNull(taps.tap(side, 600, PropertyChange.SeekFixed))
            for (step in 1..4)
                assertEquals(TapSeries.Action(PropertyChange.SeekFixed, side * step),
                    taps.tap(side, 600L + 110 * step, PropertyChange.SeekFixed))
            assertNull(taps.finish())
        }
        assertNull(taps.tap(0, 1200, PropertyChange.PlayPause))
        assertEquals(PropertyChange.PlayPause, taps.tap(0, 1320, PropertyChange.PlayPause)?.change)
    }

    @Test fun holdRateStepsUpAndDownWithoutJitterAndResetsOnNewPress() {
        val rate = HoldRate()
        assertEquals(3, rate.start(600f, 1000f))
        assertNull(rate.move(550f))
        assertEquals(4, rate.move(519f))
        assertNull(rate.move(525f))
        assertEquals(6, rate.move(440f))
        assertEquals(8, rate.move(360f))
        assertEquals(12, rate.move(280f))
        assertEquals(16, rate.move(200f))
        assertNull(rate.move(0f))
        assertEquals(8, rate.move(350f))
        assertEquals(3, rate.move(700f))
        assertEquals(16, rate.move(0f))
        assertEquals(3, rate.start(300f, 1000f))
        assertNull(rate.move(300f))
    }

    @Test fun seekingNeverReachesTheContainerEnd() {
        assertEquals(0.0, seekTarget(-5.0, 35.0), 0.0)
        assertEquals(10.0, seekTarget(10.0, 35.0), 0.0)
        assertEquals(34.0, seekTarget(35.0, 35.0), 0.0)
        assertEquals(34.0, seekTarget(100.0, 35.0), 0.0)
        assertEquals(0.0, seekTarget(10.0, 0.5), 0.0)
        assertEquals(10.0, seekTarget(10.0, 0.0), 0.0)
    }

    @Test fun interruptedSeriesDoesNotLeavePendingPauseOrSeek() {
        val taps = TapSeries()
        val mode = PropertyChange.SeekFixed
        assertNull(taps.tap(1, 0, mode))
        assertNull(taps.tap(1, 160, mode))
        assertNull(taps.tap(-1, 320, mode))
        assertEquals(TapSeries.Action(PropertyChange.ToggleControls), taps.finish())
        assertNull(taps.tap(-1, 1000, mode))
        assertNull(taps.tap(-1, 1160, mode))
        assertNull(taps.tap(-1, 1461, mode))
        assertEquals(TapSeries.Action(PropertyChange.ToggleControls), taps.finish())
        assertNull(taps.tap(1, 2000, mode))
        assertNull(taps.tap(1, 2100, mode))
        taps.clear()
        assertNull(taps.finish())
        assertNull(taps.tap(-1, 2300, PropertyChange.Custom))
        assertEquals(TapSeries.Action(PropertyChange.Custom, -1), taps.tap(-1, 2400, PropertyChange.Custom))
    }

    @Test fun statisticsMigrateAndCompactWithoutInventingPresentationData() {
        assertEquals(PlaybackStats.VIDEO, PlaybackStats.from("lua1"))
        assertEquals(PlaybackStats.TIMING, PlaybackStats.from("lua2"))
        assertEquals(PlaybackStats.BUFFER, PlaybackStats.from("lua3"))
        assertEquals(PlaybackStats.OFF, PlaybackStats.from("luaX"))
        for (mode in PlaybackStats.entries) assertEquals(mode, PlaybackStats.from(mode.key))
        val meter = FrameMeter()
        meter.sample("0 0 0 1", 0)
        assertEquals("解码 24   呈现 70 FPS", meter.sample("24 72 70 1", 1000, true))
        assertEquals("解码 24   提交 72 FPS", meter.sample("48 144 70 0", 2000, true))
    }

    @Test fun countersUseElapsedTimeAndLabelFallback() {
        val meter = FrameMeter()
        assertEquals("帧率采样中…", meter.sample("0 0 0 1", 10))
        assertEquals("解码 24   提交 96   呈现 90 FPS", meter.sample("36 144 135 1", 1510))
        assertEquals("累计丢帧 101", meter.drops(101))
        assertEquals("丢帧 +0   累计 101", meter.drops(101))
        assertEquals("丢帧 +3   累计 104", meter.drops(104))
        assertEquals("累计丢帧 0", meter.drops(0))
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
