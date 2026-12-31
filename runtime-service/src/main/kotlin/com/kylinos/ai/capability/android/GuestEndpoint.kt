package com.kylinos.ai.capability.android

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.api.IGuestChannels
import com.kylinos.ai.capability.connection.AgentGate
import com.kylinos.ai.capability.connection.GuestSession
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.FrameReader
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.GUEST_UID
import com.kylinos.ai.capability.policy.Pairings
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * Accepts streams of virtual machines, from the network between them and the host or from host components
 * that manage them. The Runtime neither starts nor stops a machine. It only notices when a stream opens or ends.
 */
class GuestEndpoint internal constructor(
    private val core: RuntimeCore,
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    pairings: Pairings,
) : IGuestChannels.Stub() {
    private val agents = AgentGate(core, config, telemetry, pairings)
    private val sessions = AtomicInteger()
    private val streams = HashMap<String, ArrayDeque<Closeable>>()

    fun connectedGuests(): Map<String, Int> = synchronized(streams) { streams.mapValues { it.value.size } }

    /** Protected by the permission of the exporting component. */
    override fun attach(guestId: String?, channel: ParcelFileDescriptor?) {
        requireNotNull(channel) { "channel is required" }
        require(guestId != null && EnvelopeCodec.isValidId(guestId)) { "guestId is invalid" }
        val input = AutoCloseInputStream(channel)
        val output = AutoCloseOutputStream(channel)
        val stream = closing(channel.fileDescriptor, channel)
        start("guest-$guestId", stream) { serve(guestId, FrameReader(input.buffered()), output, stream) }
    }

    /**
     * Local alternative to [attach] for native gateways: they connect to an abstract socket and name
     * the guest in the first frame. Only root and system processes may do that. Agents in other apps use
     * the same socket and have to be allowed by the user.
     */
    fun listen(name: String) {
        val server = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            // Local callers and attach() do not depend on this socket.
            telemetry.failure("guest_listen", e)
            return
        }
        Thread({
            while (true) {
                try {
                    accept(server.accept())
                } catch (e: IOException) {
                    // Usually a lack of descriptors. Trying again at once would only spin.
                    telemetry.failure("guest_accept", e)
                    Thread.sleep(ACCEPT_RETRY_MILLIS)
                }
            }
        }, "guest-listener").apply { isDaemon = true }.start()
        telemetry.event("guest_endpoint_ready", "socket" to name)
    }

    /**
     * For machines with a network. Their Bridge connects by itself, and the user has to allow each machine. Any app
     * can reach the port as well, so only streams from the network of the machines get to the point where they say
     * who they are.
     */
    fun listen(address: InetSocketAddress) = GuestPort(address, telemetry) { channel ->
        val stream = closing(channel.fileDescriptor, channel)
        agents.accept(GUEST_UID, AutoCloseInputStream(channel), AutoCloseOutputStream(channel), stream)
    }.start()

    private fun accept(socket: LocalSocket) {
        val uid = socket.peerCredentials.uid
        val stream = closing(socket.fileDescriptor, socket)
        if (uid !in TRUSTED_GATEWAY_UIDS) {
            // An app can run any number of isolated processes, each with a UID of its own, and evade the limits per UID.
            if (Process.isApplicationUid(uid) || uid == Process.SHELL_UID) {
                agents.accept(uid, socket.inputStream, socket.outputStream, stream)
            } else {
                telemetry.count("agent_refused")
                stream.close()
            }
            return
        }
        start("guest-gateway", stream) {
            val frames = FrameReader(socket.inputStream.buffered())
            val guestId = frames.next()?.takeIf { it.type == Frames.GUEST }?.body?.string("guestId")
            if (guestId != null && EnvelopeCodec.isValidId(guestId)) serve(guestId, frames, socket.outputStream, stream)
        }
    }

    /** Closing a descriptor does not wake a thread that is blocked on it, shutting the socket down does. */
    private fun closing(descriptor: FileDescriptor, owner: Closeable) = Closeable {
        try {
            Os.shutdown(descriptor, OsConstants.SHUT_RDWR)
        } catch (e: ErrnoException) {
            // Already closed or disconnected.
        }
        owner.close()
    }

    /** One machine needs one stream, and briefly two while it reconnects. The oldest makes room. */
    private fun serve(guestId: String, frames: FrameReader, output: OutputStream, stream: Closeable) {
        val surplus = synchronized(streams) {
            val own = streams.getOrPut(guestId, ::ArrayDeque)
            own.addLast(stream)
            if (own.size > MAX_STREAMS_PER_GUEST) own.removeFirst() else null
        }
        surplus?.close()
        try {
            GuestSession(core, config, guestId, frames, output, stream).run()
        } finally {
            synchronized(streams) { if (streams[guestId]?.also { it.remove(stream) }?.isEmpty() == true) streams.remove(guestId) }
        }
    }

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
        const val MAX_SESSIONS = 16
        const val MAX_STREAMS_PER_GUEST = 2
        const val ACCEPT_RETRY_MILLIS = 1_000L
        val TRUSTED_GATEWAY_UIDS = setOf(Process.ROOT_UID, Process.SYSTEM_UID)
    }
}
