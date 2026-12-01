package io.omaremote.android

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SerialWorkTest {
    @Test fun duplicateOperationsRejectUntilPhysicalWorkAndUiCompletionFinish() {
        val callbacks = LinkedBlockingQueue<() -> Unit>()
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        var result: String? = null
        val worker = SerialWork { callbacks.add(it); Unit }
        try {
            assertTrue(worker.start({ started.countDown(); check(release.await(3, TimeUnit.SECONDS)); "snapshot" }) { result = it.getOrThrow() })
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertFalse(worker.start({ "duplicate" }) { fail("Duplicate callback") })
            release.countDown()
            val callback = callbacks.poll(3, TimeUnit.SECONDS) ?: error("No completion")
            assertFalse(worker.start({ "before UI finish" }) { fail("Premature callback") })
            assertNull(result); callback(); assertEquals("snapshot", result)
        } finally { release.countDown(); worker.close() }
    }

    @Test fun cancelledUninterruptibleProviderKeepsSlotAndCannotReportSuccess() {
        val callbacks = LinkedBlockingQueue<() -> Unit>()
        val started = CountDownLatch(1); val release = CountDownLatch(1)
        var failure: Throwable? = null
        val worker = SerialWork { callbacks.add(it); Unit }
        try {
            assertTrue(worker.start({
                started.countDown()
                while (true) {
                    try { if (release.await(3, TimeUnit.SECONDS)) break else error("Provider did not release") }
                    catch (_: InterruptedException) { /* Model a provider ignoring interruption. */ }
                }
                "late provider result"
            }) { failure = it.exceptionOrNull() })
            assertTrue(started.await(3, TimeUnit.SECONDS)); worker.cancel(); worker.cancel()
            assertFalse(worker.start({ "unsafe second provider" }) { fail("Duplicate provider") })
            release.countDown(); (callbacks.poll(3, TimeUnit.SECONDS) ?: error("No completion"))()
            assertTrue(failure is CancellationException)
        } finally { release.countDown(); worker.close() }
    }

    @Test fun providerFailurePropagatesAndSlotCanBeReused() {
        val callbacks = LinkedBlockingQueue<() -> Unit>()
        val worker = SerialWork { callbacks.add(it); Unit }
        val failure = java.io.IOException("Synthetic provider failure")
        var delivered: Throwable? = null
        try {
            assertTrue(worker.start<String>({ throw failure }) { delivered = it.exceptionOrNull() })
            (callbacks.poll(3, TimeUnit.SECONDS) ?: error("No failure completion"))()
            assertSame(failure, delivered)
            var value: String? = null
            assertTrue(worker.start({ "retry" }) { value = it.getOrThrow() })
            (callbacks.poll(3, TimeUnit.SECONDS) ?: error("No retry completion"))()
            assertEquals("retry", value)
        } finally { worker.close() }
    }

    @Test fun closedOwnerNeverReceivesStaleCompletion() {
        val callbacks = LinkedBlockingQueue<() -> Unit>()
        val worker = SerialWork { callbacks.add(it); Unit }
        var delivered = false
        assertTrue(worker.start<String>({ throw java.io.IOException("Synthetic provider failure") }) { delivered = true })
        val callback = callbacks.poll(3, TimeUnit.SECONDS) ?: error("No completion")
        worker.close(); callback()
        assertFalse(delivered)
        assertFalse(worker.start({ "closed" }) { fail("Closed callback") })
    }
}
