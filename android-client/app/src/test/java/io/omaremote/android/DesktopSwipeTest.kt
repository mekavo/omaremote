package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class DesktopSwipeTest {
    @Test fun leftAndRightMapToMonitorAwareOmarchyBindings() {
        assertEquals(DesktopSwipeDirection.Next, desktopSwipeDirection(List(3){-80f},List(3){5f},48f))
        assertEquals("meta+tab",DesktopSwipeDirection.Next.chord)
        assertEquals(DesktopSwipeDirection.Previous, desktopSwipeDirection(List(3){80f},List(3){-5f},48f))
        assertEquals("meta+shift+tab",DesktopSwipeDirection.Previous.chord)
    }
    @Test fun tapShortOrVerticalGesturesAreNotSwipes() {
        assertNull(desktopSwipeDirection(List(3){0f},List(3){0f},48f))
        assertNull(desktopSwipeDirection(List(3){47f},List(3){0f},48f))
        assertNull(desktopSwipeDirection(List(3){60f},List(3){60f},48f))
    }
    @Test fun opposingVerticalMotionOrRestingThirdFingerCannotSwitchDesktop() {
        assertNull(desktopSwipeDirection(List(3){-80f},listOf(120f,-120f,0f),48f))
        assertNull(desktopSwipeDirection(listOf(-100f,-100f,-1f),List(3){0f},48f))
    }
    @Test fun requireThreeConsistentFingersAndValidCoordinates() {
        assertNull(desktopSwipeDirection(listOf(-200f,-200f,20f),List(3){0f},48f))
        assertNull(desktopSwipeDirection(List(2){80f},List(2){0f},48f))
        assertNull(desktopSwipeDirection(listOf(Float.NaN,80f,80f),List(3){0f},48f))
    }
}
