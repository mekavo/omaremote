package io.omaremote.android

import org.junit.Assert.assertEquals
import org.junit.Test

class PointerSpeedTest {
    @Test fun fractionalMovementAccumulatesWithoutLosingSlowInput() {
        val motion = RelativeMotion(.25f)
        repeat(3) { assertEquals(0 to 0, motion.add(1f, -1f)) }
        assertEquals(1 to -1, motion.add(1f, -1f))
    }
    @Test fun customSpeedScalesBothAxes() {
        assertEquals(15 to -30, RelativeMotion(1.5f).add(10f, -20f))
    }
    @Test fun invalidSavedSpeedIsSafeAndBounded() {
        assertEquals(1f, normalizedPointerSpeed(Float.NaN))
        assertEquals(1f, normalizedPointerSpeed(Float.POSITIVE_INFINITY))
        assertEquals(.25f, normalizedPointerSpeed(-1f))
        assertEquals(3f, normalizedPointerSpeed(10f))
    }
    @Test fun legacyPresetsKeepTheirSensitivity() {
        TrackpadSpeed.entries.forEach { speed ->
            assertEquals(speed.multiplier, TrackpadPreferences(speed).sensitivity)
        }
    }
}
