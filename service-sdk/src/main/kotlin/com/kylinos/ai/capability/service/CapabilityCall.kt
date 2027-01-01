package com.kylinos.ai.capability.service

import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.ParentCall
import com.kylinos.ai.capability.contract.sendOneway
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.spi.ICapabilityCallback
import com.kylinos.ai.capability.spi.InvokeError
import com.kylinos.ai.capability.spi.InvokeRequest
import com.kylinos.ai.capability.spi.InvokeResult
import com.kylinos.ai.capability.spi.JobRef
import com.kylinos.ai.capability.spi.ProgressEvent
import com.kylinos.ai.capability.spi.SessionRef
import com.kylinos.ai.capability.spi.SubscriptionRef
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonElement

/**
 * One invocation. Answer it exactly once with [complete], [accept] or [fail], from any thread. Pass it to the client
 * SDK when another Service has to be called for the answer.
 */
class CapabilityCall internal constructor(
    private val request: InvokeRequest,
    private val callback: ICapabilityCallback,
    val capability: CapabilityDeclaration,
    val payload: JsonElement,
    /** Present when the capability declares an exclusive resource. */
    val lease: HoldLease?,
    private val work: ActiveWork,
    cacheDir: () -> File,
    private val onAnswered: (CapabilityCall) -> Unit,
) : ParentCall {
    val invocationId: String get() = request.invocationId

    /** Confirmed by the host. Session and project only describe the context and grant nothing. */
    val callerId: String get() = request.callerId

    /** Optional, non-unique app label or paired name. Never use display metadata for ownership or access. */
    val callerName: String? get() = request.callerName
    /** Package verified at connect time, if known. May accompany a self-reported name. */
    val callerPackageName: String? get() = request.callerPackageName
    /** True for a paired agent's own name. False for an app-provided label or no name. */
    val callerNameSelfReported: Boolean get() = request.callerNameSelfReported

    override val sessionId: String? get() = request.sessionId
    override val projectId: String? get() = request.projectId
    val idempotencyKey: String? get() = request.idempotencyKey
    override val deadline: Instant get() = Instant.ofEpochMilli(request.deadlineEpochMillis)

    private val files = CallFiles(request.files, capability.inputSchema, payload)
    private val cacheDir by lazy(cacheDir)
    private val answered = AtomicBoolean()
    private val progressSequence = AtomicLong()
    private val cancelActions = mutableListOf<() -> Unit>()

    @Volatile
    override var isCancelled = false
        private set

    override fun onCancel(action: () -> Unit) {
        val now = synchronized(cancelActions) { isCancelled.also { if (!it) cancelActions += action } }
        if (now) action()
    }

    internal fun cancel(): Boolean {
        if (answered.get()) return false
        val actions = synchronized(cancelActions) {
            isCancelled = true
            cancelActions.toList().also { cancelActions.clear() }
        }
        actions.forEach { it() }
        return true
    }

    /** The file for a parameter marked with "x-file". Use [files] when the parameter is optional or takes several. */
    fun file(parameter: String): ReceivedFile = files(parameter).single()

    /** The files for a parameter marked with "x-file", empty when the caller left it out. */
    fun files(parameter: String): List<ReceivedFile> = files.received(parameter)

    /**
     * Sends [file] with the result. Refer to it there by its name, which has to be unique within the call. The caller
     * reads it whenever it wants, so do not change a file after it was attached. A private file may be deleted once the
     * call is answered. One in shared storage has to stay, because it cannot be read any more without its name.
     *
     * With [writable] the caller may change the file itself. The Service does not learn when that is finished. Keep the
     * file read-only and offer a capability that saves a new version when the content needs a check, or when the
     * Service writes the file as well.
     *
     * Files are only sent by [complete] and [accept].
     */
    fun attach(file: File, mimeType: String? = null, writable: Boolean = false) =
        files.attach(file.name, mimeType, writable, CallFiles.publicPath(file)) {
            ParcelFileDescriptor.open(file, if (writable) ParcelFileDescriptor.MODE_READ_WRITE else ParcelFileDescriptor.MODE_READ_ONLY)
        }

    /** Sends [bytes] as a file. Nothing is left behind in the storage of the Service. */
    fun attach(name: String, bytes: ByteArray, mimeType: String? = null) = files.attach(name, mimeType, writable = false, publicPath = null) {
        val file = File.createTempFile("attached", null, cacheDir)
        try {
            file.writeBytes(bytes)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            file.delete()
        }
    }

    /** Best effort. The Runtime limits rate and size. */
    fun progress(data: JsonElement) {
        if (answered.get()) return
        val event = ProgressEvent().also {
            it.invocationId = invocationId
            it.sequence = progressSequence.incrementAndGet()
            it.encoding = ContractNames.ENCODING_JSON
            it.data = data.toUtf8()
        }
        sendOneway(callback) { callback.onProgress(event) }
    }

    /**
     * [hold] tells what happens to the lease: keep it for later operations or release it (default).
     *
     * With a [session] the Runtime keeps the Service bound until [CapabilityService.finishSession], until the
     * session expires, or for an hour. Return the session again with later answers to extend that.
     */
    fun complete(
        result: JsonElement? = null,
        session: SessionRef? = null,
        subscription: SubscriptionRef? = null,
        hold: HoldState = HoldState.RELEASED,
    ) = answer(CallStatus.OK, result, hold) {
        it.sessionRef = session
        it.subscriptionRef = subscription
        session?.id?.let { id -> work.sessionReturned(id, session.expiresAtEpochMillis) }
    }

    /**
     * The job is stored and will continue on its own. Commit job and idempotency key before calling this.
     *
     * The Runtime keeps the Service bound until [CapabilityService.finishJob], and for [maxRunTime] at most. Each
     * job needs an ID of its own.
     */
    fun accept(
        jobId: String,
        queryCapability: String,
        result: JsonElement? = null,
        hold: HoldState = HoldState.RELEASED,
        maxRunTime: Duration = ActiveWork.LIMIT,
    ) = answer(CallStatus.ACCEPTED, result, hold) {
        it.jobRef = JobRef().also { ref ->
            ref.jobId = jobId
            ref.queryCapability = queryCapability
        }
        work.jobAccepted(jobId, maxRunTime)
    }

    /** Leave [execution] null when the impact is not known. Never guess NOT_STARTED. */
    fun fail(
        code: String,
        message: String? = null,
        execution: Execution? = null,
        result: JsonElement? = null,
        hold: HoldState = HoldState.RELEASED,
    ) {
        if (!answered.compareAndSet(false, true)) return
        val bytes = result?.toUtf8()?.takeIf { it.size <= ContractLimits.MAX_PAYLOAD_BYTES }
        val state = lease?.settle(hold)
        onAnswered(this)
        val error = InvokeError().also {
            it.invocationId = invocationId
            it.code = code
            it.message = message
            it.execution = execution?.wire
            it.encoding = bytes?.let { ContractNames.ENCODING_JSON }
            it.result = bytes
            it.holdState = state?.wire
        }
        sendAnswer { callback.onError(error) }
    }

    private fun answer(status: CallStatus, result: JsonElement?, hold: HoldState, fill: (InvokeResult) -> Unit) {
        val bytes = result?.toUtf8()
        if (bytes != null && bytes.size > ContractLimits.MAX_PAYLOAD_BYTES) {
            fail(ErrorCodes.RESPONSE_TOO_LARGE, "the result exceeds ${ContractLimits.MAX_PAYLOAD_BYTES} bytes", Execution.EXECUTED, hold = hold)
            return
        }
        if (!answered.compareAndSet(false, true)) return
        val state = lease?.settle(hold)
        val attached = files.finish()
        val answer = InvokeResult().also {
            it.invocationId = invocationId
            it.status = status.wire
            it.encoding = bytes?.let { ContractNames.ENCODING_JSON }
            it.result = bytes
            it.holdState = state?.wire
            it.files = attached
            fill(it)
        }
        // After fill, so that there is no moment in which neither the call nor its job counts.
        onAnswered(this)
        sendAnswer { callback.onComplete(answer) }
    }

    /**
     * Without an answer the caller gets "unknown" from the Runtime, or finds a job again with its key.
     * A release that was only part of the answer is announced to the Runtime that runs now. Files stay open until
     * the answer has left, because it is sent again while the Runtime is busy.
     */
    private fun sendAnswer(call: () -> Unit) =
        Retry.send(callback, "answer of $invocationId", onGone = { lease?.announceIfReleased() }, onEnd = files::close, call = call)
}
