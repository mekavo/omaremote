package io.omaremote.android

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.ProtocolException

/** Bounded framing for our host protocol; image decoding is the caller's job. */
internal class DesktopFrameReader(input: InputStream) {
    private val input = if (input is BufferedInputStream) input else BufferedInputStream(input)

    fun readFrame(): ByteArray {
        if (line() != "--omaremote-frame") throw ProtocolException("Invalid desktop frame boundary")
        var length: Int? = null
        var contentType: String? = null
        var headerBytes = 0
        var count = 0
        while (true) {
            val header = line()
            headerBytes += header.length + 2
            if (headerBytes > 16_384 || ++count > 32) throw ProtocolException("Desktop frame headers too large")
            if (header.isEmpty()) break
            val separator = header.indexOf(':')
            if (separator < 1) throw ProtocolException("Invalid desktop frame header")
            val value = header.substring(separator + 1).trim()
            when (header.substring(0, separator).lowercase()) {
                "content-length" -> {
                    if (length != null) throw ProtocolException("Duplicate frame length")
                    length = value.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
                        ?.takeIf { it in 1..16_777_216 } ?: throw ProtocolException("Invalid desktop frame size")
                }
                "content-type" -> {
                    if (contentType != null) throw ProtocolException("Duplicate frame type")
                    contentType = value.lowercase()
                }
            }
        }
        if (contentType !in listOf("image/jpeg", "image/png")) throw ProtocolException("Unsupported desktop frame type")
        val bytes = ByteArray(length ?: throw ProtocolException("Missing desktop frame length"))
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) throw EOFException("Desktop frame ended")
            if (read == 0) throw ProtocolException("Desktop frame made no progress")
            offset += read
        }
        for (expected in intArrayOf(13, 10)) {
            val actual = input.read()
            if (actual < 0) throw EOFException("Desktop frame terminator ended")
            if (actual != expected) throw ProtocolException("Invalid desktop frame terminator")
        }
        return bytes
    }

    private fun line(): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) throw EOFException("Desktop frame header ended")
            if (next == 10) {
                val result = bytes.toByteArray()
                if (result.isEmpty() || result.last() != 13.toByte()) throw ProtocolException("Invalid desktop frame line ending")
                return result.copyOf(result.size - 1).toString(Charsets.US_ASCII)
            }
            if (next > 127 || bytes.size() >= 8192) throw ProtocolException("Invalid desktop frame header")
            bytes.write(next)
        }
    }
}
