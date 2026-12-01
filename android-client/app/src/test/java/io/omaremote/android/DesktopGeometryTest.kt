package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class DesktopGeometryTest {
    @Test fun trackpadSpeedScalesBothAxesBeforeRounding() {
        for ((speed, distance) in listOf(TrackpadSpeed.Slow to 3, TrackpadSpeed.Normal to 4, TrackpadSpeed.Fast to 5)) {
            val motion = RelativeMotion(speed)
            val steps = List(8) { motion.add(.5f, -.5f) }
            assertEquals(distance, steps.sumOf { it.first })
            assertEquals(-distance, steps.sumOf { it.second })
        }
        assertEquals(TrackpadSpeed.Normal, TrackpadSpeed.fromSaved(null))
        assertEquals(TrackpadSpeed.Normal, TrackpadSpeed.fromSaved("unknown"))
    }
    @Test fun slowRelativeMovementAccumulatesInsteadOfDisappearing() {
        val motion = RelativeMotion()
        val movements = (1..8).map { motion.add(.25f, -.25f) }
        assertEquals(2, movements.sumOf { it.first })
        assertEquals(-2, movements.sumOf { it.second })
    }
    @Test fun fitRejectsBarsAndMapsCenterAndEdges() {
        assertNull(desktopPoint(500f, 100f, 1000, 1000, 1600, 900, false))
        assertEquals(800 to 450, desktopPoint(500f, 500f, 1000, 1000, 1600, 900, false))
        assertEquals(0 to 0, desktopPoint(0f, 218.75f, 1000, 1000, 1600, 900, false))
        assertNull(desktopPoint(1000f, 500f, 1000, 1000, 1600, 900, false))
    }
    @Test fun fillAccountsForCropWithoutStretching() {
        assertEquals(350 to 0, desktopPoint(0f, 0f, 1000, 1000, 1600, 900, true))
        assertEquals(800 to 450, desktopPoint(500f, 500f, 1000, 1000, 1600, 900, true))
    }
    @Test fun foldAndRotateKeepTheSameDesktopCenter() {
        for ((width, height) in listOf(1968 to 2184, 2184 to 1968, 1080 to 2520, 2560 to 1600)) {
            for (fill in listOf(false, true)) {
                val result = desktopPoint(width / 2f, height / 2f, width, height, 1350, 843, fill)!!
                assertTrue(kotlin.math.abs(result.first - 675) <= 1)
                assertTrue(kotlin.math.abs(result.second - 421) <= 1)
            }
        }
    }
    @Test fun invalidGeometryDoesNotDispatchInput() {
        assertNull(desktopPoint(Float.NaN, 1f, 100, 100, 100, 100, false))
        assertNull(desktopPoint(1f, 1f, 0, 100, 100, 100, false))
        assertNull(desktopPoint(-1f, 1f, 100, 100, 100, 100, true))
    }
}
