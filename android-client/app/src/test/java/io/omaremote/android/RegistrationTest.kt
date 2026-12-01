package io.omaremote.android

import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test

class RegistrationTest {
    @Test fun loginFailuresAreActionableAndNeverEchoSecrets() {
        assertTrue(loginHttpError(401).contains("Linux"))
        assertTrue(loginHttpError(429).contains("one minute"))
        assertTrue(loginHttpError(503).contains("service is unavailable"))
        assertTrue(loginHttpError(404).contains("Update"))
        val secret = "synthetic secret must not appear"
        for (error in listOf(IOException(secret), SSLHandshakeException(secret), SocketTimeoutException(secret), InvalidRegistrationResponse())) {
            assertFalse(loginExceptionMessage(error).contains(secret))
        }
    }
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected registration response rejection") }
        catch (_: InvalidRegistrationResponse) { }
    }

    @Test fun credentialsRequireBothBoundedWireIdentifiers() {
        assertEquals("a".repeat(48), registrationToken("a".repeat(48), "b".repeat(48)))
        for (bad in listOf(null, 123, "", "a".repeat(47), "a".repeat(49), "g".repeat(48), "a".repeat(47) + "\n")) {
            rejects { registrationToken(bad, "b".repeat(48)) }
            rejects { registrationToken("a".repeat(48), bad) }
        }
    }

    @Test fun responseReaderBoundsBytesAndRejectsMalformedUtf8OrNoProgress() {
        val boundary = "x".repeat(4094) + "é"
        assertEquals(boundary, readRegistrationBody(boundary.byteInputStream()))
        rejects { readRegistrationBody((boundary + "x").byteInputStream()) }
        rejects { readRegistrationBody(byteArrayOf(0xc3.toByte()).inputStream()) }
        rejects { readRegistrationBody(object : InputStream() {
            override fun read() = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int) = 0
        }) }
    }

    @Test fun publicFailuresNeverEchoExceptionPayloadsOrCredentials() {
        val sensitive = "synthetic credential must not appear"
        val identity = registrationExceptionMessage(SSLHandshakeException(sensitive))
        val timeout = registrationExceptionMessage(SocketTimeoutException(sensitive))
        assertTrue(identity.contains("fingerprint"))
        assertTrue(timeout.contains("fresh code") && timeout.contains("may have reached"))
        for (failure in listOf(SSLHandshakeException(sensitive), SocketTimeoutException(sensitive), IllegalArgumentException(sensitive), IOException(sensitive))) {
            assertFalse(registrationExceptionMessage(failure).contains(sensitive))
        }
        assertTrue(registrationHttpError(403).contains("fresh code"))
        assertTrue(registrationHttpError(503).contains("storage"))
        assertTrue(registrationHttpError(426).contains("incompatible"))
    }
}
