package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HoldState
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
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonElement

/** One invocation. Answer it exactly once with [complete], [accept] or [fail], from any thread. */
class CapabilityCall internal constructor(
    private val request: InvokeRequest,
    private val callback: ICapabilityCallback,
    val capability: CapabilityDeclaration,
    val payload: JsonElement,
    /** Present when the capability declares an exclusive resource. */
    val lease: HoldLease?,
    private val onAnswered: (CapabilityCall) -> Unit,
) {
    val invocationId: String get() = request.invocationId

    /** Confirmed by the host. Session and project only describe the context and grant nothing. */
    val callerId: String get() = request.callerId

    /** Optional, non-unique app label or paired name. Never use display metadata for ownership or access. */
    val callerName: String? get() = request.callerName
    /** Package verified at connect time, if known. May accompany a self-reported name. */
    val callerPackageName: String? get() = request.callerPackageName
    /** True for a paired agent's own name. False for an app-provided label or no name. */
    val callerNameSelfReported: Boolean get() = request.callerNameSelfReported

    val sessionId: String? get() = request.sessionId
    val projectId: String? get() = request.projectId
    val idempotencyKey: String? get() = request.idempotencyKey
    val deadline: Instant get() = Instant.ofEpochMilli(request.deadlineEpochMillis)

    private val answered = AtomicBoolean()
    private val progressSequence = AtomicLong()
    private val cancelActions = mutableListOf<() -> Unit>()

    @Volatile
    var isCancelled = false
        private set

    /** Runs [action] when cancellation arrives, or right away when it already did. Must return quickly. */
    fun onCancel(action: () -> Unit) {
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

    /** [hold] tells what happens to the lease: keep it for later operations or release it (default). */
    fun complete(
        result: JsonElement? = null,
        session: SessionRef? = null,
        subscription: SubscriptionRef? = null,
        hold: HoldState = HoldState.RELEASED,
    ) = answer(CallStatus.OK, result, hold) {
        it.sessionRef = session
        it.subscriptionRef = subscription
    }

    /** The job is stored and will continue on its own. Commit job and idempotency key before calling this. */
    fun accept(jobId: String, queryCapability: String, result: JsonElement? = null, hold: HoldState = HoldState.RELEASED) =
        answer(CallStatus.ACCEPTED, result, hold) {
            it.jobRef = JobRef().also { ref ->
                ref.jobId = jobId
                ref.queryCapability = queryCapability
            }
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
        onAnswered(this)
        val answer = InvokeResult().also {
            it.invocationId = invocationId
            it.status = status.wire
            it.encoding = bytes?.let { ContractNames.ENCODING_JSON }
            it.result = bytes
            it.holdState = state?.wire
            fill(it)
        }
        sendAnswer { callback.onComplete(answer) }
    }

    /**
     * Without an answer the caller gets "unknown" from the Runtime, or finds a job again with its key.
     * A release that was only part of the answer is announced to the Runtime that runs now.
     */
    private fun sendAnswer(call: () -> Unit) =
        Retry.send(callback, "answer of $invocationId", onGone = { lease?.announceIfReleased() }, call = call)
}
