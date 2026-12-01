package io.omaremote.android

import java.io.IOException

/** Coordinates cancellation with a possibly late initial lease acknowledgement.
 * No response is not proof that a request failed to create a host session.
 */
internal class PendingSessionClose {
    private var requested = false
    private var finished = false
    private var cancelled = false
    private var lock = true
    private var result: Result<Unit>? = null
    private var callback: ((Result<Unit>) -> Unit)? = null

    @Synchronized fun requestStarted(): Boolean {
        if (cancelled || finished) return false
        requested = true
        return true
    }
    /** Only a definitive host rejection before a lease can cancel uncertainty. */
    @Synchronized fun rejectedBeforeLease() { if(!finished)requested=false }
    @Synchronized fun preferLock(value: Boolean) { lock = value }
    @Synchronized fun lockOnClose(): Boolean = lock
    @Synchronized fun mayHaveStarted(): Boolean = requested && result?.isSuccess != true

    fun cancel(lock: Boolean, onComplete: (Result<Unit>) -> Unit) {
        val completed = synchronized(this) {
            check(!cancelled) { "Cancellation already requested" }
            cancelled = true
            this.lock = lock
            if (finished) result else { callback = onComplete; null }
        }
        completed?.let(onComplete)
    }

    fun finish(cleanup: Result<Unit>?) {
        val delivery = synchronized(this) {
            if (finished) return
            finished = true
            val outcome = cleanup ?: if (!requested) Result.success(Unit)
                else Result.failure(IOException("Host session cleanup was not confirmed"))
            result = outcome
            callback?.let { it to outcome }.also { callback = null }
        }
        delivery?.let { (callback, outcome) -> callback(outcome) }
    }
}
