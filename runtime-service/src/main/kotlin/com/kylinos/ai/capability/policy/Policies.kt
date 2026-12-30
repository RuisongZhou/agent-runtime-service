package com.kylinos.ai.capability.policy

import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.contract.CapabilityDeclaration
import com.kylinos.ai.capability.contract.Operation

/** Identity confirmed by the host. Requests cannot change it. */
data class Caller(
    val callerId: String,
    val kind: Kind,
    val diagnostics: Boolean,
    val name: String? = null,
    val packageName: String? = null,
    val nameSelfReported: Boolean = false,
) {
    /**
     * An AGENT connects over the socket from another app, an APP over Binder. Both may use only what the
     * user allowed. A LOCAL caller holds the platform permission.
     */
    enum class Kind { LOCAL, GUEST, AGENT, APP }

    val needsGrant get() = kind == Kind.AGENT || kind == Kind.APP
}

/**
 * What one request may do. It follows the policy, but only to less: what the caller could not use when the
 * request arrived, or lost at any time since then, stays out of reach even if the caller has it again.
 */
fun interface Permit {
    fun allows(operation: Operation, entry: CatalogEntry, capability: CapabilityDeclaration?): Boolean
}

/**
 * Decides what a caller may see and use. Applied to discovery, details, calls and cancellation separately.
 * Without a capability the question is whether the caller may use the Service at all.
 */
fun interface CallerPolicy {
    fun allows(caller: Caller, operation: Operation, entry: CatalogEntry, capability: CapabilityDeclaration?): Boolean

    /** Whether the caller may stay connected. */
    fun admits(caller: Caller): Boolean = true

    /** Taken when a request of the caller arrives, and asked instead of the policy for as long as it is handled. */
    fun permit(caller: Caller): Permit = Permit { operation, entry, capability -> allows(caller, operation, entry, capability) }

    companion object {
        /**
         * The platform permission admits a caller to the whole catalog. Services still check business
         * objects themselves. Finer rules replace this policy without touching the call path.
         */
        val ADMITTED = CallerPolicy { _, _, _, _ -> true }
    }
}
