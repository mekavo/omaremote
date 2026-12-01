package io.omaremote.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoomTransformTest {
    private val viewport = IntSize(1000, 800)

    @Test fun pinchKeepsFocusPointStable() {
        val focus = Offset(240f, 310f)
        val zoom = ZoomTransform().pinch(2f, focus, viewport)
        val remote = zoom.inverse(focus, viewport)
        assertEquals(focus.x, remote.x * zoom.scale + viewport.width / 2f * (1f - zoom.scale) + zoom.translation.x, .01f)
        assertEquals(2f, zoom.scale, .001f)
    }

    @Test fun translationIsClampedToViewport() {
        val zoom = ZoomTransform(4f, Offset(100000f, -100000f)).clamped(viewport)
        assertTrue(zoom.translation.x <= viewport.width * 1.5f)
        assertTrue(zoom.translation.y >= -viewport.height * 1.5f)
    }

    @Test fun inverseMappingRoundTripsTransformedPoint() {
        val zoom = ZoomTransform(2.5f, Offset(80f, -60f)).clamped(viewport)
        val source = Offset(380f, 260f)
        val center = Offset(500f, 400f)
        val screen = center + (source - center) * zoom.scale + zoom.translation
        val result = zoom.inverse(screen, viewport)
        assertEquals(source.x, result.x, .01f)
        assertEquals(source.y, result.y, .01f)
    }

    @Test fun invalidPinchDoesNotCorruptState() {
        val zoom = ZoomTransform(2f, Offset(10f, 20f))
        assertEquals(zoom, zoom.pinch(Float.NaN, Offset(1f, 1f), viewport))
        assertEquals(zoom, zoom.pinch(0f, Offset(1f, 1f), viewport))
        assertEquals(ZoomTransform(), ZoomTransform(Float.NaN, Offset(Float.NaN, 2f)).clamped(IntSize.Zero))
    }

    @Test fun contentAspectRatioClampsWithoutBlackOverscroll() {
        val content = IntSize(1600, 900)
        val zoom = ZoomTransform(2f, Offset(10000f, -10000f)).clamped(viewport, content)
        assertEquals((content.width * 2f - viewport.width) / 2f, zoom.translation.x, .01f)
        assertEquals(-(content.height * 2f - viewport.height) / 2f, zoom.translation.y, .01f)
    }

    @Test fun panIsClampedAtOneAndFourTimes() {
        assertEquals(0f, ZoomTransform().pan(Offset(500f, 500f), viewport).translation.x, .01f)
        val zoom = ZoomTransform(4f).pan(Offset(100000f, -100000f), viewport)
        assertEquals(1500f, zoom.translation.x, .01f)
        assertEquals(-1200f, zoom.translation.y, .01f)
    }

    @Test fun invalidPriorScaleIsNormalizedBeforePinch() {
        assertEquals(2f, ZoomTransform(0f).pinch(2f, Offset(500f, 400f), viewport).scale, .01f)
        assertEquals(2f, ZoomTransform(Float.NaN).pinch(2f, Offset(500f, 400f), viewport).scale, .01f)
    }
    @Test fun combinedScaleAndPanKeepsPreviousFingerContentUnderNewCentroid() {
        val before = ZoomTransform(2f, Offset(25f, -20f))
        val previous = Offset(430f, 350f)
        val current = previous + Offset(40f, 30f)
        val contentPoint = before.inverse(previous, viewport)
        val after = before.pinch(1.2f, previous, viewport).pan(current - previous, viewport)
        val mapped = after.inverse(current, viewport)
        assertEquals(contentPoint.x, mapped.x, .01f)
        assertEquals(contentPoint.y, mapped.y, .01f)
    }

    @Test fun followKeepsCentralPointerStillAndRevealsEdges() {
        val zoom = ZoomTransform(3f)
        assertEquals(zoom, zoom.follow(Offset(500f, 400f), viewport))
        val point = Offset(800f, 650f)
        val after = zoom.follow(point, viewport)
        val screen = Offset(500f,400f) + (point - Offset(500f,400f)) * after.scale + after.translation
        assertEquals(850f, screen.x, .01f)
        assertEquals(680f, screen.y, .01f)
        assertEquals(after, after.follow(point, viewport))
    }

    @Test fun followDoesNotPanAtNormalSizeAndClampsAtDesktopEdges() {
        assertEquals(ZoomTransform(), ZoomTransform().follow(Offset(1000f,800f), viewport))
        val zoom = ZoomTransform(4f).follow(Offset(1000f,800f), viewport)
        assertEquals(-1500f, zoom.translation.x, .01f)
        assertEquals(-1200f, zoom.translation.y, .01f)
        val letterboxed = ZoomTransform(2f).follow(Offset(900f,700f), viewport, IntSize(1000,400))
        assertEquals(0f, letterboxed.translation.y, .01f)
        assertEquals(ZoomTransform(2f), ZoomTransform(2f).follow(Offset(Float.NaN,0f),viewport))
    }

    @Test fun hardwareEdgeFollowIsBoundedByOutwardMotion() {
        val zoom = ZoomTransform(4f)
        val after = zoom.followMouse(Offset(949f,400f),Offset(950f,400f),viewport)
        assertEquals(-3f, after.translation.x, .01f)
        assertEquals(0f, after.translation.y, .01f)
        assertEquals(after, after.followMouse(Offset(950f,400f),Offset(949f,400f),viewport))
        assertEquals(after, after.followMouse(Offset(950f,400f),Offset(950f,400f),viewport))
        val left = zoom.followMouse(Offset(51f,400f),Offset(50f,400f),viewport)
        assertEquals(3f, left.translation.x, .01f)
        assertEquals(ZoomTransform(), ZoomTransform().followMouse(Offset(949f,400f),Offset(950f,400f),viewport))
    }

    @Test fun portraitViewCanPinchAnUltrawideDesktopToFillWithoutHostChanges() {
        val phone=IntSize(720,1600)
        val fitted=IntSize(720,180)
        val zoom=ZoomTransform().pinch(100f,Offset(360f,800f),phone,fitted)
        assertTrue(zoom.scale*fitted.height>=phone.height)
        assertTrue(zoom.scale<=16f)
    }

    @Test fun fillModeFollowsPointerEvenWhenUserZoomScaleIsOne() {
        val content=IntSize(2400,800)
        val moved=ZoomTransform().follow(Offset(950f,400f),viewport,content)
        assertTrue(moved.translation.x<0f)
        val mouse=ZoomTransform().followMouse(Offset(949f,400f),Offset(950f,400f),viewport,content)
        assertTrue(mouse.translation.x<0f)
        assertEquals(mouse,mouse.followMouse(Offset(950f,400f),Offset(950f,400f),viewport,content))
    }

}
