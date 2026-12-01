package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class DesktopLayoutRequestTest {
    @Test fun preservesFourByThreeAndCoverScreenLayouts() {
        assertEquals(DesktopLayoutRequest(1600, 1200), DesktopLayoutRequest.forWindow(1600,1200))
        assertEquals(DesktopLayoutRequest(1080, 2400), DesktopLayoutRequest.forWindow(1080,2400))
        assertEquals(DesktopLayoutRequest(1200, 1600), DesktopLayoutRequest.forWindow(1200,1600))
    }

    @Test fun boundsLargeWindowsWithoutStretchingOrIntegerOverflow() {
        for ((w,h) in listOf(3840 to 2160, Int.MAX_VALUE to Int.MAX_VALUE, 3200 to 2400)) {
            val layout = checkNotNull(DesktopLayoutRequest.forWindow(w,h))
            assertTrue(layout.width.toLong()*layout.height <= 4_096_000)
            assertTrue(layout.width <= 2560 && layout.height <= 2560)
            assertEquals(w.toDouble()/h, layout.width.toDouble()/layout.height, .004)
        }
        assertNull(DesktopLayoutRequest.forWindow(199,1200))
        assertNull(DesktopLayoutRequest.forWindow(Int.MAX_VALUE,200))
        assertNull(DesktopLayoutRequest.forWindow(0,0))
    }

    @Test fun rejectsMalformedOrExcessiveLayouts() {
        for (make in listOf<()->Unit>({DesktopLayoutRequest(201,1200)}, {DesktopLayoutRequest(0,0)},
            {DesktopLayoutRequest(2560,2560)}, {DesktopLayoutRequest(1600,1200,0)})) {
            try { make(); fail("Unsafe layout accepted") } catch (_:IllegalArgumentException) { }
        }
    }

    @Test fun coalescesFoldAnimationAndOnlySuppressesAcknowledgedLayout() {
        val updates = DesktopLayoutCoalescer()
        val cover = DesktopLayoutRequest(1080,2400); val inside = DesktopLayoutRequest(1600,1200)
        updates.observe(cover,0); assertNull(updates.ready(299))
        updates.observe(inside,200); assertNull(updates.ready(499))
        assertEquals(inside,updates.ready(500))
        // Failed requests remain retryable; enqueue is not acknowledgement.
        assertEquals(inside,updates.ready(800))
        updates.acknowledge(inside); assertNull(updates.ready(900))
        updates.observe(cover,1000); assertEquals(cover,updates.ready(1300))
        updates.reset(); assertNull(updates.ready(2000))
    }

    @Test fun quantizesToNegotiatedScaleQuantum() {
        val window = DesktopLayoutRequest(1600, 1200)
        assertEquals(DesktopLayoutRequest(1600, 1200, 160), checkNotNull(DesktopLayoutPolicy.quantize(window, 160)))
        assertEquals(DesktopLayoutRequest(1600, 1200, 125), checkNotNull(DesktopLayoutPolicy.quantize(window, 125)))
        assertEquals(DesktopLayoutRequest(1600, 1200, 200), checkNotNull(DesktopLayoutPolicy.quantize(window, 200)))
        assertEquals(DesktopLayoutRequest(1592, 1192, 160), checkNotNull(DesktopLayoutPolicy.quantize(DesktopLayoutRequest(1598, 1198), 160)))
        assertEquals(DesktopLayoutRequest(1600, 1200, 160), checkNotNull(DesktopLayoutPolicy.quantize(DesktopLayoutRequest(1604, 1204), 160)))
        for ((scale, quantum) in listOf(125 to 10, 160 to 8, 200 to 2)) {
            val result = checkNotNull(DesktopLayoutPolicy.quantize(DesktopLayoutRequest(1998, 1598), scale))
            assertTrue(result.width in 200..2560 && result.height in 200..2560)
            assertTrue(result.width.toLong() * result.height <= 4_096_000)
            assertEquals(0, result.width % quantum)
            assertEquals(0, result.height % quantum)
            assertEquals(1998.0 / 1598, result.width.toDouble() / result.height, .01)
        }
    }

    @Test fun unrepresentableTinyWindowsFallBackInsteadOfThrowing() {
        assertNull(DesktopLayoutPolicy.quantize(DesktopLayoutRequest(200, 200), 150))
        assertNull(DesktopLayoutPolicy.quantize(DesktopLayoutRequest(200, 200), 199))
    }

    @Test fun policyParserIsStrictAndDefaultDeniesUnknownReasons() {
        assertEquals(160, DesktopLayoutPolicy.parseCapability(mapOf("supported" to true, "scale" to 160)).scalePercent)
        for (reason in listOf("mixed_scale_displays", "display_scale_unsupported", "disabled", "gaming_active",
            "resizing_inhibited", "resize_detection_unavailable", "unsupported_display_topology")) {
            val policy=DesktopLayoutPolicy.parseCapability(mapOf("supported" to false, "reason" to reason))
            assertFalse(policy.supported)
            assertEquals(reason,policy.reason)
            assertTrue(DesktopLayoutPolicy.explanation(reason).isNotBlank())
        }
        for (fields in listOf(
            mapOf<String, Any?>("supported" to true, "scale" to 1.6),
            mapOf<String, Any?>("supported" to true, "scale" to 160, "extra" to true),
            mapOf<String, Any?>("supported" to false, "reason" to "not-known"),
            mapOf<String, Any?>("supported" to false, "reason" to 17),
        )) {
            try { DesktopLayoutPolicy.parseCapability(fields); fail("Malformed policy accepted: $fields") }
            catch (_: InvalidRegistrationResponse) { }
        }
    }
}
