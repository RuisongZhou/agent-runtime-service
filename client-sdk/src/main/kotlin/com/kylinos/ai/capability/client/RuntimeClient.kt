package com.kylinos.ai.capability.client

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.kylinos.ai.capability.api.IRuntime
import com.kylinos.ai.capability.contract.CancelTarget
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.DescriptorInputStream
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.JobReference
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.ParentCall
import com.kylinos.ai.capability.contract.Payload
import com.kylinos.ai.capability.contract.RequestBody
import com.kylinos.ai.capability.contract.RuntimeFile
import com.kylinos.ai.capability.contract.RuntimeRequest
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.Welcome
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import java.io.FileNotFoundException
import java.io.InputStream
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Context of an Agent. Local callers without an Agent session use the default. */
data class CallContext(val sessionId: String? = null, val projectId: String? = null)

/** [left] until the parent call ends, less a tenth of it and half a second at most, which stay for its answer. */
internal fun timeWithin(left: Duration, wanted: Duration?): Duration {
    val usable = left - minOf(left.dividedBy(10), Duration.ofMillis(500))
    return if (wanted != null && wanted < usable) wanted else usable
}

/** A request under way. [result] always completes, at the latest shortly after the deadline. */
class PendingCall(val requestId: String, val result: CompletableFuture<RuntimeResponse>)

interface SubscriptionListener {
    /** Runs on the client's event thread. The next events wait until it returns. */
    fun onEvent(sequence: Long, event: JsonObject)
    fun onClosed(reason: String)
}

/**
 * Connection to the RuntimeService for apps on the Android host.
 *
 * Requests can be made at once. While the client connects they wait within their own timeout, and are then sent
 * in the order they were made. They fail at once with "not started" when the Runtime refuses this app, or while the
 * user has not decided yet.
 *
 * Reconnects by itself, but never repeats a request: a call that lost its connection completes as
 * unknown, and the caller decides according to the retry policy of the capability.
 *
 * An app that holds the platform permission is connected at once. Any other app has to be allowed by the user,
 * who also selects the Services. The first connection asks for that, and the client connects by itself once the
 * user agrees.
 */
class RuntimeClient(
    context: Context,
    private val clientName: String,
    private val listener: Listener = object : Listener {},
) : AutoCloseable {
    interface Listener {
        /** Also called with a new instanceId when the Runtime was restarted. Subscribe again after that. */
        fun onConnected(welcome: Welcome) {}
        fun onDisconnected() {}
        fun onCatalogChanged(revision: String) {}

        /**
         * The user has to allow this app in the management app of the Runtime. The client keeps waiting. Called
         * once per request, so it is a good moment to tell the user where to decide.
         */
        fun onAccessPending() {}

        /**
         * The Runtime is missing or refuses this caller, for example because the user refused or withdrew the
         * access. There is no further attempt before [requestAccess]. A [ConnectionRefusedException] with the code
         * RUNTIME_OUTDATED asks for an update of the Runtime. The client connects by itself after that.
         */
        fun onRefused(error: Exception) {}
    }

    private class Waiting(
        val requestId: String,
        val operation: Operation,
        /** The request for a protocol version, which is only known once there is a connection. */
        val encode: (protocolVersion: String) -> ByteArray,
        val onProgress: ((JsonObject) -> Unit)?,
        val files: List<CallFile>,
    ) {
        val future = CompletableFuture<RuntimeResponse>()

        /** Null until the request was sent. */
        @Volatile
        var connection: RuntimeConnection? = null

        @Volatile
        var timer: ScheduledFuture<*>? = null

        fun closeFiles() = files.forEach { it.content.close() }
    }

    private val app = context.applicationContext
    private val timers = Executors.newSingleThreadScheduledExecutor { Thread(it, "runtime-client-timer").apply { isDaemon = true } }
    private val connector = Executors.newSingleThreadExecutor { Thread(it, "runtime-client-connect").apply { isDaemon = true } }
    private val eventThread = Executors.newSingleThreadExecutor { Thread(it, "runtime-client-events").apply { isDaemon = true } }

    private val waiting = ConcurrentHashMap<String, Waiting>()

    /** Requests made before there is a connection, oldest first. Also guards changes of [connection] and [obstacle]. */
    private val unsent = LinkedHashSet<Waiting>()

    /** Why there will be no connection soon, as error code and message. Null while the client connects. */
    private var obstacle: Pair<String, String>? = null
        // Once the client is closed, this stays.
        set(value) { if (value != null || !closed) field = value }

    private val subscriptions = HashMap<StreamKey, SubscriptionListener>()

    /** Events and end notices that overtook the response carrying the subscription ID. */
    private val early = HashMap<StreamKey, MutableList<JsonObject>>()
    private val descriptions = ConcurrentHashMap<Pair<String, String>, CompletableFuture<JsonObject?>>()

    @Volatile
    private var connection: RuntimeConnection? = null

    @Volatile
    private var ready = CompletableFuture<Welcome>()

    @Volatile
    private var closed = false
    private var registered = false

    /** The user has not decided yet. Written on the connector thread, or once the client is closed. */
    @Volatile
    private var pending = false

    /** Only used on the connector thread. */
    private var runtime: IRuntime? = null
    private var renew = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val target = IRuntime.Stub.asInterface(binder)
            runtime = target
            open(target)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            runtime = null
            lost()
        }

        override fun onBindingDied(name: ComponentName) {
            runtime = null
            lost()
            // This registration never recovers, for example after the Runtime was updated.
            unbind()
            bind()
        }

        override fun onNullBinding(name: ComponentName) = refused(IllegalStateException("the Runtime returned no interface"))
    }

    /** Completes with the current connection, or once one is established. Waiting for the user can take long. */
    fun whenConnected(): CompletableFuture<Welcome> = ready

    /**
     * Asks the user again after [Listener.onRefused]. Call it only when the user wants that, for example from a
     * button. Without effect while the client is connected or already waits for a decision.
     */
    fun requestAccess() = connector.execute {
        if (closed || connection != null || pending) return@execute
        if (ready.isCompletedExceptionally) ready = CompletableFuture()
        synchronized(unsent) { obstacle = null }
        renew = true
        val target = runtime
        if (target != null) open(target) else {
            unbind()
            bind()
        }
    }

    /** [detail] adds schemas. Ask for it with a filter, summaries are meant for listing. */
    fun discover(
        serviceId: String? = null,
        capabilityId: String? = null,
        detail: Boolean = false,
        refresh: Boolean = false,
        diagnostics: Boolean = false,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): PendingCall = send(Operation.DISCOVER, RequestBody.Discover(serviceId, capabilityId, detail, refresh, diagnostics), CallContext(), timeout)

    /** Published details of a capability including its schemas, cached until the catalog changes. Null when absent. */
    fun describe(serviceId: String, capabilityId: String): CompletableFuture<JsonObject?> =
        descriptions.computeIfAbsent(serviceId to capabilityId) {
            discover(serviceId, capabilityId, detail = true).result.thenApply { response ->
                val service = (response.result?.get("services") as? JsonArray)?.firstOrNull() as? JsonObject
                (service?.get("capabilities") as? JsonArray)?.firstOrNull() as? JsonObject
            }
        }.also { future -> future.whenComplete { value, _ -> if (value == null) descriptions.remove(serviceId to capabilityId, future) } }

    /**
     * Calls a capability. For a "safe" capability create and store [idempotencyKey] before the first
     * attempt, and repeat an unknown result with the same key and the same [payload].
     *
     * The [files] are for parameters that are marked as files. Their value in the [payload] is the name of the file.
     */
    fun call(
        serviceId: String,
        capabilityId: String,
        version: String,
        payload: JsonElement,
        context: CallContext = CallContext(),
        timeout: Duration = DEFAULT_TIMEOUT,
        idempotencyKey: String? = null,
        onProgress: ((JsonObject) -> Unit)? = null,
        files: List<CallFile> = emptyList(),
    ): PendingCall {
        val parsed = requireNotNull(ContractVersion.parse(version)) { "version must be major.minor" }
        val body = RequestBody.Call(serviceId, capabilityId, parsed, idempotencyKey, Payload(ContractNames.ENCODING_JSON, payload))
        return send(Operation.CALL, body, context, timeout, onProgress, files)
    }

    /**
     * Calls another Service in order to answer [parent], the call that this Service is working on.
     *
     * The new call belongs to the same session and project. It ends early enough to leave some time for the answer
     * to [parent], and is cancelled together with it. [timeout] can only make it shorter. Use the other function for
     * work that goes on after [parent] was answered, such as a job.
     */
    fun call(
        parent: ParentCall,
        serviceId: String,
        capabilityId: String,
        version: String,
        payload: JsonElement,
        timeout: Duration? = null,
        idempotencyKey: String? = null,
        onProgress: ((JsonObject) -> Unit)? = null,
        files: List<CallFile> = emptyList(),
    ): PendingCall {
        val limit = timeWithin(Duration.between(Instant.now(), parent.deadline), timeout)
        if (parent.isCancelled) return refuse(ErrorCodes.CANCELLED, "the call it belongs to is cancelled", files)
        if (limit <= Duration.ZERO) return refuse(ErrorCodes.DEADLINE_EXCEEDED, "the call it belongs to has no time left", files)
        val context = CallContext(parent.sessionId, parent.projectId)
        val pending = call(serviceId, capabilityId, version, payload, context, limit, idempotencyKey, onProgress, files)
        // The parent keeps the action until it is answered, so it must not hold on to the result.
        val requestId = pending.requestId
        parent.onCancel { if (waiting.containsKey(requestId)) cancel(requestId, context) }
        return pending
    }

    private fun refuse(code: String, message: String, files: List<CallFile>): PendingCall {
        files.forEach { it.content.close() }
        val requestId = UUID.randomUUID().toString()
        return PendingCall(requestId, CompletableFuture.completedFuture(RuntimeResponse.notStarted(requestId, code, message)))
    }

    /**
     * Opens a [file] of a response for reading. Files are available for some minutes after they were last opened, and
     * no longer than the connection. Waits for the Runtime, and for the storage of the Service when it is read, so
     * use a background thread. Throws [FileNotFoundException] when the file is not available any more.
     */
    fun openFile(file: RuntimeFile): InputStream = DescriptorInputStream(openFileDescriptor(file), closesDescriptor = true)

    /**
     * Like [openFile], for a [file] that is [writable][RuntimeFile.writable] or that is passed on. Read and write at
     * explicit positions, because all descriptors of the file share theirs. Close the descriptor in the end.
     */
    fun openFileDescriptor(file: RuntimeFile): ParcelFileDescriptor = try {
        connection?.openFile(file.fileId)
    } catch (e: RemoteException) {
        null
    } ?: throw FileNotFoundException("${file.name} is not available any more")

    fun health(serviceId: String, timeout: Duration = DEFAULT_TIMEOUT): PendingCall =
        send(Operation.GET_HEALTH, RequestBody.GetHealth(serviceId), CallContext(), timeout)

    /** [context] must be the one of the call. The call itself still reports its own final result. */
    fun cancel(requestId: String, context: CallContext = CallContext(), timeout: Duration = DEFAULT_TIMEOUT): PendingCall =
        send(Operation.CANCEL, RequestBody.Cancel(CancelTarget.Request(requestId)), context, timeout)

    fun cancelJob(serviceId: String, jobId: String, context: CallContext = CallContext(), timeout: Duration = DEFAULT_TIMEOUT): PendingCall =
        send(Operation.CANCEL, RequestBody.Cancel(CancelTarget.Job(JobReference(serviceId, jobId))), context, timeout)

    /** Receives the events of the subscription returned by a call. Events so far are delivered first. */
    fun listen(subscriptionRef: JsonObject, listener: SubscriptionListener) {
        val key = requireNotNull(StreamKey.of(subscriptionRef)) { "not a subscriptionRef" }
        synchronized(subscriptions) {
            subscriptions[key] = listener
            early.remove(key).orEmpty().forEach { deliver(key, listener, it) }
        }
    }

    private fun send(
        operation: Operation,
        body: RequestBody,
        context: CallContext,
        timeout: Duration,
        onProgress: ((JsonObject) -> Unit)? = null,
        files: List<CallFile> = emptyList(),
    ): PendingCall {
        val requestId = UUID.randomUUID().toString()
        val deadline = Instant.now().plus(timeout)
        val entry = Waiting(requestId, operation, { protocolVersion ->
            EnvelopeCodec.encodeRequest(RuntimeRequest(requestId, deadline, context.sessionId, context.projectId, body, protocolVersion)).toUtf8()
        }, onProgress, files)
        waiting[requestId] = entry
        val problem: Pair<String, String>?
        val current = synchronized(unsent) {
            problem = obstacle
            connection.also { if (it == null && problem == null) unsent += entry }
        }
        val failure = when {
            current != null -> deliver(entry, current)
            problem != null -> RuntimeResponse.notStarted(requestId, problem.first, problem.second)
            else -> null
        }
        if (failure != null) finish(requestId, failure)
        // The connection may have ended before the request belonged to it.
        if (current != null && connection !== current) lose(requestId)
        if (!entry.future.isDone) startTimer(entry, timeout.toMillis()) { expire(entry) }
        return PendingCall(requestId, entry.future)
    }

    /** Returns the answer when the request could not be sent. */
    private fun deliver(entry: Waiting, target: RuntimeConnection): RuntimeResponse? {
        val message = entry.encode(target.welcome.protocolVersion)
        if (message.size > ContractLimits.MAX_MESSAGE_BYTES) {
            return RuntimeResponse.notStarted(entry.requestId, ErrorCodes.INVALID_REQUEST, "the request is too large")
        }
        entry.connection = target
        return try {
            target.send(entry.operation, message, entry.files)
            null
        } catch (e: RemoteException) {
            RuntimeResponse.notStarted(entry.requestId, ErrorCodes.CONNECTION_LOST, "the request was not delivered")
        } finally {
            // The Runtime has descriptors of its own now, or will not get any.
            entry.closeFiles()
        }
    }

    private fun expire(entry: Waiting) {
        val requestId = entry.requestId
        if (synchronized(unsent) { unsent.remove(entry) }) {
            finish(requestId, RuntimeResponse.notStarted(requestId, ErrorCodes.CONNECTION_LOST, "not connected to the Runtime in time"))
        } else {
            // The Runtime answers at the deadline. This only covers an answer that got lost.
            startTimer(entry, ANSWER_GRACE_MILLIS) {
                finish(requestId, RuntimeResponse.unknown(requestId, ErrorCodes.DEADLINE_EXCEEDED, "no answer from the Runtime"))
            }
        }
    }

    private fun startTimer(entry: Waiting, millis: Long, action: () -> Unit) {
        try {
            entry.timer = timers.schedule(action, millis, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            // close() ends every request by itself.
            if (!closed) throw e
        }
        // An answer that arrived just before did not see this timer.
        if (entry.future.isDone) entry.timer?.cancel(false)
    }

    /** From now on requests fail with this reason, as do those that wait for a connection. */
    private fun block(code: String, message: String) {
        val stopped = synchronized(unsent) {
            obstacle = code to message
            unsent.toList().also { unsent.clear() }
        }
        stopped.forEach { finish(it.requestId, RuntimeResponse.notStarted(it.requestId, code, message)) }
    }

    private fun finish(requestId: String, response: RuntimeResponse) {
        val entry = waiting.remove(requestId) ?: return
        entry.timer?.cancel(false)
        // Otherwise deliver() does it, which may still be busy with them on another thread.
        if (entry.connection == null) entry.closeFiles()
        entry.future.complete(response)
    }

    private fun lose(requestId: String) =
        finish(requestId, RuntimeResponse.unknown(requestId, ErrorCodes.CONNECTION_LOST, "the connection to the Runtime was lost"))

    @Synchronized
    private fun unbind() {
        if (registered) app.unbindService(serviceConnection)
        registered = false
    }

    @Synchronized
    private fun bind() {
        if (closed) return
        val privileged = app.checkSelfPermission(ContractNames.PERMISSION_ACCESS_RUNTIME) == PackageManager.PERMISSION_GRANTED
        val intent = Intent(if (privileged) ContractNames.ACTION_RUNTIME else ContractNames.ACTION_APP_RUNTIME)
        val target = app.packageManager.resolveService(intent, PackageManager.ResolveInfoFlags.of(0))?.serviceInfo
        // Only the package that defines the access permission is the Runtime.
        val owner = try {
            app.packageManager.getPermissionInfo(ContractNames.PERMISSION_ACCESS_RUNTIME, 0).packageName
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        if (target == null || target.packageName != owner) {
            refused(IllegalStateException("the RuntimeService is not installed or does not accept this app"))
            return
        }
        intent.component = ComponentName(target.packageName, target.name)
        // The platform keeps the registration even when it refuses to bind.
        registered = true
        try {
            if (!app.bindService(intent, Context.BindServiceFlags.of(Context.BIND_AUTO_CREATE.toLong()), connector, serviceConnection)) {
                refused(IllegalStateException("the RuntimeService cannot be bound"))
            }
        } catch (e: SecurityException) {
            refused(e)
        }
    }

    /** Runs on the connector thread. */
    private fun open(runtime: IRuntime) {
        if (closed) return
        val opened = try {
            RuntimeConnection.open(runtime, clientName, renew, receiver)
        } catch (e: RemoteException) {
            pending = false
            return
        } catch (e: ConnectionRefusedException) {
            return if (e.code == ErrorCodes.ACCESS_PENDING) waitForUser(runtime) else refused(e)
        } catch (e: SecurityException) {
            return refused(e)
        }
        pending = false
        renew = false
        descriptions.clear()
        val failures = synchronized(unsent) {
            connection = opened
            obstacle = null
            // Under the lock, so that a later request, for example a cancellation, cannot overtake them.
            unsent.mapNotNull { deliver(it, opened) }.also { unsent.clear() }
        }
        failures.forEach { finish(it.requestId, it) }
        if (closed) {
            // close() ran meanwhile and did not know this connection.
            opened.close()
            lost()
            return
        }
        if (ready.isDone) ready = CompletableFuture()
        ready.complete(opened.welcome)
        listener.onConnected(opened.welcome)
    }

    /** Runs on the connector thread. Asking again only reads how the user decided. */
    private fun waitForUser(target: IRuntime) {
        renew = false
        if (!pending) {
            pending = true
            block(ErrorCodes.ACCESS_PENDING, "the user has not allowed this app yet")
            listener.onAccessPending()
        }
        later(ACCESS_CHECK_MILLIS) { if (pending && runtime === target) open(target) }
    }

    /** Runs [action] on the connector thread. */
    private fun later(millis: Long, action: () -> Unit) {
        try {
            timers.schedule({ connector.execute(action) }, millis, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            if (!closed) throw e
        }
    }

    private fun lost() {
        pending = false
        val old = synchronized(unsent) {
            obstacle = null
            connection.also { connection = null }
        } ?: return
        ready = CompletableFuture()
        descriptions.clear()
        waiting.filterValues { it.connection === old }.keys.forEach(::lose)
        val ended = synchronized(subscriptions) {
            early.clear()
            subscriptions.values.toList().also { subscriptions.clear() }
        }
        ended.forEach { onEventThread { it.onClosed(ErrorCodes.CONNECTION_LOST) } }
        listener.onDisconnected()
    }

    private fun refused(error: Exception) {
        pending = false
        renew = false
        block((error as? ConnectionRefusedException)?.code ?: ErrorCodes.CONNECTION_LOST, error.message ?: "the Runtime refused the connection")
        ready.completeExceptionally(error)
        listener.onRefused(error)
    }

    private val receiver = object : RuntimeConnection.Receiver {
        override fun onResponse(message: ByteArray) {
            val response = EnvelopeCodec.decodeResponse(message)
            finish(response.requestId, response)
        }

        override fun onProgress(message: JsonObject) {
            message.string("requestId")?.let(waiting::get)?.onProgress?.let { action -> onEventThread { action(message) } }
        }

        override fun onEvent(message: JsonObject) = route(message)
        override fun onSubscriptionClosed(message: JsonObject) = route(message)

        override fun onCatalogChanged(revision: String) {
            descriptions.clear()
            listener.onCatalogChanged(revision)
        }

        // After open() has returned, because that runs on the same thread.
        override fun onEnded(connection: () -> RuntimeConnection?) = connector.execute {
            val ended = connection()
            if (ended == null || ended !== this@RuntimeClient.connection) return@execute
            lost()
            // Connects again, or learns that the access has ended.
            later(REOPEN_MILLIS) { if (this@RuntimeClient.connection == null && !pending) runtime?.let(::open) }
        }
    }

    // Last, because callbacks can arrive on another thread before the constructor returns.
    init {
        bind()
    }

    private fun route(message: JsonObject) {
        val key = StreamKey.of(message) ?: return
        // Queued under the lock, so events cannot overtake the ones that waited for listen().
        synchronized(subscriptions) {
            val target = subscriptions[key]
            when {
                target != null -> deliver(key, target, message)
                // Bounded by the Runtime's window, because these events are not acknowledged yet.
                early.size < MAX_EARLY_STREAMS || key in early -> early.getOrPut(key, ::mutableListOf) += message
            }
        }
    }

    private fun deliver(key: StreamKey, target: SubscriptionListener, message: JsonObject) = onEventThread {
        val reason = message.string("reason")
        if (reason != null) {
            synchronized(subscriptions) { subscriptions.remove(key) }
            target.onClosed(reason)
        } else {
            target.onEvent(message.getValue("sequence").toString().toLong(), message)
            connection?.acknowledge(key.serviceId, key.subscriptionId, 1)
        }
    }

    /** Messages that arrive while the client closes are of no use to anyone. */
    private fun onEventThread(action: () -> Unit) {
        try {
            eventThread.execute(action)
        } catch (e: RejectedExecutionException) {
            if (!closed) throw e
        }
    }

    override fun close() {
        closed = true
        block(ErrorCodes.CONNECTION_LOST, "the client is closed")
        connection?.close()
        lost()
        unbind()
        timers.shutdown()
        eventThread.shutdown()
    }

    private companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(10)
        private const val ANSWER_GRACE_MILLIS = 2_000L
        private const val MAX_EARLY_STREAMS = 64
        private const val ACCESS_CHECK_MILLIS = 2_000L
        private const val REOPEN_MILLIS = 200L
    }
}
