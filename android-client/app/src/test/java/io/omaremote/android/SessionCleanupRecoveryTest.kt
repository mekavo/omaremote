package io.omaremote.android

import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class SessionCleanupRecoveryTest {
    private fun failure(status: Int, code: String) = Result.failure<Unit>(HostResponseFailure(status,ConnectionStage.DESKTOP,code))

    @Test fun hostRetiredLockedLeaseCanReauthenticateWithoutClaimingCloseSuccess() {
        val cleanup=failure(409,"session_not_current")
        assertTrue(canReauthenticateAfterCleanup(423,"linux_login_required",cleanup))
        assertTrue(cleanup.isFailure) // UI disconnect remains unconfirmed.
    }
    @Test fun ambiguousCloseNeverStartsAutomaticAuthentication() {
        for (error in listOf(IOException("Lost ACK"),SocketTimeoutException(),HostIdentityChanged())) {
            assertFalse(canReauthenticateAfterCleanup(423,"linux_login_required",Result.failure(error)))
        }
    }
    @Test fun revokedGrantOtherLeaseErrorsAndOtherAuthFailuresDoNotQualify() {
        for ((status,code) in listOf(401 to "unauthorized",403 to "revoked",423 to "other")) {
            assertFalse(canReauthenticateAfterCleanup(status,code,failure(409,"session_not_current")))
        }
        for ((status,code) in listOf(401 to "unauthorized",403 to "revoked",409 to "media_session_interrupted",409 to "session_recovering",500 to "lock_failed")) {
            assertFalse(canReauthenticateAfterCleanup(423,"linux_login_required",failure(status,code)))
        }
    }
    @Test fun earlierUnknownStartupCannotBeClearedByLaterCleanupOrRejection() {
        for(cleanup in listOf(Result.success(Unit),failure(409,"session_not_current"),failure(409,"session_cleanup_complete"))) {
            assertFalse(canReauthenticateAfterCleanup(423,"linux_login_required",cleanup,startupUnconfirmed=true))
            assertFalse(canReauthenticateAfterCleanup(401,"unauthorized",cleanup,startupUnconfirmed=true))
        }
    }
    @Test fun hostRollbackRequiresExplicitCleanupConfirmation() {
        val older = explicitCleanupConfirmation(failure(409, "session_not_current"))
        val error = older.exceptionOrNull() as HostResponseFailure
        assertEquals(409, error.status)
        assertEquals("session_not_current", error.code)
        assertTrue(older.isFailure)
        assertTrue(canReauthenticateAfterCleanup(423, "linux_login_required", older))

        for ((status, code) in listOf(
            409 to "session_recovering", 500 to "lock_failed",
            500 to "session_cleanup_complete", 401 to "unauthorized"
        )) {
            val result = failure(status, code)
            assertSame(result.exceptionOrNull(), explicitCleanupConfirmation(result).exceptionOrNull())
        }
        assertTrue(explicitCleanupConfirmation(failure(409, "session_cleanup_complete")).isSuccess)
        assertTrue(explicitCleanupConfirmation(Result.success(Unit)).isSuccess)
    }

    @Test fun confirmedCleanupAllowsNormalExistingSignInRefresh() {
        assertTrue(canReauthenticateAfterCleanup(401,"unauthorized",Result.success(Unit)))
    }
    @Test fun expiredTicketStillAllowsCloseOfKnownLease() {
        val unknown = failure(409, "startup_ticket_unknown")
        assertTrue(canCloseAcceptedLeaseAfterCancellation(unknown, "accepted"))
        assertFalse(canCloseAcceptedLeaseAfterCancellation(unknown, null))
        assertFalse(canCloseAcceptedLeaseAfterCancellation(failure(409, "startup_cleanup_pending"), "accepted"))
        assertFalse(canCloseAcceptedLeaseAfterCancellation(Result.failure(SocketTimeoutException()), "accepted"))
    }
}
