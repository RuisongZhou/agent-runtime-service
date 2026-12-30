package com.kylinos.ai.capability.call

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.connection.ClientConnection

/** Calls in flight with their limits. There is no queue: a full table refuses immediately. */
class CallTable(private val config: RuntimeConfig) {
    enum class Refusal(val message: String) {
        DUPLICATE("requestId is already in use on this connection"),
        CONNECTION_FULL("too many calls on this connection"),
        SERVICE_FULL("too many calls for this Service"),
        PLATFORM_FULL("too many calls on the platform"),
    }

    private val byId = HashMap<String, Invocation>()

    @Synchronized
    fun add(invocation: Invocation): Refusal? {
        val sameConnection = byId.values.filter { it.connection === invocation.connection }
        val refusal = when {
            sameConnection.any { it.request.requestId == invocation.request.requestId } -> Refusal.DUPLICATE
            byId.size >= config.maxInFlight -> Refusal.PLATFORM_FULL
            sameConnection.size >= config.maxInFlightPerConnection -> Refusal.CONNECTION_FULL
            byId.values.count { it.call.serviceId == invocation.call.serviceId } >= config.maxInFlightPerService -> Refusal.SERVICE_FULL
            else -> null
        }
        if (refusal == null) byId[invocation.id] = invocation
        return refusal
    }

    @Synchronized
    fun remove(invocation: Invocation) {
        byId.remove(invocation.id)
    }

    @Synchronized
    fun find(connection: ClientConnection, requestId: String): Invocation? =
        byId.values.firstOrNull { it.connection === connection && it.request.requestId == requestId }

    @Synchronized
    fun of(connection: ClientConnection): List<Invocation> = byId.values.filter { it.connection === connection }

    @Synchronized
    fun ofService(serviceId: String): List<Invocation> = byId.values.filter { it.call.serviceId == serviceId }

    @Synchronized
    fun size(): Int = byId.size

    @Synchronized
    fun snapshot(): List<Invocation> = byId.values.toList()
}
