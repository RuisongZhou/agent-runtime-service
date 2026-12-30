package com.kylinos.ai.capability

import android.os.DeadObjectException
import com.kylinos.ai.capability.binding.ServiceProcesses
import com.kylinos.ai.capability.catalog.ServiceApprovals
import com.kylinos.ai.capability.catalog.ServiceTrust
import com.kylinos.ai.capability.catalog.owner
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.resource.AcquireResult
import com.kylinos.ai.capability.resource.FileHoldStore
import com.kylinos.ai.capability.resource.Hold
import com.kylinos.ai.capability.resource.HoldOwner
import com.kylinos.ai.capability.resource.HoldRegistry
import com.kylinos.ai.capability.resource.Holder
import com.kylinos.ai.capability.spi.ResourceSnapshot
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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

        // A may go on right away with the same Service. The other Service has to wait for h1, whoever asks.
        val again = client.call("first", "act", session = "a")
        first.next().complete(hold = "released")
        assertEquals("ok", client.answer(again).status())
        assertEquals("RESOURCE_BUSY", client.outcome("second", "a").code())
        assertEquals("RESOURCE_BUSY", client.outcome("second", "b").code())
        assertEquals("still not bound", 0, second.binds.get())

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
        Hold("hold-old", UI, Holder("guest:vm", session), service.serviceId, service.packageName, HoldState.ACTIVE, service.signer)

    private val telemetry = Telemetry { _, _ -> }

    @Test
    fun stoppingWhileAnActionRunsDoesNotLetTheNextOwnerFreeIt() {
        val policy = Pairings(folder.root.resolve("agents.json"), telemetry, serviceFile = folder.root.resolve("services.json"))
        val first = FakeService("example.first", capability("act", exclusive = true)).apply { trust = ServiceTrust.USER }
        val replacement = FakeService("example.first", capability("read"), packageName = "other.app").apply {
            trust = ServiceTrust.USER
            signer = secret(2)
        }
        Harness(first, replacement, second, config = patient, policy = policy).use { harness ->
            fun change(app: FakeService, action: String) = harness.core.catalog.manage {
                val entry = app.entry()
                assertEquals("done", decide(approvals.revision, ServiceApprovals.Decision(action, entry.owner, entry.identity.uid, emptySet()), policy))
            }
            change(first, "allow")
            change(replacement, "allow")
            val client = harness.guest()
            val request = client.call("example.first", "act", session = "a")
            val pending = first.next()
            val original = harness.store.saved.single()
            change(first, "disable")
            eventually("the stopped owner is unavailable") { harness.core.dump().contains("suspended example.first") }
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            assertEquals(0, first.unbinds.get())
            pending.complete(hold = "active")
            assertEquals("ok", client.answer(request).status())
            eventually("the call has settled") { first.unbinds.get() == 1 }
            change(first, "remove")
            assertEquals(0, replacement.binds.get())
            val read = client.call("example.first", "read")
            replacement.next().complete()
            assertEquals("ok", client.answer(read).status())
            replacement.control!!.onResourceReleased(original.holdId)
            eventually("a foreign release is ignored") { harness.core.dump().contains("hold_release_ignored") }
            harness.uninstall(first, processEnds = false)
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            assertEquals(listOf(original), harness.store.saved)
            first.endProcess()
            eventually("only the original process needed to end") { harness.store.saved.isEmpty() }
            assertTrue(obtains(client, second))
        }
    }

    @Test
    fun anUnwritableOwnerRecordCannotGrantAnAction() {
        val file = folder.root.resolve("holds.json")
        FileHoldStore(file, "boot").save(emptyList(), complete = true)
        val registry = HoldRegistry(FileHoldStore(file, "boot"), telemetry)
        assertTrue(folder.root.resolve("holds.json.tmp").mkdir())
        val result = runCatching { registry.acquire(UI, Holder("guest:vm", "a"), first.serviceId, first.packageName, first.signer, 1) }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(registry.holds().isEmpty())
        assertTrue(FileHoldStore(file, "boot").initial.holds.isEmpty())
    }

    @Test
    fun lateEvidenceCannotUndoAStopOrFreeANewerHold() {
        val registry = HoldRegistry(MemoryHoldStore(), telemetry)
        val owner = HoldOwner(first.entry())
        fun acquire(generation: Long): String {
            val result = registry.acquire(UI, Holder("guest:vm", "a"), first.serviceId, first.packageName, first.signer, generation)
            return (result as AcquireResult.Granted).holdId.also(registry::onDispatched)
        }
        val old = acquire(1)
        val snapshot = registry.beginCheck()
        val stopped = registry.markUnconfirmed(owner)
        registry.applySnapshot(first.entry(), 1, readySnapshot(), snapshot)
        assertEquals(false, registry.status().holds.single().second)
        assertTrue(registry.onTerminal(old, 1, HoldState.RELEASED))
        val next = acquire(2)
        registry.markUnconfirmed(owner)
        registry.releaseLost(owner, stopped)
        assertEquals(next, registry.holds().single().holdId)
    }

    @Test
    fun aNewOwnerCannotContinueAReservationOrSettleItWithASnapshotOrNotification() {
        val registry = HoldRegistry(MemoryHoldStore(), telemetry)
        val holder = Holder("guest:vm", "a")
        val granted = registry.acquire(UI, holder, first.serviceId, first.packageName, first.signer, 1) as AcquireResult.Granted
        registry.onDispatched(granted.holdId)
        registry.onTerminal(granted.holdId, 1, HoldState.RESERVED)
        val reserved = registry.holds().single()
        val entry = first.entry()
        for (identity in listOf(entry.identity.copy(packageName = "other.app"), entry.identity.copy(signerDigest = secret(2)))) {
            val other = entry.copy(identity = identity)
            assertEquals(AcquireResult.Refused(true), registry.acquire(UI, holder, first.serviceId, identity.packageName, identity.signerDigest, 2))
            assertFalse(registry.onReleased(granted.holdId, other))
            registry.applySnapshot(other, 2, readySnapshot(), registry.beginCheck())
            val forged = com.kylinos.ai.capability.spi.ResourceHold().apply { holdId = granted.holdId; holdState = "active" }
            registry.applySnapshot(other, 2, readySnapshot(forged), registry.beginCheck())
            registry.onTerminal(granted.holdId, 2, HoldState.RELEASED)
            assertEquals(listOf(reserved to true), registry.status().holds)
        }
        first.versionCode++
        assertTrue(registry.onReleased(granted.holdId, first.entry()))
    }

    @Test
    fun aRuntimeRestartNeverAsksTheReplacementSignerToCheckThePreviousHold() {
        val file = folder.root.resolve("holds.json")
        val old = stored(first)
        FileHoldStore(file, "boot").save(listOf(old), complete = true)
        first.signer = secret(2)
        val store = MemoryHoldStore(FileHoldStore(file, "boot").initial.holds)
        val snapshots = AtomicInteger()
        first.snapshot = { snapshots.incrementAndGet(); readySnapshot() }
        Harness(first, second, config = patient, store = store).use { harness ->
            val client = harness.guest()
            eventually("the previous signer cannot be reached") { harness.core.dump().contains("suspended first") }
            assertEquals(0, first.binds.get())
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("first", "a").code())
            val read = client.call("first", "read")
            first.next().complete()
            assertEquals("ok", client.answer(read).status())
            first.control!!.onResourceReleased(old.holdId)
            eventually("a release from the replacement is rejected") { harness.core.dump().contains("hold_release_ignored") }
            assertEquals(0, snapshots.get())
            assertEquals(listOf(old), store.saved)
            harness.uninstall(first)
            eventually("the package is gone") { store.saved.isEmpty() }
            assertTrue(obtains(client, second))
        }
    }

    @Test
    fun anUninstalledPackageAfterARestartNeedsNoAnswerFromTheNewPackage() {
        val replacement = FakeService("first", capability("act", exclusive = true), packageName = "other.app")
        Harness(replacement, config = patient, store = MemoryHoldStore(listOf(stored(first)))).use { harness ->
            eventually("the original package is gone") { harness.store.saved.isEmpty() }
            assertEquals(0, replacement.binds.get())
            assertTrue(obtains(harness.guest(), replacement))
        }
    }

    @Test
    fun anInterruptedRecoveryStillRequiresTheOriginalReporter() {
        val file = folder.root.resolve("holds.json")
        val original = first.entry()
        val registry = HoldRegistry(FileHoldStore(file, "boot"), telemetry)
        registry.requireReports(listOf(original, second.entry()))
        registry.applySnapshot(second.entry(), 1, readySnapshot(), registry.beginCheck())
        first.signer = secret(2)
        val restarted = HoldRegistry(FileHoldStore(file, "boot"), telemetry)
        assertEquals(setOf("first"), restarted.requireReports(listOf(first.entry(), second.entry())))
        restarted.applySnapshot(first.entry(), 2, readySnapshot(), restarted.beginCheck())
        assertEquals(setOf(HoldOwner(original)), restarted.ownersOf("first"))
        assertEquals(AcquireResult.Refused(true), restarted.wouldRefuse(UI, Holder("guest:vm", "a"), "second"))
        assertTrue(FileHoldStore(file, "boot").initial.lost)
        restarted.applySnapshot(original, 3, readySnapshot(), restarted.beginCheck())
        assertFalse(FileHoldStore(file, "boot").initial.lost)
    }

    @Test
    fun aLegacyRecordOnlyAcceptsTheOriginalPackageSignedByTheRuntime() {
        val file = folder.root.resolve("holds.json")
        val legacy = stored(first).copy(signerDigest = null)
        FileHoldStore(file, "boot").save(listOf(legacy), complete = true)
        assertFalse(file.readText().contains("signerDigest"))
        val registry = HoldRegistry(FileHoldStore(file, "boot"), telemetry)
        val entry = first.entry()
        for (other in listOf(entry.copy(trust = ServiceTrust.USER), entry.copy(trust = ServiceTrust.CONFIGURED),
            entry.copy(identity = entry.identity.copy(packageName = "other.app")))) {
            assertEquals(legacy.owner, registry.pinLegacy(legacy.owner, other))
            registry.applySnapshot(other, 1, readySnapshot(), registry.beginCheck())
            assertFalse(registry.onReleased(legacy.holdId, other))
            assertEquals(listOf(legacy), registry.holds())
        }
        val blocker = folder.root.resolve("holds.json.tmp")
        assertTrue(blocker.mkdir())
        assertEquals(legacy.owner, registry.pinLegacy(legacy.owner, entry))
        assertEquals(listOf(legacy), registry.holds())
        assertTrue(blocker.delete())
        assertEquals(HoldOwner(entry), registry.pinLegacy(legacy.owner, entry))
        assertEquals(listOf(stored(first)), FileHoldStore(file, "boot").initial.holds)
        registry.applySnapshot(entry, 2, readySnapshot(), registry.beginCheck())
        assertTrue(registry.holds().isEmpty())
    }

    @Test
    fun aLegacyRecordDoesNotCauseABindToAConfiguredSigner() {
        first.trust = ServiceTrust.CONFIGURED
        val legacy = stored(first).copy(signerDigest = null)
        Harness(first, store = MemoryHoldStore(listOf(legacy))).use { harness ->
            eventually("no verified signer for the legacy hold") { harness.core.dump().contains("suspended first") }
            assertEquals(0, first.binds.get())
            assertEquals(listOf(legacy), harness.store.saved)
        }
        first.trust = ServiceTrust.SAME_SIGNER
        Harness(first, store = MemoryHoldStore(listOf(legacy))).use { harness ->
            eventually("the Runtime-signed Service confirmed the release") { harness.store.saved.isEmpty() }
            assertEquals(1, first.binds.get())
        }
    }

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
            else readySnapshot(com.kylinos.ai.capability.spi.ResourceHold().also {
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

    private fun Harness.occupy(client: TestClient, service: FakeService) {
        val request = client.call(service.serviceId, "act", session = "a")
        service.next().complete(hold = "active")
        client.answer(request)
        assertEquals(1, store.saved.size)
    }

    private fun obtains(client: TestClient, service: FakeService): Boolean {
        val request = client.call(service.serviceId, "act", session = "b")
        val received = service.invocations.poll(100, TimeUnit.MILLISECONDS) ?: return false
        received.complete(hold = "reserved")
        return client.answer(request).status() == "ok"
    }

    /** Long enough that a release within a test can only be an immediate one. */
    private val patient = RuntimeConfig(
        bindTimeoutMillis = 400, syncCallTimeoutMillis = 150, bindBackoffMinMillis = 1, bindBackoffMaxMillis = 5,
        holdCheckAttempts = 2, holdCheckRetryMillis = 20, holdCheckAfterTimeoutMillis = 20, holdReleaseMillis = 60_000,
    )
    private val impatient = patient.copy(holdReleaseMillis = 400)

    @Test
    fun aRevokedLiveServiceKeepsItsUnconfirmedHoldUntilTrustedAgain(): Unit = Harness(first, second).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        val oldControl = first.control!!
        harness.setTrusted(first, false)
        eventually("revoked Service is suspended") { harness.core.dump().contains("suspended first") }
        oldControl.onResourceReleased(harness.store.saved.single().holdId)
        eventually("old release was ignored") { harness.core.dump().contains("hold_release_ignored") }
        assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
        assertEquals(1, first.binds.get())
        harness.setTrusted(first, true)
        eventually("a new binding confirmed the empty snapshot") { harness.store.saved.isEmpty() }
        assertTrue(obtains(client, second))
    }

    @Test
    fun anUninstalledServiceLosesItsHoldAsSoonAsItsProcessEnded(): Unit = Harness(first, second, config = patient).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        harness.uninstall(first, processEnds = false)
        eventually("unconfirmed") { client.outcome("second", "b").code() == "RESOURCE_UNCONFIRMED" }
        eventually("the check gave up") { harness.core.dump().contains("suspended first") }
        assertEquals("the process may still act", "RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
        assertEquals("CAPABILITY_UNAVAILABLE", client.outcome("first", "a").code())
        assertEquals(1, harness.store.saved.size)
        first.endProcess()
        eventually("released") { obtains(client, second) }
        assertEquals("b", harness.store.saved.single().holder.sessionId)
    }

    @Test
    fun aRestartReleasesHoldsOfAPackageThatIsNoLongerInstalled(): Unit =
        Harness(second, config = patient, store = MemoryHoldStore(listOf(stored(first)))).use { harness ->
            eventually("released") { harness.store.saved.isEmpty() }
            assertTrue(obtains(harness.guest(), second))
        }

    @Test
    fun aCrashedServiceThatDoesNotComeBackLosesItsHoldAfterTheLimit(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        val job = client.call("first", "act", session = "a")
        val old = first.next()
        val oldControl = first.control!!
        first.dead = true
        val died = System.nanoTime()
        first.die()
        assertEquals("unknown", client.answer(job).status())
        assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
        eventually("released") { obtains(client, second) }
        assertTrue("not before the limit", System.nanoTime() - died >= 400_000_000)
        val holder = harness.store.saved.single()
        assertEquals("b", holder.holder.sessionId)
        assertTrue("it stays in the catalog", client.discover().toString().contains("\"first\""))

        // It comes back and still believes in its old hold.
        first.dead = false
        first.snapshot = { readySnapshot(holdOf(old.request, "active")) }
        old.complete(hold = "active")
        oldControl.onResourceReleased(holder.holdId)
        val read = client.call("first", "read")
        first.next().complete()
        assertEquals("ok", client.answer(read).status())
        Thread.sleep(50)
        assertEquals(listOf(holder), harness.store.saved)
        assertEquals("RESOURCE_BUSY", client.outcome("first", "a").code())
        second.control!!.onResourceReleased(holder.holdId)
        eventually("it can be used again") { obtains(client, first) }
    }

    @Test
    fun aServiceThatComesBackInTimeDecidesAboutItsHold(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        val job = client.call("first", "act", session = "a")
        val old = first.next()
        first.snapshot = { readySnapshot(holdOf(old.request, "reserved")) }
        first.dead = true
        first.die()
        client.answer(job)
        Thread.sleep(150)
        assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
        first.dead = false
        eventually("confirmed") { client.outcome("second", "b").code() == "RESOURCE_BUSY" }
        Thread.sleep(600)
        assertEquals("kept beyond the limit", "RESOURCE_BUSY", client.outcome("second", "b").code())
    }

    @Test
    fun aLivingProcessKeepsItsHoldHoweverLongItIsSilent(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        first.snapshot = ::unready
        first.listener!!.onLost("the binding broke, the process did not")
        val end = System.nanoTime() + 1_200_000_000
        while (System.nanoTime() < end) {
            assertEquals("RESOURCE_UNCONFIRMED", client.outcome("second", "b").code())
            Thread.sleep(20)
        }
        assertEquals(1, harness.store.saved.size)
    }

    @Test
    fun aDisabledServiceHasTheSameTimeToComeBackAsACrashedOne(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        val disabled = System.nanoTime()
        harness.disable(first)
        eventually("unconfirmed") { client.outcome("second", "b").code() == "RESOURCE_UNCONFIRMED" }
        eventually("released") { obtains(client, second) }
        assertTrue("not before the limit", System.nanoTime() - disabled >= 400_000_000)
    }

    @Test
    fun aServiceThatCrashesAfterEveryStartIsNotGivenNewTimeEachTime(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        // Lives long enough for a check to give up, but always ends before it can vouch for anything.
        val asked = AtomicInteger()
        first.snapshot = {
            if (asked.incrementAndGet() % (impatient.holdCheckAttempts + 1) == 0) {
                first.die()
                throw DeadObjectException()
            }
            unready()
        }
        first.die()
        eventually("released") { obtains(client, second) }
        assertTrue("it was started again and again", first.binds.get() > 2)
    }

    @Test
    fun aServiceThatComesBackGetsAllAttemptsToRecover(): Unit = Harness(first, second, config = patient).use { harness ->
        val client = harness.guest()
        val job = client.call("first", "act", session = "a")
        val old = first.next()
        val asked = AtomicInteger()
        first.snapshot = { if (asked.incrementAndGet() == 1) unready() else readySnapshot(holdOf(old.request, "reserved")) }
        first.dead = true
        first.die()
        client.answer(job)
        Thread.sleep(200)
        first.dead = false
        // Nobody asks for the resource, so only the running check can find out.
        eventually("confirmed") { harness.core.dump().contains("reserved confirmed=true") }
        assertEquals(2, asked.get())
    }

    @Test
    fun theLastChanceIsNotLostToTheBackoffOfAnEarlierFailure(): Unit =
        Harness(first, second, config = impatient.copy(bindBackoffMinMillis = 60_000, bindBackoffMaxMillis = 60_000)).use { harness ->
            val client = harness.guest()
            val job = client.call("first", "act", session = "a")
            val old = first.next()
            first.snapshot = { readySnapshot(holdOf(old.request, "reserved")) }
            first.dead = true
            first.die()
            client.answer(job)
            Thread.sleep(200)
            first.dead = false
            eventually("it was asked") { client.outcome("second", "b").code() == "RESOURCE_BUSY" }
            assertEquals(old.request.holdId, harness.store.saved.single().holdId)
        }

    @Test
    fun theTimeToComeBackStartsWhenTheProcessEndsEvenIfNobodyAsks(): Unit = Harness(first, second, config = impatient).use { harness ->
        val client = harness.guest()
        harness.occupy(client, first)
        first.snapshot = ::unready
        first.listener!!.onLost("the binding broke, the process did not")
        eventually("the check gave up") { harness.core.dump().contains("suspended first") }
        first.dead = true
        first.endProcess()
        eventually("released without any request") { harness.store.saved.isEmpty() }
    }

    @Test
    fun aFullQueueOfWaitingCallsIsNotAFailedLastChance() {
        val config = impatient.copy(bindTimeoutMillis = 3_000, maxBindWaiters = 1)
        Harness(first, second, config = config).use { harness ->
            val client = harness.guest()
            val job = client.call("first", "act", session = "a")
            val old = first.next()
            first.snapshot = { readySnapshot(holdOf(old.request, "reserved")) }
            first.dead = true
            first.die()
            client.answer(job)
            // It starts again, but slowly, and an ordinary call takes the only place to wait.
            Thread.sleep(50)
            first.connectGate = CountDownLatch(1)
            first.dead = false
            eventually("starting") {
                client.call("first", "read")
                first.binds.get() > 1 && harness.core.dump().contains("binding")
            }
            Thread.sleep(800)
            first.connectGate!!.countDown()
            eventually("it was asked") { client.outcome("second", "b").code() == "RESOURCE_BUSY" }
            assertEquals(old.request.holdId, harness.store.saved.single().holdId)
        }
    }

    @Test
    fun aRestartDoesNotBringBackAHoldThatWasGivenUp() {
        first.snapshot = {
            readySnapshot(
                com.kylinos.ai.capability.spi.ResourceHold().also {
                    it.resourceId = UI; it.holdId = "hold-given-up"; it.callerId = "guest:vm"; it.sessionId = "x"; it.holdState = "active"
                },
                com.kylinos.ai.capability.spi.ResourceHold().also {
                    it.resourceId = UI; it.holdId = "hold-old"; it.callerId = "guest:vm"; it.sessionId = "a"; it.holdState = "reserved"
                },
            )
        }
        Harness(first, store = MemoryHoldStore(listOf(stored(first)))).use { harness ->
            val client = harness.guest("vm")
            eventually("the session goes on") {
                val request = client.call("first", "act", session = "a")
                first.invocations.poll(100, TimeUnit.MILLISECONDS)?.also { it.complete(hold = "released"); client.answer(request) } != null
            }
            assertEquals(listOf("hold-old"), harness.store.saved.map { it.holdId })
        }
    }

    @Test
    fun onlyTheLatestConnectionToAServiceIsWatched() {
        val processes = ServiceProcesses()
        val owner = HoldOwner(first.entry())
        assertEquals(ServiceProcesses.State.UNKNOWN, processes.stateOf(owner))
        val connections = List(3) { FakeService.Process().also { processes.onConnected(first.entry(), it) } }
        assertEquals(listOf(true, true, false), connections.map { it.forgotten })
        connections.last().alive = false
        assertEquals(ServiceProcesses.State.ENDED, processes.stateOf(owner))
    }

    @Test
    fun theReplacementProcessCannotHideThePreviousProcessOrSignalItsDeath() {
        val processes = ServiceProcesses()
        val original = first.entry()
        val old = FakeService.Process()
        processes.onConnected(original, old)
        first.signer = secret(2)
        val replacement = FakeService.Process()
        processes.onConnected(first.entry(), replacement)
        assertFalse(old.forgotten)
        replacement.alive = false
        assertEquals(ServiceProcesses.State.RUNNING, processes.stateOf(HoldOwner(original)))
        assertEquals(ServiceProcesses.State.ENDED, processes.stateOf(HoldOwner(first.entry())))
        old.alive = false
        assertEquals(ServiceProcesses.State.ENDED, processes.stateOf(HoldOwner(original)))
        processes.forgetUnused("first") { it == HoldOwner(first.entry()) }
        assertTrue(old.forgotten)
        assertFalse(replacement.forgotten)
        processes.close()
        assertTrue(old.forgotten && replacement.forgotten)
        val late = FakeService.Process()
        processes.onConnected(original, late)
        assertTrue(late.forgotten)
    }

    @Test
    fun onlyOneOfManySimultaneousCallsToDifferentServicesGetsTheResource(): Unit = Harness(first, second).use { harness ->
        repeat(20) { round ->
            val requests = (1..8).map { harness.guest("vm$round-$it") to if (it % 2 == 0) "first" else "second" }
                .map { (client, service) -> client to client.call(service, "act", session = "s") }
            eventually("one was dispatched") { first.invocations.size + second.invocations.size > 0 }
            Thread.sleep(20)
            assertEquals(1, first.invocations.size + second.invocations.size)
            (first.invocations.poll() ?: second.invocations.poll())!!.complete(hold = "released")
            val answers = requests.map { (client, request) -> client.answer(request) }
            assertEquals(1, answers.count { it.status() == "ok" })
            assertEquals(7, answers.count { it.code() == "RESOURCE_BUSY" })
            requests.forEach { (client, _) -> client.close() }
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
