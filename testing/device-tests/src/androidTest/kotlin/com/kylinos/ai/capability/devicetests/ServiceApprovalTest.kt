package com.kylinos.ai.capability.devicetests

import android.content.pm.PackageManager
import android.os.Process
import com.kylinos.ai.capability.api.IAgentAccess
import com.kylinos.ai.capability.contract.sha256
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

internal fun JsonObject.rows(key: String) = getValue(key).jsonArray.map { it.jsonObject }

internal fun JsonObject.provider(fixture: String, state: String): JsonObject = rows("serviceApps").single {
    it.text("packageName") == "com.example.fixture.$fixture" && it.text("state") == state
}

internal fun IAgentAccess.decide(view: JsonObject, provider: JsonObject, action: String, vararg agents: String) =
    decideService(view.text("serviceRevision"), action, provider.text("packageName"), provider.text("uid").toInt(),
        provider.text("certificate"), agents)

internal fun IAgentAccess.trustTestApp(service: String): String {
    val context = Device.context
    val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
    val signer = context.packageManager.getPackageInfo(context.packageName, flags).signingInfo!!.apkContentsSigners.single()
    assertEquals("done", editAgent(revision(), "trust", context.packageName, "", Process.myUid(), sha256(signer.toByteArray()), arrayOf(service)))
    return json(snapshot).rows("agents").single().text("id")
}

class ServiceApprovalTest {
    @get:Rule
    val device = CleanDevice("beta", "untrusted")

    private fun IAgentAccess.transition(state: String, action: String, vararg agents: String) {
        val view = json(snapshot)
        assertEquals("done", decide(view, view.provider("untrusted", state), action, *agents))
    }

    @Test
    fun pendingDeclarationsAreReadableButNotCallableAndConfirmationChecksIdentity() = TestApp().use { app ->
        assertEquals(setOf("fixture.beta"), app.services(refresh = true).keys)
        manage { access ->
            val view = json(access.snapshot)
            assertEquals("3", view.text("schemaVersion"))
            assertEquals("true", view.provider("beta", "enabled").text("automatic"))
            val pending = view.provider("untrusted", "pending")
            assertEquals("false", pending.text("automatic"))
            val service = pending.rows("services").single()
            assertEquals("fixture.untrusted", service.text("id"))
            assertTrue(service.text("name").isNotBlank())
            assertTrue(service.getValue("capabilities").jsonArray.isNotEmpty())
            assertEquals(listOf("fixture.beta"), view.rows("services").map { it.text("id") })
            val name = pending.text("packageName")
            val uid = pending.text("uid").toInt()
            val cert = pending.text("certificate")
            val revision = view.text("serviceRevision")
            assertEquals("gone", access.decideService(revision, "allow", name, uid + 1, cert, emptyArray()))
            assertEquals("gone", access.decideService(revision, "allow", name, uid, "0".repeat(64), emptyArray()))
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
            assertNull(Device.fixturePid("untrusted"))
            Device.uninstall("untrusted")
            assertEquals("gone", access.decide(view, pending, "allow"))
            Device.install("untrusted")
            app.services(refresh = true)
            assertNull(Device.fixturePid("untrusted"))
            access.transition("pending", "allow")
            assertFalse("books" in app.services(refresh = true))
            assertOk(app.call("untrusted", "echo"))
        }
    }

    @Test
    fun disablingStopsNewCallsButPreservesDispatchedWorkAndExclusiveHolds() = TestApp().use { app ->
        app.services(refresh = true)
        manage { access ->
            access.transition("pending", "allow")
            val open = app.call("untrusted", "session.open")
            assertOk(open)
            val work = app.start("untrusted", "work", """{"millis":2500}""")
            eventually("work dispatched") { Device.invocations("untrusted") == 2 }
            access.transition("enabled", "disable")
            assertFalse(work.result.isDone)
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
            assertOk(work.await())
            assertNotNull(Device.fixturePid("untrusted"))
            val blocked = app.call("beta", "session.act").summary()
            assertTrue(blocked, blocked in setOf("error RESOURCE_BUSY not_started", "error RESOURCE_UNCONFIRMED not_started"))
            assertTrue(Device.holdRecord().contains(open.field("holdId")))
            assertEquals(2, Device.invocations("untrusted"))
        }
    }

    private fun blockWrite(file: String, action: () -> Unit) {
        val temporary = "no_backup/$file.json.tmp"
        Device.shell("run-as $RUNTIME mkdir $temporary")
        assertEquals(temporary, Device.shell("run-as $RUNTIME ls -d $temporary"))
        try {
            action()
        } finally {
            Device.shell("run-as $RUNTIME rmdir $temporary")
            assertFalse(Device.shell("run-as $RUNTIME ls no_backup").lines().contains("$file.json.tmp"))
        }
    }

    @Test
    fun failedApprovalNeverRoutesAndFailedAgentSelectionReportsPartial() = TestApp().use { app ->
        app.services(refresh = true)
        manage { access ->
            val agent = access.trustTestApp("fixture.beta")
            try {
                val initial = json(access.snapshot)
                blockWrite("services") {
                    assertEquals("failed", access.decide(initial, initial.provider("untrusted", "pending"), "allow", agent))
                    assertEquals("failed", json(access.snapshot).text("serviceError"))
                    assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
                }
                assertFalse("fixture.untrusted" in app.services(refresh = true))
                assertNull(Device.fixturePid("untrusted"))
                val retry = json(access.snapshot)
                blockWrite("agents") {
                    assertEquals("partial", access.decide(retry, retry.provider("untrusted", "pending"), "allow", agent))
                }
                assertOk(app.call("untrusted", "echo"))
                val selected = json(access.snapshot).rows("agents").single().getValue("services").jsonArray
                assertEquals(listOf("fixture.beta"), selected.map { it.jsonPrimitive.content })
            } finally {
                assertEquals("done", access.removeTrust(agent))
            }
        }
    }

    @Test
    fun aDifferentPackageCannotInheritASelectionEvenWithTheSameSigner() = TestApp().use { app ->
        Device.install("alpha")
        app.services(refresh = true)
        manage { access ->
            val agent = access.trustTestApp("fixture.alpha")
            try {
                val original = access.revision()
                Device.uninstall("alpha")
                Device.install("duplicate")
                assertFalse("fixture.alpha" in app.services(refresh = true))
                val view = json(access.snapshot)
                val duplicate = view.rows("serviceApps").single { it.text("packageName") == "com.example.fixture.duplicate" }
                assertEquals("true", duplicate.rows("services").single().text("occupied"))
                assertEquals("done", access.decide(view, view.provider("alpha", "missing"), "remove"))
                assertTrue("fixture.alpha" in app.services(refresh = true))
                val ids = arrayOf("fixture.alpha")
                assertEquals("gone", access.editAgent(original, "change", agent, "", -1, "", ids))
                assertEquals("gone", access.change(agent, ids))
                assertTrue(json(access.snapshot).rows("agents").single().getValue("services").jsonArray.isEmpty())
                assertNull(Device.fixturePid("duplicate"))
                assertEquals("done", access.editAgent(access.revision(), "change", agent, "", -1, "", ids))
                assertEquals("9.0.0", app.call("alpha", "echo").field("serviceVersion"))
            } finally {
                assertEquals("done", access.removeTrust(agent))
            }
        }
    }

    @Test
    fun agentSelectionSurvivesDisableAndReinstallButNotRemoval() = TestApp().use { app ->
        app.services(refresh = true)
        manage { access ->
            val agent = access.trustTestApp("fixture.beta")
            fun selected() = json(access.snapshot).rows("agents").single { it.text("id") == agent }
                .getValue("services").jsonArray.map { it.jsonPrimitive.content }.toSet()
            val both = setOf("fixture.beta", "fixture.untrusted")
            try {
                access.transition("pending", "allow", agent)
                assertEquals(both, selected())
                assertOk(app.call("untrusted", "echo"))
                access.transition("enabled", "disable")
                assertFalse("fixture.untrusted" in app.services(refresh = true))
                access.transition("disabled", "enable")
                assertEquals(both, selected())
                assertOk(app.call("untrusted", "echo"))
                Device.uninstall("untrusted")
                assertFalse("fixture.untrusted" in app.services(refresh = true))
                assertEquals("-1", json(access.snapshot).provider("untrusted", "missing").text("uid"))
                Device.install("untrusted")
                assertTrue("fixture.untrusted" in app.services(refresh = true))
                assertEquals(both, selected())
                assertOk(app.call("untrusted", "echo"))
                access.transition("enabled", "remove")
                assertEquals(setOf("fixture.beta"), selected())
                assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("untrusted", "echo"))
                access.transition("pending", "allow")
                assertEquals(setOf("fixture.beta"), selected())
            } finally {
                assertEquals("done", access.removeTrust(agent))
            }
        }
    }
}
