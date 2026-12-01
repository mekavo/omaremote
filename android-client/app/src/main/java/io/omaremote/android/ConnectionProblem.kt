package io.omaremote.android

import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException

internal enum class VideoDeliveryIssue { UNKNOWN, PACKET_LOSS, DECODE, INCOMPLETE }
internal class VideoDeliveryFailure(val issue:VideoDeliveryIssue):SocketTimeoutException("Desktop video did not become ready")

internal class HostIdentityChanged : CertificateException("Host identity changed")
internal class HostResponseFailure(val status: Int, val stage: ConnectionStage, val code: String = "") : java.io.IOException("Host request failed")
internal enum class ConnectionStage { IDENTITY, SIGN_IN, DESKTOP }
internal fun shouldRefreshSignIn(status: Int, code: String, attemptsLeft: Int): Boolean =
    attemptsLeft > 0 && (status == 401 || status == 403 || status == 423 && code == "linux_login_required")
internal data class ConnectionProblem(val title: String, val detail: String, val retryable: Boolean) {
    val message get() = "$title. $detail"
}

/** Error payloads may contain credentials/URLs. Never interpolate their text. */
internal fun connectionProblem(error: Throwable, stage: ConnectionStage): ConnectionProblem {
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    causes.filterIsInstance<HostResponseFailure>().firstOrNull()?.let { return connectionHttpProblem(it.status, it.stage, it.code) }
    causes.filterIsInstance<VideoDeliveryFailure>().firstOrNull()?.let {
        return when(it.issue) {
            VideoDeliveryIssue.PACKET_LOSS -> ConnectionProblem("Video interrupted with packet loss", "The secure connection received video packets, but decoding stopped while packets were lost. Try Automatic or Save data quality and check Wi-Fi or VPN connection quality.", true)
            VideoDeliveryIssue.DECODE -> ConnectionProblem("Video decoding stalled", "Video frames arrived but decoding stopped. Try Save data quality and reconnect. If this repeats, copy diagnostics from Omaremote Host.", true)
            VideoDeliveryIssue.INCOMPLETE -> ConnectionProblem("Incomplete video received", "Video packets arrived without complete decoded frames. Try Automatic or Save data quality and check the connection between your devices.", true)
            VideoDeliveryIssue.UNKNOWN -> ConnectionProblem("Desktop video timed out", "Signaling succeeded, but video or controls did not become ready. Try Automatic or Save data quality; check Omaremote Host and the connection between your devices.", true)
        }
    }
    return when {
        causes.any { it is RealtimeConnectionFailure } -> ConnectionProblem("Real-time desktop interrupted", "The secure video or input channel could not continue. Reconnecting may restore the session.", true)
        causes.any { it is HostIdentityChanged } -> ConnectionProblem("Computer identity changed", "The saved identity does not match this computer. Verify its identity on the laptop before trusting it again.", false)
        causes.any { it is CertificateExpiredException } -> ConnectionProblem("Host certificate expired", "The saved computer's certificate needs renewal. Check Omaremote Host and both devices' date and time.", false)
        causes.any { it is CertificateNotYetValidException } -> ConnectionProblem("Host certificate is not valid yet", "Check the laptop and Android date and time before retrying.", false)
        causes.any { it is UnknownHostException } -> ConnectionProblem("Host name not found", "Check the saved address and DNS. For a Tailscale name, check that Tailscale is connected.", true)
        causes.any { it is NoRouteToHostException } -> ConnectionProblem("No network route to the laptop", "Check Wi-Fi or mobile data and Tailscale on both devices, then retry.", true)
        causes.any { it is SocketTimeoutException } -> ConnectionProblem(if (stage == ConnectionStage.DESKTOP) "Desktop connection timed out" else "Connection timed out", "The host did not respond in time. Check laptop power, network access, Tailscale and firewall settings, then retry.", true)
        causes.any { it is ConnectException } -> ConnectionProblem("Host connection could not be opened", "Check the laptop address, power, Omaremote Host service and firewall. This is a connection failure, not a rejected password.", true)
        causes.any { it is SSLException } -> ConnectionProblem("Secure connection failed", "Check the host identity, both devices' clocks and host/client compatibility. Credentials were not sent over an unverified connection.", false)
        causes.any { it is ProtocolException || it is InvalidRegistrationResponse } -> ConnectionProblem("Incompatible host response", "The host is reachable but its response is incompatible or invalid. Update the host and Android client together.", false)
        causes.any { it is IllegalArgumentException } -> ConnectionProblem("Invalid connection details", "Edit the saved host address and verify its saved identity, then retry.", false)
        causes.any { it is EOFException || it is SocketException } -> ConnectionProblem("Connection interrupted", "The host or network closed the connection. Retry; if it repeats, check the host service and network stability.", true)
        else -> ConnectionProblem("Connection could not be completed", "Check Omaremote Host and the network, then retry. No more specific cause was reported.", true)
    }
}

internal fun connectionHttpProblem(status: Int, stage: ConnectionStage, code: String = ""): ConnectionProblem = when {
    status == 401 || status == 403 -> ConnectionProblem("Sign-in rejected", if (stage == ConnectionStage.SIGN_IN) "Check the Linux username and password; the account may be locked or expired." else "Saved device access was rejected. Sign in again with your Linux credentials.", false)
    status == 429 && code == "desktop_layout_rate_limited" -> ConnectionProblem("Host is temporarily busy", "The host is finishing a recent size change. Choose Retry. If this continues, check Omaremote Host on the laptop and update both devices.", true)
    status == 429 -> ConnectionProblem("Sign-in temporarily limited", "Too many attempts. Wait one minute, then try again.", false)
    status == 409 && code == "desktop_resize_inhibited" -> ConnectionProblem("Desktop resizing paused", "Gaming activity or a host restriction prevents resizing. Reconnect with Match desktop to device off to keep the existing desktop size.", false)
    status == 409 && code == "desktop_layout_unavailable" -> ConnectionProblem("Device-sized desktop unavailable", "Turn off Match desktop to device in Settings, or enable compatible display support on the host.", false)
    status == 409 && code == "managed_requires_webrtc" -> ConnectionProblem("Live video support required", "Update the host and Android client together to use a device-sized desktop.", false)
    status == 409 && code == "login_in_progress" -> ConnectionProblem("Another sign-in is in progress", "Wait a moment and try again.", true)
    status == 409 && code == "session_recovering" -> ConnectionProblem("Host is temporarily busy", "Choose Retry. If this continues, check Omaremote Host on the laptop and update both devices.", true)
    status == 409 && stage == ConnectionStage.DESKTOP && code == "media_session_interrupted" -> ConnectionProblem("Desktop stream interrupted", "The host ended this interrupted stream. Reconnecting with your saved sign-in.", true)
    status == 409 && stage == ConnectionStage.DESKTOP -> ConnectionProblem("Desktop session ended", "The host no longer recognizes this session. Connect again to open a fresh session.", false)
    status == 503 && code == "media_unavailable" -> ConnectionProblem("Real-time desktop unavailable", "The host could not start its video worker. Retry; if it continues, check the host service diagnostics.", true)
    status == 423 && code == "linux_login_required" -> ConnectionProblem("Linux sign-in required to unlock desktop", "Assign saved Linux username/password credentials to this host, then reconnect. Device access alone cannot unlock the desktop.", false)
    status == 423 -> ConnectionProblem("Desktop could not be unlocked", "Sign-in succeeded, but native desktop authentication did not complete. Retry; if it continues, check the lock adapter in Omaremote Host.", false)
    code == "desktop_no_active_session" -> ConnectionProblem("No active desktop session", "The host is reachable, but it could not find your Hyprland desktop. Check that the desktop session is running.", false)
    code == "desktop_state_unavailable" -> ConnectionProblem("Desktop recovery state unavailable", "The host could not safely prepare the desktop. Check Omaremote Host's recovery status; saved credentials were kept.", false)
    status == 503 && stage == ConnectionStage.SIGN_IN -> ConnectionProblem("Linux sign-in service is unavailable", "The host is reachable, but its local authentication service is unavailable. Check Omaremote Host's authentication status.", true)
    status == 503 -> ConnectionProblem("Desktop service unavailable", "The host is reachable, but its desktop service is not ready. Retry; if it continues, check Omaremote Host.", true)
    status == 404 || status == 405 || status == 426 -> ConnectionProblem("Host update required", "Update the Omaremote host and Android client together.", false)
    else -> ConnectionProblem("Host request failed", "The host was reached but could not complete the request. Check Omaremote Host and retry.", true)
}
