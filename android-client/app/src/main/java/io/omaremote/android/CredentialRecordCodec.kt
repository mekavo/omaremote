package io.omaremote.android

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Encoding inside the Keystore AES-GCM envelope, never a storage format on its own.
 * Binding ID and login kind prevents a damaged username from becoming device access.
 */
internal object CredentialRecordCodec {
    fun encode(value: CredentialProfile): ByteArray {
        require(value.id.isNotBlank() && value.name.isNotBlank() && value.secret.isNotEmpty())
        if (value.isLinuxLogin) require(validLinuxLogin(value.username, value.secret))
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.writeInt(1)
            data.writeBoolean(value.isLinuxLogin)
            for (field in listOf(value.id, value.name, value.username, value.secret)) {
                val bytes = field.toByteArray(Charsets.UTF_8)
                try {
                    require(bytes.size <= 65536)
                    data.writeInt(bytes.size); data.write(bytes)
                } finally { bytes.fill(0) }
            }
        }
        return output.toByteArray()
    }

    fun decode(bytes: ByteArray, expectedId: String): CredentialProfile {
        require(bytes.size in 21..(4 * 65536 + 21))
        val input = DataInputStream(bytes.inputStream())
        require(input.readInt() == 1)
        val linuxLogin = input.readBoolean()
        fun field(): String {
            val count = input.readInt()
            require(count in 0..65536 && count <= input.available())
            val value = ByteArray(count)
            try {
                input.readFully(value)
                return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value)).toString()
            } finally { value.fill(0) }
        }
        val id = field(); val name = field(); val username = field(); val secret = field()
        require(input.available() == 0 && id == expectedId && id.isNotBlank() && name.isNotBlank() && secret.isNotEmpty())
        require(linuxLogin == username.isNotEmpty())
        if (linuxLogin) require(validLinuxLogin(username, secret))
        return CredentialProfile(id, name, secret, username)
    }
}
