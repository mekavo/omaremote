package io.omaremote.android

/** Direct viewer interaction owns the viewport until input echoes have settled. */
internal class CursorFollowPolicy {
    internal enum class HostMotion { ECHO, DEFERRED, FOLLOW }
    private data class Prediction(val point: Pair<Int,Int>, val at: Long)
    private var lastInteraction: Long? = null
    private val predicted = ArrayDeque<Prediction>()
    fun localCursor(now: Long, point: Pair<Int,Int>) {
        localInteraction(now)
        expirePredictions(now)
        if(predicted.lastOrNull()?.point==point)predicted.removeLast()
        predicted.addLast(Prediction(point,now))
        while(predicted.size>64)predicted.removeFirst()
    }
    fun hostMotion(now: Long, point: Pair<Int,Int>): HostMotion {
        expirePredictions(now)
        val echo=predicted.indexOfFirst {it.point==point}
        if(echo>=0) {
            repeat(echo+1) {predicted.removeFirst()}
            return HostMotion.ECHO
        }
        return if(shouldFollow(now)) {acceptExternalMotion();HostMotion.FOLLOW} else HostMotion.DEFERRED
    }
    fun shouldFollow(now: Long, point: Pair<Int,Int>) = hostMotion(now,point)==HostMotion.FOLLOW
    private fun expirePredictions(now: Long) {
        while(predicted.firstOrNull()?.let {(now-it.at).coerceAtLeast(0)>=PREDICTION_MAX_AGE_MS}==true)
            predicted.removeFirst()
    }
    fun acceptExternalMotion() {predicted.clear()}
    fun hasPredictions()=predicted.isNotEmpty()
    fun localInteraction(now: Long) { lastInteraction=now }
    fun quietRemaining(now: Long): Long = lastInteraction?.let {
        (QUIET_MS-(now-it).coerceAtLeast(0)).coerceAtLeast(0)
    } ?: 0
    fun shouldFollow(now: Long) = quietRemaining(now)==0L
    companion object {
        const val QUIET_MS=500L
        // Late echoes get a bounded grace period; unmatched positions must not
        // suppress unrelated physical motion at the same point indefinitely.
        const val PREDICTION_MAX_AGE_MS=5_000L
    }
}
