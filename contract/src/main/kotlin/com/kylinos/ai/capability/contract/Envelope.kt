package com.kylinos.ai.capability.contract

import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The operations of the client interface. The last two exist on streams only, where files travel in parts. */
@InternalCapabilityApi
enum class Operation(override val wire: String) : WireEnum {
    DISCOVER("discover"),
    CALL("call"),
    GET_HEALTH("getHealth"),
    CANCEL("cancel"),
    READ_FILE("readFile"),
    WRITE_FILE("writeFile"),
}

@InternalCapabilityApi
data class Payload(val encoding: String, val data: JsonElement) {
    fun toJson(): JsonObject = buildJsonObject {
        put("encoding", encoding)
        put("data", data)
    }
}

@InternalCapabilityApi
data class JobReference(val serviceId: String, val jobId: String, val queryCapability: String? = null) {
    fun toJson(): JsonObject = buildJsonObject {
        put("serviceId", serviceId)
        put("jobId", jobId)
        queryCapability?.let { put("queryCapability", it) }
    }
}

@InternalCapabilityApi
sealed interface RequestBody {
    @InternalCapabilityApi
    data class Discover(
        val serviceId: String? = null,
        val capabilityId: String? = null,
        val detail: Boolean = false,
        val refresh: Boolean = false,
        val diagnostics: Boolean = false,
    ) : RequestBody

    @InternalCapabilityApi
    data class Call(
        val serviceId: String,
        val capabilityId: String,
        val capabilityVersion: ContractVersion,
        val idempotencyKey: String?,
        val payload: Payload,
        val files: List<UploadedFile> = emptyList(),
    ) : RequestBody

    @InternalCapabilityApi
    data class GetHealth(val serviceId: String) : RequestBody

    @InternalCapabilityApi
    data class Cancel(val target: CancelTarget) : RequestBody

    @InternalCapabilityApi
    data class ReadFile(val fileId: String, val offset: Long) : RequestBody

    /** Without [fileId] it starts a new file. [content] travels next to the envelope. */
    @InternalCapabilityApi
    class WriteFile(val fileId: String?, val offset: Long, val content: ByteArray) : RequestBody
}

@InternalCapabilityApi
sealed interface CancelTarget {
    @InternalCapabilityApi
    data class Request(val requestId: String) : CancelTarget
    @InternalCapabilityApi
    data class Job(val job: JobReference) : CancelTarget
}

@InternalCapabilityApi
data class RuntimeRequest(
    val requestId: String,
    val deadline: Instant,
    val sessionId: String?,
    val projectId: String?,
    val body: RequestBody,
    val protocolVersion: String,
)

data class RuntimeError(
    val code: String,
    val message: String? = null,
    val execution: Execution? = null,
)

data class RuntimeResponse(
    val requestId: String,
    val status: CallStatus,
    val result: JsonObject? = null,
    val jobRef: JsonObject? = null,
    val sessionRef: JsonObject? = null,
    val subscriptionRef: JsonObject? = null,
    val error: RuntimeError? = null,
    /** Files that belong to the result. They stay available for some minutes, and no longer than the connection. */
    val files: List<RuntimeFile> = emptyList(),
) {
    init {
        require(error?.execution == null || status == CallStatus.ERROR) { "only error may carry an execution impact" }
        require((error != null) == (status == CallStatus.ERROR || status == CallStatus.UNKNOWN)) { "error must match status" }
        require(status != CallStatus.ACCEPTED || jobRef != null) { "accepted requires a jobRef" }
    }

    companion object {
        fun ok(requestId: String, result: JsonObject) = RuntimeResponse(requestId, CallStatus.OK, result)

        /** The platform confirmed that nothing was dispatched. */
        fun notStarted(requestId: String, code: String, message: String) =
            RuntimeResponse(requestId, CallStatus.ERROR, error = RuntimeError(code, message, Execution.NOT_STARTED))

        /** Dispatched, but no authoritative answer was received. */
        fun unknown(requestId: String, code: String, message: String) =
            RuntimeResponse(requestId, CallStatus.UNKNOWN, error = RuntimeError(code, message))
    }
}

/** A request that failed the common checks. requestId is empty when it could not be read. */
@InternalCapabilityApi
class InvalidEnvelopeException(val requestId: String, val code: String, message: String) : Exception(message)

@InternalCapabilityApi
object EnvelopeCodec {
    private val ID = Regex("[A-Za-z0-9_.:@/-]{1,${ContractLimits.MAX_ID_LENGTH}}")

    private const val MAX_ECHO_LENGTH = 1024
    private val DEADLINES = Instant.EPOCH..Instant.parse("9999-12-31T23:59:59Z")

    fun isValidId(value: String): Boolean = ID.matches(value)

    fun decodeRequest(operation: Operation, bytes: ByteArray): RuntimeRequest {
        val json = try {
            BoundedJson.parseObject(bytes, maxDepth = ContractLimits.MAX_ENVELOPE_DEPTH)
        } catch (e: MalformedJsonException) {
            throw InvalidEnvelopeException("", ErrorCodes.INVALID_REQUEST, e.message!!)
        }
        return decodeRequest(operation, json)
    }

    /** [part] is the part of a file that came in the same frame. */
    fun decodeRequest(operation: Operation, json: JsonObject, part: ByteArray? = null): RuntimeRequest {
        val requestId = json.string("requestId").orEmpty()
        if (!isValidId(requestId)) {
            // Returned as sent where possible, so the sender can still match the refusal.
            val echo = requestId.takeIf { it.length <= MAX_ECHO_LENGTH }.orEmpty()
            throw InvalidEnvelopeException(echo, ErrorCodes.INVALID_REQUEST, "requestId is missing or invalid")
        }
        return RequestReader(requestId, json).read(operation, part)
    }

    private class RequestReader(val requestId: String, val json: JsonObject) {
        fun fail(message: String, code: String = ErrorCodes.INVALID_REQUEST): Nothing =
            throw InvalidEnvelopeException(requestId, code, message)

        fun read(operation: Operation, part: ByteArray?): RuntimeRequest {
            val protocol = json.string("protocolVersion") ?: fail("protocolVersion is missing")
            if (protocol !in InterfaceVersions.CLIENT.names()) {
                fail("protocolVersion $protocol is not supported", ErrorCodes.UNSUPPORTED_PROTOCOL)
            }
            val deadlineText = json.string("deadline") ?: fail("deadline is missing")
            val deadline = try {
                OffsetDateTime.parse(deadlineText).toInstant()
            } catch (e: DateTimeException) {
                fail("deadline is not an RFC 3339 timestamp")
            }
            if (deadline !in DEADLINES) fail("deadline is out of range")
            val sessionId = json.optionalId("sessionId")
            if (sessionId?.startsWith(ContractNames.INTERNAL_SESSION_PREFIX) == true) fail("sessionId uses a reserved prefix")
            val body = when (operation) {
                Operation.DISCOVER -> readDiscover()
                Operation.CALL -> readCall()
                Operation.GET_HEALTH -> RequestBody.GetHealth(json.requiredId("serviceId"))
                Operation.CANCEL -> readCancel()
                Operation.READ_FILE -> RequestBody.ReadFile(json.requiredId("fileId"), json.requiredSize("offset"))
                Operation.WRITE_FILE -> RequestBody.WriteFile(json.optionalId("fileId"), json.requiredSize("offset"), requiredPart(part))
            }
            return RuntimeRequest(requestId, deadline, sessionId, json.optionalId("projectId"), body, protocol)
        }

        private fun readDiscover(): RequestBody.Discover {
            val filter = json.optionalObject("filter") ?: JsonObject(emptyMap())
            val detail = when (val value = json.optionalString("detail")) {
                null, "summary" -> false
                "full" -> true
                else -> fail("detail must be summary or full, not $value")
            }
            return RequestBody.Discover(
                serviceId = filter.optionalId("serviceId"),
                capabilityId = filter.optionalId("capabilityId"),
                detail = detail,
                refresh = json.flag("refresh"),
                diagnostics = json.flag("diagnostics"),
            )
        }

        private fun readCall(): RequestBody.Call {
            val version = json.string("capabilityVersion") ?: fail("capabilityVersion is missing")
            val payload = json.optionalObject("payload") ?: fail("payload is missing")
            return RequestBody.Call(
                serviceId = json.requiredId("serviceId"),
                capabilityId = json.requiredId("capabilityId"),
                capabilityVersion = ContractVersion.parse(version) ?: fail("capabilityVersion is invalid"),
                idempotencyKey = json.optionalId("idempotencyKey"),
                payload = Payload(
                    encoding = payload.string("encoding") ?: fail("payload.encoding is missing"),
                    data = payload["data"]?.also {
                        if (BoundedJson.depth(it) > ContractLimits.MAX_JSON_DEPTH) fail("payload.data is nested too deeply")
                    } ?: fail("payload.data is missing, not valid JSON or nested too deeply"),
                ),
                files = readFiles(),
            )
        }

        private fun requiredPart(part: ByteArray?): ByteArray {
            if (part == null) fail("the frame carries no part of a file")
            if (part.size > ContractLimits.MAX_FILE_CHUNK_BYTES) fail("the part of the file is too large")
            return part
        }

        private fun readFiles(): List<UploadedFile> {
            val items = when (val value = json["files"]) {
                null, JsonNull -> return emptyList()
                else -> value as? JsonArray ?: fail("files must be an array")
            }
            val files = items.map { item ->
                val file = item as? JsonObject ?: fail("files must contain objects")
                UploadedFile(
                    file.requiredId("fileId"), file.optionalString("name") ?: fail("name is missing"),
                    file.requiredSize("size"), file.optionalString("mimeType"),
                )
            }
            FileRules.problem(files.map { it.name }, files.map { it.mimeType })?.let { fail(it) }
            return files
        }

        private fun readCancel(): RequestBody.Cancel {
            val target = json.optionalId("targetRequestId")
            val job = json.optionalObject("jobRef")
            if ((target == null) == (job == null)) fail("specify exactly one of targetRequestId and jobRef")
            return RequestBody.Cancel(
                if (target != null) CancelTarget.Request(target)
                else CancelTarget.Job(JobReference(job!!.requiredId("serviceId"), job.requiredId("jobId"))),
            )
        }

        private fun JsonObject.optionalString(key: String): String? = when (val value = this[key]) {
            null, JsonNull -> null
            else -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail("$key must be a string")
        }

        private fun JsonObject.optionalId(key: String): String? =
            optionalString(key)?.also { if (!isValidId(it)) fail("$key is invalid") }

        private fun JsonObject.requiredId(key: String): String = optionalId(key) ?: fail("$key is missing")

        private fun JsonObject.requiredSize(key: String): Long = size(key) ?: fail("$key is missing or invalid")

        private fun JsonObject.optionalObject(key: String): JsonObject? = when (val value = this[key]) {
            null, JsonNull -> null
            else -> value as? JsonObject ?: fail("$key must be an object")
        }

        private fun JsonObject.flag(key: String): Boolean = when (val value = this[key]) {
            null, JsonNull -> false
            else -> (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: fail("$key must be a boolean")
        }
    }

    fun encodeRequest(request: RuntimeRequest): JsonObject = buildJsonObject {
        put("requestId", request.requestId)
        put("protocolVersion", request.protocolVersion)
        request.sessionId?.let { put("sessionId", it) }
        request.projectId?.let { put("projectId", it) }
        put("deadline", request.deadline.toString())
        when (val body = request.body) {
            is RequestBody.Discover -> {
                if (body.serviceId != null || body.capabilityId != null) {
                    put("filter", buildJsonObject {
                        body.serviceId?.let { put("serviceId", it) }
                        body.capabilityId?.let { put("capabilityId", it) }
                    })
                }
                put("detail", if (body.detail) "full" else "summary")
                if (body.refresh) put("refresh", true)
                if (body.diagnostics) put("diagnostics", true)
            }
            is RequestBody.Call -> {
                put("serviceId", body.serviceId)
                put("capabilityId", body.capabilityId)
                put("capabilityVersion", body.capabilityVersion.toString())
                body.idempotencyKey?.let { put("idempotencyKey", it) }
                put("payload", body.payload.toJson())
                if (body.files.isNotEmpty()) put("files", buildJsonArray {
                    body.files.forEach { file ->
                        add(buildJsonObject {
                            put("fileId", file.fileId)
                            put("name", file.name)
                            put("size", file.size)
                            file.mimeType?.let { put("mimeType", it) }
                        })
                    }
                })
            }
            is RequestBody.GetHealth -> put("serviceId", body.serviceId)
            is RequestBody.Cancel -> when (val target = body.target) {
                is CancelTarget.Request -> put("targetRequestId", target.requestId)
                is CancelTarget.Job -> put("jobRef", target.job.toJson())
            }
            is RequestBody.ReadFile -> {
                put("fileId", body.fileId)
                put("offset", body.offset)
            }
            is RequestBody.WriteFile -> {
                body.fileId?.let { put("fileId", it) }
                put("offset", body.offset)
            }
        }
    }

    fun encodeResponse(response: RuntimeResponse): JsonObject = buildJsonObject {
        put("requestId", response.requestId)
        put("status", response.status.wire)
        response.result?.let { put("result", it) }
        response.jobRef?.let { put("jobRef", it) }
        response.sessionRef?.let { put("sessionRef", it) }
        response.subscriptionRef?.let { put("subscriptionRef", it) }
        response.error?.let { error ->
            put("error", buildJsonObject {
                put("code", error.code)
                error.message?.let { put("message", it) }
                error.execution?.let { put("execution", it.wire) }
            })
        }
        if (response.files.isNotEmpty()) put("files", buildJsonArray {
            response.files.forEach { file ->
                add(buildJsonObject {
                    put("fileId", file.fileId)
                    put("name", file.name)
                    put("size", file.size)
                    put("writable", file.writable)
                    file.mimeType?.let { put("mimeType", it) }
                    file.publicPath?.let { put("publicPath", it) }
                })
            }
        })
    }

    /** Used by clients. Throws [MalformedJsonException] when the message breaks the contract. */
    fun decodeResponse(bytes: ByteArray): RuntimeResponse {
        val json = BoundedJson.parseObject(bytes, maxDepth = ContractLimits.MAX_ENVELOPE_DEPTH)
        val error = json["error"] as? JsonObject
        return try {
            RuntimeResponse(
                requestId = json.string("requestId") ?: throw MalformedJsonException("requestId is missing"),
                status = wireValueOrNull<CallStatus>(json.string("status")) ?: throw MalformedJsonException("status is invalid"),
                result = json["result"] as? JsonObject,
                jobRef = json["jobRef"] as? JsonObject,
                sessionRef = json["sessionRef"] as? JsonObject,
                subscriptionRef = json["subscriptionRef"] as? JsonObject,
                error = error?.let {
                    RuntimeError(
                        code = it.string("code") ?: throw MalformedJsonException("error.code is missing"),
                        message = it.string("message"),
                        execution = wireValueOrNull<Execution>(it.string("execution")),
                    )
                },
                files = (json["files"] as? JsonArray).orEmpty().map(::decodeFile),
            )
        } catch (e: IllegalArgumentException) {
            throw MalformedJsonException(e.message ?: "inconsistent response")
        }
    }

    private fun decodeFile(item: JsonElement): RuntimeFile {
        val file = item as? JsonObject ?: throw MalformedJsonException("files must contain objects")
        return RuntimeFile(
            fileId = file.string("fileId") ?: throw MalformedJsonException("fileId is missing"),
            name = file.string("name") ?: throw MalformedJsonException("the name of a file is missing"),
            size = file.size("size") ?: throw MalformedJsonException("the size of a file is missing"),
            writable = (file["writable"] as? JsonPrimitive)?.booleanOrNull == true,
            mimeType = file.string("mimeType"),
            publicPath = file.string("publicPath"),
        )
    }

    private fun JsonObject.size(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }
}
