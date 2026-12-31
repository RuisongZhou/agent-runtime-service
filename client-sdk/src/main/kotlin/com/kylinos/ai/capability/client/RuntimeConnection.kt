package com.kylinos.ai.capability.client

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.kylinos.ai.capability.api.IRuntime
import com.kylinos.ai.capability.api.IRuntimeClientCallback
import com.kylinos.ai.capability.api.IRuntimeConnection
import com.kylinos.ai.capability.api.IRuntimeEventReceiver
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.Welcome
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonObject

/**
 * The Runtime refused the connection. The [code] is one of ErrorCodes. RUNTIME_OUTDATED means that this SDK needs
 * a newer Runtime, so the user should update it.
 */
class ConnectionRefusedException(val code: String, message: String) : Exception(message)

/** One generation of the connection. Never reused after it was lost. */
internal class RuntimeConnection private constructor(private val remote: IRuntimeConnection, val welcome: Welcome) {
    interface Receiver {
        fun onResponse(message: ByteArray)
        fun onProgress(message: JsonObject)
        fun onEvent(message: JsonObject)
        fun onSubscriptionClosed(message: JsonObject)
        fun onCatalogChanged(revision: String)

        /** The Runtime ended the connection. It can come so early that [connection] is null until [open] has returned. */
        fun onEnded(connection: () -> RuntimeConnection?)
    }

    /** Throws [RemoteException] when the request was not delivered. */
    fun send(operation: Operation, message: ByteArray, files: List<CallFile>) = when (operation) {
        Operation.DISCOVER -> remote.discover(message)
        Operation.CALL -> if (files.isEmpty()) remote.call(message) else remote.callWithFiles(message, files.map(CallFile::toSpi).toTypedArray())
        Operation.GET_HEALTH -> remote.getHealth(message)
        Operation.CANCEL -> remote.cancel(message)
        // An app reads files through their descriptors.
        Operation.READ_FILE, Operation.WRITE_FILE -> error("only for streams")
    }

    /** Blocks for one Binder round trip. */
    fun openFile(fileId: String): ParcelFileDescriptor? = remote.openFile(fileId)

    fun acknowledge(serviceId: String, subscriptionId: String, count: Int) = ignoringLoss { remote.ackEvents(serviceId, subscriptionId, count) }

    fun close() = ignoringLoss { remote.close() }

    private inline fun ignoringLoss(action: () -> Unit) {
        try {
            action()
        } catch (e: RemoteException) {
            // The connection is gone, which ends everything it carried.
        }
    }

    companion object {
        private fun parse(message: ByteArray) = BoundedJson.parseObject(message, maxDepth = ContractLimits.MAX_ENVELOPE_DEPTH)

        /** Blocks for one Binder round trip. [renewAccess] asks the user again after a refusal. */
        fun open(runtime: IRuntime, clientName: String, renewAccess: Boolean, receiver: Receiver): RuntimeConnection {
            val opened = AtomicReference<RuntimeConnection>()
            val callback = object : IRuntimeClientCallback.Stub() {
                override fun onResponse(response: ByteArray) = receiver.onResponse(response)
                override fun onProgress(progress: ByteArray) = receiver.onProgress(parse(progress))
                override fun onCatalogChanged(catalogRevision: String) = receiver.onCatalogChanged(catalogRevision)
                override fun onDisconnected(reason: String?) = receiver.onEnded(opened::get)
            }
            val events = object : IRuntimeEventReceiver.Stub() {
                override fun onEvent(event: ByteArray) = receiver.onEvent(parse(event))
                override fun onSubscriptionClosed(notice: ByteArray) = receiver.onSubscriptionClosed(parse(notice))
            }
            val hello = Hello(InterfaceVersions.CLIENT.names(), clientName, renewAccess).toJson().toUtf8()
            val result = runtime.connect(hello, callback, events)
            val connection = result.connection
            if (connection == null) {
                val error = EnvelopeCodec.decodeResponse(result.message).error!!
                throw ConnectionRefusedException(error.code, error.message ?: error.code)
            }
            return RuntimeConnection(connection, Welcome.fromJson(BoundedJson.parseObject(result.message))).also(opened::set)
        }
    }
}

internal data class StreamKey(val serviceId: String, val subscriptionId: String) {
    companion object {
        fun of(message: JsonObject): StreamKey? {
            return StreamKey(message.string("serviceId") ?: return null, message.string("subscriptionId") ?: return null)
        }
    }
}
