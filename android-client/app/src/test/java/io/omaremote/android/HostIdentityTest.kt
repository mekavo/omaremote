package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test
import java.security.cert.CertificateException

class HostIdentityTest {
    @Test fun credentialsAndPathsCannotBeSmuggledIntoHostAuthority() {
        for (host in listOf("user:password@host.invalid:47991", "host.invalid/path", "host.invalid?password=value", "host.invalid#secret", "host.invalid\r\nAuthorization:value", "host.invalid:0", "host.invalid:65536")) {
            try { validatedHostAuthority(host); fail("Invalid authority accepted") } catch (_: IllegalArgumentException) { }
        }
        assertEquals("[::1]:47991", validatedHostAuthority("[::1]:47991"))
        assertEquals("laptop.tailnet.ts.net:47991", validatedHostAuthority("laptop.tailnet.ts.net:47991"))
    }
    @Test fun acceptsOnlyTheIndependentlyVerifiedCertificate() {
        val directory = java.nio.file.Files.createTempDirectory("omaremote-pin-test").toFile()
        val certFile = java.io.File(directory, "cert.pem")
        val keyFile = java.io.File(directory, "key.pem")
        try {
            val process = ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "1", "-subj", "/CN=localhost", "-keyout", keyFile.path, "-out", certFile.path).redirectErrorStream(true).start()
            process.inputStream.use { it.readBytes() }
            assertEquals(0, process.waitFor())
            val cert = certFile.inputStream().use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it) as java.security.cert.X509Certificate }
            val pin = certificateFingerprint(cert.encoded)
            PinnedHostTrust(pin).checkServerTrusted(arrayOf(cert), "EC")
            val wrongPin = (if (pin.first() == 'a') "b" else "a") + pin.drop(1)
            try { PinnedHostTrust(wrongPin).checkServerTrusted(arrayOf(cert), "EC"); fail("Wrong certificate pin accepted") } catch (_: CertificateException) { }
        } finally { certFile.delete(); keyFile.delete(); directory.delete() }
    }
    @Test fun canonicalizesFingerprintButRejectsPartialIdentity() {
        val pin = "AB:".repeat(31) + "AB"
        assertEquals("ab".repeat(32), normalizedFingerprint(pin))
        for (invalid in listOf("", "ab".repeat(31), "zz".repeat(32))) {
            try { normalizedFingerprint(invalid); fail("Invalid identity accepted") } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun computesSha256OfCertificateBytes() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", certificateFingerprint("abc".toByteArray()))
        assertNotEquals(certificateFingerprint("abc".toByteArray()), certificateFingerprint("abd".toByteArray()))
    }
    @Test fun rejectsMissingServerCertificate() {
        val trust = PinnedHostTrust("ab".repeat(32))
        try { trust.checkServerTrusted(emptyArray(), "EC"); fail("Missing certificate accepted") } catch (_: CertificateException) { }
    }
    @Test fun savedEndpointsAcceptBareIpv6AndShareDnsCleanupIdentity() {
        assertEquals("[fd00::1234]:47991", validatedHostAuthority(normalizeAddress("fd00::1234")))
        assertEquals("[fd00::1234]:47991", normalizeAddress("[fd00::1234]:47991"))
        assertEquals("192.0.2.4:47991", normalizeAddress("192.0.2.4"))
        assertEquals(normalizeAddress("Laptop.example"), normalizeAddress("laptop.example:47991"))
    }
}
