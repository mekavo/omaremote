package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class BackupArchiveTest {
    @Test fun exportLimitReportsOversizedUtf8FieldAndCombinedLibrary() {
        val host = ServerProfile("host", "é".repeat(32_768), "192.0.2.1", "")
        BackupArchive.validateExportSize(listOf(host), emptyList())
        val fieldFailure = runCatching {
            BackupArchive.validateExportSize(listOf(host.copy(name = host.name + "a")), emptyList())
        }.exceptionOrNull()
        assertEquals("Host 1 name is too long for a backup.", fieldFailure?.message)
        val libraryFailure = runCatching {
            BackupArchive.validateExportSize(List(32) { host.copy(id = "host-$it") }, emptyList())
        }.exceptionOrNull()
        assertEquals("The connection library is too large for a backup.", libraryFailure?.message)
    }

    @Test fun importsPriorVersionTwoAndThreeWithoutInventingLinuxPasswords() {
        for(version in listOf(2,3)) {
            val header="OMAREMOTE-BACKUP-$version\n".toByteArray()
            val plain=java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(plain).use { out ->
                fun field(value:String){val b=value.toByteArray();out.writeInt(b.size);out.write(b)}
                out.writeInt(1);field("old-login");field("Old device access");field("a".repeat(48))
                out.writeInt(1);field("old-host");field("Old laptop");field("10.0.0.1:47991");field("old-login");out.writeBoolean(false);field("")
                if(version==3)field("ab".repeat(32))
            }
            val salt=ByteArray(16){1};val iv=ByteArray(12){2}
            val spec=javax.crypto.spec.PBEKeySpec(password.toCharArray(),salt,210_000,256)
            val key=javax.crypto.spec.SecretKeySpec(javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded,"AES")
            spec.clearPassword()
            val cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,key,javax.crypto.spec.GCMParameterSpec(128,iv));cipher.updateAAD(header)
            val restored=BackupArchive.decode(header+salt+iv+cipher.doFinal(plain.toByteArray()),password)
            assertFalse(restored.second.single().isLinuxLogin)
            assertEquals("",restored.first.single().deviceToken)
            assertEquals(if(version==3)"ab".repeat(32) else "",restored.first.single().fingerprint)
        }
    }
    private val credentials = listOf(CredentialProfile("credential", "Home\t日本語\ncredentials", "quoted\"secret\\with\ttabs\n"))
    private val servers = listOf(ServerProfile("server", "Laptop\tname\n", "100.64.0.1:47991", "credential", true, "Home\nLab", "ab".repeat(32)))
    private val password = "test-password-only"
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected backup rejection") } catch (_: Exception) { }
    }
    @Test fun roundTripPreservesEveryFieldIncludingDelimiters() {
        val bytes = BackupArchive.encode(servers, credentials, password)
        assertTrue(BackupArchive.supports(bytes))
        assertEquals(servers to credentials, BackupArchive.decode(bytes, password))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(credentials.first().secret))
    }
    @Test fun randomizedEncryptionRejectsWrongPasswordTamperAndTruncation() {
        val bytes = BackupArchive.encode(servers, credentials, password)
        assertFalse(bytes.contentEquals(BackupArchive.encode(servers, credentials, password)))
        rejects { BackupArchive.decode(bytes, "wrong-password") }
        val tampered = bytes.clone(); tampered[tampered.lastIndex] = (tampered.last().toInt() xor 1).toByte()
        rejects { BackupArchive.decode(tampered, password) }
        rejects { BackupArchive.decode(bytes.copyOf(bytes.size - 1), password) }
    }
    @Test fun rejectsDuplicateIdsDanglingReferencesAndOversizedFields() {
        rejects { BackupArchive.encode(servers + servers, credentials, password) }
        rejects { BackupArchive.encode(servers, emptyList(), password) }
        rejects { BackupArchive.encode(servers, credentials.map { it.copy(secret = "a".repeat(65537)) }, password) }
        rejects { readBoundedBackup(ByteArray(MAX_BACKUP_BYTES + 1).inputStream()) }
    }
    @Test fun inputRejectsZeroProgressAndHonorsCancellationBetweenChunks() {
        rejects { readBoundedBackup(object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = 0
        }) }
        var checks = 0
        try {
            readBoundedBackup(ByteArray(20_000).inputStream()) {
                if (++checks == 2) throw java.util.concurrent.CancellationException("Synthetic cancellation")
            }
            fail("Read ignored cancellation")
        } catch (_: java.util.concurrent.CancellationException) { assertEquals(2, checks) }
    }
}
