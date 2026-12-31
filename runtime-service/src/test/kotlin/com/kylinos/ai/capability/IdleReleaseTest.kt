package com.kylinos.ai.capability

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §7.5 and §13.2. */
class IdleReleaseTest {
    private val service = FakeService("svc", capability("read"), capability("watch"), capability("act", exclusive = true))
    private val asked = AtomicInteger()
    private val config = RuntimeConfig(
        idleReleaseMillis = IDLE, bindTimeoutMillis = 400, syncCallTimeoutMillis = 150, bindBackoffMinMillis = 1, bindBackoffMaxMillis = 5,
        holdCheckAttempts = 2, holdCheckRetryMillis = 20, holdCheckAfterTimeoutMillis = 20,
    )

    private fun test(action: (Harness, TestClient) -> Unit) {
        service.onHealth = { asked.incrementAndGet() }
        Harness(service, config = config).use { action(it, it.guest()) }
    }

    private fun TestClient.read() {
        val request = call("svc", "read")
        service.next().complete()
        assertEquals("ok", answer(request).status())
    }

    private fun released(times: Int = 1) = eventually("the Service is released") { service.unbinds.get() == times }

    /** Longer than any idle check needs. */
    private fun staysBound(what: String) {
        Thread.sleep(5 * IDLE)
        assertEquals(what, 0, service.unbinds.get())
    }

    @Test
    fun anIdleServiceIsReleasedWithoutAFailureAndBoundAgainByTheNextCall() = test { harness, client ->
        client.read()
        released()
        val shown = Json.parseToJsonElement(harness.core.diagnostics(emptyMap())).jsonObject.getValue("services").jsonArray.single().toString()
        assertTrue(shown, "unbound" in shown)
        assertFalse("a release is no failure: $shown", "reason" in shown)
        client.read()
        assertEquals(2, service.binds.get())
        released(2)
    }

    @Test
    fun callsKeepTheServiceBound() = test { _, client ->
        val request = client.call("svc", "read")
        val received = service.next()
        staysBound("a call is under way")
        assertEquals("the Runtime knows that without asking", 0, asked.get())
        received.complete()
        assertEquals("ok", client.answer(request).status())
        released()
    }

    @Test
    fun subscriptionsKeepTheServiceBound() = test { harness, client ->
        val request = client.call("svc", "watch")
        service.next().subscribe("s1")
        client.answer(request)
        staysBound("somebody is subscribed")
        harness.core.dropSubscription(client.connection, "svc", "s1")
        released()
    }

    @Test
    fun holdsKeepTheServiceBound() = test { _, client ->
        val request = client.call("svc", "act", session = "a")
        val received = service.next()
        service.snapshot = { readySnapshot(holdOf(received.request, "reserved")) }
        received.complete(hold = "reserved")
        assertEquals("ok", client.answer(request).status())
        staysBound("the screen is reserved")
        service.snapshot = { readySnapshot() }
        service.control!!.onResourceReleased(received.request.holdId)
        released()
    }

    @Test
    fun workThatOnlyTheServiceKnowsAboutKeepsItBound() = test { _, client ->
        service.activeWork = 1
        val request = client.call("svc", "read", timeoutMillis = 100)
        service.next()
        assertEquals("the caller stops waiting, the Service does not stop working", "unknown", client.answer(request).status())
        staysBound("the late call goes on")
        assertTrue("asked again and again", asked.get() > 1)
        service.activeWork = 0
        released()
    }

    @Test
    fun aCallThatArrivesWhileTheServiceIsAskedKeepsTheBinding() = test { _, client ->
        val reached = CountDownLatch(1)
        val answer = CountDownLatch(1)
        service.onHealth = {
            if (asked.incrementAndGet() == 1) {
                reached.countDown()
                answer.await(100, TimeUnit.MILLISECONDS)
            }
        }
        client.read()
        assertTrue(reached.await(3, TimeUnit.SECONDS))
        // Comes and goes before the answer, so that only the count of uses can tell.
        client.read()
        assertEquals("not released yet", 0, service.unbinds.get())
        answer.countDown()
        client.read()
        assertEquals("all calls used the same binding", 1, service.binds.get())
        released()
    }

    @Test
    fun aServiceThatDoesNotAnswerStaysBound() = test { _, client ->
        client.read()
        service.onHealth = { asked.incrementAndGet(); throw IllegalStateException("broken") }
        staysBound("there may be work left")
        assertTrue(asked.get() > 0)
        service.onHealth = {}
        released()
    }

    private companion object {
        const val IDLE = 60L
    }
}
