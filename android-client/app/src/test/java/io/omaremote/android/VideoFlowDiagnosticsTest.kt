package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class VideoFlowDiagnosticsTest {
    private fun sample(time: Long, bytes: Long, received: Long, decoded: Long) = mapOf<String, Number>(
        "sampleTimeMs" to time, "bytesReceived" to bytes, "packetsReceived" to received,
        "framesReceived" to received, "framesDecoded" to decoded, "packetsLost" to 0,
    )
    @Test fun distinguishesArrivingVideoFromDecoderProgress() {
        val diagnostics = VideoFlowDiagnostics()
        diagnostics.observe(sample(1000, 100, 10, 4))
        diagnostics.observe(sample(2000, 600, 15, 4))
        val text = diagnostics.describe(2200)
        assertTrue(text.contains("rx_bytes_delta=500"))
        assertTrue(text.contains("rx_frames_delta=5"))
        assertTrue(text.contains("decoded_frames_delta=0"))
    }
    @Test fun missingOrOldSamplesDoNotInventZeroProgress() {
        val diagnostics = VideoFlowDiagnostics()
        assertTrue(diagnostics.describe(1000).contains("rx_bytes_delta=unknown"))
        diagnostics.observe(sample(1000, 100, 10, 4))
        assertTrue(diagnostics.describe(1100).contains("rx_bytes_delta=unknown"))
        diagnostics.observe(sample(2000, 100, 10, 4))
        assertTrue(diagnostics.describe(5001).contains("rx_bytes_delta=unknown"))
    }
    @Test fun rejectsOldCallbacksAndCounterResets() {
        val diagnostics = VideoFlowDiagnostics()
        diagnostics.observe(sample(1000, 100, 10, 4))
        diagnostics.observe(sample(2000, 200, 20, 8))
        diagnostics.observe(sample(1500, 900, 90, 90))
        assertTrue(diagnostics.describe(2100).contains("rx_bytes_delta=100"))
        diagnostics.observe(sample(2500, 50, 2, 1))
        assertTrue(diagnostics.describe(2600).contains("decoded_frames_delta=unknown"))
    }
    @Test fun excludesNonCountersAndInvalidNumbers() {
        val diagnostics = VideoFlowDiagnostics()
        diagnostics.observe(mapOf("sampleTimeMs" to 1000, "bytesReceived" to Double.NaN, "framesDecoded" to -1, "address" to 123))
        diagnostics.observe(mapOf("sampleTimeMs" to 2000, "bytesReceived" to Double.POSITIVE_INFINITY, "framesDecoded" to 2, "address" to 456))
        val text = diagnostics.describe(2100)
        assertFalse(text.contains("address"))
        assertFalse(text.contains("NaN"))
        assertFalse(text.contains("Infinity"))
        assertTrue(text.contains("rx_bytes_delta=unknown"))
    }
    @Test fun rejectsAComparisonAcrossSeparateStallEpisodes() {
        val diagnostics = VideoFlowDiagnostics()
        diagnostics.observe(sample(1000, 100, 10, 4))
        diagnostics.observe(sample(10000, 500, 40, 20))
        assertTrue(diagnostics.describe(10100).contains("decoded_frames_delta=unknown"))
        assertTrue(diagnostics.describe(9999).contains("decoded_frames_delta=unknown"))
    }
    @Test fun startupSamplingDoesNotRequireDecodedFrames() {
        assertTrue(shouldSampleVideoFlow(false,false,Long.MAX_VALUE,10000,1000))
        assertFalse(shouldSampleVideoFlow(false,false,0,10000,999))
        assertFalse(shouldSampleVideoFlow(false,false,0,0,1000))
    }
    @Test fun healthyOrClosingStreamsDoNotAddPolling() {
        assertFalse(shouldSampleVideoFlow(false,true,16,10000,1000))
        assertFalse(shouldSampleVideoFlow(true,false,0,10000,1000))
        assertFalse(shouldSampleVideoFlow(true,true,2000,10000,1000))
        assertTrue(shouldSampleVideoFlow(false,true,2000,10000,1000))
        assertFalse(shouldSampleVideoFlow(false,true,3000,10000,1000))
    }
    @Test fun startupTransportWithoutInboundVideoRemainsDistinguishable() {
        val diagnostics=VideoFlowDiagnostics()
        diagnostics.observe(mapOf("sampleTimeMs" to 1000,"transportBytesReceived" to 50,"selectedPair" to 1,"pairState" to 5,"dtlsState" to 2))
        diagnostics.observe(mapOf("sampleTimeMs" to 2000,"transportBytesReceived" to 70,"selectedPair" to 1,"pairState" to 5,"dtlsState" to 3))
        val text=diagnostics.describe(2100)
        assertTrue(text.contains("transport_bytes_delta=20"))
        assertTrue(text.contains("rx_bytes_delta=unknown"))
        assertTrue(text.contains("selected_pair=1 pair_state=5 dtls_state=3"))
    }
    @Test fun deliveryFailuresDistinguishLossIncompleteFramesAndDecoder() {
        fun issue(received:Long,decoded:Long,lost:Long):VideoDeliveryIssue {
            val d=VideoFlowDiagnostics()
            d.observe(sample(1000,100,10,0))
            d.observe(sample(2000,500,received,decoded)+("packetsLost" to lost))
            return d.deliveryIssue(2100)
        }
        assertEquals(VideoDeliveryIssue.PACKET_LOSS,issue(15,0,4))
        assertEquals(VideoDeliveryIssue.DECODE,issue(15,0,0))
        assertEquals(VideoDeliveryIssue.UNKNOWN,issue(15,2,0))
        val incomplete=VideoFlowDiagnostics()
        incomplete.observe(sample(1000,100,10,0)+("framesReceived" to 0))
        incomplete.observe(sample(2000,500,15,0)+("framesReceived" to 0))
        assertEquals(VideoDeliveryIssue.INCOMPLETE,incomplete.deliveryIssue(2100))
        assertEquals(VideoDeliveryIssue.UNKNOWN,incomplete.deliveryIssue(5001))
    }
    @Test fun missingResetOrIdleCountersNeverClaimPacketLoss() {
        val d=VideoFlowDiagnostics()
        assertEquals(VideoDeliveryIssue.UNKNOWN,d.deliveryIssue(1000))
        d.observe(sample(1000,100,10,0))
        d.observe(sample(2000,100,10,0)+("packetsLost" to 3))
        assertEquals(VideoDeliveryIssue.UNKNOWN,d.deliveryIssue(2100))
        d.observe(sample(3000,50,2,0))
        assertEquals(VideoDeliveryIssue.UNKNOWN,d.deliveryIssue(3100))
    }
    @Test fun missingCompleteFrameCountersDoNotInventIncompleteVideo() {
        val d=VideoFlowDiagnostics()
        d.observe(sample(1000,100,10,0).filterKeys {it!="framesReceived"})
        d.observe(sample(2000,500,15,0).filterKeys {it!="framesReceived"})
        assertEquals(VideoDeliveryIssue.UNKNOWN,d.deliveryIssue(2100))
    }
}
