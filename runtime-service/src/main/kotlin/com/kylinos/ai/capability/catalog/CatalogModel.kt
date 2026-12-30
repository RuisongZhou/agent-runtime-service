package com.kylinos.ai.capability.catalog

import com.kylinos.ai.capability.contract.ServiceDeclaration

/** What identifies one installed version of a component. Any difference requires a new validation. */
data class ComponentIdentity(
    val packageName: String,
    val className: String,
    val uid: Int,
    val versionCode: Long,
    val lastUpdateTime: Long,
    val signerDigest: String,
)

enum class ServiceTrust { SAME_SIGNER, CONFIGURED, USER }

data class CatalogEntry(
    val identity: ComponentIdentity,
    val declaration: ServiceDeclaration,
    val trust: ServiceTrust = ServiceTrust.SAME_SIGNER,
) {
    val serviceId: String get() = declaration.serviceId
}

/** Why something was kept out of routing. */
data class CatalogIssue(
    val packageName: String,
    val component: String,
    val serviceId: String?,
    val capabilityId: String?,
    val code: Code,
    val reason: String,
) {
    enum class Code {
        UNTRUSTED,
        RESERVED_SERVICE_ID,
        PERMISSION_MISMATCH,
        INVALID_DESCRIPTOR,
        UNSUPPORTED_SPI,
        DUPLICATE_SERVICE_ID,
        UNKNOWN_RESOURCE,
        CONTRACT_CONFLICT,
    }
}

sealed interface Candidate {
    val packageName: String

    data class Valid(val entry: CatalogEntry) : Candidate {
        override val packageName get() = entry.identity.packageName
    }

    data class Rejected(val issue: CatalogIssue) : Candidate {
        override val packageName get() = issue.packageName
    }
}

/** Reads declarations from installed packages without starting any Service process. */
interface PackageScanner {
    fun scanAll(): List<Candidate>
    fun scanPackage(packageName: String): List<Candidate>

    /** Whether the installed component is still exactly the validated one. */
    fun isCurrent(identity: ComponentIdentity): Boolean

    /** False only when the package is not installed, not when it is disabled or rejected. */
    fun isInstalled(packageName: String): Boolean
    fun trustOf(digest: String): ServiceTrust
    fun signerOf(packageName: String): String? = null
}

/** Immutable view of everything that can be routed. */
class CatalogSnapshot(
    val revision: String,
    val entries: Map<String, CatalogEntry>,
    val issues: List<CatalogIssue>,
    internal val activations: Map<String, Long> = emptyMap(),
)
