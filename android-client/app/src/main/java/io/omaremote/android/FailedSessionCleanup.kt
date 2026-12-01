package io.omaremote.android

/** In-memory fencing survives stream teardown and is scoped to pinned host identity.
 * A later connection to another host never clears an unresolved close. */
internal class FailedSessionCleanup<K:Any,T:Any>(
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Pending<T>(val target: T, val since: Long)
    private val pending = mutableMapOf<K, Pending<T>>()
    @Synchronized fun retain(key:K,target:T) {
        if (pending[key]?.target != target) pending[key] = Pending(target, elapsedMillis())
    }
    @Synchronized fun target(key:K):T?=pending[key]?.target
    @Synchronized fun remainingMillis(key: K): Long? =
        pending[key]?.let { (60_000L - (elapsedMillis() - it.since)).coerceAtLeast(0) }
    /** Missing lease IDs remain uncertain too. Only the same attempt's
     * confirmed cleanup may remove its fence. */
    @Synchronized fun complete(key:K,target:T,result:Result<Unit>) {
        if(result.isFailure)retain(key,target) else confirm(key,target)
    }
    @Synchronized fun confirm(key:K,target:T) {
        if(pending[key]?.target==target)pending.remove(key)
    }
}
