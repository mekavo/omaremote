package io.omaremote.android

import java.util.ArrayDeque

/** One delivery worker; bounded pending work; only adjacent compatible moves merge. */
internal class OrderedInputQueue<T : Any>(
    private val capacity: Int = 128,
    private val merge: (T, T) -> T? = { _, _ -> null },
    private val onDiscard: (T) -> Unit = {},
    private val essential: (T) -> Boolean = { false },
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

    fun submit(item: T): Boolean {
        val evicted = synchronized(lock) {
            if (closed) return false
            if (pending.isNotEmpty()) {
                val combined = merge(pending.last, item)
                if (combined != null) {
                    pending.removeLast()
                    pending.addLast(combined)
                    return true
                }
            }
            var evicted: T? = null
            if (pending.size >= capacity) {
                if (!essential(item)) return false
                val entries = pending.descendingIterator()
                while (entries.hasNext()) {
                    val candidate = entries.next()
                    if (!essential(candidate)) {
                        entries.remove()
                        evicted = candidate
                        break
                    }
                }
                if (evicted == null) return false
            }
            pending.addLast(item)
            lock.notifyAll()
            evicted
        }
        evicted?.let(onDiscard)
        return true
    }

    fun clear(keep: (T) -> Boolean = { false }) {
        val discarded = synchronized(lock) {
            val removed = mutableListOf<T>()
            val entries = pending.iterator()
            while (entries.hasNext()) {
                val item = entries.next()
                if (!keep(item)) {
                    entries.remove()
                    removed.add(item)
                }
            }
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

/** Owned by the ordered delivery worker. A lease uses one input channel. */
internal class LeaseInputRoute<K : Any> {
    private var binding: K? = null
    private var transport: Any? = null

    fun accepts(current: K, candidate: Any): Boolean {
        if (binding != current) {
            binding = current
            transport = candidate
        } else if (transport !== candidate) {
            transport = null
        }
        return transport === candidate
    }
}
