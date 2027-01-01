package com.kylinos.ai.capability

import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.binding.ServiceBinder
import com.kylinos.ai.capability.binding.ServiceProcess
import com.kylinos.ai.capability.catalog.Candidate
import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.catalog.CatalogIssue
import com.kylinos.ai.capability.catalog.ComponentIdentity
import com.kylinos.ai.capability.catalog.PackageScanner
import com.kylinos.ai.capability.catalog.ServiceTrust
import com.kylinos.ai.capability.connection.ClientChannel
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.ContractVersion
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.InteractionMode
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.IsolatedCapability
import com.kylinos.ai.capability.contract.Operation
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.contract.ServiceDeclaration
import com.kylinos.ai.capability.contract.SessionRequirement
import com.kylinos.ai.capability.contract.UserInteraction
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toSpi
import com.kylinos.ai.capability.file.FileContent
import com.kylinos.ai.capability.file.FileStorage
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.Caller
import com.kylinos.ai.capability.policy.CallerPolicy
import com.kylinos.ai.capability.resource.Hold
import com.kylinos.ai.capability.resource.HoldReconciler
import com.kylinos.ai.capability.resource.HoldStore
import com.kylinos.ai.capability.spi.AttachedFile
import com.kylinos.ai.capability.spi.CancelRequest
import com.kylinos.ai.capability.spi.CancelResult
import com.kylinos.ai.capability.spi.ICapabilityCallback
import com.kylinos.ai.capability.spi.ICapabilityService
import com.kylinos.ai.capability.spi.ICancelCallback
import com.kylinos.ai.capability.spi.IRuntimeControlCallback
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.InvokeError
import com.kylinos.ai.capability.spi.InvokeRequest
import com.kylinos.ai.capability.spi.InvokeResult
import com.kylinos.ai.capability.spi.ResourceHold
import com.kylinos.ai.capability.spi.ResourceSnapshot
import com.kylinos.ai.capability.spi.ServiceDescriptor
import com.kylinos.ai.capability.spi.ServiceEvent
import com.kylinos.ai.capability.spi.ServiceHealth
import com.kylinos.ai.capability.spi.SubscriptionRef
import java.io.IOException
import java.time.Instant
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull

const val SERVICE_UID = 10_100
const val UI = "system.ui"

fun capability(
    id: String,
    version: String = "1.0",
    retry: RetryPolicy = RetryPolicy.READ_ONLY,
    cancellable: Boolean = true,
    exclusive: Boolean = false,
    digest: String = "digest-$id-$version",
) = CapabilityDeclaration(
    id, ContractVersion.parse(version)!!, id, null, "application/json", JsonObject(emptyMap()), null,
    InteractionMode.UNARY, emptyList(), SessionRequirement.NONE, retry, cancellable, UserInteraction.NONE,
    if (exclusive) UI else null, null, digest,
)

/** A Service under test control. Answers nothing by itself. */
class FakeService(val serviceId: String, vararg val capabilities: CapabilityDeclaration, val packageName: String = "pkg.$serviceId") {
    class Received(val request: InvokeRequest, val callback: ICapabilityCallback)

    var versionCode = 1L
    var signer = secret(1)
    var trust = ServiceTrust.SAME_SIGNER
    val binds = AtomicInteger()
    val unbinds = AtomicInteger()
    val invocations: BlockingQueue<Received> = LinkedBlockingQueue()
    val invokeCount = AtomicInteger()

    /** Everything that has arrived, unlike [invocations] never taken away. */
    val received = CopyOnWriteArrayList<Received>()
    val cancels: BlockingQueue<CancelRequest> = LinkedBlockingQueue()

    @Volatile var cancelAnswer: Boolean? = true
    @Volatile var health = "ready"
    @Volatile var activeWork = 0
    @Volatile var onHealth: () -> Unit = {}
    @Volatile var describe: () -> ServiceDescriptor = { entry().declaration.toSpi() }
    @Volatile var snapshot: () -> ResourceSnapshot = { ResourceSnapshot().also { it.ready = true; it.holds = emptyArray() } }
    @Volatile var dead = false

    /** While set, the process takes its time to start. */
    @Volatile var connectGate: CountDownLatch? = null

    /** While set, oneway calls wait in order, like in the Binder queue of a busy process. Synchronous calls overtake them. */
    @Volatile var queueing = false
    private val queued = ArrayDeque<() -> Unit>()

    private fun oneway(call: () -> Unit) {
        val later = synchronized(queued) { queueing.also { if (it) queued.addLast(call) } }
        if (!later) call()
    }

    fun deliverQueued() {
        val calls = synchronized(queued) { queueing = false; queued.toList().also { queued.clear() } }
        calls.forEach { it() }
    }
    @Volatile var interfaces = InterfaceVersions.SERVICE
    @Volatile var isolated = emptyList<IsolatedCapability>()

    /** What the Runtime chose. */
    @Volatile var interfaceVersion: Int? = null
    @Volatile var control: IRuntimeControlCallback? = null
    @Volatile var events: IRuntimeEventCallback? = null
    @Volatile var listener: ServiceBinder.Listener? = null

    fun entry() = CatalogEntry(
        ComponentIdentity(packageName, "Service", SERVICE_UID, versionCode, versionCode, signer),
        ServiceDeclaration(serviceId, "$versionCode.0.0", serviceId, null, capabilities.asList(), isolated),
        trust,
        interfaces,
    )

    /** What a real process does: a new Binder object for every bind. */
    fun connect(process: Process): ICapabilityService = object : ICapabilityService {
        private fun <T> answer(result: () -> T): T = if (dead || !process.alive) throw DeadObjectException() else result()

        override fun asBinder() = null
        override fun describe(): ServiceDescriptor = answer(this@FakeService.describe)
        override fun getHealth(): ServiceHealth = answer {
            onHealth()
            ServiceHealth().also { it.status = this@FakeService.health; it.activeWork = this@FakeService.activeWork }
        }
        override fun getResourceHolds(): ResourceSnapshot = answer(snapshot)
        override fun setRuntimeCallbacks(interfaceVersion: Int, control: IRuntimeControlCallback, events: IRuntimeEventCallback) {
            this@FakeService.interfaceVersion = interfaceVersion
            this@FakeService.control = control
            this@FakeService.events = events
        }

        override fun invoke(request: InvokeRequest, callback: ICapabilityCallback) {
            answer { }
            oneway {
                invokeCount.incrementAndGet()
                val item = Received(request, callback)
                received += item
                invocations += item
            }
        }

        override fun cancel(request: CancelRequest, callback: ICancelCallback) {
            answer { }
            oneway {
                val marker = request.requestId.startsWith(HoldReconciler.MARKER_PREFIX)
                if (!marker) cancels += request
                (if (marker) false else cancelAnswer)?.let { answer ->
                    callback.onCancelResult(CancelResult().also { it.requestId = request.requestId; it.accepted = answer })
                }
            }
        }
    }

    class Process : ServiceProcess {
        @Volatile override var alive = true
        @Volatile var forgotten = false
        override fun forget() { forgotten = true }
    }

    @Volatile private var process: Process? = null

    /** Binding again reaches the same process as long as it is alive. */
    fun runningProcess(): Process = synchronized(this) { process?.takeIf { it.alive } ?: Process().also { process = it } }

    /** The process ends without the binding noticing, for example because it was closed before. */
    fun endProcess() {
        val ended = synchronized(this) { process?.takeIf { it.alive }?.also { it.alive = false } }
        if (ended != null) listener!!.onProcessEnded()
    }

    fun next(): Received = assertPresent(invocations.poll(3, TimeUnit.SECONDS), "invocation of $serviceId")

    /** The process ends: the binding is lost and nothing more is delivered. */
    fun die() {
        endProcess()
        listener!!.onLost("the Service process ended")
    }

    fun event(subscriptionId: String, sequence: Long, endReason: String? = null) = events!!.onEvent(ServiceEvent().also {
        it.subscriptionId = subscriptionId
        it.sequence = sequence
        it.endReason = endReason
        it.encoding = "application/json"
        it.data = if (endReason == null) """{"n":$sequence}""".toByteArray() else ByteArray(0)
    })
}

fun FakeService.Received.complete(hold: String? = null, status: String = "ok", fill: (InvokeResult) -> Unit = {}) =
    callback.onComplete(InvokeResult().also {
        it.invocationId = request.invocationId
        it.status = status
        it.encoding = "application/json"
        it.result = """{"done":true}""".toByteArray()
        it.holdState = hold
        fill(it)
    })

fun FakeService.Received.subscribe(id: String) = complete { it.subscriptionRef = SubscriptionRef().also { ref -> ref.subscriptionId = id } }

fun FakeService.Received.fail(code: String, execution: String? = null, hold: String? = null) =
    callback.onError(InvokeError().also {
        it.invocationId = request.invocationId
        it.code = code
        it.execution = execution
        it.holdState = hold
    })

fun holdOf(request: InvokeRequest, state: String) = ResourceHold().also {
    it.resourceId = UI
    it.holdId = request.holdId
    it.callerId = request.callerId
    it.sessionId = request.sessionId
    it.holdState = state
}

fun readySnapshot(vararg holds: ResourceHold) = ResourceSnapshot().also {
    it.ready = true
    it.holds = arrayOf(*holds)
}

class MemoryHoldStore(holds: List<Hold> = emptyList(), lost: Boolean = false) : HoldStore {
    override val initial = HoldStore.Initial(holds, lost)

    @Volatile var saved = holds
    @Volatile var complete = !lost
    override fun save(holds: List<Hold>, complete: Boolean) {
        saved = holds
        this.complete = complete
    }
}

/** Files without a platform. A descriptor is only the key of its content here. */
class FakeFiles : FileStorage {
    private val known = ConcurrentHashMap<ParcelFileDescriptor, Content>()

    inner class Content(@Volatile var bytes: ByteArray, private val writable: Boolean = false, private val regular: Boolean = true) : FileContent {
        override val descriptor = ParcelFileDescriptor(null as ParcelFileDescriptor?).also { known[it] = this }
        val copies = AtomicInteger()
        val reads = AtomicInteger()

        @Volatile var closed = false
            private set

        /** While set, the file system behind it does not answer. */
        @Volatile var gate: CountDownLatch? = null

        private fun check() {
            gate?.await()
            check(!closed) { "used after it was closed" }
        }

        override fun inspect(writable: Boolean): Long {
            check()
            if (!regular || writable != this.writable) throw IOException("not as declared")
            return bytes.size.toLong()
        }

        override fun read(offset: Long, length: Int): FramePart {
            check()
            reads.incrementAndGet()
            val start = offset.toInt().coerceAtMost(bytes.size)
            val end = (offset + length).coerceAtMost(bytes.size.toLong()).toInt()
            return FramePart(Frames.partBuffer().also { bytes.copyInto(it, 0, start, end) }, 0, end - start)
        }

        override fun write(offset: Long, part: FramePart) = synchronized(this) {
            check()
            val end = offset.toInt() + part.size
            if (end > bytes.size) bytes = bytes.copyOf(end)
            part.toByteArray().copyInto(bytes, offset.toInt())
            Unit
        }

        override fun duplicate(): ParcelFileDescriptor {
            check()
            copies.incrementAndGet()
            return ParcelFileDescriptor(null as ParcelFileDescriptor?)
        }

        override fun close() {
            check(!closed) { "closed twice" }
            closed = true
        }

        fun named(name: String, fill: AttachedFile.() -> Unit = {}) = AttachedFile().also {
            it.name = name
            it.writable = writable
            it.content = descriptor
            it.fill()
        }
    }

    override fun wrap(descriptor: ParcelFileDescriptor): FileContent = known.getValue(descriptor)
    override fun create(): FileContent = Content(ByteArray(0))
    fun behind(file: AttachedFile): Content = known.getValue(file.content)
    fun open(): Int = known.values.count { !it.closed }
}

class RecordingChannel : ClientChannel {
    val responses = ConcurrentHashMap<String, BlockingQueue<JsonObject>>()
    val events: BlockingQueue<JsonObject> = LinkedBlockingQueue()
    val closedSubscriptions: BlockingQueue<JsonObject> = LinkedBlockingQueue()
    val revisions: BlockingQueue<String> = LinkedBlockingQueue()
    val progress: BlockingQueue<JsonObject> = LinkedBlockingQueue()

    private fun queue(requestId: String) = responses.computeIfAbsent(requestId) { LinkedBlockingQueue() }

    /** Kinds of messages in the order they were sent. */
    val order = CopyOnWriteArrayList<String>()

    /** Requests in the order they were answered. */
    val answered = CopyOnWriteArrayList<String>()

    /** Parts of files by request. */
    val contents = ConcurrentHashMap<String, ByteArray>()

    override fun response(message: JsonObject, content: FramePart?) {
        content?.let { contents[message.string("requestId")!!] = it.toByteArray() }
        content?.release()
        order += "response"
        answered += message.string("requestId")!!
        queue(message.string("requestId")!!) += message
    }

    override fun progress(message: JsonObject) { progress += message }
    override fun event(message: JsonObject) { events += message }
    override fun subscriptionClosed(message: JsonObject) { order += "closed"; closedSubscriptions += message }
    override fun catalogChanged(revision: String) { revisions += revision }
    override fun close(reason: String) = Unit

    fun answer(requestId: String): JsonObject = assertPresent(queue(requestId).poll(5, TimeUnit.SECONDS), "answer to $requestId")
    fun noAnswer(requestId: String, millis: Long = 150) = assertNull(queue(requestId).poll(millis, TimeUnit.MILLISECONDS))
}

/** A client that builds plain envelopes, as any language could. */
class TestClient(private val harness: Harness, val caller: Caller) {
    val channel = RecordingChannel()
    val connection: ClientConnection = (harness.core.connect(Hello(listOf("1"), "test"), caller, channel) as RuntimeCore.ConnectResult.Connected).connection

    /** [onDecode] runs when the Runtime starts to read the request. */
    fun send(operation: Operation, session: String? = null, timeoutMillis: Long = 5_000, fields: String, content: ByteArray? = null, onDecode: (() -> Unit)? = null): String {
        val requestId = "req-${COUNTER.incrementAndGet()}"
        val message = buildJsonObject {
            put("requestId", requestId)
            put("protocolVersion", "1")
            put("deadline", Instant.now().plusMillis(timeoutMillis).toString())
            session?.let { put("sessionId", it) }
            Json.parseToJsonElement(fields).jsonObject.forEach { (key, value) -> put(key, value) }
        }
        harness.core.submit(connection, operation, if (onDecode == null) message else JsonObject(object : Map<String, JsonElement> by message {
            override fun get(key: String): JsonElement? {
                if (key == "requestId") onDecode()
                return message[key]
            }
        }), content?.let(::FramePart))
        return requestId
    }

    fun call(service: String, capability: String, session: String? = null, version: String = "1.0", timeoutMillis: Long = 5_000, extra: String = ""): String =
        send(Operation.CALL, session, timeoutMillis, """{"serviceId":"$service","capabilityId":"$capability","capabilityVersion":"$version","payload":{"encoding":"application/json","data":{}}$extra}""")

    fun cancel(target: String, session: String? = null): String = send(Operation.CANCEL, session, fields = """{"targetRequestId":"$target"}""")

    fun discover(fields: String = "{}"): JsonObject = channel.answer(send(Operation.DISCOVER, fields = fields))
    fun health(service: String): JsonObject = channel.answer(send(Operation.GET_HEALTH, fields = """{"serviceId":"$service"}"""))
    fun answer(requestId: String) = channel.answer(requestId)
    fun close() = harness.core.disconnect(connection, "test")

    /** Returns once the Runtime has looked at everything sent so far, even if it only decided to wait. */
    fun settle() {
        val done = CountDownLatch(1)
        connection.lane.execute(done::countDown)
        check(done.await(3, TimeUnit.SECONDS)) { "the lane is blocked" }
    }

    private companion object {
        val COUNTER = AtomicInteger()
    }
}

class Harness(
    vararg services: FakeService,
    val store: MemoryHoldStore = MemoryHoldStore(),
    config: RuntimeConfig = RuntimeConfig(
        bindTimeoutMillis = 400, syncCallTimeoutMillis = 150, bindBackoffMinMillis = 1, bindBackoffMaxMillis = 5,
        holdCheckAttempts = 2, holdCheckRetryMillis = 20, holdCheckAfterTimeoutMillis = 20,
    ),
    policy: CallerPolicy = CallerPolicy.ADMITTED,
) : AutoCloseable {
    val installed = ConcurrentHashMap<String, FakeService>().also { map -> services.forEach { map[it.packageName] = it } }
    val rejected = ConcurrentHashMap<String, CatalogIssue>()

    /** Installed packages whose components the system does not offer. */
    private val disabled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val files = FakeFiles()
    val telemetry = Telemetry { _, error -> error?.printStackTrace() }

    @Volatile var scanFailure: RuntimeException? = null

    private val scanner = object : PackageScanner {
        override fun trustOf(digest: String) = installed.values.firstOrNull { it.signer == digest }?.trust
            ?: if (digest == secret(1)) ServiceTrust.SAME_SIGNER else ServiceTrust.USER
        override fun scanAll() = scanFailure?.let { throw it } ?: (installed.keys + rejected.keys).flatMap(::scanPackage)
        override fun scanPackage(packageName: String): List<Candidate> =
            listOfNotNull(rejected[packageName]?.let { Candidate.Rejected(it) } ?: installed[packageName]?.let { Candidate.Valid(it.entry()) })

        override fun isInstalled(packageName: String) = 
            installed.containsKey(packageName) || rejected.containsKey(packageName) || packageName in disabled

        override fun isCurrent(identity: ComponentIdentity) =
            !rejected.containsKey(identity.packageName) && installed[identity.packageName]?.entry()?.identity == identity
    }

    private val binder = object : ServiceBinder {
        override fun bind(entry: CatalogEntry, listener: ServiceBinder.Listener): AutoCloseable? {
            val service = installed[entry.identity.packageName] ?: return null
            service.binds.incrementAndGet()
            if (service.dead) return null
            service.listener = listener
            Thread { service.connectGate?.await(); service.runningProcess().let { listener.onConnected(service.connect(it), it) } }.start()
            return AutoCloseable { service.unbinds.incrementAndGet() }
        }
    }

    val core = RuntimeCore(
        RuntimePlatform(scanner, binder, store, files, "test", callingUid = { SERVICE_UID }, policy), telemetry, config,
    ).also { it.start() }

    fun local(name: String = "app") = TestClient(this, Caller("android:u0:$name", Caller.Kind.LOCAL, diagnostics = true))
    fun guest(name: String = "vm") = TestClient(this, Caller("guest:$name", Caller.Kind.GUEST, diagnostics = false))

    fun install(service: FakeService) {
        installed[service.packageName] = service
        core.catalog.refreshPackage(service.packageName)
    }

    fun setTrusted(service: FakeService, trusted: Boolean) {
        val name = service.packageName
        if (trusted) rejected.remove(name)
        else rejected[name] = CatalogIssue(name, "Service", null, null, CatalogIssue.Code.UNTRUSTED, "the signer is not trusted")
        core.catalog.refreshAll(trustChanged = true)
    }

    /** The system ends the process, but possibly after the package change became visible. */
    fun uninstall(service: FakeService, processEnds: Boolean = true) {
        installed.remove(service.packageName)
        if (processEnds) service.endProcess()
        core.catalog.refreshPackage(service.packageName)
    }

    fun disable(service: FakeService) {
        disabled += service.packageName
        uninstall(service)
    }

    /**
     * Takes a refresh apart, so that a test decides what arrives when. All requests wait until [publish].
     * From then on the catalog is current, but whoever waits for it is only told after [resume].
     */
    inner class Refresh(request: () -> Unit = { core.catalog.refreshAll(trustChanged = true) }) {
        private val start = CountDownLatch(1)
        private val published = CountDownLatch(1)
        private val end = CountDownLatch(1)

        init {
            core.catalog.afterRefresh(start::await)
            request()
            core.catalog.afterRefresh { published.countDown(); end.await() }
        }

        fun publish() {
            start.countDown()
            check(published.await(3, TimeUnit.SECONDS)) { "the refresh did not end" }
        }

        fun resume() {
            publish()
            end.countDown()
        }
    }

    private val threads = RuntimeCore::class.java.getDeclaredField("threads").apply { isAccessible = true }.get(core) as RuntimeThreads

    private val requestThreads = threads.calls as ThreadPoolExecutor
    private val timerThread = RuntimeThreads::class.java.getDeclaredField("timers").apply { isAccessible = true }.get(threads) as ThreadPoolExecutor

    /** Ends the overload and returns once new requests are accepted for sure. */
    fun recover(requests: Semaphore) {
        requests.releaseAll()
        eventually("the queue is empty") { requestThreads.queue.isEmpty() }
    }

    /** Tasks that a timer starts later. */
    fun timers(): Int = timerThread.queue.size

    /** How many more connections can queue for a request thread. */
    fun requestPlaces(): Int = requestThreads.queue.remainingCapacity()

    /** Keeps all request threads busy and, unless [places] are left, the queue behind them full. Every permit lets one task end. */
    fun occupyRequestThreads(places: Int = requestPlaces()): Semaphore {
        val busy = CountDownLatch(requestThreads.maximumPoolSize)
        val goOn = Semaphore(0)
        repeat(requestThreads.maximumPoolSize) { requestThreads.execute { busy.countDown(); goOn.acquire() } }
        check(busy.await(3, TimeUnit.SECONDS)) { "the request threads are busy with something else" }
        repeat(requestPlaces() - places) { requestThreads.execute(goOn::acquire) }
        check(requestPlaces() == places)
        return goOn
    }

    /** Stops the first request task that finds the queue full, right before its lane learns about it. */
    inner class Rejection {
        private val reached = CountDownLatch(1)
        private val end = CountDownLatch(1)

        init {
            val reject = ThreadPoolExecutor.AbortPolicy()
            requestThreads.setRejectedExecutionHandler { task, pool ->
                requestThreads.rejectedExecutionHandler = reject
                reached.countDown()
                end.await()
                reject.rejectedExecution(task, pool)
            }
        }

        fun await() = check(reached.await(3, TimeUnit.SECONDS)) { "nothing was rejected" }
        fun resume() = end.countDown()
    }

    /** Stops whoever puts the next task on the lane of [connection], right before the lane sees it. */
    class PausedLane(connection: ClientConnection) {
        private val reached = CountDownLatch(1)
        private val end = CountDownLatch(1)
        @Volatile var refused = false
            private set

        init {
            val lane = connection.lane
            val paused = Executor { task ->
                reached.countDown()
                end.await()
                try {
                    lane.execute(task)
                } catch (e: RejectedExecutionException) {
                    refused = true
                    throw e
                }
            }
            ClientConnection::class.java.getDeclaredField("lane").apply { isAccessible = true }.set(connection, paused)
        }

        fun await() = check(reached.await(3, TimeUnit.SECONDS)) { "nothing was put on the lane" }
        fun resume() = end.countDown()
    }

    /** The part of the end of the Runtime that a refresh can still run into. */
    fun stopRequestsAndTimers() {
        requestThreads.shutdownNow()
        timerThread.shutdownNow()
    }

    override fun close() = core.close()
}

fun <T : Any> assertPresent(value: T?, what: String): T {
    assertNotNull("no $what", value)
    return value!!
}

fun Semaphore.releaseAll() = release(1_000)

fun JsonObject.status() = string("status")
fun JsonObject.code() = this["error"]?.jsonObject?.string("code")
fun JsonObject.execution() = this["error"]?.jsonObject?.string("execution")
fun JsonObject.accepted() = (this["result"]!!.jsonObject["cancelAccepted"] as JsonPrimitive).content.toBoolean()

fun eventually(what: String, millis: Long = 3_000, condition: () -> Boolean) {
    val end = System.nanoTime() + millis * 1_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "timed out waiting for: $what" }
        Thread.sleep(5)
    }
}

/** Runs [action] on a thread of its own. What goes wrong there is thrown by [FutureTask.get]. */
fun <T> inBackground(action: () -> T): Background<T> = Background(action).also { it.thread.start() }

class Background<T>(action: () -> T) : FutureTask<T>(action) {
    val thread = Thread(this).apply { isDaemon = true }

    /** Whether it waits for a monitor that somebody else holds. */
    val isBlocked: Boolean get() = thread.state == Thread.State.BLOCKED
}
