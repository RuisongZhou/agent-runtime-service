package dev.moss.runtime.devicetests

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import dev.moss.runtime.api.IAgentAccess
import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.FrameReader
import dev.moss.runtime.contract.Frames
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/** An agent in an ordinary app: this test app has the platform signature, but the socket only sees its UID. */
class AgentAccessTest {
    private class Agent : AutoCloseable {
        private val socket = LocalSocket().apply {
            connect(LocalSocketAddress("dev.moss.runtime.guest", LocalSocketAddress.Namespace.ABSTRACT))
            soTimeout = 10_000
        }
        private val frames = FrameReader(socket.inputStream.buffered())

        fun send(type: String, body: String) = Frames.write(socket.outputStream, type, BoundedJson.parseObject(body.toByteArray()))

        fun present(secret: String): JsonObject {
            send(Frames.PAIR, """{"secret":"$secret","name":"device test"}""")
            return expect(Frames.PAIR_RESULT)
        }

        fun hello() = apply {
            send(Frames.HELLO, """{"protocolVersions":["1"],"client":"device test"}""")
            expect(Frames.WELCOME)
        }

        fun expect(type: String): JsonObject {
            while (true) checkNotNull(frames.next()) { "the stream ended before $type" }.let { if (it.type == type) return it.body }
        }

        fun request(type: String, fields: String): JsonObject {
            send(type, """{"requestId":"${UUID.randomUUID()}","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(10)}",$fields}""")
            return expect(Frames.RESPONSE)
        }

        fun ended(): Boolean = try {
            while (frames.next() != null) Unit
            true
        } catch (_: IOException) {
            true
        }

        override fun close() = socket.close()
    }

    private fun manage(block: (IAgentAccess) -> Unit) {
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

    private fun IAgentAccess.list(key: String) = json(snapshot).getValue(key).jsonArray.map { it.jsonObject }

    /** An enforcing system refuses the connection before the Runtime sees it, unless its policy allows this. */
    private fun assumeAppsMayConnect() = try {
        Agent().close()
    } catch (e: IOException) {
        assumeFalse("The SELinux policy of this device keeps apps away from the socket", e.message.orEmpty().contains("Permission denied"))
        throw e
    }

    @Test
    fun anAppUsesOnlyWhatTheUserAllowed() {
        Device.install("alpha")
        Device.install("beta")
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
                assertEquals("invalid", access.allow(id, code, arrayOf("fixture.unknown")))
                assertEquals("done", access.allow(id, code, arrayOf("fixture.alpha")))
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

                        val extras = Bundle().apply { putBinder("remote", access.asBinder()) }
                        assertTrue("another app cannot decide", Device.control("alpha", "readAgentAccess", id, extras).getBoolean("denied"))
                        val dump = Device.dumpRuntime()
                        assertTrue(dump.contains(id))
                        assertFalse(dump.contains(secret))
                        assertEquals("done", access.revoke(id))
                        assertTrue(agent.ended())
                    }
                    assertEquals("revoked", Agent().use { it.present(secret) }.text("status"))
                } finally {
                    access.revoke(id)
                }
            }
        }
    }
}
