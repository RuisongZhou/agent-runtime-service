package dev.moss.runtime.service

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import dev.moss.runtime.contract.BoundedJson
import dev.moss.runtime.contract.ContractLimits
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.ContractVersion
import dev.moss.runtime.contract.DescriptorParser
import dev.moss.runtime.contract.ErrorCodes
import dev.moss.runtime.contract.Execution
import dev.moss.runtime.contract.HealthStatus
import dev.moss.runtime.contract.HoldState
import dev.moss.runtime.contract.MalformedJsonException
import dev.moss.runtime.contract.RetryPolicy
import dev.moss.runtime.contract.ServiceDeclaration
import dev.moss.runtime.contract.toSpi
import dev.moss.runtime.spi.CancelRequest
import dev.moss.runtime.spi.CancelResult
import dev.moss.runtime.spi.IAgentCallback
import dev.moss.runtime.spi.IAgentService
import dev.moss.runtime.spi.ICancelCallback
import dev.moss.runtime.spi.IRuntimeControlCallback
import dev.moss.runtime.spi.IRuntimeEventCallback
import dev.moss.runtime.spi.InvokeError
import dev.moss.runtime.spi.InvokeRequest
import dev.moss.runtime.spi.ResourceSnapshot
import dev.moss.runtime.spi.ServiceDescriptor
import dev.moss.runtime.spi.ServiceHealth
import dev.moss.runtime.spi.SubscriptionRef
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base class for a Service that is called through the AgentRuntimeService.
 *
 * It loads the packaged descriptor, checks that calls come from the Runtime, validates arguments
 * against the capability's schema, keeps the entry points quick and tracks holds. State that must
 * outlive the component, such as jobs and holds, lives in the process rather than in the instance.
 */
abstract class AgentService : Service() {
    /** Handles one invocation on a worker thread. An exception fails the call with unknown impact. */
    protected abstract fun onInvoke(call: AgentCall)

    /** Stops a job. Check that the job belongs to [callerId] and return whether the request was accepted. */
    protected open fun onCancelJob(callerId: String, sessionId: String?, projectId: String?, jobId: String): Boolean = false

    /** Read from memory. Called on a Binder thread. */
    protected open fun currentHealth(): HealthStatus = HealthStatus.READY

    /** Return false until jobs and external activities from an earlier process are accounted for. */
    protected open fun holdsRecovered(): Boolean = true

    /** What the running Service provides. The default is the packaged declaration. */
    protected open fun liveDescriptor(): ServiceDescriptor = declaration.toSpi()

    protected val holds: HoldTable get() = state.holds

    /** The declaration packaged with this component. */
    protected val declaration: ServiceDeclaration by lazy(::loadDeclaration)

    private val state: ProcessState by lazy { STATES.getOrPut(javaClass.name, ::ProcessState) }

    final override fun onBind(intent: Intent): IBinder = binder

    /** Opens a subscription for [call]. Complete the call with [reference] afterwards. */
    protected fun openStream(call: AgentCall, subscriptionId: String): EventStream {
        val stream = EventStream(subscriptionId, call.callerId, state.events)
        state.streams[subscriptionId] = stream
        return stream
    }

    protected fun streamOf(subscriptionId: String): EventStream? = state.streams[subscriptionId]

    /** Ends a stream on behalf of its subscriber. */
    protected fun closeStream(subscriptionId: String, reason: String) {
        state.streams.remove(subscriptionId)?.end(reason)
    }

    protected fun reference(stream: EventStream, closeCapability: String) = SubscriptionRef().also {
        it.subscriptionId = stream.subscriptionId
        it.closeCapability = closeCapability
    }

    private val binder = object : IAgentService.Stub() {
        override fun describe(): ServiceDescriptor {
            requireRuntime()
            return liveDescriptor()
        }

        override fun getHealth(): ServiceHealth {
            requireRuntime()
            return ServiceHealth().also { it.status = currentHealth().wire }
        }

        override fun setRuntimeCallbacks(control: IRuntimeControlCallback?, events: IRuntimeEventCallback?) {
            requireRuntime()
            // Subscriptions belong to the previous binding. Clients subscribe again and read current state.
            val old = state.streams.values.toList().also { state.streams.clear() }
            old.forEach { it.finish("RUNTIME_RESTARTED", announce = false) }
            state.control = control
            state.events.connect(events)
        }

        override fun getResourceHolds(): ResourceSnapshot {
            requireRuntime()
            return ResourceSnapshot().also {
                it.ready = holdsRecovered()
                it.holds = if (it.ready) state.holds.snapshot() else emptyArray()
            }
        }

        override fun invoke(request: InvokeRequest, callback: IAgentCallback) {
            if (!isRuntime()) return
            val capability = ContractVersion.parse(request.capabilityVersion)?.let { version ->
                declaration.capabilities.firstOrNull { it.id == request.capabilityId && it.version == version }
            }
            val payload = try {
                BoundedJson.parse(request.payload, ContractLimits.MAX_MESSAGE_BYTES)
            } catch (e: MalformedJsonException) {
                null
            }
            val problem = when {
                capability == null -> ErrorCodes.CAPABILITY_UNAVAILABLE to "the capability is not provided"
                payload == null -> ErrorCodes.INVALID_REQUEST to "the payload is not JSON"
                capability.retryPolicy == RetryPolicy.SAFE && request.idempotencyKey == null ->
                    ErrorCodes.INVALID_REQUEST to "idempotencyKey is required"
                else -> JsonSchema(capability.inputSchema).firstProblem(payload)?.let { ErrorCodes.INVALID_REQUEST to it }
            }
            if (problem != null) {
                reject(request, callback, problem.first, problem.second)
                return
            }
            val lease = request.holdId?.let {
                state.holds.open(it, capability!!.exclusiveResource ?: ContractNames.RESOURCE_SYSTEM_UI, request.callerId, request.sessionId.orEmpty())
            }
            val call = AgentCall(request, callback, capability!!, payload!!, lease) { state.calls.remove(it.invocationId) }
            state.calls[call.invocationId] = call
            try {
                state.workers.execute { run(call) }
            } catch (e: RejectedExecutionException) {
                call.fail(ErrorCodes.SERVICE_BUSY, "no worker is available", Execution.NOT_STARTED)
            }
        }

        override fun cancel(request: CancelRequest, callback: ICancelCallback) {
            if (!isRuntime()) return
            state.signals.execute {
                val accepted = when {
                    request.invocationId != null ->
                        state.calls[request.invocationId]?.takeIf { it.callerId == request.callerId && it.capability.cancellable }?.cancel() == true
                    request.jobId != null -> onCancelJob(request.callerId, request.sessionId, request.projectId, request.jobId)
                    request.subscriptionId != null -> state.streams[request.subscriptionId]
                        ?.takeIf { it.callerId == request.callerId }
                        ?.let {
                            state.streams.remove(it.subscriptionId)
                            it.finish("SUBSCRIBER_GONE", announce = false)
                            true
                        } == true
                    else -> false
                }
                try {
                    callback.onCancelResult(CancelResult().also {
                        it.requestId = request.requestId
                        it.accepted = accepted
                        if (!accepted) it.reason = "NOT_ACTIVE"
                    })
                } catch (e: RemoteException) {
                    Log.w(TAG, "cancel result was not delivered")
                }
            }
        }
    }

    private fun run(call: AgentCall) {
        try {
            onInvoke(call)
        } catch (e: HoldReleasedException) {
            call.fail(ErrorCodes.CANCELLED, "the hold was released during the operation")
        } catch (e: Exception) {
            Log.e(TAG, "${call.capability.id} failed", e)
            call.fail(ErrorCodes.INTERNAL, "the Service failed: ${e.javaClass.simpleName}")
        }
    }

    private fun reject(request: InvokeRequest, callback: IAgentCallback, code: String, message: String) {
        try {
            callback.onError(InvokeError().also {
                it.invocationId = request.invocationId
                it.code = code
                it.message = message
                it.execution = Execution.NOT_STARTED.wire
                it.holdState = request.holdId?.let { HoldState.RELEASED.wire }
            })
        } catch (e: RemoteException) {
            Log.w(TAG, "rejection was not delivered")
        }
    }

    private fun requireRuntime() {
        if (!isRuntime()) throw SecurityException("only the AgentRuntimeService may call this interface")
    }

    /**
     * The Runtime is the package that defines the bind permission. Other packages may hold the
     * permission through a shared signature, which does not make them the Runtime.
     */
    private fun isRuntime(): Boolean {
        val caller = Binder.getCallingUid()
        if (caller == runtimeUid) return true
        // The Runtime may have been reinstalled with a new UID.
        runtimeUid = findRuntimeUid()
        return caller == runtimeUid
    }

    @Volatile
    private var runtimeUid = -1

    private fun findRuntimeUid(): Int = try {
        val owner = packageManager.getPermissionInfo(ContractNames.PERMISSION_BIND_AGENT_SERVICE, 0).packageName
        packageManager.getPackageUid(owner, 0)
    } catch (e: PackageManager.NameNotFoundException) {
        -1
    }

    private fun loadDeclaration(): ServiceDeclaration {
        val info = packageManager.getServiceInfo(ComponentName(this, javaClass), PackageManager.GET_META_DATA)
        val path = checkNotNull(info.metaData?.getString(ContractNames.META_DESCRIPTOR)) { "descriptor metadata is missing" }
        return DescriptorParser { file, _ ->
            try {
                assets.open(file).use { it.readBytes() }
            } catch (e: FileNotFoundException) {
                null
            }
        }.parse(path)
    }

    private class ProcessState {
        @Volatile
        var control: IRuntimeControlCallback? = null
        val events = EventSender()
        val calls = ConcurrentHashMap<String, AgentCall>()
        val streams = ConcurrentHashMap<String, EventStream>()

        /** Without a Runtime the release is found through the next snapshot. */
        val holds = HoldTable { holdId ->
            try {
                control?.onResourceReleased(holdId)
            } catch (e: RemoteException) {
                Log.w(TAG, "release of $holdId was not delivered")
            }
        }
        val workers: ExecutorService = pool("agent-worker", threads = 8, queue = 32)

        /** Cancellation never waits behind workers. */
        val signals: ExecutorService = pool("agent-signal", threads = 2, queue = 256)

        private fun pool(name: String, threads: Int, queue: Int): ExecutorService {
            val counter = AtomicInteger()
            return ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue(queue)) {
                Thread(it, "$name-${counter.incrementAndGet()}")
            }.apply { allowCoreThreadTimeOut(true) }
        }
    }

    private companion object {
        const val TAG = "AgentService"
        val STATES = ConcurrentHashMap<String, ProcessState>()
    }
}
