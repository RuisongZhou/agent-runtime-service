package dev.moss.runtime.android

import android.net.LocalServerSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import dev.moss.runtime.RuntimeConfig
import dev.moss.runtime.RuntimeCore
import dev.moss.runtime.api.IGuestChannels
import dev.moss.runtime.connection.GuestSession
import dev.moss.runtime.contract.EnvelopeCodec
import dev.moss.runtime.contract.FrameReader
import dev.moss.runtime.contract.Frames
import dev.moss.runtime.contract.string
import dev.moss.runtime.observe.Telemetry
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Accepts connected guest streams from host components that manage virtual machines. The Runtime
 * neither starts nor stops a machine. It only notices when a stream opens or ends.
 */
class GuestEndpoint(private val core: RuntimeCore, private val config: RuntimeConfig, private val telemetry: Telemetry) : IGuestChannels.Stub() {
    private val sessions = AtomicInteger()

    /** Protected by the permission of the exporting component. */
    override fun attach(guestId: String?, channel: ParcelFileDescriptor?) {
        requireNotNull(channel) { "channel is required" }
        require(guestId != null && EnvelopeCodec.isValidId(guestId)) { "guestId is invalid" }
        val input = ParcelFileDescriptor.AutoCloseInputStream(channel)
        val output = ParcelFileDescriptor.AutoCloseOutputStream(channel)
        start("guest-$guestId", channel) { serve(guestId, FrameReader(input.buffered()), output, channel) }
    }

    /**
     * Local alternative to [attach] for native gateways: they connect to an abstract socket and name
     * the guest in the first frame. Only root and system processes are accepted.
     */
    fun listen(name: String) {
        val server = LocalServerSocket(name)
        Thread({
            while (true) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    telemetry.failure("guest_accept", e)
                    return@Thread
                }
                if (socket.peerCredentials.uid !in TRUSTED_GATEWAY_UIDS) {
                    telemetry.event("guest_refused", "uid" to socket.peerCredentials.uid)
                    socket.close()
                    continue
                }
                start("guest-gateway", socket) {
                    val frames = FrameReader(socket.inputStream.buffered())
                    val guestId = frames.next()?.takeIf { it.type == Frames.GUEST }?.body?.string("guestId")
                    if (guestId != null && EnvelopeCodec.isValidId(guestId)) serve(guestId, frames, socket.outputStream, socket)
                }
            }
        }, "guest-listener").apply { isDaemon = true }.start()
        telemetry.event("guest_endpoint_ready", "socket" to name)
    }

    private fun serve(guestId: String, frames: FrameReader, output: OutputStream, stream: Closeable) =
        GuestSession(core, config, guestId, frames, output, stream).run()

    private fun start(name: String, stream: Closeable, action: () -> Unit) {
        if (sessions.incrementAndGet() > MAX_SESSIONS) {
            sessions.decrementAndGet()
            telemetry.event("guest_refused", "reason" to "too many sessions")
            stream.close()
            return
        }
        Thread({
            try {
                action()
            } catch (e: IOException) {
                telemetry.event("guest_stream_failed", "reason" to e.javaClass.simpleName)
            } finally {
                stream.close()
                sessions.decrementAndGet()
            }
        }, name).apply { isDaemon = true }.start()
    }

    private companion object {
        const val MAX_SESSIONS = 8
        val TRUSTED_GATEWAY_UIDS = setOf(Process.ROOT_UID, Process.SYSTEM_UID)
    }
}
