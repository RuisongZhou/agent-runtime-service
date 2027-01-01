package com.kylinos.ai.capability

import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.binding.BindOutcome
import com.kylinos.ai.capability.binding.BindingState
import com.kylinos.ai.capability.binding.BoundService
import com.kylinos.ai.capability.binding.ServiceBinder
import com.kylinos.ai.capability.binding.ServiceBinding
import com.kylinos.ai.capability.binding.ServiceProcesses
import com.kylinos.ai.capability.binding.SyncLane
import com.kylinos.ai.capability.call.CallRouter
import com.kylinos.ai.capability.catalog.Catalog
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.catalog.CatalogIssue
import com.kylinos.ai.capability.catalog.PackageScanner
import com.kylinos.ai.capability.connection.ClientChannel
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.connection.ClientConnection.WakeUp
import com.kylinos.ai.capability.contract.CancelTarget
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.Delivery
import com.kylinos.ai.capability.contract.DescriptorCheck
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.HealthStatus
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.InvalidEnvelopeException
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.RequestBody
import com.kylinos.ai.capability.contract.RuntimeRequest
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.Welcome
import com.kylinos.ai.capability.contract.sendOneway
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.event.EventHub
import com.kylinos.ai.capability.file.FileStorage
import com.kylinos.ai.capability.file.FileTable
import com.kylinos.ai.capability.file.NamedFile
import com.kylinos.ai.capability.file.closeAll
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.CallerPolicy
import com.kylinos.ai.capability.policy.Permit
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.resource.HoldOwner
import com.kylinos.ai.capability.resource.HoldReconciler
import com.kylinos.ai.capability.resource.HoldRegistry
import com.kylinos.ai.capability.resource.HoldStore
import com.kylinos.ai.capability.spi.AttachedFile
import com.kylinos.ai.capability.spi.IEventCredit
import com.kylinos.ai.capability.spi.IRuntimeControlCallback
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.ServiceEvent
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Everything the core needs from the platform it runs on. */
class RuntimePlatform(
    val scanner: PackageScanner,
    val binder: ServiceBinder,
    val holdStore: HoldStore,
    val fileStorage: FileStorage,
    val buildId: String,
    /** UID of the process whose Binder call is being handled. */
    val callingUid: () -> Int,
    val policy: CallerPolicy = CallerPolicy.ADMITTED,
)

/** The single RuntimeService instance of the host, independent of transports and Android components. */
class RuntimeCore(
    private val platform: RuntimePlatform,
    private val telemetry: Telemetry,
    private val config: RuntimeConfig = RuntimeConfig(),
) : AutoCloseable {
    val instanceId: String = UUID.randomUUID().toString()
    private val startedNanos = System.nanoTime()

    private val threads = RuntimeThreads { telemetry.failure("task", it) }
    private val generations = AtomicLong()
    private val connections = ConcurrentHashMap<Long, ClientConnection>()
    private val bindings = HashMap<String, ServiceBinding>()
    private val draining = ConcurrentHashMap.newKeySet<ServiceBinding>()

    /** Set once the first catalog is published and holds of the previous process are being checked. */
    @Volatile
    private var recovered = false

    val catalog = Catalog(platform.scanner, threads.catalog, telemetry, instanceId).apply {
        (platform.policy as? Pairings)?.takeIf { it.serviceFile != null }?.let(::loadApprovals)
    }
    private val processes = ServiceProcesses()
    private val holds = HoldRegistry(platform.holdStore, telemetry)
    private val reconciler = HoldReconciler(holds, threads, config, telemetry, processes, platform.scanner::isInstalled) { serviceId ->
        catalog.snapshot.entries[serviceId]?.let(::bindingOf)
    }
    private val events = EventHub(config, telemetry) { router.cancelSubscription(it) }
    private val files = FileTable(config, threads, platform.fileStorage)
    private val router: CallRouter = CallRouter(
        config, threads, telemetry, catalog, holds, reconciler, events, files, ::bindingOf, platform.callingUid,
        { bound ->
            synchronized(bindings) { bindings[bound.entry.serviceId] }?.boundOrNull() === bound ||
                draining.any { it.boundOrNull() === bound }
        },
    )

    fun start() {
        catalog.onChange = ::onCatalogChange
        catalog.refreshAll()
        catalog.afterRefresh(::recoverHolds)
        threads.every(config.catalogRescanMillis) { catalog.refreshAll() }
        threads.every(config.holdStaleMillis) {
            holds.staleServices(config.holdStaleMillis).forEach(reconciler::checkRoutine)
            holds.servicesToCheck().forEach(reconciler::checkUncertain)
        }
        threads.every(config.fileIdleMillis / 10) { files.closeIdle() }
        telemetry.event("runtime_started", "instance" to instanceId, "build" to platform.buildId)
    }

    /** After a restart only Services named in the record are contacted, unless the record itself was lost. */
    private fun recoverHolds() {
        val affected = if (holds.recordLost) {
            catalog.snapshot.entries.values
                .filter { entry -> entry.declaration.capabilities.any { it.exclusiveResource != null } }
                .let(holds::requireReports)
        } else {
            holds.holds().map { it.serviceId }.distinct()
        }
        if (affected.isNotEmpty()) telemetry.event("hold_recovery", "services" to affected.size, "record_lost" to holds.recordLost)
        affected.forEach(reconciler::checkUncertain)
        recovered = true
    }

    /** Runs [action] later without blocking the caller. For channels that have to retry a delivery. */
    fun after(millis: Long, action: () -> Unit): Future<*> = threads.after(millis, action = action)

    // Connections

    sealed interface ConnectResult {
        class Connected(val connection: ClientConnection, val welcome: Welcome) : ConnectResult
        class Refused(val code: String, val message: String) : ConnectResult
    }

    /** Why no protocol version suits both sides, or null when there is one. */
    fun protocolProblem(hello: Hello): ConnectResult.Refused? =
        if (protocolOf(hello) != null) null else unsupportedProtocol(hello)

    private fun unsupportedProtocol(hello: Hello): ConnectResult.Refused {
        val newer = hello.protocolVersions.isNotEmpty() && hello.protocolVersions.all { (it.toIntOrNull() ?: 0) > InterfaceVersions.CLIENT.max }
        return ConnectResult.Refused(
            if (newer) ErrorCodes.RUNTIME_OUTDATED else ErrorCodes.UNSUPPORTED_PROTOCOL,
            "supported protocol versions: ${InterfaceVersions.CLIENT}",
        )
    }

    private fun protocolOf(hello: Hello): String? = InterfaceVersions.CLIENT.names().lastOrNull { it in hello.protocolVersions }

    fun connect(hello: Hello, caller: Caller, channel: ClientChannel): ConnectResult {
        val protocol = protocolOf(hello) ?: return unsupportedProtocol(hello)
        if (connections.size >= config.maxConnections) {
            return ConnectResult.Refused(ErrorCodes.RESOURCE_EXHAUSTED, "too many connections")
        }
        val connection = ClientConnection(generations.incrementAndGet(), caller, channel, instanceId, threads.serial(threads.calls))
        if (connections.isEmpty()) {
            // An idle process can be cached by the system, which delays package broadcasts.
            connection.catalogCurrent = false
            catalog.refreshAll()
            catalog.afterRefresh { connection.catalogCurrent = true }
        }
        connections[connection.generation] = connection
        // Checked once it is listed: access that ends right now is noticed here or by policyChanged.
        if (!platform.policy.admits(caller)) {
            connections.remove(connection.generation)
            return ConnectResult.Refused(ErrorCodes.PERMISSION_DENIED, "the access was withdrawn")
        }
        telemetry.event("connected", "caller" to caller.callerId, "package" to caller.packageName, "connection" to connection.generation)
        val welcome = Welcome(
            protocol, instanceId, platform.buildId, catalog.snapshot.revision,
            config.maxInFlightPerConnection, Instant.now(),
        )
        return ConnectResult.Connected(connection, welcome)
    }

    fun disconnect(connection: ClientConnection, reason: String) {
        if (!connection.markClosed()) return
        connections.remove(connection.generation)
        telemetry.event(
            "disconnected", "caller" to connection.caller.callerId, "package" to connection.caller.packageName,
            "connection" to connection.generation, "reason" to reason,
        )
        connection.channel.close(reason)
        threads.control.execute {
            router.onConnectionClosed(connection)
            events.closeConnection(connection)
            files.closeConnection(connection)
        }
        // Lets go of requests that wait, or leaves that to their wake-up. One that starts to wait after this does so in its own run.
        if (connection.hasWaiting) tryHandleWaiting(connection)
    }

    /**
     * Makes the open connections of a caller follow a policy that just changed. Requests already do.
     * Calls that were dispatched may finish, but nothing else of a [withdrawn] Service is delivered, not even
     * when it is allowed again later. The caller makes sure that this only happens after the return.
     */
    fun policyChanged(callerId: String, withdrawn: Set<String>) {
        for (connection in connections.values.filter { it.caller.callerId == callerId }) {
            // In this order nothing slips through: calls start subscriptions, and subscriptions queue events.
            router.withhold(connection, withdrawn)
            events.closeServices(connection, withdrawn, ErrorCodes.PERMISSION_DENIED)
            files.closeServices(connection, withdrawn)
            connection.channel.withhold(withdrawn)
            if (platform.policy.admits(connection.caller)) connection.channel.catalogChanged(catalog.snapshot.revision)
            else closeWhenIdle(connection)
        }
    }

    /** Idle twice in a row, because a call leaves the table shortly before its answer is on the way. */
    private fun closeWhenIdle(connection: ClientConnection, wasIdle: Boolean = false) {
        if (!connection.open) return
        val idle = router.table.of(connection).isEmpty()
        if (idle && wasIdle) disconnect(connection, "the access was withdrawn")
        else threads.after(IDLE_CHECK_MILLIS) { closeWhenIdle(connection, idle) }
    }

    /** The Service, unless the request may not use it. A withheld one looks like one that is not installed. */
    private fun visible(permit: Permit, operation: Operation, serviceId: String): CatalogEntry? =
        catalog.snapshot.entries[serviceId]?.takeIf { permit.allows(operation, it, null) }

    // Requests. These methods only hand over to a pool and are safe to call from Binder threads.

    /** Takes over the descriptors of the [attached] files. */
    fun submit(connection: ClientConnection, operation: Operation, message: ByteArray, attached: Array<out AttachedFile?>? = null) =
        submit(connection, operation, files.receive(attached)) { EnvelopeCodec.decodeRequest(operation, message) }

    /** [content] is the part of a file that came in the same frame. */
    fun submit(connection: ClientConnection, operation: Operation, message: JsonObject, content: FramePart? = null) =
        submit(connection, operation, emptyList()) { EnvelopeCodec.decodeRequest(operation, message, content) }

    private fun submit(connection: ClientConnection, operation: Operation, attached: List<NamedFile>, decode: () -> RuntimeRequest) {
        if (!connection.open) return attached.closeAll()
        // Before the request waits for anything, because the access may end and return in the meantime.
        val permit = catalog.permit(platform.policy.permit(connection.caller))
        // Nothing on the lane blocks, so a cancellation in the same order is quick as well.
        val limit = config.maxUnreadPerConnection + if (operation == Operation.CANCEL) config.maxControlPerConnection else 0
        if (connection.unread.incrementAndGet() > limit) {
            attached.closeAll()
            return refuse(connection, decode, "too many unread requests")
        }
        try {
            connection.lane.execute {
                // Read before the catalog is looked at, because that may become outdated while reading.
                var waits = false
                try {
                    decoded(connection, decode) { request ->
                        connection.waiting.addLast(ClientConnection.Waiting(attached) { handle(connection, request, permit, attached) })
                        waits = true
                    }
                } finally {
                    if (!waits) {
                        connection.unread.decrementAndGet()
                        attached.closeAll()
                    }
                }
                handleWaiting(connection)
            }
        } catch (e: RejectedExecutionException) {
            attached.closeAll()
            refuse(connection, decode, "too many requests at once")
        }
    }

    /**
     * Answers a request that did not get onto the lane, on the thread that brought it. That thread belongs to the
     * client's channel and must not see any failure.
     */
    private fun refuse(connection: ClientConnection, decode: () -> RuntimeRequest, reason: String) {
        connection.unread.decrementAndGet()
        // Nobody reads the answer any more. This is also how the Runtime stops.
        if (!connection.open) return
        telemetry.count("entry_rejected")
        try {
            decoded(connection, decode) {
                connection.respond(RuntimeResponse.notStarted(it.requestId, ErrorCodes.RESOURCE_EXHAUSTED, reason))
            }
        } catch (e: Exception) {
            telemetry.failure("refusal", e)
        }
    }

    /**
     * Runs on the lane and never blocks it. A request that has to wait keeps its place ahead of later ones.
     * When it returns, either nothing waits or a wake-up is scheduled.
     */
    private fun handleWaiting(connection: ClientConnection) {
        connection.wakeUp.compareAndSet(WakeUp.QUEUED, WakeUp.NONE)
        while (connection.waiting.isNotEmpty()) {
            if (!recovered || !connection.catalogCurrent || catalog.trustRefreshPending) {
                // In this order: either this run sees that the connection has ended, or disconnect sees what waits.
                connection.hasWaiting = true
                if (connection.open) {
                    // Nothing is answered from an outdated catalog or before old holds are known.
                    scheduleWakeUp(connection, catalog::afterRefresh)
                    return
                }
                connection.unread.addAndGet(-connection.waiting.size)
                connection.waiting.forEach { it.files.closeAll() }
                connection.waiting.clear()
                break
            }
            val next = connection.waiting.removeFirst()
            connection.unread.decrementAndGet()
            try {
                next.handle()
            } catch (e: Exception) {
                // The ones behind it have no other run.
                telemetry.failure("task", e)
            }
        }
        connection.hasWaiting = false
    }

    private fun scheduleWakeUp(connection: ClientConnection, schedule: (() -> Unit) -> Unit) {
        if (connection.wakeUp.compareAndSet(WakeUp.NONE, WakeUp.SCHEDULED)) schedule { wakeUp(connection) }
    }

    private fun wakeUp(connection: ClientConnection) {
        // In this order: a request that relied on this wake-up is noticed here, and a later one schedules its own.
        connection.wakeUp.set(WakeUp.NONE)
        if (!connection.hasWaiting || !connection.wakeUp.compareAndSet(WakeUp.NONE, WakeUp.QUEUED)) return
        if (tryHandleWaiting(connection)) return
        // Tried again later, unless an earlier run has dealt with everything in the meantime.
        if (!connection.wakeUp.compareAndSet(WakeUp.QUEUED, WakeUp.NONE) || !connection.hasWaiting) return
        try {
            scheduleWakeUp(connection) { threads.after(WAITING_RETRY_MILLIS, action = it) }
        } catch (e: RejectedExecutionException) {
            // The Runtime is stopping.
        }
    }

    /** Returns false when no thread is free. */
    private fun tryHandleWaiting(connection: ClientConnection): Boolean = try {
        connection.lane.execute { handleWaiting(connection) }
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    private inline fun decoded(connection: ClientConnection, decode: () -> RuntimeRequest, action: (RuntimeRequest) -> Unit) {
        val request = try {
            decode()
        } catch (e: InvalidEnvelopeException) {
            telemetry.count("result.${e.code}")
            connection.respond(RuntimeResponse.notStarted(e.requestId, e.code, e.message!!))
            return
        }
        action(request)
    }

    private fun handle(connection: ClientConnection, request: RuntimeRequest, permit: Permit, attached: List<NamedFile>) {
        when (val body = request.body) {
            is RequestBody.Call -> router.call(connection, request, body, permit, attached)
            is RequestBody.Discover -> control(connection, request) { reply, _ -> discover(connection.caller, request, permit, body, reply) }
            is RequestBody.GetHealth -> control(connection, request) { reply, wanted -> health(request, permit, body, wanted, reply) }
            is RequestBody.Cancel -> control(connection, request) { reply, _ -> cancel(connection, request, permit, body, reply) }
            is RequestBody.ReadFile -> fileOperation(connection, request) { reply -> files.read(connection, request.requestId, body, reply) }
            is RequestBody.WriteFile -> fileOperation(connection, request) { reply -> files.write(connection, request.requestId, body, reply) }
        }
    }

    private fun control(connection: ClientConnection, request: RuntimeRequest, action: (reply: (RuntimeResponse) -> Unit, wanted: () -> Boolean) -> Unit) =
        bounded(connection, request, connection.controlOperations, config.maxControlPerConnection) { reply, wanted -> action({ reply(it, null) }, wanted) }

    private fun fileOperation(connection: ClientConnection, request: RuntimeRequest, action: (reply: (RuntimeResponse, FramePart?) -> Unit) -> Unit) =
        bounded(connection, request, connection.fileOperations, config.maxFileOperationsPerConnection) { reply, _ -> action(reply) }

    /**
     * Bounds operations per connection by [running] and answers each exactly once, at the deadline at the latest.
     * [action] receives how to answer, and whether anybody still waits for that.
     */
    private fun bounded(
        connection: ClientConnection, request: RuntimeRequest, running: AtomicInteger, limit: Int,
        action: (reply: (RuntimeResponse, FramePart?) -> Unit, wanted: () -> Boolean) -> Unit,
    ) {
        val remaining = request.deadline.toEpochMilli() - Instant.now().toEpochMilli()
        if (remaining <= 0) {
            connection.respond(RuntimeResponse.notStarted(request.requestId, ErrorCodes.DEADLINE_EXCEEDED, "the deadline has passed"))
            return
        }
        if (running.incrementAndGet() > limit) {
            running.decrementAndGet()
            connection.respond(RuntimeResponse.notStarted(request.requestId, ErrorCodes.RESOURCE_EXHAUSTED, "too many operations at once"))
            return
        }
        val answered = AtomicBoolean()
        val reply = { response: RuntimeResponse, content: FramePart? ->
            if (answered.compareAndSet(false, true)) {
                running.decrementAndGet()
                connection.respond(response, content)
            }
        }
        val timer = threads.after(remaining.coerceAtMost(config.maxCallMillis)) {
            reply(RuntimeResponse.unknown(request.requestId, ErrorCodes.DEADLINE_EXCEEDED, "no result was received before the deadline"), null)
        }
        action({ response, content ->
            timer.cancel(false)
            reply(response, content)
        }) { connection.open && !answered.get() }
    }

    // Discovery

    private fun discover(
        caller: Caller, request: RuntimeRequest, permit: Permit, query: RequestBody.Discover, reply: (RuntimeResponse) -> Unit,
    ) {
        if (query.diagnostics && !caller.diagnostics) {
            return reply(RuntimeResponse.notStarted(request.requestId, ErrorCodes.PERMISSION_DENIED, "diagnostics are not available to this caller"))
        }
        if (query.refresh || catalog.ageMillis() > config.catalogMaxAgeMillis) catalog.refreshAll()
        // Also waits for package changes that were reported but not published yet.
        catalog.afterRefresh { reply(describeCatalog(permit, request.requestId, query)) }
    }

    private fun describeCatalog(permit: Permit, requestId: String, query: RequestBody.Discover): RuntimeResponse {
        val snapshot = catalog.snapshot
        val result = buildJsonObject {
            put("catalogRevision", snapshot.revision)
            put("services", buildJsonArray {
                for (entry in snapshot.entries.values) {
                    if (query.serviceId != null && query.serviceId != entry.serviceId) continue
                    val visible = entry.declaration.capabilities.filter {
                        (query.capabilityId == null || query.capabilityId == it.id) &&
                            permit.allows(Operation.DISCOVER, entry, it)
                    }
                    if (visible.isNotEmpty()) add(describeService(entry, visible, query.detail))
                }
            })
            if (query.diagnostics) put("diagnostics", buildJsonArray { snapshot.issues.forEach { add(describeIssue(it)) } })
        }
        val response = RuntimeResponse.ok(requestId, result)
        val size = EnvelopeCodec.encodeResponse(response).toUtf8().size
        if (size <= ContractLimits.MAX_MESSAGE_BYTES) return response
        return RuntimeResponse.notStarted(requestId, ErrorCodes.RESPONSE_TOO_LARGE, "narrow the filter or ask for a summary")
    }

    private fun describeService(entry: CatalogEntry, visible: List<CapabilityDeclaration>, detail: Boolean) = buildJsonObject {
        put("serviceId", entry.serviceId)
        put("serviceVersion", entry.declaration.serviceVersion)
        put("name", entry.declaration.name)
        entry.declaration.description?.let { put("description", it) }
        put("capabilities", buildJsonArray { visible.forEach { add(if (detail) it.detail() else it.summary()) } })
    }

    private fun describeIssue(issue: CatalogIssue) = buildJsonObject {
        put("package", issue.packageName)
        put("component", issue.component)
        issue.serviceId?.let { put("serviceId", it) }
        issue.capabilityId?.let { put("capabilityId", it) }
        put("code", issue.code.name)
        put("reason", issue.reason)
    }

    // Health

    private fun health(
        request: RuntimeRequest, permit: Permit, body: RequestBody.GetHealth, wanted: () -> Boolean, reply: (RuntimeResponse) -> Unit,
    ) {
        fun unavailable() =
            reply(RuntimeResponse.notStarted(request.requestId, ErrorCodes.CAPABILITY_UNAVAILABLE, "${body.serviceId} is not available"))
        val entry = visible(permit, Operation.GET_HEALTH, body.serviceId)
        val binding = entry?.let(::bindingOf) ?: return unavailable()
        fun answer(fill: JsonObjectBuilder.() -> Unit) = reply(RuntimeResponse.ok(request.requestId, buildJsonObject {
            put("serviceId", body.serviceId)
            put("bindingState", binding.state().wire)
            // The caller is reading this over its own connection.
            put("connectionState", "connected")
            fill()
            reconciler.suspension(body.serviceId)?.let { put("exclusiveSuspended", it) }
        }))
        binding.whenBound(wanted = wanted) { outcome ->
            // The access may have ended while the Service was starting.
            if (!permit.allows(Operation.GET_HEALTH, entry, null)) return@whenBound unavailable()
            when (outcome) {
                is BindOutcome.Failed -> answer {
                    put("serviceHealth", "unknown")
                    put("detail", outcome.message)
                }
                is BindOutcome.Ready -> binding.health({ wanted() && permit.allows(Operation.GET_HEALTH, entry, null) }) { result ->
                    if (!permit.allows(Operation.GET_HEALTH, entry, null)) return@health unavailable()
                    when (result) {
                        is SyncLane.Outcome.Failed -> answer {
                            put("serviceHealth", "unknown")
                            put("detail", result.reason)
                        }
                        is SyncLane.Outcome.Done -> answer {
                            put("serviceHealth", wireValueOrNull<HealthStatus>(result.value?.status)?.wire ?: "unknown")
                            result.value?.detail?.let { put("detail", it.take(256)) }
                        }
                    }
                }
            }
        }
    }

    // Cancellation

    private fun cancel(
        connection: ClientConnection, request: RuntimeRequest, permit: Permit, body: RequestBody.Cancel, reply: (RuntimeResponse) -> Unit,
    ) {
        val finish = { accepted: Boolean, reason: String? ->
            telemetry.event("cancel_answered", "request" to request.requestId, "accepted" to accepted, "reason" to reason)
            reply(RuntimeResponse.ok(request.requestId, buildJsonObject {
                put("cancelAccepted", accepted)
                reason?.let { put("reason", it) }
            }))
        }
        when (val target = body.target) {
            is CancelTarget.Request -> router.cancelCall(connection, request, permit, target.requestId, finish)
            is CancelTarget.Job -> {
                fun unavailable() =
                    reply(RuntimeResponse.notStarted(request.requestId, ErrorCodes.CAPABILITY_UNAVAILABLE, "${target.job.serviceId} is not available"))
                val entry = visible(permit, Operation.CANCEL, target.job.serviceId)
                val binding = entry?.let(::bindingOf) ?: return unavailable()
                // Always wanted: the Service should learn about it even if the client has left.
                binding.whenBound { outcome ->
                    if (!permit.allows(Operation.CANCEL, entry, null)) return@whenBound unavailable()
                    when (outcome) {
                        is BindOutcome.Failed -> reply(RuntimeResponse.notStarted(request.requestId, outcome.code, outcome.message))
                        // Ownership of the job is checked by the Service.
                        is BindOutcome.Ready -> router.forwardCancel(
                            outcome.bound, router.cancelRequest(connection, request) { jobId = target.job.jobId }, finish,
                        )
                    }
                }
            }
        }
    }

    fun acknowledgeEvents(connection: ClientConnection, serviceId: String, subscriptionId: String, count: Int) =
        events.acknowledge(connection, EventHub.Key(serviceId, subscriptionId), count)

    fun dropSubscription(connection: ClientConnection, serviceId: String, subscriptionId: String) =
        events.drop(connection, EventHub.Key(serviceId, subscriptionId))

    /** A descriptor of its own for an app on this device, or null when the file is not available. */
    fun openFile(connection: ClientConnection, fileId: String): ParcelFileDescriptor? = files.open(connection, fileId)

    // Bindings

    /** The binding of an entry that is still in the catalog. An outdated entry has none. */
    private fun bindingOf(entry: CatalogEntry): ServiceBinding? = synchronized(bindings) {
        if (catalog.snapshot.entries[entry.serviceId] != entry) return null
        bindings[entry.serviceId]?.let { return it.takeIf { binding -> binding.entry == entry } }
        ServiceBinding(entry, platform.binder, threads, config, telemetry, generations, processes, {
            platform.scanner.isCurrent(it.identity) && catalog.snapshot.entries[it.serviceId] == it
        }, bindingEvents)
            .also { bindings[entry.serviceId] = it }
    }

    private val bindingEvents = object : ServiceBinding.Events {
        override fun callbacks(entry: CatalogEntry, generation: Long, eventLane: Executor): Pair<IRuntimeControlCallback, IRuntimeEventCallback> {
            val pending = AtomicInteger()
            val control = object : IRuntimeControlCallback.Stub() {
                override fun onResourceReleased(holdId: String?) {
                    if (holdId == null || platform.callingUid() != entry.identity.uid) return
                    threads.control.execute { onResourceReleased(entry, generation, holdId) }
                }
            }
            val eventCallback = object : IRuntimeEventCallback.Stub() {
                override fun onEvent(event: ServiceEvent) {
                    if (platform.callingUid() != entry.identity.uid) return
                    if (pending.incrementAndGet() > config.maxPendingEventsPerService) {
                        pending.decrementAndGet()
                        telemetry.count("event_overflow")
                        event.subscriptionId?.let { id ->
                            threads.control.execute { events.closeKey(EventHub.Key(entry.serviceId, id), generation, "EVENT_OVERFLOW") }
                        }
                        return
                    }
                    eventLane.execute {
                        try {
                            if (isCurrent(entry, generation)) events.onEvent(entry.serviceId, generation, event)
                        } finally {
                            pending.decrementAndGet()
                            event.credit?.let(::returnCredit)
                        }
                    }
                }
            }
            return control to eventCallback
        }

        override fun onBound(bound: BoundService) = reconciler.onUpdate(bound.entry.serviceId)

        override fun onLost(entry: CatalogEntry, generation: Long, bound: Boolean) {
            if (!bound) return
            router.onBindingLost(entry.serviceId, generation)
            events.closeGeneration(generation, ErrorCodes.SERVICE_DISCONNECTED)
            // Off this thread: the check binds again, and the caller may be closing the old binding.
            threads.control.execute { reconciler.checkUncertain(entry.serviceId) }
        }

        override fun onProcessEnded(serviceId: String) = threads.control.execute { reconciler.onProcessEnded(serviceId) }

        override fun isUsed(entry: CatalogEntry) = router.table.ofService(entry.serviceId).isNotEmpty() ||
            events.hasAny(entry.serviceId) || holds.ownersOf(entry.serviceId).isNotEmpty()

        override fun onOutdated(entry: CatalogEntry) = catalog.refreshPackage(entry.identity.packageName)

        override fun onConflict(entry: CatalogEntry, conflict: DescriptorCheck.Conflict) {
            telemetry.event("contract_conflict", "service" to entry.serviceId, "reason" to conflict.reason)
            catalog.reportConflict(entry, conflict)
        }
    }

    /** The sender's window shrinks for good when a credit gets lost while its process is alive. */
    private fun returnCredit(credit: IEventCredit, attempt: Int = 1) {
        if (sendOneway(credit) { credit.onEventsHandled(1) } == Delivery.BUSY && attempt < MAX_CREDIT_ATTEMPTS) {
            threads.after(CREDIT_RETRY_MILLIS * attempt) { returnCredit(credit, attempt + 1) }
        }
    }

    private fun isCurrent(entry: CatalogEntry, generation: Long): Boolean =
        synchronized(bindings) { bindings[entry.serviceId] }?.takeIf { it.entry == entry }?.isCurrent(generation) == true

    private fun onResourceReleased(entry: CatalogEntry, generation: Long, holdId: String) {
        if (!isCurrent(entry, generation)) {
            telemetry.event("hold_release_ignored", "hold" to holdId, "service" to entry.serviceId)
            return
        }
        // A valid update from a Service whose check gave up is a reason to ask it again.
        if (holds.onReleased(holdId, entry)) reconciler.onUpdate(entry.serviceId)
    }

    /** Runs on the catalog thread, right after the new snapshot became visible. */
    private fun onCatalogChange(change: Catalog.Change) {
        val withdrawn = change.stopped + change.removed.map { it.serviceId }
        if (withdrawn.isNotEmpty()) connections.values.forEach { connection ->
            if (change.stopped.isNotEmpty()) {
                router.withhold(connection, change.stopped)
                events.closeServices(connection, change.stopped, ErrorCodes.PERMISSION_DENIED)
            }
            files.closeServices(connection, withdrawn)
            connection.channel.withhold(withdrawn)
        }
        for (entry in change.removed + change.changed) {
            val stopped = entry.serviceId in change.stopped
            val old = synchronized(bindings) {
                bindings[entry.serviceId]?.takeIf { it.entry == entry }?.also {
                    if (stopped) draining.add(it)
                    bindings.remove(entry.serviceId)
                }
            }
            if (old != null && stopped) drain(old) else old?.close("the Service was removed or replaced")
            threads.control.execute { reconciler.checkUncertain(entry.serviceId) }
        }
        for (entry in change.added) threads.control.execute { reconciler.onUpdate(entry.serviceId) }
        connections.values.forEach { it.channel.catalogChanged(change.snapshot.revision) }
    }

    private fun drain(binding: ServiceBinding) {
        val generation = binding.boundOrNull()?.generation
        val busy = generation != null && router.table.ofService(binding.entry.serviceId).any { invocation ->
            synchronized(invocation) { invocation.bound?.generation == generation }
        }
        if (busy) {
            threads.after(IDLE_CHECK_MILLIS) { drain(binding) }
        } else if (draining.remove(binding)) binding.close("the Service was stopped")
    }

    fun diagnostics(guests: Map<String, Int>, foreground: Boolean = false): String {
        val snapshot = catalog.snapshot
        val knownBindings = synchronized(bindings) { bindings.toMap() }
        return statusSnapshot(
            platform.buildId, instanceId, (System.nanoTime() - startedNanos) / 1_000_000,
            snapshot, catalog.ageMillis() != Long.MAX_VALUE, knownBindings, { processes.stateOf(HoldOwner(it)) },
            connections.values, router.table.snapshot(),
            holds.status(), recovered, guests, telemetry.diagnostics(), foreground,
        ).toString()
    }

    /** Entries of the log after a sequence. Kept apart from the snapshot, so that a reader only gets what is new. */
    fun diagnosticLog(after: Long): String = logChunk(instanceId, telemetry.log(after)).toString()

    fun dump(): String = buildString {
        val snapshot = catalog.snapshot
        appendLine("RuntimeService ${platform.buildId} instance=$instanceId")
        appendLine("catalog ${snapshot.revision}: ${snapshot.entries.size} services")
        for (entry in snapshot.entries.values) {
            val state = synchronized(bindings) { bindings[entry.serviceId] }?.state() ?: BindingState.UNBOUND
            appendLine("  ${entry.serviceId} ${entry.declaration.serviceVersion} ${entry.identity.packageName} ${state.wire}")
        }
        snapshot.issues.forEach { appendLine("  isolated ${it.packageName} ${it.serviceId.orEmpty()} ${it.capabilityId.orEmpty()} ${it.code}: ${it.reason}") }
        appendLine("connections=${connections.size} calls=${router.table.size()} subscriptions=${events.size()} files=${files.size()}")
        val now = System.nanoTime()
        connections.values.sortedBy { it.generation }.forEach {
            appendLine("  connected ${it.caller.callerId} for ${(now - it.connectedNanos) / 1_000_000_000} s")
        }
        (holds.describe() + reconciler.describe()).forEach { appendLine("  $it") }
        append(telemetry.dump())
    }

    override fun close() {
        connections.values.forEach { disconnect(it, "the Runtime is stopping") }
        synchronized(bindings) { bindings.values.toList().also { bindings.clear() } }.forEach { it.close("the Runtime is stopping") }
        draining.forEach { it.close("the Runtime is stopping") }
        draining.clear()
        processes.close()
        threads.close()
    }

    private companion object {
        const val MAX_CREDIT_ATTEMPTS = 20
        const val CREDIT_RETRY_MILLIS = 20L
        const val IDLE_CHECK_MILLIS = 100L
        const val WAITING_RETRY_MILLIS = 100L
    }
}
