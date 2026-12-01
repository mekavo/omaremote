package io.omaremote.android

/** Bounds UI work to one pending value; replaced values never reach the UI. */
internal class LatestDelivery<T : Any>(
    private val schedule: (() -> Unit) -> Unit,
    private val dispose: (T) -> Unit,
    private val deliver: (T) -> Unit,
) {
    private var pending: T? = null
    private var scheduled = false

    fun offer(value: T) {
        val post = synchronized(this) {
            pending?.let(dispose)
            pending = value
            if (scheduled) false else { scheduled = true; true }
        }
        if (post) schedule {
            val latest = synchronized(this) {
                val valueToDeliver = pending
                pending = null
                scheduled = false
                valueToDeliver
            }
            latest?.let(deliver)
        }
    }

    fun clear() = synchronized(this) {
        pending?.let(dispose)
        pending = null
    }
}
