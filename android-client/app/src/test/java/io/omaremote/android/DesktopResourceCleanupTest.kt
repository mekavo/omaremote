package io.omaremote.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DesktopResourceCleanupTest {
    @Test fun slowRendererDisposalNeverBlocksCallerAndPrecedesReceiverDisposal() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val finished=CountDownLatch(1)
        val caller=Thread.currentThread();val order=java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            DesktopResourceCleanup.submit {
                assertNotSame(caller,Thread.currentThread())
                entered.countDown();check(release.await(3,TimeUnit.SECONDS))
                order.add("renderer")
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            // Submission must return while the renderer is still blocked on
            // its GPU fence. Parent EGL ownership cannot be destroyed early.
            DesktopResourceCleanup.submit { order.add("receiver");finished.countDown() }
            assertEquals(1L,finished.count)
            release.countDown();assertTrue(finished.await(2,TimeUnit.SECONDS))
            assertEquals(listOf("renderer","receiver"),order)
        } finally { release.countDown() }
    }
}
