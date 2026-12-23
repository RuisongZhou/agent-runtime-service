package dev.moss.runtime.policy

import dev.moss.runtime.catalog.CatalogEntry
import dev.moss.runtime.contract.CapabilityDeclaration
import dev.moss.runtime.contract.Operation

/** Identity confirmed by the host. Requests cannot change it. */
data class Caller(val callerId: String, val kind: Kind, val diagnostics: Boolean) {
    /** An AGENT runs in another app and may use only what the user allowed. */
    enum class Kind { LOCAL, GUEST, AGENT }
}

/**
 * Decides what a caller may see and use. Applied to discovery, details, calls and cancellation separately.
 * Without a capability the question is whether the caller may use the Service at all.
 */
fun interface CallerPolicy {
    fun allows(caller: Caller, operation: Operation, entry: CatalogEntry, capability: CapabilityDeclaration?): Boolean

    /** Whether the caller may stay connected. */
    fun admits(caller: Caller): Boolean = true

    companion object {
        /**
         * The platform permission admits a caller to the whole catalog. Services still check business
         * objects themselves. Finer rules replace this policy without touching the call path.
         */
        val ADMITTED = CallerPolicy { _, _, _, _ -> true }
    }
}
