package com.kylinos.ai.capability.contract

import com.kylinos.ai.capability.spi.CapabilityDescriptor
import com.kylinos.ai.capability.spi.ServiceDescriptor

/** The live descriptor a Service returns from describe(). */
@InternalCapabilityApi
fun ServiceDeclaration.toSpi(): ServiceDescriptor {
    val declaration = this
    return ServiceDescriptor().apply {
        serviceId = declaration.serviceId
        serviceVersion = declaration.serviceVersion
        capabilities = declaration.capabilities.map { capability ->
            CapabilityDescriptor().apply {
                id = capability.id
                version = capability.version.toString()
                contractDigest = capability.contractDigest
            }
        }.toTypedArray()
    }
}

/** Outcome of comparing the static declaration with what the running Service reports. */
@InternalCapabilityApi
sealed interface DescriptorCheck {
    /** Capabilities in [missing] are declared but not provided, or provided with a different contract. */
    @InternalCapabilityApi
    data class Match(val missing: Map<Pair<String, ContractVersion>, String>) : DescriptorCheck
    @InternalCapabilityApi
    data class Conflict(val reason: String) : DescriptorCheck
}

@InternalCapabilityApi
fun ServiceDeclaration.compareWith(live: ServiceDescriptor): DescriptorCheck {
    if (live.serviceId != serviceId) return DescriptorCheck.Conflict("serviceId differs from the static declaration")
    val provided = live.capabilities.orEmpty().associateBy { it.id to it.version }
    val missing = buildMap {
        for (capability in capabilities) {
            val match = provided[capability.id to capability.version.toString()]
            when {
                match == null -> put(capability.id to capability.version, "not provided by the running Service")
                match.contractDigest != capability.contractDigest ->
                    put(capability.id to capability.version, "contract differs from the static declaration")
            }
        }
    }
    return DescriptorCheck.Match(missing)
}
