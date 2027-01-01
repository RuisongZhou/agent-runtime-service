package com.example.fixture

import android.os.Environment
import android.os.Process
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.service.CapabilityCall
import com.kylinos.ai.capability.service.CapabilityService
import com.kylinos.ai.capability.service.HoldLease
import com.kylinos.ai.capability.service.HoldReleasedException
import com.kylinos.ai.capability.spi.ServiceDescriptor
import com.kylinos.ai.capability.spi.SessionRef
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Covers every interaction mode of the design with operations that mean nothing. */
open class FixtureService : CapabilityService() {
    private val jobs by lazy { JobStore.of(this) }

    override fun onCreate() {
        super.onCreate()
        recoverActivityHold()
    }

    override fun currentHealth(): HealthStatus = FixtureControl.health

    override fun onInvoke(call: CapabilityCall) {
        FixtureControl.invocations.incrementAndGet()
        val input = call.payload.jsonObject
        when (call.capability.id) {
            "echo" -> call.complete(describe(call) { put("input", input) })
            "work" -> work(call, input)
            "size" -> call.complete(buildJsonObject { put("text", "x".repeat(input.long("bytes", 0).toInt())) })
            "fail" -> call.fail("FIXTURE_FAILED", "as requested", wireValueOrNull<Execution>(input.string("execution")))
            "record.put" -> call.complete(buildJsonObject { put("recordId", jobs.putRecord(scope(call), call.idempotencyKey!!, input.string("text")!!)) })
            "record.count" -> call.complete(buildJsonObject { put("count", jobs.countRecords(call.callerId)) })
            "batch" -> batch(call, input)
            "session.open" -> openSession(call)
            "session.act" -> act(call, input)
            "session.close" -> closeSession(call, input)
            "job.start" -> startJob(call, input)
            "job.get" -> getJob(call, input)
            "job.ui" -> startUiJob(call, input)
            "screen.show" -> showScreen(call)
            "watch" -> watch(call, input)
            "unwatch" -> {
                closeStream(input.string("subscriptionId")!!, "UNSUBSCRIBED")
                call.complete()
            }
            "file.get" -> getFile(call, input)
            "file.put" -> call.complete(buildJsonObject {
                for (parameter in listOf("doc", "more")) put(parameter, buildJsonArray {
                    for (file in call.files(parameter)) add(buildJsonObject {
                        put("name", file.name)
                        put("mimeType", file.mimeType)
                        put("size", file.size)
                        put("sha256", file.inputStream().use(::digest))
                    })
                })
            })
            "reverse" -> call.complete(buildJsonObject { put("text", input.string("text")!!.reversed()) })
            else -> error("undeclared capability ${call.capability.id}")
        }
    }

    private fun describe(call: CapabilityCall, more: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("callerId", call.callerId)
        put("sessionId", call.sessionId)
        put("projectId", call.projectId)
        put("pid", Process.myPid())
        put("serviceVersion", declaration.serviceVersion)
        call.lease?.let { put("holdId", it.holdId) }
        more()
    }

    private fun scope(call: CapabilityCall) = "${call.callerId}/${call.projectId.orEmpty()}/${call.capability.id}"

    /** Waits in steps, so that cancellation has a visible effect. */
    private fun work(call: CapabilityCall, input: JsonObject) {
        val steps = input.long("steps", 1)
        val cancelled = CountDownLatch(1)
        if (input.flag("ignoreCancel").not()) call.onCancel(cancelled::countDown)
        for (step in 1..steps) {
            if (cancelled.await(input.long("millis", 0), TimeUnit.MILLISECONDS)) {
                call.fail("CANCELLED", "stopped at step $step", if (step == 1L) Execution.NOT_STARTED else Execution.PARTIAL)
                return
            }
            if (input.flag("progress")) call.progress(buildJsonObject { put("step", step) })
        }
        call.complete(describe(call) { put("steps", steps) })
    }

    /** Creates a file of the given size, or returns the one with this name as it is now. */
    private fun getFile(call: CapabilityCall, input: JsonObject) {
        val name = input.string("name") ?: "file.bin"
        val bytes = (input["bytes"] as? JsonPrimitive)?.longOrNull?.let { size -> ByteArray(size.toInt()) { (it * 31L % 251).toByte() } }
        if (input.flag("memory")) {
            call.attach(name, bytes!!, "application/octet-stream")
            return call.complete(buildJsonObject { put("sha256", digest(bytes.inputStream())) })
        }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = File(if (input.flag("public")) downloads else filesDir, name)
        bytes?.let(file::writeBytes)
        call.attach(file, writable = input.flag("writable"))
        call.complete(buildJsonObject { put("sha256", file.inputStream().use(::digest)) })
    }

    /** Items named "bad" fail. The result always lists every item. */
    private fun batch(call: CapabilityCall, input: JsonObject) {
        val items = (input["items"] as JsonArray).map { (it as JsonPrimitive).content }
        val result = buildJsonObject {
            put("items", buildJsonArray {
                items.forEach { item -> add(buildJsonObject { put("id", item); put("status", if (item == "bad") "error" else "ok") }) }
            })
        }
        val failed = items.count { it == "bad" }
        when (failed) {
            0 -> call.complete(result)
            items.size -> call.fail("BATCH_FAILED", "no item succeeded", Execution.NOT_STARTED, result)
            else -> call.fail("BATCH_FAILED", "$failed of ${items.size} items failed", Execution.PARTIAL, result)
        }
    }

    private fun openSession(call: CapabilityCall) {
        val id = "session-${UUID.randomUUID()}"
        SESSIONS[id] = call.lease!!
        call.complete(describe(call), session = SessionRef().also { it.id = id; it.closeCapability = "session.close" }, hold = HoldState.RESERVED)
    }

    private fun act(call: CapabilityCall, input: JsonObject) {
        val lease = call.lease!!
        if (FixtureControl.busy) return call.fail("SERVICE_BUSY", "the fixture is busy", Execution.NOT_STARTED)
        val millis = input.long("millis", 0)
        lease.use { ACTIONS.add(lease.sessionId) }
        if (millis > 0) Thread.sleep(millis)
        val hold = wireValueOrNull<HoldState>(input.string("hold")) ?: HoldState.RELEASED
        call.complete(describe(call), hold = hold)
    }

    private fun closeSession(call: CapabilityCall, input: JsonObject) {
        // The answer goes first on purpose: only the notification may free the resource.
        val id = input.string("id")!!
        val lease = SESSIONS.remove(id)?.takeIf { it.callerId == call.callerId }
        call.complete()
        Thread.sleep(input.long("releaseAfterMillis", 0))
        if (lease == null) return
        lease.release()
        finishSession(id)
    }

    /** The job and its key are committed together before anything is reported. */
    private fun startJob(call: CapabilityCall, input: JsonObject) {
        val arguments = sha256(BoundedJson.canonical(input))
        val millis = input.long("millis", 0)
        when (val started = jobs.start(scope(call), call.idempotencyKey!!, arguments, call.callerId, millis)) {
            is JobStore.Started.Conflict -> call.fail("IDEMPOTENCY_CONFLICT", "the key was used with other arguments", Execution.NOT_STARTED)
            is JobStore.Started.Job -> {
                // Simulates a receipt that never arrives.
                if (input.flag("loseReceipt") && started.created) Process.killProcess(Process.myPid())
                call.accept(started.id, "job.get")
                // Its state follows from the clock. A real job would report this where it ends.
                if (started.created) thread(name = started.id) { Thread.sleep(millis); finishJob(started.id) }
            }
        }
    }

    private fun getJob(call: CapabilityCall, input: JsonObject) {
        val state = jobs.state(input.string("jobId")!!, call.callerId)
        if (state == null) call.fail("JOB_NOT_FOUND", execution = Execution.NOT_STARTED)
        else call.complete(buildJsonObject { put("jobId", input.string("jobId")); put("state", state) })
    }

    override fun onCancelJob(callerId: String, sessionId: String?, projectId: String?, jobId: String): Boolean {
        UI_JOBS[jobId]?.let { lease ->
            if (lease.callerId != callerId) return false
            lease.release()
            return true
        }
        return jobs.cancel(jobId, callerId).also { if (it) finishJob(jobId) }
    }

    /** Uses the resource step by step until it is finished, cancelled or fenced off. */
    private fun startUiJob(call: CapabilityCall, input: JsonObject) {
        val id = "ui-${UUID.randomUUID()}"
        val lease = call.lease!!
        val steps = input.long("steps", 10)
        val millis = input.long("millis", 20)
        UI_JOBS[id] = lease
        thread(name = id) {
            try {
                repeat(steps.toInt()) {
                    FixtureControl.waitWhilePaused()
                    lease.use { ACTIONS.add(lease.sessionId) }
                    Thread.sleep(millis)
                }
            } catch (e: HoldReleasedException) {
                FixtureControl.fenced.incrementAndGet()
            } finally {
                UI_JOBS.remove(id)
                lease.release()
                finishJob(id)
            }
        }
        call.accept(id, "job.get", hold = HoldState.ACTIVE)
    }

    private fun showScreen(call: CapabilityCall) {
        ActivityHold.write(this, call.lease!!)
        watchActivity(call.lease!!)
        call.accept("screen", "job.get", describe(call), hold = HoldState.ACTIVE)
    }

    /** After a crash the screen may still be open, so its hold is taken over instead of forgotten. */
    private fun recoverActivityHold() {
        val stored = ActivityHold.read(this) ?: return
        if (holds.find(stored.holdId) == null) watchActivity(holds.restore(stored.holdId, stored.resourceId, stored.callerId, stored.sessionId))
    }

    private fun watchActivity(lease: HoldLease) {
        thread(name = "screen-watch") {
            while (ActivityHold.read(this) != null) Thread.sleep(50)
            lease.release()
            finishJob("screen")
        }
    }

    private fun watch(call: CapabilityCall, input: JsonObject) {
        val stream = openStream(call, "watch-${UUID.randomUUID()}")
        val stopped = CountDownLatch(1)
        stream.onEnded = { FixtureControl.lastStreamEnd = it; stopped.countDown() }
        call.complete(subscription = reference(stream, "unwatch"))
        val count = input.long("count", Long.MAX_VALUE)
        val filler = "x".repeat(input.long("bytes", 0).toInt())
        thread(name = stream.subscriptionId) {
            var number = 0L
            while (number < count && !stopped.await(input.long("intervalMillis", 10), TimeUnit.MILLISECONDS)) {
                stream.publish(buildJsonObject { put("number", ++number); put("sentNanos", System.nanoTime()); put("filler", filler) })
            }
            if (number >= count) closeStream(stream.subscriptionId, "COMPLETED")
        }
    }

    companion object {
        private val SESSIONS = ConcurrentHashMap<String, HoldLease>()
        private val UI_JOBS = ConcurrentHashMap<String, HoldLease>()

        /** Every access to the exclusive resource, by the session that made it. */
        val ACTIONS: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

        private fun digest(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) digest.update(buffer, 0, input.read(buffer).takeIf { it >= 0 } ?: break)
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun JsonObject.long(key: String, default: Long) = (this[key] as? JsonPrimitive)?.longOrNull ?: default
        private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    }
}

/** Reports a different contract than its APK declares. */
class LiarService : FixtureService() {
    override fun liveDescriptor(): ServiceDescriptor = super.liveDescriptor().also { it.serviceId = "fixture.someone" }
}
