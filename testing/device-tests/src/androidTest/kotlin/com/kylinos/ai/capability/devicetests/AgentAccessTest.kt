package com.kylinos.ai.capability.devicetests

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.kylinos.ai.capability.api.IAgentAccess
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.sha256
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test

internal fun manage(block: (IAgentAccess) -> Unit) {
    val remote = CompletableFuture<IAgentAccess>()
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote.complete(IAgentAccess.Stub.asInterface(service))
        }

        override fun onServiceDisconnected(name: ComponentName) = Unit
    }
    val intent = Intent().setClassName(RUNTIME, ContractNames.AGENT_ACCESS_COMPONENT)
    try {
        Device.context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        block(remote.get(10, TimeUnit.SECONDS))
    } finally {
        Device.context.unbindService(connection)
    }
}

internal fun IAgentAccess.revision() = json(snapshot).text("serviceRevision")

/** An agent in an ordinary app: this test app has the platform signature, but the socket only sees its UID. */
class AgentAccessTest {
    private class Agent : AutoCloseable {
        private val socket = LocalSocket().apply {
            connect(LocalSocketAddress("com.kylinos.ai.capability.guest", LocalSocketAddress.Namespace.ABSTRACT))
            soTimeout = 10_000
        }
        private val frames = FrameReader(socket.inputStream.buffered())

        /** The part of a file that came with the last frame. */
        var part: ByteArray? = null
            private set

        fun send(type: String, body: String, part: ByteArray? = null) =
            Frames.write(socket.outputStream, type, BoundedJson.parseObject(body.toByteArray()), part)

        fun present(secret: String): JsonObject {
            send(Frames.PAIR, """{"secret":"$secret","name":"device test"}""")
            return expect(Frames.PAIR_RESULT)
        }

        fun hello() = apply {
            send(Frames.HELLO, """{"protocolVersions":["1"],"encodings":["protobuf"],"client":"device test"}""")
            expect(Frames.WELCOME)
        }

        fun expect(type: String): JsonObject {
            while (true) checkNotNull(frames.next()) { "the stream ended before $type" }.let {
                part = it.part?.toByteArray()
                // Content is kept as text in protobuf frames and has to be read again.
                if (it.type == type) return json(it.body.toString())
            }
        }

        fun request(type: String, fields: String, part: ByteArray? = null): JsonObject {
            send(type, """{"requestId":"${UUID.randomUUID()}","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(10)}",$fields}""", part)
            return expect(Frames.RESPONSE)
        }

        /** The start of a frame, one byte at a time, until the Runtime has enough of it. */
        fun trickle(stop: AtomicBoolean) {
            for (byte in byteArrayOf(0, 0, 0, 100) + ByteArray(100) { ' '.code.toByte() }) {
                if (stop.get()) return
                socket.outputStream.write(byte.toInt())
                Thread.sleep(100)
            }
        }

        fun ended(): Boolean = try {
            while (frames.next() != null) Unit
            true
        } catch (_: IOException) {
            true
        }

        override fun close() = socket.close()
    }

    private fun IAgentAccess.list(key: String) = json(snapshot).getValue(key).jsonArray.map { it.jsonObject }

    /** An enforcing system refuses the connection before the Runtime sees it, unless its policy allows this. */
    private fun assumeAppsMayConnect() = try {
        Agent().close()
    } catch (e: IOException) {
        assumeFalse("The SELinux policy of this device keeps apps away from the socket", e.message.orEmpty().contains("Permission denied"))
        throw e
    }

    /** Neither by itself nor with an interface that somebody passed on. */
    @Test
    fun anOrdinaryAppCannotReachTheManagement() {
        Device.install("untrusted")
        try {
            assertEquals(
                "it asks for the permission, but has another signature", PackageManager.PERMISSION_DENIED,
                Device.context.packageManager.checkPermission(ContractNames.PERMISSION_MANAGE_AGENTS, "com.example.fixture.untrusted"),
            )
            assertEquals("denied", Device.control("untrusted", "bindAgentAccess").getString("outcome"))
            manage { access ->
                assertEquals("this app may", "gone", access.revoke("agent:unknown"))
                val extras = Bundle().apply { putBinder("remote", access.asBinder()) }
                assertTrue(Device.control("untrusted", "readAgentAccess", "agent:unknown", extras).getBoolean("denied"))
            }
        } finally {
            Device.uninstall("untrusted")
        }
    }

    /** Streams that say nothing, or say it very slowly, only take places of their own app. */
    @Test
    fun slowStreamsDoNotHoldUpLocalCallers() {
        Device.install("alpha")
        TestApp().use { app ->
            assumeAppsMayConnect()
            assertTrue("fixture.alpha" in app.services(refresh = true))
            assertOk(app.call("alpha", "echo"))
            val stop = AtomicBoolean()
            val opened = AtomicInteger()
            val slow = List(8) { n ->
                thread {
                    while (!stop.get()) {
                        try {
                            Agent().use { agent ->
                                opened.incrementAndGet()
                                if (n % 2 == 0) agent.trickle(stop) else agent.ended()
                            }
                        } catch (_: IOException) {
                            // Refused, because the others already take the places of this app.
                        }
                        Thread.sleep(50)
                    }
                }
            }
            try {
                eventually("the places are taken") { opened.get() >= 8 }
                val millis = List(60) {
                    val start = System.nanoTime()
                    assertOk(app.call("alpha", "echo", timeout = 3_000))
                    assertTrue("fixture.alpha" in app.services())
                    Thread.sleep(100)
                    (System.nanoTime() - start) / 1_000_000 - 100
                }.sorted()
                Log.i("AgentAccessTest", "streams=${opened.get()} call and discovery: median ${millis[30]} ms, longest ${millis.last()} ms")
                assertTrue("the longest took ${millis.last()} ms", millis.last() < 1_000)
            } finally {
                stop.set(true)
                slow.forEach { it.join(15_000) }
            }
        }
    }

    @Test
    fun trustFollowsTheInstalledSignerAndRevocationAppliesToAllSecrets() {
        Device.install("alpha")
        Device.install("beta")
        TestApp().use { app ->
            assumeAppsMayConnect()
            assertTrue(app.services(refresh = true).keys.containsAll(listOf("fixture.alpha", "fixture.beta")))
            val name = Device.context.packageName
            val uid = Process.myUid()
            val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
            val signer = Device.context.packageManager.getPackageInfo(name, flags).signingInfo!!.apkContentsSigners.single()
            val fingerprint = sha256(signer.toByteArray())
            val selected = arrayOf("fixture.alpha")
            fun fresh() = UUID.randomUUID().toString().replace("-", "").repeat(2)
            manage { access ->
                fun trust(name: String, uid: Int, certificate: String, services: Array<String>) =
                    access.editAgent(access.revision(), "trust", name, "", uid, certificate, services)
                fun records() = access.list("agents") + access.list("revoked")
                check(records().none { it.text("uid") == uid.toString() || it["packageName"]?.toString() == "\"$name\"" })
                assertEquals("gone", trust(name, uid, "0".repeat(64), selected))
                assertEquals("gone", trust("example.other", uid, fingerprint, selected))
                assertEquals("gone", trust(name, Process.SHELL_UID, fingerprint, selected))
                assertEquals("invalid", trust(name, uid, fingerprint, emptyArray()))
                val first = fresh()
                assertEquals("pending", Agent().use { it.present(first) }.text("status"))
                assertEquals("done", trust(name, uid, fingerprint, selected))
                fun current() = records().single { it.text("uid") == uid.toString() }
                try {
                    val trusted = current()
                    val id = trusted.text("id")
                    assertEquals(name, trusted.text("packageName"))
                    assertEquals(fingerprint, trusted.text("certificate"))
                    assertTrue(access.list("requests").none { it.text("uid") == uid.toString() })
                    Agent().use { agent ->
                        assertEquals("allowed", agent.present(first).text("status"))
                        val services = agent.hello().request("discover", """"detail":"summary"""").getValue("result").jsonObject.getValue("services").jsonArray
                        assertEquals(listOf("fixture.alpha"), services.map { it.jsonObject.text("serviceId") })
                        fun echo(service: String) = agent.request(
                            "call", """"serviceId":"$service","capabilityId":"echo","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}""",
                        )
                        assertEquals("ok", echo("fixture.alpha").text("status"))
                        assertEquals("CAPABILITY_UNAVAILABLE", echo("fixture.beta").getValue("error").jsonObject.text("code"))
                        assertEquals("allowed", Agent().use { it.present(fresh()) }.text("status"))
                        assertEquals("done", access.revoke(id))
                        assertTrue(agent.ended())
                    }
                    assertEquals("revoked", Agent().use { it.present(fresh()) }.text("status"))
                    assertEquals("gone", trust(name, uid, fingerprint, selected))
                    assertEquals("done", access.restore(id))
                    assertTrue(id != current().text("id"))
                    assertEquals("allowed", Agent().use { it.present(fresh()) }.text("status"))
                    assertEquals("done", access.editAgent(access.revision(), "change", current().text("id"), "", -1, "", arrayOf("fixture.beta")))
                    assertEquals("[\"fixture.beta\"]", current().getValue("services").toString())
                } finally {
                    assertEquals("done", access.removeTrust(current().text("id")))
                }
                Agent().use { agent ->
                    agent.send(Frames.PAIR, """{"secret":"$first","checkOnly":true}""")
                    assertEquals("revoked", agent.expect(Frames.PAIR_RESULT).text("status"))
                }
            }
        }
    }

    private fun exchangeFiles(agent: Agent) {
        fun call(capability: String, data: String, more: String = "") = agent.request(
            "call", """"serviceId":"fixture.alpha","capabilityId":"$capability","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":$data}$more""",
        )
        val sent = ByteArray(1_000) { it.toByte() }
        val upload = agent.request("writeFile", """"offset":0""", sent).getValue("result").jsonObject.text("fileId")
        val answer = call("file.put", """{"doc":"a.bin"}""", ""","files":[{"fileId":"$upload","name":"a.bin","size":1000}]""")
        assertTrue("$answer", answer.toString().contains(sha256(sent)))
        val file = call("file.get", """{"bytes":1000}""").also { assertEquals("ok", it.text("status")) }.getValue("files").jsonArray.single().jsonObject
        assertEquals("ok", agent.request("readFile", """"fileId":"${file.text("fileId")}","offset":0""").text("status"))
        assertEquals(1_000, agent.part!!.size)
    }

    @Test
    fun anAppUsesOnlyWhatTheUserAllowed() {
        CleanDevice.prepare("alpha", "beta")
        val secret = UUID.randomUUID().toString().replace("-", "").repeat(2)
        TestApp().use { app ->
            assumeAppsMayConnect()
            assertTrue(app.services(refresh = true).keys.containsAll(listOf("fixture.alpha", "fixture.beta")))
            Agent().use {
                it.send(Frames.GUEST, """{"guestId":"forged"}""")
                assertTrue("an app cannot name itself a virtual machine", it.ended())
            }
            manage { access ->
                val code = Agent().use { it.present(secret) }.also { assertEquals("pending", it.text("status")) }.text("code")
                val request = access.list("requests").single { it.text("code") == code }
                val id = request.text("id")
                assertEquals(Process.myUid().toString(), request.text("uid"))
                assertEquals("invalid", access.editAgent(access.revision(), "allow", id, code, -1, "", arrayOf("fixture.unknown")))
                assertEquals("done", access.editAgent(access.revision(), "allow", id, code, -1, "", arrayOf("fixture.alpha")))
                var current = id
                try {
                    Agent().use { agent ->
                        assertEquals("allowed", agent.present(secret).text("status"))
                        agent.hello()
                        val services = agent.request("discover", """"detail":"summary"""").getValue("result").jsonObject.getValue("services").jsonArray
                        assertEquals(listOf("fixture.alpha"), services.map { it.jsonObject.text("serviceId") })
                        fun call(service: String) = agent.request(
                            "call", """"serviceId":"$service","capabilityId":"echo","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}""",
                        )
                        assertEquals("ok", call("fixture.alpha").text("status"))
                        assertEquals("CAPABILITY_UNAVAILABLE", call("fixture.beta").getValue("error").jsonObject.text("code"))
                        assertNull("the withheld Service was not even started", Device.fixturePid("beta"))
                        exchangeFiles(agent)

                        val extras = Bundle().apply { putBinder("remote", access.asBinder()) }
                        assertTrue("another app cannot decide", Device.control("alpha", "readAgentAccess", id, extras).getBoolean("denied"))
                        val dump = Device.dumpRuntime()
                        assertTrue(dump.contains(id))
                        assertFalse(dump.contains(secret))
                        assertEquals("done", access.revoke(id))
                        assertTrue(agent.ended())
                    }
                    assertEquals("revoked", Agent().use { it.present(secret) }.text("status"))
                    val revoked = access.list("revoked").single { it.text("id") == id }
                    assertEquals("[\"fixture.alpha\"]", revoked.getValue("services").toString())
                    assertEquals("done", access.restore(id))
                    current = access.list("agents").single { it.text("uid") == Process.myUid().toString() }.text("id")
                    assertTrue(current != id)
                    assertEquals("gone", access.restore(id))
                    assertTrue(access.list("revoked").none { it.text("id") == id })
                    Agent().use { agent ->
                        agent.send(Frames.PAIR, """{"secret":"$secret","checkOnly":true}""")
                        assertEquals("allowed", agent.expect(Frames.PAIR_RESULT).text("status"))
                        val services = agent.hello().request("discover", """"detail":"summary"""").getValue("result").jsonObject.getValue("services").jsonArray
                        assertEquals(listOf("fixture.alpha"), services.map { it.jsonObject.text("serviceId") })
                        assertEquals("done", access.editAgent(access.revision(), "change", current, "", -1, "", arrayOf("fixture.beta")))
                    }
                } finally {
                    access.revoke(current)
                    Device.forgetRevoked(current)
                }
            }
        }
    }
}

/** Stands in for the user when scripts/guest_tests.py connects a virtual machine over TCP. Skipped in other runs. */
class MachineAccess {
    @Test
    fun allowTheMachineWithThisCode() {
        val code = InstrumentationRegistry.getArguments().getString("machineCode")
        assumeTrue("only for scripts/guest_tests.py", code != null)
        manage { access ->
            val snapshot = json(access.snapshot)
            val request = snapshot.getValue("requests").jsonArray.map { it.jsonObject }.single { it.text("code") == code }
            assertEquals("a virtual machine", "-1", request.getValue("uid").toString())
            val services = snapshot.getValue("services").jsonArray.map { it.jsonObject.text("id") }
            assertEquals("done", access.editAgent(access.revision(), "allow", request.text("id"), code, -1, "", services.toTypedArray()))
        }
    }
}
