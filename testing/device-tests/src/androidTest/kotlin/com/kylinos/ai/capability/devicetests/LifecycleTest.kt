package com.kylinos.ai.capability.devicetests

import com.kylinos.ai.capability.client.PendingCall
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.contract.string
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/** Design §7.5 and §18: idle Services are disconnected, busy ones are not, callers need not wait, and all of it is shown. */
class LifecycleTest {
    /** Read when the Runtime starts, which preparing the device makes it do. */
    private val shortIdleTime = object : ExternalResource() {
        override fun before() = Device.setIdleMillis(IDLE)

        override fun after() {
            Device.setIdleMillis(0)
            Device.shell("am force-stop $RUNTIME")
        }
    }

    @get:Rule val device: RuleChain = RuleChain.outerRule(shortIdleTime).around(CleanDevice("alpha", "beta"))

    private fun released(id: String) = eventually("$id is released") { Device.bindingState(id) == "unbound" }

    private fun staysBoundFor(millis: Long, id: String, what: String) {
        val end = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < end) {
            check(Device.bindingState(id) == "bound") { "$id was released although $what" }
            Thread.sleep(200)
        }
    }

    @Test
    fun s7_5_anIdleServiceIsReleasedAndStartsAgainWhenItIsCalled() = TestApp().use { app ->
        assertOk(app.call("alpha", "echo"))
        released("alpha")
        val services = Device.shell("dumpsys activity services com.example.fixture.alpha")
        assertEquals("the system has no binding left:\n$services", false, "ConnectionRecord" in services)
        assertOk(app.call("alpha", "echo"))
        released("alpha")

        // The system may end the process of a released Service at any time.
        Device.crash("alpha")
        assertOk(app.call("alpha", "echo"))
        released("alpha")
    }

    @Test
    fun s7_5_unfinishedWorkKeepsTheServiceBound() = TestApp().use { app ->
        val job = app.call("alpha", "job.start", """{"millis":${4 * IDLE}}""", key = "k1").jobId()
        val late = app.call("beta", "work", """{"millis":${4 * IDLE},"ignoreCancel":true}""", timeout = 500)
        assertAnswer("unknown DEADLINE_EXCEEDED", late)
        staysBoundFor(3 * IDLE, "alpha", "its job runs")
        assertEquals("the late call goes on", "bound", Device.bindingState("beta"))
        released("alpha")
        released("beta")
        assertEquals("done", app.call("alpha", "job.get", """{"jobId":"$job"}""").field("state"))
    }

    @Test
    fun s7_5_aSessionKeepsTheServiceBoundUntilItIsClosed() = TestApp().use { app ->
        val session = app.call("alpha", "session.open", session = "a").sessionRef!!.text("id")
        staysBoundFor(3 * IDLE, "alpha", "a session is open")
        assertOk(app.call("alpha", "session.close", """{"id":"$session"}""", session = "a"))
        released("alpha")
    }

    @Test
    fun s7_5_callsWaitForTheConnection() {
        Device.shell("am force-stop $RUNTIME")
        RuntimeClient(Device.context, "no waiting").use { client ->
            fun echo(timeout: Duration = Duration.ofSeconds(20)): PendingCall = client.call("fixture.alpha", "echo", "1.0", json("{}"), timeout = timeout)
            val first = echo()
            assertEquals("the client had no connection yet", false, client.whenConnected().isDone)
            assertOk(first.await())

            val before = Device.pid(RUNTIME)
            assertNotNull(before)
            Device.shell("run-as $RUNTIME kill -9 $before")
            eventually("the connection is lost") { !client.whenConnected().isDone }
            assertOk(echo().await())
        }
    }

    private fun relay(capability: String, input: String = "{}") = """{"serviceId":"fixture.alpha","capabilityId":"$capability","input":$input}"""

    @Test
    fun s7_5_aCallToAnotherServiceFollowsTheOneItWasMadeFor() = TestApp().use { app ->
        val answer = app.call("beta", "relay", relay("echo"), session = "a")
        assertOk(answer)
        assertEquals("the Service calls in its own name", "android:u0:com.example.fixture.beta", answer.field("callerId"))
        assertEquals("a", answer.field("sessionId"))

        // Without the limit the caller would get "unknown" from the Runtime, and nothing from the Service.
        assertAnswer("error RELAYED_DEADLINE_EXCEEDED", app.call("beta", "relay", relay("work", """{"millis":60000}"""), timeout = 3_000))

        val call = app.start("beta", "relay", relay("work", """{"millis":60000}"""), timeout = 60_000)
        eventually("both calls are under way") { "calls=2 " in Device.dumpRuntime() }
        assertEquals(true, app.cancel(call))
        assertAnswer("error RELAYED_CANCELLED not_started", call.await())
        eventually("nothing goes on") { "calls=0 " in Device.dumpRuntime() }
    }

    /** The diagnostics as 「Runtime 管理」 gets them. */
    private fun watching(block: (rows: (String) -> List<JsonObject>) -> Unit) = observeDiagnostics { future ->
        val reader = future.get(5, TimeUnit.SECONDS)
        block { key ->
            val source = if (key == "entries") reader.getLog(0) else reader.getSnapshot(1)
            json(checkNotNull(source)).getValue(key).jsonArray.map { it.jsonObject }
        }
    }

    @Test
    fun s18_aServiceThatCallsAnotherOneIsShown() = TestApp().use { app ->
        assertOk(app.call("beta", "relay", relay("echo")))
        watching { rows ->
            val beta = "com.example.fixture.beta"
            assertEquals("the connection of the Service", 1, rows("connections").count { it.string("callerPackage") == beta })
            val (inner, outer) = rows("entries").filter { it.string("kind") == "call_settled" }.map { it.getValue("fields").jsonObject }
            assertEquals("the inner call is answered first", listOf("fixture.beta", "relay", "ok"), listOf("service", "capability", "status").map(outer::string))
            assertEquals(listOf("fixture.alpha", "echo", "ok", beta), listOf("service", "capability", "status", "package").map(inner::string))
            assertEquals("the package leads to the Service", "fixture.beta", rows("services").single { it.string("packageName") == beta }.string("serviceId"))
        }
    }

    @Test
    fun s18_workAndProcessesAreShown() = TestApp().use { app ->
        watching { rows ->
            fun alpha() = rows("services").single { it.string("serviceId") == "fixture.alpha" }
            app.call("alpha", "job.start", """{"millis":${4 * IDLE}}""", key = "k2").jobId()
            eventually("the job is shown") { alpha()["activeWork"].toString() == "1" }
            released("alpha")
            assertEquals("nothing is left", null, alpha()["activeWork"])
            assertEquals("disconnecting does not end the process", "running", alpha().string("process"))

            Device.crash("alpha")
            eventually("the end of the process is noticed") { alpha().string("process") == "ended" }
            assertEquals("an idle process may end", null, alpha()["processEnds"])

            assertOk(app.call("alpha", "echo"))
            assertEquals("bound", alpha().string("binding"))
            Device.crash("alpha")
            eventually("a crash is counted") { alpha()["processEnds"].toString() == "1" }
        }
    }

    private companion object {
        const val IDLE = 1_500L
    }
}
