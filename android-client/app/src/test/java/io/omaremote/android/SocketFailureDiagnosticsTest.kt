package io.omaremote.android

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Test

class SocketFailureDiagnosticsTest {
    @Test fun socketFailuresProduceOnlyFixedCategories() {
        val cases = mapOf(
            "Socket closed" to "closed", "Socket is closed" to "closed",
            "Connection reset by peer" to "reset", "ECONNRESET" to "reset",
            "Software caused connection abort" to "aborted", "ECONNABORTED" to "aborted",
            "Network is unreachable" to "unreachable", "ENETUNREACH" to "unreachable",
            "No route to host" to "unreachable", "EHOSTUNREACH" to "unreachable",
            "Permission denied" to "denied", "Operation not permitted" to "denied",
            "EACCES" to "denied", "EPERM" to "denied",
            "private-host.example:47991 synthetic-password" to "unknown",
        )
        for ((message, category) in cases) assertEquals(category, socketFailureCategory(SocketException(message)))
        assertEquals("unknown", socketFailureCategory(SocketException()))
    }
    @Test fun timeoutEofAndWrappedFailuresRemainDistinct() {
        assertEquals("timeout", socketFailureCategory(SocketTimeoutException("private endpoint")))
        assertEquals("eof", socketFailureCategory(EOFException("private response")))
        assertEquals("reset", socketFailureCategory(IOException(SocketException("Connection reset"))))
        assertEquals("not_socket", socketFailureCategory(IllegalStateException("private state")))
    }
    @Test fun causeTraversalIsBoundedEvenForACycle() {
        val first = IOException(); val second = IOException()
        first.initCause(second); second.initCause(first)
        assertEquals("not_socket", socketFailureCategory(first))
    }
}
