package io.omaremote.android

import java.net.ProtocolException

internal fun validatedSessionId(value: String?): String {
    val id = value?.trim()
    if (id == null || id.length != 48 || id.any { it !in "0123456789abcdef" })
        throw ProtocolException("Host did not provide a compatible session identity")
    return id
}
