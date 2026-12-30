package com.kylinos.ai.capability.devicetests

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §20.1, device reboot. The test script runs the phases around a real reboot. */
class RebootTest {
    @Test
    fun phase1_leaveAHoldBehind() {
        CleanDevice.prepare("alpha", "beta")
        TestGuest().use { guest ->
            assertOk(guest.call("alpha", "session.open", session = "A"))
            assertAnswer("error RESOURCE_BUSY not_started", guest.call("beta", "session.act", session = "B"))
        }
        assertTrue(Device.holdRecord().contains("fixture.alpha"))
    }

    @Test
    fun phase2_theRebootClearedIt() {
        TestGuest().use { guest -> assertOk(guest.call("beta", "session.act", session = "B")) }
        assertEquals("the old Service was not contacted", null, Device.fixturePid("alpha"))
    }
}
