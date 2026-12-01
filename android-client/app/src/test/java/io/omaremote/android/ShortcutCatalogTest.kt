package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class ShortcutCatalogTest {
    @Test fun everyActionHasOneDefinition() {
        val keys=ShortcutCatalog.all.map {it.key}
        assertEquals(keys.size,keys.distinct().size)
        assertTrue(ShortcutCatalog.all.all {it.label.isNotBlank() && it.keys.isNotBlank()})
    }
    @Test fun dockKeepsOnlyEssentialActions() {
        assertEquals(listOf("meta+space","meta+enter","open-browser","meta+l","meta+ctrl+shift+space","meta+w","clipboard-tools"),ShortcutCatalog.essentials.map {it.key})
        assertTrue(ShortcutCatalog.all.none {it.key in setOf("meta+f","meta+alt+f","meta+t","meta+j","meta+tab","meta+shift+tab")})
    }
    @Test fun browserUsesHostActionWithoutKeyboardChordOrUrl() {
        val browser = ShortcutCatalog.essentials.single { it.label == "Browser" }
        assertEquals("open-browser", browser.key)
        assertFalse(ShortcutCatalog.opensKeyboard(browser.key))
        assertFalse(ShortcutCatalog.all.any { it.key == "meta+shift+enter" })
    }
    @Test fun numberedDesktopsUseCorrectZeroForTen() {
        assertEquals((1..9).map {"meta+$it"}+"meta+0",ShortcutCatalog.desktops.map {it.key})
    }
    @Test fun searchableMenusOpenKeyboardOnlyAfterDelivery() {
        listOf("meta+space","meta+alt+space","meta+k").forEach {assertTrue(ShortcutCatalog.opensKeyboard(it))}
        listOf("meta+ctrl+shift+space","meta+w","meta+l","meta+enter","meta+shift+enter","ctrl+c","unknown").forEach {assertFalse(ShortcutCatalog.opensKeyboard(it))}
    }
    @Test fun arrowKeysAreUnmodifiedDistinctAndNeverOpenKeyboard() {
        assertEquals(listOf("left","up","down","right","enter"),ShortcutCatalog.navigationKeys.map {it.key})
        for(arrow in ShortcutCatalog.navigationKeys) {
            assertNotNull(arrow.icon)
            assertFalse(arrow.desktop)
            assertFalse(ShortcutCatalog.opensKeyboard(arrow.key))
            assertEquals(1,ShortcutCatalog.all.count {it.key==arrow.key})
            assertTrue(arrow.description.startsWith("Send "))
        }
        assertTrue(ShortcutCatalog.groups.flatMap {it.shortcuts}.any {it.key=="meta+left"})
    }
}
