package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class MoveWindowPickerTest {
    @Test fun allTenDestinationsUseTheOmarchyFollowBinding() {
        assertEquals((1..9).map { "meta+shift+$it" } + "meta+shift+0",
            (1..10).map { workspaceMoveChord(it, true) })
    }
    @Test fun silentMoveAddsAltAndNeverChangesTheNumberMapping() {
        assertEquals((1..9).map { "meta+shift+alt+$it" } + "meta+shift+alt+0",
            (1..10).map { workspaceMoveChord(it, false) })
    }
    @Test fun rejectInvalidDestinations() {
        for (workspace in listOf(-1,0,11,Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {workspaceMoveChord(workspace,true)}
        }
    }
    @Test fun pickerIsALocalActionAndDoesNotRequestKeyboard() {
        assertEquals("move-window",ShortcutCatalog.workspaceActions.first().key)
        assertEquals(11,ShortcutCatalog.workspaceActions.size)
        assertFalse(ShortcutCatalog.opensKeyboard("move-window"))
        assertTrue((1..10).all { !ShortcutCatalog.opensKeyboard(workspaceMoveChord(it,true)) })
    }
}
