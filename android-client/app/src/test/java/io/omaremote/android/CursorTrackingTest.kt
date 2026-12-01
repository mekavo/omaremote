package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class CursorTrackingTest {
    @Test fun optionalTelemetryDiscardsMalformedPositionsWithoutFailingTheSession() {
        assertEquals(0 to 99,optionalCursor(0,99,100,100))
        for ((x,y) in listOf(-1 to 0,100 to 0,0 to 100)) {
            assertNull(optionalCursor(x,y,100,100))
        }
        for (x in listOf(null,1.0,1L,"1",Double.NaN)) {
            assertNull(optionalCursor(x,0,100,100))
        }
        assertNull(optionalCursor(0,0,0,100))
        assertNull(optionalCursor(0,0,100,0))
    }
    @Test fun coordinatesAreExactBoundedIntegers() {
        assertEquals(0 to 99,validatedCursor(0,99,100,100))
        for((x,y) in listOf(-1 to 0,100 to 0,0 to 100)) {
            try {validatedCursor(x,y,100,100);fail("Invalid cursor accepted")}catch(_:InvalidRegistrationResponse){}
        }
        for(x in listOf(null,1.0,1L,"1",Double.NaN)) {
            try {validatedCursor(x,0,100,100);fail("Noninteger cursor accepted")}catch(_:InvalidRegistrationResponse){}
        }
    }
}
