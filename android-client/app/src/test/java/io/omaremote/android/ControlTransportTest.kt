package io.omaremote.android

import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import org.junit.Assert.*
import org.junit.Test

/** Real TLS, synthetic commands only; no desktop or account access. */
class ControlTransportTest {
    private class Fixture : AutoCloseable {
        val directory = java.nio.file.Files.createTempDirectory("omaremote-control-tls").toFile()
        val pin: String
        val server: SSLServerSocket
        val address: String get() = "127.0.0.1:${server.localPort}"
        init {
            fun run(vararg args: String) {
                val p = ProcessBuilder(*args).directory(directory).redirectErrorStream(true).start()
                p.inputStream.use { it.readBytes() }
                check(p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0)
            }
            run("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj", "/CN=control-fixture", "-keyout", "key.pem", "-out", "cert.pem")
            run("openssl", "pkcs12", "-export", "-inkey", "key.pem", "-in", "cert.pem", "-out", "identity.p12", "-passout", "pass:synthetic")
            val cert = File(directory, "cert.pem").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
            pin = certificateFingerprint(cert.encoded)
            val keys = KeyStore.getInstance("PKCS12").apply { File(directory, "identity.p12").inputStream().use { load(it, "synthetic".toCharArray()) } }
            val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, "synthetic".toCharArray()) }
            val context = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
            server = context.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
            server.soTimeout = 5000
        }
        override fun close() { server.close(); directory.deleteRecursively() }
        fun consume(socket: SSLSocket): String {
            val input = socket.inputStream
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) { val b = input.read(); check(b >= 0); header.append(b.toChar()); check(header.length < 16384) }
            val size = Regex("Content-Length: ([0-9]+)").find(header)!!.groupValues[1].toInt()
            repeat(size) { check(input.read() >= 0) }
            return header.toString()
        }
    }

    @Test fun orderedControlsUseOneHandshakeAndHonorExplicitClose() {
        Fixture().use { f ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val exchanges = worker.submit<Int> {
                    var count = 0
                    (f.server.accept() as SSLSocket).use { socket ->
                        repeat(40) {
                            assertTrue(f.consume(socket).startsWith("POST /input HTTP/1.1"))
                            val connection = if (it == 39) "close" else "keep-alive"
                            val legacyLength = if (it % 2 == 0) "Content-Length: 0\r\n" else ""
                            socket.outputStream.apply { write("HTTP/1.1 204 No Content\r\n${legacyLength}Connection: $connection\r\n\r\n".toByteArray()); flush() }
                            count++
                        }
                    }
                    (f.server.accept() as SSLSocket).use { socket ->
                        f.consume(socket)
                        // The synthetic desktop and other HTTP/1.0 peers close
                        // each request; ACK success must still reach the UI.
                        socket.outputStream.apply { write("HTTP/1.0 204 No Content\r\nContent-Length: 0\r\n\r\n".toByteArray()); flush() }
                        count++
                    }
                    count
                }
                ControlTransport().use { c -> repeat(41) { c.post(f.address, f.pin, "synthetic-token", "a".repeat(48), "/input", "{}") } }
                assertEquals(41, exchanges.get(10, TimeUnit.SECONDS))
            } finally { worker.shutdownNow() }
        }
    }

    @Test fun mediaEventsAndSignalsSharePinnedConnection() {
        Fixture().use { f ->
            val worker=Executors.newSingleThreadExecutor()
            try {
                val exchange=worker.submit {
                    (f.server.accept() as SSLSocket).use { socket ->
                        assertTrue(f.consume(socket).startsWith("GET /media/events HTTP/1.1"))
                        socket.outputStream.apply {write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\n[]".toByteArray());flush()}
                        assertTrue(f.consume(socket).startsWith("POST /media/signal HTTP/1.1"))
                        socket.outputStream.apply {write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray());flush()}
                    }
                }
                ControlTransport().use { c ->
                    assertEquals("[]",c.events(f.address,f.pin,"synthetic-token","a".repeat(48)))
                    c.post(f.address,f.pin,"synthetic-token","a".repeat(48),"/media/signal","{}")
                }
                exchange.get(5,TimeUnit.SECONDS)
            } finally {worker.shutdownNow()}
        }
    }

    @Test fun staleCloseAcknowledgementCannotConfirmHostProtection() {
        Fixture().use { f ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val exchange = worker.submit {
                    (f.server.accept() as SSLSocket).use { socket ->
                        assertTrue(f.consume(socket).startsWith("POST /session/close HTTP/1.1"))
                        val body="""{"error":"session_not_current"}""".toByteArray()
                        socket.outputStream.apply {
                            write("HTTP/1.1 409 Conflict\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(body);flush()
                        }
                    }
                }
                ControlTransport().use { c ->
                    try {
                        c.post(f.address,f.pin,"synthetic-token","a".repeat(48),"/session/close","{}")
                        fail("A retired lease cannot confirm host protection")
                    } catch (error: HostResponseFailure) {assertEquals(409,error.status)}
                }
                exchange.get(5,TimeUnit.SECONDS)
            } finally {worker.shutdownNow()}
        }
    }

    @Test fun lostAcknowledgementDoesNotReplayAnAction() {
        Fixture().use { f ->
            val worker = Executors.newSingleThreadExecutor()
            val delivered = AtomicInteger()
            try {
                val exchange = worker.submit {
                    (f.server.accept() as SSLSocket).use { socket -> f.consume(socket); delivered.incrementAndGet() }
                }
                ControlTransport().use { c ->
                    try { c.post(f.address, f.pin, "synthetic-token", "a".repeat(48), "/input", "{}"); fail("Lost acknowledgement accepted") }
                    catch (_: java.io.IOException) { assertEquals("read_headers",c.failurePhase) }
                }
                exchange.get(5, TimeUnit.SECONDS)
                assertEquals(1, delivered.get())
            } finally { worker.shutdownNow() }
        }
    }

    @Test fun changedIdentityCannotReceiveCredentials() {
        Fixture().use { f ->
            val worker = Executors.newSingleThreadExecutor()
            try {
                val exchange = worker.submit<Boolean> {
                    (f.server.accept() as SSLSocket).use { socket ->
                        try { socket.startHandshake(); socket.inputStream.read() >= 0 } catch (_: java.io.IOException) { false }
                    }
                }
                ControlTransport().use { c ->
                    try { c.post(f.address, "00".repeat(32), "synthetic-token", "a".repeat(48), "/input", "{}"); fail("Changed pin accepted") }
                    catch (_: javax.net.ssl.SSLException) { assertEquals("tls",c.failurePhase) }
                    try { c.post(f.address, "invalid-pin", "synthetic-token", "a".repeat(48), "/input", "{}"); fail("Invalid pin accepted") }
                    catch (_: IllegalArgumentException) { assertEquals("validation",c.failurePhase) }
                }
                assertFalse(exchange.get(5, TimeUnit.SECONDS))
            } finally { worker.shutdownNow() }
        }
    }
}
