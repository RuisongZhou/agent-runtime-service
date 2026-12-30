package com.kylinos.ai.capability

import com.kylinos.ai.capability.catalog.ServiceApprovals
import com.kylinos.ai.capability.catalog.owner
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.event.EventHub
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.spi.ServiceEvent
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EventHubTest {
    @get:Rule val folder = TemporaryFolder()
    private val telemetry = Telemetry { _, _ -> }
    private val channel = RecordingChannel()
    private val caller = Caller("guest:test", Caller.Kind.GUEST, diagnostics = false)
    private val connection = ClientConnection(1, caller, channel, "test") { it.run() }
    private val key = EventHub.Key("svc", "changes")
    private val old = EventHub.Owner(key, 2, caller.callerId, null, null, "old")
    private val current = old.copy(generation = 3, requestId = "new")
    private val abandoned = mutableListOf<EventHub.Owner>()
    private val hub = EventHub(RuntimeConfig(), telemetry) { abandoned.add(it) }

    private fun event(sequence: Long) = ServiceEvent().also {
        it.subscriptionId = key.subscriptionId
        it.sequence = sequence
        it.encoding = "application/json"
        it.data = "{}".toByteArray()
    }

    @Test
    fun aDrainingServiceCannotReplaceTheSubscriptionOpenedAfterReenable() {
        val service = FakeService(key.serviceId, capability("watch"))
        val policy = Pairings(File(folder.root, "agents.json"), telemetry, serviceFile = File(folder.root, "services.json"))
        Harness(service, policy = policy).use { harness ->
            fun decide(action: String) = harness.core.catalog.manage {
                val entry = service.entry()
                decide(approvals.revision, ServiceApprovals.Decision(action, entry.owner, entry.identity.uid, emptySet()), policy)
            }
            val client = harness.local()
            val first = client.call(key.serviceId, "watch")
            val pending = service.next()
            assertEquals("done", decide("disable"))
            assertEquals("done", decide("enable"))
            val second = client.call(key.serviceId, "watch")
            service.next().subscribe(key.subscriptionId)
            assertEquals("ok", client.answer(second).status())
            pending.subscribe(key.subscriptionId)
            assertEquals(ErrorCodes.SERVICE_DISCONNECTED, client.answer(first).code())
            service.event(key.subscriptionId, 1)
            assertEquals(key.subscriptionId, client.channel.events.poll(3, TimeUnit.SECONDS)?.string("subscriptionId"))
            assertTrue(client.channel.closedSubscriptions.isEmpty())
            assertTrue(service.cancels.isEmpty())
        }
    }

    @Test
    fun lateCallbacksBetweenRegistrationAndActivationCannotTouchTheReplacement() {
        val registered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val completion = FutureTask {
            assertNull(hub.register(old, connection) { true })
            registered.countDown()
            assertTrue(resume.await(5, TimeUnit.SECONDS))
            hub.activate(old) { false }
            hub.close(old, ErrorCodes.PERMISSION_DENIED)
            hub.drop(old)
            hub.closeGeneration(old.generation, ErrorCodes.SERVICE_DISCONNECTED)
        }
        Thread(completion).start()
        try {
            assertTrue(registered.await(3, TimeUnit.SECONDS))
            hub.onEvent(key.serviceId, current.generation, event(1))
            assertNull(hub.register(current, connection) { true })
        } finally {
            resume.countDown()
        }
        completion.get(3, TimeUnit.SECONDS)
        assertTrue(channel.events.isEmpty())
        assertTrue(channel.closedSubscriptions.isEmpty())
        assertTrue(abandoned.isEmpty())
        hub.activate(current) { true }
        assertEquals("1", channel.events.single()["sequence"].toString())
    }

    @Test
    fun anOverflowOnlyEndsTheGenerationThatReportedIt() {
        assertNull(hub.register(current, connection) { true })
        hub.closeKey(key, old.generation, "EVENT_OVERFLOW")
        hub.activate(current) { true }
        hub.onEvent(key.serviceId, current.generation, event(1))
        assertEquals(1, channel.events.size)
        assertTrue(channel.closedSubscriptions.isEmpty())
        assertTrue(abandoned.isEmpty())
        hub.closeKey(key, current.generation, "EVENT_OVERFLOW")
        assertEquals("EVENT_OVERFLOW", channel.closedSubscriptions.single().string("reason"))
        assertEquals(listOf(current), abandoned)
    }

    @Test
    fun losingTheBindingBeforeActivationDiscardsBufferedEvents() {
        assertNull(hub.register(old, connection) { true })
        hub.onEvent(key.serviceId, old.generation, event(1))
        hub.activate(old) { false }
        assertTrue(channel.events.isEmpty())
        assertEquals(ErrorCodes.SERVICE_DISCONNECTED, channel.closedSubscriptions.single().string("reason"))
        assertEquals(0, hub.size())
    }
}
