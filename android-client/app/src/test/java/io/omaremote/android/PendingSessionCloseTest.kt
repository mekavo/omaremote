package io.omaremote.android

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PendingSessionCloseTest {
    @Test fun cancellationWaitsForLateCleanupAndPreservesLockPreference() {
        val close = PendingSessionClose()
        close.requestStarted()
        var result: Result<Unit>? = null
        close.cancel(false) { result = it }
        assertNull(result)
        assertFalse(close.lockOnClose())
        close.finish(Result.success(Unit))
        assertTrue(result!!.isSuccess)
    }

    @Test fun missingOrFailedAcknowledgementCannotConfirmDisconnect() {
        for (cleanup in listOf(null, Result.failure<Unit>(IOException("Lost acknowledgement")))) {
            val close = PendingSessionClose()
            close.requestStarted()
            close.finish(cleanup)
            var result: Result<Unit>? = null
            close.cancel(true) { result = it }
            assertTrue(result!!.isFailure)
            assertTrue(close.mayHaveStarted())
        }
    }

    @Test fun cancelledBeforeRequestCanFinishWithoutAHostLease() {
        val close = PendingSessionClose()
        var result: Result<Unit>? = null
        close.cancel(true) { result = it }
        assertNull(result)
        assertFalse(close.requestStarted())
        close.finish(null)
        assertTrue(result!!.isSuccess)
        assertFalse(close.mayHaveStarted())
    }

    @Test fun timeoutCannotBeOverwrittenByLateSuccess() {
        val close = PendingSessionClose()
        close.requestStarted()
        val results = mutableListOf<Result<Unit>>()
        close.cancel(true) { results.add(it) }
        close.finish(Result.failure(IOException("Cleanup deadline")))
        close.finish(Result.success(Unit))
        assertEquals(1,results.size)
        assertTrue(results.single().isFailure)
    }

    @Test fun definitivePreLeaseRejectionHasNoSessionToClose() {
        val close=PendingSessionClose();close.requestStarted();close.rejectedBeforeLease();close.finish(null)
        var confirmed=false;close.cancel(true) {confirmed=it.isSuccess};assertTrue(confirmed);assertFalse(close.mayHaveStarted())
    }
    @Test fun lateRejectionCannotEraseAnAlreadyUnconfirmedDeadline() {
        val close=PendingSessionClose();close.requestStarted();close.finish(Result.failure(IOException("deadline")))
        close.rejectedBeforeLease();var failed=false;close.cancel(true) {failed=it.isFailure};assertTrue(failed)
    }
    @Test fun concurrentCancellationAndCleanupDeliverExactlyOnce() {
        val workers = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val close = PendingSessionClose()
                close.requestStarted()
                val gate = CountDownLatch(1)
                val delivered = AtomicInteger()
                val cancel = workers.submit { gate.await(); close.cancel(true) { check(it.isSuccess); delivered.incrementAndGet() } }
                val finish = workers.submit { gate.await(); close.finish(Result.success(Unit)); close.finish(null) }
                gate.countDown()
                cancel.get(3,TimeUnit.SECONDS);finish.get(3,TimeUnit.SECONDS)
                assertEquals(1,delivered.get())
            }
        } finally { workers.shutdownNow() }
    }
}
