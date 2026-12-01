package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class HardwareKeyboardTest {
    @Test fun printableUnicodeUsesTextWhileModifiersUseCompleteChords() {
        assertEquals(RemoteKeyAction.Text("A"), remoteKeyAction("A", 65, false, false, true, false))
        assertEquals(RemoteKeyAction.Text("🙂"), remoteKeyAction("UNKNOWN", 0x1F642, false, false, false, false))
        assertEquals(RemoteKeyAction.Chord("ctrl+shift+z"), remoteKeyAction("Z", 90, true, false, true, false))
        assertEquals(RemoteKeyAction.Chord("alt+left"), remoteKeyAction("DPAD_LEFT", 0, false, true, false, false))
        assertEquals(RemoteKeyAction.Text("€"), remoteKeyAction("E", 0x20AC, true, true, false, false, altGr = true))
    }
    @Test fun navigationAndEditingKeysDoNotBecomeControlText() {
        assertEquals(RemoteKeyAction.Chord("enter"), remoteKeyAction("ENTER", 10, false, false, false, false))
        assertEquals(RemoteKeyAction.Chord("backspace"), remoteKeyAction("DEL", 0, false, false, false, false))
        assertEquals(RemoteKeyAction.Chord("shift+tab"), remoteKeyAction("TAB", 9, false, false, true, false))
        assertEquals(RemoteKeyAction.Chord("f12"), remoteKeyAction("F12", 0, false, false, false, false))
        assertNull(remoteKeyAction("POWER", 0, false, false, false, false))
        assertNull(remoteKeyAction("UNKNOWN", 0xD800, false, false, false, false))
    }
}
