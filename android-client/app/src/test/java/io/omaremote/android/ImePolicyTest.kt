package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class ImePolicyTest {
    @Test fun utf16DeletionDoesNotSendTwoBackspacesForAnEmoji() {
        val history = ImeHistory()
        history.committed("a😀")
        assertEquals(listOf("backspace"), history.deletion(2, 0, false))
        assertEquals(listOf("backspace"), history.deletion(1, 0, false))
        history.committed("😀")
        assertEquals(listOf("backspace"), history.deletion(1, 0, true))
    }
    @Test fun deletionIsBoundedAndContextResetDoesNotInventText() {
        val history = ImeHistory()
        assertNull(history.deletion(-1, 0, false))
        assertNull(history.deletion(65, 0, false))
        assertNull(history.deletion(64, 1, true))
        assertEquals(listOf("backspace", "delete"), history.deletion(1, 1, false))
        history.committed("a😀"); history.reset()
        assertEquals(listOf("backspace", "backspace"), history.deletion(2, 0, false))
        history.committed("😀".repeat(300))
        assertEquals(List(32) { "backspace" }, history.deletion(64, 0, false))
    }
}
