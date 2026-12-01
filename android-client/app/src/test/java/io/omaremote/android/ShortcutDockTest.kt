package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class ShortcutDockTest {
    @Test fun narrowWindowsRetainARealEssentialActionsViewport() {
        for(single in listOf(false,true)) {
            val width=dockActionRowWidth(208f,single)
            val fixed=(if(single)6 else 4)*52f
            assertTrue(width-fixed>=96f)
            assertEquals(600f,dockActionRowWidth(600f,single))
        }
    }

    @Test fun desktopButtonsFillWideRowWithoutUnusedSpace() {
        val width=dockButtonWidth(960f,10,48f)
        assertEquals(960f,width*10+4*9,.01f)
    }
    @Test fun narrowRowsKeepTouchTargetsAndScroll() {
        assertEquals(48f,dockButtonWidth(360f,10,48f))
        assertEquals(84f,dockButtonWidth(180f,5,84f))
    }

    @Test fun portraitUsesTwoCompactRows() { assertFalse(dockUsesSingleRow(360f,720f)) }
    @Test fun landscapeAndWideWindowsUseOneRow() {
        assertTrue(dockUsesSingleRow(720f,360f))
        assertTrue(dockUsesSingleRow(1200f,800f))
    }
    @Test fun KeyboardSpaceUsesOneRowEvenOnNarrowWindows() {
        assertTrue(dockUsesSingleRow(360f,150f))
    }
    @Test fun fiveNavigationButtonsFillCompactSpaceWithFullTouchTargets() {
        val width=dockButtonWidth(296f,5,48f)
        assertTrue(width>=48f)
        assertEquals(296f,width*5+4*4,.01f)
    }
}
