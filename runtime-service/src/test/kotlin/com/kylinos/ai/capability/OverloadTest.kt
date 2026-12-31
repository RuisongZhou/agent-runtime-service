package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.CallerPolicy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whoever finds no room is told so, and whoever is done makes room. */
class OverloadTest {
    private val service = FakeService("svc", capability("read"))

    private fun assertRefused(answer: JsonObject) =
        assertEquals("$answer", "RESOURCE_EXHAUSTED" to "not_started", answer.code() to answer.execution())

    // Calls that wait for a Service to start

    @Test
    fun callsThatEndedMakeRoomWhileTheServiceStarts() {
        val endings = mapOf<String, (Harness, TestClient, List<String>) -> Unit>(
            "CANCELLED" to { _, client, calls -> calls.forEach { assertTrue(client.answer(client.cancel(it)).accepted()) } },
            "DEADLINE_EXCEEDED" to { _, _, _ -> },
            "PERMISSION_DENIED" to { harness, client, _ -> harness.core.policyChanged(client.caller.callerId, setOf("svc")) },
            "CONNECTION_LOST" to { _, client, _ -> client.close() },
        )
        for ((code, end) in endings) {
            val service = FakeService("svc", capability("read")).also { it.connectGate = CountDownLatch(1) }
            Harness(service, config = RuntimeConfig()).use { harness ->
                val client = harness.local("one")
                val ended = List(32) { client.call("svc", "read", timeoutMillis = if (code == "DEADLINE_EXCEEDED") 1_500 else 60_000) }
                eventually("$code: all wait") { service.binds.get() == 1 && harness.core.dump().contains(" calls=32 ") }
                end(harness, client, ended)
                if (client.connection.open) ended.forEach { assertEquals(code, client.answer(it).code()) }
                eventually("$code: all ended") { harness.core.dump().contains(" calls=0 ") }

                val other = harness.local("other")
                val calls = List(32) { other.call("svc", "read") }
                other.settle()
                assertEquals("$code: nobody is refused", emptyList<String>(), other.channel.answered.toList())
                service.connectGate!!.countDown()
                assertEquals(code, calls.toSet(), List(32) { service.next().also { it.complete() }.request.requestId }.toSet())
                calls.forEach { assertEquals("ok", other.answer(it).status()) }
                assertEquals("$code: only these reached the Service", 32, service.invokeCount.get())
                assertEquals("$code: one binding for all", 1, service.binds.get())
                assertEquals("$code: one answer each", client.channel.answered.distinct(), client.channel.answered.toList())
            }
        }
    }

    @Test
    fun aBindingThatNobodyWaitsForAnyMoreServesTheNextCall(): Unit = Harness(service, config = RuntimeConfig()).use { harness ->
        service.connectGate = CountDownLatch(1)
        val client = harness.local()
        val call = client.call("svc", "read")
        eventually("the Service starts") { service.binds.get() == 1 }
        assertTrue(client.answer(client.cancel(call)).accepted())
        service.connectGate!!.countDown()
        eventually("it is bound") { harness.core.dump().contains("svc 1.0") && harness.core.dump().contains(" bound") }
        val next = client.call("svc", "read")
        assertEquals(next, service.next().also { it.complete() }.request.requestId)
        assertEquals("ok", client.answer(next).status())
        assertEquals(1 to 0, service.binds.get() to service.unbinds.get())
    }

    @Test
    fun onlyCallsThatEndedMakeRoom(): Unit = Harness(service, config = RuntimeConfig(maxBindWaiters = 4)).use { harness ->
        service.connectGate = CountDownLatch(1)
        val client = harness.local()
        val calls = List(4) { client.call("svc", "read") }
        assertRefused(client.answer(client.call("svc", "read")))
        assertTrue(client.answer(client.cancel(calls[1])).accepted())
        val next = client.call("svc", "read")
        assertRefused(client.answer(client.call("svc", "read")))
        val waiting = calls - calls[1] + next
        assertTrue(client.channel.answered.none { it in waiting })
        service.connectGate!!.countDown()
        assertEquals(waiting.toSet(), List(4) { service.next().also { it.complete() }.request.requestId }.toSet())
        waiting.forEach { assertEquals("ok", client.answer(it).status()) }
    }

    @Test
    fun healthChecksThatEndedMakeRoom() {
        for (closes in listOf(true, false)) {
            val service = FakeService("svc", capability("read")).also { it.connectGate = CountDownLatch(1) }
            Harness(service, config = RuntimeConfig(maxBindWaiters = 1)).use { harness ->
                val client = harness.local("one")
                val other = harness.local("other")
                val timers = harness.timers()
                val check = client.send(Operation.GET_HEALTH, timeoutMillis = if (closes) 60_000 else 1_500, fields = """{"serviceId":"svc"}""")
                eventually("the Service starts") { service.binds.get() == 1 }
                assertRefused(other.answer(other.call("svc", "read")))
                if (closes) client.close() else assertEquals("DEADLINE_EXCEEDED", client.answer(check).code())
                val call = other.call("svc", "read")
                service.connectGate!!.countDown()
                assertEquals("closes=$closes", call, service.next().also { it.complete() }.request.requestId)
                assertEquals("ok", other.answer(call).status())
                eventually("closes=$closes: only the idle check of the binding is left") { harness.timers() == timers + 1 }
            }
        }
    }

    /** The binding is complete and is just telling everybody who waited. */
    @Test
    fun aCallThatIsCancelledWhileTheBindingCompletesIsNotForwarded() {
        val checks = AtomicInteger()
        val telling = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val policy = CallerPolicy { _, operation, _, _ ->
            // Asked when the health check arrives, and again when the Service has started.
            if (operation == Operation.GET_HEALTH && checks.incrementAndGet() == 2) { telling.countDown(); goOn.await() }
            true
        }
        Harness(service, config = RuntimeConfig(), policy = policy).use { harness ->
            service.connectGate = CountDownLatch(1)
            val client = harness.local()
            client.send(Operation.GET_HEALTH, fields = """{"serviceId":"svc"}""")
            val calls = List(3) { client.call("svc", "read") }
            client.settle()
            service.connectGate!!.countDown()
            assertTrue(telling.await(3, TimeUnit.SECONDS))
            assertTrue(client.answer(client.cancel(calls[1])).accepted())
            goOn.countDown()
            assertEquals(setOf(calls[0], calls[2]), List(2) { service.next().also { it.complete() }.request.requestId }.toSet())
            assertEquals(listOf("ok", "error", "ok"), calls.map { client.answer(it).status() })
            calls.forEach { client.channel.noAnswer(it, millis = 20) }
            assertEquals(2, service.invokeCount.get())
        }
    }

    @Test
    fun cancellationsAndACompletingBindingAgreeOnOneOutcome() {
        repeat(50) { round ->
            val service = FakeService("svc", capability("read")).also { it.connectGate = CountDownLatch(1) }
            Harness(service, config = RuntimeConfig()).use { harness ->
                val client = harness.local()
                val calls = List(8) { client.call("svc", "read") }
                client.settle()
                val start = CyclicBarrier(2)
                val completes = inBackground { start.await(); service.connectGate!!.countDown() }
                start.await()
                // Every other time the cancellations meet calls that are just being forwarded.
                if (round % 2 == 1) while (service.received.isEmpty()) Thread.onSpinWait()
                val cancellations = calls.map(client::cancel)
                completes.get(3, TimeUnit.SECONDS)
                cancellations.forEach { client.answer(it) }
                val next = client.call("svc", "read")
                eventually("the last one arrived") { service.received.any { it.request.requestId == next } }
                val forwarded = service.received.map { it.request.requestId }
                service.received.forEach { it.complete() }
                for (call in calls + next) {
                    val answer = client.answer(call)
                    assertEquals("round $round: $answer", if (call in forwarded) "ok" else "CANCELLED", answer.code() ?: answer.status())
                }
                assertEquals("round $round", client.channel.answered.distinct(), client.channel.answered.toList())
            }
        }
    }

    @Test
    fun aCallThatEndedBeforeItsServiceWasResolvedDoesNotStartIt(): Unit = Harness(service, config = RuntimeConfig()).use { harness ->
        val client = harness.local().also { it.discover() }
        val refresh = harness.Refresh { harness.core.catalog.refreshPackage(service.packageName) }
        val call = client.call("svc", "read")
        assertTrue(client.answer(client.cancel(call)).accepted())
        refresh.resume()
        val told = CountDownLatch(1)
        harness.core.after(0) { harness.core.catalog.afterRefresh { harness.core.after(20, told::countDown) } }
        assertTrue(told.await(3, TimeUnit.SECONDS))
        assertEquals(0, service.binds.get())
    }

    // Requests that no thread is free for

    @Test
    fun aRequestThatFindsNoThreadIsAnsweredOnceAndNoLongerCounts(): Unit = Harness(service).use { harness ->
        val client = harness.local().also { it.discover() }
        val running = client.call("svc", "read")
        val received = service.next()
        val requests = harness.occupyRequestThreads(places = 0)
        val refused = listOf(
            client.call("svc", "read"), client.cancel(running), client.send(Operation.DISCOVER, fields = "{}"),
            client.send(Operation.GET_HEALTH, fields = """{"serviceId":"svc"}"""),
        )
        refused.forEach { assertRefused(client.answer(it)) }
        assertEquals("INVALID_REQUEST", client.answer(client.send(Operation.CALL, fields = "{}")).code())
        client.send(Operation.CALL, onDecode = { error("a defect") }, fields = "{}")
        assertEquals(0, client.connection.unread.get())
        assertTrue("the refused cancellation did nothing", service.cancels.isEmpty())

        harness.recover(requests)
        assertTrue(client.answer(client.cancel(running)).accepted())
        received.fail("CANCELLED")
        assertEquals("CANCELLED", client.answer(running).code())
        val next = client.call("svc", "read")
        assertEquals("only the accepted ones reached the Service", next, service.next().also { it.complete() }.request.requestId)
        assertEquals("ok", client.answer(next).status())
        assertEquals("one answer each", client.channel.answered.distinct(), client.channel.answered.toList())
        assertEquals(0, client.connection.unread.get())
    }

    @Test
    fun refusalsNeverUseUpAConnection(): Unit = Harness(service).use { harness ->
        val clients = List(5) { harness.local("client$it").also { client -> client.discover() } }
        val requests = harness.occupyRequestThreads(places = 0)
        // More than one connection may have unread.
        repeat(100) { clients.forEach { client -> assertRefused(client.answer(client.call("svc", "read"))) } }
        harness.recover(requests)
        for (client in clients) {
            assertEquals(0, client.connection.unread.get())
            val call = client.call("svc", "read")
            service.next().complete()
            assertEquals("ok", client.answer(call).status())
        }
        assertEquals(5, service.invokeCount.get())
    }

    /** The connection was open when the request arrived. */
    @Test
    fun aRefusedRequestOfAnEndedConnectionIsLetGoQuietly() {
        var onArrival = {}
        val policy = object : CallerPolicy by CallerPolicy.ADMITTED {
            override fun permit(caller: Caller) = super.permit(caller).also { onArrival() }
        }
        Harness(service, policy = policy).use { harness ->
            val client = harness.local("one").also { it.discover() }
            val requests = harness.occupyRequestThreads(places = 0)
            onArrival = { onArrival = {}; client.close() }
            val call = client.call("svc", "read")
            client.channel.noAnswer(call, millis = 20)
            assertEquals(0, client.connection.unread.get())
            assertEquals(0L, harness.telemetry.counter("entry_rejected"))
            harness.recover(requests)
            val other = harness.local("other")
            val next = other.call("svc", "read")
            assertEquals(next, service.next().also { it.complete() }.request.requestId)
            assertEquals("ok", other.answer(next).status())
        }
    }

    /** One request finds the queue full. Before its lane learns about it, another one arrives on the same connection. */
    @Test
    fun aRefusalDoesNotLoseRequestsThatArriveAtTheSameTime() {
        for (recovers in listOf(false, true)) Harness(service).use { harness ->
            val client = harness.local().also { it.discover() }
            val requests = harness.occupyRequestThreads(places = 0)
            val rejection = harness.Rejection()
            try {
                val first = inBackground { client.call("missing", "read") }
                rejection.await()
                val second = inBackground { client.call("missing", "read") }
                eventually("the second one has arrived") { client.connection.unread.get() == 2 }
                // Either it is on the lane already, or it waits for the outcome of the first.
                eventually("the second one cannot go on") { second.isDone || second.isBlocked }
                if (recovers) {
                    harness.recover(requests)
                }
                rejection.resume()
                assertRefused(client.answer(first.get(3, TimeUnit.SECONDS)))
                val answer = client.answer(second.get(3, TimeUnit.SECONDS))
                if (recovers) assertEquals("CAPABILITY_UNAVAILABLE", answer.code()) else assertRefused(answer)
                assertEquals("recovers=$recovers", 0, client.connection.unread.get())
            } finally {
                rejection.resume()
                harness.recover(requests)
            }
            assertEquals("CAPABILITY_UNAVAILABLE", client.answer(client.call("missing", "read")).code())
        }
    }

    @Test
    fun aLaneRunsWhatItAcceptedInOrderAndRefusesTheRest() {
        RuntimeThreads { throw AssertionError(it) }.use { threads ->
            val pool = ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, ArrayBlockingQueue(1))
            val full = CountDownLatch(1)
            try {
                pool.execute(full::await)
                pool.execute {}
                val lanes = List(3) { threads.serial(pool) }
                val ran = lanes.map { ConcurrentLinkedQueue<Pair<Int, Int>>() }
                val refused = AtomicInteger()
                val senders = List(9) { sender ->
                    val lane = sender % lanes.size
                    inBackground {
                        (0 until 2_000).filter { n ->
                            try {
                                lanes[lane].execute { ran[lane] += sender to n }
                                true
                            } catch (e: RejectedExecutionException) {
                                refused.incrementAndGet()
                                false
                            }
                        }
                    }
                }
                eventually("some are refused") { refused.get() > 100 }
                full.countDown()
                val accepted = senders.map { it.get(20, TimeUnit.SECONDS) }
                eventually("everything accepted has run") { ran.sumOf { it.size } == accepted.sumOf { it.size } }
                accepted.forEachIndexed { sender, numbers ->
                    assertEquals("sender $sender", numbers, ran[sender % lanes.size].filter { it.first == sender }.map { it.second })
                }
            } finally {
                pool.shutdownNow()
            }
        }
    }

    /** The request has arrived just before. */
    @Test
    fun aRuntimeThatStopsRefusesQuietly() {
        var onArrival = {}
        val policy = object : CallerPolicy by CallerPolicy.ADMITTED {
            override fun permit(caller: Caller) = super.permit(caller).also { onArrival() }
        }
        val harness = Harness(service, policy = policy)
        val client = harness.local().also { it.discover() }
        onArrival = harness::close
        val call = client.call("svc", "read")
        client.channel.noAnswer(call, millis = 20)
        assertEquals(0, client.connection.unread.get())
        assertFalse(harness.telemetry.dump(), harness.telemetry.dump().let { it.contains("internal_error") || it.contains("entry_rejected") })
    }
}
