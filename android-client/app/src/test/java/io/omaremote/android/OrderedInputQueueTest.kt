package io.omaremote.android

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class OrderedInputQueueTest {
    @Test fun cancelledRequestsAreReportedExactlyOnce() {
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        val cancelled = Collections.synchronizedList(mutableListOf<String>())
        val delivered = Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(1)
        val queue = OrderedInputQueue<String>(onDiscard = { cancelled.add(it) }) {
            if (it == "inflight") { started.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            delivered.add(it); done.countDown()
        }
        try {
            assertTrue(queue.submit("inflight")); assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(queue.submit("text")); assertTrue(queue.submit("close"))
            queue.clear { it == "close" }
            assertEquals(listOf("text"), cancelled.toList())
            queue.close(); queue.close()
            assertEquals(listOf("text", "close"), cancelled.toList())
            assertFalse(queue.submit("rejected"))
            release.countDown(); assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(listOf("inflight"), delivered.toList())
        } finally { release.countDown(); queue.close() }
    }
    @Test fun cancellationRetainsRequiredLockRequest() {
        val started = CountDownLatch(1); val release = CountDownLatch(1); val done = CountDownLatch(2)
        val result = Collections.synchronizedList(mutableListOf<String>())
        val queue = OrderedInputQueue<String> {
            if (it == "inflight") { started.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            result.add(it); done.countDown()
        }
        try {
            queue.submit("inflight"); assertTrue(started.await(3, TimeUnit.SECONDS))
            queue.submit("move"); queue.submit("lock"); queue.submit("click")
            queue.clear { it == "lock" }; release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS)); assertEquals(listOf("inflight", "lock"), result.toList())
        } finally { release.countDown(); queue.close() }
    }
    @Test fun adjacentMovesMergeButNeverAcrossAClick() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(4)
        val result = Collections.synchronizedList(mutableListOf<Int>())
        val queue = OrderedInputQueue<Int>(merge = { a, b -> if (a > 0 && b > 0) a + b else null }) {
            if (it == -1) { started.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            result.add(it); done.countDown()
        }
        try {
            assertTrue(queue.submit(-1)); assertTrue(started.await(3, TimeUnit.SECONDS))
            queue.submit(2); queue.submit(3); queue.submit(0); queue.submit(4)
            release.countDown(); assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(listOf(-1, 5, 0, 4), result.toList())
        } finally { release.countDown(); queue.close() }
    }
    @Test fun boundedQueueRejectsOverflowAndClearCancelsPendingWork() {
        val started = CountDownLatch(1); val release = CountDownLatch(1); val done = CountDownLatch(2)
        val result = Collections.synchronizedList(mutableListOf<Int>())
        val queue = OrderedInputQueue<Int>(capacity = 1) {
            if (it == 1) { started.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
            result.add(it); done.countDown()
        }
        try {
            queue.submit(1); assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(queue.submit(2)); assertFalse(queue.submit(3))
            queue.clear(); assertTrue(queue.submit(4)); release.countDown()
            assertTrue(done.await(3, TimeUnit.SECONDS)); assertEquals(listOf(1, 4), result.toList())
            queue.close(); assertFalse(queue.submit(5))
        } finally { release.countDown(); queue.close() }
    }
}
