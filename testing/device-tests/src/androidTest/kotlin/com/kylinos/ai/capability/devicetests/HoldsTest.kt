package com.kylinos.ai.capability.devicetests

import android.os.Bundle
import com.kylinos.ai.capability.contract.RuntimeResponse
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Design §20.1: exclusivity, fencing, callbacks and restarts, with independent APKs. */
class HoldsTest {
    private companion object {
        /** RuntimeConfig.holdReleaseMillis */
        const val RELEASE_MILLIS = 30_000L
    }

    @get:Rule
    val device = CleanDevice("alpha", "beta", "raw")

    private val busy = "error RESOURCE_BUSY not_started"
    private val unconfirmed = "error RESOURCE_UNCONFIRMED not_started"

    private fun actions(id: String) = Device.control(id, "stats").getStringArrayList("actions")!!.toList()
    private fun hold(state: String?) = Bundle().apply { putString("hold", state) }
    private fun rawHolds() = Device.control("raw", "raw.received").getStringArrayList("holds")!!

    private fun restartRuntime(app: TestApp) {
        app.connections.clear()
        Device.shell("am force-stop $RUNTIME")
        assertNotNull(app.connections.poll(20, TimeUnit.SECONDS))
    }

    @Test
    fun s20_1_exclusiveAcrossServices() = TestGuest().use { guest ->
        val open = guest.call("alpha", "session.open", session = "A")
        val session = open.sessionRef!!.text("id")
        val h1 = open.field("holdId")
        assertAnswer(busy, guest.call("beta", "session.act", session = "B"))
        assertNull("the refused Service was not started", Device.fixturePid("beta"))

        val (_, acting) = guest.start("alpha", "session.act", """{"millis":700}""", session = "A")
        eventually("A is acting") { actions("alpha") == listOf("A") }
        assertAnswer("one action at a time", busy, guest.call("beta", "session.act", session = "A"))
        val act = acting.get(10, TimeUnit.SECONDS)
        assertOk(act)
        assertNotEquals("each hold has its own ID", h1, act.field("holdId"))

        assertOk(guest.call("alpha", "session.act", session = "A"))
        assertAnswer("only one Service at a time, also for the holder", busy, guest.call("beta", "session.act", session = "A"))
        assertAnswer("h1 is still reserved", busy, guest.call("beta", "session.act", session = "B"))

        assertOk(guest.call("alpha", "session.close", """{"id":"$session","releaseAfterMillis":700}""", session = "A"))
        assertAnswer("the answer to close is not the release", busy, guest.call("beta", "session.act", session = "B"))
        eventually("the notification frees it") { guest.call("beta", "session.act", session = "B").summary() == "ok" }

        Device.control("beta", "busy", "true")
        assertAnswer("error SERVICE_BUSY not_started", guest.call("beta", "session.act", session = "B"))
        assertOk(guest.call("alpha", "session.act", session = "A"))
        assertEquals(listOf("B"), actions("beta"))
    }

    private fun assertAnswer(why: String, expected: String, response: RuntimeResponse) = assertEquals(why, expected, response.summary())

    @Test
    fun s20_1_localCallersWithoutASessionAndAgentsExcludeEachOther() = TestApp().use { app ->
        TestGuest().use { guest ->
            assertOk(app.call("alpha", "session.open"))
            assertAnswer(busy, guest.call("beta", "session.act", session = "A"))
            assertOk(app.call("alpha", "session.act"))
            TestApp("other").use { assertAnswer("another connection is another holder", busy, it.call("alpha", "session.act")) }
            assertAnswer("error INVALID_REQUEST not_started", guest.call("beta", "session.act"))
        }
    }

    @Test
    fun s20_1_anOldJobCannotUseTheResourceAfterItsHoldEnded() = TestGuest().use { guest ->
        val job = guest.call("alpha", "job.ui", """{"steps":100000,"millis":10}""", session = "A").jobId()
        eventually("the job acts") { actions("alpha").size > 2 }
        Device.control("alpha", "pause", "true")
        assertAnswer(busy, guest.call("beta", "session.open", session = "B"))
        // Cancelling releases the hold although the job itself hangs.
        val (_, cancelled) = guest.request("cancel", """"jobRef":{"serviceId":"fixture.alpha","jobId":"$job"}""", session = "A")
        assertEquals("true", cancelled.get(10, TimeUnit.SECONDS).result!!.text("cancelAccepted"))
        eventually("B gets the resource") { guest.call("beta", "session.open", session = "B").summary() == "ok" }

        val before = actions("alpha").size
        Device.control("alpha", "pause", "false")
        eventually("the old job was fenced off") { Device.control("alpha", "stats").getInt("fenced") == 1 }
        assertEquals("it did not touch the resource again", before, actions("alpha").size)
        assertAnswer("B keeps its hold", busy, guest.call("alpha", "session.act", session = "A"))
        assertOk(guest.call("beta", "session.act", session = "B"))
    }

    @Test
    fun s20_1_aBlockedServiceWithALiveBindingKeepsTheResourceUnconfirmed() = TestGuest().use { guest ->
        val (_, first) = guest.start("raw", "act", session = "A", timeout = 500)
        eventually("dispatched") { Device.invocations("raw") == 1 }
        Device.control("raw", "raw.block", "true")
        assertAnswer("unknown DEADLINE_EXCEEDED", first.get(5, TimeUnit.SECONDS))
        eventually("the check times out") { guest.call("beta", "session.act", session = "B").summary() == unconfirmed }
        assertOk(guest.call("beta", "echo"))
        assertAnswer("the timeout itself released nothing", unconfirmed, guest.call("alpha", "session.act", session = "A"))
        // The process is alive and could touch the screen again, so no amount of time frees the resource.
        Thread.sleep(RELEASE_MILLIS + 6_000)
        assertAnswer("still blocked", unconfirmed, guest.call("beta", "session.act", session = "B"))

        Device.control("raw", "raw.release", rawHolds()[0])
        eventually("B gets the resource") { guest.call("beta", "session.open", session = "B").summary() == "ok" }
        Device.control("raw", "raw.complete", "0", hold("active"))
        Device.control("raw", "raw.block", "false")
        Thread.sleep(300)
        assertAnswer("the late callback changed nothing", busy, guest.call("alpha", "session.act", session = "A"))
        assertOk(guest.call("beta", "session.act", session = "B"))
    }

    @Test
    fun s20_1_anInterruptedBindingKeepsTheResourceUnconfirmedUntilTheServiceVouches() = TestGuest().use { guest ->
        val (_, first) = guest.start("raw", "act", session = "A", timeout = 30_000)
        eventually("dispatched") { Device.invocations("raw") == 1 }
        Device.crash("raw")
        assertAnswer("unknown SERVICE_DISCONNECTED", first.get(5, TimeUnit.SECONDS))
        // The new process cannot tell yet what became of the old operation.
        Device.control("raw", "raw.ready", "false")
        // It answered once before it was told to be unready, so occupy the resource again.
        if (guest.call("beta", "session.act", session = "B").summary() == "ok") {
            guest.start("raw", "act", session = "A", timeout = 30_000)
            eventually("dispatched again") { Device.invocations("raw") == 1 }
            Device.shell("am force-stop $RUNTIME")
        }
        TestGuest().use { later ->
            eventually("unconfirmed") { later.call("beta", "session.act", session = "B").summary() == unconfirmed }
            assertOk(later.call("beta", "echo"))
            assertOk(later.call("alpha", "echo"))
            Device.control("raw", "raw.ready", "true")
            eventually("the ready snapshot clears it") { later.call("beta", "session.act", session = "B").summary() == "ok" }
        }
    }

    @Test
    fun s20_1_repeatedLateAndLostReleases() = TestGuest().use { guest ->
        guest.start("raw", "act", session = "A")
        eventually("dispatched") { rawHolds().size == 1 }
        val h1 = rawHolds()[0]
        // The release overtakes the terminal callback.
        Device.control("raw", "raw.release", h1)
        eventually("released") { guest.call("beta", "session.open", session = "B").summary() == "ok" }
        Device.control("raw", "raw.complete", "0", hold("reserved"))
        Device.control("raw", "raw.fail", "0", hold("released"))
        Device.control("raw", "raw.release", h1)
        Device.control("raw", "raw.release", "hold-unknown")
        Thread.sleep(300)
        assertAnswer("B still holds the resource", busy, guest.call("alpha", "session.act", session = "A"))
        assertFalse("the released hold did not come back", Device.holdRecord().contains(h1))
        assertOk(guest.call("beta", "session.act", session = "B"))
    }

    @Test
    fun s20_1_aMissingHoldStateIsCheckedWithTheService() = TestGuest().use { guest ->
        val (_, first) = guest.start("raw", "act", session = "A")
        eventually("dispatched") { rawHolds().size == 1 }
        Device.control("raw", "raw.snapshot", "0")
        Device.control("raw", "raw.complete", "0", hold(null))
        assertEquals("ok", first.get(5, TimeUnit.SECONDS).summary())
        Thread.sleep(500)
        assertAnswer("the Service still reports it", busy, guest.call("beta", "session.act", session = "B"))
        // The release notification got lost. The snapshot after a restart shows that the hold is gone.
        Device.control("raw", "raw.snapshot", "")
        Device.shell("am force-stop $RUNTIME")
        TestGuest().use { later -> eventually("cleared") { later.call("beta", "session.act", session = "B").summary() == "ok" } }
    }

    @Test
    fun s20_1_aRuntimeRestartWithoutHoldsBindsNobody() = TestApp().use { app ->
        assertOk(app.call("alpha", "session.act"))
        Device.fixtures.take(3).forEach { Device.shell("am force-stop com.example.fixture.$it") }
        restartRuntime(app)
        assertEquals(3, app.services().size)
        Thread.sleep(500)
        assertEquals(listOf(null, null, null), listOf("alpha", "beta", "raw").map(Device::fixturePid))
        assertOk(app.call("beta", "session.act"))
        assertNull(Device.fixturePid("alpha"))
    }

    @Test
    fun s20_1_aRuntimeRestartChecksOnlyTheRecordedService() = TestGuest().use { guest ->
        val opened = guest.call("alpha", "session.open", session = "A").sessionRef!!.text("id")
        assertTrue(Device.holdRecord().contains("fixture.alpha"))
        Device.shell("am force-stop $RUNTIME")
        TestGuest().use { later ->
            val answer = later.call("beta", "session.act", session = "B").summary()
            assertTrue("never granted, was $answer", answer == unconfirmed || answer == busy)
            eventually("confirmed as reserved") { later.call("beta", "session.act", session = "B").summary() == busy }
            assertEquals("others were left alone", listOf(null, null), listOf("beta", "raw").map(Device::fixturePid))
            assertOk(later.call("alpha", "session.act", session = "A"))
            assertOk(later.call("alpha", "session.close", """{"id":"$opened"}""", session = "A"))
            eventually("released") { later.call("beta", "session.act", session = "B").summary() == "ok" }
        }
    }

    @Test
    fun s20_1_aDamagedRecordAsksEveryDeclaringService() = TestApp().use { app ->
        assertOk(app.call("alpha", "session.act"))
        Device.fixtures.take(3).forEach { Device.shell("am force-stop com.example.fixture.$it") }
        Device.shell("run-as $RUNTIME cp /proc/self/cmdline files/holds.json")
        restartRuntime(app)
        eventually("all three were asked") { listOf("alpha", "beta", "raw").all { Device.fixturePid(it) != null } }
        eventually("and then the resource is free") { app.call("beta", "session.act").summary() == "ok" }
    }

    /** Returns the seconds until another Agent gets the resource. */
    private fun TestGuest.secondsUntilFree(): Double {
        val start = System.nanoTime()
        eventually("the resource is free", 60_000) {
            val answer = call("beta", "session.act", session = "B").summary()
            assertTrue("was $answer", answer in listOf("ok", busy, unconfirmed))
            answer == "ok"
        }
        return (System.nanoTime() - start) / 1e9
    }

    @Test
    fun s20_1_uninstallingTheHolderFreesTheResourceAtOnce() = TestGuest().use { guest ->
        assertOk(guest.call("alpha", "session.open", session = "A"))
        assertAnswer(busy, guest.call("beta", "session.act", session = "B"))
        Device.uninstall("alpha")
        val seconds = guest.secondsUntilFree()
        assertTrue("took $seconds s", seconds < 10)
        // The binding dies slightly before the package change is announced.
        eventually("the route is gone") { guest.call("alpha", "session.act", session = "A").error?.code == "CAPABILITY_UNAVAILABLE" }
        assertFalse(Device.holdRecord().contains("fixture.alpha"))
    }

    @Test
    fun s20_1_aHolderUninstalledWhileTheRuntimeWasDownIsForgotten() {
        TestGuest().use { assertOk(it.call("alpha", "session.open", session = "A")) }
        Device.shell("am force-stop $RUNTIME")
        assertTrue(Device.holdRecord().contains("fixture.alpha"))
        Device.uninstall("alpha")
        TestGuest().use { later -> later.secondsUntilFree().let { assertTrue("took $it s", it < 10) } }
    }

    @Test
    fun s20_1_aHolderThatCannotStartAgainIsReleasedAfterTheLimit() = TestGuest().use { guest ->
        guest.start("raw", "act", session = "A", timeout = 60_000)
        eventually("dispatched") { rawHolds().size == 1 }
        val old = rawHolds()[0]
        Device.control("raw", "raw.broken", "true")
        Device.crash("raw")
        val seconds = guest.secondsUntilFree()
        assertTrue("took $seconds s", seconds in 25.0..45.0)
        assertFalse(Device.holdRecord().contains(old))

        // Repaired, it is an ordinary Service again and gets a hold of its own.
        Device.control("raw", "raw.broken", "false")
        eventually("it is called again", 30_000) {
            guest.start("raw", "act", session = "A", timeout = 2_000).second.get(5, TimeUnit.SECONDS)
            rawHolds().isNotEmpty()
        }
        assertFalse(old in rawHolds())
        assertNotEquals("ok", guest.call("beta", "session.act", session = "B").summary())
    }

    @Test
    fun s20_1_aDisabledHolderIsReleasedAfterTheLimit() = TestGuest().use { guest ->
        assertOk(guest.call("alpha", "session.open", session = "A"))
        Device.shell("pm disable-user --user 0 com.example.fixture.alpha")
        val seconds = guest.secondsUntilFree()
        assertTrue("took $seconds s", seconds in 25.0..45.0)
    }

    @Test
    fun s20_1_aScreenThatOutlivesItsServiceKeepsTheResource() = TestGuest().use { guest ->
        guest.call("alpha", "screen.show", session = "A").jobId()
        Device.shell("am start -W -n com.example.fixture.alpha/com.example.fixture.HoldActivity")
        assertNotNull(Device.pid("com.example.fixture.alpha:ui"))
        Device.crash("alpha")
        assertNotNull("the screen is still open", Device.pid("com.example.fixture.alpha:ui"))
        eventually("the restarted Service reports the hold") { guest.call("beta", "session.act", session = "B").summary() == busy }
        Thread.sleep(500)
        assertAnswer(busy, guest.call("beta", "session.act", session = "B"))
        Device.shell("am start -W --activity-single-top -n com.example.fixture.alpha/com.example.fixture.HoldActivity --ez finish true")
        eventually("closing the screen releases it") { guest.call("beta", "session.act", session = "B").summary() == "ok" }
    }
}
