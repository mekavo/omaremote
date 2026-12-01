package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class TapDragTrackerTest {
    private fun tracker() = TapDragTracker(40, 300, 32f)
    @Test fun requiresCompletedTapAndConsumesCandidate() {
        val t = tracker()
        assertEquals(0, t.begin(100, 10f, 20f))
        t.tapped(100, 10f, 20f)
        assertEquals(1, t.begin(150, 12f, 21f))
        assertEquals(0, t.begin(200, 12f, 21f))
    }
    @Test fun honorsTimingBoundsAndRejectsClockReversal() {
        for (delta in listOf(-1L, 0L, 39L, 301L)) {
            val t = tracker(); t.tapped(100, 0f, 0f)
            assertEquals(0, t.begin(100 + delta, 0f, 0f))
        }
        for (delta in listOf(40L, 300L)) {
            val t = tracker(); t.tapped(100, 0f, 0f)
            assertEquals(1, t.begin(100 + delta, 0f, 0f))
        }
    }
    @Test fun distantOrInvalidTouchesDoNotArmDrag() {
        val t = tracker(); t.tapped(100, 0f, 0f)
        assertEquals(0, t.begin(150, 33f, 0f))
        t.tapped(100, 0f, 0f)
        assertEquals(0, t.begin(150, Float.NaN, 0f))
        t.tapped(100, Float.POSITIVE_INFINITY, 0f)
        assertEquals(0, t.begin(150, 0f, 0f))
    }
    @Test fun tracksTwoFingerTapWithoutConfusingItWithLeftDrag() {
        val t = tracker(); t.tapped(100, 10f, 20f, fingers = 2)
        assertEquals(2, t.begin(150, 10f, 20f))
        assertEquals(0, t.begin(200, 10f, 20f))
        for (count in listOf(0, 3, -1)) {
            t.tapped(100, 10f, 20f, fingers = count)
            assertEquals(0, t.begin(150, 10f, 20f))
        }
    }
    @Test fun cancellationClearsTheSequence() {
        val t = tracker(); t.tapped(100, 0f, 0f); t.reset()
        assertEquals(0, t.begin(150, 0f, 0f))
    }
}
