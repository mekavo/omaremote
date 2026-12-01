package io.omaremote.android

/** Route recovery without converting an unconfirmed close into success.
 * A pinned host may have already locked/retired a crashed stream. Its explicit
 * login-required response plus authenticated stale-lease rejection allows fresh
 * PAM authentication; the host still checks recovery and ownership before any
 * new stream. Network loss, revoked grants and ambiguous responses do not.
 */
internal fun canReauthenticateAfterCleanup(status: Int, code: String, cleanup: Result<Unit>, startupUnconfirmed: Boolean = false): Boolean {
    if (startupUnconfirmed) return false
    if (cleanup.isSuccess) return true
    val response = cleanup.exceptionOrNull() as? HostResponseFailure ?: return false
    return status == 423 && code == "linux_login_required" &&
        response.status == 409 && response.code in setOf("session_not_current", "session_cleanup_complete")
}

/** Interpret a pinned close reply for explicit recovery of a retained lease. */
internal fun explicitCleanupConfirmation(close: Result<Unit>): Result<Unit> {
    val response = close.exceptionOrNull() as? HostResponseFailure ?: return close
    if (response.status != 409) return close
    return when (response.code) {
        "session_cleanup_complete" -> Result.success(Unit)
        else -> close
    }
}


/** An expired ticket cannot confirm a disconnect, but a known lease can still be closed. */
internal fun canCloseAcceptedLeaseAfterCancellation(result: Result<Unit>, lease: String?): Boolean {
    if (result.isSuccess) return true
    val error = result.exceptionOrNull() as? HostResponseFailure ?: return false
    return lease != null && error.status == 409 && error.code == "startup_ticket_unknown"
}


private fun startupRequest(address: String, pin: String, token: String, path: String, body: String, expected: Int): String {
    val connection = HostTransport.open(address, path, pin).apply {
        requestMethod = "POST"
        doOutput = true
        connectTimeout = 2000
        readTimeout = 2500
        setRequestProperty("Authorization", "Bearer $token")
        setRequestProperty("Content-Type", "application/json")
    }
    try {
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = connection.responseCode
        if (status != expected) {
            val code = runCatching {
                connection.errorStream?.use { org.json.JSONObject(readRegistrationBody(it)).optString("error") }
            }.getOrNull().orEmpty()
            throw HostResponseFailure(status, ConnectionStage.DESKTOP, code)
        }
        return if (expected == 204) "" else connection.inputStream.use(::readRegistrationBody)
    } finally {
        connection.disconnect()
    }
}

internal fun prepareStartupTicket(address: String, pin: String, token: String): String =
    validatedSessionId(org.json.JSONObject(startupRequest(address, pin, token, "/media/prepare", "{}", 200)).getString("ticket"))

internal fun cancelStartupTicket(address: String, pin: String, token: String, ticket: String) {
    val body = org.json.JSONObject().put("ticket", validatedSessionId(ticket)).toString()
    repeat(4) { attempt ->
        try {
            startupRequest(address, pin, token, "/media/cancel", body, 204)
            return
        } catch (error: HostResponseFailure) {
            if (error.status != 409 || error.code != "startup_cleanup_pending" || attempt == 3) throw error
            Thread.sleep(250)
        }
    }
}
