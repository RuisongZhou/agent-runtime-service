package com.kylinos.ai.capability.android

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kylinos.ai.capability.observe.Telemetry
import java.io.FileDescriptor
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * TCP port of the Runtime on the network between the host and its virtual machines.
 *
 * The host has [address] only while a machine runs. The port is taken before that and kept, so that no other app
 * can wait there for the Bridge while the Runtime runs. Not a ServerSocket, because that cannot do this.
 */
internal class GuestPort(
    private val address: InetSocketAddress,
    private val telemetry: Telemetry,
    private val onStream: (ParcelFileDescriptor) -> Unit,
) {
    fun start() {
        Thread(::run, "guest-port").apply { isDaemon = true }.start()
    }

    private fun run() {
        var problem: Int? = null
        while (true) {
            try {
                val server = open()
                telemetry.event("guest_port_ready", "address" to address.toString())
                problem = null
                serve(server)
            } catch (e: ErrnoException) {
                // Usually another app has the port. One report is enough until something changes.
                if (e.errno != problem) telemetry.failure("guest_port", e)
                problem = e.errno
            }
            Thread.sleep(REOPEN_MILLIS)
        }
    }

    private fun open(): FileDescriptor {
        val server = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM or OsConstants.SOCK_CLOEXEC, 0)
        try {
            // Streams of an earlier process may still be on their way out.
            Os.setsockoptInt(server, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 1)
            Os.setsockoptInt(server, OsConstants.IPPROTO_IP, IP_FREEBIND, 1)
            Os.bind(server, address.address, address.port)
            Os.listen(server, BACKLOG)
            return server
        } catch (e: ErrnoException) {
            Os.close(server)
            throw e
        }
    }

    /** Returns when the socket itself is broken. */
    private fun serve(server: FileDescriptor) {
        while (true) {
            try {
                accept(server)
            } catch (e: ErrnoException) {
                telemetry.failure("guest_port_accept", e)
                if (e.errno == OsConstants.EINVAL || e.errno == OsConstants.EBADF) return Os.close(server)
                // Usually a lack of descriptors. Trying again at once would only spin.
                Thread.sleep(ACCEPT_RETRY_MILLIS)
            } catch (e: IOException) {
                telemetry.failure("guest_port_accept", e)
                Thread.sleep(ACCEPT_RETRY_MILLIS)
            }
        }
    }

    private fun accept(server: FileDescriptor) {
        val peer = InetSocketAddress(0)
        val socket = Os.accept(server, peer)
        try {
            if (!isMachine(peer.address)) return telemetry.count("guest_port_refused")
            Os.setsockoptInt(socket, OsConstants.IPPROTO_TCP, OsConstants.TCP_NODELAY, 1)
            onStream(ParcelFileDescriptor.dup(socket))
        } finally {
            Os.close(socket)
        }
    }

    /**
     * Apps on the host come from an address of the host, whatever they do. A device in another network can send
     * packets to this address as well, but has an address of that network.
     */
    private fun isMachine(peer: InetAddress): Boolean {
        val network = NetworkInterface.getByInetAddress(address.address) ?: return false
        val own = network.interfaceAddresses.find { it.address == address.address } ?: return false
        return inNetwork(peer, own.address, own.networkPrefixLength.toInt()) && NetworkInterface.getByInetAddress(peer) == null
    }

    private companion object {
        /** From linux/in.h. Allows an address the host does not have yet, and needs no privilege. */
        const val IP_FREEBIND = 15
        const val BACKLOG = 8
        const val REOPEN_MILLIS = 5_000L
        const val ACCEPT_RETRY_MILLIS = 1_000L
    }
}

/** Whether both addresses are the same in their first [prefix] bits. */
internal fun inNetwork(peer: InetAddress, own: InetAddress, prefix: Int): Boolean {
    val (a, b) = peer.address to own.address
    return a.size == b.size && (0 until prefix).all { bit -> (a[bit / 8].toInt() xor b[bit / 8].toInt()) and (0x80 shr bit % 8) == 0 }
}
