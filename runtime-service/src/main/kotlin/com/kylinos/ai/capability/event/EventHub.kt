package com.kylinos.ai.capability.event

import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Execution
import com.kylinos.ai.capability.contract.MalformedJsonException
import com.kylinos.ai.capability.contract.Payload
import com.kylinos.ai.capability.contract.RuntimeError
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.spi.ServiceEvent
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Forwards business events to the connection that subscribed.
 *
 * Each subscription has its own window of unacknowledged events and its own bounded buffer. When the
 * buffer overflows only that subscription ends. Events are never dropped silently.
 */
class EventHub(
    private val config: RuntimeConfig,
    private val telemetry: Telemetry,
    /** Asks the Service to stop a subscription nobody listens to any more. */
    private val abandon: (Owner) -> Unit,
) {
    data class Key(val serviceId: String, val subscriptionId: String)

    /** Everything needed to stop the subscription at the Service. */
    data class Owner(
        val key: Key,
        val generation: Long,
        val callerId: String,
        val sessionId: String?,
        val projectId: String?,
        val requestId: String,
    )

    private class Subscription(val owner: Owner, val connection: ClientConnection) {
        val buffer = ArrayDeque<Pair<JsonObject, Int>>()
        var bufferedBytes = 0
        var unacknowledged = 0
        var lastSequence = 0L

        /** Events wait until the subscriber has been told the subscription ID. */
        var active = false

        /** Set once the subscription is over. Buffered events are delivered first. */
        var endReason: String? = null
    }

    private class Early(val generation: Long, val event: ServiceEvent, val nanos: Long)

    private val lock = Any()
    private val subscriptions = HashMap<Key, Subscription>()
    private val early = ArrayDeque<Pair<Key, Early>>()

    /**
     * Starts tracking a subscription. Events are buffered until [activate]. Returns a reason when the
     * subscription cannot be tracked.
     */
    fun register(owner: Owner, connection: ClientConnection, isCurrent: () -> Boolean): RuntimeError? {
        synchronized(lock) {
            if (!connection.open) return refused("the subscriber is gone")
            val existing = subscriptions[owner.key]
            if (!isCurrent() || existing != null && existing.owner.generation > owner.generation) {
                return RuntimeError(ErrorCodes.SERVICE_DISCONNECTED, "the subscription's binding ended", Execution.EXECUTED)
            }
            if (existing != null && existing.owner.generation == owner.generation && existing.connection !== connection) {
                return refused("the subscription ID is already in use")
            }
            if (existing?.connection !== connection && subscriptions.values.count { it.connection === connection } >= config.maxSubscriptionsPerConnection) {
                return refused("too many subscriptions on this connection")
            }
            if (existing != null && existing.owner.generation != owner.generation) {
                end(existing, ErrorCodes.SERVICE_DISCONNECTED)
            }
            subscriptions[owner.key] = Subscription(owner, connection)
            val pending = early.filter { it.first == owner.key && it.second.generation == owner.generation }.map { it.second }
            early.removeAll { it.first == owner.key && it.second.generation == owner.generation }
            pending.forEach { onEvent(owner.key.serviceId, it.generation, it.event) }
        }
        telemetry.event("subscription_opened", "service" to owner.key.serviceId, "request" to owner.requestId)
        return null
    }

    private fun refused(reason: String) = RuntimeError(ErrorCodes.RESOURCE_EXHAUSTED, reason, Execution.EXECUTED)

    /** The subscriber knows the subscription now. */
    fun activate(owner: Owner, isCurrent: () -> Boolean) {
        synchronized(lock) {
            val subscription = subscriptions[owner.key]?.takeIf { it.owner === owner } ?: return
            if (!isCurrent()) end(subscription, subscription.endReason ?: ErrorCodes.SERVICE_DISCONNECTED)
            subscription.active = true
            drain(subscription)
        }
    }

    fun onEvent(serviceId: String, generation: Long, event: ServiceEvent) {
        val key = Key(serviceId, event.subscriptionId ?: return)
        synchronized(lock) {
            val subscription = subscriptions[key]
            if (subscription == null || subscription.owner.generation != generation) {
                if (subscription != null && subscription.owner.generation > generation) return
                // The terminal callback travels on another Binder object and may arrive after the first events.
                keepEarly(key, Early(generation, event, System.nanoTime()))
                return
            }
            if (subscription.endReason != null) return
            subscription.lastSequence = event.sequence
            val hasData = event.data != null && event.data.isNotEmpty()
            if (hasData || event.endReason == null) {
                val message = encode(key, event)
                if (message == null) {
                    end(subscription, "INVALID_EVENT")
                    abandon(subscription.owner)
                    return
                }
                subscription.buffer.addLast(message to event.data.size)
                subscription.bufferedBytes += event.data.size
            }
            subscription.endReason = event.endReason
            drain(subscription)
            val overflow = subscription.buffer.size > config.eventBufferPerSubscription ||
                subscription.bufferedBytes > config.eventBufferBytesPerSubscription
            if (overflow) {
                end(subscription, "SLOW_CONSUMER")
                abandon(subscription.owner)
            }
        }
    }

    fun acknowledge(connection: ClientConnection, key: Key, count: Int) {
        synchronized(lock) {
            val subscription = subscriptions[key]?.takeIf { it.connection === connection } ?: return
            subscription.unacknowledged = (subscription.unacknowledged - count.coerceAtLeast(0)).coerceAtLeast(0)
            drain(subscription)
        }
    }

    /** The subscriber left while its connection stays, for example behind a guest bridge. */
    fun drop(connection: ClientConnection, key: Key) = drop(key) { it.connection === connection }

    fun drop(owner: Owner) = drop(owner.key) { it.owner === owner }

    private fun drop(key: Key, matches: (Subscription) -> Boolean) {
        val owner = synchronized(lock) {
            val subscription = subscriptions[key]?.takeIf(matches) ?: return
            subscriptions.remove(key)
            subscription.owner
        }
        abandon(owner)
    }

    /** The subscriber is gone: free its buffers and stop the sources. */
    fun closeConnection(connection: ClientConnection) {
        val closed = synchronized(lock) {
            subscriptions.values.filter { it.connection === connection }.onEach { subscriptions.remove(it.owner.key) }
        }
        closed.forEach { abandon(it.owner) }
    }

    /** The Service or this version of it is gone. */
    fun closeGeneration(generation: Long, reason: String) {
        synchronized(lock) {
            subscriptions.values.filter { it.owner.generation == generation }.forEach { end(it, reason) }
            early.removeAll { it.second.generation == generation }
        }
    }

    /** Ends the subscriptions of a connection to Services it may no longer use, including what is still buffered. */
    fun closeServices(connection: ClientConnection, services: Set<String>, reason: String) {
        synchronized(lock) {
            subscriptions.values.filter { it.connection === connection && it.owner.key.serviceId in services }.forEach {
                end(it, reason)
                abandon(it.owner)
            }
        }
    }

    /** Ends one subscription from the platform side, for example when its events exceed the limits. */
    fun closeKey(key: Key, generation: Long, reason: String) = close(key, reason) { it.generation == generation }

    fun close(owner: Owner, reason: String) = close(owner.key, reason) { it === owner }

    private fun close(key: Key, reason: String, matches: (Owner) -> Boolean) {
        synchronized(lock) {
            val subscription = subscriptions[key]?.takeIf { matches(it.owner) } ?: return
            end(subscription, reason)
            abandon(subscription.owner)
        }
    }

    fun size(): Int = synchronized(lock) { subscriptions.size }

    fun hasAny(serviceId: String): Boolean = synchronized(lock) { subscriptions.keys.any { it.serviceId == serviceId } }

    private fun drain(subscription: Subscription) {
        if (!subscription.active) return
        while (subscription.unacknowledged < config.eventWindow) {
            val (message, bytes) = subscription.buffer.removeFirstOrNull() ?: break
            subscription.bufferedBytes -= bytes
            subscription.unacknowledged++
            subscription.connection.channel.event(message)
        }
        val reason = subscription.endReason
        if (reason != null && subscription.buffer.isEmpty()) end(subscription, reason)
    }

    private fun end(subscription: Subscription, reason: String) {
        if (!subscription.active) {
            // The subscriber does not know the ID yet, so the notice has to wait for it.
            subscription.endReason = reason
            subscription.buffer.clear()
            return
        }
        subscriptions.remove(subscription.owner.key)
        telemetry.event("subscription_closed", "service" to subscription.owner.key.serviceId, "request" to subscription.owner.requestId, "reason" to reason)
        subscription.connection.channel.subscriptionClosed(buildJsonObject {
            put("serviceId", subscription.owner.key.serviceId)
            put("subscriptionId", subscription.owner.key.subscriptionId)
            put("reason", reason)
            put("lastSequence", subscription.lastSequence)
        })
    }

    private fun keepEarly(key: Key, item: Early) {
        val limit = System.nanoTime() - config.earlyEventMillis * 1_000_000
        early.removeAll { it.second.nanos < limit }
        // Beyond the buffer the sequence gap tells the subscriber that something is missing.
        val waiting = early.count { it.first.serviceId == key.serviceId }
        if (waiting >= config.earlyEventBuffer) telemetry.count("early_event_dropped") else early.addLast(key to item)
    }

    private fun encode(key: Key, event: ServiceEvent): JsonObject? {
        val data = event.data ?: return null
        if (event.encoding != ContractNames.ENCODING_JSON) return null
        if (event.cursor.orEmpty().length > ContractLimits.MAX_CURSOR_LENGTH) return null
        val content = try {
            if (data.isEmpty()) JsonNull else BoundedJson.parse(data, ContractLimits.MAX_EVENT_BYTES)
        } catch (e: MalformedJsonException) {
            return null
        }
        return buildJsonObject {
            put("serviceId", key.serviceId)
            put("subscriptionId", key.subscriptionId)
            put("sequence", event.sequence)
            event.cursor?.let { put("cursor", it) }
            put("payload", Payload(event.encoding, content).toJson())
        }
    }
}
