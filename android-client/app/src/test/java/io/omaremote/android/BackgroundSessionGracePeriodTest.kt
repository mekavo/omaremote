package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class BackgroundSessionGracePeriodTest {
    private class Fixture {
        var now = 0L
        var expired = 0
        data class Pending(val delay: Long, val action: () -> Unit, var cancelled: Boolean = false)
        val pending = mutableListOf<Pending>()
        val grace = BackgroundSessionGracePeriod({ now }, { delay, action ->
            val task = Pending(delay, action)
            pending.add(task)
            val cancel: () -> Unit = { task.cancelled = true }
            cancel
        }, { expired++ })
    }

    @Test fun returningBeforeFifteenSecondsKeepsTheSessionAndRejectsLateCallbacks() {
        val f = Fixture()
        f.grace.leave()
        assertEquals(15_000L, f.pending.single().delay)
        f.now = 14_999
        f.grace.enter()
        assertTrue(f.pending.single().cancelled)
        f.now = 15_000
        f.pending.single().action()
        assertEquals(0, f.expired)
    }

    @Test fun expiryDisconnectsExactlyOnce() {
        val f = Fixture()
        f.grace.leave()
        f.now = 15_000
        f.pending.single().action()
        f.pending.single().action()
        f.grace.enter()
        assertEquals(1, f.expired)
    }

    @Test fun returningAfterSleepExpiresEvenIfAndroidHasNotRunTheTimer() {
        val f = Fixture()
        f.grace.leave()
        f.now = 20_000
        f.grace.enter()
        f.pending.single().action()
        assertEquals(1, f.expired)
    }

    @Test fun explicitDisconnectOrModelClearCancelsPendingExpiry() {
        val f = Fixture()
        f.grace.leave()
        f.grace.cancel()
        f.now = 20_000
        f.pending.single().action()
        f.grace.enter()
        assertEquals(0, f.expired)
    }

    @Test fun repeatedBackgroundEventsDoNotExtendDeadlineButANewVisitGetsItsOwnDeadline() {
        val f = Fixture()
        f.grace.leave()
        f.now = 5_000
        f.grace.leave()
        assertEquals(1, f.pending.size)
        f.grace.enter()
        f.grace.leave()
        f.now = 15_000
        f.pending.first().action()
        assertEquals(0, f.expired)
        f.now = 20_000
        f.pending.last().action()
        assertEquals(1, f.expired)
    }

    @Test fun earlyCallbackWaitsForRemainingTime() {
        val f = Fixture()
        f.grace.leave()
        f.now = 10_000
        f.pending.single().action()
        assertEquals(5_000L, f.pending.last().delay)
        assertEquals(0, f.expired)
        f.now = 15_000
        f.pending.last().action()
        assertEquals(1, f.expired)
    }
}
