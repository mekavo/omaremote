package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class LayoutPolicyHintTest {
    private val pin="a".repeat(64)
    private val lease="b".repeat(48)
    private fun hint(cap:DesktopLayoutPolicy.Capability=DesktopLayoutPolicy.Capability(true,160)) =
        LayoutPolicyHint("host:47991",pin,lease,cap,100)
    @Test fun onlyFreshPreflightForTheSamePinnedRetiringSessionCanBeReused() {
        assertTrue(hint().usableFor("host:47991",pin,lease,100))
        assertTrue(hint().usableFor("host:47991",pin,lease,1100))
        assertFalse(hint().usableFor("host:47991",pin,lease,1101))
        assertFalse(hint().usableFor("host:47991",pin,lease,99))
        assertFalse(hint().usableFor("other:47991",pin,lease,200))
        assertFalse(hint().usableFor("host:47991","c".repeat(64),lease,200))
        assertFalse(hint().usableFor("host:47991",pin,"d".repeat(48),200))
        assertFalse(hint().usableFor("host:47991",pin,null,200))
    }
    @Test fun unsupportedOrUnboundedPolicyNeverSkipsARead() {
        for(cap in listOf(DesktopLayoutPolicy.Capability(false,reason="gaming_active"),
            DesktopLayoutPolicy.Capability(true),DesktopLayoutPolicy.Capability(true,99),
            DesktopLayoutPolicy.Capability(true,201))) {
            assertFalse(hint(cap).usableFor("host:47991",pin,lease,200))
        }
    }
}
