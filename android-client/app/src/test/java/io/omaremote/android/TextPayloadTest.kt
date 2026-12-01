package io.omaremote.android

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class TextPayloadTest {
    @Test fun remoteTextUsesUtf8ByteLimitAndRejectsControlCharacters() {
        assertTrue(validRemoteText("café Ω\n\r\t"))
        assertTrue(validRemoteText("a".repeat(4096)))
        assertFalse(validRemoteText("a".repeat(4097)))
        assertTrue(validRemoteText("Ω".repeat(2048)))
        assertFalse(validRemoteText("Ω".repeat(2049)))
        for (value in listOf("a\u0000b", "\u001b", "\u007f", "\u0085", "\uD800", "\uDC00")) assertFalse(validRemoteText(value))
    }
    @Test fun acceptsUtf8AndEmptyButRejectsBinaryAndOversize() {
        assertEquals("café Ω", readClipboardText(ByteArrayInputStream("café Ω".toByteArray())))
        assertEquals("", readClipboardText(ByteArrayInputStream(byteArrayOf())))
        assertEquals(65536, readClipboardText(ByteArrayInputStream(ByteArray(65536) { 65 })).length)
        for (bytes in listOf(byteArrayOf(0xC3.toByte()), ByteArray(65537))) {
            try { readClipboardText(ByteArrayInputStream(bytes)); fail("Accepted invalid clipboard response") }
            catch (_: IOException) { }
        }
    }
}
