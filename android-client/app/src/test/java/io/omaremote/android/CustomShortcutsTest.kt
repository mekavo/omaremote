package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class CustomShortcutsTest {
    @Test fun freshInstallGetsEditableKeybindingsDefault() {
        val defaults=initialCustomShortcuts(null)
        assertEquals(listOf(CustomShortcut("default-keybindings-v1","Keybindings","meta+k")),defaults)
        assertNull(customShortcutError(defaults.single().name,defaults.single().chord,emptyList(),null))
    }
    @Test fun savedEmptyAndExistingListsAreNeverReplaced() {
        assertTrue(initialCustomShortcuts(emptyList()).isEmpty())
        val existing=listOf(CustomShortcut("mine","Mine","ctrl+a"))
        assertEquals(existing,initialCustomShortcuts(existing))
    }

    @Test fun aliasesAndModifierOrderNormalizeToHostVocabulary() {
        assertEquals("meta+ctrl+shift+space", canonicalShortcutChord(" Shift + SUPER + Control + Space "))
        assertEquals("escape", canonicalShortcutChord("Esc"))
        assertEquals("meta+enter", canonicalShortcutChord("Win + Return"))
        assertEquals("ctrl+f12", canonicalShortcutChord("CTRL + F12"))
    }
    @Test fun unsupportedAndMalformedChordsAreRejected() {
        listOf("", "meta+", "ctrl+ctrl+a", "super+meta+a", "29:1", "ctrl+shell", "a+b", "ctrl+f13", "meta+ctrl+alt+shift+ctrl+a", "exec rm -rf").forEach {
            assertNull(it, canonicalShortcutChord(it))
        }
    }
    @Test fun duplicateNamesAndChordsAreRejectedButEditingSelfWorks() {
        val saved=listOf(CustomShortcut("one","Activity","meta+ctrl+t"))
        assertNotNull(customShortcutError("activity","ctrl+x",saved,null))
        assertNotNull(customShortcutError("Other","CTRL + SUPER + T",saved,null))
        assertNull(customShortcutError("Activity","Super + Ctrl + T",saved,"one"))
    }
    @Test fun namesAndListAreBoundedWithoutBlockingEdits() {
        assertNotNull(customShortcutError(" ","enter",emptyList(),null))
        assertNotNull(customShortcutError("a\nb","enter",emptyList(),null))
        val saved=(1..12).map {CustomShortcut("$it","Shortcut $it","f$it")}
        assertNotNull(customShortcutError("New","enter",saved,null))
        assertNull(customShortcutError("Edited","enter",saved,"1"))
    }
}
