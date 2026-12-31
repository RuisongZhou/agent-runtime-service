package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.CallerPolicy
import com.kylinos.ai.capability.spi.AttachedFile
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Files that Services return and callers upload or hand over. */
class FileTest {
    private val service = FakeService("svc", capability("make"), capability("save"))
    private val other = FakeService("other", capability("make"))
    private val chunk = ContractLimits.MAX_FILE_CHUNK_BYTES

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    private fun FakeService.Received.returning(vararg files: AttachedFile?, status: String = "ok") = complete(status = status) {
        @Suppress("UNCHECKED_CAST")
        it.files = files as Array<AttachedFile>
    }

    private fun JsonObject.files() = this["files"]?.jsonArray.orEmpty().map { it.jsonObject }

    private fun TestClient.obtain(service: FakeService, vararg files: AttachedFile): List<String> {
        val call = call(service.serviceId, "make")
        service.next().returning(*files)
        return answer(call).files().map { it.string("fileId")!! }
    }

    private fun TestClient.read(file: String, offset: Long = 0): Pair<JsonObject, ByteArray?> {
        val id = send(Operation.READ_FILE, fields = """{"fileId":"$file","offset":$offset}""")
        return answer(id) to channel.contents[id]
    }

    private fun TestClient.write(content: ByteArray, file: String? = null, offset: Long = 0): JsonObject =
        answer(send(Operation.WRITE_FILE, fields = """{${file?.let { """"fileId":"$it",""" }.orEmpty()}"offset":$offset}""", content = content))

    private fun JsonObject.fileId() = this["result"]!!.jsonObject.string("fileId")!!

    private fun TestClient.save(vararg files: Triple<String, String, Int>): String = call(
        "svc", "save", extra = files.joinToString(",", ""","files":[""", "]") { (id, name, size) -> """{"fileId":"$id","name":"$name","size":$size}""" },
    )

    /** Like an app over Binder. */
    private fun TestClient.hand(harness: Harness, vararg files: AttachedFile, service: String = "svc"): String {
        val id = "bound-${System.nanoTime()}"
        val request = """{"requestId":"$id","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}","serviceId":"$service","capabilityId":"save","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}}"""
        harness.core.submit(connection, Operation.CALL, request.toByteArray(), files)
        return id
    }

    private fun assertUnavailable(answer: Pair<JsonObject, ByteArray?>) {
        assertEquals("FILE_UNAVAILABLE", answer.first.code())
        assertNull(answer.second)
    }

    @Test
    fun aReturnedFileIsReadInPartsUntilItsEnd(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        for (size in listOf(0, 1, chunk, chunk + 1, 3 * chunk - 1)) {
            val content = harness.files.Content(bytes(size))
            val call = client.call("svc", "make")
            service.next().returning(content.named("报告.pdf") { mimeType = "application/pdf"; publicPath = "Download/报告.pdf" })
            val file = client.answer(call).files().single()
            assertEquals("报告.pdf application/pdf Download/报告.pdf", "${file.string("name")} ${file.string("mimeType")} ${file.string("publicPath")}")
            assertEquals("$size false", "${file["size"]} ${file["writable"]}")

            var read = ByteArray(0)
            do {
                val (answer, part) = client.read(file.string("fileId")!!, read.size.toLong())
                assertEquals("ok", answer.status())
                read += part!!
                val eof = (answer["result"]!!.jsonObject["eof"] as JsonPrimitive).content.toBoolean()
                assertEquals(read.size == size, eof)
            } while (!eof)
            assertArrayEquals(content.bytes, read)
            assertEquals("INVALID_REQUEST", client.read(file.string("fileId")!!, size + 1L).first.code())
        }
    }

    @Test
    fun anAppGetsACopyOfTheDescriptor(): Unit = Harness(service).use { harness ->
        val app = harness.local()
        val content = harness.files.Content(bytes(10), writable = true)
        val file = app.obtain(service, content.named("a")).single()
        assertNotNull(harness.core.openFile(app.connection, file))
        assertNotNull("as often as it likes", harness.core.openFile(app.connection, file))
        assertEquals(2, content.copies.get())
        assertNull(harness.core.openFile(app.connection, "file-0"))
        assertNull("another connection", harness.core.openFile(harness.local("b").connection, file))
        assertFalse(content.closed)
    }

    @Test
    fun filesThatBreakTheContractAreNotPassedOn(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        fun content(writable: Boolean = false, regular: Boolean = true) = harness.files.Content(bytes(1), writable, regular)
        val cases = mapOf<String, () -> List<AttachedFile?>>(
            "too many" to { (0..ContractLimits.MAX_FILES).map { content().named("f$it") } },
            "the same name" to { listOf(content().named("a"), content().named("a")) },
            "a path as name" to { listOf(content().named("../a")) },
            "a public path that leaves its directory" to { listOf(content().named("a") { publicPath = "Download/../a" }) },
            "a pipe" to { listOf(content(regular = false).named("a")) },
            "more access than declared" to { listOf(content(writable = true).named("a") { writable = false }) },
            "less access than declared" to { listOf(content().named("a"), content().named("b") { writable = true }) },
            "no content" to { listOf(content().named("a"), AttachedFile().also { it.name = "b" }) },
            "nothing" to { listOf(null) },
        )
        for ((name, files) in cases) {
            val call = client.call("svc", "make")
            service.next().returning(*files().toTypedArray())
            val answer = client.answer(call)
            assertEquals(name, "unknown INVALID_SERVICE_RESPONSE", "${answer.status()} ${answer.code()}")
            assertTrue(name, answer.files().isEmpty())
            eventually("$name is closed") { harness.files.open() == 0 }
        }
    }

    @Test
    fun filesBelongToOneConnectionAndEndWithIt(): Unit = Harness(service).use { harness ->
        val first = harness.guest()
        val second = harness.guest()
        val content = harness.files.Content(bytes(1))
        val file = first.obtain(service, content.named("a")).single()
        assertUnavailable(second.read(file))
        assertEquals("ok", first.read(file).first.status())
        first.close()
        eventually("the file is closed") { content.closed }
        assertUnavailable(second.read(file))
    }

    @Test
    fun withdrawingAServiceClosesItsFilesOnly() {
        val withdrawn = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val policy = CallerPolicy { _, _, entry, _ -> entry.serviceId !in withdrawn }
        Harness(service, other, policy = policy).use { harness ->
            val client = harness.guest()
            val kept = harness.files.Content(bytes(1))
            val lost = harness.files.Content(bytes(1))
            val keptId = client.obtain(other, kept.named("a")).single()
            val lostId = client.obtain(service, lost.named("a")).single()
            val late = client.call("svc", "make")
            val invocation = service.next()

            withdrawn += "svc"
            harness.core.policyChanged("guest:vm", setOf("svc"))
            assertTrue(lost.closed)
            assertUnavailable(client.read(lostId))
            assertEquals("ok", client.read(keptId).first.status())

            // The call may finish, but what it returns now is not available any more.
            val lateContent = harness.files.Content(bytes(1))
            invocation.returning(lateContent.named("b"))
            assertUnavailable(client.read(client.answer(late).files().single().string("fileId")!!))
            assertTrue(lateContent.closed)

            harness.uninstall(other)
            eventually("the files of a removed Service are closed") { kept.closed }
        }
    }

    @Test
    fun filesSurviveTheProcessOfTheirService(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        val file = client.obtain(service, harness.files.Content(bytes(3)).named("a")).single()
        service.die()
        assertArrayEquals(bytes(3), client.read(file).second)
    }

    @Test
    fun filesThatNobodyWaitsForAreClosed(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        val call = client.call("svc", "make", timeoutMillis = 100)
        val late = service.next()
        assertEquals("unknown", client.answer(call).status())
        late.returning(harness.files.Content(bytes(1)).named("a"))
        eventually("a late file is closed") { harness.files.open() == 0 }

        client.call("svc", "make")
        val repeated = service.next()
        repeated.complete()
        repeated.returning(harness.files.Content(bytes(1)).named("a"))
        assertEquals("a second answer", 0, harness.files.open())

        client.call("svc", "make")
        val orphan = service.next()
        client.close()
        orphan.returning(harness.files.Content(bytes(1)).named("a"))
        eventually("the file of a closed connection is closed") { harness.files.open() == 0 }
    }

    @Test
    fun aFileSystemThatDoesNotAnswerOnlyStopsItsOwnService() {
        val config = RuntimeConfig(fileTimeoutMillis = 200)
        Harness(service, other, config = config).use { harness ->
            val client = harness.guest()
            val stuck = harness.files.Content(bytes(1))
            val goOn = CountDownLatch(1)
            val stuckId = client.obtain(service, stuck.named("a")).single()
            val good = client.obtain(other, harness.files.Content(bytes(1)).named("a")).single()
            stuck.gate = goOn
            val reads = List(4) { client.send(Operation.READ_FILE, fields = """{"fileId":"$stuckId","offset":0}""") }
            assertEquals("ok", client.read(good).first.status())
            reads.forEach { assertEquals("FILE_UNAVAILABLE", client.answer(it).code()) }

            // Neither do results of this Service wait forever, nor those of another one.
            val hidden = client.call("svc", "make")
            service.next().returning(harness.files.Content(bytes(1)).named("b"))
            assertEquals("INVALID_SERVICE_RESPONSE", client.answer(hidden).code())
            assertEquals(1, client.obtain(other, harness.files.Content(bytes(1)).named("b")).size)

            client.close()
            assertFalse("still in use", stuck.closed)
            goOn.countDown()
            eventually("everything is closed") { harness.files.open() == 0 }
        }
    }

    @Test
    fun aFileThatBecameShorterIsNotAvailable(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        val content = harness.files.Content(bytes(10))
        val file = client.obtain(service, content.named("a")).single()
        content.bytes = bytes(20)
        assertEquals("the size that was told", 10, client.read(file).second!!.size)
        content.bytes = bytes(5)
        assertUnavailable(client.read(file))
    }

    @Test
    fun theOldestFilesGoFirst() {
        Harness(service, config = RuntimeConfig(maxFilesPerConnection = 3, maxFiles = 5, fileIdleMillis = 400)).use { harness ->
            val client = harness.guest()
            val contents = List(4) { harness.files.Content(bytes(1)) }
            val ids = contents.take(3).map { client.obtain(service, it.named("a")).single() }
            client.read(ids[0])
            client.obtain(service, contents[3].named("a"))
            assertEquals("the one that was not read", listOf(false, true, false, false), contents.map { it.closed })

            val more = harness.guest()
            repeat(3) { more.obtain(service, harness.files.Content(bytes(1)).named("a")) }
            assertEquals("the limit of the platform", listOf(false, true, true, false), contents.map { it.closed })
            eventually("unused files are closed") { harness.files.open() == 0 }
        }
    }

    @Test
    fun anUploadReachesTheServiceAndEndsWithTheAnswer(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        val content = bytes(2 * chunk + 5)
        val id = client.write(content.copyOfRange(0, chunk)).fileId()
        // The other parts can come in any order.
        assertEquals(id, client.write(content.copyOfRange(2 * chunk, content.size), id, 2L * chunk).fileId())
        client.write(content.copyOfRange(chunk, 2 * chunk), id, chunk.toLong())
        val empty = client.write(ByteArray(0)).fileId()
        assertUnavailable(client.read(id))

        val call = client.save(Triple(id, "a.docx", content.size), Triple(empty, "b", 0))
        val received = service.next()
        val files = received.request.files.toList()
        assertEquals(listOf("a.docx", "b"), files.map { it.name })
        assertArrayEquals(content, harness.files.behind(files[0]).bytes)
        assertFalse(files[0].writable)
        assertEquals("open while the Service works", 2, harness.files.open())
        assertEquals("only once", "FILE_UNAVAILABLE", client.answer(client.save(Triple(id, "a.docx", content.size))).code())
        received.complete()
        assertEquals("ok", client.answer(call).status())
        eventually("everything is closed") { harness.files.open() == 0 }
    }

    @Test
    fun aCallWithoutItsCompleteFilesIsNotStarted(): Unit = Harness(service).use { harness ->
        val client = harness.guest()
        fun refused(file: Triple<String, String, Int>, from: TestClient = client) = from.answer(from.save(file)).let { "${it.code()} ${it.execution()}" }
        assertEquals("FILE_UNAVAILABLE not_started", refused(Triple("file-0", "a", 1)))
        assertEquals("another connection", "FILE_UNAVAILABLE not_started", refused(Triple(client.write(bytes(1)).fileId(), "a", 1), harness.guest()))
        assertEquals("another size", "INVALID_REQUEST not_started", refused(Triple(client.write(bytes(2)).fileId(), "a", 1)))
        val hole = client.write(bytes(1)).fileId()
        client.write(bytes(1), hole, 2)
        assertEquals("a missing part", "INVALID_REQUEST not_started", refused(Triple(hole, "a", 3)))
        val returned = client.obtain(service, harness.files.Content(bytes(1)).named("a")).single()
        assertEquals("a file of a Service", "FILE_UNAVAILABLE not_started", refused(Triple(returned, "a", 1)))
        assertUnavailable(client.write(bytes(1), "file-0") to null)

        val unused = client.write(bytes(1)).fileId()
        val gone = client.answer(client.call("nobody", "save", extra = ""","files":[{"fileId":"$unused","name":"a","size":1}]"""))
        assertEquals("CAPABILITY_UNAVAILABLE", gone.code())
        assertEquals("only the first call was real", 1, service.invokeCount.get())
        client.close()
        eventually("everything is closed") { harness.files.open() == 0 }
    }

    @Test
    fun uploadsAreLimitedAndTheirSpaceComesBack() {
        val config = RuntimeConfig(maxUploadBytes = 100, maxUploadBytesPerConnection = 150, maxUploadBytesTotal = 200)
        Harness(service, config = config).use { harness ->
            val first = harness.guest()
            val second = harness.guest()
            assertEquals("one file", "RESOURCE_EXHAUSTED", first.write(bytes(101)).code())
            assertEquals("far away", "RESOURCE_EXHAUSTED", first.write(bytes(1), offset = Long.MAX_VALUE).code())
            assertEquals("far away, but within the number", "RESOURCE_EXHAUSTED", first.write(bytes(1), offset = 100).code())
            val used = first.write(bytes(100)).fileId()
            first.write(bytes(50))
            assertEquals("one connection", "RESOURCE_EXHAUSTED", first.write(bytes(1)).code())
            val growing = second.write(bytes(50)).fileId()
            assertEquals("all together", "RESOURCE_EXHAUSTED", second.write(bytes(1)).code())

            val call = first.save(Triple(used, "a", 100))
            val received = service.next()
            assertEquals("a call under way counts", "RESOURCE_EXHAUSTED", second.write(bytes(1)).code())
            received.complete()
            first.answer(call)
            eventually("its space is free") { second.write(bytes(50)).status() == "ok" }

            // Too much ends the file, and with it everything it occupied.
            assertEquals("RESOURCE_EXHAUSTED", second.write(bytes(51), growing, 50).code())
            assertEquals("FILE_UNAVAILABLE", second.write(bytes(1), growing, 50).code())
            assertEquals("ok", second.write(bytes(100)).status())

            first.close()
            second.close()
            eventually("everything is closed") { harness.files.open() == 0 }
            val next = harness.guest()
            assertEquals(listOf("ok", "ok"), listOf(next.write(bytes(100)), next.write(bytes(50))).map { it.status() })
        }
    }

    @Test
    fun filesOfAnAppAreCheckedAndHandedOver(): Unit = Harness(service).use { harness ->
        val app = harness.local()
        val content = harness.files.Content(bytes(3))
        val call = app.hand(harness, content.named("a"))
        val received = service.next()
        assertEquals(content, harness.files.behind(received.request.files.single()))
        received.complete()
        assertEquals("ok", app.answer(call).status())
        eventually("it is closed") { content.closed }

        for (file in listOf(
            harness.files.Content(bytes(1), regular = false).named("a"), harness.files.Content(bytes(1), writable = true).named("a") { writable = false },
            harness.files.Content(bytes(1)).named("a/b"),
        )) assertEquals("INVALID_REQUEST not_started", app.answer(app.hand(harness, file)).let { "${it.code()} ${it.execution()}" })
        assertEquals("CAPABILITY_UNAVAILABLE", app.answer(app.hand(harness, harness.files.Content(bytes(1)).named("a"), service = "nobody")).code())
        harness.core.submit(app.connection, Operation.CALL, "not JSON".toByteArray(), arrayOf(harness.files.Content(bytes(1)).named("a")))
        eventually("everything is closed") { harness.files.open() == 0 }
        assertEquals(1, service.invokeCount.get())
    }

    @Test
    fun filesOfRequestsThatAreNeverHandledAreClosed(): Unit = Harness(service).use { harness ->
        val app = harness.local()
        val refresh = harness.Refresh()
        app.hand(harness, harness.files.Content(bytes(1)).named("a"))
        app.settle()
        app.close()
        app.hand(harness, harness.files.Content(bytes(1)).named("a"))
        eventually("they are closed") { harness.files.open() == 0 }
        refresh.resume()
        assertEquals(0, service.invokeCount.get())
    }

    @Test
    fun aCancelledCallDoesNotWaitForTheFilesOfItsCaller(): Unit = Harness(service).use { harness ->
        val app = TestClient(harness, Caller("android:u0:app", Caller.Kind.LOCAL, diagnostics = true))
        val stuck = harness.files.Content(bytes(1)).also { it.gate = CountDownLatch(1) }
        val call = app.hand(harness, stuck.named("a"))
        assertTrue(app.answer(app.cancel(call)).accepted())
        assertEquals("CANCELLED", app.answer(call).code())
        stuck.gate!!.countDown()
        eventually("it is closed") { stuck.closed }
        assertEquals(0, service.invokeCount.get())
    }

    @Test
    fun filesDoNotTakeThePlacesOfCancellations() {
        val config = RuntimeConfig(maxFileOperationsPerConnection = 2, maxControlPerConnection = 1)
        Harness(service, config = config).use { harness ->
            val client = harness.guest()
            val content = harness.files.Content(bytes(1))
            val file = client.obtain(service, content.named("a")).single()
            content.gate = CountDownLatch(1)
            val reads = List(2) { client.send(Operation.READ_FILE, fields = """{"fileId":"$file","offset":0}""") }
            assertEquals("RESOURCE_EXHAUSTED", client.read(file).first.code())
            val call = client.call("svc", "make")
            service.next()
            assertTrue(client.answer(client.cancel(call)).accepted())
            content.gate!!.countDown()
            reads.forEach { assertEquals("ok", client.answer(it).status()) }
        }
    }
}
