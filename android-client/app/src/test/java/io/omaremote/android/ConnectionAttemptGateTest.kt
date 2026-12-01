package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class ConnectionAttemptGateTest {
    @Test fun explicitDisconnectCancelsRecoveryWithoutHidingTheActivity() {
        val gate=ConnectionAttemptGate();gate.enter()
        val recovery=gate.begin();gate.cancel()
        assertFalse(gate.accepts(recovery))
        val explicitConnect=gate.begin()
        assertTrue(gate.accepts(explicitConnect));assertFalse(gate.accepts(recovery))
    }

    @Test fun leavingInvalidatesLateAuthenticationEvenAfterReturning() {
        val gate=ConnectionAttemptGate()
        gate.enter();val first=gate.begin();assertTrue(gate.accepts(first))
        gate.leave();assertFalse(gate.accepts(first))
        gate.enter();assertFalse(gate.accepts(first))
        val second=gate.begin();assertTrue(gate.accepts(second));assertFalse(gate.accepts(first))
    }
}
