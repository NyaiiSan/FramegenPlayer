package `is`.xyz.mpv

import org.junit.Assert.*
import org.junit.Test

class PlaybackRotationTest {
    @Test fun startupAndManualChoiceWaitForPhysicalMovement() {
        val rotation = PlaybackRotation()
        assertFalse(rotation.sample(-1, false))
        assertFalse(rotation.sample(0, false))
        // A forced landscape startup or a manual switch must survive portrait readings.
        assertFalse(rotation.sample(355, false))
        assertNull(rotation.settle())
        assertTrue(rotation.sample(269, false))
        assertFalse(rotation.sample(262, false))
        assertEquals(true, rotation.settle())
        assertFalse(rotation.sample(90, false))
        assertTrue(rotation.sample(1, false))
        assertEquals(false, rotation.settle())
    }

    @Test fun diagonalOrFlatCancelsPendingTilt() {
        val rotation = PlaybackRotation()
        rotation.sample(0, false)
        for (degrees in listOf(45, 223, -1, 359)) {
            assertTrue(rotation.sample(90, false))
            assertTrue(rotation.sample(degrees, false))
            assertNull(rotation.settle())
        }
    }

    @Test fun pauseDiscardsPendingTiltAndRebasesOnResume() {
        val rotation = PlaybackRotation()
        rotation.sample(0, false)
        rotation.sample(90, false)
        rotation.reset()
        assertNull(rotation.settle())
        assertFalse(rotation.sample(90, false))
        assertTrue(rotation.sample(0, false))
        assertEquals(false, rotation.settle())
    }

    @Test fun naturallyWideDisplayReversesSensorAxes() {
        val rotation = PlaybackRotation()
        rotation.sample(0, true)
        assertTrue(rotation.sample(270, true))
        assertEquals(false, rotation.settle())
        assertTrue(rotation.sample(180, true))
        assertEquals(true, rotation.settle())
    }

    @Test fun videoUsesItsAspectWithinPortraitControlAndQueueBounds() {
        assertEquals(608, portraitHeight(1080, 2220, 3f, 16.0 / 9))
        assertEquals(608, portraitHeight(1080, 2220, 3f, Double.NaN))
        assertEquals(540, portraitHeight(1080, 2220, 3f, 2.4))
        assertEquals(1243, portraitHeight(1080, 2220, 3f, 9.0 / 16))
        assertEquals(274, portraitHeight(360, 550, 1f, 9.0 / 16))
        assertEquals(0, portraitHeight(0, 0, 1f, 0.0))
    }
}
