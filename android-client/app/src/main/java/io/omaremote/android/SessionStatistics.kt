package io.omaremote.android

/** Counter deltas use the sample's monotonic clock, not the UI refresh interval. */
internal class SessionStatistics {
    data class Reading(val rttMillis: Double?, val megabitsPerSecond: Double?, val framesPerSecond: Double?)
    private var previous: Map<String, Number>? = null

    fun observe(sample: Map<String, Number>): Reading {
        val old = previous
        val time = sample["sampleTimeMs"]?.toDouble()
        val oldTime = old?.get("sampleTimeMs")?.toDouble()
        val elapsed = if (time != null && oldTime != null) time - oldTime else null
        fun rate(key: String, factor: Double): Double? {
            val current = sample[key]?.toDouble() ?: return null
            val before = old?.get(key)?.toDouble() ?: return null
            if (elapsed == null || !elapsed.isFinite() || elapsed <= 0 || current < before) return null
            return ((current - before) * factor / elapsed).takeIf { it.isFinite() && it >= 0 }
        }
        // Ignore an old/out-of-order callback; don't perturb the next delta.
        if (time != null && time.isFinite() && (oldTime == null || time > oldTime)) previous = sample.toMap()
        return Reading(
            sample["roundTripTimeSeconds"]?.toDouble()?.times(1000)?.takeIf { it.isFinite() && it >= 0 },
            rate("bytesReceived", .008), rate("framesDecoded", 1000.0),
        )
    }
}
