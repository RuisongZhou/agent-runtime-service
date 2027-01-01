package com.kylinos.ai.capability.service

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.util.Log
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.DescriptorParser
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.ServiceDeclaration
import com.kylinos.ai.capability.contract.toSpi
import com.kylinos.ai.capability.service.CallFiles.Companion.close
import com.kylinos.ai.capability.spi.CancelRequest
import com.kylinos.ai.capability.spi.CancelResult
import com.kylinos.ai.capability.spi.ICapabilityCallback
import com.kylinos.ai.capability.spi.ICapabilityService
import com.kylinos.ai.capability.spi.ICancelCallback
import com.kylinos.ai.capability.spi.IRuntimeControlCallback
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.InvokeError
import com.kylinos.ai.capability.spi.InvokeRequest
import com.kylinos.ai.capability.spi.ResourceSnapshot
import com.kylinos.ai.capability.spi.ServiceDescriptor
import com.kylinos.ai.capability.spi.ServiceHealth
import com.kylinos.ai.capability.spi.SubscriptionRef
import java.io.FileNotFoundException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base class for a Service that is called through the RuntimeService.
 *
 * It loads the packaged descriptor, checks that calls come from the Runtime, validates arguments
 * against the capability's schema, keeps the entry points quick and tracks holds. State that must
 * outlive the component, such as jobs and holds, lives in the process rather than in the instance.
 *
 * The Runtime binds the Service when it is called and releases it after some minutes without use. The system may
 * freeze or end the process then, so report with [finishJob] and [finishSession] when long work is over.
 */
abstract class CapabilityService : Service() {
    /** Handles one invocation on a worker thread. An exception fails the call with unknown impact. */
    protected abstract fun onInvoke(call: CapabilityCall)

    /** Stops a job. Check that the job belongs to [callerId] and return whether the request was accepted. */
    protected open fun onCancelJob(callerId: String, sessionId: String?, projectId: String?, jobId: String): Boolean = false

    /** Read from memory. Called on a Binder thread. */
    protected open fun currentHealth(): HealthStatus = HealthStatus.READY

    /** Return false until jobs and external activities from an earlier process are accounted for. */
    protected open fun holdsRecovered(): Boolean = true

    /** What the running Service provides. The default is the packaged declaration. */
    protected open fun liveDescriptor(): ServiceDescriptor = declaration.toSpi()

    protected val holds: HoldTable get() = state.holds

    /**
     * The accepted job is over, whether it succeeded, failed or was cancelled. Call it from any thread, also when
     * the job ended before [CapabilityCall.accept]. Without it the Service stays bound until the limit of the job.
     * Outside of the Service, for example in an Activity, use the function of the companion object.
     */
    protected fun finishJob(jobId: String) = state.work.jobFinished(jobId)

    /** A stored job of an earlier process goes on. Like an accepted one it needs [finishJob] at its end. */
    protected fun resumeJob(jobId: String, maxRunTime: Duration = ActiveWork.LIMIT) = state.work.jobResumed(jobId, maxRunTime)

    /** The session returned by a call was closed or has expired. */
    protected fun finishSession(sessionId: String) = state.work.sessionFinished(sessionId)

    /** The declaration packaged with this component. */
    protected val declaration: ServiceDeclaration by lazy(::loadDeclaration)

    private val state: ProcessState by lazy { stateOf(javaClass) }

    final override fun onBind(intent: Intent): IBinder = binder

    /** Opens a subscription for [call]. Complete the call with [reference] afterwards. */
    protected fun openStream(call: CapabilityCall, subscriptionId: String): EventStream {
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

    private val binder = object : ICapabilityService.Stub() {
        override fun describe(): ServiceDescriptor {
            requireRuntime()
            return liveDescriptor()
        }

        override fun getHealth(): ServiceHealth {
            requireRuntime()
            return ServiceHealth().also {
                it.status = currentHealth().wire
                it.activeWork = state.activeWork()
            }
        }

        /** This SDK only knows version 1. A later one keeps [interfaceVersion] and checks it before it uses anything newer. */
        override fun setRuntimeCallbacks(interfaceVersion: Int, control: IRuntimeControlCallback?, events: IRuntimeEventCallback?) {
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

        override fun invoke(request: InvokeRequest, callback: ICapabilityCallback) {
            if (!isRuntime()) return request.files.orEmpty().asList().close()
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
                else -> (JsonSchema(capability.inputSchema).firstProblem(payload)
                    ?: CallFiles.problem(capability.inputSchema, payload, request.files.orEmpty().map { it.name }.toSet()))
                    ?.let { ErrorCodes.INVALID_REQUEST to it }
            }
            if (problem != null) {
                reject(request, callback, problem.first, problem.second)
                return
            }
            val lease = request.holdId?.let {
                state.holds.open(it, capability!!.exclusiveResource ?: ContractNames.RESOURCE_SYSTEM_UI, request.callerId, request.sessionId.orEmpty())
            }
            val call = CapabilityCall(request, callback, capability!!, payload!!, lease, state.work, ::getCacheDir) { state.calls.remove(it.invocationId, it) }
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
                val result = CancelResult().also {
                    it.requestId = request.requestId
                    it.accepted = accepted
                    if (!accepted) it.reason = "NOT_ACTIVE"
                }
                Retry.send(callback, "cancel result") { callback.onCancelResult(result) }
            }
        }
    }

    private fun run(call: CapabilityCall) {
        try {
            onInvoke(call)
        } catch (e: HoldReleasedException) {
            call.fail(ErrorCodes.CANCELLED, "the hold was released during the operation")
        } catch (e: Exception) {
            Log.e(TAG, "${call.capability.id} failed", e)
            call.fail(ErrorCodes.INTERNAL, "the Service failed: ${e.javaClass.simpleName}")
        }
    }

    private fun reject(request: InvokeRequest, callback: ICapabilityCallback, code: String, message: String) {
        val error = InvokeError().also {
            it.invocationId = request.invocationId
            it.code = code
            it.message = message
            it.execution = Execution.NOT_STARTED.wire
            it.holdState = request.holdId?.let { HoldState.RELEASED.wire }
        }
        request.files.orEmpty().asList().close()
        Retry.send(callback, "rejection") { callback.onError(error) }
    }

    private fun requireRuntime() {
        if (!isRuntime()) throw SecurityException("only the RuntimeService may call this interface")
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
        val owner = packageManager.getPermissionInfo(ContractNames.PERMISSION_BIND_CAPABILITY_SERVICE, 0).packageName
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
        val calls = ConcurrentHashMap<String, CapabilityCall>()
        val streams = ConcurrentHashMap<String, EventStream>()
        val work = ActiveWork()

        /** The Runtime forgets a call at its deadline, but it may still be running. One that is never answered must not count for good. */
        fun activeWork(): Int {
            val oldest = Instant.now().minus(ActiveWork.LIMIT)
            return work.count() + calls.values.count { it.deadline.isAfter(oldest) }
        }

        /** Without a Runtime the release is found through the next snapshot. */
        val holds = HoldTable { holdId ->
            control?.let { target -> Retry.send(target, "release of $holdId") { target.onResourceReleased(holdId) } }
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

    companion object {
        private const val TAG = "CapabilityService"
        private val STATES = ConcurrentHashMap<String, ProcessState>()

        private fun stateOf(service: Class<out CapabilityService>) = STATES.getOrPut(service.name, ::ProcessState)

        /** Like the function of the Service, for code of the same process that has no instance of [service]. */
        @JvmStatic
        fun finishJob(service: Class<out CapabilityService>, jobId: String) = stateOf(service).work.jobFinished(jobId)

        /** Like the function of the Service, for code of the same process that has no instance of [service]. */
        @JvmStatic
        fun finishSession(service: Class<out CapabilityService>, sessionId: String) = stateOf(service).work.sessionFinished(sessionId)
    }
}
