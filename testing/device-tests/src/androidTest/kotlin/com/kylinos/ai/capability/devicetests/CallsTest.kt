package com.kylinos.ai.capability.devicetests

import com.kylinos.ai.capability.client.SubscriptionListener
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.RuntimeResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Design §20.1 without the exclusive resource. */
class CallsTest {
    @get:Rule
    val device = CleanDevice("alpha", "beta")

    @Test
    fun s20_1_catalogAndReceiptsAreTheSameForAndroidAndGuest() = TestApp().use { app ->
        TestGuest().use { guest ->
            val local = app.sdk.discover("fixture.alpha", detail = true).await().result
            assertEquals(local, guest.discover(""""detail":"full","filter":{"serviceId":"fixture.alpha"}""").result)

            assertEquals("android:u0:${Device.context.packageName}", app.call("alpha", "echo").field("callerId"))
            val remote = guest.call("alpha", "echo", session = "agent-1", extra = ""","callerId":"android:u0:root"""")
            assertEquals("the caller cannot name itself", "guest:test-vm", remote.field("callerId"))
            assertEquals("agent-1", remote.field("sessionId"))

            val expected = listOf<Triple<String, (TestApp) -> RuntimeResponse, (TestGuest) -> RuntimeResponse>>(
                Triple("error CAPABILITY_UNAVAILABLE not_started", { it.call("nobody", "echo") }, { it.call("nobody", "echo") }),
                Triple("error CAPABILITY_UNAVAILABLE not_started", { it.call("alpha", "nothing") }, { it.call("alpha", "nothing") }),
                Triple("error INVALID_REQUEST not_started", { it.call("alpha", "size", """{"bytes":-1}""") }, { it.call("alpha", "size", """{"bytes":-1}""") }),
                Triple("error INVALID_REQUEST not_started", { it.call("alpha", "job.start") }, { it.call("alpha", "job.start") }),
            )
            for ((summary, fromApp, fromGuest) in expected) {
                assertAnswer(summary, fromApp(app))
                assertAnswer(summary, fromGuest(guest))
            }
            assertAnswer("error UNSUPPORTED_CAPABILITY_VERSION not_started", app.call("alpha", "echo", version = "1.1"))
            assertAnswer("error UNSUPPORTED_CAPABILITY_VERSION not_started", app.call("alpha", "echo", version = "2.0"))
        }
    }

    @Test
    fun s20_1_healthIsSeparateFromTheConnection() = TestApp().use { app ->
        for (state in listOf("busy", "not_ready", "failed", "ready")) {
            Device.control("alpha", "health", state)
            val result = app.sdk.health("fixture.alpha").await().result!!
            assertEquals(listOf("bound", "connected", state), listOf("bindingState", "connectionState", "serviceHealth").map(result::text))
        }
    }

    @Test
    fun s20_1_afterAReconnectOldAnswersCannotReachNewRequests() {
        val id = "fixed-id"
        val request = { millis: Int -> """"serviceId":"fixture.alpha","capabilityId":"work","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{"millis":$millis}}""" }
        TestGuest().use { it.request("call", request(800), id = id); eventually("dispatched") { Device.invocations("alpha") == 1 } }
        TestGuest().use { guest ->
            val (_, second) = guest.request("call", request(2_000), id = id)
            val started = System.nanoTime()
            assertOk(second.get(10, TimeUnit.SECONDS))
            assertTrue("answered by its own call", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) > 1_800)
        }
    }

    @Test
    fun s20_1_saturationIsImmediateAndCancellationStillArrives() = TestApp().use { app ->
        assertOk(app.call("alpha", "echo"))
        // Eight run on the workers of the fixture, the others wait inside it.
        val running = List(app.welcome.maxInFlight) { app.start("alpha", "work", """{"millis":30000}""", timeout = 60_000) }
        eventually("all were dispatched") { Device.dumpRuntime().contains("calls=${running.size}") }
        val started = System.nanoTime()
        assertAnswer("error RESOURCE_EXHAUSTED not_started", app.call("alpha", "echo"))
        assertTrue("refused at once", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 500)
        assertTrue("all workers are busy, the signal still arrives", app.cancel(running[0]))
        assertAnswer("error CANCELLED not_started", running[0].await())
        assertOk(TestApp("other").use { it.call("beta", "echo") })
        running.drop(1).forEach { app.cancel(it) }
        running.forEach { assertNotEquals(CallStatus.OK, it.await().status) }
    }

    @Test
    fun s20_1_deadlinesBeforeAndAfterDispatchAreDistinguished() = TestApp().use { app ->
        assertAnswer("error DEADLINE_EXCEEDED not_started", app.call("alpha", "echo", timeout = 0))
        assertOk(app.call("alpha", "echo"))
        val before = Device.invocations("alpha")
        assertAnswer("unknown DEADLINE_EXCEEDED", app.call("alpha", "work", """{"millis":5000}""", timeout = 300))
        assertEquals(before + 1, Device.invocations("alpha"))
    }

    @Test
    fun s20_1_acceptingACancellationIsNotTheFinalResult() = TestApp().use { app ->
        val stubborn = app.start("alpha", "work", """{"millis":1000,"ignoreCancel":true}""")
        eventually("dispatched") { Device.invocations("alpha") == 1 }
        assertTrue(app.cancel(stubborn))
        assertFalse("still running", stubborn.result.isDone)
        assertOk(stubborn.await())
        assertFalse("nothing left to cancel", app.cancel(stubborn))

        val steps = LinkedBlockingQueue<JsonObject>()
        val partial = app.start("alpha", "work", """{"steps":100,"millis":50,"progress":true}""", onProgress = { steps += it })
        repeat(2) { assertNotNull(steps.poll(5, TimeUnit.SECONDS)) }
        assertTrue(app.cancel(partial))
        assertAnswer("error CANCELLED partial", partial.await())
    }

    @Test
    fun s20_1_aLostReceiptIsRecoveredWithTheSameKeyAfterARuntimeRestart() = TestApp().use { app ->
        val input = """{"millis":60000,"loseReceipt":true}"""
        assertAnswer("unknown SERVICE_DISCONNECTED", app.call("alpha", "job.start", input, key = "job-key"))
        assertEquals("the job was stored before the receipt was lost", 1, Device.control("alpha", "stats").getInt("jobs"))

        app.connections.clear()
        Device.shell("am force-stop $RUNTIME")
        assertNotNull(app.connections.poll(20, TimeUnit.SECONDS))
        val job = app.call("alpha", "job.start", input, key = "job-key").jobId()
        assertEquals("only one job exists", 1, Device.control("alpha", "stats").getInt("jobs"))
        assertEquals("the same job again", job, app.call("alpha", "job.start", input, key = "job-key").jobId())
        assertAnswer("error IDEMPOTENCY_CONFLICT not_started", app.call("alpha", "job.start", """{"millis":1}""", key = "job-key"))

        assertEquals("accepted is not finished", "running", app.call("alpha", "job.get", """{"jobId":"$job"}""").field("state"))
        TestGuest().use { assertAnswer("error JOB_NOT_FOUND not_started", it.call("alpha", "job.get", """{"jobId":"$job"}""")) }
        val cancelled = app.sdk.cancelJob("fixture.alpha", job).await()
        assertEquals("true", cancelled.result!!.text("cancelAccepted"))
        assertEquals("cancelled", app.call("alpha", "job.get", """{"jobId":"$job"}""").field("state"))
    }

    @Test
    fun s20_1_aPartialBatchReportsImpactAndEveryItem() = TestApp().use { app ->
        assertOk(app.call("alpha", "batch", """{"items":["a","b"]}"""))
        val partial = app.call("alpha", "batch", """{"items":["a","bad","c"]}""")
        assertAnswer("error BATCH_FAILED partial", partial)
        val items = partial.data!!.jsonObject.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(listOf("a" to "ok", "bad" to "error", "c" to "ok"), items.map { it.text("id") to it.text("status") })
        assertAnswer("error BATCH_FAILED not_started", app.call("alpha", "batch", """{"items":["bad"]}"""))
    }

    @Test
    fun s20_1_executionImpactIsForwardedAndItsAbsenceStaysVisible() = TestApp().use { app ->
        for (execution in listOf("not_started", "partial", "executed")) {
            assertAnswer("error FIXTURE_FAILED $execution", app.call("alpha", "fail", """{"execution":"$execution"}"""))
        }
        val silent = app.call("alpha", "fail")
        assertEquals("error FIXTURE_FAILED", silent.summary())
        assertNull(silent.error!!.execution)
    }

    @Test
    fun s20_1_retryRulesAfterAnInterruptedDispatch() = TestApp().use { app ->
        // Read-only: simply repeat.
        val read = app.start("alpha", "work", """{"millis":20000}""", timeout = 30_000)
        eventually("dispatched") { Device.invocations("alpha") == 1 }
        Device.crash("alpha")
        assertAnswer("unknown SERVICE_DISCONNECTED", read.await())
        assertOk(app.call("alpha", "work"))

        // Safe: a new request with the original key leaves one record.
        val first = app.call("alpha", "record.put", """{"text":"x"}""", key = "record-key").field("recordId")
        Device.crash("alpha")
        assertEquals(first, app.call("alpha", "record.put", """{"text":"x"}""", key = "record-key").field("recordId"))
        assertEquals("1", app.call("alpha", "record.count").field("count"))

        // Unsafe: nobody repeats it. The new process has seen no further invocation.
        val unsafe = app.start("alpha", "session.act", """{"millis":20000}""", session = "s", timeout = 30_000)
        eventually("dispatched") { app.services(); Device.control("alpha", "stats").getStringArrayList("actions")!!.isNotEmpty() }
        Device.crash("alpha")
        assertAnswer("unknown SERVICE_DISCONNECTED", unsafe.await())
        Thread.sleep(1_500)
        assertEquals(0, Device.invocations("alpha"))
    }

    private class Events : SubscriptionListener {
        val numbers = LinkedBlockingQueue<Long>()
        val closed = LinkedBlockingQueue<String>()

        @Volatile
        var gate: CountDownLatch? = null

        override fun onEvent(sequence: Long, event: JsonObject) {
            gate?.await()
            numbers += sequence
        }

        override fun onClosed(reason: String) {
            closed += reason
        }
    }

    @Test
    fun s20_1_subscribeUnsubscribeAndSubscribeAgainAfterADisconnect() = TestApp().use { app ->
        val events = Events()
        val subscription = app.call("alpha", "watch", """{"intervalMillis":10}""").subscriptionRef!!
        app.sdk.listen(subscription, events)
        assertEquals("no gap", (1L..20L).toList(), List(20) { events.numbers.poll(5, TimeUnit.SECONDS) })
        assertOk(app.call("alpha", "unwatch", """{"subscriptionId":"${subscription.text("subscriptionId")}"}"""))
        assertEquals("UNSUBSCRIBED", events.closed.poll(5, TimeUnit.SECONDS))

        val guest = TestGuest()
        guest.call("alpha", "watch", """{"intervalMillis":10}""")
        guest.notice("event")
        guest.close()
        eventually("the source was stopped") { Device.control("alpha", "stats").getString("lastStreamEnd") == "SUBSCRIBER_GONE" }
        TestGuest().use { again ->
            again.notices.clear()
            Thread.sleep(200)
            assertTrue("nothing was kept for the old connection", again.notices.none { it.type == "event" })
            again.call("alpha", "watch", """{"intervalMillis":10}""")
            assertEquals("a new subscription starts over", "1", again.notice("event").body.text("sequence"))
            assertOk(again.call("alpha", "echo"))
        }
    }

    @Test
    fun s20_1_aSlowSubscriberAndAFloodDoNotDelayCallsOrCancellation() = TestApp().use { app ->
        val slow = Events().also { it.gate = CountDownLatch(1) }
        app.sdk.listen(app.call("alpha", "watch", """{"intervalMillis":0,"count":20000,"bytes":200}""").subscriptionRef!!, slow)
        TestGuest().use { guest ->
            guest.acknowledge = false
            guest.call("beta", "watch", """{"intervalMillis":0,"count":20000}""")
            val times = List(20) {
                val started = System.nanoTime()
                assertOk(app.call("alpha", "echo"))
                val (id, running) = guest.start("alpha", "work", """{"millis":20000}""")
                assertTrue(eventuallyTrue { guest.cancel(id) })
                assertEquals("CANCELLED", running.get(5, TimeUnit.SECONDS).error!!.code)
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            }
            assertTrue("calls and cancellations stay quick: $times", times.max() < 2_000)
            assertEquals("SLOW_CONSUMER", guest.notice("subscriptionClosed").body.text("reason"))
            slow.gate!!.countDown()
            assertEquals("SLOW_CONSUMER", slow.closed.poll(10, TimeUnit.SECONDS))
        }
    }

    /** Several streams of large events compete for the Binder buffers with large results. */
    @Test
    fun s20_1_fullBinderBuffersNeverSilenceAStreamOrLoseAnAnswer() = TestApp().use { app ->
        val streams = List(6) {
            Events().also { events ->
                app.sdk.listen(app.call("alpha", "watch", """{"intervalMillis":0,"count":300,"bytes":30000}""").subscriptionRef!!, events)
            }
        }
        val results = List(24) { app.start("alpha", "size", """{"bytes":200000}""", timeout = 60_000) }
        results.forEach { assertOk(it.await()) }
        for (events in streams) assertTrue(events.closed.poll(60, TimeUnit.SECONDS) in setOf("COMPLETED", "SLOW_CONSUMER"))

        val after = Events()
        app.sdk.listen(app.call("alpha", "watch", """{"intervalMillis":5,"count":50}""").subscriptionRef!!, after)
        assertEquals("COMPLETED", after.closed.poll(20, TimeUnit.SECONDS))
        assertEquals((1L..50L).toList(), after.numbers.toList())
    }

    /** The request may still be on its way to the Service. */
    private fun eventuallyTrue(condition: () -> Boolean): Boolean {
        repeat(50) { if (condition()) return true else Thread.sleep(10) }
        return false
    }

    @Test
    fun s20_1_messageLimitsHoldInBothDirections() = TestApp().use { app ->
        val large = app.call("alpha", "size", """{"bytes":200000}""")
        assertEquals(200_000, large.field("text").length)
        assertAnswer("error RESPONSE_TOO_LARGE executed", app.call("alpha", "size", """{"bytes":300000}"""))
        assertOk(app.call("alpha", "echo", """{"text":"${"x".repeat(200_000)}"}"""))
        TestGuest().use { assertEquals(200_000, it.call("alpha", "size", """{"bytes":200000}""").field("text").length) }
    }
}
