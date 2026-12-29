package dev.moss.runtime.contract

/** Names shared by the Runtime, Services and clients. None of them refers to a concrete Service. */
object ContractNames {
    /** Declared by every exported Service component that implements IAgentService. */
    const val ACTION_AGENT_SERVICE = "dev.moss.runtime.action.AGENT_SERVICE"

    /** Component metadata: asset path of the static descriptor inside the same APK. */
    const val META_DESCRIPTOR = "dev.moss.runtime.descriptor"

    /** For apps that hold [PERMISSION_ACCESS_RUNTIME]. */
    const val ACTION_AGENT_RUNTIME = "dev.moss.runtime.action.AGENT_RUNTIME"

    /** For all other apps. It needs no permission, but the user has to allow the app. */
    const val ACTION_APP_RUNTIME = "dev.moss.runtime.action.APP_RUNTIME"
    const val ACTION_GUEST_CHANNELS = "dev.moss.runtime.action.GUEST_CHANNELS"
    const val RUNTIME_PACKAGE = "dev.moss.runtime"
    const val DIAGNOSTICS_COMPONENT = "dev.moss.runtime.android.RuntimeDiagnosticsService"
    const val DIAGNOSTICS_SCHEMA = 1
    const val AGENT_ACCESS_COMPONENT = "dev.moss.runtime.android.AgentAccessService"
    const val AGENT_ACCESS_SCHEMA = 3

    /** Held by the Runtime only. Services require it on their component. */
    const val PERMISSION_BIND_AGENT_SERVICE = "dev.moss.runtime.permission.BIND_AGENT_SERVICE"
    const val PERMISSION_ACCESS_RUNTIME = "dev.moss.runtime.permission.ACCESS_RUNTIME"
    const val PERMISSION_DIAGNOSTICS = "dev.moss.runtime.permission.DIAGNOSTICS"
    const val PERMISSION_MANAGE_GUESTS = "dev.moss.runtime.permission.MANAGE_GUESTS"
    const val PERMISSION_MANAGE_AGENTS = "dev.moss.runtime.permission.MANAGE_AGENTS"

    /** Prefix of the caller ID of an agent the user allowed. */
    const val AGENT_CALLER_PREFIX = "agent:"

    const val RESOURCE_SYSTEM_UI = "system.ui"
    val KNOWN_RESOURCES = setOf(RESOURCE_SYSTEM_UI)

    const val ENCODING_JSON = "application/json"

    /** Reserved for the session IDs the Runtime assigns to local callers without an Agent session. */
    const val INTERNAL_SESSION_PREFIX = "runtime-local:"
}

/** Size limits enforced on both sides of an interface. */
object ContractLimits {
    const val MAX_MESSAGE_BYTES = 256 * 1024

    /** Business payload or result. Leaves room for the envelope around it. */
    const val MAX_PAYLOAD_BYTES = 240 * 1024
    const val MAX_EVENT_BYTES = 32 * 1024
    const val MAX_PROGRESS_BYTES = 16 * 1024
    const val MAX_ID_LENGTH = 128
    const val MAX_DESCRIPTOR_BYTES = 64 * 1024
    const val MAX_SCHEMA_BYTES = 64 * 1024
    const val MAX_CAPABILITIES = 128

    /** Nesting of a business payload, a schema or an event. */
    const val MAX_JSON_DEPTH = 32

    /** Envelopes and frames wrap a payload in a few more levels. */
    const val MAX_ENVELOPE_DEPTH = MAX_JSON_DEPTH + 8
    const val MAX_CURSOR_LENGTH = 1024
    const val MAX_SCHEMA_NODES = 4096
}

object ErrorCodes {
    const val INVALID_REQUEST = "INVALID_REQUEST"
    const val UNSUPPORTED_PROTOCOL = "UNSUPPORTED_PROTOCOL"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"

    /** The user has not decided yet whether this app may use the Runtime. */
    const val ACCESS_PENDING = "ACCESS_PENDING"
    const val CAPABILITY_UNAVAILABLE = "CAPABILITY_UNAVAILABLE"
    const val UNSUPPORTED_CAPABILITY_VERSION = "UNSUPPORTED_CAPABILITY_VERSION"
    const val SERVICE_UNAVAILABLE = "SERVICE_UNAVAILABLE"
    const val SERVICE_BUSY = "SERVICE_BUSY"
    const val RESOURCE_EXHAUSTED = "RESOURCE_EXHAUSTED"
    const val RESOURCE_BUSY = "RESOURCE_BUSY"
    const val RESOURCE_UNCONFIRMED = "RESOURCE_UNCONFIRMED"
    const val IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT"
    const val DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED"
    const val CANCELLED = "CANCELLED"

    /** The Service went away after dispatch and no terminal callback was received. */
    const val SERVICE_DISCONNECTED = "SERVICE_DISCONNECTED"

    /** The path between client and Runtime broke. */
    const val CONNECTION_LOST = "CONNECTION_LOST"

    /** The Service answered with something outside the contract. */
    const val INVALID_SERVICE_RESPONSE = "INVALID_SERVICE_RESPONSE"

    /** The answer would exceed the message limit. Narrow the filter. */
    const val RESPONSE_TOO_LARGE = "RESPONSE_TOO_LARGE"
    const val INTERNAL = "INTERNAL"
}
