package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class StreamAdmissionProofTest {
    private val rejections = listOf(
        401 to "", 403 to "", 404 to "", 405 to "", 426 to "",
        409 to "session_not_current", 409 to "session_recovering", 409 to "managed_requires_webrtc",
        423 to "linux_login_required", 503 to "desktop_no_active_session", 503 to "desktop_state_unavailable",
    )
    @Test fun knownPreLeaseResponsesPermitCleanupFreeTerminationIncludingRetries() {
        val proof = StreamAdmissionProof()
        repeat(3) { for ((status,code) in rejections) assertTrue(proof.rejection(status,code)) }
    }
    @Test fun lostEarlierReplyCannotBeClearedByAnyLaterRejection() {
        val proof = StreamAdmissionProof()
        proof.ambiguous()
        for ((status,code) in rejections) assertFalse(proof.rejection(status,code))
        assertFalse(StreamAdmissionProof(true).rejection(423,"linux_login_required"))
    }
    @Test fun unknownServerFailureRemainsUncertainEvenAfterKnownRejections() {
        for ((status,code) in listOf(200 to "",503 to "",503 to "unknown",500 to "desktop_state_unavailable",409 to "unknown",423 to "unlock_failed")) {
            val proof = StreamAdmissionProof()
            assertFalse(proof.rejection(status,code))
            assertFalse(proof.rejection(409,"session_recovering"))
        }
    }
    @Test fun mediaRejectionIsNarrowerThanLegacyAdmissionProof() {
        for (status in listOf(401,403,404,405,426)) assertTrue(mediaStartRejectedBeforeLease(status,""))
        assertTrue(mediaStartRejectedBeforeLease(423,"linux_login_required"))
        assertFalse(mediaStartRejectedBeforeLease(503,"media_unavailable"))
        assertFalse(mediaStartRejectedBeforeLease(409,"session_recovering"))
        assertFalse(mediaStartRejectedBeforeLease(423,"unknown"))
    }
}
