package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class CredentialRecordCodecTest {
    @Test fun recordPreservesLoginKindAndWhitespaceWithoutReinterpretingPasswordsAsTokens() {
        val credential = CredentialProfile("id", "Private profile", "a".repeat(48), "private_user")
        val bytes = CredentialRecordCodec.encode(credential)
        try {
            assertEquals(credential, CredentialRecordCodec.decode(bytes, "id"))
            val renamed = credential.copy(secret = "  Unicode 密碼  ")
            assertEquals(renamed, CredentialRecordCodec.decode(CredentialRecordCodec.encode(renamed), "id"))
            for (secret in listOf(credential.name, credential.username, credential.secret)) assertFalse(credential.toString().contains(secret))
        } finally { bytes.fill(0) }
    }
    @Test fun movedTruncatedAndMismatchedRecordsFailClosed() {
        val bytes = CredentialRecordCodec.encode(CredentialProfile("id", "Name", "password", "private_user"))
        fun rejected(data: ByteArray, id: String = "id") {
            try { CredentialRecordCodec.decode(data, id); fail("Invalid encrypted record payload accepted") }
            catch (_: IllegalArgumentException) { }
            catch (_: java.io.EOFException) { }
        }
        rejected(bytes, "another-profile")
        rejected(bytes.copyOf(bytes.size - 1))
        rejected(bytes + byteArrayOf(0))
        rejected(bytes.copyOf().also { it[4] = 0 }) // removing Linux classification must not create a device-token profile
        bytes.fill(0)
    }
}
