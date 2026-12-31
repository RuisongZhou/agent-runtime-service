package com.kylinos.ai.capability.devicetests

import android.os.Bundle
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.client.CallContext
import com.kylinos.ai.capability.client.CallFile
import com.kylinos.ai.capability.client.PendingCall
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.Welcome
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.rules.ExternalResource

const val RUNTIME = "com.kylinos.ai.capability"

/** Everything done to the device from outside the apps, with shell privileges. */
object Device {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    val context get() = instrumentation.targetContext

    fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

    /** [flavor] is one of the fixture APKs pushed by the test script. */
    fun install(flavor: String) {
        val output = shell("pm install -r -d /data/local/tmp/ars/$flavor.apk")
        check(output.endsWith("Success")) { "installing $flavor failed: $output" }
    }

    fun uninstall(id: String) = shell("pm uninstall com.example.fixture.$id")

    fun pid(packageName: String): Int? = shell("pidof $packageName").substringBefore(' ').toIntOrNull()
    fun fixturePid(id: String): Int? = pid("com.example.fixture.$id")

    /** Talks to a fixture directly. This starts its process when it is not running. */
    fun control(id: String, method: String, arg: String? = null, extras: Bundle? = null): Bundle =
        provider("com.example.fixture.$id.control", method, arg, extras)

    /** The client inside the app with another signature. */
    fun client(method: String, arg: String? = null): Bundle = provider("com.example.fixture.untrusted.client", method, arg, null)

    /** Unstable, because the platform kills clients of a stable provider together with its process. */
    private fun provider(authority: String, method: String, arg: String?, extras: Bundle?): Bundle =
        checkNotNull(context.contentResolver.acquireUnstableContentProviderClient(authority)) { "$authority is not available" }
            .use { it.call(method, arg, extras)!! }

    fun invocations(id: String): Int = control(id, "stats").getInt("invocations")

    /** The provider call dies with the process, which is the purpose. */
    fun crash(id: String) {
        val before = fixturePid(id)
        try {
            control(id, "crash")
        } catch (e: DeadObjectException) {
            // The call itself never returns.
        }
        eventually("the process of $id ends") { fixturePid(id) != before }
    }

    fun forgetRevoked(id: String) {
        provider("com.kylinos.ai.capability.testcontrol", "forgetRevoked", id, null)
    }

    fun losePackageEvents(count: Int) {
        provider("com.kylinos.ai.capability.testcontrol", "losePackageEvents", count.toString(), null)
    }

    fun dumpRuntime(): String = shell("dumpsys activity service $RUNTIME/.android.RuntimeService")

    /** The binding as the Runtime sees it: unbound, binding or bound. */
    fun bindingState(id: String): String =
        dumpRuntime().lines().single { it.trim().startsWith("fixture.$id ") }.substringAfterLast(' ')

    /** Takes effect when the Runtime starts the next time. 0 stands for its default. */
    fun setIdleMillis(millis: Long) { shell("setprop debug.capability.idle_millis $millis") }

    /** Open descriptors of the Runtime. */
    fun descriptors(): Int = shell("run-as $RUNTIME ls /proc/${pid(RUNTIME)}/fd").lines().size

    fun holdRecord(): String = shell("run-as $RUNTIME cat files/holds.json")

    val fixtures = listOf("alpha", "beta", "raw", "duplicate", "broken", "futureSpi", "untrusted", "exposed", "liar")
}

fun eventually(what: String, millis: Long = 10_000, condition: () -> Boolean) {
    val end = System.nanoTime() + millis * 1_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "timed out waiting until $what" }
        Thread.sleep(20)
    }
}

fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

/** Starts every test with a fresh Runtime and only the named fixtures installed. */
class CleanDevice(private vararg val flavors: String) : ExternalResource() {
    override fun before() = prepare(*flavors)

    companion object {
        fun prepare(vararg flavors: String) {
            Device.fixtures.forEach(Device::uninstall)
            // Also removes the hold record, so holds of an earlier test cannot block this one.
            Device.shell("pm clear $RUNTIME")
            // A missing record makes the Runtime ask every Service that declares the resource. Without
            // any Service it writes an empty one, and the tests start from the normal state.
            TestApp("prepare").close()
            flavors.forEach(Device::install)
        }
    }
}

/** Blocking view of the client SDK for tests. */
class TestApp(name: String = "device-test") : AutoCloseable {
    val revisions = LinkedBlockingQueue<String>()
    val connections = LinkedBlockingQueue<Welcome>()

    val sdk = RuntimeClient(Device.context, name, object : RuntimeClient.Listener {
        override fun onConnected(welcome: Welcome) {
            connections += welcome
        }

        override fun onCatalogChanged(revision: String) {
            revisions += revision
        }
    })
    val welcome: Welcome = sdk.whenConnected().get(15, TimeUnit.SECONDS)

    fun services(refresh: Boolean = false): Map<String, JsonObject> =
        sdk.discover(refresh = refresh).await().result!!.getValue("services").jsonArray.map { it.jsonObject }.associateBy { it.text("serviceId") }

    fun start(
        service: String, capability: String, input: String = "{}", session: String? = null, timeout: Long = 10_000,
        key: String? = null, version: String = "1.0", files: List<CallFile> = emptyList(), onProgress: ((JsonObject) -> Unit)? = null,
    ): PendingCall = sdk.call("fixture.$service", capability, version, json(input), CallContext(session), Duration.ofMillis(timeout), key, onProgress, files)

    fun call(
        service: String, capability: String, input: String = "{}", session: String? = null, timeout: Long = 10_000,
        key: String? = null, version: String = "1.0", files: List<CallFile> = emptyList(),
    ): RuntimeResponse = start(service, capability, input, session, timeout, key, version, files).await()

    fun cancel(call: PendingCall, session: String? = null): Boolean =
        sdk.cancel(call.requestId, CallContext(session)).await().result!!.getValue("cancelAccepted").jsonPrimitive.content.toBoolean()

    override fun close() = sdk.close()
}

fun PendingCall.await(): RuntimeResponse = result.get(70, TimeUnit.SECONDS)
fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
val RuntimeResponse.data: JsonElement? get() = result?.get("data")
fun RuntimeResponse.field(key: String): String = data!!.jsonObject.text(key)
fun RuntimeResponse.summary(): String = listOfNotNull(status.wire, error?.code, error?.execution?.wire).joinToString(" ")

/** Issues of the fixtures alone. Other apps on the device can have some of their own. */
fun JsonElement.fixtureIssues(packageKey: String): List<JsonObject> =
    jsonArray.map { it.jsonObject }.filter { it.text(packageKey).startsWith("com.example.fixture.") }

fun assertOk(response: RuntimeResponse) = assertEquals("ok", response.summary())
fun assertAnswer(expected: String, response: RuntimeResponse) = assertEquals(response.error?.message, expected, response.summary())
fun RuntimeResponse.jobId(): String {
    assertEquals(CallStatus.ACCEPTED, status)
    return jobRef!!.text("jobId")
}
