package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.spi.JobRef
import com.kylinos.ai.capability.spi.SessionRef
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallTest {
    private val service = FakeService("svc", capability("read"), capability("write", retry = RetryPolicy.SAFE), capability("fixed", cancellable = false))

    @Test
    fun startsWithoutAnyServiceAndReportsAnEmptyCatalog(): Unit = Harness().use { harness ->
        val answer = harness.local().discover()
        assertEquals("ok", answer.status())
        assertEquals(JsonArray(emptyList()), answer["result"]!!.jsonObject["services"])
    }

    @Test
    fun discoveryNeverBindsAndTheFirstCallDoes(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        client.discover("""{"detail":"full","filter":{"serviceId":"svc"}}""")
        assertEquals(0, service.binds.get())
        val request = client.call("svc", "read")
        service.next().complete()
        assertEquals("ok", client.answer(request).status())
        val second = client.call("svc", "read")
        service.next().complete()
        client.answer(second)
        assertEquals("the binding is reused", 1, service.binds.get())
    }

    @Test
    fun refusalsHaveStableCodesAndConfirmThatNothingStarted(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val expected = mapOf(
            client.call("other", "read") to "CAPABILITY_UNAVAILABLE",
            client.call("svc", "other") to "CAPABILITY_UNAVAILABLE",
            client.call("svc", "read", version = "2.0") to "UNSUPPORTED_CAPABILITY_VERSION",
            client.call("svc", "write") to "INVALID_REQUEST",
            client.call("svc", "read", timeoutMillis = -1) to "DEADLINE_EXCEEDED",
            client.send(Operation.CALL, fields = """{"serviceId":"svc"}""") to "INVALID_REQUEST",
        )
        for ((request, code) in expected) {
            val answer = client.answer(request)
            assertEquals(code, answer.code())
            assertEquals("error", answer.status())
            assertEquals("not_started", answer.execution())
        }
        assertEquals(0, service.invokeCount.get())
    }

    @Test
    fun callerIdentityComesFromTheHost(): Unit = Harness(service).use { harness ->
        val forged = ""","callerId":"other","callerName":"Fake","callerPackageName":"other","callerNameSelfReported":true"""
        harness.guest("vm-3").call("svc", "read", session = "s1", extra = forged)
        val request = service.next().request
        assertEquals("guest:vm-3", request.callerId)
        assertEquals("s1", request.sessionId)
        assertNull(request.callerName)
        assertNull(request.callerPackageName)
        assertFalse(request.callerNameSelfReported)

        val local = Caller("android:u0:example.notes", Caller.Kind.LOCAL, false, "Notes", "example.notes")
        TestClient(harness, local).call("svc", "read", extra = forged)
        val actual = service.next().request
        assertEquals(local.callerId, actual.callerId)
        assertEquals(local.name, actual.callerName)
        assertEquals(local.packageName, actual.callerPackageName)
        assertFalse(actual.callerNameSelfReported)
    }

    @Test
    fun executionImpactIsForwardedAndNeverInvented(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        for (execution in listOf("not_started", "partial", "executed", null)) {
            val request = client.call("svc", "read")
            service.next().fail("FAILED", execution)
            assertEquals(execution, client.answer(request).execution())
        }
    }

    @Test
    fun deadlineBeforeDispatchIsCertainAndAfterDispatchUnknown(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val release = CountDownLatch(1)
        val working = service.describe
        service.describe = {
            release.await(1, TimeUnit.SECONDS)
            working()
        }
        val waiting = client.answer(client.call("svc", "read", timeoutMillis = 60))
        assertEquals("error", waiting.status())
        assertEquals("not_started", waiting.execution())
        release.countDown()

        eventually("the Service accepts calls again") { client.answer(client.call("svc", "read", timeoutMillis = 200)).status() == "unknown" }
        val late = service.next()
        assertTrue("the timeout is forwarded as a cancellation", service.cancels.poll(1, TimeUnit.SECONDS) != null)
        late.complete()
        assertNull("a late result does not reach the caller again", client.channel.responses.values.firstNotNullOfOrNull { it.poll() })
    }

    @Test
    fun cancellationAndFinalResultAreReportedSeparately(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val request = client.call("svc", "read", session = "s1")
        val received = service.next()
        assertFalse("another session cannot cancel it", client.answer(client.cancel(request, session = "s2")).accepted())
        assertFalse("another connection cannot cancel it", harness.local().let { it.answer(it.cancel(request, session = "s1")) }.accepted())
        assertTrue(client.answer(client.cancel(request, session = "s1")).accepted())
        assertEquals(received.request.invocationId, service.cancels.take().invocationId)
        client.channel.noAnswer(request)
        received.complete()
        assertEquals("the call completed although cancellation was accepted", "ok", client.answer(request).status())
        assertFalse(client.answer(client.cancel(request, session = "s1")).accepted())
    }

    @Test
    fun capabilitiesThatCannotBeCancelledSaySo(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val request = client.call("svc", "fixed")
        service.next()
        val answer = client.answer(client.cancel(request))
        assertFalse(answer.accepted())
        assertEquals("NOT_CANCELLABLE", answer["result"]!!.jsonObject.string("reason"))
        assertTrue(service.cancels.isEmpty())
    }

    @Test
    fun aFullPlatformRefusesAtOnceButStillCancels(): Unit =
        Harness(service, config = RuntimeConfig(maxInFlight = 4, maxInFlightPerConnection = 3)).use { harness ->
            val first = harness.local("one")
            val second = harness.local("two")
            val running = List(3) { first.call("svc", "read").also { service.next() } }
            assertEquals("RESOURCE_EXHAUSTED", first.answer(first.call("svc", "read")).code())
            val other = second.call("svc", "read").also { service.next() }
            val refused = second.answer(second.call("svc", "read"))
            assertEquals("RESOURCE_EXHAUSTED", refused.code())
            assertEquals("not_started", refused.execution())
            assertEquals(4, service.invokeCount.get())
            assertTrue(first.answer(first.cancel(running[0])).accepted())
            assertTrue(second.answer(second.cancel(other)).accepted())
        }

    @Test
    fun acceptedJobsCarryTheirServiceAndBrokenAnswersAreUnknown(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val job = client.call("svc", "write", extra = ""","idempotencyKey":"k1"""")
        val received = service.next()
        assertEquals("k1", received.request.idempotencyKey)
        received.complete(status = "accepted") { it.jobRef = JobRef().also { ref -> ref.jobId = "job-1"; ref.queryCapability = "getJob" } }
        val answer = client.answer(job)
        assertEquals("accepted", answer.status())
        assertEquals("svc", answer["jobRef"]!!.jsonObject.string("serviceId"))

        val broken = client.call("svc", "read")
        service.next().complete { it.result = "not json".toByteArray() }
        assertEquals("unknown", client.answer(broken).status())
    }

    @Test
    fun aRepeatedTerminalCallbackIsIgnored(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val request = client.call("svc", "read")
        val received = service.next()
        received.complete()
        received.fail("LATE")
        assertEquals("ok", client.answer(request).status())
        client.channel.noAnswer(request)
    }

    @Test
    fun losingTheServiceSeparatesCertainFromUnknownAndSparesOthers() {
        val other = FakeService("other", capability("read"))
        Harness(service, other).use { harness ->
            val client = harness.local()
            val dispatched = client.call("svc", "read")
            val old = service.next()
            val unrelated = client.call("other", "read")
            val otherCall = other.next()
            service.die()
            val lost = client.answer(dispatched)
            assertEquals("unknown", lost.status())
            assertEquals("SERVICE_DISCONNECTED", lost.code())
            assertNull(lost.execution())

            otherCall.complete()
            assertEquals("ok", client.answer(unrelated).status())

            val next = client.call("svc", "read")
            val current = service.next()
            old.complete()
            client.channel.noAnswer(next)
            current.complete()
            assertEquals("ok", client.answer(next).status())
            assertEquals(2, service.binds.get())

            service.dead = true
            val undelivered = client.answer(client.call("svc", "read"))
            assertEquals("error", undelivered.status())
            assertEquals("not_started", undelivered.execution())
        }
    }

    @Test
    fun aStuckServiceBlocksOnlyItself() {
        val stuck = FakeService("stuck", capability("read"))
        val block = CountDownLatch(1)
        stuck.describe = { block.await(); throw IllegalStateException("too late") }
        Harness(service, stuck).use { harness ->
            val client = harness.local()
            val first = client.answer(client.call("stuck", "read"))
            assertEquals("SERVICE_UNAVAILABLE", first.code())
            assertEquals("SERVICE_UNAVAILABLE", client.answer(client.call("stuck", "read")).code())
            assertEquals("no second blocking call while the first has not returned", 1, stuck.binds.get())
            val request = client.call("svc", "read")
            service.next().complete()
            assertEquals("ok", client.answer(request).status())
            block.countDown()
        }
    }

    @Test
    fun healthIsReadWithoutMistakingAConnectionForReadiness(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        for (state in listOf("ready", "busy", "not_ready", "failed")) {
            service.health = state
            val result = client.health("svc")["result"]!!.jsonObject
            assertEquals("bound", result.string("bindingState"))
            assertEquals("connected", result.string("connectionState"))
            assertEquals(state, result.string("serviceHealth"))
        }
    }

    @Test
    fun anAnswerThatArrivedBeforeTheProcessEndedCounts(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        repeat(200) {
            val request = client.call("svc", "read")
            service.next().complete()
            service.die()
            assertEquals("ok", client.answer(request).status())
        }
    }

    @Test
    fun aCancellationSentRightAfterItsCallFindsIt(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        repeat(300) {
            val request = client.call("svc", "read")
            val answer = client.answer(client.cancel(request))
            assertTrue("$answer", answer.accepted())
            service.invocations.poll(20, TimeUnit.MILLISECONDS)?.fail("CANCELLED")
            client.answer(request)
        }
    }

    @Test
    fun answersThatOtherParsersWouldRejectNeverReachTheClient(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        for (result in listOf("NaN", "[1e]", "{\"a\":abc}", "\"\u0001\"", "[".repeat(33) + "]".repeat(33))) {
            val request = client.call("svc", "read")
            service.next().complete { it.result = result.toByteArray() }
            assertEquals(result, "INVALID_SERVICE_RESPONSE", client.answer(request).code())
        }
        val request = client.call("svc", "read")
        service.next().complete { it.sessionRef = SessionRef().also { ref -> ref.id = "x".repeat(300_000) } }
        assertEquals("INVALID_SERVICE_RESPONSE", client.answer(request).code())
    }

    @Test
    fun unusableRequestsAreAnsweredWithTheIdTheyCameWith(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        val fields = """"protocolVersion":"1","serviceId":"svc","capabilityId":"read","capabilityVersion":"1.0""""
        for (message in listOf(
            """{"requestId":"r1","deadline":"+999999999-12-31T23:59:59Z",$fields,"payload":{"encoding":"application/json","data":{}}}""",
            """{"requestId":"r1","deadline":"2099-01-01T00:00:00Z",$fields,"payload":{"encoding":"application/json","data":${"[".repeat(34)}${"]".repeat(34)}}}""",
        )) {
            harness.core.submit(client.connection, Operation.CALL, message.toByteArray())
            assertEquals("INVALID_REQUEST", client.answer("r1").code())
        }
        harness.core.submit(client.connection, Operation.CALL, """{"requestId":"not a valid id"}""".toByteArray())
        assertEquals("INVALID_REQUEST", client.answer("not a valid id").code())
    }

    @Test
    fun removingAServiceWhileCallsWaitForItsBindingAnswersThem(): Unit = Harness(service).use { harness ->
        val client = harness.local()
        repeat(100) { round ->
            val requests = List(4) { client.call("svc", "read", timeoutMillis = 60_000) }
            harness.uninstall(service)
            requests.forEach { request ->
                service.invocations.poll(5, TimeUnit.MILLISECONDS)?.complete()
                assertTrue("round $round", client.answer(request).status() != null)
            }
            service.invocations.clear()
            harness.install(service)
            client.discover()
        }
    }
}
