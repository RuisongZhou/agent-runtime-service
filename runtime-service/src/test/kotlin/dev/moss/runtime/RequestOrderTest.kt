package dev.moss.runtime

import dev.moss.runtime.contract.Operation
import dev.moss.runtime.contract.string
import dev.moss.runtime.policy.Caller
import dev.moss.runtime.policy.CallerPolicy
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Requests of one connection stay in order while they wait for the catalog. */
class RequestOrderTest {
    private val service = FakeService("svc", capability("read"))

    /** Ready to use, so that nothing but the refresh of the test makes its requests wait. */
    private fun Harness.ready(kind: Caller.Kind = Caller.Kind.LOCAL, name: String = "app") =
        TestClient(this, Caller("$kind:$name", kind, diagnostics = false)).also { it.discover() }

    private fun assertWithdrawn(client: TestClient, call: String, cancellation: String) {
        val answer = client.answer(cancellation)
        assertTrue("$answer", answer.accepted())
        assertEquals("CANCELLED" to "not_started", client.answer(call).let { it.code() to it.execution() })
    }

    private fun assertNotInFlight(answer: JsonObject) {
        assertFalse(answer.accepted())
        assertEquals("NOT_IN_FLIGHT", answer["result"]!!.jsonObject.string("reason"))
    }

    @Test
    fun aCancellationFindsACallThatStillWaitsForTheCatalog(): Unit = Harness(service).use { harness ->
        service.connectGate = CountDownLatch(1)
        for (kind in Caller.Kind.entries) {
            val client = harness.ready(kind)
            val refresh = harness.Refresh()
            val call = client.call("svc", "read")
            client.settle()
            refresh.publish()
            val cancellation = client.cancel(call)
            client.settle()
            refresh.resume()
            assertWithdrawn(client, call, cancellation)
            assertNotInFlight(client.answer(client.cancel(call)))
            assertNotInFlight(client.answer(client.cancel("never-sent")))
        }
        service.connectGate!!.countDown()
        val client = harness.ready()
        val next = client.call("svc", "read")
        assertEquals("nothing else reached the Service", next, service.next().request.requestId)
    }

    @Test
    fun aCancellationFindsTheFirstCallOfANewConnection(): Unit = Harness(service).use { harness ->
        service.connectGate = CountDownLatch(1)
        lateinit var client: TestClient
        val refresh = harness.Refresh { client = harness.local() }
        assertFalse(client.connection.catalogCurrent)
        val call = client.call("svc", "read")
        client.settle()
        refresh.publish()
        val cancellation = client.cancel(call)
        client.settle()
        refresh.resume()
        assertWithdrawn(client, call, cancellation)
    }

    @Test
    fun aCancellationThatWaitedReachesTheServiceOfARunningCall(): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        val call = client.call("svc", "read")
        val running = service.next()
        val refresh = harness.Refresh()
        val cancellation = client.cancel(call)
        client.settle()
        refresh.resume()
        assertTrue(client.answer(cancellation).accepted())
        assertEquals(running.request.invocationId, service.cancels.take().invocationId)
        running.fail("CANCELLED")
        assertEquals("CANCELLED", client.answer(call).code())
    }

    @Test
    fun requestsAreHandledInTheOrderTheyArrivedHoweverOftenTheyWait(): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        client.channel.answered.clear()
        val sent = mutableListOf<String>()
        // Answered on the spot, so the answers show the order.
        fun send() = repeat(5) { sent += client.call("missing", "read") }.also { client.settle() }
        val first = harness.Refresh()
        send()
        first.publish()
        send()
        val second = harness.Refresh()
        send()
        first.resume()
        send()
        assertEquals("the later ones wait again", sent.take(10), client.channel.answered.toList())
        second.publish()
        send()
        second.resume()
        send()
        sent.forEach(client::answer)
        assertEquals(sent, client.channel.answered.toList())
    }

    @Test
    fun waitingConnectionsHoldUpNobodyElse(): Unit = Harness(service).use { harness ->
        val other = harness.ready(name = "other")
        // More than there are threads for requests.
        val waiting = List(20) { harness.ready(name = "waiting-$it") }
        val refresh = harness.Refresh {
            waiting.forEach { it.connection.catalogCurrent = false }
            harness.core.catalog.afterRefresh { waiting.forEach { it.connection.catalogCurrent = true } }
        }
        val calls = waiting.map { client -> client to client.call("missing", "read").also { client.settle() } }
        repeat(3) {
            val call = other.call("svc", "read")
            service.next().complete()
            assertEquals("ok", other.answer(call).status())
        }
        assertTrue(waiting.all { it.channel.answered.size == 1 })
        refresh.resume()
        for ((client, call) in calls) assertEquals("CAPABILITY_UNAVAILABLE", client.answer(call).code())
    }

    @Test
    fun requestsThatExpireWhileTheyWaitAreNotCarriedOut(): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        val refresh = harness.Refresh()
        val expired = client.call("svc", "read", timeoutMillis = 20)
        val sentUntil = Instant.now().plusMillis(20)
        val cancellation = client.cancel(expired)
        val next = client.call("svc", "read")
        eventually("the deadline has passed") { Instant.now() > sentUntil }
        refresh.resume()
        assertEquals("DEADLINE_EXCEEDED" to "not_started", client.answer(expired).let { it.code() to it.execution() })
        assertNotInFlight(client.answer(cancellation))
        assertEquals(next, service.next().also { it.complete() }.request.requestId)
        assertEquals("ok", client.answer(next).status())
    }

    @Test
    fun requestsOfAConnectionThatEndsWhileTheyWaitAreDropped(): Unit = Harness(service).use { harness ->
        val other = harness.ready(name = "other")
        val client = harness.ready()
        val refresh = harness.Refresh()
        repeat(3) { client.call("svc", "read") }
        client.settle()
        client.close()
        refresh.resume()
        CountDownLatch(1).let { harness.core.catalog.afterRefresh(it::countDown); assertTrue(it.await(3, TimeUnit.SECONDS)) }
        client.settle()
        val call = other.call("svc", "read")
        assertEquals("only the call of the open connection", call, service.next().also { it.complete() }.request.requestId)
        other.answer(call)
        assertEquals(1, service.invokeCount.get())
        eventually("no call is left") { harness.core.dump().contains("connections=1 calls=0") }
    }

    @Test
    fun waitingRequestsCountAsUnread(): Unit =
        Harness(service, config = RuntimeConfig(maxUnreadPerConnection = 4, maxControlPerConnection = 2)).use { harness ->
            val client = harness.ready()
            service.connectGate = CountDownLatch(1)
            repeat(2) { round ->
                val refresh = harness.Refresh()
                val calls = List(4) { client.call("svc", "read").also { client.settle() } }
                assertEquals("round $round", "RESOURCE_EXHAUSTED", client.answer(client.call("svc", "read")).code())
                val cancellations = calls.take(2).map(client::cancel)
                assertEquals("round $round", "RESOURCE_EXHAUSTED", client.answer(client.cancel(calls[2])).code())
                refresh.resume()
                calls.zip(cancellations).forEach { (call, cancellation) -> assertWithdrawn(client, call, cancellation) }
                calls.drop(2).forEach { assertWithdrawn(client, it, client.cancel(it)) }
            }
        }

    @Test
    fun aFailedRefreshLeavesNothingWaiting(): Unit = Harness(service).use { harness ->
        harness.ready().close()
        eventually("the connection is gone") { harness.core.dump().contains("connections=0") }
        service.connectGate = CountDownLatch(1)
        harness.scanFailure = IllegalStateException("the package manager does not answer")
        lateinit var client: TestClient
        val refresh = harness.Refresh { client = harness.local() }
        val first = client.call("svc", "read")
        client.settle()
        refresh.publish()
        val cancellation = client.cancel(first)
        refresh.resume()
        assertWithdrawn(client, first, cancellation)

        val trust = harness.Refresh()
        val second = client.call("svc", "read")
        trust.resume()
        assertWithdrawn(client, second, client.cancel(second))
    }

    @Test
    fun aRequestThatBreaksDoesNotStopTheOnesBehindIt() {
        val policy = CallerPolicy { _, operation, _, _ -> check(operation != Operation.GET_HEALTH) { "a defect" }; true }
        Harness(service, policy = policy).use { harness ->
            val client = harness.ready()
            val refresh = harness.Refresh()
            client.send(Operation.GET_HEALTH, fields = """{"serviceId":"svc"}""")
            val call = client.call("missing", "read")
            client.settle()
            refresh.resume()
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(call).code())
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("missing", "read")).code())
        }
    }
}
