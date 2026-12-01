package io.omaremote.android

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal const val MAX_BACKUP_BYTES = 2 * 1024 * 1024

internal fun readBoundedBackup(input: InputStream, checkCancelled: () -> Unit = {}): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        checkCancelled()
        val count = input.read(buffer)
        if (count < 0) break
        require(count > 0 && output.size() + count <= MAX_BACKUP_BYTES) { "Backup is invalid or too large" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal class BackupSizeException(message: String) : IllegalArgumentException(message)

internal object BackupArchive {
    private const val MAX_FIELD_BYTES = 65_536
    private const val MAX_PLAINTEXT_BYTES = MAX_BACKUP_BYTES - 128
    private val marker = "OMAREMOTE-BACKUP-4\n".toByteArray(Charsets.UTF_8)
    private val version3 = "OMAREMOTE-BACKUP-3\n".toByteArray(Charsets.UTF_8)
    private val version2 = "OMAREMOTE-BACKUP-2\n".toByteArray(Charsets.UTF_8)
    fun supports(bytes: ByteArray) = bytes.size >= marker.size && listOf(marker,version3,version2).any { bytes.copyOfRange(0,marker.size).contentEquals(it) }

    private fun key(password: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, 210_000, 256)
        return try { SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES") }
        finally { spec.clearPassword() }
    }
    private fun DataOutputStream.field(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FIELD_BYTES)
        require(size() + 4 + bytes.size <= MAX_PLAINTEXT_BYTES)
        writeInt(bytes.size); write(bytes)
    }
    private fun DataInputStream.field(): String {
        val size = readInt()
        require(size in 0..MAX_FIELD_BYTES && size <= available())
        val bytes = ByteArray(size); readFully(bytes)
        return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }
    fun validate(servers: List<ServerProfile>, credentials: List<CredentialProfile>) {
        require(servers.size <= 1000 && credentials.size <= 1000)
        require(servers.map { it.id }.toSet().size == servers.size)
        require(credentials.map { it.id }.toSet().size == credentials.size)
        require(credentials.all { it.id.isNotBlank() && it.name.isNotBlank() && it.secret.isNotEmpty() })
        credentials.filter { it.isLinuxLogin }.forEach { require(validLinuxLogin(it.username,it.secret)) }
        val ids = credentials.map { it.id }.toSet()
        require(servers.all { it.id.isNotBlank() && it.name.isNotBlank() && it.address.isNotBlank() && (it.credentialId.isEmpty() || it.credentialId in ids) })
        require(servers.all { it.deviceToken.isEmpty() || validDeviceToken(it.deviceToken) })
        servers.filter { it.fingerprint.isNotEmpty() }.forEach { normalizedFingerprint(it.fingerprint) }
    }
    fun validateExportSize(servers: List<ServerProfile>, credentials: List<CredentialProfile>) {
        // Two record counts, one favorite flag per host, and length-prefixed UTF-8 fields.
        var size = 8 + servers.size
        fun field(label: String, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_FIELD_BYTES) throw BackupSizeException("$label is too long for a backup.")
            size += 4 + bytes
            if (size > MAX_PLAINTEXT_BYTES) throw BackupSizeException("The connection library is too large for a backup.")
        }
        credentials.forEachIndexed { index, profile ->
            val label = "Credential ${index + 1}"
            field("$label ID", profile.id)
            field("$label name", profile.name)
            field("$label secret", profile.secret)
            field("$label username", profile.username)
        }
        servers.forEachIndexed { index, profile ->
            val label = "Host ${index + 1}"
            field("$label ID", profile.id)
            field("$label name", profile.name)
            field("$label address", profile.address)
            field("$label credential ID", profile.credentialId)
            field("$label group", profile.group)
            field("$label fingerprint", profile.fingerprint)
            field("$label device token", profile.deviceToken)
        }
    }
    fun encode(servers: List<ServerProfile>, credentials: List<CredentialProfile>, password: String): ByteArray {
        require(password.length >= 8)
        validate(servers, credentials)
        validateExportSize(servers, credentials)
        val plain = ByteArrayOutputStream()
        DataOutputStream(plain).use { out ->
            out.writeInt(credentials.size)
            credentials.forEach { out.field(it.id); out.field(it.name); out.field(it.secret);out.field(it.username) }
            out.writeInt(servers.size)
            servers.forEach { out.field(it.id); out.field(it.name); out.field(it.address); out.field(it.credentialId); out.writeBoolean(it.favorite); out.field(it.group); out.field(it.fingerprint);out.field(it.deviceToken) }
        }
        require(plain.size() <= MAX_PLAINTEXT_BYTES)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(marker)
        return marker + salt + iv + cipher.doFinal(plain.toByteArray())
    }
    fun decode(bytes: ByteArray, password: String): Pair<List<ServerProfile>, List<CredentialProfile>> {
        require(bytes.size in (marker.size + 44)..MAX_BACKUP_BYTES && supports(bytes))
        val header = bytes.copyOfRange(0, marker.size)
        val salt = bytes.copyOfRange(marker.size, marker.size + 16)
        val iv = bytes.copyOfRange(marker.size + 16, marker.size + 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt), GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        val input = DataInputStream(cipher.doFinal(bytes.copyOfRange(marker.size + 28, bytes.size)).inputStream())
        fun count() = input.readInt().also { require(it in 0..1000) }
        val current=header.contentEquals(marker)
        val credentials = List(count()) { CredentialProfile(input.field(), input.field(), input.field(),if(current)input.field() else "") }
        val servers = List(count()) { ServerProfile(input.field(), input.field(), input.field(), input.field(), input.readBoolean(), input.field(), if (!header.contentEquals(version2)) input.field() else "",if(current)input.field() else "") }
        require(input.available() == 0)
        validate(servers, credentials)
        return servers to credentials
    }
}
