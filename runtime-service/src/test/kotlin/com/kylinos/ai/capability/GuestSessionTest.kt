package com.kylinos.ai.capability

import com.kylinos.ai.capability.connection.GuestSession
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.Frame
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.ProtoFrames
import com.kylinos.ai.capability.contract.string
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The guest protocol over a real byte stream. */
class GuestSessionTest {
    private val service = FakeService("svc", capability("read"), capability("watch"), capability("act", exclusive = true))

    private class Guest(harness: Harness, config: RuntimeConfig = RuntimeConfig()) : Closeable {
        private val client: Socket
        val frames: FrameReader

        init {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                client = Socket(server.inetAddress, server.localPort)
                val accepted = server.accept()
                Thread {
                    GuestSession(harness.core, config, "vm-1", FrameReader(accepted.getInputStream()), accepted.getOutputStream(), accepted).run()
                }.start()
            }
            client.soTimeout = 5_000
            frames = FrameReader(client.getInputStream())
        }

        fun send(type: String, body: String, compact: Boolean = false) =
            raw(Frames.encode(type, BoundedJson.parseObject(body.toByteArray()), compact))
        fun raw(bytes: ByteArray) = client.getOutputStream().write(bytes)

        fun hello(): JsonObject {
            send("hello", """{"protocolVersions":["1"],"client":"test"}""")
            return expect("welcome").body
        }

        /** The next frame that is not a heartbeat, and whether it came in the compact form. */
        fun next(): Pair<Boolean, Frame> {
            val input = DataInputStream(client.getInputStream())
            val content = ByteArray(input.readInt()).also(input::readFully)
            val framed = ByteBuffer.allocate(4 + content.size).putInt(content.size).put(content).array()
            val frame = FrameReader(ByteArrayInputStream(framed)).next()!!
            return if (frame.type == "ping") next() else ProtoFrames.isProto(content) to frame
        }

        fun expect(type: String): Frame {
            while (true) {
                val frame = assertPresent(frames.next(), type)
                if (frame.type == type) return frame
            }
        }

        fun request(type: String, id: String, fields: String, session: String? = null, compact: Boolean = false) = send(
            type,
            """{"requestId":"$id","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}",${session?.let { """"sessionId":"$it",""" }.orEmpty()}$fields}""",
            compact,
        )

        override fun close() = client.close()
    }

    private val payload = """"payload":{"encoding":"application/json","data":{}}"""

    @Test
    fun aGuestDiscoversAndCallsTheSameCapabilitiesAsALocalClient(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            assertEquals(harness.core.instanceId, guest.hello().string("instanceId"))
            guest.request("discover", "d1", """"detail":"full"""")
            val remote = guest.expect("response").body["result"]
            assertEquals(harness.local().discover("""{"detail":"full"}""")["result"], remote)

            guest.request("call", "c1", """"serviceId":"svc","capabilityId":"read","capabilityVersion":"1.0",$payload""")
            val received = service.next()
            assertEquals("guest:vm-1", received.request.callerId)
            received.complete()
            assertEquals("ok", guest.expect("response").body.status())

            guest.request("call", "c2", """"serviceId":"svc","capabilityId":"act","capabilityVersion":"1.0",$payload""")
            assertEquals("a guest names its Agent", "INVALID_REQUEST", guest.expect("response").body.code())
        }
    }

    @Test
    fun eventsAndNoticesArriveAndLosingTheStreamEndsTheSubscription(): Unit = Harness(service).use { harness ->
        val guest = Guest(harness)
        guest.hello()
        guest.request("call", "c1", """"serviceId":"svc","capabilityId":"watch","capabilityVersion":"1.0",$payload""")
        service.next().subscribe("s1")
        guest.expect("response")
        service.event("s1", 1)
        assertEquals("s1", guest.expect("event").body.string("subscriptionId"))
        harness.install(FakeService("later", capability("read")))
        guest.expect("catalogChanged")

        guest.request("call", "c2", """"serviceId":"svc","capabilityId":"watch","capabilityVersion":"1.0",$payload""")
        service.next().subscribe("s2")
        guest.expect("response")
        guest.send("dropSubscription", """{"serviceId":"svc","subscriptionId":"s2"}""")
        assertEquals("only the dropped one ends", "s2", service.cancels.take().subscriptionId)
        service.event("s1", 2)
        assertEquals("s1", guest.expect("event").body.string("subscriptionId"))

        guest.close()
        assertEquals("s1", service.cancels.take().subscriptionId)
    }

    @Test
    fun aLostStreamKeepsTheHoldButNotTheConnection(): Unit = Harness(service).use { harness ->
        val received = Guest(harness).use { guest ->
            guest.hello()
            guest.request("call", "c1", """"serviceId":"svc","capabilityId":"act","capabilityVersion":"1.0",$payload""", session = "a")
            service.next()
        }
        Guest(harness).use { guest ->
            guest.hello()
            guest.request("call", "c1", """"serviceId":"svc","capabilityId":"act","capabilityVersion":"1.0",$payload""", session = "b")
            assertEquals("RESOURCE_BUSY", guest.expect("response").body.code())
            received.complete(hold = "released")
            eventually("released") { harness.store.saved.isEmpty() }
            guest.request("call", "c2", """"serviceId":"svc","capabilityId":"act","capabilityVersion":"1.0",$payload""", session = "b")
            service.next().complete(hold = "released")
            val answer = guest.expect("response").body
            assertEquals("the old answer does not reach the new connection", "c2", answer.string("requestId"))
        }
    }

    @Test
    fun aGuestThatReadsTheCompactFormGetsItForEverythingWithContent(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.send("hello", """{"protocolVersions":["1"],"encodings":["later","protobuf"],"client":"test"}""")
            val first = guest.expect("welcome").body
            assertEquals("protobuf" to harness.core.instanceId, first.string("encoding") to first.string("instanceId"))

            val fields = """"serviceId":"svc","capabilityId":"watch","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{"b":[1e999],"a":"示例"}}"""
            guest.request("call", "c1", fields, compact = true)
            val received = service.next()
            assertEquals("the content is passed on as it is", """{"b":[1e999],"a":"示例"}""", received.request.payload.decodeToString())
            received.subscribe("s1")
            val (isCompact, answer) = guest.next()
            assertEquals(Triple(true, "response", "ok"), Triple(isCompact, answer.type, answer.body.status()))
            assertEquals("s1", answer.body.getValue("subscriptionRef").jsonObject.string("subscriptionId"))
            service.event("s1", 7)
            assertEquals(Triple(true, "event", "7"), guest.next().let { (compact, event) -> Triple(compact, event.type, event.body["sequence"].toString()) })
            harness.install(FakeService("later", capability("read")))
            assertEquals("the connection itself keeps to JSON", false to "catalogChanged", guest.next().let { it.first to it.second.type })

            guest.request("discover", "d1", """"detail":"full"""", compact = true)
            assertEquals(harness.local().discover("""{"detail":"full"}""")["result"].toString(), guest.next().second.body["result"].toString())
            // Whatever has no compact form comes as JSON, which is always understood.
            guest.request("getHealth", "h1", """"serviceId":"none","later":1""", compact = true)
            assertEquals("h1", guest.next().second.body.string("requestId"))
        }
    }

    @Test
    fun contentThatIsNotValidJsonIsRefusedWithAnAnswer(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.send("hello", """{"protocolVersions":["1"],"encodings":["protobuf"],"client":"test"}""")
            guest.expect("welcome")
            for (content in listOf("[NaN]", "{\"a\":}")) {
                val placeholder = "\"${"?".repeat(content.length - 2)}\""
                val body = """{"requestId":"r","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}","serviceId":"svc","capabilityId":"read",
                    "capabilityVersion":"1.0","payload":{"encoding":"application/json","data":$placeholder}}"""
                val frame = Frames.encode("call", BoundedJson.parseObject(body.toByteArray()), compact = true).toString(Charsets.ISO_8859_1)
                guest.raw(frame.replace(placeholder, content).toByteArray(Charsets.ISO_8859_1))
                val answer = guest.next().second.body
                assertEquals(Triple("r", "INVALID_REQUEST", "not_started"), Triple(answer.string("requestId"), answer.code(), answer.execution()))
            }
        }
    }

    @Test
    fun protocolErrorsCloseTheStream(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.send("discover", "{}")
            assertEquals("goodbye", guest.frames.next()!!.type)
            assertNull(guest.frames.next())
        }
        Guest(harness).use { guest ->
            guest.hello()
            guest.raw(byteArrayOf(0x7F, 0, 0, 0))
            assertTrue(guest.expect("goodbye").body.string("reason")!!.contains("length"))
        }
        Guest(harness).use { guest ->
            guest.send("hello", """{"protocolVersions":["9"],"client":"test"}""")
            assertEquals("RUNTIME_OUTDATED", guest.expect("goodbye").body.string("code"))
        }
        Guest(harness).use { guest ->
            guest.send("hello", """{"protocolVersions":["2","1"],"client":"test"}""")
            assertEquals("1", guest.expect("welcome").body.string("protocolVersion"))
        }
        Guest(harness).use { guest ->
            guest.hello()
            guest.request("discover", "d1", """"detail":"summary"""")
            assertEquals(1, (guest.expect("response").body["result"]!!.jsonObject["services"] as JsonArray).size)
        }
    }

    @Test
    fun theStreamGoesOnAfterRequestsThatFindNoThread(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.hello()
            guest.request("discover", "d1", """"detail":"summary"""")
            assertEquals("ok", guest.expect("response").body.status())
            val requests = harness.occupyRequestThreads(places = 0)
            for ((type, fields) in listOf(
                "call" to """"serviceId":"svc","capabilityId":"read","capabilityVersion":"1.0",$payload""",
                "cancel" to """"targetRequestId":"c1"""", "getHealth" to """"serviceId":"svc"""", "discover" to """"detail":"summary"""",
            )) {
                guest.request(type, "full-$type", fields)
                val answer = guest.expect("response").body
                assertEquals("full-$type", answer.string("requestId"))
                assertEquals("RESOURCE_EXHAUSTED" to "not_started", answer.code() to answer.execution())
            }
            harness.recover(requests)
            guest.request("discover", "d2", """"detail":"summary"""")
            assertEquals("d2", guest.expect("response").body.string("requestId"))
        }
    }

    @Test
    fun badContentIsSkippedAndTheStreamGoesOn(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.hello()
            for (content in listOf("NaN", "[]", "{\"type\":\"call\",\"body\":${"[".repeat(200)}${"]".repeat(200)}}")) {
                guest.raw(byteArrayOf(0, 0, (content.length shr 8).toByte(), content.length.toByte()) + content.toByteArray())
            }
            guest.request("discover", "d1", """"detail":"summary"""")
            assertEquals("d1", guest.expect("response").body.string("requestId"))
        }
    }

    @Test
    fun aStreamThatNeverSaysHelloIsClosedAndPingsCarryTheHostTime(): Unit = Harness(service).use { harness ->
        val config = RuntimeConfig(handshakeMillis = 100, pingMillis = 50)
        Guest(harness, config).use { guest -> assertTrue(runCatching { guest.frames.next() }.getOrNull().let { it == null || it.type == "goodbye" }) }
        Guest(harness, config).use { guest ->
            guest.hello()
            Instant.parse(guest.expect("ping").body.string("time"))
            Thread.sleep(150)
            guest.request("discover", "d1", """"detail":"summary"""")
            assertEquals("ok", guest.expect("response").body.status())
        }
    }
}
