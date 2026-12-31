package com.kylinos.ai.capability.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.kylinos.ai.capability.RuntimeCore
import com.kylinos.ai.capability.api.ConnectResult
import com.kylinos.ai.capability.api.IRuntime
import com.kylinos.ai.capability.api.IRuntimeClientCallback
import com.kylinos.ai.capability.api.IRuntimeConnection
import com.kylinos.ai.capability.api.IRuntimeEventReceiver
import com.kylinos.ai.capability.connection.ClientChannel
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.Delivery
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.sendOneway
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.spi.AttachedFile
import java.io.Closeable
import kotlinx.serialization.json.JsonObject

/** Entry point for callers on this device. Identity comes from Binder, never from the message. */
abstract class RuntimeBinder(private val core: RuntimeCore) : IRuntime.Stub() {
    protected sealed interface Admission {
        /** [onClosed] runs once the connection has ended or was not made after all. */
        class Allowed(val caller: Caller, val onClosed: () -> Unit = {}) : Admission
        class Refused(val code: String, val message: String) : Admission
    }

    /** Decides about the app that is calling. */
    protected abstract fun admit(uid: Int, hello: Hello): Admission

    override fun connect(hello: ByteArray, callback: IRuntimeClientCallback, events: IRuntimeEventReceiver): ConnectResult {
        val parsed = try {
            Hello.fromJson(BoundedJson.parseObject(hello))
        } catch (e: MalformedJsonException) {
            return refused(ErrorCodes.INVALID_REQUEST, e.message!!)
        }
        // Before the admission, because the user should not decide about an app that cannot connect anyway.
        core.protocolProblem(parsed)?.let { return refused(it.code, it.message) }
        val uid = Binder.getCallingUid()
        val admission = when (val answer = admit(uid, parsed)) {
            is Admission.Refused -> return refused(answer.code, answer.message)
            is Admission.Allowed -> answer
        }
        val channel = BinderChannel(callback, events, core::after, core::disconnect, admission.onClosed)
        return when (val result = core.connect(parsed, admission.caller, channel)) {
            is RuntimeCore.ConnectResult.Refused -> {
                admission.onClosed()
                refused(result.code, result.message)
            }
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

        override fun callWithFiles(request: ByteArray?, files: Array<out AttachedFile?>?) {
            if (Binder.getCallingUid() == ownerUid && request != null) core.submit(connection, Operation.CALL, request, files)
            else files?.forEach { it?.content?.close() }
        }

        override fun openFile(fileId: String?): ParcelFileDescriptor? =
            if (Binder.getCallingUid() == ownerUid && fileId != null) core.openFile(connection, fileId) else null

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

    internal class BinderChannel(
        private val callback: IRuntimeClientCallback,
        private val events: IRuntimeEventReceiver,
        private val after: (Long, () -> Unit) -> Unit,
        private val disconnectClient: (ClientConnection, String) -> Unit,
        private val onClosed: () -> Unit = {},
    ) : ClientChannel, IBinder.DeathRecipient {
        private class Pending(val eventServiceId: String?, val send: () -> Delivery) {
            var attempts = 0
        }

        private val deliveryLock = Any()
        private val replies = ArrayDeque<Pending>()
        private val notices = ArrayDeque<Pending>()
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

        override fun binderDied() = disconnect("the client process ended")

        override fun response(message: JsonObject, content: FramePart?) = message.toUtf8().let { reply { callback.onResponse(it) } }
        override fun event(message: JsonObject) {
            val serviceId = message.string("serviceId") ?: return
            val bytes = message.toUtf8()
            notice(serviceId) { events.onEvent(bytes) }
        }

        override fun subscriptionClosed(message: JsonObject) = message.toUtf8().let { notice { events.onSubscriptionClosed(it) } }
        override fun catalogChanged(revision: String) = reply { callback.onCatalogChanged(revision) }

        override fun withhold(services: Set<String>) {
            synchronized(deliveryLock) {
                notices.removeAll { it.eventServiceId != null && it.eventServiceId in services }
            }
        }

        private fun reply(send: () -> Unit) = enqueue(replies, MAX_PENDING_REPLIES) { sendOneway(callback, send) }

        private fun notice(eventServiceId: String? = null, send: () -> Unit) =
            enqueue(notices, MAX_PENDING_NOTICES, eventServiceId) { sendOneway(events, send) }

        private fun enqueue(queue: ArrayDeque<Pending>, limit: Int, eventServiceId: String? = null, send: () -> Delivery) {
            val reason = synchronized(deliveryLock) {
                if (closed) return
                if (queue.size >= limit) "the client delivery queue is full"
                else {
                    queue.addLast(Pending(eventServiceId, send))
                    if (retryScheduled) null else drain()
                }
            }
            if (reason != null) disconnect(reason)
        }

        /** Binder objects in the same client share a transaction buffer. Retry replies before events. */
        private fun drain(): String? {
            while (true) {
                val queue = replies.takeIf { it.isNotEmpty() } ?: notices
                val pending = queue.firstOrNull() ?: return null
                when (pending.send()) {
                    Delivery.SENT -> queue.removeFirst()
                    Delivery.GONE -> return "the client process ended"
                    Delivery.BUSY -> {
                        val attempt = ++pending.attempts
                        if (attempt >= MAX_ATTEMPTS) return "the client does not take messages"
                        retryScheduled = true
                        after((RETRY_MILLIS * attempt).coerceAtMost(MAX_RETRY_MILLIS), ::retry)
                        return null
                    }
                }
            }
        }

        private fun retry() {
            val reason = synchronized(deliveryLock) {
                if (closed) return
                retryScheduled = false
                drain()
            }
            if (reason != null) disconnect(reason)
        }

        private fun disconnect(reason: String) {
            connection?.let { disconnectClient(it, reason) }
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
            onClosed()
            announceEnd(reason)
        }

        /** Otherwise the client would only find out when its next request gets no answer. */
        private fun announceEnd(reason: String, attempt: Int = 1) {
            if (sendOneway(callback) { callback.onDisconnected(reason) } == Delivery.BUSY && attempt < MAX_ATTEMPTS) {
                after((RETRY_MILLIS * attempt).coerceAtMost(MAX_RETRY_MILLIS)) { announceEnd(reason, attempt + 1) }
            }
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 30
        const val RETRY_MILLIS = 20L
        const val MAX_RETRY_MILLIS = 200L
        const val MAX_PENDING_REPLIES = 64
        const val MAX_PENDING_NOTICES = 544
    }
}

/** For apps with the platform permission. They may use the whole catalog. */
class LocalRuntimeBinder(private val context: Context, core: RuntimeCore) : RuntimeBinder(core) {
    override fun admit(uid: Int, hello: Hello): Admission {
        // The interface can be passed on to another process, so the bind permission alone is not enough.
        context.enforceCallingPermission(ContractNames.PERMISSION_ACCESS_RUNTIME, "the caller may not use the Runtime")
        val packageName = context.packageManager.getPackagesForUid(uid)?.singleOrNull()
        val apps = AgentPackages(context.packageManager)
        val verified = packageName?.takeIf { apps.resolve(uid)?.packageName == it }
        return Admission.Allowed(Caller(
            "android:u${uid / UIDS_PER_USER}:${packageName ?: "uid-$uid"}", Caller.Kind.LOCAL,
            packageName = verified, name = verified?.let { apps.label(it, uid) },
            diagnostics = context.checkCallingPermission(ContractNames.PERMISSION_DIAGNOSTICS) == PackageManager.PERMISSION_GRANTED,
        ))
    }

    private companion object {
        /** UserHandle.PER_USER_RANGE, which is not public. */
        const val UIDS_PER_USER = 100_000
    }
}

/** For all other apps. The user decides which Services each of them may use. */
internal class AppRuntimeBinder(core: RuntimeCore, private val pairings: Pairings) : RuntimeBinder(core) {
    /** Any app can call this as often as it likes. It must not take all Binder threads of the Runtime. */
    private val entering = HashMap<Int, Int>()

    override fun admit(uid: Int, hello: Hello): Admission {
        if (!enter(uid)) return Admission.Refused(ErrorCodes.RESOURCE_EXHAUSTED, "too many connection attempts")
        try {
            // An object of its own for each connection, because the grant counts them.
            val stream = object : Closeable {
                override fun close() = Unit
            }
            val reply = pairings.presentApp(uid, hello.renewAccess, stream)
            reply.caller?.let { caller -> return Admission.Allowed(caller) { pairings.release(caller, stream) } }
            return when (reply.status) {
                Pairings.Status.PENDING -> Admission.Refused(ErrorCodes.ACCESS_PENDING, "the user has not decided yet")
                Pairings.Status.BUSY -> Admission.Refused(ErrorCodes.RESOURCE_EXHAUSTED, "too many connections or requests of this app")
                Pairings.Status.INVALID -> Admission.Refused(
                    ErrorCodes.PERMISSION_DENIED, "the app needs a UID of its own, one signing certificate and the user of the Runtime",
                )
                Pairings.Status.DENIED -> Admission.Refused(ErrorCodes.PERMISSION_DENIED, "the user refused the access")
                Pairings.Status.EXPIRED -> Admission.Refused(ErrorCodes.PERMISSION_DENIED, "the user did not decide in time")
                Pairings.Status.REVOKED, Pairings.Status.ALLOWED, Pairings.Status.UNKNOWN -> Admission.Refused(ErrorCodes.PERMISSION_DENIED, "the user withdrew the access")
            }
        } finally {
            leave(uid)
        }
    }

    private fun enter(uid: Int): Boolean = synchronized(entering) {
        val own = entering[uid] ?: 0
        if (own >= MAX_ENTERING_PER_UID || entering.values.sum() >= MAX_ENTERING) return false
        entering[uid] = own + 1
        true
    }

    private fun leave(uid: Int) {
        synchronized(entering) { entering.merge(uid, -1) { a, b -> (a + b).takeIf { it > 0 } } }
    }

    private companion object {
        const val MAX_ENTERING = 6
        const val MAX_ENTERING_PER_UID = 2
    }
}
