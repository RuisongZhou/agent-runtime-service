package dev.moss.runtime

import dev.moss.runtime.connection.AgentGate
import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.Frame
import dev.moss.runtime.contract.FrameReader
import dev.moss.runtime.contract.Frames
import dev.moss.runtime.contract.string
import dev.moss.runtime.observe.Telemetry
import dev.moss.runtime.policy.Pairings
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Agents in other apps, from the first frame on. */
class AgentGateTest {
    @get:Rule val folder = TemporaryFolder()

    private val memory = FakeService("memory", capability("read"), capability("watch"))
    private val screen = FakeService("screen", capability("tap"))
    private lateinit var pairings: Pairings
    private lateinit var harness: Harness
    private lateinit var gate: AgentGate
    private val server = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    private val opened = mutableListOf<Closeable>()

    @Before
    fun start() {
        pairings = Pairings(File(folder.root, "agents.json"), Telemetry { _, _ -> })
        harness = Harness(memory, screen, policy = pairings)
        pairings.onChange = harness.core::policyChanged
        gate = AgentGate(harness.core, RuntimeConfig(), harness.telemetry, pairings)
        eventually("the catalog is ready") { harness.core.catalog.snapshot.entries.size == 2 }
    }

    @After
    fun stop() {
        opened.forEach(Closeable::close)
        server.close()
        harness.close()
    }

    /** Holds back what the Runtime writes, like a peer that does not read. */
    private class Valve(private val target: OutputStream) : OutputStream(), Closeable {
        @Volatile private var shut: CountDownLatch? = null
        val stuck = CountDownLatch(1)

        fun shut() { shut = CountDownLatch(1) }
        override fun close() { shut?.countDown() }
        override fun write(byte: Int) = write(byteArrayOf(byte.toByte()))
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            shut?.let { stuck.countDown(); it.await() }
            target.write(bytes, offset, length)
        }
        override fun flush() = target.flush()
    }

    private inner class Agent(uid: Int = 10_127) : Closeable {
        private val client = Socket(server.inetAddress, server.localPort)
        private val frames = FrameReader(client.getInputStream())
        val valve: Valve

        init {
            val accepted = server.accept()
            opened += this
            client.soTimeout = 5_000
            valve = Valve(accepted.getOutputStream())
            opened += valve
            gate.accept(uid, accepted.getInputStream(), valve, accepted)
        }

        fun send(type: String, body: String) = Frames.write(client.getOutputStream(), type, BoundedJson.parseObject(body.toByteArray()))

        fun present(n: Int = 1, name: String = "agent", renew: Boolean = false): JsonObject {
            send("pair", """{"secret":"${secret(n)}","name":"$name","renew":$renew}""")
            return expect("pairResult").body
        }

        fun hello() = apply {
            send("hello", """{"protocolVersions":["1"],"client":"test"}""")
            expect("welcome")
        }

        fun expect(type: String): Frame {
            while (true) {
                val frame = assertPresent(frames.next(), type)
                if (frame.type == type) return frame
            }
        }

        fun next(): Frame? = frames.next()

        /** True once the Runtime ended the stream, whatever was still under way. */
        fun ended(): Boolean = try {
            while (frames.next() != null) Unit
            true
        } catch (e: SocketTimeoutException) {
            false
        } catch (e: IOException) {
            true
        }

        private var requests = 0
        fun send(type: String, fields: String, id: String): String {
            send(type, """{"requestId":"$id","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}",$fields}""")
            return id
        }

        fun request(type: String, fields: String): JsonObject {
            val id = send(type, fields, "r${++requests}")
            while (true) expect("response").body.let { if (it.string("requestId") == id) return it }
        }

        fun startCall(service: String, capability: String, id: String) =
            send("call", """"serviceId":"$service","capabilityId":"$capability","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}""", id)

        fun call(service: String, capability: String): JsonObject {
            val id = startCall(service, capability, "c${++requests}")
            while (true) expect("response").body.let { if (it.string("requestId") == id) return it }
        }

        fun services() = request("discover", """"detail":"full"""")["result"]!!.jsonObject.getValue("services").jsonArray
            .map { it.jsonObject.string("serviceId") }

        override fun close() = client.close()
    }

    private fun allow(vararg services: String): String {
        val request = pairings.requests().single()
        assertEquals(Pairings.Outcome.DONE, pairings.allow(request.id(), request.string("code")!!, services.toSet(), setOf("memory", "screen")))
        return request.id()
    }

    private fun allowed(vararg services: String): Pair<Agent, String> {
        Agent().present()
        val id = allow(*services)
        val agent = Agent()
        assertEquals("allowed", agent.present().string("status"))
        return agent.hello() to id
    }

    @Test
    fun anUnknownAgentGetsACodeAndNothingElse() {
        val agent = Agent()
        val answer = agent.present()
        assertEquals("pending", answer.string("status"))
        assertEquals(pairings.requests().single().string("code"), answer.string("code"))
        runCatching { agent.send("hello", """{"protocolVersions":["1"],"client":"test"}""") }
        assertTrue(agent.ended())
        assertEquals("it never becomes a connection", 0L, harness.telemetry.counter("connected"))
    }

    @Test
    fun otherFirstFramesAreNotAnswered() {
        val bodies = listOf(
            "hello" to """{"protocolVersions":["1"],"client":"test"}""", "guest" to """{"guestId":"vm"}""",
            "discover" to "{}", "allow" to """{"requestId":"x"}""",
        )
        for ((type, body) in bodies) {
            val agent = Agent()
            agent.send(type, body)
            assertTrue(agent.ended())
        }
        Agent().let { it.send("pair", """{"secret":7,"name":{},"renew":"yes"}"""); assertEquals("invalid", it.expect("pairResult").body.string("status")) }
        assertEquals(0L, harness.telemetry.counter("connected"))
        assertTrue(pairings.requests().isEmpty())
    }

    @Test
    fun anAllowedAgentSeesAndUsesOnlyTheSelectedServices() {
        val (agent, id) = allowed("memory")
        assertEquals(listOf("memory"), agent.services())
        assertFalse(agent.request("discover", """"detail":"full","filter":{"serviceId":"screen"}""").toString().contains("tap"))
        assertEquals("CAPABILITY_UNAVAILABLE", agent.request("getHealth", """"serviceId":"screen"""").code())
        assertEquals("ok", agent.request("getHealth", """"serviceId":"memory"""").status())

        val withheld = agent.call("screen", "tap")
        val missing = agent.call("absent", "tap")
        assertEquals("CAPABILITY_UNAVAILABLE", withheld.code())
        fun JsonObject.message() = getValue("error").jsonObject.string("message")!!
        assertEquals("a withheld Service looks like a missing one", missing.message().replace("absent", "screen"), withheld.message())
        assertEquals("CAPABILITY_UNAVAILABLE", agent.request("cancel", """"jobRef":{"serviceId":"screen","jobId":"j1"}""").code())
        assertEquals(0, screen.binds.get())

        agent.startCall("memory", "read", "c-1")
        val received = memory.next()
        assertEquals(id, received.request.callerId)
        received.complete()
        assertEquals("ok", agent.expect("response").body.status())
    }

    @Test
    fun aRevocationEndsSubscriptionsAndRequestsButLetsARunningCallFinish() {
        val (agent, id) = allowed("memory")
        agent.startCall("memory", "watch", "sub")
        memory.next().subscribe("s1")
        agent.expect("response")
        memory.event("s1", 1)
        agent.expect("event")
        agent.startCall("memory", "read", "running")
        val running = memory.next()

        assertEquals(Pairings.Outcome.DONE, pairings.revoke(id))
        assertEquals("PERMISSION_DENIED", agent.expect("subscriptionClosed").body.string("reason"))
        assertEquals("the Service is told to stop", "s1", memory.cancels.poll(3, TimeUnit.SECONDS)!!.subscriptionId)
        memory.event("s1", 2)
        assertEquals(emptyList<String>(), agent.services())
        assertEquals("CAPABILITY_UNAVAILABLE", agent.call("memory", "read").code())
        assertEquals("CAPABILITY_UNAVAILABLE", agent.request("getHealth", """"serviceId":"memory"""").code())
        assertEquals(2, memory.invokeCount.get())

        running.complete()
        val last = agent.expect("response").body
        assertEquals("running", last.string("requestId"))
        assertEquals("ok", last.status())
        assertTrue("then the connection ends", agent.ended())
        assertEquals("revoked", Agent().present().string("status"))
    }

    @Test
    fun eventsThatWaitForASlowAgentAreDroppedByARevocation() {
        val guest = harness.guest()
        val request = guest.call("memory", "watch")
        memory.next().subscribe("g1")
        guest.answer(request)
        val (agent, id) = allowed("memory")
        agent.startCall("memory", "watch", "sub")
        memory.next().subscribe("s1")
        agent.expect("response")
        agent.valve.shut()
        for (n in 1..5) memory.event("s1", n.toLong())
        assertTrue(agent.valve.stuck.await(3, TimeUnit.SECONDS))
        // Events of one Service keep their order, so the others are waiting by then.
        memory.event("g1", 1)
        assertPresent(guest.channel.events.poll(3, TimeUnit.SECONDS), "event")
        pairings.revoke(id)
        assertEquals("s1", memory.cancels.poll(3, TimeUnit.SECONDS)!!.subscriptionId)
        agent.valve.close()
        val types = generateSequence { agent.next() }.map { it.type }.toList()
        assertEquals("only the one that was being written", listOf("event", "subscriptionClosed", "goodbye"), types - "catalogChanged")
    }

    @Test
    fun aRevokedAgentThatDoesNotReadLosesItsStream() {
        gate = AgentGate(harness.core, RuntimeConfig(farewellMillis = 200), harness.telemetry, pairings)
        val (agent, id) = allowed("memory")
        agent.valve.shut()
        pairings.revoke(id)
        assertTrue(agent.valve.stuck.await(3, TimeUnit.SECONDS))
        assertTrue(agent.ended())
    }

    @Test
    fun aRemovedServiceIsGoneAtOnceWhileTheOthersGoOn() {
        val (agent, id) = allowed("memory", "screen")
        agent.startCall("memory", "watch", "sub")
        memory.next().subscribe("s1")
        agent.expect("response")
        assertEquals(Pairings.Outcome.DONE, pairings.change(id, setOf("screen"), setOf("memory", "screen")))
        assertEquals("PERMISSION_DENIED", agent.expect("subscriptionClosed").body.string("reason"))
        agent.expect("catalogChanged")
        assertEquals(listOf("screen"), agent.services())
        assertEquals("CAPABILITY_UNAVAILABLE", agent.call("memory", "read").code())
        agent.startCall("screen", "tap", "c-2")
        screen.next().complete()
        assertEquals("ok", agent.expect("response").body.status())

        assertEquals(Pairings.Outcome.DONE, pairings.change(id, setOf("memory", "screen"), setOf("memory", "screen")))
        agent.expect("catalogChanged")
        assertEquals(listOf("memory", "screen"), agent.services().sortedBy { it })
    }

    @Test
    fun aSubscriptionThatStartsAfterTheRevocationIsEndedAtOnce() {
        val (agent, id) = allowed("memory")
        agent.startCall("memory", "watch", "sub")
        val running = memory.next()
        pairings.revoke(id)
        running.subscribe("s1")
        assertEquals("s1", memory.cancels.poll(3, TimeUnit.SECONDS)!!.subscriptionId)
        memory.event("s1", 1)
        agent.expect("response")
        assertEquals("PERMISSION_DENIED", agent.expect("subscriptionClosed").body.string("reason"))
        assertTrue(agent.ended())
    }

    @Test
    fun aCallThatWaitsForItsServiceIsNotSentAfterARevocation() {
        val (agent, id) = allowed("memory")
        memory.connectGate = CountDownLatch(1)
        agent.startCall("memory", "read", "waiting")
        eventually("the Service is starting") { memory.binds.get() == 1 }
        pairings.revoke(id)
        memory.connectGate!!.countDown()
        val answer = agent.expect("response").body
        assertEquals("PERMISSION_DENIED", answer.code())
        assertEquals("not_started", answer.execution())
        assertEquals(0, memory.invokeCount.get())
    }

    @Test
    fun othersAreNotAffectedByAgents() {
        val local = harness.local()
        val guest = harness.guest()
        val (agent, id) = allowed("memory")
        val request = guest.call("memory", "watch")
        memory.next().subscribe("g1")
        guest.answer(request)
        pairings.revoke(id)
        assertTrue(agent.ended())
        memory.event("g1", 1)
        assertEquals("g1", assertPresent(guest.channel.events.poll(3, TimeUnit.SECONDS), "event").string("subscriptionId"))
        for (client in listOf(local, guest)) {
            assertEquals(2, client.discover()["result"]!!.jsonObject.getValue("services").jsonArray.size)
        }
    }

    @Test
    fun anAgentReconnectsWithTheSameIdentityAlsoAfterARestart() {
        val (first, id) = allowed("memory")
        first.close()
        eventually("the stream is given back") { pairings.agents().single().getValue("streams").toString() == "0" }
        val again = Pairings(File(folder.root, "agents.json"), Telemetry { _, _ -> })
        Harness(memory, screen, policy = again).use { restarted ->
            gate = AgentGate(restarted.core, RuntimeConfig(), restarted.telemetry, again)
            val agent = Agent()
            assertEquals("allowed", agent.present(name = "other name").string("status"))
            agent.hello()
            agent.startCall("memory", "read", "c-1")
            val received = memory.next()
            assertEquals(id, received.request.callerId)
            received.complete()
            assertEquals("ok", agent.expect("response").body.status())
        }
    }

    @Test
    fun silentStreamsAreFewAndEndSoon() {
        val silent = List(4) { Agent() }
        assertTrue("the fifth of one app", Agent().ended())
        assertEquals("another app still gets in", "pending", Agent(uid = 10_128).present().string("status"))
        assertTrue(silent.all { it.ended() })
        assertEquals("pending", Agent().present(n = 2).string("status"))
    }

    @Test
    fun aFloodOfRequestsLeavesOthersAlone() {
        val statuses = (1..60).map { Agent(uid = 10_200).present(n = 1_000 + it).string("status") }
        assertEquals(2, statuses.count { it == "pending" })
        assertEquals(58, statuses.count { it == "busy" })
        val (agent, _) = run {
            Agent().present()
            val own = pairings.requests().single { it.getValue("uid").toString() == "10127" }
            pairings.allow(own.id(), own.string("code")!!, setOf("memory"), setOf("memory"))
            Agent().also { it.present() }.hello() to own.id()
        }
        assertEquals(listOf("memory"), agent.services())
    }
}
