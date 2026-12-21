package dev.moss.runtime.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import dev.moss.runtime.RuntimeCore
import dev.moss.runtime.api.ConnectResult
import dev.moss.runtime.api.IAgentRuntime
import dev.moss.runtime.api.IRuntimeClientCallback
import dev.moss.runtime.api.IRuntimeConnection
import dev.moss.runtime.api.IRuntimeEventReceiver
import dev.moss.runtime.connection.ClientChannel
import dev.moss.runtime.connection.ClientConnection
import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.Delivery
import dev.moss.runtime.contract.EnvelopeCodec
import dev.moss.runtime.contract.ErrorCodes
import dev.moss.runtime.contract.Hello
import dev.moss.runtime.contract.MalformedJsonException
import dev.moss.runtime.contract.Operation
import dev.moss.runtime.contract.RuntimeResponse
import dev.moss.runtime.contract.sendOneway
import dev.moss.runtime.contract.toUtf8
import dev.moss.runtime.policy.Caller
import kotlinx.serialization.json.JsonObject

/** Entry point for callers on this device. Identity comes from Binder, never from the message. */
class RuntimeBinder(private val context: Context, private val core: RuntimeCore) : IAgentRuntime.Stub() {
    override fun connect(hello: ByteArray, callback: IRuntimeClientCallback, events: IRuntimeEventReceiver): ConnectResult {
        // The interface can be passed on to another process, so the bind permission alone is not enough.
        context.enforceCallingPermission(ContractNames.PERMISSION_ACCESS_RUNTIME, "the caller may not use the Runtime")
        val uid = Binder.getCallingUid()
        val caller = Caller(
            callerId(uid), Caller.Kind.LOCAL,
            diagnostics = context.checkCallingPermission(ContractNames.PERMISSION_DIAGNOSTICS) == PackageManager.PERMISSION_GRANTED,
        )
        val parsed = try {
            Hello.fromJson(BoundedJson.parseObject(hello))
        } catch (e: MalformedJsonException) {
            return refused(ErrorCodes.INVALID_REQUEST, e.message!!)
        }
        val channel = BinderChannel(core, callback, events)
        return when (val result = core.connect(parsed, caller, channel)) {
            is RuntimeCore.ConnectResult.Refused -> refused(result.code, result.message)
            is RuntimeCore.ConnectResult.Connected -> {
                channel.attach(result.connection)
                ConnectResult().apply {
                    connection = ConnectionBinder(core, result.connection, uid)
                    message = result.welcome.toJson().toUtf8()
                }
            }
        }
    }

    private fun refused(code: String, message: String) = ConnectResult().apply {
        this.message = EnvelopeCodec.encodeResponse(RuntimeResponse.notStarted("", code, message)).toUtf8()
    }

    /** Stable across reconnects. A shared UID cannot be narrowed to one package. */
    private fun callerId(uid: Int): String {
        val packages = context.packageManager.getPackagesForUid(uid).orEmpty()
        return "android:u${uid / UIDS_PER_USER}:" + (packages.singleOrNull() ?: "uid-$uid")
    }

    private class ConnectionBinder(
        private val core: RuntimeCore,
        private val connection: ClientConnection,
        private val ownerUid: Int,
    ) : IRuntimeConnection.Stub() {
        override fun discover(request: ByteArray?) = submit(Operation.DISCOVER, request)
        override fun call(request: ByteArray?) = submit(Operation.CALL, request)
        override fun getHealth(request: ByteArray?) = submit(Operation.GET_HEALTH, request)
        override fun cancel(request: ByteArray?) = submit(Operation.CANCEL, request)

        override fun ackEvents(serviceId: String?, subscriptionId: String?, count: Int) {
            if (Binder.getCallingUid() == ownerUid && serviceId != null && subscriptionId != null) {
                core.acknowledgeEvents(connection, serviceId, subscriptionId, count)
            }
        }

        override fun close() {
            if (Binder.getCallingUid() == ownerUid) core.disconnect(connection, "closed by the client")
        }

        private fun submit(operation: Operation, request: ByteArray?) {
            if (Binder.getCallingUid() == ownerUid && request != null) core.submit(connection, operation, request)
        }
    }

    private class BinderChannel(
        private val core: RuntimeCore,
        private val callback: IRuntimeClientCallback,
        private val events: IRuntimeEventReceiver,
    ) : ClientChannel, IBinder.DeathRecipient {
        @Volatile
        private var connection: ClientConnection? = null

        fun attach(connection: ClientConnection) {
            this.connection = connection
            try {
                callback.asBinder().linkToDeath(this, 0)
            } catch (e: RemoteException) {
                binderDied()
            }
        }

        override fun binderDied() {
            connection?.let { core.disconnect(it, "the client process ended") }
        }

        override fun response(message: JsonObject) = message.toUtf8().let { deliver { callback.onResponse(it) } }
        override fun event(message: JsonObject) = message.toUtf8().let { inOrder { events.onEvent(it) } }
        override fun subscriptionClosed(message: JsonObject) = message.toUtf8().let { inOrder { events.onSubscriptionClosed(it) } }
        override fun catalogChanged(revision: String) = deliver { callback.onCatalogChanged(revision) }

        /** Bounded by the event window of each subscription. */
        private val waitingEvents = ArrayDeque<() -> Unit>()

        private fun inOrder(send: () -> Unit) = synchronized(waitingEvents) {
            waitingEvents.addLast(send)
            if (waitingEvents.size == 1) sendEvents(attempt = 1)
        }

        /** An event that has to be repeated holds back the ones after it. */
        private fun sendEvents(attempt: Int) {
            synchronized(waitingEvents) {
                while (true) {
                    val next = waitingEvents.firstOrNull() ?: return
                    if (sendOneway(events, next) == Delivery.BUSY) {
                        if (attempt < MAX_ATTEMPTS) core.after(RETRY_MILLIS * attempt) { sendEvents(attempt + 1) }
                        else connection?.let { core.disconnect(it, "the client does not take events") }
                        return
                    }
                    waitingEvents.removeFirst()
                }
            }
        }

        override fun progress(message: JsonObject) {
            try {
                callback.onProgress(message.toUtf8())
            } catch (e: RemoteException) {
                // Progress may be lost. A dead client is reported by binderDied.
            }
        }

        override fun close(reason: String) {
            callback.asBinder().unlinkToDeath(this, 0)
        }

        /** The client's Binder buffer can be full for a moment. A client that stays full is dropped. */
        private fun deliver(attempt: Int = 1, send: () -> Unit) {
            // When the client is gone, binderDied follows.
            if (sendOneway(callback, send) != Delivery.BUSY) return
            if (attempt < MAX_ATTEMPTS) core.after(RETRY_MILLIS * attempt) { deliver(attempt + 1, send) }
            else connection?.let { core.disconnect(it, "the client does not take messages") }
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 12
        const val RETRY_MILLIS = 20L

        /** UserHandle.PER_USER_RANGE, which is not public. */
        const val UIDS_PER_USER = 100_000
    }
}
