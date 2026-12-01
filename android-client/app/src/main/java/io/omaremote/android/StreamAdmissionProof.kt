package io.omaremote.android

/** A pinned legacy endpoint can reject its own request before admission. That
 * does not cancel an earlier request whose result is still unknown. */
internal class StreamAdmissionProof(initiallyUncertain: Boolean = false) {
    private var uncertain = initiallyUncertain

    fun rejection(status: Int, code: String): Boolean {
        val definitive = status in setOf(401, 403, 404, 405, 426) ||
            status == 409 && code in setOf("session_not_current", "session_recovering", "managed_requires_webrtc") ||
            status == 423 && code == "linux_login_required" ||
            status == 503 && code in setOf("desktop_no_active_session", "desktop_state_unavailable")
        if (!definitive) uncertain = true
        return definitive && !uncertain
    }

    fun ambiguous() { uncertain = true }
}

/** Authentication rejection, unsupported endpoints and explicit initial lock rejection never admit
 * this media request. Do not generalize other errors into cancellation proof. */
internal fun mediaStartRejectedBeforeLease(status: Int, code: String): Boolean =
    status in setOf(401, 403, 404, 405, 426) || status == 423 && code == "linux_login_required"
