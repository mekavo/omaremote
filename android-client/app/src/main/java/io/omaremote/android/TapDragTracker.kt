package io.omaremote.android

/** Tracks only a completed one- or two-finger tap; consumes it on the next down. */
internal class TapDragTracker(private val minimumMillis: Long, private val maximumMillis: Long, private val distance: Float) {
    private data class Tap(val at: Long, val x: Float, val y: Float, val fingers: Int)
    private var previous: Tap? = null

    fun tapped(at: Long, x: Float, y: Float, fingers: Int = 1) {
        previous = if (x.isFinite() && y.isFinite() && fingers in 1..2) Tap(at, x, y, fingers) else null
    }

    fun begin(at: Long, x: Float, y: Float): Int {
        val tap = previous
        reset()
        if (tap == null || !x.isFinite() || !y.isFinite()) return 0
        val elapsed = at - tap.at
        val dx = x - tap.x
        val dy = y - tap.y
        return if (elapsed in minimumMillis..maximumMillis && dx * dx + dy * dy <= distance * distance) tap.fingers else 0
    }

    fun reset() { previous = null }
}
