package com.kylinos.ai.capability.devicetests

import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.Execution
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Design §20.2, items 2 to 5. Item 1 is checked at build time and on the APK by the test script. */
class ExtensionTest {
    @get:Rule
    val device = CleanDevice()

    private fun capabilities(app: TestApp, service: String) =
        app.services()[service]?.getValue("capabilities")?.jsonArray?.map { it.jsonObject.text("capabilityId") }.orEmpty()

    @Test
    fun s20_2_2_emptyCatalogThenInstallAndCallWithoutTouchingTheRuntime() = TestApp().use { app ->
        assertTrue("no Service, no entries", app.services().isEmpty())
        val runtime = Device.pid(RUNTIME)
        Device.install("alpha")
        assertNotNull("the change is announced", app.revisions.poll(10, TimeUnit.SECONDS))
        assertTrue("echo" in capabilities(app, "fixture.alpha"))
        val detail = app.sdk.describe("fixture.alpha", "record.put").get(10, TimeUnit.SECONDS)!!
        assertEquals("[\"text\"]", detail.getValue("inputSchema").jsonObject.getValue("required").toString())
        assertNull("discovery and details start no process", Device.fixturePid("alpha"))

        assertAnswer("error INVALID_REQUEST not_started", app.call("alpha", "record.put", """{"text":1}""", key = "k"))
        assertOk(app.call("alpha", "echo"))
        assertNotNull("the first call bound the Service", Device.fixturePid("alpha"))
        assertEquals("the Runtime was neither restarted nor rebuilt", runtime, Device.pid(RUNTIME))
        TestApp("second").use { assertEquals(app.welcome.buildId, it.welcome.buildId) }
    }

    @Test
    fun s20_2_3_compatibleUpdateAndRemovalOfACapability() {
        Device.install("alpha")
        TestApp().use { app ->
            val runtime = Device.pid(RUNTIME)
            assertEquals("1.0.0", app.call("alpha", "echo").field("serviceVersion"))
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("alpha", "reverse", """{"text":"ab"}"""))
            app.revisions.clear()

            Device.install("alphaNext")
            // Path one: the notification tells the client to look again.
            assertNotNull(app.revisions.poll(10, TimeUnit.SECONDS))
            assertEquals("2.0.0", app.call("alpha", "echo").field("serviceVersion"))
            assertEquals("ba", app.call("alpha", "reverse", """{"text":"ab"}""").field("text"))

            Device.install("alpha")
            // Path two: a client that ignored the notification finds out from the answer.
            eventually("the removed capability is refused") {
                app.call("alpha", "reverse", """{"text":"ab"}""").summary() == "error CAPABILITY_UNAVAILABLE not_started"
            }
            assertTrue("reverse" !in capabilities(app, "fixture.alpha"))
            assertOk(app.call("alpha", "echo"))
            assertEquals(runtime, Device.pid(RUNTIME))
        }
    }

    @Test
    fun s20_2_4_disableEnableAndUninstallInvalidateCatalogBindingAndCalls() {
        Device.install("alpha")
        TestApp().use { app ->
            assertOk(app.call("alpha", "echo"))
            val running = app.start("alpha", "work", """{"millis":20000}""", timeout = 30_000)
            eventually("the call was dispatched") { Device.invocations("alpha") == 2 }
            Device.shell("pm disable-user --user 0 com.example.fixture.alpha")
            assertEquals("the old call has no authoritative answer", CallStatus.UNKNOWN, running.await().status)
            eventually("the entry is gone") { app.services().isEmpty() }
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("alpha", "echo"))
            assertNull(app.sdk.describe("fixture.alpha", "echo").get(10, TimeUnit.SECONDS))

            Device.shell("pm enable com.example.fixture.alpha")
            eventually("the entry is back") { "fixture.alpha" in app.services() }
            assertOk(app.call("alpha", "echo"))

            Device.uninstall("alpha")
            eventually("the entry is gone") { app.services().isEmpty() }
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("alpha", "echo"))
        }
    }

    @Test
    fun s20_2_4_aLostPackageEventIsRepairedByARescanAndTheRuntimeCanRestartAlone() {
        Device.install("alpha")
        TestApp().use { app ->
            assertOk(app.call("alpha", "echo"))
            Device.losePackageEvents(10)
            Device.uninstall("alpha")
            Thread.sleep(500)
            assertTrue("the event was lost", "fixture.alpha" in app.services())
            assertTrue("a requested rescan repairs it", app.services(refresh = true).isEmpty())
            Device.losePackageEvents(0)
            Device.install("alpha")
            eventually("installed") { "fixture.alpha" in app.services() }
            assertOk(app.call("alpha", "echo"))
            Device.shell("am force-stop com.example.fixture.alpha")

            app.connections.clear()
            Device.shell("am force-stop $RUNTIME")
            val again = app.connections.poll(20, TimeUnit.SECONDS)!!
            assertNotEquals(app.welcome.instanceId, again.instanceId)
            assertEquals(setOf("fixture.alpha"), app.services().keys)
            assertNull("rebuilding the catalog binds nothing", Device.fixturePid("alpha"))
            assertOk(app.call("alpha", "echo"))

            Device.uninstall("alpha")
            app.connections.clear()
            Device.shell("am force-stop $RUNTIME")
            assertNotNull(app.connections.poll(20, TimeUnit.SECONDS))
            assertTrue("still serving without any Service", app.services().isEmpty())
        }
    }

    @Test
    fun s20_2_5_aFailingServiceIsIsolatedBeforeAndAfterDispatch() {
        Device.install("alpha")
        Device.install("beta")
        TestApp().use { app ->
            assertOk(app.call("alpha", "echo"))
            val other = app.start("beta", "work", """{"millis":1500}""")
            val dispatched = app.start("alpha", "work", """{"millis":20000}""", timeout = 30_000)
            eventually("dispatched") { Device.invocations("alpha") == 2 }
            Device.crash("alpha")
            assertAnswer("unknown SERVICE_DISCONNECTED", dispatched.await())
            assertOk(other.await())
            assertOk(app.call("alpha", "echo"))

            Device.shell("pm disable-user --user 0 com.example.fixture.alpha")
            eventually("refused before dispatch") { app.call("alpha", "echo").error?.execution == Execution.NOT_STARTED }
            assertOk(app.call("beta", "echo"))
        }
    }

    @Test
    fun s20_2_4_clientsReturnByThemselvesAfterTheRuntimeWasUpdated() {
        Device.install("alpha")
        TestApp().use { app ->
            assertOk(app.call("alpha", "echo"))
            app.connections.clear()
            Device.install("runtime")
            val welcome = checkNotNull(app.connections.poll(30, TimeUnit.SECONDS)) { "no connection after the update" }
            assertNotEquals(app.welcome.instanceId, welcome.instanceId)
            assertOk(app.call("alpha", "echo"))
        }
    }

    @Test
    fun s20_2_5_packagesThatBreakTheRulesStayOutOfRoutingWithAReason() {
        Device.install("alpha")
        TestApp().use { app ->
            assertEquals(setOf("fixture.alpha"), app.services(refresh = true).keys)
            listOf("beta", "duplicate", "broken", "futureSpi", "untrusted", "exposed", "liar").forEach(Device::install)
            assertEquals(setOf("fixture.alpha", "fixture.beta", "fixture.liar"), app.services(refresh = true).keys)
            // The contradiction shows when the Service is bound for the first time.
            assertEquals(Execution.NOT_STARTED, app.call("liar", "echo").error?.execution)
            eventually("the liar is isolated") { app.services().keys == setOf("fixture.alpha", "fixture.beta") }

            val issues = app.sdk.discover(diagnostics = true).await().result!!.getValue("diagnostics").fixtureIssues("package")
            val reserved = issues.single { it.text("code") == "RESERVED_SERVICE_ID" }
            assertEquals("com.example.fixture.untrusted", reserved.text("package"))
            val byPackage = (issues - reserved).groupBy({ it.text("package").removePrefix("com.example.fixture.") }, { it.text("code") })
            assertEquals(
                mapOf(
                    "duplicate" to "DUPLICATE_SERVICE_ID", "broken" to "INVALID_DESCRIPTOR",
                    "futureSpi" to "RUNTIME_OUTDATED", "untrusted" to "UNTRUSTED", "exposed" to "PERMISSION_MISMATCH",
                    "liar" to "CONTRACT_CONFLICT", "beta" to "RUNTIME_OUTDATED",
                ),
                byPackage.mapValues { it.value.single() },
            )
            for (service in listOf("untrusted", "future", "exposed", "liar")) {
                assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call(service, "echo"))
            }
            assertAnswer("error CAPABILITY_UNAVAILABLE not_started", app.call("beta", "audio.play"))
            assertOk(app.call("beta", "echo"))
            assertNull("an isolated Service is never started", Device.fixturePid("untrusted"))

            assertEquals("1.0.0", app.call("alpha", "echo").field("serviceVersion"))
            assertNull(Device.fixturePid("duplicate"))
            Device.uninstall("duplicate")
            assertTrue("fixture.alpha" in app.services(refresh = true))
            assertEquals("1.0.0", app.call("alpha", "echo").field("serviceVersion"))
        }
    }
}
