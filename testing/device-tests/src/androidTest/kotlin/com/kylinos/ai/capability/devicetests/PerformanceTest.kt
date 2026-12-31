package com.kylinos.ai.capability.devicetests

import android.os.Bundle
import com.kylinos.ai.capability.client.SubscriptionListener
import com.kylinos.ai.capability.contract.ContractLimits
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Design §20.3, the parts that can be measured on this device. Collects numbers and asserts nothing
 * about them, because the budgets are to be set on the target device.
 */
class PerformanceTest {
    private val report = linkedMapOf<String, JsonObject>()

    private inline fun micros(action: () -> Unit): Long {
        val started = System.nanoTime()
        action()
        return (System.nanoTime() - started) / 1_000
    }

    private fun record(name: String, samples: List<Long>, more: JsonObjectBuilder.() -> Unit = {}) {
        val sorted = samples.sorted()
        fun at(share: Double) = sorted[(sorted.size * share).toInt().coerceAtMost(sorted.size - 1)]
        report[name] = buildJsonObject {
            put("count", sorted.size)
            put("p50Micros", at(0.50))
            put("p95Micros", at(0.95))
            put("p99Micros", at(0.99))
            put("maxMicros", sorted.last())
            more()
        }
    }

    private fun runtimeTiming(name: String): String =
        Device.dumpRuntime().lines().firstOrNull { it.trim().startsWith("$name=") }?.substringAfter('=')?.trim() ?: "none"

    private fun save() {
        val json = JsonObject(report).toString()
        File(Device.context.filesDir, "performance.json").writeText(json)
    }

    @Test
    fun measure() {
        catalog()
        CleanDevice.prepare("alpha", "beta", "raw")
        TestApp().use { app ->
            binding(app)
            calls(app)
            concurrency(app)
            composition(app)
            events(app)
            files(app)
            resources(app)
            report["runtimeProcess"] = buildJsonObject {
                val pss = Device.shell("dumpsys meminfo $RUNTIME").lines().first { "TOTAL PSS:" in it }
                put("pssKiB", pss.substringAfter("TOTAL PSS:").trim().substringBefore(' ').toLong())
            }
        }
        idle()
        save()
    }

    /** What the idle time is weighed against: the time of the next call and the memory of a Service that stays. */
    private fun idle() {
        Device.setIdleMillis(500)
        try {
            CleanDevice.prepare("alpha")
            TestApp().use { app ->
                fun released() = eventually("released") { Device.bindingState("alpha") == "unbound" }
                fun pss() = Device.shell("dumpsys meminfo com.example.fixture.alpha").lines().first { "TOTAL PSS:" in it }
                    .substringAfter("TOTAL PSS:").trim().substringBefore(' ').toLong()
                assertOk(app.call("alpha", "echo"))
                val bound = pss()
                record("call.firstAfterReleaseProcessAlive", List(15) {
                    released()
                    micros { assertOk(app.call("alpha", "echo")) }
                }) { put("pssKiBBound", bound) }
                record("call.firstAfterReleaseProcessEnded", List(15) {
                    released()
                    Device.crash("alpha")
                    micros { assertOk(app.call("alpha", "echo")) }
                })
                released()
                report["idle"] = buildJsonObject { put("pssKiBReleased", pss()) }
            }
        } finally {
            Device.setIdleMillis(0)
            Device.shell("am force-stop $RUNTIME")
        }
    }

    private fun catalog() {
        CleanDevice.prepare()
        TestApp().use { app ->
            record("catalog.discoverEmpty", List(200) { micros { app.services() } })
            record("catalog.rescanEmpty", List(50) { micros { app.services(refresh = true) } })
            val visible = List(10) {
                app.revisions.clear()
                // Includes the time the platform needs before it announces the package.
                Device.install("alpha")
                val installed = System.nanoTime()
                val told = app.revisions.poll(10, TimeUnit.SECONDS)
                assertNotNull(told)
                val delay = ((System.nanoTime() - installed) / 1_000).coerceAtLeast(0)
                Device.uninstall("alpha")
                eventually("removed") { app.services().isEmpty() }
                delay
            }
            record("catalog.changeVisibleAfterInstallReturned", visible)
        }
        CleanDevice.prepare("alpha", "beta", "raw", "liar")
        TestApp().use { app ->
            val processes = { listOf("alpha", "beta", "raw", "liar").count { Device.fixturePid(it) != null } }
            record("catalog.discoverSummary", List(200) { micros { app.services() } })
            record("catalog.rescanUnchanged", List(50) { micros { app.services(refresh = true) } })
            record("catalog.details", List(200) { micros { app.sdk.discover("fixture.alpha", detail = true).await() } }) {
                put("serviceProcessesStarted", processes())
            }
        }
        val cold = List(10) {
            Device.shell("am force-stop $RUNTIME")
            micros { TestApp().use { app -> assertEquals(4, app.services().size) } }
        }
        record("catalog.coldStartToFirstDiscovery", cold) { put("services", 4) }
    }

    private fun binding(app: TestApp) {
        val cold = List(15) {
            Device.shell("am force-stop com.example.fixture.alpha")
            // The Runtime has to notice the lost binding first.
            Thread.sleep(300)
            micros { assertOk(app.call("alpha", "echo")) }
        }
        record("call.firstWithColdProcess", cold)
    }

    private fun calls(app: TestApp) {
        repeat(200) { app.call("alpha", "echo") }
        record("call.warm", List(2_000) { micros { app.call("alpha", "echo") } })
        for (bytes in listOf(1_024, 16_384, 200_000)) {
            val input = """{"text":"${"x".repeat(bytes)}"}"""
            record("call.echo${bytes / 1_024}KiB", List(200) { micros { assertOk(app.call("alpha", "echo", input)) } })
        }
        record("call.jobAccepted", List(200) { index -> micros { app.call("alpha", "job.start", key = "perf-$index") } })
        TestGuest().use { guest ->
            repeat(200) { guest.call("alpha", "echo") }
            record("call.warmGuestProtocol", List(2_000) { micros { guest.call("alpha", "echo") } }) { put("transport", "socket pair on the device") }
        }
    }

    private fun concurrency(app: TestApp) {
        for (threads in listOf(1, 4, 8, 16, 32)) {
            val pool = Executors.newFixedThreadPool(threads)
            val samples = LinkedBlockingQueue<Long>()
            val refused = AtomicInteger()
            val total = micros {
                val done = CountDownLatch(threads)
                repeat(threads) {
                    pool.execute {
                        repeat(200) { samples += micros { if (app.call("alpha", "echo").error != null) refused.incrementAndGet() } }
                        done.countDown()
                    }
                }
                done.await()
            }
            pool.shutdown()
            record("concurrency.$threads", samples.toList()) {
                put("perSecond", samples.size * 1_000_000L / total)
                put("refused", refused.get())
            }
        }
        // All call slots of the connection are taken.
        val running = List(app.welcome.maxInFlight) { app.start("beta", "work", """{"millis":60000}""", timeout = 60_000) }
        eventually("dispatched") { Device.dumpRuntime().contains("calls=${running.size}") }
        record("overload.refusal", List(200) { micros { app.call("alpha", "echo") } })
        record("overload.cancelToFinalAnswer", running.take(8).map { call -> micros { app.cancel(call); call.await() } })
        running.drop(8).forEach { app.cancel(it) }
        running.forEach { it.await() }
    }

    /** The same work as one capability and as single steps. */
    private fun composition(app: TestApp) {
        record("composition.oneCallWith20Steps", List(50) { micros { assertOk(app.call("alpha", "work", """{"steps":20}""")) } }) { put("calls", 1) }
        record("composition.20Calls", List(50) { micros { repeat(20) { assertOk(app.call("alpha", "work")) } } }) { put("calls", 20) }
    }

    private class Latency(private val delayMillis: Long = 0) : SubscriptionListener {
        val samples = LinkedBlockingQueue<Long>()
        val closed = LinkedBlockingQueue<String>()

        override fun onEvent(sequence: Long, event: JsonObject) {
            // Both processes read the same monotonic clock.
            val sent = event.getValue("payload").jsonObject.getValue("data").jsonObject.text("sentNanos").toLong()
            samples += (System.nanoTime() - sent) / 1_000
            if (delayMillis > 0) Thread.sleep(delayMillis)
        }

        override fun onClosed(reason: String) {
            closed += reason
        }
    }

    private fun events(app: TestApp) {
        val steady = Latency()
        app.sdk.listen(app.call("alpha", "watch", """{"count":1000,"intervalMillis":2}""").subscriptionRef!!, steady)
        assertEquals("COMPLETED", steady.closed.poll(60, TimeUnit.SECONDS))
        record("events.arrivalAt500PerSecond", steady.samples.toList())

        val cancelSamples = { List(50) { val call = app.start("alpha", "work", """{"millis":60000}""", timeout = 60_000); Thread.sleep(5); micros { app.cancel(call); call.await() } } }
        record("events.cancelWithoutLoad", cancelSamples())
        val slow = Latency(delayMillis = 50)
        app.sdk.listen(app.call("beta", "watch", """{"intervalMillis":0,"count":1000000}""").subscriptionRef!!, slow)
        record("events.cancelWhileASubscriberIsSlow", cancelSamples())
        assertEquals("SLOW_CONSUMER", slow.closed.poll(60, TimeUnit.SECONDS))
    }

    /** Whole files of 64 MiB. Guests ask for several parts at once, as runtime-mcp does. */
    private fun files(app: TestApp) {
        val size = 64 * 1024 * 1024
        val chunk = ContractLimits.MAX_FILE_CHUNK_BYTES
        val offsets = 0L until size step chunk.toLong()
        fun record(name: String, more: JsonObjectBuilder.() -> Unit = {}, transfer: () -> Unit) {
            val samples = List(10) { micros(transfer) }
            record("files.$name", samples) {
                put("mebibytesPerSecond", 64 * 1_000_000L / samples.sorted()[samples.size / 2])
                more()
            }
        }
        val input = """{"bytes":$size,"name":"large.bin"}"""
        val file = app.call("alpha", "file.get", input, timeout = 60_000).files.single()
        val buffer = ByteArray(chunk)
        record("openedByAnApp") { app.sdk.openFile(file).use { while (it.read(buffer) >= 0) Unit } }
        TestGuest().use { guest ->
            val remote = guest.call("alpha", "file.get", """{"name":"large.bin"}""", timeout = 60_000).files.single()
            val content = ByteArray(chunk)
            for (window in listOf(1, 4)) {
                fun transfer(offsets: Iterable<Long>, ask: (Long) -> CompletableFuture<*>) {
                    val parts = ArrayDeque<CompletableFuture<*>>()
                    for (offset in offsets) {
                        if (parts.size == window) parts.removeFirst().get(10, TimeUnit.SECONDS)
                        parts += ask(offset)
                    }
                    parts.forEach { it.get(10, TimeUnit.SECONDS) }
                }
                record("readByAGuest.$window", { put("partsAtOnce", window) }) {
                    transfer(offsets) { guest.startRead(remote.fileId, it) }
                }
                record("writtenByAGuest.$window", { put("partsAtOnce", window) }) {
                    val id = guest.write(content).result!!.text("fileId")
                    transfer(offsets.drop(1)) { guest.request("writeFile", """"fileId":"$id","offset":$it""", content = content).second.thenAccept(::assertOk) }
                    // The file only goes away with a call that takes it, and the space is limited.
                    guest.call("alpha", "nothing", extra = ""","files":[{"fileId":"$id","name":"a","size":$size}]""")
                }
            }
        }
    }

    private fun resources(app: TestApp) {
        TestGuest().use { guest ->
            record("resource.exclusiveCall", List(200) { micros { assertOk(guest.call("alpha", "session.act", session = "A")) } })
            val session = guest.call("alpha", "session.open", session = "A").sessionRef!!.text("id")
            record("resource.busyRefusal", List(200) { micros { guest.call("beta", "session.act", session = "B") } })
            assertOk(guest.call("alpha", "session.close", """{"id":"$session"}""", session = "A"))
            eventually("released") { guest.call("beta", "session.act", session = "B").summary() == "ok" }

            val received = { Device.control("raw", "raw.received").getStringArrayList("holds")!! }
            val handover = List(30) { index ->
                val (_, answer) = guest.start("raw", "act", session = "A")
                eventually("dispatched") { received().size == index + 1 }
                Device.control("raw", "raw.complete", "$index", Bundle().apply { putString("hold", "active") })
                assertOk(answer.get(10, TimeUnit.SECONDS))
                val hold = received()[index]
                micros {
                    Device.control("raw", "raw.release", hold)
                    while (guest.call("beta", "session.act", session = "B").error != null) Unit
                }
            }
            record("resource.releaseToNextHolder", handover) { put("includes", "the test's own provider call") }
        }
        // Read before the Runtime is restarted, which resets its counters.
        report["runtimeTimings"] = buildJsonObject {
            put("unit", "count, mean us, max us")
            for (name in listOf("bind_wait", "dispatch_wait", "call_service", "call_total", "hold_record_write", "catalog_refresh_package", "catalog_refresh_all")) {
                put(name, runtimeTiming(name))
            }
        }
        val recovery = List(8) {
            val session = TestGuest().use { it.call("alpha", "session.open", session = "A").sessionRef!!.text("id") }
            Device.shell("am force-stop $RUNTIME")
            var elapsed = 0L
            TestGuest().use { guest ->
                elapsed = micros { while (guest.call("beta", "session.act", session = "B").error?.code != "RESOURCE_BUSY") Unit }
                assertOk(guest.call("alpha", "session.close", """{"id":"$session"}""", session = "A"))
                eventually("released") { guest.call("beta", "session.act", session = "B").error == null }
            }
            elapsed
        }
        record("resource.restartToConfirmedHold", recovery)
        app.sdk.whenConnected().get(20, TimeUnit.SECONDS)
    }
}
