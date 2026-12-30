package com.kylinos.ai.capability

import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.CallerPolicy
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

    /** Ends the refresh and returns once everybody who waited for it was told. */
    private fun Harness.finish(refresh: Harness.Refresh) {
        refresh.resume()
        val told = CountDownLatch(1)
        core.catalog.afterRefresh(told::countDown)
        assertTrue(told.await(3, TimeUnit.SECONDS))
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
    fun aServiceThatLosesItsTrustWhileARequestIsReadIsNotReachedAnyMore() {
        for ((operation, fields) in listOf(
            Operation.CANCEL to """{"jobRef":{"serviceId":"svc","jobId":"j1"}}""", Operation.GET_HEALTH to """{"serviceId":"svc"}""",
        )) Harness(service).use { harness ->
            val client = harness.ready()
            client.call("svc", "read").let { service.next().complete(); client.answer(it) }
            val reading = CountDownLatch(1)
            val goOn = CountDownLatch(1)
            val request = client.send(operation, onDecode = { reading.countDown(); goOn.await() }, fields = fields)
            assertTrue(reading.await(3, TimeUnit.SECONDS))
            val refresh = harness.Refresh { harness.setTrusted(service, false) }
            assertTrue(harness.core.catalog.trustRefreshPending)
            goOn.countDown()
            client.settle()
            refresh.resume()
            val answer = client.answer(request)
            assertEquals("$operation: $answer", "CAPABILITY_UNAVAILABLE" to "not_started", answer.code() to answer.execution())
            assertTrue("$operation", service.cancels.isEmpty())
        }
    }

    @Test
    fun unusableRequestsAreRefusedAtOnceAndTakeNoPlaceOfOthers(): Unit =
        Harness(service, config = RuntimeConfig(maxUnreadPerConnection = 4)).use { harness ->
            val client = harness.ready()
            val refresh = harness.Refresh()
            repeat(6) {
                assertEquals("INVALID_REQUEST", client.answer(client.send(Operation.CALL, fields = """{"serviceId":"svc"}""")).code())
                client.send(Operation.CALL, onDecode = { error("a defect") }, fields = "{}")
                client.settle()
            }
            assertEquals(0, client.connection.unread.get())
            val calls = List(4) { client.call("missing", "read") }
            client.settle()
            assertEquals("the others still wait", 4, client.connection.unread.get())
            refresh.resume()
            for (call in calls) assertEquals("CAPABILITY_UNAVAILABLE", client.answer(call).code())
        }

    @Test
    fun aConnectionThatEndsLetsGoOfItsWaitingRequestsBeforeTheRefreshEnds(): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        val refresh = harness.Refresh()
        val call = client.call("svc", "read")
        repeat(3) { client.call("svc", "read") }
        client.cancel(call)
        client.settle()
        assertEquals(5, client.connection.unread.get())
        client.close()
        client.settle()
        assertEquals(0 to 0, client.connection.unread.get() to client.connection.waiting.size)
        refresh.resume()
    }

    /** The connection was open when the request arrived, and has ended by the time the request is in line. */
    @Test
    fun aRequestThatIsQueuedAfterItsConnectionEndedIsLetGo() {
        for (waits in listOf(true, false)) {
            var onArrival = {}
            val policy = object : CallerPolicy by CallerPolicy.ADMITTED {
                override fun permit(caller: Caller) = super.permit(caller).also { onArrival() }
            }
            Harness(service, policy = policy).use { harness ->
                val client = harness.ready()
                val refresh = if (waits) harness.Refresh() else null
                onArrival = { onArrival = {}; client.close(); client.settle() }
                client.call("svc", "read")
                client.settle()
                assertEquals(0 to 0, client.connection.unread.get() to client.connection.waiting.size)
                refresh?.resume()
                val other = harness.ready(name = "other")
                val next = other.call("svc", "read")
                assertEquals("waits=$waits", next, service.next().also { it.complete() }.request.requestId)
                other.answer(next)
                assertTrue(service.invocations.isEmpty())
                assertTrue(harness.core.dump().contains("connections=1 calls=0"))
            }
        }
    }

    @Test
    fun connectionsWithoutRequestsTakeNoPlaceOfOthersWhenTheyEnd(): Unit = Harness(service).use { harness ->
        val other = harness.ready(name = "other")
        val requests = harness.occupyRequestThreads()
        repeat(harness.requestPlaces() + 2) { harness.local("short$it").close() }
        val call = other.call("svc", "read")
        requests.releaseAll()
        service.next().complete()
        assertEquals("ok", other.answer(call).status())
        assertEquals(0, other.connection.unread.get())
    }

    @Test
    fun aConnectionWithWaitingRequestsCanEndWhileNoRequestIsAccepted(): Unit =
        Harness(service, config = RuntimeConfig()).use { harness ->
            service.connectGate = CountDownLatch(1)
            val client = harness.ready()
            client.call("svc", "read")
            client.settle()
            assertTrue(harness.core.dump().contains(" calls=1 "))
            val refresh = harness.Refresh()
            client.call("svc", "read")
            client.settle()
            val requests = harness.occupyRequestThreads(places = 0)
            client.close()
            eventually("the call that waits for its Service ends") { harness.core.dump().contains(" calls=0 ") }
            assertEquals(1, client.connection.unread.get())
            harness.finish(refresh)
            harness.recover(requests)
            eventually("the waiting request is let go") { client.connection.unread.get() == 0 }
            service.connectGate!!.countDown()
            val other = harness.ready(name = "other")
            val next = other.call("svc", "read")
            assertEquals(next, service.next().also { it.complete() }.request.requestId)
            assertEquals("ok", other.answer(next).status())
        }

    @Test
    fun waitingRequestsAreHandledEvenIfNoRequestIsAcceptedWhenTheRefreshEnds(): Unit =
        Harness(service, config = RuntimeConfig(maxUnreadPerConnection = 2)).use { harness ->
            val client = harness.ready()
            val refresh = harness.Refresh()
            val calls = List(2) { client.call("missing", "read") }
            client.settle()
            val requests = harness.occupyRequestThreads(places = 0)
            val timers = harness.timers()
            harness.finish(refresh)
            assertEquals("one attempt for all", timers + 1, harness.timers())
            assertEquals(2, client.connection.unread.get())
            requests.releaseAll()
            for (call in calls) assertEquals("CAPABILITY_UNAVAILABLE", client.answer(call).code())
            assertEquals(calls, client.channel.answered.takeLast(2))
            assertEquals(0, client.connection.unread.get())
        }

    @Test
    fun aConnectionThatLetGoOfItsRequestsTakesNoPlaceOfOthersWhenTheRefreshEnds() {
        for (places in listOf(0, 1)) Harness(service, config = RuntimeConfig()).use { harness ->
            val other = harness.ready(name = "other")
            val client = harness.ready()
            val refresh = harness.Refresh()
            repeat(64) { client.call("svc", "read") }
            client.settle()
            client.close()
            client.settle()
            assertEquals(0 to 0, client.connection.unread.get() to client.connection.waiting.size)
            val requests = harness.occupyRequestThreads(places)
            val timers = harness.timers()
            harness.finish(refresh)
            assertEquals("nothing is left to do", places to timers, harness.requestPlaces() to harness.timers())
            if (places == 0) requests.release()
            eventually("one place is free") { harness.requestPlaces() == 1 }
            val call = other.call("svc", "read")
            requests.releaseAll()
            service.next().complete()
            assertEquals("ok", other.answer(call).status())
            assertEquals(0, other.connection.unread.get())
        }
    }

    /** A refused request leaves nothing behind that waits. */
    @Test
    fun connectionsWithRefusedRequestsTakeNoPlaceOfOthersWhenTheRefreshEnds() {
        // Batches of connections, their size, and the places that are free when the refresh ends.
        val cases = listOf(Triple(1, 1, 0), Triple(1, 1, 1), Triple(2, 40, 0), Triple(2, 40, 32))
        for ((batches, size, places) in cases) Harness(service, config = RuntimeConfig(maxConnections = 1_000)).use { harness ->
            val others = List(minOf(size, 32)) { harness.ready(name = "other$it") }
            val refresh = harness.Refresh()
            repeat(batches) {
                val clients = List(size) { harness.local("client$it") }
                val calls = clients.map { client -> client.call("svc", "read").also { client.settle() } }
                val requests = harness.occupyRequestThreads(places = 0)
                clients.zip(calls) { client, call ->
                    assertEquals("RESOURCE_EXHAUSTED", client.answer(client.cancel(call)).code())
                    assertEquals("the call still waits", 1, client.connection.unread.get())
                }
                harness.recover(requests)
                for (client in clients) {
                    client.close()
                    client.settle()
                    assertEquals(0 to 0, client.connection.unread.get() to client.connection.waiting.size)
                }
            }
            val requests = harness.occupyRequestThreads(places)
            val timers = harness.timers()
            harness.finish(refresh)
            assertEquals("nothing is left to do", places to timers, harness.requestPlaces() to harness.timers())
            requests.release(others.size - places)
            eventually("places are free") { harness.requestPlaces() == others.size }
            val calls = others.map { it.call("svc", "read") }
            requests.releaseAll()
            repeat(others.size) { service.next().complete() }
            others.zip(calls) { other, call -> assertEquals("ok", other.answer(call).status()) }
        }
    }

    /** [first] finds the queue full. Before its lane learns about it, [second] needs the lane as well, and has [arrived]. */
    private fun whileRejected(
        first: (Harness, TestClient, Harness.Refresh) -> Unit,
        second: (Harness, TestClient, Harness.Refresh) -> Unit,
        arrived: (ClientConnection) -> Boolean,
        check: (TestClient, String) -> Unit,
    ): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        val refresh = harness.Refresh()
        val call = client.call("missing", "read")
        client.settle()
        val requests = harness.occupyRequestThreads(places = 0)
        val rejection = harness.Rejection()
        try {
            val one = inBackground { first(harness, client, refresh) }
            rejection.await()
            val other = inBackground { second(harness, client, refresh) }
            eventually("the other one has arrived") { arrived(client.connection) }
            rejection.resume()
            one.get(3, TimeUnit.SECONDS)
            other.get(3, TimeUnit.SECONDS)
        } finally {
            rejection.resume()
            requests.releaseAll()
        }
        check(client, call)
        eventually("nothing waits") { !client.connection.hasWaiting }
    }

    private val wakeUpArrived = { connection: ClientConnection -> connection.wakeUp.get() == ClientConnection.WakeUp.QUEUED }

    @Test
    fun aRefusedRequestDoesNotTakeTheWakeUpOfWaitingOnesWithIt() = whileRejected(
        first = { _, client, _ -> assertEquals("RESOURCE_EXHAUSTED", client.answer(client.call("missing", "read")).code()) },
        second = { harness, _, refresh -> harness.finish(refresh) },
        arrived = wakeUpArrived,
    ) { client, call ->
        assertEquals("CAPABILITY_UNAVAILABLE", client.answer(call).code())
        assertEquals(0, client.connection.unread.get())
    }

    @Test
    fun aConnectionThatEndsDoesNotTakeTheWakeUpOfItsRequestsWithIt() = whileRejected(
        first = { _, client, _ -> client.close() },
        second = { harness, _, refresh -> harness.finish(refresh) },
        arrived = wakeUpArrived,
    ) { client, _ -> eventually("the request is let go") { client.connection.unread.get() == 0 } }

    @Test
    fun aConnectionCanEndWhileTheWakeUpOfItsRequestsIsRefused() = whileRejected(
        first = { _, _, refresh -> refresh.resume() },
        second = { _, client, _ -> client.close() },
        arrived = { !it.open },
    ) { client, _ -> eventually("the request is let go") { client.connection.unread.get() == 0 } }

    /** The wake-up has seen that requests wait. Before it gets onto the lane, a run that was under way deals with all of them. */
    @Test
    fun aRefusedWakeUpIsNotTriedAgainWhenNothingWaitsAnyMore() {
        val handling = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val policy = CallerPolicy { _, operation, _, _ ->
            if (operation == Operation.GET_HEALTH) { handling.countDown(); goOn.await() }
            operation != Operation.GET_HEALTH
        }
        Harness(service, policy = policy).use { harness ->
            val client = harness.ready()
            val refresh = harness.Refresh()
            val first = client.send(Operation.GET_HEALTH, fields = """{"serviceId":"svc"}""")
            client.settle()
            refresh.publish()
            val second = client.call("missing", "read")
            assertTrue(handling.await(3, TimeUnit.SECONDS))
            val lane = Harness.PausedLane(client.connection)
            try {
                refresh.resume()
                lane.await()
                assertTrue(wakeUpArrived(client.connection))
                goOn.countDown()
                for (request in listOf(first, second)) assertEquals("CAPABILITY_UNAVAILABLE", client.answer(request).code())
                // All threads are busy with this only after the run has ended.
                val requests = harness.occupyRequestThreads(places = 0)
                assertFalse(client.connection.hasWaiting)
                val timers = harness.timers()
                lane.resume()
                harness.finish(refresh)
                assertTrue("the wake-up was refused", lane.refused)
                assertEquals("nothing is left to do", timers, harness.timers())
                harness.recover(requests)
            } finally {
                goOn.countDown()
                lane.resume()
            }
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("missing", "read")).code())
        }
    }

    @Test
    fun waitingRequestsAreGivenUpQuietlyWhenTheRuntimeStops(): Unit = Harness(service).use { harness ->
        val client = harness.ready()
        val refresh = harness.Refresh()
        client.call("svc", "read")
        client.settle()
        harness.stopRequestsAndTimers()
        harness.finish(refresh)
        assertFalse(harness.telemetry.dump(), harness.telemetry.dump().contains("internal_error"))
        assertEquals(1, client.connection.unread.get())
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
