package com.kylinos.ai.capability

import com.kylinos.ai.capability.observe.Telemetry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    @Test
    fun observationDoesNotBindOrSubscribeAndHealthExpiresWithTheBinding() {
        val service = FakeService("demo", capability("echo"))
        Harness(service).use { harness ->
            fun status() = harness.core.diagnostics(emptyMap())
            eventually("catalog ready") { status().contains("echo") }
            val initial = Json.parseToJsonElement(status()).jsonObject
            assertEquals("1", initial["schemaVersion"].toString())
            assertFalse(initial.getValue("services").toString().contains("health"))
            assertEquals(0, service.binds.get())
            assertEquals(0L, harness.telemetry.counter("connected"))
            val app = harness.local()
            app.health("demo")
            assertTrue(status().contains("healthCheckedAt"))
            val request = app.call("demo", "echo", session = "private-session")
            val call = service.next()
            val active = Json.parseToJsonElement(status()).jsonObject
            assertEquals(1, active.getValue("calls").jsonArray.size)
            assertFalse(active.toString().contains("private-session"))
            call.complete { it.result = """{"secret":"private-result"}""".toByteArray() }
            app.answer(request)
            assertFalse(status().contains("private-result"))
            service.die()
            eventually("stale health cleared") { !status().contains("healthCheckedAt") }
        }
    }

    @Test
    fun eventsAreBoundedAndDoNotIncludePayloadsOrProtocolDetails() {
        val telemetry = Telemetry { _, _ -> }
        repeat(70) { telemetry.event("call_settled", "code" to "error-$it", "payload" to "secret") }
        telemetry.event("disconnected", "reason" to "protocol error: secret")
        telemetry.event("call_settled", "status" to "ok")
        val events = telemetry.diagnostics()
        assertEquals(64, events.size)
        assertEquals("protocol error", events.first().fields["reason"])
        assertEquals("error-69", events[1].fields["code"])
        assertFalse(events.toString().contains("secret"))
    }
}
