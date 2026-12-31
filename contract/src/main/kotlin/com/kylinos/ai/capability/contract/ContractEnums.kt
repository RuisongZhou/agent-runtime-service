package com.kylinos.ai.capability.contract

/** An enum with a stable wire name. */
interface WireEnum {
    val wire: String
}

@InternalCapabilityApi
inline fun <reified E> wireValueOrNull(value: String?): E? where E : Enum<E>, E : WireEnum =
    enumValues<E>().firstOrNull { it.wire == value }

enum class CallStatus(override val wire: String) : WireEnum {
    OK("ok"),
    ACCEPTED("accepted"),
    ERROR("error"),
    UNKNOWN("unknown"),
}

/** Known side effects of a failed call. Absent means unknown and must not be read as not started. */
enum class Execution(override val wire: String) : WireEnum {
    NOT_STARTED("not_started"),
    PARTIAL("partial"),
    EXECUTED("executed"),
}

enum class RetryPolicy(override val wire: String) : WireEnum {
    READ_ONLY("read_only"),
    SAFE("safe"),
    UNSAFE("unsafe"),
}

enum class InteractionMode(override val wire: String) : WireEnum {
    UNARY("unary"),
    JOB("job"),
    SESSION("session"),
    SUBSCRIPTION("subscription"),
    BATCH("batch"),
}

enum class SessionRequirement(override val wire: String) : WireEnum {
    NONE("none"),
    OPTIONAL("optional"),
    REQUIRED("required"),
}

enum class UserInteraction(override val wire: String) : WireEnum {
    NONE("none"),
    USER("user"),
}

enum class HoldState(override val wire: String) : WireEnum {
    RELEASED("released"),
    RESERVED("reserved"),
    ACTIVE("active"),
}

enum class HealthStatus(override val wire: String) : WireEnum {
    READY("ready"),
    BUSY("busy"),
    NOT_READY("not_ready"),
    FAILED("failed"),
}
