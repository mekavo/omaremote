package io.omaremote.android

import java.io.File
import java.net.ServerSocket
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Runs the real Rust listener with disposable state; never invokes desktop input. */
class RustHostTlsIntegrationTest {
    @Test fun pinnedHttpsReachesRustAndRejectsUnknownIdentity() {
        val binary = System.getenv("OMAREMOTE_TEST_HOST")
        assumeTrue("Set OMAREMOTE_TEST_HOST to the locally built host executable", binary != null)
        val directory = java.nio.file.Files.createTempDirectory("omaremote-cross-tls").toFile()
        val cert = File(directory, "cert.pem"); val key = File(directory, "key.pem")
        var host: Process? = null
        var auth: Process? = null
        try {
            val generate = ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj", "/CN=omaremote.local", "-keyout", key.path, "-out", cert.path).redirectErrorStream(true).start()
            generate.inputStream.use { it.readBytes() }; assertEquals(0, generate.waitFor())
            val certificate = cert.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
            val pin = certificateFingerprint(certificate.encoded)
            val port = ServerSocket(0).use { it.localPort }
            val address = "127.0.0.1:$port"
            val fixtureBin=File(directory,"bin").apply { mkdir() }
            File(fixtureBin,"omarchy-shell").apply {
                writeText("#!/bin/sh\nprintf '{\"secure\":false,\"locked\":false}\\n'\n")
                setExecutable(true)
            }
            host = ProcessBuilder(binary!!, "--bind", address, "--tls-cert", cert.path, "--tls-key", key.path, "--no-notification")
                .apply {
                    environment()["OMAREMOTE_STATE_DIR"] = File(directory, "state").path
                    environment()["PATH"] = fixtureBin.path + File.pathSeparator + environment()["PATH"]
                }
                .redirectErrorStream(true).redirectOutput(File(directory, "host.log")).start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                try {
                    val health = HostTransport.open(address, "/health", pin).apply { connectTimeout = 1000; readTimeout = 2000 }
                    try {
                        assertEquals(200, health.responseCode)
                        assertTrue(health.inputStream.bufferedReader().use { it.readText() }.contains("hyprland"))
                    } finally { health.disconnect() }
                    break
                } catch (error: java.net.ConnectException) {
                    if (System.nanoTime() >= deadline || !host.isAlive) throw error
                    Thread.sleep(25)
                }
            }
            val input = HostTransport.open(address, "/input", pin).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 2000; readTimeout = 2000
            }
            try {
                input.outputStream.use { it.write("{}".toByteArray()) }
                assertEquals(401, input.responseCode)
            } finally { input.disconnect() }
            val register = HostTransport.open(address, "/register", pin).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 2000; readTimeout = 2000
            }
            try {
                register.outputStream.use { it.write("{\"code\":\"invalid\"}".toByteArray()) }
                assertEquals(403, register.responseCode)
            } finally { register.disconnect() }
            val wrong = HostTransport.open(address, "/health", "00".repeat(32)).apply { connectTimeout = 2000; readTimeout = 2000 }
            try {
                try { wrong.responseCode; fail("Unverified host accepted") } catch (_: SSLException) { }
            } finally { wrong.disconnect() }
            assertEquals(pin, HostTransport.inspectIdentity(address))
            // Observe raw TCP bytes while the actual pinned factory submits a
            // synthetic credential. Neither username nor password may be visible.
            val wireUser="wire_canary_private_account"
            val wirePassword="wire_canary_private_password_9x7"
            TlsWireProbe(address.substringAfterLast(':').toInt()).use { probe ->
                fun login(expectedPin: String) = HostTransport.open(probe.address, "/login", expectedPin).apply {
                    requestMethod="POST"; doOutput=true; connectTimeout=2000; readTimeout=3000
                    setRequestProperty("Connection", "close")
                }
                val protected=login(pin)
                try {
                    assertFalse(protected.instanceFollowRedirects)
                    protected.outputStream.use { it.write("""{"username":"$wireUser","password":"$wirePassword"}""".toByteArray()) }
                    assertEquals(401, protected.responseCode)
                } finally { protected.disconnect() }
                val refused=login("00".repeat(32))
                try {
                    try {
                        refused.outputStream.use { it.write("""{"username":"$wireUser","password":"$wirePassword"}""".toByteArray()) }
                        fail("Credential submission accepted an unverified certificate")
                    } catch (_: SSLException) { }
                } finally { refused.disconnect() }
                val observed=probe.captured()
                assertTrue(observed.size>100)
                assertEquals(22, observed.first().toInt() and 255) // TLS handshake record, not HTTP
                val text=observed.toString(Charsets.ISO_8859_1)
                assertFalse(text.contains(wireUser)); assertFalse(text.contains(wirePassword))
                val log=File(directory,"host.log").readText()
                assertFalse(log.contains(wireUser)); assertFalse(log.contains(wirePassword))
            }
            val repo=File(binary).parentFile!!.parentFile!!.parentFile!!.parentFile!!
            auth=ProcessBuilder("python3",File(repo,"tools/auth-fixture.py").path,File(directory,"state").path).redirectErrorStream(true).redirectOutput(File(directory,"auth.log")).start()
            val authDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
            while(!File(directory,"state/auth/control.sock").exists()) { check(auth.isAlive && System.nanoTime()<authDeadline);Thread.sleep(20) }
            val username=System.getProperty("user.name")
            for ((password, expected) in listOf("incorrect" to 401, "synthetic fixture password" to 200)) {
                val login = HostTransport.open(address, "/login", pin).apply {
                    requestMethod = "POST"; doOutput = true; connectTimeout = 2000; readTimeout = 5000
                    setRequestProperty("Content-Type", "application/json")
                }
                try {
                    login.outputStream.use { it.write("""{"username":"$username","password":"$password","device_name":"Android TLS fixture"}""".toByteArray()) }
                    assertEquals(expected, login.responseCode)
                    if (expected == 200) {
                        val body=readRegistrationBody(login.inputStream)
                        assertTrue(body.contains("device_id")); assertTrue(body.contains("token"))
                        assertFalse(body.contains(password))
                    }
                } finally { login.disconnect() }
            }
            assertTrue(host.isAlive)
        } finally {
            auth?.destroy();if(auth?.waitFor(3,TimeUnit.SECONDS)==false) { auth.destroyForcibly();auth.waitFor(3,TimeUnit.SECONDS) }
            host?.destroy()
            if (host?.waitFor(3, TimeUnit.SECONDS) == false) { host.destroyForcibly(); host.waitFor(3, TimeUnit.SECONDS) }
            // Only this test's newly-created temporary identity/state are removed.
            directory.walkBottomUp().forEach { it.delete() }
        }
    }
}
