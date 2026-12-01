package io.omaremote.android

/** Session ownership independent of Android surfaces and transport callbacks.
 * Input invalidation must retain the last accepted target for authenticated
 * cleanup. A closing generation stays current for its old media, but cannot
 * acquire new work. Callers retain resource ownership and identity validation.
 */
internal class DesktopConnectionLifecycle<T : Any> {
    private var epoch = 0L
    private var active = false
    private var closing = false
    private var inputReady = false
    private var cleanup: T? = null

    @Synchronized fun generation(): Long = epoch
    @Synchronized fun isClosing(): Boolean = closing
    @Synchronized fun begin(retainedCleanup: T? = null): Long {
        epoch++
        active = true
        closing = false
        inputReady = false
        cleanup = retainedCleanup
        return epoch
    }
    @Synchronized fun isCurrent(generation: Long): Boolean = active && epoch == generation
    @Synchronized fun acceptsNewWork(generation: Long): Boolean = isCurrent(generation) && !closing
    @Synchronized fun inputAllowed(generation: Long): Boolean = acceptsNewWork(generation) && inputReady
    @Synchronized fun acceptedLease(generation: Long, target: T): Boolean {
        if (!acceptsNewWork(generation)) return false
        cleanup = target
        inputReady = true
        return true
    }
    @Synchronized fun pauseForRetry(generation: Long): Boolean {
        if (!acceptsNewWork(generation)) return false
        inputReady = false
        return true
    }
    @Synchronized fun cleanupTarget(generation: Long): T? = if (isCurrent(generation)) cleanup else null
    /** A definitive rejection before any lease has nothing to close. Never use
     * this for a timeout, unknown response, or an attempt with retained cleanup. */
    @Synchronized fun finishRejectedBeforeLease(generation: Long): Boolean {
        if (!acceptsNewWork(generation) || cleanup != null) return false
        stop()
        return true
    }
    @Synchronized fun beginClose(generation: Long): Boolean {
        if (!acceptsNewWork(generation)) return false
        closing = true
        inputReady = false
        return true
    }
    /** Terminal failure/sign-in refresh must capture cleanup before invalidation.
     * An already closing owner has one close in flight and must not duplicate it.
     */
    @Synchronized fun finishForCleanup(): T? {
        if (!active || closing) return null
        val target = cleanup
        stop()
        return target
    }
    @Synchronized fun stop() {
        epoch++
        active = false
        closing = false
        inputReady = false
        cleanup = null
    }
}
