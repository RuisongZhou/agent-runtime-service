package com.kylinos.ai.capability.devicetests

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.kylinos.ai.capability.api.IGuestChannels
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.toUtf8
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Design §16 on a device with the Android Virtualization Framework. Starts a Microdroid machine that
 * runs the Guest Bridge and connects it to the Runtime over the vsock AVF provides.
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
        // Without root, SELinux shows the name of the file but not the file.
        if ("crosvm" !in Device.shell("ls /apex/com.android.virt/bin").lines()) add("no crosvm in the com.android.virt APEX")
        if (Device.shell("ls /dev/kvm") != "/dev/kvm") add("no /dev/kvm, so no hardware virtualization for guests")
        if (runCatching { Class.forName("android.system.virtualmachine.VirtualMachineManager") }.isFailure) add("no android.system.virtualmachine API")
        if (!File(context.applicationInfo.nativeLibraryDir, "libavf_payload.so").exists() && !hasPackagedPayload()) add("the test APK was built without the payload")
    }

    private fun hasPackagedPayload() =
        java.util.zip.ZipFile(context.applicationInfo.sourceDir).use { it.getEntry("lib/arm64-v8a/libavf_payload.so") != null }

    /** Not required by AVF, whose connections arrive as open descriptors. Decides who may listen on a vsock. */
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

        val channels = guestChannels()
        val machine = Machine(context)
        try {
            machine.start()
            attach(channels, machine.connect(BRIDGE_PORT))
            Harness(machine.connect(HARNESS_PORT)).use { harness ->
                val echo = harness.call("echo", """{"text":"你好"}""")
                assertOk(echo)
                assertEquals("guest:$GUEST", echo.field("callerId"))
                assertOk(harness.call("session.open", session = "A"))
                assertAnswer("error RESOURCE_BUSY not_started", harness.call("session.act", session = "B", service = "beta"))
                filesPassInBothDirections(harness)
            }

            // The Bridge accepts the next connection after losing one.
            attach(channels, machine.connect(BRIDGE_PORT))
            eventually("the Bridge is connected again") { Harness(machine.connect(HARNESS_PORT)).use { it.call("echo").summary() == "ok" } }

            observeDiagnostics { future ->
                val reader = future.get(5, TimeUnit.SECONDS)
                fun guests() = json(checkNotNull(reader.getSnapshot(1))).getValue("guests").jsonArray
                assertTrue(guests().any { it.jsonObject.text("id") == GUEST })
                machine.stop()
                eventually("the Runtime noticed that the machine stopped") { guests().isEmpty() }
            }
            TestGuest(GUEST).use {
                assertAnswer("error RESOURCE_BUSY not_started", it.call("beta", "session.act", session = "B"))
                assertOk(it.call("alpha", "session.act", session = "A"))
            }
        } finally {
            machine.delete()
        }
    }

    /**
     * SELinux lets another app use a vsock only when both have the same level, which ordinary apps never have.
     * The app that runs the machine then has to pass the bytes on.
     */
    private fun attach(channels: IGuestChannels, machine: ParcelFileDescriptor) {
        try {
            channels.attach(GUEST, machine)
            machine.close()
            Log.i("AvfTest", "the Runtime uses the vsock itself")
        } catch (e: DeadObjectException) {
            Log.i("AvfTest", "the Runtime may not use the vsock ($e), so this app passes the bytes on")
            val (own, runtimes) = ParcelFileDescriptor.createReliableSocketPair()
            runtimes.use { channels.attach(GUEST, it) }
            val incoming = thread { pass(machine, own) }
            thread {
                pass(own, machine)
                incoming.join()
                machine.close()
                own.close()
            }
        }
    }

    private fun pass(from: ParcelFileDescriptor, to: ParcelFileDescriptor) {
        val buffer = ByteArray(ContractLimits.MAX_FILE_CHUNK_BYTES)
        try {
            val input = FileInputStream(from.fileDescriptor)
            val output = FileOutputStream(to.fileDescriptor)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        } catch (_: IOException) {
            // Either side is gone, which ends both.
        }
        // Wakes the other direction.
        for (side in listOf(from, to)) runCatching { Os.shutdown(side.fileDescriptor, OsConstants.SHUT_RDWR) }
    }

    private fun filesPassInBothDirections(harness: Harness) {
        val chunk = ContractLimits.MAX_FILE_CHUNK_BYTES
        for ((size, rounds) in listOf(0 to 1, 1 to 1, chunk to 1, chunk + 1 to 1, 64 * 1024 * 1024 to 10)) {
            val report = harness.transfer(size, rounds)
            val got = checkNotNull(report["got"]) { "$size bytes: $report" }.jsonArray.map { it.jsonPrimitive.content }
            assertEquals("$size bytes", List(rounds) { report.text("given") }, got)
            Log.i("AvfTest", "$size bytes: received in ${report["receivedMillis"]} ms, sent in ${report["sentMillis"]} ms")
        }
    }

    private fun guestChannels(): IGuestChannels {
        val channels = CompletableFuture<IGuestChannels>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                channels.complete(IGuestChannels.Stub.asInterface(service))
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        context.bindService(Intent(ContractNames.ACTION_GUEST_CHANNELS).setPackage(RUNTIME), connection, Context.BIND_AUTO_CREATE)
        return channels.get(10, TimeUnit.SECONDS)
    }

    /** Sends calls to the stand-in for the Harness inside the machine. */
    private class Harness(channel: ParcelFileDescriptor) : AutoCloseable {
        private val output = ParcelFileDescriptor.AutoCloseOutputStream(channel)
        private val frames = FrameReader(ParcelFileDescriptor.AutoCloseInputStream(channel.dup()))

        fun call(capability: String, data: String = "{}", session: String? = null, service: String = "alpha"): RuntimeResponse {
            val context = session?.let { ""","session":"$it"""" }.orEmpty()
            val command = """{"service":"fixture.$service","capability":"$capability","data":$data$context}"""
            return EnvelopeCodec.decodeResponse(send("call", command).toUtf8())
        }

        /** Lets the machine get a file and hand it back, [rounds] times. */
        fun transfer(bytes: Int, rounds: Int) = send("transfer", """{"service":"fixture.alpha","bytes":$bytes,"rounds":$rounds}""")

        private fun send(type: String, command: String): JsonObject {
            Frames.write(output, type, BoundedJson.parseObject(command.toByteArray()))
            return checkNotNull(frames.next()) { "the machine closed the connection" }.body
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
        const val GUEST = "avf-test"
        const val BRIDGE_PORT = 7100L
        const val HARNESS_PORT = 7200L
    }
}
