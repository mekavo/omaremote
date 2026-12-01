package io.omaremote.android

/** Thread-safe ownership gate: a late sign-in must never open a desktop in the background. */
internal class ConnectionAttemptGate {
    private var epoch = 0L
    private var visible = false
    @Synchronized fun enter() { visible = true }
    @Synchronized fun leave() { visible = false; epoch++ }
    @Synchronized fun cancel() { epoch++ }
    @Synchronized fun begin(): Long { epoch++; return epoch }
    @Synchronized fun accepts(attempt: Long) = visible && epoch == attempt
}
