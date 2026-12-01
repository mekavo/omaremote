package io.omaremote.android

import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

/** One physical operation, including while cancelled I/O is still unwinding. */
internal class SerialWork(private val dispatch: (() -> Unit) -> Unit) : AutoCloseable {
    internal class Cancellation {
        @Volatile var requested = false; private set
        @Volatile private var thread: Thread? = null
        private var action: (() -> Unit)? = null
        @Synchronized fun onCancel(callback: () -> Unit) {
            check(action == null)
            action = callback
            if (requested) callback()
        }
        fun check() { if (requested) throw CancellationException("Operation cancelled") }
        @Synchronized internal fun attach(value: Thread?) { thread = value; if (requested) value?.interrupt() }
        @Synchronized internal fun cancel() {
            if (requested) return
            requested = true; thread?.interrupt()
            action?.let { callback -> Thread({ runCatching(callback) }, "omaremote-backup-cancel").apply { isDaemon = true; start() } }
        }
    }
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "omaremote-backup").apply { isDaemon = true } }
    private var active: Cancellation? = null
    private var closed = false
    fun <T> start(work: (Cancellation) -> T, complete: (Result<T>) -> Unit): Boolean {
        val operation = synchronized(lock) {
            if (closed || active != null) return false
            Cancellation().also { active = it }
        }
        try {
            executor.execute {
                operation.attach(Thread.currentThread())
                val result = runCatching { operation.check(); work(operation) }
                operation.attach(null)
                // Clear interrupted state before the executor can reuse its thread.
                Thread.interrupted()
                dispatch {
                    val deliver = synchronized(lock) {
                        if (active !== operation) false else { active = null; !closed }
                    }
                    if (deliver) complete(if (operation.requested) Result.failure(CancellationException("Operation cancelled")) else result)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            synchronized(lock) { if (active === operation) active = null }
            return false
        }
        return true
    }
    fun cancel() { synchronized(lock) { active }?.cancel() }
    override fun close() {
        val operation = synchronized(lock) { closed = true; active }
        operation?.cancel()
        executor.shutdownNow()
    }
}
