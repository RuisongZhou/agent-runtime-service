package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.string
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventTest {
    private val service = FakeService("svc", capability("watch"), capability("read"))
    private val config = RuntimeConfig(eventWindow = 4, eventBufferPerSubscription = 8, maxPendingEventsPerService = 1_000)

    private fun JsonObject.sequence() = getValue("sequence").toString().toLong()

    private fun subscribe(client: TestClient, id: String) {
        val request = client.call("svc", "watch")
        service.next().subscribe(id)
        assertEquals(id, client.answer(request)["subscriptionRef"]!!.jsonObject.string("subscriptionId"))
    }

    private fun Harness.ack(client: TestClient, id: String, count: Int) = core.acknowledgeEvents(client.connection, "svc", id, count)

    @Test
    fun eventsReachOnlyTheirSubscriberInOrder(): Unit = Harness(service, config = config).use { harness ->
        val one = harness.guest("one")
        val two = harness.guest("two")
        subscribe(one, "s1")
        subscribe(two, "s2")
        (1L..3L).forEach { service.event("s1", it) }
        service.event("s2", 1)
        assertEquals(listOf(1L, 2L, 3L), List(3) { one.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence() })
        assertEquals(1L, two.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence())
        assertNull(one.channel.events.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun eventsThatOvertakeTheSubscriptionAreKeptAndGapsStayVisible(): Unit = Harness(service, config = config).use { harness ->
        val client = harness.guest()
        val request = client.call("svc", "watch")
        val received = service.next()
        service.event("s1", 1)
        service.event("s1", 2)
        Thread.sleep(50)
        assertTrue("nothing is delivered for an unknown subscription", client.channel.events.isEmpty())
        received.subscribe("s1")
        client.answer(request)
        service.event("s1", 5)
        assertEquals(listOf(1L, 2L, 5L), List(3) { client.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence() })
    }

    @Test
    fun aSlowSubscriberLosesOnlyItsOwnSubscription(): Unit = Harness(service, config = config).use { harness ->
        val slow = harness.guest("slow")
        val quick = harness.guest("quick")
        subscribe(slow, "slow")
        subscribe(quick, "quick")
        (1L..40L).forEach { service.event("slow", it) }
        val notice = slow.channel.closedSubscriptions.poll(2, TimeUnit.SECONDS)!!
        assertEquals("SLOW_CONSUMER", notice.string("reason"))
        assertEquals("the window bounds what is under way", 4, slow.channel.events.size)
        assertEquals("the Service is told to stop", "slow", service.cancels.poll(2, TimeUnit.SECONDS)!!.subscriptionId)

        // Calls of the slow client, its cancellations and other subscriptions go on.
        val request = slow.call("svc", "read")
        service.next()
        assertTrue(slow.answer(slow.cancel(request)).accepted())
        for (sequence in 1L..20L) {
            service.event("quick", sequence)
            assertEquals(sequence, quick.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence())
            harness.ack(quick, "quick", 1)
        }
        assertTrue(quick.channel.closedSubscriptions.isEmpty())
    }

    @Test
    fun theEndOfASubscriptionFollowsItsLastEvent(): Unit = Harness(service, config = config).use { harness ->
        val client = harness.guest()
        subscribe(client, "s1")
        (1L..6L).forEach { service.event("s1", it) }
        service.event("s1", 7, endReason = "UNSUBSCRIBED")
        eventually("the window is full") { client.channel.events.size == 4 }
        assertNull(client.channel.closedSubscriptions.poll(50, TimeUnit.MILLISECONDS))
        harness.ack(client, "s1", 4)
        val notice = client.channel.closedSubscriptions.poll(2, TimeUnit.SECONDS)!!
        assertEquals("UNSUBSCRIBED", notice.string("reason"))
        assertEquals(6, client.channel.events.size)
        assertTrue("the Service ended it, so it is not asked again", service.cancels.isEmpty())
    }

    @Test
    fun aClosedConnectionStopsItsSourcesAndARestartedServiceEndsSubscriptions(): Unit = Harness(service, config = config).use { harness ->
        val leaving = harness.guest("leaving")
        val staying = harness.guest("staying")
        subscribe(leaving, "s1")
        subscribe(staying, "s2")
        leaving.close()
        assertEquals("s1", service.cancels.poll(2, TimeUnit.SECONDS)!!.subscriptionId)
        val old = service.events!!
        service.die()
        assertEquals("SERVICE_DISCONNECTED", staying.channel.closedSubscriptions.poll(2, TimeUnit.SECONDS)!!.string("reason"))

        subscribe(staying, "s2")
        old.onEvent(com.kylinos.ai.capability.spi.ServiceEvent().also {
            it.subscriptionId = "s2"; it.sequence = 99; it.encoding = "application/json"; it.data = "{}".toByteArray()
        })
        service.event("s2", 1)
        assertEquals("events of the old binding are dropped", 1L, staying.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence())
        assertNull(staying.channel.events.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aFloodThatIgnoresCreditsIsCutOffWhileReleasesStillArrive() {
        val source = FakeService("svc", capability("watch"), capability("act", exclusive = true))
        Harness(source, config = RuntimeConfig(maxPendingEventsPerService = 16)).use { harness ->
            val client = harness.guest()
            val request = client.call("svc", "watch")
            source.next().subscribe("s1")
            client.answer(request)
            val action = client.call("svc", "act", session = "a")
            val received = source.next()
            received.complete(hold = "reserved")
            client.answer(action)
            val flood = Thread { (1L..20_000L).forEach { source.event("s1", it) } }.apply { start() }
            source.control!!.onResourceReleased(received.request.holdId)
            eventually("the release arrives during the flood") { harness.store.saved.isEmpty() }
            assertNotNull(client.channel.closedSubscriptions.poll(3, TimeUnit.SECONDS))
            flood.join()
        }
    }

    @Test
    fun anOverflowBeforeTheSubscriberKnowsTheIdIsReportedAfterwards(): Unit = Harness(service, config = config).use { harness ->
        val client = harness.guest()
        val request = client.call("svc", "watch")
        val received = service.next()
        (1L..60L).forEach { service.event("s1", it) }
        Thread.sleep(50)
        received.subscribe("s1")
        client.answer(request)
        assertEquals("SLOW_CONSUMER", client.channel.closedSubscriptions.poll(2, TimeUnit.SECONDS)!!.string("reason"))
        assertEquals("the ID is announced before its end", listOf("response", "closed"), client.channel.order.toList())
        assertEquals("s1", service.cancels.poll(2, TimeUnit.SECONDS)!!.subscriptionId)
    }

    @Test
    fun strayEventsOfOneServiceDoNotDisplaceTheFirstEventsOfAnother() {
        val stray = FakeService("stray", capability("read"))
        Harness(service, stray, config = config).use { harness ->
            val client = harness.guest()
            client.call("stray", "read")
            stray.next()
            (1L..200L).forEach { stray.event("nobody", it) }
            val request = client.call("svc", "watch")
            val received = service.next()
            service.event("s1", 1)
            Thread.sleep(50)
            received.subscribe("s1")
            client.answer(request)
            assertEquals(1L, client.channel.events.poll(2, TimeUnit.SECONDS)!!.sequence())
        }
    }
}
