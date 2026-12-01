package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class CursorFollowPolicyTest {
    @Test fun acceptedExternalMotionRetiresSupersededLocalPredictions() {
        val policy=CursorFollowPolicy();policy.localCursor(100,30 to 40)
        assertEquals(CursorFollowPolicy.HostMotion.FOLLOW,policy.hostMotion(700,60 to 40))
        assertEquals(CursorFollowPolicy.HostMotion.FOLLOW,policy.hostMotion(710,30 to 40))
    }
    @Test fun deferredMotionRetiresPredictionsOnlyWhenPublished() {
        val policy=CursorFollowPolicy();policy.localCursor(100,30 to 40)
        assertEquals(CursorFollowPolicy.HostMotion.DEFERRED,policy.hostMotion(200,60 to 40))
        assertTrue(policy.hasPredictions());policy.acceptExternalMotion();assertFalse(policy.hasPredictions())
        assertEquals(CursorFollowPolicy.HostMotion.FOLLOW,policy.hostMotion(700,30 to 40))
    }
    @Test fun olderEchoRetainsNewerLocalCursorPrediction() {
        val policy=CursorFollowPolicy();policy.localCursor(100,10 to 10);policy.localCursor(110,20 to 20)
        assertEquals(CursorFollowPolicy.HostMotion.ECHO,policy.hostMotion(700,10 to 10))
        assertTrue(policy.hasPredictions())
        assertEquals(CursorFollowPolicy.HostMotion.ECHO,policy.hostMotion(710,20 to 20))
        assertFalse(policy.hasPredictions())
    }
    @Test fun externalMotionDuringQuietIsDeferredButLocalEchoIsSilent() {
        val policy=CursorFollowPolicy()
        policy.localCursor(100,30 to 40)
        assertEquals(CursorFollowPolicy.HostMotion.DEFERRED,policy.hostMotion(200,31 to 40))
        assertEquals(CursorFollowPolicy.HostMotion.ECHO,policy.hostMotion(300,30 to 40))
        assertEquals(CursorFollowPolicy.HostMotion.FOLLOW,policy.hostMotion(600,31 to 40))
    }
    @Test fun lostPredictionExpiresBeforeUnrelatedMotionRevisitsThePoint() {
        val policy=CursorFollowPolicy()
        policy.localCursor(100,30 to 40)
        assertEquals(CursorFollowPolicy.HostMotion.FOLLOW,
            policy.hostMotion(100+CursorFollowPolicy.PREDICTION_MAX_AGE_MS,30 to 40))
    }
    @Test fun repeatedPredictionRefreshesItsEchoWindow() {
        val policy=CursorFollowPolicy()
        policy.localCursor(100,30 to 40)
        policy.localCursor(4_000,30 to 40)
        assertEquals(CursorFollowPolicy.HostMotion.ECHO,policy.hostMotion(5_100,30 to 40))
    }
    @Test fun externalMotionFollowsUntilLocalInputOwnsViewport() {
        val policy=CursorFollowPolicy()
        assertTrue(policy.shouldFollow(100))
        policy.localInteraction(100)
        assertFalse(policy.shouldFollow(100))
        assertFalse(policy.shouldFollow(599))
        assertEquals(1L,policy.quietRemaining(599))
        assertTrue(policy.shouldFollow(600))
    }
    @Test fun delayedEchoDoesNotPanAfterQuietPeriod() {
        val policy=CursorFollowPolicy()
        policy.localCursor(100,30 to 40)
        policy.localCursor(110,31 to 40)
        assertFalse(policy.shouldFollow(1000,30 to 40))
        assertFalse(policy.shouldFollow(1010,31 to 40))
        assertTrue(policy.shouldFollow(1020,32 to 40))
    }
    @Test fun skippedIntermediateEchoesAreRetired() {
        val policy=CursorFollowPolicy()
        policy.localCursor(100,30 to 40)
        policy.localCursor(110,31 to 40)
        assertFalse(policy.shouldFollow(1000,31 to 40))
        assertTrue(policy.shouldFollow(1010,30 to 40))
    }
    @Test fun continuousMouseOrPinchExtendsQuietPeriod() {
        val policy=CursorFollowPolicy()
        policy.localInteraction(100)
        policy.localInteraction(590)
        assertFalse(policy.shouldFollow(600))
        assertTrue(policy.shouldFollow(1090))
    }
}
