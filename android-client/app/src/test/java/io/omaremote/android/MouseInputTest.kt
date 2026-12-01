package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class MouseInputTest {
    @Test fun motionCoalescingPreservesButtonTransitionsAndPositions() {
        val press = PointerPacket(10, 20, 1, false)
        val move = PointerPacket(30, 40, 1, true)
        val latest = PointerPacket(50, 60, 1, true)
        val release = PointerPacket(70, 80, 0, false)
        assertNull(mergePointerMotion(press, move))
        assertEquals(latest, mergePointerMotion(move, latest))
        assertNull(mergePointerMotion(latest, release))
        assertNull(mergePointerMotion(latest, PointerPacket(50, 60, 2, true)))
    }

    @Test fun masksRepresentSimultaneousButtonsAndRejectUnsupportedBits() {
        assertEquals(0, mouseButtonMask(false, false, false))
        assertEquals(1, mouseButtonMask(true, false, false))
        assertEquals(2, mouseButtonMask(false, true, false))
        assertEquals(4, mouseButtonMask(false, false, true))
        assertEquals(7, mouseButtonMask(true, true, true))
        for (mask in listOf(-1, 8, 255)) {
            try { PointerPacket(10, 20, mask, false); fail("Accepted unsupported mask") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun wheelAccumulatesFractionsAndReversesComposeDirection() {
        val wheel = WheelMotion()
        assertEquals(0, wheel.add(.25f))
        assertEquals(0, wheel.add(.25f))
        assertEquals(-1, wheel.add(.5f))
        assertEquals(2, wheel.add(-2f))
        assertEquals(0, wheel.add(Float.NaN))
        assertEquals(120, wheel.add(-1000f))
    }
}
