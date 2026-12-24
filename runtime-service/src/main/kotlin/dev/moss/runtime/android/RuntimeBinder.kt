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
        val packageName = context.packageManager.getPackagesForUid(uid)?.singleOrNull()
        val apps = AgentPackages(context.packageManager)
        val verified = packageName?.takeIf { apps.resolve(uid)?.packageName == it }
        val caller = Caller(
            "android:u${uid / UIDS_PER_USER}:${packageName ?: "uid-$uid"}", Caller.Kind.LOCAL,
            packageName = verified, name = verified?.let { apps.label(it, uid) },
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
        private val deliveryLock = Any()
        private val replies = ArrayDeque<() -> Delivery>()
        private val notices = ArrayDeque<() -> Delivery>()
        private var retryScheduled = false
        private var closed = false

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

        override fun response(message: JsonObject) = message.toUtf8().let { reply { callback.onResponse(it) } }
        override fun event(message: JsonObject) = message.toUtf8().let { notice { events.onEvent(it) } }
        override fun subscriptionClosed(message: JsonObject) = message.toUtf8().let { notice { events.onSubscriptionClosed(it) } }
        override fun catalogChanged(revision: String) = reply { callback.onCatalogChanged(revision) }

        private fun reply(send: () -> Unit) = enqueue(replies, MAX_PENDING_REPLIES) { sendOneway(callback, send) }

        private fun notice(send: () -> Unit) = enqueue(notices, MAX_PENDING_NOTICES) { sendOneway(events, send) }

        private fun enqueue(queue: ArrayDeque<() -> Delivery>, limit: Int, send: () -> Delivery) {
            val reason = synchronized(deliveryLock) {
                if (closed) return
                if (queue.size >= limit) "the client delivery queue is full"
                else {
                    queue.addLast(send)
                    if (retryScheduled) null else drain(initialAttempt = 1)
                }
            }
            if (reason != null) disconnect(reason)
        }

        /** Binder objects in the same client share a transaction buffer. Retry replies before events. */
        private fun drain(initialAttempt: Int): String? {
            var attempt = initialAttempt
            while (true) {
                val queue = replies.takeIf { it.isNotEmpty() } ?: notices
                val send = queue.firstOrNull() ?: return null
                when (send()) {
                    Delivery.SENT -> {
                        queue.removeFirst()
                        attempt = 1
                    }
                    Delivery.GONE -> return "the client process ended"
                    Delivery.BUSY -> {
                        if (attempt >= MAX_ATTEMPTS) return "the client does not take messages"
                        retryScheduled = true
                        val nextAttempt = attempt + 1
                        core.after((RETRY_MILLIS * attempt).coerceAtMost(MAX_RETRY_MILLIS)) { retry(nextAttempt) }
                        return null
                    }
                }
            }
        }

        private fun retry(attempt: Int) {
            val reason = synchronized(deliveryLock) {
                if (closed) return
                retryScheduled = false
                drain(attempt)
            }
            if (reason != null) disconnect(reason)
        }

        private fun disconnect(reason: String) {
            connection?.let { core.disconnect(it, reason) }
        }

        override fun progress(message: JsonObject) {
            synchronized(deliveryLock) {
                if (!closed && !retryScheduled) sendOneway(callback) { callback.onProgress(message.toUtf8()) }
            }
        }

        override fun close(reason: String) {
            synchronized(deliveryLock) {
                closed = true
                replies.clear()
                notices.clear()
            }
            callback.asBinder().unlinkToDeath(this, 0)
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 30
        const val RETRY_MILLIS = 20L
        const val MAX_RETRY_MILLIS = 200L
        const val MAX_PENDING_REPLIES = 64
        const val MAX_PENDING_NOTICES = 544

        /** UserHandle.PER_USER_RANGE, which is not public. */
        const val UIDS_PER_USER = 100_000
    }
}
