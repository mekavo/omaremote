package io.omaremote.android

import java.util.ArrayDeque

/** One delivery worker; bounded pending work; only adjacent compatible moves merge. */
internal class OrderedInputQueue<T : Any>(
    private val capacity: Int = 128,
    private val merge: (T, T) -> T? = { _, _ -> null },
    private val onDiscard: (T) -> Unit = {},
    private val deliver: (T) -> Unit,
) : AutoCloseable {
    private val lock = Object()
    private val pending = ArrayDeque<T>()
    private var closed = false
    init { require(capacity > 0) }
    private val worker = Thread({
        while (true) {
            val item = synchronized(lock) {
                while (pending.isEmpty() && !closed) lock.wait()
                if (closed) return@Thread
                pending.removeFirst()
            }
            deliver(item)
        }
    }, "omaremote-control").apply { isDaemon = true; start() }

    fun submit(item: T): Boolean = synchronized(lock) {
        if (closed) return false
        if (pending.isNotEmpty()) {
            val combined = merge(pending.last, item)
            if (combined != null) {
                pending.removeLast()
                pending.addLast(combined)
                return true
            }
        }
        if (pending.size >= capacity) return false
        pending.addLast(item)
        lock.notifyAll()
        true
    }

    fun clear(keep: (T) -> Boolean = { false }) {
        val discarded = synchronized(lock) {
            val removed = pending.filterNot(keep)
            val retained = pending.filter(keep)
            pending.clear()
            pending.addAll(retained)
            removed
        }
        discarded.forEach(onDiscard)
    }
    override fun close() {
        val discarded = synchronized(lock) {
            closed = true
            val removed = pending.toList()
            pending.clear()
            lock.notifyAll()
            removed
        }
        discarded.forEach(onDiscard)
    }
}
