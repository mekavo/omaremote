package io.omaremote.android

import java.io.IOException
import java.net.*
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test

class ConnectionProblemTest {
    @Test fun replacedDesktopDoesNotAutomaticallyStealNewSession() {
        assertFalse(connectionHttpProblem(409,ConnectionStage.DESKTOP,"media_session_closed").retryable)
        assertFalse(connectionHttpProblem(409,ConnectionStage.DESKTOP,"session_not_current").retryable)
        assertTrue(connectionHttpProblem(409,ConnectionStage.DESKTOP,"media_session_interrupted").retryable)
        assertTrue(connectionProblem(RealtimeConnectionFailure(),ConnectionStage.DESKTOP).retryable)
    }
    @Test fun lockedDesktopAndRevokedAccessRefreshOnceWithoutRetryingArbitraryErrors() {
        assertTrue(shouldRefreshSignIn(423,"linux_login_required",1))
        assertTrue(shouldRefreshSignIn(401,"",1))
        assertFalse(shouldRefreshSignIn(423,"linux_login_required",0))
        assertFalse(shouldRefreshSignIn(423,"desktop_unlock_unavailable",1))
        assertFalse(shouldRefreshSignIn(503,"desktop_state_unavailable",1))
    }
    @Test fun failuresDistinguishNetworkIdentityAuthenticationAndDesktop() {
        assertEquals("Host name not found", connectionProblem(UnknownHostException(), ConnectionStage.SIGN_IN).title)
        assertEquals("No network route to the laptop", connectionProblem(NoRouteToHostException(), ConnectionStage.DESKTOP).title)
        assertTrue(connectionProblem(SocketTimeoutException(), ConnectionStage.DESKTOP).title.contains("timed out"))
        assertTrue(connectionProblem(ConnectException(), ConnectionStage.SIGN_IN).detail.contains("not a rejected password"))
        val identity = SSLHandshakeException("opaque").apply { initCause(HostIdentityChanged()) }
        assertFalse(connectionProblem(identity, ConnectionStage.SIGN_IN).retryable)
        assertEquals("Computer identity changed", connectionProblem(identity, ConnectionStage.SIGN_IN).title)
        assertEquals("Host certificate expired", connectionProblem(CertificateExpiredException(), ConnectionStage.IDENTITY).title)
        assertEquals("Sign-in rejected", connectionHttpProblem(401, ConnectionStage.SIGN_IN).title)
        assertEquals("Desktop could not be unlocked", connectionHttpProblem(423, ConnectionStage.SIGN_IN).title)
        val recovering = connectionHttpProblem(409, ConnectionStage.SIGN_IN,"session_recovering")
        assertTrue(recovering.retryable)
        assertTrue(recovering.detail.contains("Choose Retry"))
        assertEquals("No active desktop session",connectionHttpProblem(503,ConnectionStage.DESKTOP,"desktop_no_active_session").title)
    }

    @Test fun arbitraryExceptionAndServerTextCannotLeakSecretsOrBecomeFacts() {
        val secret="password=sensitive-test-value https://private-host.invalid"
        for(error in listOf(UnknownHostException(secret), ConnectException(secret), SocketTimeoutException(secret), IOException(secret), SSLHandshakeException(secret))) {
            assertFalse(connectionProblem(error,ConnectionStage.DESKTOP).message.contains(secret))
        }
        assertFalse(connectionHttpProblem(503,ConnectionStage.DESKTOP,secret).message.contains(secret))
    }
    @Test fun videoProblemsDoNotMisreportAnUnreachableOrUnauthenticatedHost() {
        val loss=connectionProblem(VideoDeliveryFailure(VideoDeliveryIssue.PACKET_LOSS),ConnectionStage.DESKTOP)
        assertEquals("Video interrupted with packet loss",loss.title)
        assertTrue(loss.detail.contains("Save data"))
        assertTrue(loss.retryable)
        assertEquals("Video decoding stalled",connectionProblem(VideoDeliveryFailure(VideoDeliveryIssue.DECODE),ConnectionStage.DESKTOP).title)
        assertEquals("Incomplete video received",connectionProblem(VideoDeliveryFailure(VideoDeliveryIssue.INCOMPLETE),ConnectionStage.DESKTOP).title)
        assertEquals("Desktop video timed out",connectionProblem(VideoDeliveryFailure(VideoDeliveryIssue.UNKNOWN),ConnectionStage.DESKTOP).title)
    }
}
