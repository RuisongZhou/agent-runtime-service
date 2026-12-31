package com.kylinos.ai.capability.contract

/** Interface versions one side supports: every whole number from [min] to [max]. */
@InternalCapabilityApi
data class VersionRange(val min: Int, val max: Int) {
    init {
        require(min in 1..max) { "not a version range: $min to $max" }
    }

    /** The highest version both sides support, or null when there is none. */
    fun highestCommon(other: VersionRange): Int? = minOf(max, other.max).takeIf { it >= maxOf(min, other.min) }

    /** As they are written in messages. */
    fun names(): List<String> = (min..max).map(Int::toString)

    override fun toString(): String = if (min == max) "$min" else "$min to $max"
}

/**
 * All interface versions defined so far. They only grow: the Runtime supports every one of them for good, and
 * an SDK may drop old ones only with a new major version of its own. See the version rules in the design, §4.4.
 */
@InternalCapabilityApi
object InterfaceVersions {
    /** ICapabilityService and its parcelables, between the Runtime and Services. */
    val SERVICE = VersionRange(1, 1)

    /** Envelopes and frames, between the Runtime and its callers. */
    val CLIENT = VersionRange(1, 1)
}
