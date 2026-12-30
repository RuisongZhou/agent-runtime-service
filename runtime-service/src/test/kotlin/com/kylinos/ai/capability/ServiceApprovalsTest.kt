package com.kylinos.ai.capability

import com.kylinos.ai.capability.catalog.Approval
import com.kylinos.ai.capability.catalog.Candidate
import com.kylinos.ai.capability.catalog.CatalogIssue
import com.kylinos.ai.capability.catalog.ComponentIdentity
import com.kylinos.ai.capability.catalog.PackageScanner
import com.kylinos.ai.capability.catalog.ServiceApprovals
import com.kylinos.ai.capability.catalog.ServiceRecord
import com.kylinos.ai.capability.catalog.ServiceRecords
import com.kylinos.ai.capability.catalog.ServiceTrust
import com.kylinos.ai.capability.catalog.owner
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.Pairings
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServiceApprovalsTest {
    @get:Rule val folder = TemporaryFolder()
    private val telemetry = Telemetry { _, _ -> }
    private val agents get() = File(folder.root, "agents.json")
    private val records get() = File(folder.root, "services.json")
    private val base = FakeService("base", capability("read"))
    private val first = thirdParty("pkg.first")
    private val second = thirdParty("pkg.second")
    private fun thirdParty(name: String) = FakeService("example.ocr", capability("read"), packageName = name).apply {
        trust = ServiceTrust.USER
        signer = secret(2)
    }

    private fun policy() = Pairings(agents, telemetry, serviceFile = records)
    private fun Pairings.seed(vararg services: String, key: Int = 5): Caller {
        val code = present(10001, secret(key), "Sample", false, stream = Closeable {}).code!!
        val id = requests().single().id()
        assertEquals(Pairings.Outcome.DONE, allow(id, code, services.toSet(), services.toSet()))
        return Caller(id, Caller.Kind.AGENT, false)
    }

    private inner class Run(val policy: Pairings, vararg apps: FakeService) : AutoCloseable {
        val harness = Harness(*apps, policy = policy)
        val catalog = harness.core.catalog
        init {
            policy.onChange = harness.core::policyChanged
            catalog.manage { Unit }
        }
        fun decide(app: FakeService, action: String, vararg ids: String, revision: String? = null) = catalog.manage {
            val entry = app.entry()
            decide(revision ?: approvals.revision, ServiceApprovals.Decision(action, entry.owner, entry.identity.uid, ids.toSet()), policy)
        }
        fun visible() = catalog.manage { snapshot.entries.keys }
        fun selected() = policy.agents().single().getValue("services").toString()
        override fun close() = harness.close()
    }

    @Test
    fun approvalCannotClaimAShortNameEvenAfterAnUpdate() {
        val short = FakeService("books", capability("read"), packageName = first.packageName).apply {
            signer = first.signer
            trust = ServiceTrust.USER
        }
        Run(policy(), first).use { run -> assertEquals("done", run.decide(first, "allow")) }
        Run(policy(), short).use { run ->
            assertTrue(run.visible().isEmpty())
            val issue = run.catalog.snapshot.issues.single()
            assertEquals(CatalogIssue.Code.RESERVED_SERVICE_ID, issue.code)
            assertEquals("books", issue.serviceId)
            assertTrue("reverse-domain" in issue.reason)
            assertEquals("gone", run.decide(short, "allow"))
            assertEquals(setOf("example.ocr"), run.catalog.approvals.reservations().keys)
        }
        short.trust = ServiceTrust.CONFIGURED
        Run(policy(), short).use { run -> assertEquals(setOf("books"), run.visible()) }
        short.trust = ServiceTrust.USER
        Run(policy(), short, FakeService("books", capability("read"))).use { run ->
            assertEquals("pkg.books", run.catalog.snapshot.entries.getValue("books").identity.packageName)
            assertEquals(first.entry().owner, run.catalog.approvals.reservations()["example.ocr"])
        }
    }

    @Test
    fun failureToRemoveTheMigrationMarkerDoesNotUndoCommittedGrants() {
        val trusted = AppIdentity("pkg.trusted", secret(6))
        val legacy = Pairings(agents, telemetry, resolve = { if (it == 10002) trusted else null })
        val caller = legacy.seed("base")
        val revoked = legacy.seed("base", key = 7)
        assertEquals(Pairings.Outcome.DONE, legacy.revoke(revoked.callerId))
        val selected = setOf("base")
        assertEquals(Pairings.Outcome.DONE, legacy.trust(trusted, 10002, selected, selected))
        val row = ServiceRecord(base.entry().owner, Approval.AUTO, selected)
        assertTrue(ServiceRecords(records, false, telemetry).save(mapOf(base.packageName to row), selected))
        val block = File(records.path + ".tmp").apply { mkdir() }
        repeat(2) {
            Run(policy(), base).use { run ->
                assertEquals(selected, run.visible())
                assertTrue(run.policy.allows(caller, Operation.CALL, base.entry(), null))
                val active = run.policy.agents()
                assertEquals(2, active.size)
                val retained = run.policy.snapshot().getValue("revoked").jsonArray.single().jsonObject
                for (agent in active + retained) assertEquals("[\"base\"]", agent.getValue("services").toString())
            }
            block.delete()
        }
        assertFalse(records.readText().contains("migration"))
    }

    @Test
    fun queuedDiscoveryCannotSeeAServiceAfterItIsEnabledAgain() {
        val caller = Pairings(agents, telemetry).seed("base")
        Run(policy(), base).use { run ->
            val client = TestClient(run.harness, caller)
            val gate = CountDownLatch(1)
            client.connection.lane.execute { gate.await(5, TimeUnit.SECONDS) }
            val before = client.send(Operation.DISCOVER, fields = "{}")
            assertEquals("done", run.decide(base, "disable"))
            val during = client.send(Operation.DISCOVER, fields = "{}")
            assertEquals("done", run.decide(base, "enable"))
            gate.countDown()
            fun size(reply: JsonObject) = reply.getValue("result").jsonObject.getValue("services").jsonArray.size
            for (id in listOf(before, during)) assertEquals(0, size(client.answer(id)))
            assertEquals(1, size(client.discover()))
        }
    }

    @Test
    fun aReleaseDuringTheCatalogHandoffStillBelongsToTheOldBinding() {
        val exclusive = FakeService("exclusive", capability("open", exclusive = true))
        val other = FakeService("other", capability("open", exclusive = true))
        Run(policy(), exclusive, other).use { run ->
            val client = run.harness.local()
            val request = client.call("exclusive", "open")
            val work = exclusive.next()
            val notify = run.catalog.onChange
            run.catalog.onChange = { change ->
                assertFalse("exclusive" in run.catalog.snapshot.entries)
                work.complete(hold = "released")
                assertEquals("ok", client.answer(request).status())
                notify(change)
            }
            assertEquals("done", run.decide(exclusive, "disable"))
            val now = client.call("other", "open")
            other.next().complete(hold = "released")
            assertEquals("ok", client.answer(now).status())
        }
    }

    @Test
    fun anInterruptedMigrationNeverReinterpretsAnAbsentOwnerOrAcceptsDecisions() {
        val caller = Pairings(agents, telemetry).seed("base", "example.ocr", "missing")
        val configured = thirdParty("pkg.configured").apply { trust = ServiceTrust.CONFIGURED }
        val block = File(agents.path + ".tmp").apply { mkdir() }
        Run(policy(), base, configured).use { run ->
            assertTrue(run.visible().isEmpty())
            val before = records.readText()
            assertEquals("failed", run.decide(configured, "remove"))
            assertEquals("failed", run.decide(base, "disable"))
            assertEquals(before, records.readText())
        }
        block.delete()
        Run(policy(), base, configured, FakeService("example.ocr", capability("read")), FakeService("missing", capability("read"))).use { run ->
            assertEquals("[\"base\"]", run.selected())
            assertFalse(run.policy.allows(caller, Operation.CALL, configured.entry(), null))
            assertEquals(configured.entry(), run.catalog.snapshot.entries["example.ocr"])
        }
    }

    @Test
    fun removingAnAutomaticallyEnabledApplicationStillEndsSubscriptionsAndQueuedCalls() {
        Run(policy(), base).use { run ->
            val client = run.harness.local()
            val request = client.call("base", "read")
            base.next().subscribe("changes")
            assertEquals("ok", client.answer(request).status())
            val gate = CountDownLatch(1)
            client.connection.lane.execute { gate.await(5, TimeUnit.SECONDS) }
            val queued = client.call("base", "read")
            assertEquals("done", run.decide(base, "remove"))
            gate.countDown()
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(queued).code())
            assertTrue(client.channel.closedSubscriptions.poll(2, TimeUnit.SECONDS) != null)
            assertEquals(setOf("base"), run.visible())
            assertEquals(1, base.invokeCount.get())
        }
    }

    @Test
    fun queuedHealthDoesNotUseTheDrainingBinding() {
        Run(policy(), base).use { run ->
            val client = run.harness.local()
            val work = client.call("base", "read")
            val active = base.next()
            val count = AtomicInteger()
            val gate = CountDownLatch(1)
            base.onHealth = { count.incrementAndGet(); gate.await(3, TimeUnit.SECONDS) }
            fun health() = client.send(Operation.GET_HEALTH, fields = """{"serviceId":"base"}""")
            val firstCheck = health()
            eventually("first check dispatched") { count.get() == 1 }
            val queued = health()
            client.settle()
            assertEquals("done", run.decide(base, "disable"))
            gate.countDown()
            client.answer(firstCheck)
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(queued).code())
            assertEquals(1, count.get())
            active.complete()
            assertEquals("ok", client.answer(work).status())
        }
    }

    @Test
    fun oneApprovalCoversTheWholePackageWithoutDisplacingExistingServicesAtTheLimit() {
        val scanner = object : PackageScanner {
            override fun trustOf(digest: String) = ServiceTrust.USER
            override fun scanAll() = emptyList<Candidate>()
            override fun scanPackage(packageName: String) = scanAll()
            override fun isInstalled(packageName: String) = true
            override fun isCurrent(identity: ComponentIdentity) = true
        }
        val approvals = ServiceApprovals(scanner, policy(), telemetry)
        val original = first.entry()
        val entries = (1..512).map { index ->
            original.copy(identity = original.identity.copy(className = "Component$index"),
                declaration = original.declaration.copy(serviceId = "example.id$index"))
        } + second.entry()
        fun allow(app: FakeService) = ServiceApprovals.Decision("allow", app.entry().owner, app.entry().identity.uid, emptySet())
        assertEquals("done", approvals.update(entries, mutableListOf(), null))
        assertTrue(approvals.entries().isEmpty())
        assertEquals("done", approvals.update(entries, mutableListOf(), allow(first)))
        assertEquals(512, approvals.entries().size)
        assertEquals("full", approvals.update(entries, mutableListOf(), allow(second)))
        val restored = ServiceApprovals(scanner, policy(), telemetry)
        assertEquals("done", restored.update(entries, mutableListOf(), null))
        assertEquals(approvals.entries(), restored.entries())
    }

    @Test
    fun aTerminalReleaseWhileDisabledIsStillAuthoritativeForItsGeneration() {
        val exclusive = FakeService("exclusive", capability("open", exclusive = true))
        val other = FakeService("other", capability("open", exclusive = true))
        Run(policy(), exclusive, other).use { run ->
            val client = run.harness.local()
            val request = client.call("exclusive", "open")
            val work = exclusive.next()
            assertEquals("done", run.decide(exclusive, "disable"))
            val blocked = client.answer(client.call("other", "open"))
            assertTrue(blocked.code() in setOf("RESOURCE_BUSY", "RESOURCE_UNCONFIRMED"))
            work.complete(hold = "released")
            assertEquals("ok", client.answer(request).status())
            val now = client.call("other", "open")
            other.next().complete(hold = "released")
            assertEquals("ok", client.answer(now).status())
        }
    }

    @Test
    fun thePackageLimitDoesNotDisplaceExistingOwners() {
        val automatic = (1..128).map { FakeService("s$it", capability("read")) }.toTypedArray()
        Run(policy(), *automatic, first).use { run ->
            assertEquals(128, run.visible().size)
            assertEquals("full", run.decide(first, "allow"))
            assertEquals(128, run.visible().size)
        }
    }

    @Test
    fun migrationPinsOnlyUnambiguousInstalledServicesBeforeConsideringOtherPackages() {
        val original = FakeService("example.source", capability("read"))
        val caller = Pairings(agents, telemetry).seed("example.source", "absent")
        val collision = FakeService("example.source", capability("read"), packageName = "aaa").apply {
            signer = secret(2)
            trust = ServiceTrust.USER
        }
        Run(policy(), collision, original).use { run ->
            assertEquals(original.entry(), run.catalog.snapshot.entries["example.source"])
            assertEquals("[\"example.source\"]", run.selected())
            assertEquals("done", run.decide(collision, "allow"))
            val client = TestClient(run.harness, caller)
            val request = client.call("example.source", "read")
            original.next().complete()
            assertEquals("ok", client.answer(request).status())
            assertEquals(0, collision.binds.get())
        }
        Run(policy(), FakeService("absent", capability("read")), collision).use { run ->
            assertEquals(setOf("absent"), run.visible())
            assertEquals("[\"example.source\"]", run.selected())
            assertFalse(run.policy.allows(caller, Operation.CALL, collision.entry(), null))
        }
    }

    @Test
    fun uninstallReservesTheIdButRemovalClearsEvenRestorableSelections() {
        val caller = Pairings(agents, telemetry).seed("base")
        Run(policy(), base, first, second).use { run ->
            assertEquals(setOf("base"), run.visible())
            assertEquals("done", run.decide(first, "allow", caller.callerId))
            assertEquals("done", run.decide(second, "allow"))
            assertEquals(first.entry(), run.catalog.snapshot.entries["example.ocr"])
            run.harness.uninstall(first)
            assertEquals(setOf("base"), run.visible())
            assertFalse(run.policy.allows(caller, Operation.CALL, second.entry(), null))
        }
        Run(policy(), base, first, second).use { run ->
            assertEquals(first.entry(), run.catalog.snapshot.entries["example.ocr"])
            assertTrue(run.policy.allows(caller, Operation.CALL, first.entry(), null))
            assertEquals(Pairings.Outcome.DONE, run.policy.revoke(caller.callerId))
            assertEquals("done", run.decide(first, "remove"))
            assertEquals(second.entry(), run.catalog.snapshot.entries["example.ocr"])
            assertEquals(Pairings.Outcome.DONE, run.policy.restore(caller.callerId))
            assertEquals("[\"base\"]", run.selected())
        }
    }

    @Test
    fun confirmationDoesNotFollowAReplacementEvenBeforeTheBroadcast() {
        Run(policy(), first).use { run ->
            val revision = run.catalog.approvals.revision
            val replacement = thirdParty(first.packageName).apply { signer = secret(3) }
            run.harness.installed[first.packageName] = replacement
            assertEquals("gone", run.decide(first, "allow", revision = revision))
            assertTrue(run.visible().isEmpty())
            assertEquals("gone", run.decide(replacement, "allow", revision = revision))
            assertEquals(0, replacement.binds.get())
        }
    }

    @Test
    fun sameSignerUpdateKeepsGrantsButNewCertificateMustBeApprovedAndSelectedAgain() {
        val caller = Pairings(agents, telemetry).seed("base")
        Run(policy(), base, first).use { run ->
            assertEquals("done", run.decide(first, "allow", caller.callerId))
            val updated = FakeService("example.ocr", capability("extra"), packageName = first.packageName).apply {
                trust = ServiceTrust.USER
                signer = first.signer
                versionCode++
            }
            run.harness.install(updated)
            run.visible()
            assertEquals(updated.entry(), run.catalog.snapshot.entries["example.ocr"])
            val permit = run.policy.permit(caller)
            assertTrue(permit.allows(Operation.CALL, updated.entry(), null))
            updated.signer = secret(8)
            run.harness.install(updated)
            assertEquals(setOf("base"), run.visible())
            assertEquals("[\"base\"]", run.selected())
            assertEquals("done", run.decide(updated, "allow"))
            assertEquals(updated.entry(), run.catalog.snapshot.entries["example.ocr"])
            assertFalse(run.policy.allows(caller, Operation.CALL, updated.entry(), null))
            assertFalse(permit.allows(Operation.CALL, updated.entry(), null))
        }
    }

    @Test
    fun aStoppedServiceCanFinishButOldRequestsCannotStartAfterReactivation() {
        Run(policy(), first).use { run ->
            val client = run.harness.local()
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("example.ocr", "read")).code())
            assertEquals(0, first.binds.get())
            assertEquals("done", run.decide(first, "allow"))
            val work = client.call("example.ocr", "read")
            val pending = first.next()
            val gate = CountDownLatch(1)
            client.connection.lane.execute { gate.await(5, TimeUnit.SECONDS) }
            val before = client.call("example.ocr", "read")
            assertEquals("done", run.decide(first, "disable"))
            pending.complete()
            assertEquals("ok", client.answer(work).status())
            val during = client.call("example.ocr", "read")
            assertEquals("done", run.decide(first, "enable"))
            gate.countDown()
            for (id in listOf(before, during)) assertEquals("CAPABILITY_UNAVAILABLE", client.answer(id).code())
            assertEquals(1, first.invokeCount.get())
        }
    }

    @Test
    fun laterFileFailureCannotGrantAnAgentOrReleaseAnId() {
        val caller = Pairings(agents, telemetry).seed("base")
        Run(policy(), base, first).use { run ->
            val block = File(agents.path + ".tmp").apply { mkdir() }
            assertEquals("partial", run.decide(first, "allow", caller.callerId))
            assertEquals("[\"base\"]", run.selected())
            assertTrue("example.ocr" in run.visible())
            block.delete()
            assertEquals(Pairings.Outcome.DONE, run.policy.change(caller.callerId, run.visible(), run.visible()))
            block.mkdir()
            assertEquals("failed", run.decide(first, "remove"))
            block.delete()
        }
        Run(policy(), base, second).use { run ->
            assertEquals("done", run.decide(second, "allow"))
            assertEquals(setOf("base"), run.visible())
            assertFalse(run.policy.allows(caller, Operation.CALL, second.entry(), null))
        }
    }

    @Test
    fun failedEnablesAndCorruptOrUnknownRecordsNeverResurrectAnApproval() {
        Run(policy(), first).use { run ->
            assertEquals("done", run.decide(first, "allow"))
            assertEquals("done", run.decide(first, "disable"))
            val block = File(records.path + ".tmp").apply { mkdir() }
            assertEquals("failed", run.decide(first, "enable"))
            block.delete()
        }
        Run(policy(), first).use { run ->
            assertTrue(run.visible().isEmpty())
            assertEquals("done", run.decide(first, "enable"))
        }
        val record = BoundedJson.parseObject(records.readBytes()).getValue("record").jsonObject
        val later = JsonObject(record + ("version" to JsonPrimitive(99)))
        records.writeText(buildJsonObject {
            put("record", later)
            put("sha256", sha256(BoundedJson.canonical(later)))
        }.toString())
        Run(policy(), first).use { run ->
            assertTrue(run.visible().isEmpty())
            assertEquals("done", run.decide(first, "allow"))
        }
        records.writeText("{")
        Run(policy(), first).use { assertTrue(it.visible().isEmpty()) }
    }
}
