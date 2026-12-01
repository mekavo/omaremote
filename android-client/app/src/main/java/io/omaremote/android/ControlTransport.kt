package io.omaremote.android

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** A single ordered worker owns this pinned, session-bound HTTP connection.
 * Never replay input after an ambiguous write/read failure: a click might have
 * executed even when its acknowledgement was lost. Older hosts can close every
 * response; the next operation then opens a new connection normally.
 */
internal class ControlTransport : Closeable {
    private var socket: SSLSocket? = null
    private var input: BufferedInputStream? = null
    private var identity: List<String>? = null
    private var lastResponse = 0L
    @Volatile var failurePhase = "none"; private set

    fun post(address: String, pin: String, token: String, session: String, path: String, body: String) {
        exchange(address,pin,token,session,path,body,"POST")
    }
    fun events(address: String, pin: String, token: String, session: String): String =
        exchange(address,pin,token,session,"/media/events","","GET").toString(Charsets.UTF_8)

    @Synchronized private fun exchange(address: String, pin: String, token: String, session: String, path: String, body: String, method: String): ByteArray {
        failurePhase = "validation"
        require(path in setOf("/input", "/clipboard", "/session/heartbeat", "/session/visibility", "/session/close", "/media/signal", "/media/events"))
        require(method == "POST" && path != "/media/events" || method == "GET" && path == "/media/events")
        require(token.isNotEmpty() && token.length <= 1024 && token.all { it.code in 33..126 })
        require(session.length == 48 && session.all { it in "0123456789abcdef" })
        val fingerprint = normalizedFingerprint(pin)
        val key = listOf(address, fingerprint, token, session)
        val bytes = body.toByteArray(Charsets.UTF_8)
        require(bytes.size <= if(path == "/media/signal")131072 else 65536)
        var phase = "connect"
        try {
            // Reconnect before the host's five-second idle deadline. Heartbeats
            // normally keep an active session warm, without UI-thread I/O.
            if (identity != key || System.nanoTime() - lastResponse >= 4_000_000_000L) close()
            if (socket == null) {
                val uri = URI("https://$address")
                require(uri.host != null && uri.userInfo == null && uri.rawPath.isNullOrEmpty() && uri.query == null && uri.fragment == null)
                val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(PinnedHostTrust(fingerprint)), SecureRandom()) }
                val candidate = context.socketFactory.createSocket() as SSLSocket
                socket = candidate // cleanup includes a failed connect/handshake
                candidate.tcpNoDelay = true
                candidate.soTimeout = 2000
                candidate.connect(InetSocketAddress(uri.host.removeSurrounding("[", "]"), if (uri.port < 0) 443 else uri.port), 2000)
                phase = "tls"
                candidate.startHandshake()
                input = BufferedInputStream(candidate.inputStream)
                identity = key
            }
            val request = "$method $path HTTP/1.1\r\nHost: $address\r\nAuthorization: Bearer $token\r\nX-Omaremote-Session: $session\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: keep-alive\r\n\r\n"
            phase = "write"
            socket!!.outputStream.apply { write(request.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
            val reader = input!!
            val deadline = System.nanoTime() + 2_000_000_000L
            fun checkDeadline() {
                if (System.nanoTime() >= deadline) throw java.net.SocketTimeoutException("Control acknowledgement timed out")
            }
            phase = "read_headers"
            val header = java.io.ByteArrayOutputStream()
            var end = 0
            while (header.size() < 16384) {
                checkDeadline()
                val value = reader.read()
                if (value < 0) throw EOFException("Control acknowledgement missing")
                header.write(value)
                end = (end shl 8) or value
                if (end == 0x0d0a0d0a) break
            }
            val lines = header.toByteArray().toString(Charsets.US_ASCII).split("\r\n")
            if (lines.takeLast(2) != listOf("", "")) throw IOException("Control headers too large")
            val status = Regex("HTTP/1\\.[01] ([0-9]{3}) [^\\r\\n]*").matchEntire(lines.first())?.groupValues?.get(1)?.toInt()
                ?: throw IOException("Invalid control response")
            val fields = HashMap<String, String>()
            for (line in lines.drop(1).takeWhile { it.isNotEmpty() }) {
                val parts = line.split(':', limit = 2)
                if (parts.size != 2 || fields.put(parts[0].lowercase(), parts[1].trim()) != null) throw IOException("Ambiguous control headers")
            }
            if (fields.containsKey("transfer-encoding")) throw IOException("Unsupported control framing")
            val lengthHeader = fields["content-length"]
            val length = if (status == 204 && lengthHeader == null) 0 else {
                lengthHeader?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull()
                    ?.takeIf { it in 0..131072 && (status != 204 || it == 0) }
                    ?: throw IOException("Invalid control length")
            }
            phase = "read_body"
            val remaining = ByteArray(length)
            var received = 0
            while (received < length) {
                checkDeadline()
                val count = reader.read(remaining, received, length - received)
                if (count < 0) throw EOFException("Truncated control acknowledgement")
                received += count
            }
            lastResponse = System.nanoTime()
            if (!lines.first().startsWith("HTTP/1.1 ") || !fields["connection"].equals("keep-alive", ignoreCase = true)) close()
            phase = "response"
            if (status !in 200..299) {
                close()
                val code=runCatching { org.json.JSONObject(remaining.toString(Charsets.UTF_8)).optString("error","") }.getOrDefault("")
                throw HostResponseFailure(status, ConnectionStage.DESKTOP,code)
            }
            failurePhase = "none"
            return remaining
        } catch (error: Exception) {
            failurePhase = phase
            close()
            throw error
        }
    }

    @Synchronized override fun close() {
        try { socket?.close() } catch (_: IOException) { /* already unusable */ }
        socket = null; input = null; identity = null; lastResponse = 0
    }
}
