package io.omaremote.android

/** Main-thread deadline for an already established session. The monotonic clock
 * includes device sleep; a delayed Android callback must not renew an expired lease. */
internal class BackgroundSessionGracePeriod(
    private val nowMillis: () -> Long,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val onExpired: () -> Unit,
) {
    companion object { const val TIMEOUT_MILLIS = 15_000L }
    private var deadline: Long? = null
    private var generation = 0L
    private var cancelScheduled: (() -> Unit)? = null

    fun leave() {
        if (deadline != null) return // Repeated stops cannot extend the deadline.
        deadline = nowMillis() + TIMEOUT_MILLIS
        arm(generation)
    }

    fun enter() {
        val expired = deadline?.let { nowMillis() >= it } == true
        cancel()
        if (expired) onExpired()
    }

    fun cancel() {
        generation++
        cancelScheduled?.invoke()
        cancelScheduled = null
        deadline = null
    }

    private fun arm(expectedGeneration: Long) {
        val remaining = (deadline ?: return) - nowMillis()
        cancelScheduled = schedule(remaining.coerceAtLeast(0)) {
            if (expectedGeneration == generation && deadline != null) {
                if (nowMillis() >= deadline!!) {
                    cancel()
                    onExpired()
                } else arm(expectedGeneration)
            }
        }
    }
}
