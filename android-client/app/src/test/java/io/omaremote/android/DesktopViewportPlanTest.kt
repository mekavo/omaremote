package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class DesktopViewportPlanTest {
    private val portrait=DesktopLayoutRequest(800,1200)
    private val landscape=DesktopLayoutRequest(1200,800)
    private val portrait160=DesktopLayoutRequest(800,1200,160)
    @Test fun slowFirstFrameDoesNotRestartTheHostAppliedSizeCooldown() {
        val plan=DesktopViewportPlan();plan.observe(portrait);plan.next(0)
        plan.observe(landscape)
        plan.confirmedStream(true,portrait,900,portrait,200)
        assertEquals(0L,plan.delayMillis(900))
        assertEquals(DesktopViewportPlan.Attempt(landscape,true),plan.next(900))
    }
    @Test fun fastFirstFrameStillRespectsHostRateLimitFromAcknowledgement() {
        val plan=DesktopViewportPlan();plan.observe(portrait);plan.next(0)
        plan.observe(landscape)
        plan.confirmedStream(true,portrait,250,portrait,200)
        assertNull(plan.next(549))
        assertEquals(DesktopViewportPlan.Attempt(landscape,true),plan.next(550))
    }
    @Test fun acknowledgementCannotComeFromTheFuture() {
        val plan=DesktopViewportPlan();plan.observe(portrait);plan.next(0)
        try {plan.confirmedStream(true,portrait,100,portrait,101);fail("Future ack accepted")}
        catch (_:IllegalArgumentException) { }
    }
    @Test fun blockedResizeKeepsAcknowledgedStreamAndNeverRetriesOnLaterWindowChanges() {
        val plan=DesktopViewportPlan(); plan.observe(portrait); plan.next(0)
        plan.confirmed(true,portrait,100,portrait)
        plan.observe(landscape)
        assertEquals(DesktopViewportPlan.Attempt(landscape,true),plan.next(450))
        plan.inhibit()
        assertTrue(plan.matchesWindow())
        assertNull(plan.next(1000))
        plan.observe(portrait); assertNull(plan.next(2000))
        plan.observe(landscape); assertNull(plan.next(3000))
    }
    @Test fun lateGuardRefusalOnlyRetriesWithoutMutationAndValidatesRetainedLayoutExactly() {
        assertTrue(retryWithoutResize(landscape,409,"desktop_resize_inhibited"))
        assertFalse(retryWithoutResize(null,409,"desktop_resize_inhibited"))
        assertFalse(retryWithoutResize(landscape,409,"session_not_current"))
        assertFalse(retryWithoutResize(landscape,503,"desktop_resize_inhibited"))
        assertFalse(retryWithoutResize(landscape,403,"desktop_resize_inhibited"))
        assertEquals(portrait,confirmedStreamLayout(null,false,portrait,800,1200,100,2))
        val plan=DesktopViewportPlan();plan.observe(portrait);plan.next(0)
        plan.confirmedStream(true,portrait,100,portrait)
        plan.observe(landscape);plan.next(450)
        // The real session adapter receives the verified retained layout, yet
        // must confirm without throwing or allowing a later automatic resize.
        plan.confirmedStream(false,null,500,confirmedStreamLayout(null,false,portrait,800,1200,100,2))
        assertTrue(plan.matchesWindow());assertNull(plan.next(1000))
        plan.observe(portrait);assertNull(plan.next(2000))
        assertNull(confirmedStreamLayout(null,false,null,null,null,null,2))
        for (values in listOf(listOf<Any?>(1200,800,100,2),listOf(null,null,null,2),listOf(800,1200,100,0))) {
            try { confirmedStreamLayout(null,false,portrait,values[0],values[1],values[2],values[3]);fail("Unconfirmed retained layout accepted") }
            catch (_:InvalidRegistrationResponse) { }
        }
    }
    @Test fun serializesRapidWindowsAndOnlyAcknowledgedStateAllowsReplacement() {
        val plan=DesktopViewportPlan()
        assertNull(plan.next(0))
        plan.observe(portrait)
        assertEquals(DesktopViewportPlan.Attempt(portrait,false),plan.next(0))
        plan.observe(landscape);assertNull(plan.next(500))
        plan.confirmed(true,portrait,500,portrait)
        assertFalse(plan.matchesWindow())
        assertNull(plan.next(849))
        assertEquals(DesktopViewportPlan.Attempt(landscape,true),plan.next(850))
        plan.confirmed(true,landscape,900,landscape);assertTrue(plan.matchesWindow())
        assertNull(plan.next(2000))
        // Network recovery confirms the same geometry without another change.
        plan.confirmed(true,landscape,2500,landscape);assertNull(plan.next(3000))
    }
    @Test fun legacyAndSmallWindowModesNeverTriggerRepeatedReconnects() {
        val legacy=DesktopViewportPlan();legacy.observe(portrait);legacy.next(0)
        legacy.confirmed(false,null,100);legacy.observe(landscape);assertNull(legacy.next(1000))
        val tiny=DesktopViewportPlan();tiny.observe(null)
        assertEquals(DesktopViewportPlan.Attempt(null,false),tiny.next(0))
        tiny.confirmed(true,null,100);tiny.observe(portrait)
        assertEquals(DesktopViewportPlan.Attempt(portrait,true),tiny.next(450))
        tiny.confirmed(true,portrait,500,portrait);tiny.observe(null);assertNull(tiny.next(1000))
    }
    @Test fun rejectsUnknownOrMismatchedHostConfirmation() {
        assertEquals(portrait,confirmedLayout(portrait,true,800,1200,100,1L))
        assertNull(confirmedLayout(portrait,false,null,null,null,null))
        assertNull(confirmedLayout(null,true,null,null,null,1))
        for (values in listOf(listOf<Any?>(true,1200,100,1),listOf(800.0,1200,100,1),
            listOf(800,1200,100,0),listOf(1200,800,100,1),listOf(800,1200,201,1))) {
            try {confirmedLayout(portrait,true,values[0],values[1],values[2],values[3]);fail("Unconfirmed layout accepted")}
            catch (_:InvalidRegistrationResponse) {}
        }
    }

    @Test fun coordinatorConfirmsOriginalWindowAfterScaledHostLayout() {
        val plan=DesktopViewportPlan(); plan.observe(portrait); plan.next(0)
        val scaled=DesktopLayoutRequest(800,1200,160)
        // ViewportSession supplies the original request only after the scaled
        // media reply has already been validated by RealtimeDesktop.
        plan.confirmed(true,portrait,500,portrait160)
        assertTrue(plan.matchesWindow())
        assertNotEquals(portrait, scaled)
    }

    @Test fun rawWindowJitterThatQuantizesToSameOutputDoesNotReplace() {
        val plan=DesktopViewportPlan()
        val first=DesktopLayoutRequest(1600,1200)
        plan.observe(first);assertEquals(DesktopViewportPlan.Attempt(first,false),plan.next(0))
        plan.confirmed(true,first,100,DesktopLayoutRequest(1600,1200,160))
        plan.observe(DesktopLayoutRequest(1604,1204))
        assertTrue(plan.matchesWindow())
        assertNull(plan.next(450))
    }

    @Test fun ChangeAcrossNegotiatedQuantumStillReplaces() {
        val plan=DesktopViewportPlan()
        val first=DesktopLayoutRequest(1600,1200)
        plan.observe(first);plan.next(0)
        plan.confirmed(true,first,100,DesktopLayoutRequest(1600,1200,160))
        val changed=DesktopLayoutRequest(1608,1208)
        plan.observe(changed)
        assertFalse(plan.matchesWindow())
        assertEquals(DesktopViewportPlan.Attempt(changed,true),plan.next(450))
    }

    @Test fun PendingChangeDuringInflightIsEvaluatedAfterActualConfirmation() {
        val plan=DesktopViewportPlan()
        val first=DesktopLayoutRequest(1600,1200)
        val changed=DesktopLayoutRequest(1608,1208)
        plan.observe(first);plan.next(0);plan.observe(changed)
        assertNull(plan.next(450))
        plan.confirmed(true,first,500,DesktopLayoutRequest(1600,1200,160))
        assertEquals(DesktopViewportPlan.Attempt(changed,true),plan.next(850))
    }

    @Test fun UnsupportedFallbackClearsAcknowledgementAndDoesNotLoop() {
        val plan=DesktopViewportPlan();plan.observe(portrait);plan.next(0)
        plan.confirmed(false,null,100)
        plan.observe(landscape)
        assertNull(plan.next(1000))
        assertTrue(plan.matchesWindow())
    }
    @Test fun frameCursorPreservesFractionsClampsAndIsEpochLocal() {
        val cursor=DesktopCursor(600,900,100,200)
        assertEquals(101 to 200,cursor.move(1,0,2f))
        assertEquals(101 to 200,cursor.move(1,0,2f))
        assertEquals(599 to 899,cursor.move(Int.MAX_VALUE,Int.MAX_VALUE,1f))
        assertEquals(0 to 0,cursor.move(Int.MIN_VALUE,Int.MIN_VALUE,1f))
        assertEquals(300 to 400,cursor.at(300,400))
        val replacement=DesktopCursor(900,600,50,60)
        assertEquals(50 to 60,replacement.position())
        try {cursor.move(1,1,Float.NaN);fail("Invalid scale accepted")}catch (_:IllegalArgumentException){}
    }
}
