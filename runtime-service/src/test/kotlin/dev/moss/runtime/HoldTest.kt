package dev.moss.runtime

import dev.moss.runtime.contract.HoldState
import dev.moss.runtime.resource.FileHoldStore
import dev.moss.runtime.resource.Hold
import dev.moss.runtime.resource.Holder
import dev.moss.runtime.resource.HostHoldVerifier
import dev.moss.runtime.spi.ResourceSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Design §6.2, §7.3 and §14. */
class HoldTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val first = FakeService("first", capability("act", exclusive = true), capability("read"), capability("stop"))
    private val second = FakeService("second", capability("act", exclusive = true), capability("read"))

    private fun TestClient.outcome(service: String, session: String?) = answer(call(service, "act", session = session))

    private fun unready() = ResourceSnapshot().also { it.ready = false; it.holds = emptyArray() }

    @Test
    fun sessionScenarioOfTheDesign(): Unit = Harness(first, second).use { harness ->
        val client = harness.guest()
        // A opens a session: h1 stays reserved.
        val open = client.call("first", "act", session = "a")
        val h1 = first.next()
        h1.complete(hold = "reserved")
        assertEquals("ok", client.answer(open).status())

        // B is refused at once and nothing reaches a Service.
        val refused = client.outcome("second", "b")
        assertEquals("RESOURCE_BUSY", refused.code())
        assertEquals("not_started", refused.execution())
        assertEquals("the refused Service was not even bound", 0, second.binds.get())

        // A acts within the session: h2 is separate, and a concurrent action of A is refused.
        val act = client.call("first", "act", session = "a")
        val h2 = first.next()
        assertNotEquals(h1.request.holdId, h2.request.holdId)
        assertEquals("RESOURCE_BUSY", client.outcome("second", "a").code())
        h2.complete(hold = "released")
        assertEquals("ok", client.answer(act).status())

        // A may go on right away, also with another Service. B still has to wait for h1.
        val elsewhere = client.call("second", "act", session = "a")
        second.next().complete(hold = "released")
        assertEquals("ok", client.answer(elsewhere).status())
        assertEquals("RESOURCE_BUSY", client.outcome("second", "b").code())

        // Closing: the answer alone does not prove the release, the notification does.
        val close = client.call("first", "stop", session = "a")
        first.next().complete()
        assertEquals("ok", client.answer(close).status())
        assertEquals("RESOURCE_BUSY", client.outcome("second", "b").code())
        first.control!!.onResourceReleased(h1.request.holdId)
        eventually("h1 is released") { harness.store.saved.isEmpty() }

        val job = client.call("second", "act", session = "b")
        val h3 = second.next()
        h3.complete(hold = "active")
        client.answer(job)
        assertEquals("RESOURCE_BUSY", client.outcome("first", "a").code())
        second.control!!.onResourceReleased(h3.request.holdId)
        eventually("h3 is released") { harness.store.saved.isEmpty() }
    }

    @Test
    fun aBusyServiceLeavesNoHoldBehind(): Unit = Harness(first).use { harness ->
        val client = harness.local()
        val request = client.call("first", "act", session = "a")
        first.next().fail("SERVICE_BUSY", "not_started", hold = "released")
        assertEquals("SERVICE_BUSY", client.answer(request).code())
        assertTrue(harness.store.saved.isEmpty())
        client.call("first", "act", session = "b")
        first.next()
    }

    @Test
    fun localCallersWithoutASessionExcludeAgentsAndLoseTheirHoldIdentityOnReconnect(): Unit = Harness(first).use { harness ->
        val local = harness.local()
        val request = local.call("first", "act")
        first.next().also { assertTrue(it.request.sessionId.startsWith("runtime-local:")) }.complete(hold = "reserved")
        local.answer(request)
        val guest = harness.guest()
        assertEquals("RESOURCE_BUSY", guest.outcome("first", "a").code())
        local.close()
        assertEquals("a new connection does not inherit the hold", "RESOURCE_BUSY", harness.local().outcome("first", null).code())
        assertEquals("a guest must name its Agent", "INVALID_REQUEST", guest.outcome("first", null).code())
    }

    @Test
    fun aTimeoutOrAnAcceptedCancellationDoesNotReleaseAnything(): Unit = Harness(first).use { harness ->
        val client = harness.guest()
        val request = client.call("first", "act", session = "a", timeoutMillis = 150)
        val received = first.next()
        first.snapshot = { readySnapshot(holdOf(received.request, "active")) }
        assertTrue(client.answer(client.cancel(request, session = "a")).accepted())
        assertEquals("unknown", client.answer(request).status())
        assertEquals("RESOURCE_BUSY", client.outcome("first", "b").code())
        assertEquals(1, harness.store.saved.size)
        // The late terminal callback is what frees it.
        received.complete(hold = "released")
        eventually("the hold is released") { harness.store.saved.isEmpty() }
    }

    @Test
    fun aMissingHoldStateCountsAsActiveAndIsChecked(): Unit = Harness(first).use { harness ->
        val client = harness.guest()
        val asked = CountDownLatch(1)
        first.snapshot = { asked.countDown(); readySnapshot() }
        val request = client.call("first", "act", session = "a")
        first.next().complete(hold = null)
        client.answer(request)
        assertTrue("the Service is asked", asked.await(2, TimeUnit.SECONDS))
        eventually("the ready snapshot clears it") { harness.store.saved.isEmpty() }
    }

    @Test
    fun repeatedLateAndForeignReleasesChangeNothingElse(): Unit = Harness(first, second).use { harness ->
        val client = harness.guest()
        val one = client.call("first", "act", session = "a")
        val h1 = first.next()
        // The release overtakes the terminal callback, which must not bring the hold back.
        first.control!!.onResourceReleased(h1.request.holdId)
        eventually("released") { harness.store.saved.isEmpty() }
        h1.complete(hold = "reserved")
        client.answer(one)
        assertTrue(harness.store.saved.isEmpty())

        val two = client.call("second", "act", session = "b")
        val h2 = second.next()
        h2.complete(hold = "reserved")
        client.answer(two)
        first.control!!.onResourceReleased(h1.request.holdId)
        first.control!!.onResourceReleased(h2.request.holdId)
        first.control!!.onResourceReleased("hold-unknown")
        assertEquals("RESOURCE_BUSY", client.outcome("first", "a").code())
        assertEquals(listOf(h2.request.holdId), harness.store.saved.map { it.holdId })
    }

    @Test
    fun anUnconfirmedHoldBlocksOnlyConflictsAndOldCallbacksCannotTouchTheNextHolder(): Unit = Harness(first, second).use { harness ->
        val client = harness.guest()
        val job = client.call("first", "act", session = "a")
        val old = first.next()
        val oldControl = first.control!!
        first.snapshot = ::unready
        first.die()
        assertEquals("unknown", client.answer(job).status())

        val refused = client.outcome("second", "b")
        assertEquals("RESOURCE_UNCONFIRMED", refused.code())
        assertEquals("not_started", refused.execution())
        eventually("the check gives up") { harness.telemetry.dump().contains("has not finished recovery") }
        assertEquals("giving up does not free the resource", "RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
        assertEquals("RESOURCE_UNCONFIRMED", client.outcome("first", "a").code())
        assertEquals(1, harness.store.saved.size)
        val unrelated = client.call("second", "read")
        second.next().complete()
        assertEquals("ok", client.answer(unrelated).status())

        // The Service can finally vouch for the old job being gone.
        first.snapshot = { readySnapshot() }
        eventually("the hold is cleared") {
            val attempt = client.call("second", "act", session = "b")
            second.invocations.poll(100, TimeUnit.MILLISECONDS)?.also { it.complete(hold = "reserved"); client.answer(attempt) } != null
        }
        val holder = harness.store.saved.single()
        assertEquals("b", holder.holder.sessionId)

        // The old job wakes up: neither its result nor its release may change B's hold.
        old.complete(hold = "active")
        oldControl.onResourceReleased(holder.holdId)
        oldControl.onResourceReleased(old.request.holdId)
        Thread.sleep(50)
        assertEquals(listOf(holder), harness.store.saved)
    }

    @Test
    fun aBlockedServiceWithAHealthyBindingIsTreatedTheSame(): Unit = Harness(first, second).use { harness ->
        val client = harness.guest()
        val job = client.call("first", "act", session = "a", timeoutMillis = 100)
        val old = first.next()
        val unblock = CountDownLatch(1)
        first.snapshot = { unblock.await(); readySnapshot() }
        assertEquals("unknown", client.answer(job).status())
        eventually("the check times out") { client.outcome("second", "b").code() == "RESOURCE_UNCONFIRMED" }
        val unrelated = client.call("second", "read")
        second.next().complete()
        assertEquals("ok", client.answer(unrelated).status())

        // The Service recovers and reports the release itself.
        first.control!!.onResourceReleased(old.request.holdId)
        eventually("B gets the resource") {
            val attempt = client.call("second", "act", session = "b")
            second.invocations.poll(100, TimeUnit.MILLISECONDS)?.also { it.complete(hold = "reserved"); client.answer(attempt) } != null
        }
        old.complete(hold = "active")
        unblock.countDown()
        Thread.sleep(50)
        assertEquals("b", harness.store.saved.single().holder.sessionId)
    }

    @Test
    fun aReleaseDuringTheCheckIsNotUndoneByTheOlderSnapshot(): Unit = Harness(first).use { harness ->
        val client = harness.guest()
        val request = client.call("first", "act", session = "a")
        val received = first.next()
        val reading = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        first.snapshot = {
            val before = readySnapshot(holdOf(received.request, "reserved"))
            reading.countDown()
            proceed.await(1, TimeUnit.SECONDS)
            before
        }
        received.complete(hold = null)
        client.answer(request)
        assertTrue(reading.await(2, TimeUnit.SECONDS))
        first.control!!.onResourceReleased(received.request.holdId)
        eventually("released") { harness.store.saved.isEmpty() }
        proceed.countDown()
        eventually("the check ends") { harness.telemetry.counter("hold_check_finished") > 0 }
        assertTrue(harness.store.saved.isEmpty())
    }

    private fun stored(service: FakeService, session: String = "a") =
        Hold("hold-old", UI, Holder("guest:vm", session), service.serviceId, service.packageName, HoldState.ACTIVE)

    @Test
    fun aRestartWithAnEmptyRecordContactsNobody(): Unit = Harness(first, second, store = MemoryHoldStore()).use { harness ->
        val client = harness.guest()
        client.discover()
        assertEquals(0, first.binds.get() + second.binds.get())
        client.call("second", "act", session = "a")
        second.next()
        assertEquals(0, first.binds.get())
    }

    @Test
    fun aRestartChecksOnlyServicesNamedInTheRecord() {
        val vouch = AtomicBoolean()
        first.snapshot = {
            if (!vouch.get()) unready()
            else readySnapshot(dev.moss.runtime.spi.ResourceHold().also {
                it.resourceId = UI; it.holdId = "hold-old"; it.callerId = "guest:vm"; it.sessionId = "a"; it.holdState = "reserved"
            })
        }
        Harness(first, second, store = MemoryHoldStore(listOf(stored(first)))).use { harness ->
            val client = harness.guest("vm")
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            assertEquals(0, second.binds.get())
            vouch.set(true)
            eventually("the hold is confirmed") { client.outcome("second", "b").code() == "RESOURCE_BUSY" }
            // The same Agent continues its session after the restart.
            val request = client.call("first", "act", session = "a")
            first.next().complete(hold = "released")
            assertEquals("ok", client.answer(request).status())
            first.control!!.onResourceReleased("hold-old")
            eventually("released") { harness.store.saved.isEmpty() }
        }
    }

    @Test
    fun aLostRecordMakesEveryDeclaringServiceReport() {
        val reader = FakeService("reader", capability("read"))
        val ready = AtomicBoolean()
        second.snapshot = { if (ready.get()) readySnapshot() else unready() }
        Harness(first, second, reader, store = MemoryHoldStore(lost = true)).use { harness ->
            val client = harness.guest()
            eventually("both are asked") { first.binds.get() > 0 && second.binds.get() > 0 }
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("first", "a").code())
            assertEquals("Services without the resource are left alone", 0, reader.binds.get())
            ready.set(true)
            eventually("everyone reported") {
                val attempt = client.call("first", "act", session = "a")
                first.invocations.poll(100, TimeUnit.MILLISECONDS) != null || client.answer(attempt).code() != "RESOURCE_UNCONFIRMED"
            }
        }
    }

    @Test
    fun removingAServiceKeepsItsHoldUntilTheHostCanVerifyIt() {
        val gone = AtomicBoolean()
        Harness(first, second, verifier = HostHoldVerifier { gone.get() }).use { harness ->
            val client = harness.guest()
            val request = client.call("first", "act", session = "a")
            first.next().complete(hold = "active")
            client.answer(request)
            harness.uninstall(first)
            eventually("unconfirmed") { client.outcome("second", "b").code() == "RESOURCE_UNCONFIRMED" }
            assertEquals("CAPABILITY_UNAVAILABLE", client.outcome("first", "a").code())
            assertEquals(1, harness.store.saved.size)
            gone.set(true)
            eventually("verified") {
                client.call("second", "act", session = "b")
                second.invocations.poll(100, TimeUnit.MILLISECONDS) != null
            }
        }
    }

    @Test
    fun theFileSurvivesARestartButNotARebootAndReportsDamage() {
        val file = folder.root.resolve("holds.json")
        assertTrue("a missing record is a lost record", FileHoldStore(file, "boot-1").initial.lost)
        val hold = stored(first)
        FileHoldStore(file, "boot-1").save(listOf(hold), complete = true)
        FileHoldStore(file, "boot-1").initial.let {
            assertEquals(listOf(hold), it.holds)
            assertFalse(it.lost)
        }
        FileHoldStore(file, "boot-2").initial.let {
            assertTrue(it.holds.isEmpty())
            assertFalse("a reboot is not damage", it.lost)
        }
        FileHoldStore(file, "boot-1").save(listOf(hold), complete = false)
        FileHoldStore(file, "boot-1").initial.let {
            assertEquals(listOf(hold), it.holds)
            assertTrue("reports are still missing", it.lost)
        }
        file.writeText(file.readText().replace("active", "reserved"))
        assertTrue("edited content fails the digest", FileHoldStore(file, "boot-1").initial.lost)
        file.writeText(file.readText().take(20))
        assertTrue(FileHoldStore(file, "boot-1").initial.lost)
    }

    private val frequentChecks = RuntimeConfig(
        syncCallTimeoutMillis = 150, holdCheckAttempts = 2, holdCheckRetryMillis = 20, holdCheckAfterTimeoutMillis = 20, holdStaleMillis = 30,
    )

    @Test
    fun aSnapshotThatOvertookTheRequestDoesNotFreeTheResource(): Unit = Harness(first, second, config = frequentChecks).use { harness ->
        val client = harness.guest()
        val open = client.call("first", "act", session = "a")
        val h1 = first.next()
        h1.complete(hold = "reserved")
        client.answer(open)
        first.snapshot = { readySnapshot(*first.received.map { holdOf(it.request, if (it === h1) "reserved" else "active") }.toTypedArray()) }

        // The next action of A waits in the queue of the Service, which therefore does not report it.
        first.queueing = true
        val act = client.call("first", "act", session = "a")
        eventually("the action was dispatched") { harness.store.saved.size == 2 }
        val checks = harness.telemetry.counter("hold_check_started")
        eventually("several checks ran") { harness.telemetry.counter("hold_check_started") > checks + 2 }
        assertEquals("both holds are still known", 2, harness.store.saved.size)
        assertEquals("not_started", client.outcome("second", "b").execution())
        assertEquals("not_started", client.outcome("second", "a").execution())

        first.deliverQueued()
        val h2 = first.next()
        eventually("confirmed") { client.outcome("second", "a").code() == "RESOURCE_BUSY" }
        h2.complete(hold = "released")
        assertEquals("ok", client.answer(act).status())
    }

    @Test
    fun aRequestOfTheEarlierRuntimeStillInTheQueueKeepsItsHold() {
        first.queueing = true
        Harness(first, second, store = MemoryHoldStore(listOf(stored(first)))).use { harness ->
            val client = harness.guest()
            // The Service has not even seen the old request and would truthfully report nothing.
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            Thread.sleep(400)
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            first.deliverQueued()
            eventually("released after the queue was handled") { harness.store.saved.isEmpty() }
        }
    }

    @Test
    fun aSuspendedServiceRecoversAlsoWithoutAnyHoldLeft(): Unit = Harness(first).use { harness ->
        val client = harness.guest()
        val request = client.call("first", "act", session = "a", timeoutMillis = 100)
        val received = first.next()
        val gate = CountDownLatch(1)
        first.snapshot = { gate.await(); readySnapshot() }
        client.answer(request)
        eventually("the check gave up") { harness.core.dump().contains("suspended first") }
        gate.countDown()
        received.complete(hold = "released")
        eventually("exclusive calls work again") {
            val attempt = client.call("first", "act", session = "b")
            first.invocations.poll(50, TimeUnit.MILLISECONDS)?.also { it.complete(hold = "released") } != null && client.answer(attempt).status() == "ok"
        }
    }

    @Test
    fun aServiceThatReportsLateAfterALostRecordIsAskedAgain() {
        val ready = AtomicBoolean()
        first.snapshot = { if (ready.get()) readySnapshot() else unready() }
        Harness(first, second, store = MemoryHoldStore(lost = true)).use { harness ->
            val client = harness.guest()
            eventually("the check gave up") { harness.core.dump().contains("suspended first") }
            assertFalse("a restart now must not trust the record", harness.store.complete)
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "a").code())
            ready.set(true)
            eventually("the other Service can be used") {
                client.call("second", "act", session = "a")
                second.invocations.poll(50, TimeUnit.MILLISECONDS) != null
            }
            assertTrue(harness.store.complete)
        }
    }
}
