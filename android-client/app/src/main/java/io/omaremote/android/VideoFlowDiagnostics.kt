package io.omaremote.android

/** Two bounded, numeric inbound samples for failure diagnostics only.
 * Never changes reconnect decisions or exports addresses, SDP or frame contents.
 */
internal class VideoFlowDiagnostics {
    private val keys = setOf("sampleTimeMs", "bytesReceived", "packetsReceived", "framesReceived", "framesDecoded", "packetsLost", "transportBytesReceived", "selectedPair", "pairState", "dtlsState")
    private var previous = emptyMap<String, Double>()
    private var latest = emptyMap<String, Double>()

    @Synchronized fun observe(sample: Map<String, Number>) {
        val clean = sample.filterKeys { it in keys }.mapValues { it.value.toDouble() }
            .filterValues { it.isFinite() && it >= 0 && it <= 9e15 }
        val time = clean["sampleTimeMs"] ?: return
        if (time <= (latest["sampleTimeMs"] ?: -1.0)) return
        previous = latest
        latest = clean
    }

    @Synchronized fun deliveryIssue(nowMs:Long):VideoDeliveryIssue {
        val time=latest["sampleTimeMs"] ?: return VideoDeliveryIssue.UNKNOWN
        val before=previous["sampleTimeMs"] ?: return VideoDeliveryIssue.UNKNOWN
        if(nowMs-time !in 0.0..2500.0 || time-before !in 1.0..2500.0)return VideoDeliveryIssue.UNKNOWN
        fun delta(key:String):Double? {
            val a=latest[key] ?: return null
            val b=previous[key] ?: return null
            return (a-b).takeIf {it>=0}
        }
        val packets=delta("packetsReceived") ?: return VideoDeliveryIssue.UNKNOWN
        if(packets<=0)return VideoDeliveryIssue.UNKNOWN
        val decoded=delta("framesDecoded") ?: return VideoDeliveryIssue.UNKNOWN
        if(decoded>0)return VideoDeliveryIssue.UNKNOWN
        if((delta("packetsLost") ?: 0.0)>0)return VideoDeliveryIssue.PACKET_LOSS
        val frames=delta("framesReceived") ?: return VideoDeliveryIssue.UNKNOWN
        return if(frames>0)VideoDeliveryIssue.DECODE
            else VideoDeliveryIssue.INCOMPLETE
    }

    @Synchronized fun describe(nowMs: Long): String {
        val time = latest["sampleTimeMs"]
        val before = previous["sampleTimeMs"]
        val age = time?.let { nowMs - it }
        val interval = if (time != null && before != null) time - before else null
        val usable = age != null && age in 0.0..2500.0 && interval != null && interval in 1.0..2500.0
        fun delta(key: String): String {
            val a = latest[key]
            val b = previous[key]
            return if (usable && a != null && b != null && a >= b) (a - b).toLong().toString() else "unknown"
        }
        fun number(value: Double?): String = value?.takeIf { it >= 0 }?.toLong()?.toString() ?: "unknown"
        return "stats_age_ms=${number(age)} stats_interval_ms=${number(interval)} " +
            "rx_bytes_delta=${delta("bytesReceived")} rx_packets_delta=${delta("packetsReceived")} " +
            "rx_frames_delta=${delta("framesReceived")} decoded_frames_delta=${delta("framesDecoded")} " +
            "lost_packets_delta=${delta("packetsLost")} transport_bytes_delta=${delta("transportBytesReceived")} " +
            "selected_pair=${number(latest["selectedPair"])} pair_state=${number(latest["pairState"])} dtls_state=${number(latest["dtlsState"])}"
    }
}

/** Poll once per second during bounded startup or the existing stall window.
 * A healthy stream, requested close, or expired deadline adds no polling.
 */
internal fun shouldSampleVideoFlow(closing:Boolean, decoded:Boolean, frameAgeMs:Long,
    startupRemainingMs:Long, sinceSampleMs:Long):Boolean =
    !closing && sinceSampleMs >= 1000 &&
        (if(decoded) frameAgeMs in 1001..2999 else startupRemainingMs > 0)
