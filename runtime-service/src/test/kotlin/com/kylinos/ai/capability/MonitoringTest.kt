package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.policy.Caller
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §18: what the diagnostics tell about running Services, without asking them. */
class MonitoringTest {
    private val service = FakeService("svc", capability("read"))

    private fun config(idleMillis: Long) = RuntimeConfig(
        idleReleaseMillis = idleMillis, bindTimeoutMillis = 400, syncCallTimeoutMillis = 150, bindBackoffMinMillis = 1, bindBackoffMaxMillis = 5,
        holdCheckAttempts = 2, holdCheckRetryMillis = 20, holdCheckAfterTimeoutMillis = 20,
    )

    private fun Harness.status(): JsonObject = Json.parseToJsonElement(core.diagnostics(emptyMap())).jsonObject
    private fun Harness.rows(key: String) = status().getValue(key).jsonArray.map { it.jsonObject }
    private fun Harness.logged(after: Long = 0) = Json.parseToJsonElement(core.diagnosticLog(after)).jsonObject
    private fun Harness.entries(after: Long = 0) = logged(after).getValue("entries").jsonArray.map { it.jsonObject }
    private fun Harness.calls() = entries().filter { it.string("kind") == "call_settled" }.map { it.getValue("fields").jsonObject }
    private fun Harness.shown() = rows("services").single { it.string("serviceId") == "svc" }
    private fun JsonObject.plain(key: String) = get(key)?.toString()

    private fun TestClient.read() {
        val request = call("svc", "read")
        service.next().complete()
        assertEquals("ok", answer(request).status())
    }

    @Test
    fun readingTheDiagnosticsDoesNotAskTheService() {
        val asked = AtomicInteger()
        service.onHealth = { asked.incrementAndGet() }
        Harness(service, config = config(idleMillis = 60_000)).use { harness ->
            val client = harness.guest()
            client.discover()
            assertNull("never used", harness.shown()["lastUsedAt"])
            assertNull("never connected", harness.shown()["process"])
            client.read()
            repeat(5) { harness.status() }
            assertEquals(0, asked.get())
            val shown = harness.shown()
            assertNotNull(shown["lastUsedAt"])
            assertEquals("running", shown.string("process"))
            assertNull("nobody has asked yet, so nothing is claimed", shown["activeWork"])
        }
    }

    @Test
    fun unfinishedWorkIsShownUntilTheServiceSaysItIsDone() {
        service.activeWork = 2
        Harness(service, config = config(idleMillis = 40)).use { harness ->
            harness.guest().read()
            eventually("the work is shown") { harness.shown().plain("activeWork") == "2" }
            assertNotNull(harness.shown()["activeWorkCheckedAt"])
            service.activeWork = 1
            // The time goes on although the number has changed.
            eventually("the work lasts") {
                harness.shown().let { it.plain("activeWork") == "1" && it.plain("activeWorkMillis")!!.toLong() > 100 }
            }
            // Nobody knows how it went on after the last answer, so the time stands still until the next one.
            service.onHealth = { throw IllegalStateException("broken") }
            Thread.sleep(100)
            val known = harness.shown()
            Thread.sleep(100)
            assertEquals(known["activeWorkMillis"], harness.shown()["activeWorkMillis"])
            assertEquals(known["activeWorkCheckedAt"], harness.shown()["activeWorkCheckedAt"])
            service.onHealth = {}
            service.activeWork = 0
            eventually("the connection ends") { harness.shown().string("binding") == "unbound" }
            val shown = harness.shown()
            assertNull(shown["activeWork"])
            assertNotNull("still known after the connection ended", shown["lastUsedAt"])
            assertEquals("running", shown.string("process"))

            service.endProcess()
            assertEquals("ended", harness.shown().string("process"))
            assertNull("the system may end an idle process", harness.shown()["processEnds"])
        }
    }

    @Test
    fun onlyProcessesThatEndWhileInUseAreCounted() {
        Harness(service, config = config(idleMillis = 60_000)).use { harness ->
            val client = harness.guest()
            client.read()
            service.die()
            assertEquals("1", harness.shown().plain("processEnds"))

            // The two reports can arrive the other way round.
            client.read()
            service.listener!!.onLost("the Service process ended")
            service.endProcess()
            assertEquals("2", harness.shown().plain("processEnds"))

            // The Runtime gives up on a Service that does not describe itself. What happens to the process then is no crash.
            val describe = service.describe
            service.describe = { throw IllegalStateException("broken") }
            assertEquals("error", client.answer(client.call("svc", "read")).status())
            service.endProcess()
            assertEquals("2", harness.shown().plain("processEnds"))
            service.describe = describe
        }
    }

    @Test
    fun aServiceThatCallsAnotherOneIsSeenLikeAnyCaller() {
        val outer = FakeService("outer", capability("ask"))
        Harness(service, outer).use { harness ->
            val caller = Caller("android:u0:${outer.packageName}", Caller.Kind.LOCAL, diagnostics = false, packageName = outer.packageName)
            val client = TestClient(harness, caller)
            client.discover() // Waits for the first scan.
            val connection = harness.rows("connections").single()
            assertEquals(outer.packageName, connection.string("callerPackage"))
            assertEquals("local", connection.string("kind"))
            assertEquals("0", connection.plain("calls"))
            assertEquals("the package leads to the Service", "outer",
                harness.rows("services").single { it.string("packageName") == connection.string("callerPackage") }.string("serviceId"))

            val request = client.call("svc", "read", session = "private-session")
            val received = service.next()
            assertEquals("1", harness.rows("connections").single().plain("calls"))
            assertEquals(outer.packageName, harness.rows("calls").single().string("callerPackage"))
            received.complete { it.result = """{"secret":"private-result"}""".toByteArray() }
            client.answer(request)
            assertEquals("error", client.answer(client.call("svc", "missing")).status())

            val (done, failed) = harness.calls()
            assertEquals("the oldest comes first", "missing", failed.string("capability"))
            assertEquals("CAPABILITY_UNAVAILABLE", failed.string("code"))
            assertEquals("ok", done.string("status"))
            assertEquals("svc", done.string("service"))
            assertEquals(outer.packageName, done.string("package"))
            assertNotNull(done["elapsed"])
            assertFalse((harness.status().toString() + harness.logged()).contains("private"))
            assertTrue(harness.core.dump().contains("connected android:u0:${outer.packageName} "))

            client.close()
            assertTrue(harness.rows("connections").isEmpty())
            assertEquals("the calls are kept", 2, harness.calls().size)
        }
    }

    @Test
    fun theLogIsReadPieceByPiece() = Harness(service).use { harness ->
        harness.guest().read()
        repeat(2_000) { harness.telemetry.event("connected", "caller" to "c".repeat(150)) }
        harness.telemetry.event("disconnected", "caller" to "the last one")

        val entries = mutableListOf<JsonObject>()
        var reads = 0
        do {
            val chunk = harness.logged(entries.lastOrNull()?.plain("sequence")?.toLong() ?: 0)
            assertEquals(harness.core.instanceId, chunk.string("instanceId"))
            assertTrue("fits into a Binder answer: ${chunk.toString().length}", chunk.toString().length < 110_000)
            entries += chunk.getValue("entries").jsonArray.map { it.jsonObject }
            reads++
        } while (chunk.plain("more") == "true")
        assertTrue("more than one piece", reads > 1)
        assertEquals("only the latest are kept", 1_000, entries.size)
        val sequences = entries.map { it.plain("sequence")!!.toLong() }
        assertEquals("nothing is missing in between", (sequences.first()..sequences.first() + 999).toList(), sequences)
        assertEquals("the last one", entries.last().getValue("fields").jsonObject.string("caller"))
        assertTrue("nothing new", harness.entries(sequences.last()).isEmpty())
    }
}
