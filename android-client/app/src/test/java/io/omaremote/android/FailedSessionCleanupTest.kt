package io.omaremote.android
import org.junit.Assert.*
import org.junit.Test
class FailedSessionCleanupTest {
    @Test fun teardownAndOtherHostsCannotClearUnconfirmedCleanup() {
        val fence=FailedSessionCleanup<String,String>()
        fence.retain("host-a:pin-a","lease-a")
        assertNull(fence.target("host-b:pin-b"))
        fence.confirm("host-b:pin-b","lease-a")
        assertEquals("lease-a",fence.target("host-a:pin-a"))
        fence.confirm("host-a:pin-a","lease-old")
        assertEquals("lease-a",fence.target("host-a:pin-a"))
        fence.confirm("host-a:pin-a","lease-a")
        assertNull(fence.target("host-a:pin-a"))
    }
    private data class Attempt(val epoch:Long,val lease:String?=null)
    @Test fun missingStartReplyRetainsAnUnknownLeaseAndBlocksSameHostOnly() {
        val fence=FailedSessionCleanup<String,Attempt>()
        val unknown=Attempt(1)
        fence.complete("host",unknown,Result.failure(java.io.IOException("Lost start response")))
        assertEquals(unknown,fence.target("host"))
        assertNull(fence.target("other-host"))
    }
    @Test fun definitiveRejectionDoesNotLeaveAnUnknownStartupFence() {
        val fence=FailedSessionCleanup<String,Attempt>()
        fence.complete("host",Attempt(1),Result.success(Unit))
        assertNull(fence.target("host"))
    }
    @Test fun lateCleanupForAnUnknownAttemptCannotClearANewerAttempt() {
        val fence=FailedSessionCleanup<String,Attempt>()
        val old=Attempt(1);val newer=Attempt(2)
        fence.complete("host",old,Result.failure(java.io.IOException()))
        fence.complete("host",newer,Result.failure(java.io.IOException()))
        fence.complete("host",old,Result.success(Unit))
        assertEquals(newer,fence.target("host"))
        fence.complete("host",newer,Result.success(Unit))
        assertNull(fence.target("host"))
    }
    @Test fun staleRecoveryCannotClearANewerFailedLease() {
        val fence=FailedSessionCleanup<String,String>()
        fence.retain("host","old");fence.retain("host","new")
        fence.confirm("host","old");assertEquals("new",fence.target("host"))
    }
    @Test fun freshSignInBecomesAvailableWithoutConfirmingDisconnect() {
        var now = 0L
        val fence = FailedSessionCleanup<String, String> { now }
        fence.retain("host", "old lease")
        now = 59_999
        fence.retain("host", "old lease")
        assertEquals(1L, fence.remainingMillis("host"))
        now++
        assertEquals(0L, fence.remainingMillis("host"))
        assertNull(fence.remainingMillis("other host"))
        assertEquals("old lease", fence.target("host"))
        fence.retain("host", "new lease")
        assertEquals(60_000L, fence.remainingMillis("host"))
    }
}
