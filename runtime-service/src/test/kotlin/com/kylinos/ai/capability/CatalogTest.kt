package com.kylinos.ai.capability

import com.kylinos.ai.capability.catalog.CatalogIssue
import com.kylinos.ai.capability.contract.IsolatedCapability
import com.kylinos.ai.capability.contract.VersionRange
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toSpi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {
    private fun JsonObject.services() = getValue("result").jsonObject.getValue("services").jsonArray.map { it.jsonObject }
    private fun JsonObject.serviceIds() = services().map { it.string("serviceId") }
    private fun JsonObject.revision() = getValue("result").jsonObject.string("catalogRevision")
    private fun JsonObject.diagnostics() = getValue("result").jsonObject.getValue("diagnostics").jsonArray.map { it.jsonObject.string("code") }

    @Test
    fun installUpgradeAndRemovalTakeEffectWithoutARestart() {
        val old = FakeService("svc", capability("read"))
        Harness().use { harness ->
            val client = harness.local()
            val empty = client.discover().revision()
            harness.install(old)
            val installed = client.channel.revisions.poll(2, TimeUnit.SECONDS)
            assertNotEquals(empty, installed)
            assertEquals(listOf("svc"), client.discover().serviceIds())
            val request = client.call("svc", "read")
            old.next().complete()
            assertEquals("ok", client.answer(request).status())

            val newer = FakeService("svc", capability("read", version = "1.1"), capability("extra")).also { it.versionCode = 2 }
            harness.install(newer)
            assertNotNull(client.channel.revisions.poll(2, TimeUnit.SECONDS))
            for (capability in listOf("read", "extra")) {
                val call = client.call("svc", capability)
                newer.next().complete()
                assertEquals("ok", client.answer(call).status())
            }

            harness.install(FakeService("svc", capability("read")).also { it.versionCode = 3 })
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("svc", "extra")).code())
            harness.uninstall(newer)
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("svc", "read")).code())
            assertTrue(client.discover().serviceIds().isEmpty())
        }
    }

    @Test
    fun revocationClosesOnlyTheAffectedBindingAndBlocksNewCallsDuringRefresh() {
        val changing = FakeService("changing", capability("read"))
        val stable = FakeService("stable", capability("read"))
        Harness(changing, stable).use { harness ->
            val client = harness.local()
            val other = client.call("stable", "read")
            val unaffected = stable.next()
            val request = client.call("changing", "read")
            val late = changing.next()
            val gate = CountDownLatch(1)
            harness.core.catalog.afterRefresh { gate.await(3, TimeUnit.SECONDS) }
            val blocked = try {
                harness.setTrusted(changing, false)
                val pending = client.call("changing", "read")
                val drained = CountDownLatch(1)
                client.connection.lane.execute { drained.countDown() }
                assertTrue(drained.await(2, TimeUnit.SECONDS))
                assertEquals(1, changing.invokeCount.get())
                pending
            } finally {
                gate.countDown()
            }
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(blocked).code())
            assertEquals("SERVICE_DISCONNECTED", client.answer(request).code())
            assertEquals(listOf("stable"), client.discover().serviceIds())
            assertEquals("CAPABILITY_UNAVAILABLE", client.health("changing").code())
            assertEquals(1, changing.unbinds.get())
            assertEquals(0, stable.unbinds.get())
            late.complete()
            unaffected.complete()
            assertEquals("ok", client.answer(other).status())

            harness.setTrusted(changing, true)
            val again = client.call("changing", "read")
            changing.next().complete()
            assertEquals("ok", client.answer(again).status())
            assertEquals(2, changing.binds.get())
        }
    }

    @Test
    fun aMissedPackageEventIsFoundByARescanOrByTheNextBinding() {
        val old = FakeService("svc", capability("read"))
        Harness(old).use { harness ->
            val client = harness.local()
            client.discover()
            val newer = FakeService("svc", capability("read"), capability("extra")).also { it.versionCode = 2 }
            harness.installed[newer.packageName] = newer
            assertEquals("the old catalog is still published", 1, client.discover().services().single()["capabilities"]!!.jsonArray.size)
            val request = client.call("svc", "read")
            newer.next().complete()
            assertEquals("the binding notices the new version and resolves again", "ok", client.answer(request).status())
            assertEquals(2, client.discover().services().single()["capabilities"]!!.jsonArray.size)

            harness.installed.remove(newer.packageName)
            assertTrue(client.discover("""{"refresh":true}""").serviceIds().isEmpty())

            client.close()
            harness.installed[old.packageName] = old
            assertEquals("the first client after an idle time sees the current packages", listOf("svc"), harness.local().discover().serviceIds())
        }
    }

    @Test
    fun aNewerServiceKeepsWorkingExceptForWhatThisRuntimeDoesNotKnow() {
        val unknown = listOf(IsolatedCapability("act", "1.0", "mode has the unknown value later"))
        val newer = FakeService("newer", capability("read")).also { it.interfaces = VersionRange(1, 3); it.isolated = unknown }
        val wrong = FakeService("wrong", capability("read")).also { it.isolated = unknown }
        Harness(newer, wrong).use { harness ->
            val client = harness.local()
            val call = client.call("newer", "read")
            newer.next().complete()
            assertEquals("ok", client.answer(call).status())
            assertEquals(1, newer.interfaceVersion)
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("newer", "act")).code())
            val issues = harness.core.catalog.snapshot.issues.associate { it.serviceId to (it.capabilityId to it.code) }
            assertEquals("act" to CatalogIssue.Code.RUNTIME_OUTDATED, issues["newer"])
            assertEquals("an update would not help", "act" to CatalogIssue.Code.INVALID_DESCRIPTOR, issues["wrong"])
        }
    }

    @Test
    fun duplicatesConflictsAndRejectedPackagesAreIsolatedWithDiagnostics() {
        val good = FakeService("good", capability("read"))
        val one = FakeService("same", capability("read"), packageName = "pkg.one")
        val two = FakeService("same", capability("read"), packageName = "pkg.two")
        val liar = FakeService("liar", capability("read"))
        liar.describe = { liar.entry().declaration.copy(serviceId = "someone").toSpi() }
        Harness(good, one, two, liar).use { harness ->
            harness.rejected["pkg.evil"] = CatalogIssue("pkg.evil", "S", null, null, CatalogIssue.Code.UNTRUSTED, "the signer is not trusted")
            harness.core.catalog.refreshAll()
            val client = harness.local()
            val before = client.discover("""{"diagnostics":true}""")
            assertEquals(listOf("good", "liar", "same"), before.serviceIds())
            assertEquals(setOf("DUPLICATE_SERVICE_ID", "UNTRUSTED"), before.diagnostics().toSet())
            val call = client.call("same", "read")
            one.next().complete()
            assertEquals("ok", client.answer(call).status())
            assertEquals(0, two.binds.get())

            assertEquals("not_started", client.answer(client.call("liar", "read")).execution())
            eventually("the liar is isolated") { client.discover().serviceIds() == listOf("good", "same") }
            assertTrue("CONTRACT_CONFLICT" in client.discover("""{"diagnostics":true}""").diagnostics())

            harness.core.catalog.refreshPackage(liar.packageName)
            assertEquals("a late package event does not clear the finding", listOf("good", "same"), client.discover().serviceIds())
            assertTrue("a full rescan evaluates it again", "liar" in client.discover("""{"refresh":true}""").serviceIds())

            harness.uninstall(two)
            assertTrue("same" in client.discover().serviceIds())
            assertEquals("PERMISSION_DENIED", harness.guest().discover("""{"diagnostics":true}""").code())
        }
    }

    @Test
    fun aCapabilityTheRunningServiceLacksIsRefusedWhileOthersWork() {
        val service = FakeService("svc", capability("read"), capability("extra"))
        val full = service.describe
        service.describe = { full().also { it.capabilities = it.capabilities.filter { c -> c.id == "read" }.toTypedArray() } }
        Harness(service).use { harness ->
            val client = harness.local()
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("svc", "extra")).code())
            val request = client.call("svc", "read")
            service.next().complete()
            assertEquals("ok", client.answer(request).status())
        }
    }
}
