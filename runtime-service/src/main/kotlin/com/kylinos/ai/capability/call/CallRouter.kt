package com.kylinos.ai.capability.call

import android.os.RemoteException
import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeThreads
import com.kylinos.ai.capability.binding.BindOutcome
import com.kylinos.ai.capability.binding.BoundService
import com.kylinos.ai.capability.binding.ServiceBinding
import com.kylinos.ai.capability.catalog.Catalog
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.Payload
import com.kylinos.ai.capability.contract.RequestBody
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.RuntimeError
import com.kylinos.ai.capability.contract.RuntimeFile
import com.kylinos.ai.capability.contract.RuntimeRequest
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.event.EventHub
import com.kylinos.ai.capability.file.FileTable
import com.kylinos.ai.capability.file.NamedFile
import com.kylinos.ai.capability.file.closeAll
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.Permit
import com.kylinos.ai.capability.resource.AcquireResult
import com.kylinos.ai.capability.resource.HoldReconciler
import com.kylinos.ai.capability.resource.HoldRegistry
import com.kylinos.ai.capability.resource.Holder
import com.kylinos.ai.capability.spi.AttachedFile
import com.kylinos.ai.capability.spi.CancelRequest
import com.kylinos.ai.capability.spi.CancelResult
import com.kylinos.ai.capability.spi.ICapabilityCallback
import com.kylinos.ai.capability.spi.ICancelCallback
import com.kylinos.ai.capability.spi.InvokeError
import com.kylinos.ai.capability.spi.InvokeRequest
import com.kylinos.ai.capability.spi.InvokeResult
import com.kylinos.ai.capability.spi.ProgressEvent
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Admits, routes and settles calls. Holds no business state and never repeats a call by itself. */
class CallRouter(
    private val config: RuntimeConfig,
    private val threads: RuntimeThreads,
    private val telemetry: Telemetry,
    private val catalog: Catalog,
    private val holds: HoldRegistry,
    private val reconciler: HoldReconciler,
    private val events: EventHub,
    private val files: FileTable,
    private val bindingOf: (CatalogEntry) -> ServiceBinding?,
    private val callingUid: () -> Int,
    private val acceptsTerminal: (BoundService) -> Boolean,
) {
    val table = CallTable(config)
    private val ids = AtomicLong()

    /** Services keep invocations across a Runtime restart, so the IDs of two processes must differ. */
    private val idPrefix = "inv-${UUID.randomUUID().toString().take(8)}"

    /** [attached] came with the request over Binder. Uploads are named in the [body]. */
    fun call(connection: ClientConnection, request: RuntimeRequest, body: RequestBody.Call, permit: Permit, attached: List<NamedFile>) {
        val uploads = try {
            files.take(connection, body.files)
        } catch (e: FileTable.FileException) {
            attached.closeAll()
            return connection.respond(RuntimeResponse.notStarted(request.requestId, e.code, e.message!!))
        }
        val sent = attached + uploads
        val remaining = request.deadline.toEpochMilli() - Instant.now().toEpochMilli()
        if (remaining <= 0) {
            sent.closeAll()
            connection.respond(RuntimeResponse.notStarted(request.requestId, ErrorCodes.DEADLINE_EXCEEDED, "the deadline has passed"))
            return
        }
        val limit = remaining.coerceAtMost(config.maxCallMillis)
        val invocation = Invocation("$idPrefix-${ids.incrementAndGet()}", connection, request, body, permit, System.nanoTime() + limit * 1_000_000, sent)
        val refusal = table.add(invocation)
        if (refusal != null) {
            sent.closeAll()
            val code = if (refusal == CallTable.Refusal.DUPLICATE) ErrorCodes.INVALID_REQUEST else ErrorCodes.RESOURCE_EXHAUSTED
            telemetry.event(
                "call_refused", "request" to request.requestId, "service" to body.serviceId, "capability" to body.capabilityId,
                "reason" to refusal.name, "caller" to connection.caller.callerId, "package" to connection.caller.packageName,
            )
            connection.respond(RuntimeResponse.notStarted(request.requestId, code, refusal.message))
            return
        }
        // Checked once it is listed: a connection that ends right now is noticed here or by onConnectionClosed.
        if (!connection.open) return refuse(invocation, ErrorCodes.CONNECTION_LOST, "the connection was closed")
        invocation.timer = threads.after(limit) { expire(invocation) }
        if (attached.isEmpty()) return route(invocation, rebindsLeft = 1)
        files.inspect(files.laneOf(connection), attached) { problem ->
            if (problem == null) route(invocation, rebindsLeft = 1) else refuse(invocation, ErrorCodes.INVALID_REQUEST, problem)
        }
    }

    /** Resolves the target against the current catalog and waits for its binding. */
    private fun route(invocation: Invocation, rebindsLeft: Int) {
        // It may have ended while it waited for the catalog or a binding, and must not start a Service then.
        if (invocation.phase == Invocation.Phase.SETTLED) return
        val call = invocation.call
        // A withheld Service gets the same answer as one that is not installed, whatever else is wrong with the call.
        val entry = catalog.snapshot.entries[call.serviceId]?.takeIf { invocation.permit.allows(Operation.CALL, it, null) }
        if (entry != null && catalog.isSuspended(entry.identity.packageName)) {
            catalog.afterRefresh { threads.control.execute { route(invocation, rebindsLeft) } }
            return
        }
        val capability = entry?.declaration?.find(call.capabilityId, call.capabilityVersion)
        if (capability == null) {
            val versions = entry?.declaration?.capabilities.orEmpty().filter { it.id == call.capabilityId }
            if (versions.isEmpty()) {
                return refuse(invocation, ErrorCodes.CAPABILITY_UNAVAILABLE, "${call.serviceId}/${call.capabilityId} is not available")
            }
            return refuse(
                invocation, ErrorCodes.UNSUPPORTED_CAPABILITY_VERSION,
                "version ${call.capabilityVersion} is not available, offered: ${versions.joinToString { it.version.toString() }}",
            )
        }
        if (!invocation.permit.allows(Operation.CALL, entry, capability)) {
            return refuse(invocation, ErrorCodes.PERMISSION_DENIED, "the caller may not use this capability")
        }
        if (call.payload.encoding != capability.encoding) {
            return refuse(invocation, ErrorCodes.INVALID_REQUEST, "the capability expects ${capability.encoding}")
        }
        if (capability.retryPolicy == RetryPolicy.SAFE && call.idempotencyKey == null) {
            return refuse(invocation, ErrorCodes.INVALID_REQUEST, "the capability requires an idempotencyKey")
        }
        val resource = capability.exclusiveResource
        if (resource != null) {
            val holder = holderOf(invocation)
                ?: return refuse(invocation, ErrorCodes.INVALID_REQUEST, "an exclusive capability requires a sessionId")
            holds.wouldRefuse(resource, holder, entry.serviceId)?.let { return refuseResource(invocation, resource, it) }
            if (reconciler.suspension(entry.serviceId) != null) {
                reconciler.checkUncertain(entry.serviceId)
                return refuse(invocation, ErrorCodes.RESOURCE_UNCONFIRMED, "the holds of the Service are being checked")
            }
        }
        val binding = bindingOf(entry) ?: return refuse(invocation, ErrorCodes.CAPABILITY_UNAVAILABLE, "the Service was removed")
        synchronized(invocation) {
            invocation.entry = entry
            invocation.capability = capability
        }
        binding.whenBound(wanted = { invocation.phase != Invocation.Phase.SETTLED }) { outcome ->
            when (outcome) {
                is BindOutcome.Ready -> threads.control.execute { dispatch(invocation, entry, capability, outcome.bound) }
                is BindOutcome.Failed -> {
                    // The package may have changed while the call was waiting. Resolve it once more.
                    val replaced = catalog.isSuspended(entry.identity.packageName) || catalog.snapshot.entries[entry.serviceId] != entry
                    if (replaced && rebindsLeft > 0) threads.control.execute { route(invocation, rebindsLeft - 1) }
                    else refuse(invocation, outcome.code, outcome.message)
                }
            }
        }
    }

    /** Android apps may work without an Agent session. Behind a stream there can be several Agents, so it has to name one. */
    private fun holderOf(invocation: Invocation): Holder? {
        val caller = invocation.connection.caller
        val session = invocation.request.sessionId
            ?: invocation.connection.internalSessionId.takeIf { caller.kind == Caller.Kind.LOCAL || caller.kind == Caller.Kind.APP }
            ?: return null
        return Holder(caller.callerId, session)
    }

    private fun refuseResource(invocation: Invocation, resource: String, refused: AcquireResult.Refused) {
        if (refused.unconfirmed) {
            holds.servicesToCheck().forEach(reconciler::checkUncertain)
            refuse(invocation, ErrorCodes.RESOURCE_UNCONFIRMED, "$resource is being checked")
        } else {
            refuse(invocation, ErrorCodes.RESOURCE_BUSY, "$resource is in use")
        }
    }

    private fun dispatch(invocation: Invocation, entry: CatalogEntry, capability: CapabilityDeclaration, bound: BoundService) {
        bound.missing[capability.id to capability.version]?.let {
            return refuse(invocation, ErrorCodes.CAPABILITY_UNAVAILABLE, it)
        }
        val resource = capability.exclusiveResource
        val holder = if (resource != null) holderOf(invocation) else null
        synchronized(invocation) {
            if (invocation.phase != Invocation.Phase.PENDING) return
            if (invocation.isExpired) {
                return refuse(invocation, ErrorCodes.DEADLINE_EXCEEDED, "the deadline passed before dispatch")
            }
            // The access may have ended while the call was waiting for the binding.
            if (!invocation.permit.allows(Operation.CALL, entry, capability)) {
                return refuse(invocation, ErrorCodes.PERMISSION_DENIED, "the caller may not use this capability")
            }
            if (resource != null && holder != null) {
                val acquired = try {
                    holds.acquire(resource, holder, entry.serviceId, entry.identity.packageName, entry.identity.signerDigest, bound.generation)
                } catch (e: IOException) {
                    telemetry.failure("hold_acquire", e)
                    return refuse(invocation, ErrorCodes.INTERNAL, "the hold could not be recorded")
                }
                when (acquired) {
                    is AcquireResult.Refused -> return refuseResource(invocation, resource, acquired)
                    is AcquireResult.Granted -> invocation.holdId = acquired.holdId
                }
            }
            if (catalog.isSuspended(entry.identity.packageName) || bindingOf(entry)?.boundOrNull() !== bound) {
                invocation.holdId?.let(holds::withdraw)
                invocation.holdId = null
                return route(invocation, rebindsLeft = 0)
            }
            invocation.phase = Invocation.Phase.DISPATCHED
            invocation.bound = bound
            invocation.dispatchedNanos = System.nanoTime()
            try {
                bound.service.invoke(spiRequest(invocation, capability, holder), callbackFor(invocation, bound))
            } catch (e: RemoteException) {
                // A oneway transaction that throws was never delivered.
                invocation.phase = Invocation.Phase.PENDING
                invocation.holdId?.let(holds::withdraw)
                invocation.holdId = null
                // Small transactions report a full buffer like an ended process.
                val alive = bound.service.asBinder()?.isBinderAlive == true
                val code = if (alive) ErrorCodes.RESOURCE_EXHAUSTED else ErrorCodes.SERVICE_UNAVAILABLE
                return refuse(invocation, code, if (alive) "the Service does not take more requests" else "the Service process ended")
            }
            invocation.holdId?.let(holds::onDispatched)
        }
        telemetry.time("dispatch_wait", invocation.dispatchedNanos - invocation.startedNanos)
        telemetry.event(
            "call_dispatched", "request" to invocation.request.requestId, "invocation" to invocation.id,
            "service" to entry.serviceId, "capability" to capability.id, "generation" to bound.generation,
        )
    }

    private fun spiRequest(invocation: Invocation, capability: CapabilityDeclaration, holder: Holder?) =
        InvokeRequest().apply {
            invocationId = invocation.id
            requestId = invocation.request.requestId
            val caller = invocation.connection.caller
            callerId = caller.callerId
            callerName = caller.name
            callerPackageName = caller.packageName
            callerNameSelfReported = caller.nameSelfReported
            sessionId = holder?.sessionId ?: invocation.request.sessionId
            projectId = invocation.request.projectId
            capabilityId = capability.id
            capabilityVersion = capability.version.toString()
            idempotencyKey = invocation.call.idempotencyKey
            deadlineEpochMillis = invocation.request.deadline.toEpochMilli()
            holdId = invocation.holdId
            encoding = invocation.call.payload.encoding
            payload = invocation.call.payload.data.toUtf8()
            if (invocation.files.isNotEmpty()) files = invocation.files.map(::spiFile).toTypedArray()
        }

    /** Only a settled call closes its files, and it is settled after the request was sent or not at all. */
    private fun spiFile(named: NamedFile) = AttachedFile().apply {
        name = named.name
        mimeType = named.mimeType
        writable = named.file.writable
        content = named.file.access { it.descriptor }
    }

    private fun callbackFor(invocation: Invocation, bound: BoundService) = object : ICapabilityCallback.Stub() {
        private fun accepts(invocationId: String?) = callingUid() == bound.entry.identity.uid && invocationId == invocation.id

        override fun onProgress(event: ProgressEvent) {
            if (accepts(event.invocationId)) progress(invocation, bound, event)
        }

        override fun onComplete(result: InvokeResult) {
            val returned = files.receive(result.files)
            if (!accepts(result.invocationId) || !claimTerminal(invocation)) return returned.closeAll()
            if (returned.isEmpty()) return threads.control.execute { complete(invocation, bound, result, returned, null) }
            files.inspect(files.laneOf(bound.entry.serviceId), returned) { complete(invocation, bound, result, returned, it) }
        }

        override fun onError(error: InvokeError) {
            if (accepts(error.invocationId) && claimTerminal(invocation)) threads.control.execute { fail(invocation, bound, error) }
        }
    }

    private fun progress(invocation: Invocation, bound: BoundService, event: ProgressEvent) {
        val data = event.data ?: return
        synchronized(invocation) {
            if (invocation.phase != Invocation.Phase.DISPATCHED) return
            val now = System.nanoTime()
            if (now - invocation.progressWindowNanos > 1_000_000_000) {
                invocation.progressWindowNanos = now
                invocation.progressInWindow = 0
            }
            if (data.size > ContractLimits.MAX_PROGRESS_BYTES || ++invocation.progressInWindow > config.progressPerSecond) {
                telemetry.count("progress_dropped")
                return
            }
        }
        bound.eventLane.execute {
            val content = try {
                BoundedJson.raw(data, ContractLimits.MAX_PROGRESS_BYTES)
            } catch (e: MalformedJsonException) {
                telemetry.count("progress_dropped")
                return@execute
            }
            if (invocation.connection.open) {
                invocation.connection.channel.progress(buildJsonObject {
                    put("requestId", invocation.request.requestId)
                    put("sequence", event.sequence)
                    put("payload", Payload(ContractNames.ENCODING_JSON, content).toJson())
                })
            }
        }
    }

    /** Decided on the Binder thread, where callbacks still arrive in the order they were sent. */
    private fun claimTerminal(invocation: Invocation): Boolean = synchronized(invocation) {
        if (invocation.terminalSeen) telemetry.count("terminal_repeated")
        !invocation.terminalSeen.also { invocation.terminalSeen = true }
    }

    /** Runs before the result is forwarded, so the caller never sees an answer with an outdated hold. */
    private fun updateHold(invocation: Invocation, bound: BoundService, holdState: String?) {
        val holdId = invocation.holdId ?: return
        if (!acceptsTerminal(bound)) return
        if (!holds.onTerminal(holdId, bound.generation, wireValueOrNull<HoldState>(holdState))) {
            telemetry.event("hold_state_missing", "invocation" to invocation.id, "hold" to holdId)
            reconciler.checkRoutine(bound.entry.serviceId)
        }
        if (reconciler.suspension(bound.entry.serviceId) != null) reconciler.onUpdate(bound.entry.serviceId)
    }

    /** [fileProblem] tells how the [returned] files break the contract. */
    private fun complete(invocation: Invocation, bound: BoundService, result: InvokeResult, returned: List<NamedFile>, fileProblem: String?) {
        updateHold(invocation, bound, result.holdState)
        val requestId = invocation.request.requestId
        val subscription = result.subscriptionRef
        val owner = subscription?.subscriptionId?.let { id ->
            EventHub.Owner(
                EventHub.Key(bound.entry.serviceId, id), bound.generation, invocation.connection.caller.callerId,
                invocation.request.sessionId, invocation.request.projectId, requestId,
            )
        }
        val answered = synchronized(invocation) { invocation.phase == Invocation.Phase.SETTLED }
        if (answered) {
            // The caller was already told "unknown" and will never learn about this subscription.
            owner?.let(::cancelSubscription)
            return returned.closeAll()
        }
        val response = try {
            if (fileProblem != null) throw MalformedJsonException(fileProblem)
            val status = wireValueOrNull<CallStatus>(result.status)
            if (status != CallStatus.OK && status != CallStatus.ACCEPTED) throw MalformedJsonException("status is invalid")
            RuntimeResponse(
                requestId = requestId,
                status = status,
                result = payload(result.encoding, result.result),
                jobRef = result.jobRef?.let { ref ->
                    buildJsonObject {
                        put("serviceId", bound.entry.serviceId)
                        put("jobId", identifier("jobId", ref.jobId))
                        put("queryCapability", identifier("queryCapability", ref.queryCapability))
                    }
                },
                sessionRef = result.sessionRef?.let { reference(bound, "id", it.id, it.closeCapability, it.expiresAtEpochMillis) },
                subscriptionRef = subscription?.let { reference(bound, "subscriptionId", it.subscriptionId, it.closeCapability, it.expiresAtEpochMillis) },
            )
        } catch (e: MalformedJsonException) {
            invalidResponse(requestId, e.message)
        } catch (e: IllegalArgumentException) {
            invalidResponse(requestId, e.message)
        }
        fun currentBinding() = bindingOf(bound.entry)?.boundOrNull() === bound
        if (owner != null && response.status != CallStatus.UNKNOWN) {
            val refused = events.register(owner, invocation.connection, ::currentBinding)
            if (refused != null) {
                cancelSubscription(owner)
                returned.closeAll()
                settle(invocation, RuntimeResponse(requestId, CallStatus.ERROR, error = refused))
                return
            }
            // The call may finish after the access ended, its subscription may not start. Checked once it is
            // registered, so that it is found either here or by RuntimeCore.policyChanged.
            if (!invocation.permit.allows(Operation.CALL, bound.entry, invocation.capability)) {
                events.close(owner, ErrorCodes.PERMISSION_DENIED)
            }
        }
        val known = if (response.status == CallStatus.UNKNOWN) emptyList() else register(invocation, bound, returned)
        val told = settle(invocation, response.copy(files = known))
        // The deadline may have answered in the meantime, and then nobody learns about the files.
        if (!told) files.close(known.map { it.fileId })
        if (!told || response.status == CallStatus.UNKNOWN) returned.closeAll()
        if (owner == null || response.status == CallStatus.UNKNOWN) return
        if (told) events.activate(owner, ::currentBinding) else events.drop(owner)
    }

    /** Like a subscription, files do not outlive the access, however late they arrive. */
    private fun register(invocation: Invocation, bound: BoundService, returned: List<NamedFile>): List<RuntimeFile> {
        val known = files.register(invocation.connection, bound.entry.serviceId, returned)
        // Checked once they are registered, so that they are found either here or by RuntimeCore.policyChanged.
        if (known.isNotEmpty() && !invocation.permit.allows(Operation.CALL, bound.entry, invocation.capability)) files.close(known.map { it.fileId })
        return known
    }

    private fun fail(invocation: Invocation, bound: BoundService, error: InvokeError) {
        updateHold(invocation, bound, error.holdState)
        val requestId = invocation.request.requestId
        val response = try {
            RuntimeResponse(
                requestId = requestId,
                status = CallStatus.ERROR,
                result = payload(error.encoding, error.result),
                error = RuntimeError(
                    code = identifier("code", error.code),
                    message = error.message?.take(MAX_ERROR_MESSAGE),
                    // An absent or unknown value stays absent: the impact is not known.
                    execution = wireValueOrNull<Execution>(error.execution),
                ),
            )
        } catch (e: MalformedJsonException) {
            invalidResponse(requestId, e.message)
        }
        settle(invocation, response)
    }

    /** The Service finished in some way, but its answer cannot be trusted. */
    private fun invalidResponse(requestId: String, reason: String?) =
        RuntimeResponse.unknown(requestId, ErrorCodes.INVALID_SERVICE_RESPONSE, "the Service broke the contract: $reason")

    private fun payload(encoding: String?, data: ByteArray?): JsonObject? {
        if (data == null) return null
        if (encoding != ContractNames.ENCODING_JSON) throw MalformedJsonException("result encoding is not supported")
        val content = if (data.isEmpty()) JsonNull else BoundedJson.raw(data, ContractLimits.MAX_PAYLOAD_BYTES)
        return Payload(encoding, content).toJson()
    }

    private fun reference(bound: BoundService, idKey: String, id: String?, closeCapability: String?, expiresAt: Long) = buildJsonObject {
        put("serviceId", bound.entry.serviceId)
        put(idKey, identifier(idKey, id))
        closeCapability?.let { put("closeCapability", identifier("closeCapability", it)) }
        if (expiresAt > 0) put("expiresAt", Instant.ofEpochMilli(expiresAt).toString())
    }

    private fun identifier(name: String, value: String?): String =
        value?.takeIf(EnvelopeCodec::isValidId) ?: throw MalformedJsonException("$name is missing or invalid")

    private fun refuse(invocation: Invocation, code: String, message: String) {
        settle(invocation, RuntimeResponse.notStarted(invocation.request.requestId, code, message), onlyIn = Invocation.Phase.PENDING)
    }

    /** Answers the caller once. Later results of the same invocation only affect its hold. */
    private fun settle(invocation: Invocation, response: RuntimeResponse, onlyIn: Invocation.Phase? = null): Boolean {
        synchronized(invocation) {
            if (invocation.phase == Invocation.Phase.SETTLED) return false
            if (onlyIn != null && invocation.phase != onlyIn) return false
            invocation.phase = Invocation.Phase.SETTLED
            invocation.timer?.cancel(false)
        }
        table.remove(invocation)
        invocation.files.closeAll()
        val now = System.nanoTime()
        telemetry.time("call_total", now - invocation.startedNanos)
        if (invocation.dispatchedNanos != 0L) telemetry.time("call_service", now - invocation.dispatchedNanos)
        val outcome = response.error?.code ?: response.status.wire
        telemetry.count("result.$outcome")
        // Only for resolved targets, so that callers cannot create counters with invented names.
        invocation.capability?.let { telemetry.count("call.${invocation.call.serviceId}/${it.id}@${it.version}.$outcome") }
        telemetry.event(
            "call_settled", "request" to invocation.request.requestId, "invocation" to invocation.id,
            "service" to invocation.call.serviceId, "capability" to invocation.call.capabilityId,
            "status" to response.status.wire, "code" to response.error?.code, "execution" to response.error?.execution?.wire,
            "caller" to invocation.connection.caller.callerId, "package" to invocation.connection.caller.packageName,
            "elapsed" to (now - invocation.startedNanos) / 1_000_000,
        )
        invocation.connection.respond(response)
        return true
    }

    private fun expire(invocation: Invocation) {
        // The answer has arrived and is about to be processed.
        if (synchronized(invocation) { invocation.terminalSeen }) return
        val requestId = invocation.request.requestId
        if (settle(invocation, RuntimeResponse.notStarted(requestId, ErrorCodes.DEADLINE_EXCEEDED, "the deadline passed before dispatch"), onlyIn = Invocation.Phase.PENDING)) return
        if (!settle(invocation, RuntimeResponse.unknown(requestId, ErrorCodes.DEADLINE_EXCEEDED, "no result was received before the deadline"))) return
        val bound = invocation.bound ?: return
        if (invocation.capability?.cancellable == true) {
            sendCancel(bound, cancelRequest(invocation.connection, invocation.request) { invocationId = invocation.id }, IGNORE_CANCEL_RESULT)
        }
        if (invocation.holdId != null) {
            // Neither the timeout nor the cancellation proves that the resource is free.
            threads.after(config.holdCheckAfterTimeoutMillis) { reconciler.checkRoutine(bound.entry.serviceId) }
        }
    }

    /** Ends calls that can no longer get an answer because the binding is gone. */
    fun onBindingLost(serviceId: String, generation: Long) {
        for (invocation in table.ofService(serviceId)) {
            // An answer that arrived before the end of the process is still authoritative.
            if (synchronized(invocation) { invocation.bound?.generation != generation || invocation.terminalSeen }) continue
            settle(
                invocation,
                RuntimeResponse.unknown(invocation.request.requestId, ErrorCodes.SERVICE_DISCONNECTED, "the Service went away before answering"),
                onlyIn = Invocation.Phase.DISPATCHED,
            )
        }
    }

    /** Nobody waits for these calls any more. Dispatched ones run on so that their holds are settled. */
    fun onConnectionClosed(connection: ClientConnection) {
        for (invocation in table.of(connection)) refuse(invocation, ErrorCodes.CONNECTION_LOST, "the connection was closed")
    }

    /** Ends the calls to these Services that have not started. Those that have keep their answer. */
    fun withhold(connection: ClientConnection, services: Set<String>) {
        for (invocation in table.of(connection).filter { it.call.serviceId in services }) {
            refuse(invocation, ErrorCodes.PERMISSION_DENIED, "the caller may not use this capability")
        }
    }

    /**
     * Cancels a call in flight. The target must belong to the same connection, session and project.
     * [finish] receives whether the cancellation was accepted.
     */
    fun cancelCall(
        connection: ClientConnection, request: RuntimeRequest, permit: Permit, targetRequestId: String, finish: (Boolean, String?) -> Unit,
    ) {
        val target = table.find(connection, targetRequestId)
            ?.takeIf { it.request.sessionId == request.sessionId && it.request.projectId == request.projectId }
            ?.takeIf { mayCancel(permit, it) }
            ?: return finish(false, "NOT_IN_FLIGHT")
        val withdrawn = settle(
            target,
            RuntimeResponse.notStarted(targetRequestId, ErrorCodes.CANCELLED, "cancelled before dispatch"),
            onlyIn = Invocation.Phase.PENDING,
        )
        if (withdrawn) return finish(true, null)
        // Taking the monitor waits for a dispatch in progress, so the Service sees the call first.
        val bound = synchronized(target) { target.bound.takeIf { target.phase == Invocation.Phase.DISPATCHED } }
            ?: return finish(false, "NOT_IN_FLIGHT")
        if (target.capability?.cancellable != true) return finish(false, "NOT_CANCELLABLE")
        forwardCancel(bound, cancelRequest(connection, request) { invocationId = target.id }, finish)
    }

    /** Without an entry nothing was sent yet, and withdrawing the call concerns no Service. */
    private fun mayCancel(permit: Permit, target: Invocation): Boolean = synchronized(target) {
        target.entry?.let { permit.allows(Operation.CANCEL, it, target.capability) } != false
    }

    fun forwardCancel(bound: BoundService, request: CancelRequest, finish: (Boolean, String?) -> Unit) {
        val callback = object : ICancelCallback.Stub() {
            override fun onCancelResult(result: CancelResult) {
                if (callingUid() == bound.entry.identity.uid && result.requestId == request.requestId) {
                    threads.control.execute { finish(result.accepted, result.reason) }
                }
            }
        }
        if (!sendCancel(bound, request, callback)) finish(false, "SERVICE_UNAVAILABLE")
    }

    fun cancelRequest(connection: ClientConnection, request: RuntimeRequest, target: CancelRequest.() -> Unit) = CancelRequest().apply {
        requestId = request.requestId
        callerId = connection.caller.callerId
        sessionId = request.sessionId
        projectId = request.projectId
        target()
    }

    /** The subscriber is gone, so the Service should stop producing events. Best effort. */
    fun cancelSubscription(owner: EventHub.Owner) = threads.control.execute {
        val bound = catalog.snapshot.entries[owner.key.serviceId]?.let(bindingOf)?.boundOrNull()
        if (bound?.generation == owner.generation) {
            sendCancel(
                bound,
                CancelRequest().apply {
                    requestId = "runtime:${owner.requestId}"
                    callerId = owner.callerId
                    sessionId = owner.sessionId
                    projectId = owner.projectId
                    subscriptionId = owner.key.subscriptionId
                },
                IGNORE_CANCEL_RESULT,
            )
        }
    }

    private fun sendCancel(bound: BoundService, request: CancelRequest, callback: ICancelCallback): Boolean = try {
        if (bindingOf(bound.entry)?.boundOrNull() !== bound) false else {
            bound.service.cancel(request, callback)
            true
        }
    } catch (e: RemoteException) {
        telemetry.event("cancel_not_delivered", "service" to bound.entry.serviceId, "request" to request.requestId)
        false
    }

    private companion object {
        const val MAX_ERROR_MESSAGE = 512

        val IGNORE_CANCEL_RESULT = object : ICancelCallback.Stub() {
            override fun onCancelResult(result: CancelResult) = Unit
        }
    }
}
