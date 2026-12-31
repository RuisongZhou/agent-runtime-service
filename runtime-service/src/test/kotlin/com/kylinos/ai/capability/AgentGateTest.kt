package com.kylinos.ai.capability

import com.kylinos.ai.capability.connection.AgentGate
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.Frame
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.GUEST_UID
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.policy.Proof
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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
    private val signed = AppIdentity("example.agent", secret(100))
    private lateinit var pairings: Pairings
    private lateinit var harness: Harness
    private lateinit var gate: AgentGate
    private val server = ServerSocket(0, 64, InetAddress.getLoopbackAddress())
    private val opened = mutableListOf<Closeable>()

    private fun openPairings() = Pairings(
        File(folder.root, "agents.json"), Telemetry { _, _ -> }, resolve = { uid -> signed.takeIf { uid == 10_127 } },
        serviceFile = File(folder.root, "services.json"),
    )

    @Before
    fun start() {
        pairings = openPairings()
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

        /** Like the Bridge of a machine that has paired before. */
        fun identify(n: Int, name: String = "vm", proves: Int = n): String? {
            val (digest, nonce) = sha256(secret(n)) to "ab".repeat(32)
            send("identify", """{"key":"${Proof.keyId(digest)}","nonce":"$nonce","name":"$name"}""")
            val answer = next() ?: return null
            if (answer.type == "pairResult") return answer.body.string("status")
            val theirs = answer.body.string("nonce")!!
            assertEquals("the Runtime proves itself first", Proof.ofRuntime(digest, nonce, theirs), answer.body.string("proof"))
            send("proof", """{"proof":"${Proof.ofClient(sha256(secret(proves)), nonce, theirs)}"}""")
            return next()?.body?.string("status")
        }

        fun hello() = apply {
            send("hello", """{"protocolVersions":["1"],"client":"test"}""")
            expect("welcome")
        }

        /** Everything that has arrived, also what a test did not wait for. */
        val seen = mutableListOf<Frame>()
        fun seen(type: String) = seen.filter { it.type == type }.map { it.body }

        fun next(): Frame? = frames.next()?.also { seen += it }

        fun expect(type: String): Frame = expectAll(type).getValue(type)

        /** Notices of different kinds have no order among each other. */
        fun expectAll(vararg types: String): Map<String, Frame> {
            val found = HashMap<String, Frame>()
            val end = System.nanoTime() + 5_000_000_000
            try {
                while (!found.keys.containsAll(types.asList())) {
                    client.soTimeout = ((end - System.nanoTime()) / 1_000_000).toInt().coerceAtLeast(1)
                    val frame = assertPresent(next(), (types.asList() - found.keys).toString())
                    if (frame.type in types) found.putIfAbsent(frame.type, frame)
                }
            } catch (e: SocketTimeoutException) {
                throw AssertionError("no ${types.asList() - found.keys}, but ${seen.map { it.type }}", e)
            } finally {
                client.soTimeout = 5_000
            }
            return found
        }

        /** True once the Runtime ended the stream, whatever was still under way. */
        fun ended(): Boolean = try {
            while (next() != null) Unit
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

        fun subscribe(subscriptionId: String) {
            startCall("memory", "watch", "for-$subscriptionId")
            memory.next().subscribe(subscriptionId)
            expect("response")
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
    fun aMachineIsAllowedOnceAndThenOnlyProvesThatItKnowsTheSecret() {
        assertEquals("unknown", Agent(GUEST_UID).identify(7))
        val request = Agent(GUEST_UID).present(7, "vm")
        assertEquals("pending", request.string("status"))
        assertEquals("pending", Agent(GUEST_UID).identify(7))
        assertEquals("asking again makes no second request", request.string("code"), pairings.requests().single().string("code"))
        val id = allow("memory")

        val first = Agent(GUEST_UID)
        assertEquals("allowed", first.identify(7))
        assertEquals(listOf("memory"), first.hello().services())
        first.startCall("memory", "read", "c-1")
        val received = memory.next()
        assertEquals(id, received.request.callerId)
        assertEquals("vm", received.request.callerName)
        assertEquals("CAPABILITY_UNAVAILABLE", first.call("screen", "tap").code())

        val second = Agent(GUEST_UID)
        assertEquals("allowed", second.identify(7))
        assertTrue("the Bridge connects again only when it has given up the stream before", first.ended())
        second.hello().startCall("memory", "read", "c-2")
        assertEquals("the machine stays the same caller", id, memory.next().request.callerId)

        assertEquals(Pairings.Outcome.DONE, pairings.revoke(id))
        assertEquals("revoked", Agent(GUEST_UID).identify(7))
    }

    @Test
    fun aMachineThatDoesNotKnowTheSecretGetsNoAnswer() {
        Agent(GUEST_UID).present(7, "vm")
        allow("memory")
        assertEquals("the key alone is not enough", null, Agent(GUEST_UID).identify(7, proves = 8))
        val agent = Agent(GUEST_UID)
        agent.send("identify", """{"key":"${Proof.keyId(sha256(secret(7)))}","nonce":"short"}""")
        assertTrue(agent.ended())
        assertEquals("another app cannot use the access of the machine", "invalid", Agent(10_128).identify(7))
        assertEquals(0L, harness.telemetry.counter("connected"))
    }

    @Test
    fun aSleepingMachineIsOfflineAndTheSameOneComesBack() {
        gate = AgentGate(harness.core, RuntimeConfig(guestSilenceMillis = 300), harness.telemetry, pairings)
        Agent(GUEST_UID).present(7, "vm")
        val id = allow("memory")
        val machine = Agent(GUEST_UID)
        assertEquals("allowed", machine.identify(7))
        machine.hello()
        repeat(5) {
            Thread.sleep(100)
            machine.send("ping", "{}")
            machine.expect("pong")
        }
        assertEquals(1, pairings.streams(id))
        machine.startCall("memory", "watch", "sub")
        memory.next().subscribe("s1")
        machine.expect("response")

        // Nothing is sent from here on, as when the processors of the machine stand still.
        assertEquals("the Service is told to stop", "s1", memory.cancels.poll(3, TimeUnit.SECONDS)!!.subscriptionId)
        eventually("it is offline") { pairings.streams(id) == 0 }
        val awake = Agent(GUEST_UID)
        assertEquals("allowed", awake.identify(7))
        assertEquals(listOf("memory"), awake.hello().services())
    }

    @Test
    fun bothLanguagesProveTheSame() {
        val fixture = BoundedJson.parseObject(File("../contract/wire/fixtures/proof.json").readBytes())
        fun field(name: String) = fixture.string(name)!!
        val digest = sha256(field("secret"))
        assertEquals(field("key"), Proof.keyId(digest))
        assertEquals(field("runtimeProof"), Proof.ofRuntime(digest, field("clientNonce"), field("runtimeNonce")))
        assertEquals(field("clientProof"), Proof.ofClient(digest, field("clientNonce"), field("runtimeNonce")))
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
        assertEquals("agent", received.request.callerName)
        assertEquals(signed.packageName, received.request.callerPackageName)
        assertTrue(received.request.callerNameSelfReported)
        received.complete()
        assertEquals("ok", agent.expect("response").body.status())
    }

    @Test
    fun trustedConnectionsLoseSubscriptionsAndOldRequestsOnRevocation() {
        val services = setOf("screen", "memory")
        assertEquals(Pairings.Outcome.DONE, pairings.trust(signed, 10_127, services, services))
        assertRefusedAfterReturn("behind other requests", true)
        assertRefusedAfterReturn("for the catalog", false)
        val agent = Agent()
        assertEquals("allowed", agent.present().string("status"))
        agent.hello()
        agent.startCall("memory", "watch", "sub")
        memory.next().subscribe("s1")
        agent.expect("response")
        agent.startCall("memory", "read", "running")
        val running = memory.next()
        val id = pairings.agents().single().id()
        assertEquals(Pairings.Outcome.DONE, pairings.revoke(id))
        assertEquals("PERMISSION_DENIED", agent.expect("subscriptionClosed").body.string("reason"))
        assertEquals("revoked", Agent().present(2, renew = true).string("status"))
        assertEquals(Pairings.Outcome.DONE, pairings.restore(id))
        memory.event("s1", 1)
        assertEquals("CAPABILITY_UNAVAILABLE", agent.call("memory", "read").code())
        running.complete()
        assertTrue(agent.ended())
        assertEquals("allowed", Agent().present(3).string("status"))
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
        assertEquals("revoked", Agent().present().string("status"))
        assertEquals(Pairings.Outcome.DONE, pairings.restore(id))
        memory.event("s1", 3)
        assertEquals("CAPABILITY_UNAVAILABLE", agent.call("memory", "read").code())

        running.complete()
        val last = agent.expect("response").body
        assertEquals("running", last.string("requestId"))
        assertEquals("ok", last.status())
        assertTrue("then the connection ends", agent.ended())
        assertEquals("allowed", Agent().present().string("status"))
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

    /** The Service ended the subscription by itself while its last events were waiting for the agent. */
    private fun withEventsOfAnEndedSubscription(vararg services: String): Pair<Agent, String> {
        val guest = harness.guest()
        val request = guest.call("memory", "watch")
        memory.next().subscribe("g1")
        guest.answer(request)
        val (agent, id) = allowed(*services)
        agent.subscribe("s1")
        // The writer gets stuck on something that concerns no Service.
        agent.valve.shut()
        agent.send("ping", "{}")
        assertTrue(agent.valve.stuck.await(3, TimeUnit.SECONDS))
        memory.event("s1", 1)
        memory.event("s1", 2)
        memory.event("s1", 3, endReason = "finished")
        // Events of one Service keep their order, so the others are waiting by then.
        memory.event("g1", 1)
        assertPresent(guest.channel.events.poll(3, TimeUnit.SECONDS), "event")
        return agent to id
    }

    @Test
    fun waitingEventsOfAnEndedSubscriptionAreDroppedWhenTheServiceIsRemoved() {
        val (agent, id) = withEventsOfAnEndedSubscription("memory", "screen")
        pairings.change(id, setOf("screen"), setOf("memory", "screen"))
        agent.valve.close()
        // Queued after the events.
        assertEquals("finished", agent.expect("subscriptionClosed").body.string("reason"))
        assertEquals(emptyList<JsonObject>(), agent.seen("event"))
        assertEquals(listOf("screen"), agent.services())
    }

    @Test
    fun waitingEventsOfAnEndedSubscriptionAreDroppedByARevocation() {
        val (agent, id) = withEventsOfAnEndedSubscription("memory")
        pairings.revoke(id)
        agent.valve.close()
        assertTrue(agent.ended())
        assertEquals("finished", agent.seen("subscriptionClosed").single().string("reason"))
        assertEquals(emptyList<JsonObject>(), agent.seen("event"))
    }

    @Test
    fun aServiceThatIsRemovedAndAllowedAgainNeedsANewSubscription() {
        val both = setOf("memory", "screen")
        val (agent, id) = allowed("memory", "screen")
        agent.subscribe("s1")
        val removed = CountDownLatch(1)
        val resume = CountDownLatch(1)
        pairings.onChange = { caller, withdrawn ->
            if (removed.count > 0) {
                removed.countDown()
                resume.await()
            }
            harness.core.policyChanged(caller, withdrawn)
        }
        val outcomes = ConcurrentLinkedQueue<Pairings.Outcome>()
        val removal = thread { outcomes += pairings.change(id, setOf("screen"), both) }
        assertTrue(removed.await(3, TimeUnit.SECONDS))
        assertEquals("already withheld", listOf("screen"), agent.services())
        val restoration = thread { outcomes += pairings.change(id, both, both) }
        // Long enough to overtake the connections that still have to follow the removal.
        restoration.join(300)
        resume.countDown()
        listOf(removal, restoration).forEach { it.join(3_000) }
        assertEquals(List(2) { Pairings.Outcome.DONE }, outcomes.toList())
        assertEquals(both, agent.services().toSet())

        memory.event("s1", 1)
        agent.subscribe("s2")
        memory.event("s2", 1)
        agent.expect("event")
        assertEquals("only what was subscribed again", listOf("s2"), agent.seen("event").map { it.string("subscriptionId") })
        val closed = agent.seen("subscriptionClosed").single()
        assertEquals("s1" to "PERMISSION_DENIED", closed.string("subscriptionId") to closed.string("reason"))
    }

    @Test
    fun aCallFromBeforeARemovalStartsNoSubscriptionAfterwards() {
        val both = setOf("memory", "screen")
        val (agent, id) = allowed("memory", "screen")
        agent.startCall("memory", "watch", "sub")
        val running = memory.next()
        pairings.change(id, setOf("screen"), both)
        pairings.change(id, both, both)
        running.subscribe("s1")
        assertEquals("s1", assertPresent(memory.cancels.poll(3, TimeUnit.SECONDS), "cancellation").subscriptionId)
        memory.event("s1", 1)
        assertEquals("PERMISSION_DENIED", agent.expect("subscriptionClosed").body.string("reason"))
        assertEquals("the call itself may finish", "ok", agent.seen("response").single { it.string("requestId") == "sub" }.status())
        agent.subscribe("s2")
        memory.event("s2", 1)
        agent.expect("event")
        assertEquals(listOf("s2"), agent.seen("event").map { it.string("subscriptionId") })
    }

    @Test
    fun noSubscriptionSurvivesARemovalHoweverDecisionsOverlap() {
        val both = setOf("memory", "screen")
        val (agent, id) = allowed("memory", "screen")
        for (round in 1..40) {
            agent.subscribe("s$round")
            val start = CountDownLatch(1)
            List(4) { n ->
                thread {
                    start.await()
                    pairings.change(id, if (n % 2 == 0) setOf("screen") else both, both)
                    memory.event("s$round", n + 1L)
                }
            }.also { start.countDown() }.forEach { it.join() }
            pairings.change(id, both, both)
            if (agent.seen("subscriptionClosed").none { it.string("subscriptionId") == "s$round" }) agent.expect("subscriptionClosed")
            val closed = agent.seen("subscriptionClosed").single { it.string("subscriptionId") == "s$round" }
            assertEquals("PERMISSION_DENIED", closed.string("reason"))
        }
    }

    @Test
    fun anAgentStaysConnectedAfterRequestsThatFindNoThread() {
        val (agent, _) = allowed("memory")
        assertEquals(listOf("memory"), agent.services())
        val requests = harness.occupyRequestThreads(places = 0)
        for (answer in listOf(
            agent.call("memory", "read"), agent.request("cancel", """"targetRequestId":"c1""""),
            agent.request("getHealth", """"serviceId":"memory""""), agent.request("discover", """"detail":"full""""),
        )) assertEquals("RESOURCE_EXHAUSTED" to "not_started", answer.code() to answer.execution())
        harness.recover(requests)
        assertEquals(listOf("memory"), agent.services())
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
        val notices = agent.expectAll("subscriptionClosed", "catalogChanged")
        assertEquals("s1", notices.getValue("subscriptionClosed").body.string("subscriptionId"))
        assertEquals("PERMISSION_DENIED", notices.getValue("subscriptionClosed").body.string("reason"))
        assertEquals(harness.core.catalog.snapshot.revision, notices.getValue("catalogChanged").body.string("catalogRevision"))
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
        assertEquals(Pairings.Outcome.DONE, pairings.restore(id))
        memory.connectGate!!.countDown()
        val answer = agent.expect("response").body
        assertEquals("PERMISSION_DENIED", answer.code())
        assertEquals("not_started", answer.execution())
        assertEquals(0, memory.invokeCount.get())
    }

    @Test
    fun aCallThatWaitsForItsServiceIsNotSentAfterARemovalEvenIfItIsAllowedAgain() {
        val both = setOf("memory", "screen")
        val (agent, id) = allowed("memory", "screen")
        memory.connectGate = CountDownLatch(1)
        agent.startCall("memory", "read", "waiting")
        eventually("the Service is starting") { memory.binds.get() == 1 }
        pairings.change(id, setOf("screen"), both)
        pairings.change(id, both, both)
        val answer = agent.expect("response").body
        assertEquals("PERMISSION_DENIED" to "not_started", answer.code() to answer.execution())
        memory.connectGate!!.countDown()
        agent.startCall("memory", "read", "new")
        assertEquals("new", memory.next().request.requestId)
        assertEquals(1, memory.invokeCount.get())
    }

    /** The two places where a request can wait after the Runtime received it. Each starts a delay and returns how to end it. */
    private val delays = mapOf<String, (TestClient) -> () -> Unit>(
        "behind other requests" to { client ->
            CountDownLatch(1).let { resume -> client.connection.lane.execute(resume::await); resume::countDown }
        },
        "for the catalog" to { _ ->
            val resume = CountDownLatch(1)
            harness.core.catalog.afterRefresh(resume::await)
            harness.core.catalog.refreshAll(trustChanged = true)
            resume::countDown
        },
    )

    /** Sends one request of every kind with [delay], and allows both Services again before any of them is looked at. */
    private fun assertRefusedAfterReturn(delay: String, removedFirst: Boolean) {
        val what = "waiting $delay, removed ${if (removedFirst) "before" else "after"} the requests"
        val both = setOf("memory", "screen")
        val id = pairings.agents().singleOrNull()?.id() ?: run { Agent().present(); allow("memory", "screen") }
        val agent = TestClient(harness, Caller(id, Caller.Kind.AGENT, diagnostics = false))
        val others = listOf(harness.local(), harness.guest())
        agent.discover()
        memory.invocations.clear()
        val before = memory.invokeCount.get()

        fun remove() = assertEquals(Pairings.Outcome.DONE, pairings.change(id, setOf("screen"), both))
        if (removedFirst) remove()
        val resume = delays.getValue(delay)(agent)
        val refused = listOf(
            agent.call("memory", "watch"), agent.call("memory", "read"),
            agent.send(Operation.GET_HEALTH, fields = """{"serviceId":"memory"}"""),
            agent.send(Operation.CANCEL, fields = """{"jobRef":{"serviceId":"memory","jobId":"j1"}}"""),
        )
        val discovery = agent.send(Operation.DISCOVER, fields = "{}")
        val kept = agent.call("screen", "tap")
        val unaffected = others.map { it to it.call("memory", "read") }
        if (!removedFirst) remove()
        assertEquals(Pairings.Outcome.DONE, pairings.change(id, both, both))
        resume()

        screen.next().complete()
        assertEquals("$what: another Service", "ok", agent.answer(kept).status())
        for (request in refused) {
            val answer = agent.answer(request)
            assertEquals("$what: $answer", "CAPABILITY_UNAVAILABLE" to "not_started", answer.code() to answer.execution())
        }
        assertEquals("$what: discovery", listOf("screen"), servicesIn(agent.answer(discovery)))
        repeat(others.size) { memory.next().complete() }
        for ((client, request) in unaffected) assertEquals("$what: ${client.caller.kind}", "ok", client.answer(request).status())

        val next = agent.call("memory", "read")
        assertEquals("$what: only later requests are carried out", next, memory.next().also { it.complete() }.request.requestId)
        assertEquals("ok", agent.answer(next).status())
        assertEquals(both, servicesIn(agent.discover()).toSet())
        assertEquals(what, before + others.size + 1, memory.invokeCount.get())
        (others + agent).forEach(TestClient::close)
    }

    private fun servicesIn(answer: JsonObject) = answer["result"]!!.jsonObject.getValue("services").jsonArray.map { it.jsonObject.string("serviceId") }

    @Test
    fun requestsReceivedWhileAServiceIsRemovedStayRefusedWhenItIsAllowedAgain() =
        delays.keys.forEach { assertRefusedAfterReturn(it, removedFirst = true) }

    @Test
    fun requestsReceivedBeforeARemovalAreNotCarriedOutAfterTheServiceIsAllowedAgain() =
        delays.keys.forEach { assertRefusedAfterReturn(it, removedFirst = false) }

    @Test
    fun aCallThatLosesItsServiceWhileItWaitsForTheCatalogIsOverForItsCancellationToo() {
        val both = setOf("memory", "screen")
        Agent().present()
        val id = allow("memory", "screen")
        val agent = TestClient(harness, Caller(id, Caller.Kind.AGENT, diagnostics = false))
        agent.discover()
        screen.connectGate = CountDownLatch(1)
        val refresh = harness.Refresh()
        val refused = agent.call("memory", "read")
        val kept = agent.call("screen", "tap")
        val cancellations = listOf(refused, kept).map(agent::cancel)
        agent.settle()
        pairings.change(id, setOf("screen"), both)
        pairings.change(id, both, both)
        refresh.resume()
        assertEquals("CAPABILITY_UNAVAILABLE" to "not_started", agent.answer(refused).let { it.code() to it.execution() })
        assertEquals(listOf(false, true), cancellations.map { agent.answer(it).accepted() })
        assertEquals("CANCELLED" to "not_started", agent.answer(kept).let { it.code() to it.execution() })

        val revoked = harness.Refresh()
        agent.call("memory", "read")
        agent.settle()
        pairings.revoke(id)
        revoked.resume()
        eventually("the connection ends") { !agent.connection.open }
        assertEquals(0, memory.invokeCount.get())
    }

    @Test
    fun noCallSentWhileAServiceIsRemovedIsCarriedOutHoweverSoonItReturns() {
        val both = setOf("memory", "screen")
        Agent().present()
        val id = allow("memory", "screen")
        val agent = TestClient(harness, Caller(id, Caller.Kind.AGENT, diagnostics = false))
        repeat(200) { round ->
            pairings.change(id, setOf("screen"), both)
            // Ends before, during or after the next decision.
            agent.connection.lane.execute { Thread.sleep(round % 20L) }
            val refused = List(4) { agent.call("memory", "read") }
            pairings.change(id, both, both)
            val allowed = agent.call("memory", "read")
            assertEquals("round $round", allowed, memory.next().also { it.complete() }.request.requestId)
            for (request in refused) assertEquals("round $round", "CAPABILITY_UNAVAILABLE", agent.answer(request).code())
            assertEquals("ok", agent.answer(allowed).status())
        }
        assertEquals(200, memory.invokeCount.get())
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
        val again = openPairings()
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
    fun aStreamCountsAsWaitingUntilItsAnswerIsOut() {
        val slow = List(4) { Agent() }
        for (agent in slow) {
            agent.valve.shut()
            agent.send("pair", """{"secret":"${secret(1)}","name":"agent"}""")
            assertTrue(agent.valve.stuck.await(3, TimeUnit.SECONDS))
        }
        assertTrue("the fifth of one app", Agent().ended())
        slow.forEach { it.valve.close() }
        slow.forEach { assertEquals("pending", it.expect("pairResult").body.string("status")) }
        assertTrue(slow.all { it.ended() })
        assertEquals("pending", Agent().present().string("status"))
    }

    @Test
    fun anAgentThatDoesNotTakeItsAnswerLosesTheStream() {
        gate = AgentGate(harness.core, RuntimeConfig(presentMillis = 1_000), harness.telemetry, pairings)
        val stuck = Agent()
        stuck.valve.shut()
        stuck.send("pair", """{"secret":"${secret(1)}","name":"agent"}""")
        assertTrue(stuck.ended())
        assertEquals(emptyList<JsonObject>(), stuck.seen("pairResult"))

        val (agent, _) = allowed("memory")
        Thread.sleep(1_200)
        assertEquals("the limit only concerns the first exchange", listOf("memory"), agent.services())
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
