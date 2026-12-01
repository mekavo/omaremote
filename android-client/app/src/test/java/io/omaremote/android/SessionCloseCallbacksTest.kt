package io.omaremote.android

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class SessionCloseCallbacksTest {
    @Test fun joiningCallersReceiveTheSameSuccessOrFailureExactlyOnce() {
        for (outcome in listOf(Result.success(Unit), Result.failure(IOException("Unconfirmed close")))) {
            val callbacks = SessionCloseCallbacks()
            val received = mutableListOf<Result<Unit>>()
            repeat(2) { callbacks.add(7) { received.add(it) } }
            callbacks.complete(7,outcome).forEach { it(outcome) }
            assertEquals(listOf(outcome, outcome), received)
            assertTrue(callbacks.complete(7,outcome).isEmpty())
            assertEquals(outcome,callbacks.lastOutcome())
        }
    }

    @Test fun staleCompletionCannotConsumeAnotherGenerationsCallbacks() {
        val callbacks = SessionCloseCallbacks()
        callbacks.add(8) {}
        assertTrue(callbacks.complete(7,Result.success(Unit)).isEmpty())
        assertEquals(1, callbacks.complete(8,Result.success(Unit)).size)
        callbacks.add(9) {}
        assertTrue(callbacks.complete(8,Result.success(Unit)).isEmpty())
        assertEquals(1, callbacks.complete(9,Result.success(Unit)).size)
    }

    @Test(expected = IllegalStateException::class)
    fun anotherGenerationCannotSilentlyReplacePendingCallers() {
        val callbacks = SessionCloseCallbacks()
        callbacks.add(7) {}
        callbacks.add(8) {}
    }

    @Test fun concurrentJoinersAreAllRetainedForOneClose() {
        val callbacks = SessionCloseCallbacks()
        val pool = Executors.newFixedThreadPool(4)
        val gate = CountDownLatch(1)
        val delivered = AtomicInteger()
        try {
            val futures = (1..20).map {
                pool.submit { gate.await(); callbacks.add(7) { delivered.incrementAndGet() } }
            }
            gate.countDown()
            futures.forEach { it.get(3, TimeUnit.SECONDS) }
            callbacks.complete(7,Result.success(Unit)).forEach { it(Result.success(Unit)) }
            assertEquals(20, delivered.get())
            assertTrue(callbacks.complete(7,Result.success(Unit)).isEmpty())
        } finally { pool.shutdownNow() }
    }

    @Test fun failedCloseRemainsUnconfirmedAfterCallbacksAndTargetAreGone() {
        val callbacks=SessionCloseCallbacks()
        val failure=Result.failure<Unit>(IOException("Lost ACK"))
        callbacks.add(7) {}
        callbacks.complete(7,failure)
        assertEquals(failure,callbacks.lastOutcome())
        callbacks.complete(7,Result.success(Unit)) // stale/duplicate delivery is not proof
        assertEquals(failure,callbacks.lastOutcome())
    }

    @Test fun explicitNewConnectionSupersedesCompletedOutcome() {
        val callbacks=SessionCloseCallbacks()
        callbacks.add(7) {}
        callbacks.complete(7,Result.failure(IOException("Lost ACK")))
        callbacks.resetForNewSession()
        assertNull(callbacks.lastOutcome())
        callbacks.add(8) {}
        callbacks.complete(8,Result.success(Unit))
        assertTrue(callbacks.lastOutcome()!!.isSuccess)
    }

    @Test(expected = IllegalStateException::class)
    fun newConnectionCannotEraseAnInFlightClose() {
        val callbacks=SessionCloseCallbacks()
        callbacks.add(7) {}
        callbacks.resetForNewSession()
    }
}
