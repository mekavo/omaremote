package io.omaremote.android

import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Locale

/** Fixed diagnostic categories only: never return exception text, addresses or
 * request contents. This does not change retry or session-ownership policy. */
internal fun socketFailureCategory(error: Throwable): String {
    var cause: Throwable? = error
    repeat(4) {
        val current = cause ?: return "not_socket"
        if (current is SocketTimeoutException) return "timeout"
        if (current is EOFException) return "eof"
        if (current is SocketException) {
            val message = current.message?.take(512)?.lowercase(Locale.ROOT).orEmpty()
            return when {
                "socket closed" in message || "socket is closed" in message -> "closed"
                "connection reset" in message || "econnreset" in message -> "reset"
                "connection abort" in message || "econnaborted" in message -> "aborted"
                "network is unreachable" in message || "enetunreach" in message ||
                    "no route to host" in message || "ehostunreach" in message -> "unreachable"
                "permission denied" in message || "operation not permitted" in message ||
                    "eacces" in message || "eperm" in message -> "denied"
                else -> "unknown"
            }
        }
        cause = current.cause
    }
    return "not_socket"
}
