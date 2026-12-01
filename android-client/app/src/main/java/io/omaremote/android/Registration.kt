package io.omaremote.android

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import javax.net.ssl.SSLException

internal class InvalidRegistrationResponse : IOException("Invalid registration response")

internal fun registrationToken(token: Any?, deviceId: Any?): String {
    fun valid(value: Any?) = value is String && value.length == 48 && value.all { it in "0123456789abcdef" }
    if (!valid(token) || !valid(deviceId)) throw InvalidRegistrationResponse()
    return token as String
}

internal fun readRegistrationBody(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0 || bytes.size() + count > 4096) throw InvalidRegistrationResponse()
        bytes.write(buffer, 0, count)
    }
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    } catch (_: java.nio.charset.CharacterCodingException) { throw InvalidRegistrationResponse() }
}

internal fun registrationHttpError(status: Int): String = when (status) {
    403 -> "Pairing code rejected, expired or already used. Request a fresh code on the laptop and try again."
    503 -> "The host could not save registration. Check host storage, then request a fresh code."
    404, 405, 426 -> "This host is incompatible with the client. Update the host and client together before pairing."
    else -> "Host returned HTTP $status. Check the host service, then request a fresh code."
}

internal fun registrationExceptionMessage(error: Exception): String = when (error) {
    is InvalidRegistrationResponse -> "The host returned an invalid registration response. Check host/client compatibility and request a fresh code."
    is SSLException -> "Host identity could not be verified. Check its desktop fingerprint and both devices' date/time."
    is SocketTimeoutException -> "Pairing timed out. Check LAN or Tailscale access and request a fresh code; the attempt may have reached the host."
    is IllegalArgumentException -> "Check the laptop address and the SHA-256 fingerprint shown on its desktop."
    else -> "Could not reach the host. Check its address, LAN or Tailscale connection, and running host service."
}

internal fun loginHttpError(status: Int): String = connectionHttpProblem(status, ConnectionStage.SIGN_IN).message
internal fun loginExceptionMessage(error: Exception): String = connectionProblem(error, ConnectionStage.SIGN_IN).message
