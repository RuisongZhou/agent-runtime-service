package com.kylinos.ai.capability.devicetests

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import com.kylinos.ai.capability.client.CallFile
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.RuntimeFile
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.sha256
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Files between real processes and through real descriptors. */
class FilesTest {
    @get:Rule
    val device = CleanDevice("alpha", "raw")

    /** The system tells a Runtime that nobody uses late about new packages. */
    @Before
    fun waitForTheServices() = TestApp("setup").use { app ->
        eventually("the Services are listed") { app.services().keys.containsAll(listOf("fixture.alpha", "fixture.raw")) }
    }

    private val chunk = ContractLimits.MAX_FILE_CHUNK_BYTES
    private val sizes = listOf(0, 1, chunk - 1, chunk, chunk + 1, 64 * 1024 * 1024)

    private fun TestApp.bytes(file: RuntimeFile) = sdk.openFile(file).use { it.readBytes() }
    private fun local(name: String, bytes: ByteArray) = File(Device.context.cacheDir, name).also { it.writeBytes(bytes) }
    private fun RuntimeResponse.received(parameter: String) = (data!!.jsonObject.getValue(parameter) as JsonArray).map { it.jsonObject }

    @Test
    fun filesOfAServiceReachAndroidAndGuestUnchanged() = TestApp().use { app ->
        TestGuest().use { guest ->
            for (size in sizes) {
                val local = app.call("alpha", "file.get", """{"bytes":$size}""", timeout = 60_000)
                val file = local.files.single()
                assertEquals(RuntimeFile(file.fileId, "file.bin", size.toLong(), writable = false), file)
                assertEquals("$size bytes", local.field("sha256"), sha256(app.bytes(file)))

                val remote = guest.call("alpha", "file.get", """{"bytes":$size,"memory":true}""", timeout = 60_000)
                assertEquals("application/octet-stream", remote.files.single().mimeType)
                assertEquals("$size bytes", remote.field("sha256"), sha256(guest.download(remote.files.single())))
            }
        }
    }

    @Test
    fun filesOfAndroidAndGuestReachAServiceUnchanged() = TestApp().use { app ->
        TestGuest().use { guest ->
            for (size in sizes) {
                val bytes = ByteArray(size) { (it * 7 % 253).toByte() }
                val file = local("local.bin", bytes)
                val expected = json("""{"name":"local.bin","mimeType":"application/x-test","size":$size,"sha256":"${sha256(bytes)}"}""").toString()
                val local = app.call("alpha", "file.put", """{"doc":"local.bin"}""", timeout = 60_000, files = listOf(CallFile(file, "application/x-test")))
                assertEquals(expected, local.received("doc").single().toString())

                val id = guest.upload(bytes)
                val extra = ""","files":[{"fileId":"$id","name":"local.bin","size":$size,"mimeType":"application/x-test"}]"""
                val remote = guest.call("alpha", "file.put", """{"more":["local.bin"]}""", extra = extra, timeout = 60_000)
                assertEquals(expected, remote.received("more").single().toString())
                assertAnswer("error FILE_UNAVAILABLE not_started", guest.call("alpha", "file.put", """{"more":["local.bin"]}""", extra = extra))
            }
        }
    }

    @Test
    fun aFileInSharedStorageSaysWhereItIs(): Unit = TestApp().use { app ->
        val name = "ars-${System.nanoTime()}.bin"
        val answer = app.call("alpha", "file.get", """{"bytes":1000,"public":true,"name":"$name"}""")
        val file = answer.files.single()
        assertEquals("Download/$name", file.publicPath)
        assertEquals(answer.field("sha256"), sha256(app.bytes(file)))
        assertNull("a private file does not", app.call("alpha", "file.get", """{"bytes":1}""").files.single().publicPath)
        assertEquals("", Device.shell("rm /sdcard/Download/$name"))
    }

    @Test
    fun onlyAWritableFileCanBeChanged() = TestApp().use { app ->
        val writable = app.call("alpha", "file.get", """{"bytes":10,"writable":true}""").files.single()
        assertTrue(writable.writable)
        ParcelFileDescriptor.AutoCloseOutputStream(app.sdk.openFileDescriptor(writable)).use {
            it.channel.truncate(0)
            it.write("changed by the caller".toByteArray())
        }
        val now = app.call("alpha", "file.get")
        assertEquals("the Service has the new content", sha256("changed by the caller".toByteArray()), now.field("sha256"))

        val fixed = now.files.single()
        ParcelFileDescriptor.AutoCloseOutputStream(app.sdk.openFileDescriptor(fixed)).use { output ->
            assertThrows(IOException::class.java) { output.write(1) }
        }
        TestGuest().use { guest ->
            val id = guest.call("alpha", "file.get", """{"writable":true}""").files.single().fileId
            assertAnswer("error FILE_UNAVAILABLE not_started", guest.write(byteArrayOf(1), fileId = id))
        }
    }

    @Test
    fun aFileEndsWithItsServiceAndItsConnectionButNotForWhoOpenedIt() {
        val file = TestApp().use { app ->
            val file = app.call("alpha", "file.get", """{"bytes":100000}""").files.single()
            app.sdk.openFile(file).use { opened ->
                TestApp("other").use { other -> assertThrows(IOException::class.java) { other.sdk.openFile(file) } }
                Device.uninstall("alpha")
                eventually("the Runtime let go of the file") { runCatching { app.sdk.openFile(file).close() }.exceptionOrNull() is IOException }
                assertEquals("an open stream goes on", 100_000, opened.readBytes().size)
            }
            Device.install("alpha")
            eventually("back") { "fixture.alpha" in app.services() }
            app.call("alpha", "file.get", """{"bytes":1}""").files.single()
        }
        TestApp().use { app ->
            assertThrows(IOException::class.java) { app.sdk.openFile(file) }
            eventually("nothing is left") { Device.dumpRuntime().contains(" files=0") }
        }
    }

    @Test
    fun callsAndEventsGoOnWhileLargeFilesAreTransferred() = TestGuest().use { guest ->
        val large = guest.call("alpha", "file.get", """{"bytes":67108864,"memory":true}""", timeout = 60_000).files.single()
        val stop = AtomicBoolean()
        val moved = AtomicLong()
        val part = ByteArray(chunk)
        // As many as one connection may have under way.
        val transfers = List(8) { number ->
            CompletableFuture.runAsync({
                var offset = number * chunk.toLong()
                while (!stop.get()) {
                    if (number < 4) guest.read(large.fileId, offset) else assertOk(guest.write(part))
                    moved.addAndGet(chunk.toLong())
                    offset = (offset + 4L * chunk) % large.size
                }
            }, Executors.newSingleThreadExecutor())
        }
        val started = System.nanoTime()
        assertOk(guest.call("alpha", "watch", """{"intervalMillis":5,"count":500}"""))
        val times = List(40) {
            val before = System.nanoTime()
            assertOk(guest.call("alpha", "echo"))
            val (id, running) = guest.start("alpha", "work", """{"millis":20000}""")
            eventually("cancelled") { guest.cancel(id) }
            assertEquals("CANCELLED", running.get(5, TimeUnit.SECONDS).error!!.code)
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before)
        }.sorted()
        assertEquals("no event is missing", (1L..500L).toList(), List(500) { guest.notice("event").body.text("sequence").toLong() })
        assertEquals("COMPLETED", guest.notice("subscriptionClosed").body.text("reason"))
        val rate = moved.get() * 1_000 / (System.nanoTime() - started)
        stop.set(true)
        transfers.forEach { it.get(10, TimeUnit.SECONDS) }
        Log.i("FilesTest", "$rate MB/s meanwhile, call and cancellation: median ${times[20]} ms, longest ${times.last()} ms")
        assertTrue("the longest took ${times.last()} ms", times.last() < 1_000)
    }

    @Test
    fun descriptorsThatAreNoFilesAreRefused() = TestApp().use { app ->
        val kinds = listOf("pipe", "socket", "directory", "device", "read-only", "read-write", "missing")
        kinds.forEachIndexed { index, kind ->
            val call = app.start("raw", "read")
            eventually("dispatched") { Device.control("raw", "raw.received").getStringArrayList("holds")!!.size == index + 1 }
            Device.control("raw", "raw.complete", "$index", Bundle().apply { putString("file", kind) })
            assertAnswer("unknown INVALID_SERVICE_RESPONSE", call.await())
        }
        val pipe = ParcelFileDescriptor.createPipe()
        assertAnswer("error INVALID_REQUEST not_started", app.call("alpha", "file.put", """{"doc":"a.bin"}""", files = listOf(CallFile("a.bin", pipe[0]))))
        pipe[1].close()
        assertAnswer("error INVALID_REQUEST not_started", app.call("alpha", "file.put", """{"doc":"a.bin"}"""))
    }

    @Test
    fun descriptorsDoNotPileUp() = TestApp("observer").use { _ ->
        val file = local("small.bin", ByteArray(1_000))
        val round = {
            TestApp().use { app ->
                TestGuest().use { guest ->
                    // More than one connection may keep, so the oldest are closed on the way.
                    repeat(100) { assertEquals(1_000, app.bytes(app.call("alpha", "file.get", """{"bytes":1000}""").also(::assertOk).files.single()).size) }
                    repeat(50) { assertOk(app.call("alpha", "file.put", """{"doc":"small.bin"}""", files = listOf(CallFile(file)))) }
                    repeat(50) { guest.upload(ByteArray(1_000)) }
                    repeat(50) { app.call("alpha", "nothing", files = listOf(CallFile(file))) }
                }
            }
            eventually("the files are closed") { Device.dumpRuntime().contains(" files=0") }
            Runtime.getRuntime().gc()
        }
        round()
        TimeUnit.SECONDS.sleep(1)
        val before = Device.descriptors()
        val ownBefore = File("/proc/self/fd").list()!!.size
        repeat(3) { round() }
        eventually("the Runtime has no more descriptors than before ($before, now ${Device.descriptors()})") { Device.descriptors() <= before + 10 }
        val own = File("/proc/self/fd").list()!!.size
        assertTrue("the client keeps none: $ownBefore, now $own", own <= ownBefore + 10)
    }
}
