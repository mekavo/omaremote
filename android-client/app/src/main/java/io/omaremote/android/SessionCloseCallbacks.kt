package io.omaremote.android

/** All callers joining one authenticated close must receive its actual outcome.
 * Transport ownership stays with DesktopStream; callbacks are drained before
 * invalidating its generation and delivered outside its lock.
 */
internal class SessionCloseCallbacks {
    private var owner: Long? = null
    private val callbacks = mutableListOf<(Result<Unit>) -> Unit>()
    private var completed: Result<Unit>? = null

    @Synchronized fun add(generation: Long, callback: (Result<Unit>) -> Unit) {
        check(owner == null || owner == generation) { "Different session close is still pending" }
        owner = generation
        callbacks.add(callback)
    }

    @Synchronized fun complete(generation: Long, outcome: Result<Unit>): List<(Result<Unit>) -> Unit> {
        if (owner != generation) return emptyList()
        completed = outcome
        val pending = callbacks.toList()
        callbacks.clear()
        owner = null
        return pending
    }

    @Synchronized fun lastOutcome(): Result<Unit>? = completed

    /** Only a deliberately started new connection supersedes the old outcome. */
    @Synchronized fun resetForNewSession() {
        check(owner == null) { "Session cleanup is still pending" }
        completed = null
    }
}
