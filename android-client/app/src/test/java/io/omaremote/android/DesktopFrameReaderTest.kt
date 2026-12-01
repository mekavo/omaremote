package io.omaremote.android

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ProtocolException
import org.junit.Assert.*
import org.junit.Test

class DesktopFrameReaderTest {
    private fun frame(body: String, headers: String = "Content-Type: image/jpeg\r\nContent-Length: ${body.length}\r\n") =
        "--omaremote-frame\r\n${headers}\r\n$body\r\n".toByteArray()

    @Test fun fragmentedConsecutiveFramesPreservePayloadAndBoundaries() {
        val input = object : ByteArrayInputStream(frame("first") + frame("second")) {
            override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(length, 1))
        }
        val reader = DesktopFrameReader(input)
        assertArrayEquals("first".toByteArray(), reader.readFrame())
        assertArrayEquals("second".toByteArray(), reader.readFrame())
    }

    @Test fun distinguishesTruncatedTerminatorsFromInvalidBytes() {
        for (missing in 1..2) {
            val truncated = frame("body").dropLast(missing).toByteArray()
            val result = runCatching { DesktopFrameReader(ByteArrayInputStream(truncated)).readFrame() }
            assertTrue(result.exceptionOrNull() is EOFException)
        }
        val invalid = frame("body").apply { this[lastIndex] = 0 }
        val result = runCatching { DesktopFrameReader(ByteArrayInputStream(invalid)).readFrame() }
        assertTrue(result.exceptionOrNull() is ProtocolException)
    }

    @Test fun rejectsAmbiguousOversizedAndTruncatedFrames() {
        val malformed = listOf(
            frame("body", "Content-Type: image/jpeg\r\nContent-Length: 4\r\nContent-Length: 4\r\n"),
            frame("", "Content-Type: image/jpeg\r\nContent-Length: 16777217\r\n"),
            frame("", "Content-Type: image/jpeg\r\nContent-Length: -1\r\n"),
            frame("", "Content-Type: text/html\r\nContent-Length: 4\r\n"),
            frame("body").dropLast(3).toByteArray(),
            ("--omaremote-frame\r\n" + "X".repeat(8193)).toByteArray(),
            frame("body", "X: y\r\n".repeat(33) + "Content-Type: image/jpeg\r\nContent-Length: 4\r\n"),
            frame("body").toString(Charsets.US_ASCII).replace("\r\n", "\n").toByteArray(),
        )
        for (bytes in malformed) {
            try { DesktopFrameReader(ByteArrayInputStream(bytes)).readFrame(); fail("Accepted malformed stream") }
            catch (_: IOException) { }
        }
    }
}
