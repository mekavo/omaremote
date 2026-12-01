package io.omaremote.android

import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Synthetic host commands and delayed callbacks; no Android input or desktop. */
class DesktopConnectionLifecycleTest {
    private data class Target(val host: String, val lease: String)
    private class Harness {
        val state = DesktopConnectionLifecycle<Target>()
        val requests = mutableListOf<String>()
        val delayed = ArrayDeque<() -> Unit>()
        var result: Result<Unit>? = null
        var generation = state.begin()
        fun accept(target: Target) { assertTrue(state.acceptedLease(generation, target)) }
        fun failAndScheduleRetry() {
            assertTrue(state.pauseForRetry(generation))
            val attempt = generation
            delayed.add { if (state.acceptsNewWork(attempt)) requests.add("media/start") }
        }
        fun close(): Boolean {
            if (!state.beginClose(generation)) return false
            state.cleanupTarget(generation)?.let { requests.add("session/close:${it.host}:${it.lease}") }
            return true
        }
        fun finishClose(attempt: Long, outcome: Result<Unit>) {
            if (!state.isCurrent(attempt) || !state.isClosing()) return
            state.stop()
            result = outcome
        }
    }

    @Test fun definitiveInitialRejectionCanFinishWithoutAHostClose() {
        val state=DesktopConnectionLifecycle<Target>(); val generation=state.begin()
        assertTrue(state.finishRejectedBeforeLease(generation))
        assertFalse(state.isCurrent(generation))
        assertFalse(state.inputAllowed(generation))
        assertFalse(state.finishRejectedBeforeLease(generation))
    }

    @Test fun rejectedReplacementMustRetainAcceptedOrInheritedCleanup() {
        val state=DesktopConnectionLifecycle<Target>(); val target=Target("host", "accepted")
        val first=state.begin(); state.acceptedLease(first,target); state.pauseForRetry(first)
        assertFalse(state.finishRejectedBeforeLease(first))
        assertEquals(target,state.cleanupTarget(first))
        val replacement=state.begin(target)
        assertFalse(state.finishRejectedBeforeLease(replacement))
        assertFalse(state.finishRejectedBeforeLease(first))
        assertEquals(target,state.cleanupTarget(replacement))
    }

    @Test fun rejectionCannotFinishAnAlreadyClosingOwner() {
        val state=DesktopConnectionLifecycle<Target>(); val generation=state.begin()
        assertTrue(state.beginClose(generation))
        assertFalse(state.finishRejectedBeforeLease(generation))
        assertTrue(state.isCurrent(generation))
    }

    @Test fun pendingRetryCannotStartWhileCloseWaitsForHost() {
        val h = Harness()
        h.accept(Target("host-a", "lease-a"))
        h.failAndScheduleRetry()
        assertTrue(h.close())
        // Old media can remain alive, but a fresh peer/request cannot start.
        assertTrue(h.state.isCurrent(h.generation))
        assertFalse(h.state.inputAllowed(h.generation))
        h.delayed.removeFirst().invoke()
        assertEquals(listOf("session/close:host-a:lease-a"), h.requests)
        assertFalse(h.state.acceptedLease(h.generation, Target("host-a", "late-lease")))
        h.finishClose(h.generation, Result.success(Unit))
        assertFalse(h.state.isCurrent(h.generation))
    }

    @Test fun failureRetainsLastAcceptedLeaseForExactlyOneExplicitClose() {
        val h = Harness()
        h.accept(Target("host-a", "lease-a"))
        repeat(3) { h.failAndScheduleRetry() }
        assertFalse(h.state.inputAllowed(h.generation))
        assertEquals(Target("host-a", "lease-a"), h.state.cleanupTarget(h.generation))
        assertTrue(h.close())
        assertFalse(h.close())
        while (h.delayed.isNotEmpty()) h.delayed.removeFirst().invoke()
        assertEquals(listOf("session/close:host-a:lease-a"), h.requests)
    }

    @Test fun replacementAcknowledgementReplacesCleanupOwnership() {
        val h = Harness()
        h.accept(Target("host-a", "retired"))
        h.failAndScheduleRetry()
        h.accept(Target("host-a", "replacement"))
        assertTrue(h.state.inputAllowed(h.generation))
        h.close()
        assertEquals(listOf("session/close:host-a:replacement"), h.requests)
    }

    @Test fun oldGenerationCannotModifyOrCloseNewIdentity() {
        val h = Harness()
        h.accept(Target("host-a", "old"))
        h.failAndScheduleRetry()
        val old = h.generation
        assertTrue(h.close())
        h.state.stop()
        h.generation = h.state.begin()
        h.accept(Target("host-b", "new"))
        assertFalse(h.state.acceptedLease(old, Target("host-a", "late")))
        assertFalse(h.state.pauseForRetry(old))
        assertFalse(h.state.beginClose(old))
        assertNull(h.state.cleanupTarget(old))
        h.finishClose(old, Result.success(Unit))
        h.delayed.removeFirst().invoke()
        assertTrue(h.state.isCurrent(h.generation))
        assertTrue(h.state.inputAllowed(h.generation))
        assertEquals(Target("host-b", "new"), h.state.cleanupTarget(h.generation))
        assertEquals(listOf("session/close:host-a:old"), h.requests)
    }

    @Test fun ambiguousCloseStaysUnconfirmedAndIsNotReplayed() {
        val h = Harness()
        h.accept(Target("host-a", "lease-a"))
        h.close()
        val attempt = h.generation
        h.finishClose(attempt, Result.failure(IOException("Synthetic lost acknowledgement")))
        h.finishClose(attempt, Result.success(Unit))
        assertTrue(h.result!!.isFailure)
        assertFalse(h.state.acceptsNewWork(attempt))
        assertEquals(1, h.requests.size)
    }

    @Test fun inheritedSameSessionLeaseIsCleanupOnlyUntilNewAcknowledgement() {
        val state = DesktopConnectionLifecycle<Target>()
        val old = state.begin()
        state.acceptedLease(old, Target("host-a", "old"))
        val retained = state.cleanupTarget(old)
        val next = state.begin(retained)
        assertFalse(state.isCurrent(old))
        assertFalse(state.inputAllowed(next))
        assertEquals(retained, state.cleanupTarget(next))
        state.beginClose(next)
        assertFalse(state.acceptedLease(next, Target("host-a", "late")))
        assertEquals(retained, state.cleanupTarget(next))
    }

    @Test fun stopDropsCleanupSoUnrelatedBeginCannotInheritItAccidentally() {
        val state = DesktopConnectionLifecycle<Target>()
        val old = state.begin()
        state.acceptedLease(old, Target("host-a", "old"))
        state.stop()
        val next = state.begin()
        assertNull(state.cleanupTarget(old))
        assertNull(state.cleanupTarget(next))
        assertFalse(state.inputAllowed(next))
    }

    @Test fun authenticationRefreshAfterAcceptedLeaseReturnsOneFencedCleanupTarget() {
        val h = Harness()
        h.accept(Target("host-a", "authenticated-lease"))
        h.failAndScheduleRetry()
        val target = h.state.finishForCleanup()
        assertEquals(Target("host-a", "authenticated-lease"), target)
        assertNull(h.state.finishForCleanup())
        assertFalse(h.state.isCurrent(h.generation))
        assertFalse(h.state.inputAllowed(h.generation))
        h.delayed.removeFirst().invoke()
        assertTrue(h.requests.isEmpty())
        val replacement = h.state.begin()
        assertNull(h.state.cleanupTarget(replacement))
    }

    @Test fun authenticationFailureCannotDuplicateAnAlreadyPendingClose() {
        val h = Harness()
        h.accept(Target("host-a", "lease"))
        h.close()
        assertNull(h.state.finishForCleanup())
        assertTrue(h.state.isCurrent(h.generation))
        assertTrue(h.state.isClosing())
        assertEquals(1, h.requests.size)
    }

    @Test fun authenticationWaitsForConfirmedCloseAndFailureNeverStartsLogin() {
        for (confirmed in listOf(false,true)) {
            val h = Harness()
            h.accept(Target("host-a", "accepted"))
            assertTrue(h.close())
            assertEquals(listOf("session/close:host-a:accepted"),h.requests)
            assertFalse(h.state.acceptsNewWork(h.generation))
            h.finishClose(h.generation, if (confirmed) Result.success(Unit) else Result.failure(IOException("Lost close")))
            // Exercise the same cleanup decision as HTTP-stream and RTC refresh.
            if (canReauthenticateAfterCleanup(401,"unauthorized",h.result!!)) h.requests.add("login")
            assertEquals(if (confirmed) 2 else 1,h.requests.size)
            assertEquals(confirmed,h.requests.last()=="login")
        }
    }

    @Test fun concurrentCloseRequestsHaveOneOwner() {
        val state = DesktopConnectionLifecycle<Target>()
        val generation = state.begin()
        state.acceptedLease(generation, Target("host-a", "lease"))
        val workers = Executors.newFixedThreadPool(4)
        try {
            val gate = CountDownLatch(1)
            val accepted = AtomicInteger()
            val results = (1..20).map {
                workers.submit { gate.await(); if (state.beginClose(generation)) accepted.incrementAndGet() }
            }
            gate.countDown()
            results.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(1, accepted.get())
            assertFalse(state.acceptsNewWork(generation))
            assertTrue(state.isCurrent(generation))
        } finally { workers.shutdownNow() }
    }
}
