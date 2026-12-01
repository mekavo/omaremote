package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class LatestDeliveryTest {
    @Test fun backlogContainsOnlyNewestValue() {
        val tasks = mutableListOf<() -> Unit>()
        val disposed = mutableListOf<Int>()
        val delivered = mutableListOf<Int>()
        val delivery = LatestDelivery<Int>({ tasks.add(it) }, { disposed.add(it) }, { delivered.add(it) })
        repeat(100) { delivery.offer(it) }
        assertEquals(1, tasks.size)
        assertEquals((0..98).toList(), disposed)
        tasks.removeAt(0).invoke()
        assertEquals(listOf(99), delivered)
        delivery.offer(100)
        assertEquals(1, tasks.size)
        tasks.removeAt(0).invoke()
        assertEquals(listOf(99, 100), delivered)
        assertFalse(disposed.contains(99)) // displayed values belong to the renderer
    }

    @Test fun clearingDisposesPendingWithoutDeliveringIt() {
        val tasks = mutableListOf<() -> Unit>()
        val disposed = mutableListOf<Int>()
        val delivered = mutableListOf<Int>()
        val delivery = LatestDelivery<Int>({ tasks.add(it) }, { disposed.add(it) }, { delivered.add(it) })
        delivery.offer(1)
        delivery.clear()
        tasks.removeAt(0).invoke()
        assertEquals(listOf(1), disposed)
        assertTrue(delivered.isEmpty())
        delivery.offer(2)
        tasks.removeAt(0).invoke()
        assertEquals(listOf(2), delivered)
    }
}
