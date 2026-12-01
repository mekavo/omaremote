package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class AutomaticVideoQualityTest {
    @Test fun remoteAndUnknownStartConservatively() {
        assertEquals(VideoQuality.SAVE_DATA,AutomaticVideoQuality(VideoQuality.AUTOMATIC).profile(false))
    }
    @Test fun confirmedDirectLanUsesBalancedThenLowersOnlyAtRetryBoundary() {
        val policy=AutomaticVideoQuality(VideoQuality.AUTOMATIC)
        assertEquals(VideoQuality.BALANCED,policy.profile(true))
        policy.videoFailed()
        assertEquals(VideoQuality.SAVE_DATA,policy.profile(true))
        assertEquals(VideoQuality.SAVE_DATA,policy.profile(false))
        assertEquals(VideoQuality.BALANCED,AutomaticVideoQuality(VideoQuality.AUTOMATIC).profile(true))
    }
    @Test fun routeChangesDoNotCarryLanQualityOntoRemoteLink() {
        val policy=AutomaticVideoQuality(VideoQuality.AUTOMATIC)
        assertEquals(VideoQuality.BALANCED,policy.profile(true))
        assertEquals(VideoQuality.SAVE_DATA,policy.profile(false))
    }
    @Test fun manualPreferencesAlwaysRemainExact() {
        for(choice in listOf(VideoQuality.BALANCED,VideoQuality.SAVE_DATA,VideoQuality.TEXT_CLARITY)) {
            val policy=AutomaticVideoQuality(choice)
            assertEquals(choice,policy.profile(false))
            policy.videoFailed()
            assertEquals(choice,policy.profile(true))
            assertEquals(choice,VideoQuality.fromSaved(choice.id))
        }
    }
    @Test fun defaultIsAutomaticAndNeverSentAsAHostProfile() {
        val choice=VideoQuality.fromSaved(null)
        assertEquals(VideoQuality.AUTOMATIC,choice)
        for(direct in listOf(true,false))assertNotEquals(VideoQuality.AUTOMATIC,AutomaticVideoQuality(choice).profile(direct))
    }
    @Test fun subnetDetectionRequiresAnActualLocalIpv4Prefix() {
        assertTrue(sameVideoSubnet("192.168.77.100","192.168.77.159",24))
        assertFalse(sameVideoSubnet("198.51.100.114","192.168.77.159",24))
        assertFalse(sameVideoSubnet("100.64.1.10","192.168.77.159",24))
        assertTrue(sameVideoSubnet("10.0.3.2","10.0.2.1",23))
        for(host in listOf("laptop.local","::1","256.1.1.1","192.168.77","192.168.77.-1"))assertFalse(sameVideoSubnet(host,"192.168.77.1",24))
        for(prefix in listOf(-1,0,31,32,33))assertFalse(sameVideoSubnet("192.168.77.100","192.168.77.159",prefix))
    }
}
