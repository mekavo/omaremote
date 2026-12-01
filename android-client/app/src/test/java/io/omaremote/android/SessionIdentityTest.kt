package io.omaremote.android

import java.net.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class SessionIdentityTest {
    @Test fun missingOrMalformedLeaseNeverEnablesControl() {
        assertEquals("a".repeat(48), validatedSessionId("a".repeat(48)))
        for (id in listOf(null, "", "a".repeat(47), "a".repeat(49), "z".repeat(48), "a".repeat(47) + "+")) {
            try { validatedSessionId(id); fail("Accepted incompatible session identity") }
            catch (_: ProtocolException) { }
        }
    }
}
