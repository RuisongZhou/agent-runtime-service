package com.kylinos.ai.capability.devicetests

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.toUtf8
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Design §16 on a device with the Android Virtualization Framework. Starts a Microdroid machine that
 * runs the Guest Bridge, which dials the host over vsock. An app may not listen there, so `host-gateway`
 * stands in for the component that hosts machines. It has to run as root before the test, see CONTRIBUTING.md.
 *
 * Skipped with the missing conditions when the device cannot run virtual machines. The AVF classes are
 * system API, so they are used by reflection.
 */
class AvfTest {
    @get:Rule
    val device = CleanDevice("alpha", "beta")

    private val context get() = Device.context

    /** What the device offers, in the order in which a machine needs it. */
    private fun missingConditions(): List<String> = buildList {
        if (!context.packageManager.hasSystemFeature("android.software.virtualization_framework")) add("no feature android.software.virtualization_framework")
        if (Device.shell("ls /apex/com.android.virt/bin/crosvm") != "/apex/com.android.virt/bin/crosvm") add("no crosvm in the com.android.virt APEX")
        if (Device.shell("ls /dev/kvm") != "/dev/kvm") add("no /dev/kvm, so no hardware virtualization for guests")
        if (runCatching { Class.forName("android.system.virtualmachine.VirtualMachineManager") }.isFailure) add("no android.system.virtualmachine API")
        if (!File(context.applicationInfo.nativeLibraryDir, "libavf_payload.so").exists() && !hasPackagedPayload()) add("the test APK was built without the payload")
        if (Device.shell("pidof host-gateway").isEmpty()) add("no host-gateway for the Bridge to connect to")
    }

    private fun hasPackagedPayload() =
        java.util.zip.ZipFile(context.applicationInfo.sourceDir).use { it.getEntry("lib/arm64-v8a/libavf_payload.so") != null }

    /** Not required here. Tells whether an app could listen for machines itself. */
    private fun vsockFromAnApp(): String = try {
        Os.close(Os.socket(OsConstants.AF_VSOCK, OsConstants.SOCK_STREAM, 0))
        "an app may create vsock sockets"
    } catch (e: ErrnoException) {
        "an app may not create vsock sockets (${OsConstants.errnoName(e.errno)})"
    }

    @Test
    fun s16_guestBridgeInAnAvfMachine() {
        val missing = missingConditions()
        assumeTrue("AVF is not usable here: ${missing.joinToString("; ")}. Also: ${vsockFromAnApp()}", missing.isEmpty())
        assumeTrue(
            "MANAGE_VIRTUAL_MACHINE was not granted before instrumentation",
            context.checkSelfPermission("android.permission.MANAGE_VIRTUAL_MACHINE") == PackageManager.PERMISSION_GRANTED,
        )

        val machine = Machine(context)
        try {
            machine.start()
            val guest = Harness(machine.connect(HARNESS_PORT)).use { harness ->
                val echo = harness.call("echo", """{"text":"你好"}""")
                assertOk(echo)
                assertOk(harness.call("session.open", session = "A"))
                assertAnswer("error RESOURCE_BUSY not_started", harness.call("session.act", session = "B", service = "beta"))
                echo.field("callerId").removePrefix("guest:")
            }
            // The context ID the kernel of the host reported, not a name the machine chose.
            assertTrue(guest, guest.matches(Regex("cid-\\d+")))

            // The Runtime keeps two streams per guest. These two push out the stream of the machine, and
            // only a Bridge that dials again by itself can push out the first of them.
            TestGuest(guest).use { first ->
                TestGuest(guest).use { first.notice("ended", seconds = 30) }
            }
            eventually("calls pass over the new connection") { Harness(machine.connect(HARNESS_PORT)).use { it.call("echo").summary() == "ok" } }

            observeDiagnostics { future ->
                val reader = future.get(5, TimeUnit.SECONDS)
                fun guests() = json(checkNotNull(reader.getSnapshot(1))).getValue("guests").jsonArray
                assertTrue(guests().any { it.jsonObject.text("id") == guest })
                machine.stop()
                eventually("the Runtime noticed that the machine stopped") { guests().isEmpty() }
            }
            TestGuest(guest).use {
                assertAnswer("error RESOURCE_BUSY not_started", it.call("beta", "session.act", session = "B"))
                assertOk(it.call("alpha", "session.act", session = "A"))
            }
        } finally {
            machine.delete()
        }
    }

    /** Sends calls to the stand-in for the Harness inside the machine. */
    private class Harness(channel: ParcelFileDescriptor) : AutoCloseable {
        private val output = ParcelFileDescriptor.AutoCloseOutputStream(channel)
        private val frames = FrameReader(ParcelFileDescriptor.AutoCloseInputStream(channel.dup()))

        fun call(capability: String, data: String = "{}", session: String? = null, service: String = "alpha"): RuntimeResponse {
            val context = session?.let { ""","session":"$it"""" }.orEmpty()
            val command = """{"service":"fixture.$service","capability":"$capability","data":$data$context}"""
            Frames.write(output, "call", BoundedJson.parseObject(command.toByteArray()))
            return EnvelopeCodec.decodeResponse(checkNotNull(frames.next()) { "the machine closed the connection" }.body.toUtf8())
        }

        override fun close() = output.close()
    }

    /** android.system.virtualmachine.VirtualMachine by reflection. */
    private class Machine(private val context: Context) {
        private val managerClass = Class.forName("$API.VirtualMachineManager")
        private val machineClass = Class.forName("$API.VirtualMachine")
        private val manager = checkNotNull(context.getSystemService(managerClass)) { "no VirtualMachineManager" }
        private val ready = CompletableFuture<Unit>()
        private val machine: Any

        init {
            val capabilities = invoke(managerClass, manager, "getCapabilities") as Int
            val builderClass = Class.forName("$API.VirtualMachineConfig\$Builder")
            val builder = builderClass.getConstructor(Context::class.java).newInstance(context)
            // Bit 2 is CAPABILITY_NON_PROTECTED_VM. Devices with protected machines only need the other mode.
            invoke(builderClass, builder, "setProtectedVm", capabilities and 2 == 0)
            invoke(builderClass, builder, "setPayloadBinaryName", "libavf_payload.so")
            invoke(builderClass, builder, "setMemoryBytes", 256L * 1024 * 1024)
            invoke(builderClass, builder, "setDebugLevel", 1)
            val config = invoke(builderClass, builder, "build")!!
            invoke(managerClass, manager, "delete", NAME, optional = true)
            machine = invoke(managerClass, manager, "getOrCreate", NAME, config)!!
        }

        fun start() {
            val callbackClass = Class.forName("$API.VirtualMachineCallback")
            val callback = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, arguments ->
                when (method.name) {
                    "onPayloadReady" -> ready.complete(Unit)
                    "onError", "onStopped", "onPayloadFinished" ->
                        ready.completeExceptionally(IllegalStateException("${method.name}: ${arguments.orEmpty().drop(1)}"))
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxy)
                    "equals" -> return@newProxyInstance proxy === arguments!![0]
                    "toString" -> return@newProxyInstance "callback"
                }
                null
            }
            invoke(machineClass, machine, "setCallback", context.mainExecutor, callback)
            invoke(machineClass, machine, "run")
            ready.get(120, TimeUnit.SECONDS)
        }

        fun connect(port: Long) = invoke(machineClass, machine, "connectVsock", port) as ParcelFileDescriptor

        fun stop() {
            invoke(machineClass, machine, "stop")
        }

        fun delete() {
            invoke(machineClass, machine, "stop", optional = true)
            invoke(managerClass, manager, "delete", NAME, optional = true)
        }

        private fun invoke(type: Class<*>, target: Any, name: String, vararg arguments: Any, optional: Boolean = false): Any? {
            val method = type.methods.first { it.name == name && it.parameterCount == arguments.size }
            return try {
                method.invoke(target, *arguments)
            } catch (e: InvocationTargetException) {
                if (optional) null else throw e.targetException
            }
        }
    }

    private companion object {
        const val API = "android.system.virtualmachine"
        const val NAME = "agent-runtime-test"
        const val HARNESS_PORT = 7200L
    }
}
