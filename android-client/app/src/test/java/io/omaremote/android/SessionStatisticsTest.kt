package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class SessionStatisticsTest {
    @Test fun ratesUseActualMonotonicSampleInterval() {
        val stats=SessionStatistics()
        assertNull(stats.observe(mapOf("sampleTimeMs" to 1000L,"bytesReceived" to 100L,"framesDecoded" to 3)).framesPerSecond)
        val reading=stats.observe(mapOf("sampleTimeMs" to 3000L,"bytesReceived" to 1_000_100L,"framesDecoded" to 103,"roundTripTimeSeconds" to .024))
        assertEquals(4.0,reading.megabitsPerSecond!!,.001)
        assertEquals(50.0,reading.framesPerSecond!!,.001)
        assertEquals(24.0,reading.rttMillis!!,.001)
    }
    @Test fun countersResetAndUnavailableValuesAreNotZeroClaims() {
        val stats=SessionStatistics()
        stats.observe(mapOf("sampleTimeMs" to 1000,"bytesReceived" to 100))
        val reset=stats.observe(mapOf("sampleTimeMs" to 2000,"bytesReceived" to 1,"roundTripTimeSeconds" to Double.NaN))
        assertNull(reset.megabitsPerSecond);assertNull(reset.rttMillis);assertNull(reset.framesPerSecond)
        assertEquals(.008,stats.observe(mapOf("sampleTimeMs" to 3000,"bytesReceived" to 1001)).megabitsPerSecond!!,.00001)
    }
    @Test fun duplicateAndOutOfOrderSamplesDoNotCorruptNextDelta() {
        val stats=SessionStatistics()
        stats.observe(mapOf("sampleTimeMs" to 1000,"framesDecoded" to 20))
        assertNull(stats.observe(mapOf("sampleTimeMs" to 900,"framesDecoded" to 10)).framesPerSecond)
        assertNull(stats.observe(mapOf("sampleTimeMs" to 1000,"framesDecoded" to 25)).framesPerSecond)
        assertEquals(30.0,stats.observe(mapOf("sampleTimeMs" to 2000,"framesDecoded" to 50)).framesPerSecond!!,.001)
    }
    @Test fun savedQualityUsesStableIdentifiersAndSafeFallback() {
        assertEquals(VideoQuality.AUTOMATIC,VideoQuality.fromSaved(null))
        assertEquals(VideoQuality.AUTOMATIC,VideoQuality.fromSaved("unknown"))
        assertEquals(VideoQuality.SAVE_DATA,VideoQuality.fromSaved("save_data"))
    }
    @Test fun hostFactsRejectControlCharactersOversizedStringsAndInvalidMemory() {
        val facts=HostDetails.from("Linux\npretend online","x".repeat(161),"CPU",-1)
        assertEquals("Unknown OS",facts.os);assertNull(facts.version);assertNull(facts.memoryLabel)
        assertNull(HostDetails.from(null,null,memory=1.5).memoryMiB)
        assertEquals("16.0 GB RAM",HostDetails.from("Arch","1",memory=16384).memoryLabel)
    }
}
