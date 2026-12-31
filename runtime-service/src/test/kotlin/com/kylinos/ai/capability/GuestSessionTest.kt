package com.kylinos.ai.capability

import com.kylinos.ai.capability.connection.GuestSession
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.Frame
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.string
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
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
                // Small buffers, so that a guest that does not read is noticed soon.
                client = Socket().apply { receiveBufferSize = BUFFER; connect(server.localSocketAddress) }
                val accepted = server.accept().apply { sendBufferSize = BUFFER }
                Thread {
                    GuestSession(harness.core, config, "vm-1", FrameReader(accepted.getInputStream()), accepted.getOutputStream(), accepted).run()
                }.start()
            }
            client.soTimeout = 5_000
            frames = FrameReader(client.getInputStream())
        }

        fun send(type: String, body: String, content: ByteArray? = null) =
            Frames.write(client.getOutputStream(), type, BoundedJson.parseObject(body.toByteArray()), content)
        fun raw(bytes: ByteArray) = client.getOutputStream().write(bytes)

        fun hello(): JsonObject {
            send("hello", """{"protocolVersions":["1"],"client":"test"}""")
            return expect("welcome").body
        }

        fun expect(type: String): Frame {
            while (true) {
                val frame = assertPresent(frames.next(), type)
                if (frame.type == type) return frame
            }
        }

        fun request(type: String, id: String, fields: String, session: String? = null, content: ByteArray? = null) = send(
            type,
            """{"requestId":"$id","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}",${session?.let { """"sessionId":"$it",""" }.orEmpty()}$fields}""",
            content,
        )

        override fun close() = client.close()

        private companion object {
            const val BUFFER = 32 * 1024
        }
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
    fun filesTravelNextToTheMessagesAndLetOthersPass(): Unit = Harness(service).use { harness ->
        Guest(harness).use { guest ->
            guest.hello()
            val chunk = ContractLimits.MAX_FILE_CHUNK_BYTES
            val sent = ByteArray(chunk + 1) { (it * 7).toByte() }
            guest.request("writeFile", "w1", """"offset":0""", content = sent.copyOf(chunk))
            val id = guest.expect("response").body["result"]!!.jsonObject.string("fileId")
            guest.request("writeFile", "w2", """"fileId":"$id","offset":$chunk""", content = sent.copyOfRange(chunk, chunk + 1))
            assertEquals("ok", guest.expect("response").body.status())

            val call = """"serviceId":"svc","capabilityId":"read","capabilityVersion":"1.0",$payload"""
            guest.request("call", "c1", """$call,"files":[{"fileId":"$id","name":"a","size":${sent.size}}]""")
            val received = service.next()
            assertArrayEquals(sent, harness.files.behind(received.request.files!!.single()).bytes)
            val content = harness.files.Content(ByteArray(8 * chunk) { (it / chunk).toByte() })
            received.complete { it.files = arrayOf(content.named("b")) }
            val file = guest.expect("response").body["files"]!!.jsonArray.single().jsonObject.string("fileId")

            repeat(8) { guest.request("readFile", "r$it", """"fileId":"$file","offset":${it * chunk}""") }
            eventually("the parts wait, because nobody reads them") { content.reads.get() == 8 }
            guest.request("discover", "d1", """"detail":"summary"""")
            val answers = List(9) { guest.expect("response") }
            assertTrue("the short answer does not wait for all parts", answers.last().body.string("requestId") != "d1")
            for (answer in answers) {
                val number = answer.body.string("requestId")!!.removePrefix("r").toIntOrNull() ?: continue
                assertArrayEquals(ByteArray(chunk) { number.toByte() }, answer.content)
            }
        }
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
