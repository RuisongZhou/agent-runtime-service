package com.kylinos.ai.capability.devicetests

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.api.IGuestChannels
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.Frame
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.RuntimeFile
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.toUtf8
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Speaks the guest protocol over a socket pair handed to the Runtime, the way a virtual machine host
 * hands over a vsock. It proves the guest path of the Runtime, not a virtual machine.
 */
class TestGuest(private val guestId: String = "test-vm") : AutoCloseable {
    private val pair = ParcelFileDescriptor.createReliableSocketPair()
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(pair[0])
    private val frames = FrameReader(ParcelFileDescriptor.AutoCloseInputStream(pair[0].dup()).buffered())
    private val answers = LinkedBlockingQueue<RuntimeResponse>()
    private val waiting = HashMap<String, CompletableFuture<RuntimeResponse>>()
    val notices = LinkedBlockingQueue<Frame>()

    /** Parts of files by request. */
    private val parts = ConcurrentHashMap<String, ByteArray>()

    /** Tests set this to false to be a slow subscriber. */
    @Volatile
    var acknowledge = true

    private val channels = CompletableFuture<IGuestChannels>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            channels.complete(IGuestChannels.Stub.asInterface(service))
        }

        override fun onServiceDisconnected(name: ComponentName) = Unit
    }

    init {
        val intent = Intent(ContractNames.ACTION_GUEST_CHANNELS).setPackage(RUNTIME)
        check(Device.context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) { "guest channels are not available" }
        channels.get(10, TimeUnit.SECONDS).attach(guestId, pair[1])
        pair[1].close()
        send(Frames.HELLO, """{"protocolVersions":["1"],"encodings":["protobuf"],"client":"test-guest"}""")
        check(frames.next()!!.type == Frames.WELCOME)
        Thread(::read, "test-guest").apply { isDaemon = true }.start()
    }

    private fun read() {
        try {
            while (true) {
                val frame = frames.next() ?: break
                when (frame.type) {
                    Frames.RESPONSE -> {
                        val response = EnvelopeCodec.decodeResponse(frame.body.toUtf8())
                        frame.part?.let { parts[response.requestId] = it.toByteArray() }
                        synchronized(waiting) { waiting.remove(response.requestId) }?.complete(response) ?: answers.add(response)
                    }
                    Frames.PING -> send(Frames.PONG, "{}")
                    else -> {
                        notices += frame
                        if (frame.type == Frames.EVENT && acknowledge) {
                            send(Frames.ACK_EVENTS, """{"serviceId":"${frame.body.text("serviceId")}","subscriptionId":"${frame.body.text("subscriptionId")}","count":1}""")
                        }
                    }
                }
            }
        } catch (e: IOException) {
            // The test closed the stream or the Runtime was stopped.
        }
        notices += Frame("ended", JsonObject(emptyMap()))
    }

    private fun send(type: String, body: String, part: ByteArray? = null) = synchronized(output) {
        Frames.write(output, type, BoundedJson.parseObject(body.toByteArray()), part)
    }

    fun request(type: String, fields: String, session: String? = null, id: String = UUID.randomUUID().toString(), timeout: Long = 10_000, part: ByteArray? = null): Pair<String, CompletableFuture<RuntimeResponse>> {
        val future = CompletableFuture<RuntimeResponse>()
        synchronized(waiting) { waiting[id] = future }
        val context = session?.let { """"sessionId":"$it",""" }.orEmpty()
        send(type, """{"requestId":"$id","protocolVersion":"1","deadline":"${Instant.now().plusMillis(timeout)}",$context$fields}""", part)
        return id to future
    }

    fun start(service: String, capability: String, input: String = "{}", session: String? = null, extra: String = "", timeout: Long = 10_000) = request(
        "call",
        """"serviceId":"fixture.$service","capabilityId":"$capability","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":$input}$extra""",
        session, timeout = timeout,
    )

    fun call(service: String, capability: String, input: String = "{}", session: String? = null, extra: String = "", timeout: Long = 10_000): RuntimeResponse =
        start(service, capability, input, session, extra, timeout).second.get(70, TimeUnit.SECONDS)

    fun discover(fields: String = """"detail":"summary""""): RuntimeResponse = request("discover", fields).second.get(10, TimeUnit.SECONDS)

    /** One part, and whether it was the last one. */
    fun read(fileId: String, offset: Long): Pair<ByteArray, Boolean> = startRead(fileId, offset).get(10, TimeUnit.SECONDS)

    fun startRead(fileId: String, offset: Long): CompletableFuture<Pair<ByteArray, Boolean>> {
        val (id, future) = request("readFile", """"fileId":"$fileId","offset":$offset""")
        return future.thenApply { response ->
            assertOk(response)
            parts.remove(id)!! to response.result!!.text("eof").toBoolean()
        }
    }

    fun write(part: ByteArray, offset: Long = 0, fileId: String? = null): RuntimeResponse =
        request("writeFile", """${fileId?.let { """"fileId":"$it",""" }.orEmpty()}"offset":$offset""", part = part).second.get(10, TimeUnit.SECONDS)

    /** The whole file, part by part. */
    fun download(file: RuntimeFile): ByteArray {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val (part, last) = read(file.fileId, bytes.size().toLong())
            bytes.write(part)
            if (last) return bytes.toByteArray()
        }
    }

    fun upload(bytes: ByteArray): String {
        var id: String? = null
        var offset = 0
        do {
            val part = bytes.copyOfRange(offset, (offset + ContractLimits.MAX_FILE_CHUNK_BYTES).coerceAtMost(bytes.size))
            id = write(part, offset.toLong(), id).also(::assertOk).result!!.text("fileId")
            offset += part.size
        } while (offset < bytes.size)
        return id
    }

    fun cancel(requestId: String, session: String? = null): Boolean =
        request("cancel", """"targetRequestId":"$requestId"""", session).second.get(10, TimeUnit.SECONDS)
            .let { (it.result!!.getValue("cancelAccepted") as JsonPrimitive).content.toBoolean() }

    fun notice(type: String, seconds: Long = 10): Frame {
        while (true) {
            val frame = checkNotNull(notices.poll(seconds, TimeUnit.SECONDS)) { "no $type arrived" }
            if (frame.type == type) return frame
            check(frame.type != "ended") { "the stream ended before $type" }
        }
    }

    /** Ends the stream like a virtual machine that was stopped. */
    override fun close() {
        android.system.Os.shutdown(pair[0].fileDescriptor, android.system.OsConstants.SHUT_RDWR)
        output.close()
        Device.context.unbindService(connection)
    }
}
