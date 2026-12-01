package io.omaremote.android

import java.io.File
import java.net.ServerSocket
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class HostSessionIntegrationTest {
    @Test fun authenticatedInputClipboardDisconnectAndHeartbeatExpiry() {
        val binary = System.getenv("OMAREMOTE_TEST_HOST")
        assumeTrue("Set OMAREMOTE_TEST_HOST for local integration", binary != null)
        val dir = java.nio.file.Files.createTempDirectory("omaremote-session-test").toFile()
        val cert = File(dir, "cert.pem"); val key = File(dir, "key.pem")
        var host: Process? = null
        try {
            val generate = ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj", "/CN=omaremote.local", "-keyout", key.path, "-out", cert.path).redirectErrorStream(true).start()
            generate.inputStream.use { it.readBytes() }; assertEquals(0, generate.waitFor())
            val certificate = cert.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
            val pin = certificateFingerprint(certificate.encoded)
            val token = "a".repeat(48)
            val state = File(dir, "state").apply { mkdir() }
            File(state, "devices.json").apply {
                writeText("""{"fixture":{"name":"Integration fixture","token_hash":"${certificateFingerprint(token.toByteArray())}"}}""")
                java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            }
            val bin = File(dir, "bin").apply { mkdir() }
            val repo = File(binary!!).parentFile!!.parentFile!!.parentFile!!.parentFile!!
            val driver = File(repo, "tools/system-fixture.py")
            for (tool in listOf("grim", "ydotool", "wtype", "loginctl", "omarchy-shell", "hyprctl", "wl-copy", "wl-paste")) {
                driver.copyTo(File(bin, tool)); check(File(bin, tool).setExecutable(true))
            }
            val address = "127.0.0.1:${ServerSocket(0).use { it.localPort }}"
            host = ProcessBuilder(binary, "--bind", address, "--tls-cert", cert.path, "--tls-key", key.path, "--no-notification").apply {
                environment()["OMAREMOTE_STATE_DIR"] = state.path
                environment()["OMAREMOTE_TEST_FIXTURE_DIR"] = dir.path
                environment()["OMAREMOTE_TEST_LOCK_FAILURES"] = "1"
                environment()["PATH"] = bin.path + File.pathSeparator + environment()["PATH"]
            }.redirectErrorStream(true).redirectOutput(File(dir, "host.log")).start()
            var lease: String? = null
            fun connection(path: String, sessionId: String? = lease) = HostTransport.open(address, path, pin).apply {
                connectTimeout = 1000; readTimeout = 3000; setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("X-Omaremote-Protocol", "2")
                if (sessionId != null) setRequestProperty("X-Omaremote-Session", sessionId)
            }
            fun post(path: String, body: String = "{}", sessionId: String? = lease): Int {
                val request = connection(path, sessionId).apply { requestMethod = "POST"; doOutput = true }
                return try { request.outputStream.use { it.write(body.toByteArray()) }; request.responseCode } finally { request.disconnect() }
            }
            fun closeError():String {
                val request=connection("/session/close").apply {requestMethod="POST";doOutput=true}
                return try {request.outputStream.use {it.write("{}".toByteArray())};assertEquals(409,request.responseCode);request.errorStream.bufferedReader().use {it.readText()}}
                finally {request.disconnect()}
            }
            fun waitFor(seconds: Long, predicate: () -> Boolean) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
                while (!predicate()) { check(System.nanoTime() < end) { "Timed out waiting for fixture" }; Thread.sleep(50) }
            }
            waitFor(10) {
                try { val health = connection("/health"); try { health.responseCode == 200 } finally { health.disconnect() } }
                catch (_: java.net.ConnectException) { false }
            }
            val prepare = connection("/media/prepare").apply { requestMethod = "POST"; doOutput = true }
            val ticket = try {
                prepare.outputStream.use { it.write("{}".toByteArray()) }
                assertEquals(200, prepare.responseCode)
                val body = prepare.inputStream.use(::readRegistrationBody)
                validatedSessionId(Regex("\"ticket\"\\s*:\\s*\"([0-9a-f]{48})\"")
                    .find(body)?.groupValues?.get(1))
            } finally { prepare.disconnect() }
            assertFalse(File(state, "active-session").exists())
            assertEquals(204, post("/media/cancel", """{"ticket":"$ticket"}"""))
            assertEquals(409, post("/media/start", """{"startup_ticket":"$ticket"}"""))
            assertEquals(204, post("/media/cancel", """{"ticket":"$ticket"}"""))
            assertFalse(File(state, "active-session").exists())
            val readiness=connection("/session/check")
            try { assertEquals(204,readiness.responseCode) } finally { readiness.disconnect() }
            val unavailable=File(dir,"no-desktop-session").apply { createNewFile() }
            val rejectedStream=connection("/stream")
            try {
                assertEquals(503,rejectedStream.responseCode)
                assertTrue(rejectedStream.errorStream.bufferedReader().use {it.readText()}.contains("desktop_no_active_session"))
                assertFalse(File(state,"active-session").exists())
            } finally { rejectedStream.disconnect();unavailable.delete() }
            assertEquals(409, post("/input", "{\"type\":\"text\",\"text\":\"before session\"}"))
            val obsolete = connection("/stream").apply { setRequestProperty("X-Omaremote-Protocol", "1") }
            try { assertEquals(426, obsolete.responseCode) } finally { obsolete.disconnect() }
            val stream = connection("/stream")
            assertEquals(200, stream.responseCode); assertTrue(stream.inputStream.read() >= 0)
            lease = validatedSessionId(stream.getHeaderField("X-Omaremote-Session"))
            assertEquals(400, post("/session/visibility", """{"sequence":"1","background":true}"""))
            assertEquals(409, post("/session/visibility", """{"sequence":2,"background":true}""",
                sessionId = "f".repeat(48)))
            // An immediate visibility update may be lost. The same ordered
            // transition can arrive in an authenticated heartbeat instead.
            assertEquals(204, post("/session/heartbeat", """{"sequence":2,"background":true}"""))
            assertEquals(409, post("/session/visibility", """{"sequence":1,"background":false}"""))
            assertEquals(204, post("/session/visibility", """{"sequence":2,"background":true}"""))
            assertEquals(204, post("/session/visibility", """{"sequence":3,"background":false}"""))
            assertEquals(204, post("/session/heartbeat"))
            ControlTransport().use { persistent ->
                repeat(4) { persistent.post(address, pin, token, lease!!, "/session/heartbeat", "{}") }
                persistent.post(address, pin, token, lease!!, "/input", """{"type":"pointer","x":10,"y":20,"buttons":0}""")
                try {
                    persistent.post(address, pin, token, "f".repeat(48), "/input", """{"type":"tap","x":10,"y":20}""")
                    fail("Stale lease accepted on persistent control transport")
                } catch (error: HostResponseFailure) { assertEquals(409, error.status) }
            }
            assertEquals(204, post("/input", "{\"type\":\"tap\",\"x\":480,\"y\":270}"))
            val legacyDispatcher = File(dir, "legacy-dispatch-only").apply { createNewFile() }
            assertEquals(204, post("/input", "{\"type\":\"tap\",\"x\":480,\"y\":270}"))
            legacyDispatcher.delete()
            val warpRejection = File(dir, "reject-warp").apply { createNewFile() }
            assertEquals(500, post("/input", "{\"type\":\"tap\",\"x\":480,\"y\":270}"))
            warpRejection.delete()
            assertEquals(204, post("/input", "{\"type\":\"key\",\"key\":\"ctrl+c\"}"))
            // All commands run against private fake system tools, never the real desktop.
            ControlTransport().use { shortcutTransport ->
                // Local tools and the dedicated browser RPC are not keyboard chords.
                // Their dispatch is covered by native dock/action acceptance.
                val actions = setOf("open-browser", "clipboard-tools", "move-window")
                (ShortcutCatalog.all.map { it.key }.filterNot { it in actions } + ShortcutCatalog.editing + listOf(
                    checkNotNull(canonicalShortcutChord("Super + Ctrl + Shift + F12")),
                    checkNotNull(canonicalShortcutChord("Ctrl + Left")))).distinct().forEach { chord ->
                    shortcutTransport.post(address, pin, token, lease!!, "/input",
                        """{"type":"key","key":"$chord"}""")
                }
            }

            assertEquals(204, post("/input", "{\"type\":\"text\",\"text\":\"fixture typing — café\"}"))
            assertEquals(204, post("/clipboard", "{\"text\":\"fixture clipboard — safe\"}"))
            val clipboard = connection("/clipboard")
            try { assertEquals("fixture clipboard — safe", clipboard.inputStream.bufferedReader().use { it.readText() }) } finally { clipboard.disconnect() }
            for (invalidClipboard in listOf(ByteArray(65_537) { 65 }, byteArrayOf(0xC3.toByte()))) {
                File(dir, "clipboard").writeBytes(invalidClipboard)
                val invalid = connection("/clipboard")
                try { assertEquals(500, invalid.responseCode) } finally { invalid.disconnect() }
            }
            val events = File(dir, "events.jsonl")
            val beforeRelativeDrag = events.readText().length
            assertEquals(204, post("/input", """{"type":"pointer-buttons","buttons":1}"""))
            assertEquals(204, post("/input", """{"type":"move","dx":17,"dy":-9}"""))
            assertEquals(204, post("/input", """{"type":"move","dx":23,"dy":11}"""))
            assertEquals(204, post("/input", """{"type":"pointer-buttons","buttons":0}"""))
            val relativeDrag = events.readText().substring(beforeRelativeDrag)
            val press = relativeDrag.indexOf("0x40")
            val move = relativeDrag.indexOf("""["mousemove", "--", "17", "-9"]""")
            val release = relativeDrag.indexOf("0x80")
            val nextMove = relativeDrag.indexOf("""["mousemove", "--", "23", "11"]""")
            assertTrue("Relative drag must press, move, and release in order",
                press >= 0 && move > press && nextMove > move && release > nextMove)
            assertFalse("Relative drag must not warp the host cursor", relativeDrag.contains("hyprctl"))
            assertEquals(204, post("/input", """{"type":"pointer","x":10,"y":20,"buttons":1}"""))
            assertEquals(204, post("/input", """{"type":"pointer","x":20,"y":30,"buttons":1}"""))
            assertEquals(204, post("/input", """{"type":"pointer","x":30,"y":40,"buttons":0}"""))
            assertEquals(500, post("/input", """{"type":"pointer","x":30,"y":40,"buttons":8}"""))
            assertEquals(204, post("/input", """{"type":"pointer","x":30,"y":40,"buttons":6}"""))
            assertEquals(204, post("/input", """{"type":"release-buttons"}"""))
            assertEquals(204, post("/input", """{"type":"scroll","amount":1}"""))
            assertEquals(204, post("/input", """{"type":"pointer","x":10,"y":20,"buttons":1}"""))
            val releaseCodes = "[\"click\", \"--next-delay=1\", \"0x80\", \"0x81\", \"0x82\"]"
            val releasesBeforeReplacement = events.readLines().count { it.contains(releaseCodes) }
            val oldLease = lease
            val replacementStream = connection("/stream")
            assertEquals(200, replacementStream.responseCode); assertTrue(replacementStream.inputStream.read() >= 0)
            lease = validatedSessionId(replacementStream.getHeaderField("X-Omaremote-Session"))
            assertNotEquals(oldLease, lease)
            assertEquals(releasesBeforeReplacement + 1, events.readLines().count { it.contains(releaseCodes) })
            assertEquals(409, post("/session/close", sessionId = oldLease))
            assertEquals(409, post("/session/heartbeat", sessionId = oldLease))
            assertEquals(409, post("/input", "{\"type\":\"key\",\"key\":\"enter\"}", oldLease))
            assertEquals(409, post("/session/heartbeat", sessionId = null))
            assertEquals(204, post("/session/heartbeat"))
            assertEquals(204, post("/input", """{"type":"pointer","x":10,"y":20,"buttons":1}"""))
            // Close must wait for active input, then invalidate ownership.
            val heldKey = File(dir, "hold-key").apply { createNewFile() }
            val refuseLock=File(dir,"refuse-lock").apply {createNewFile()}
            val concurrent = Executors.newFixedThreadPool(2)
            try {
                val typing = concurrent.submit<Int> { post("/input", "{\"type\":\"key\",\"key\":\"ctrl+c\"}") }
                waitFor(2) { File(dir, "key-entered").exists() }
                val closing = concurrent.submit<Int> { post("/session/close") }
                Thread.sleep(200)
                assertFalse("Close overtook an active key operation", closing.isDone)
                assertFalse("Lock ran during an active key operation", File(dir, "lock-attempts").exists())
                heldKey.delete()
                assertEquals(204, typing.get(4, TimeUnit.SECONDS))
                assertEquals(500, closing.get(4, TimeUnit.SECONDS)) // deliberate first OS lock failure
            } finally { heldKey.delete(); concurrent.shutdownNow() }
            assertTrue(closeError().contains("session_recovering"))
            refuseLock.delete()
            assertEquals(409, post("/session/heartbeat"))
            assertEquals(409, post("/input", "{\"type\":\"text\",\"text\":\"after close\"}"))
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var received = 0
            while (stream.inputStream.read() != -1) { check(++received < 65536 && System.nanoTime() < end) { "Closed stream kept sending" } }
            stream.disconnect()
            replacementStream.disconnect()
            waitFor(6) { events.exists() && events.readLines().any { it.contains("\"args\": [\"lock\", \"lock\"]") && it.contains("\"status\": 0") } }
            waitFor(6) { !File(state,"active-session").exists() } // Wait for confirmation, not just command acceptance.
            assertTrue(closeError().contains("session_cleanup_complete"))
            val recorded = events.readText()
            assertTrue(recorded.contains("[\"dispatch\", \"movecursor\", \"640\", \"360\"]"))
            assertTrue(recorded.contains("hl.dsp.cursor.move({ x = 640, y = 360 })"))
            assertTrue(recorded.contains("[\"click\", \"--next-delay=1\", \"0xC0\"]"))
            assertEquals(2, events.readLines().count { it.contains("[\"click\", \"--next-delay=1\", \"0xC0\"]") })
            assertTrue(recorded.contains("[\"key\", \"--key-delay=1\", \"29:1\", \"46:1\", \"46:0\", \"29:0\"]"))
            assertTrue(recorded.contains("fixture typing")); assertFalse(recorded.contains("after close"))
            assertTrue(recorded.contains("\"command\": \"wtype\""))
            val typingEvents = events.readLines().filter { it.contains("\"command\": \"wtype\"") }
            assertTrue(typingEvents.all { it.contains("\"args\": [\"-\"]") })
            assertEquals("fixture typing — café", File(dir, "typed-text").readText())
            assertTrue(recorded.contains("[\"click\", \"--next-delay=1\", \"0x41\", \"0x42\"]"))
            assertTrue(recorded.contains("[\"mousemove\", \"--wheel\", \"--\", \"0\", \"1\"]"))
            val lines = events.readLines()
            val firstLock = lines.indexOfFirst { it.contains("\"args\": [\"lock\", \"lock\"]") }
            assertTrue(firstLock > 0)
            assertTrue(lines.take(firstLock).any { it.contains(releaseCodes) })
            // Keep the stream socket open but send no heartbeat. Frame writes
            // must not defeat the real watchdog.
            File(dir,"locked").delete() // This legacy-token input test resumes an already-unlocked fixture desktop.
            val abandoned = connection("/stream")
            assertEquals(200, abandoned.responseCode); assertTrue(abandoned.inputStream.read() >= 0)
            lease = validatedSessionId(abandoned.getHeaderField("X-Omaremote-Session"))
            waitFor(20) { events.readLines().count { it.contains("\"args\": [\"lock\", \"lock\"]") && it.contains("\"status\": 0") } >= 2 }
            waitFor(6) { !File(state,"active-session").exists() }
            abandoned.disconnect()
            assertEquals(409, post("/session/heartbeat"))
            File(dir,"locked").delete()
            val revokedStream = connection("/stream")
            assertEquals(200, revokedStream.responseCode); assertTrue(revokedStream.inputStream.read() >= 0)
            lease = validatedSessionId(revokedStream.getHeaderField("X-Omaremote-Session"))
            val revoke = ProcessBuilder(binary, "--revoke-device", "fixture").apply { environment()["OMAREMOTE_STATE_DIR"] = state.path }.redirectErrorStream(true).start()
            revoke.inputStream.use { it.readBytes() }; assertEquals(0, revoke.waitFor())
            assertEquals(401, post("/session/heartbeat"))
            val revokeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var buffered = 0
            while (revokedStream.inputStream.read() != -1) { check(++buffered < 65536 && System.nanoTime() < revokeDeadline) { "Revoked stream kept sending" } }
            revokedStream.disconnect()
            assertTrue(host.isAlive)
            val marker = File(state, "active-session")
            assertTrue(marker.exists())
            fun recover(timestamp: String = "12345", hint: String = "yes"): Int {
                val child = ProcessBuilder(binary, "--recover-lock").apply {
                    environment()["OMAREMOTE_STATE_DIR"] = state.path
                    environment()["OMAREMOTE_TEST_FIXTURE_DIR"] = dir.path
                    environment()["OMAREMOTE_TEST_SESSION_TIMESTAMP"] = timestamp
                    environment()["OMAREMOTE_TEST_LOCK_HINT"] = hint
                    environment()["PATH"] = bin.path + File.pathSeparator + environment()["PATH"]
                }.redirectErrorStream(true).redirectOutput(File(dir, "recover.log")).start()
                check(child.waitFor(8, TimeUnit.SECONDS)) { "Recovery command stalled" }
                return child.exitValue()
            }
            assertNotEquals(0, recover()) // a live host owns the recovery lock
            host.destroyForcibly(); assertTrue(host.waitFor(5, TimeUnit.SECONDS))
            val beforeRecovery = File(dir, "lock-attempts").readText()
            assertNotEquals(0, recover("99999")) // reused login ID must not be locked
            assertTrue(marker.exists())
            assertEquals(beforeRecovery, File(dir, "lock-attempts").readText())
            assertNotEquals(0, recover(hint = "no")) // request acceptance alone is not confirmation
            assertTrue(marker.exists())
            val mouseReleaseFailure = File(dir, "fail-mouse-release").apply { createNewFile() }
            val locksBeforeReleaseFailure = File(dir, "lock-attempts").readText().toInt()
            assertNotEquals(0, recover())
            assertTrue(marker.exists())
            assertEquals("Already-secure recovery must not re-request a lock when input release fails",
                locksBeforeReleaseFailure, File(dir, "lock-attempts").readText().toInt())
            mouseReleaseFailure.delete()
            assertEquals(0, recover())
            assertFalse(marker.exists())
            val afterRecovery = File(dir, "lock-attempts").readText()
            val releaseCountAfterRecovery = events.readLines().count { it.contains(releaseCodes) }
            assertEquals(0, recover()) // idle service stops do not lock a desktop
            assertEquals(afterRecovery, File(dir, "lock-attempts").readText())
            assertEquals(releaseCountAfterRecovery, events.readLines().count { it.contains(releaseCodes) })
        } finally {
            host?.destroy()
            if (host?.waitFor(3, TimeUnit.SECONDS) == false) { host.destroyForcibly(); host.waitFor(3, TimeUnit.SECONDS) }
            dir.walkBottomUp().forEach { it.delete() }
        }
    }
}
