package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class SignInRefreshBudgetTest {
    @Test fun recoveryRetainsPreviousLeaseAcrossAuthenticationAndReadyState() {
        val budget = SignInRefreshBudget()
        assertNull(budget.resumeLease())
        budget.acceptedLease("a".repeat(48))
        assertTrue(budget.tryRefresh(423, "linux_login_required"))
        assertEquals("a".repeat(48), budget.resumeLease())
        budget.connected()
        assertEquals("a".repeat(48), budget.resumeLease())
        budget.acceptedLease("b".repeat(48))
        assertEquals("b".repeat(48), budget.resumeLease())
    }
    @Test fun separateInterruptionsBothRecoverAfterProvenLiveDesktop() {
        val budget = SignInRefreshBudget()
        repeat(5) {
            assertTrue(budget.tryRefresh(423, "linux_login_required"))
            assertFalse(budget.tryRefresh(423, "linux_login_required"))
            budget.connected()
        }
    }

    @Test fun repeatedAccessRejectionsCannotLoopWithoutSuccessfulMedia() {
        val budget = SignInRefreshBudget()
        assertTrue(budget.tryRefresh(401, "unauthorized"))
        repeat(5) { assertFalse(budget.tryRefresh(403, "unauthorized")) }
    }

    @Test fun unrelatedFailuresDoNotConsumeOrReplenishAuthenticationBudget() {
        val budget = SignInRefreshBudget()
        assertFalse(budget.tryRefresh(409, "session_not_current"))
        assertFalse(budget.tryRefresh(503, "media_unavailable"))
        assertTrue(budget.tryRefresh(423, "linux_login_required"))
        assertFalse(budget.tryRefresh(409, "media_session_interrupted"))
        assertFalse(budget.tryRefresh(423, "desktop_unlock_unavailable"))
        assertFalse(budget.tryRefresh(401, "unauthorized"))
    }
}
