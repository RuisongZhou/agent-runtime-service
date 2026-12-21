package dev.moss.runtime.service

import android.os.RemoteException
import dev.moss.runtime.contract.ContractLimits
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.toUtf8
import dev.moss.runtime.spi.IEventCredit
import dev.moss.runtime.spi.IRuntimeEventCallback
import dev.moss.runtime.spi.ServiceEvent
import kotlinx.serialization.json.JsonElement

/** Source side of one subscription. */
class EventStream internal constructor(
    val subscriptionId: String,
    val callerId: String,
    private val sender: EventSender,
) {
    private var sequence = 0L
    private var ended = false

    /** Runs once when the stream ends for any reason, including a subscriber that went away. */
    @Volatile
    var onEnded: (reason: String) -> Unit = {}

    /**
     * Sends an event. Returns false once the stream has ended. Under sustained overload events are
     * skipped, and the gap in their sequence numbers tells the subscriber.
     */
    fun publish(data: JsonElement, cursor: String? = null): Boolean = synchronized(this) {
        if (ended) return false
        val bytes = data.toUtf8()
        require(bytes.size <= ContractLimits.MAX_EVENT_BYTES) { "event exceeds ${ContractLimits.MAX_EVENT_BYTES} bytes" }
        sender.send(event(bytes, cursor, null))
        true
    }

    /** Ends the stream after an unsubscribe, an expiry or a revoked permission. */
    fun end(reason: String) = finish(reason, announce = true)

    internal fun finish(reason: String, announce: Boolean) {
        synchronized(this) {
            if (ended) return
            ended = true
            if (announce) sender.send(event(ByteArray(0), null, reason))
        }
        onEnded(reason)
    }

    private fun event(bytes: ByteArray, cursor: String?, endReason: String?) = ServiceEvent().also {
        it.subscriptionId = subscriptionId
        it.sequence = ++sequence
        it.cursor = cursor
        it.endReason = endReason
        it.encoding = ContractNames.ENCODING_JSON
        it.data = bytes
    }
}

/** Bounds the events that are under way on the Binder object, as oneway calls report no completion. */
internal class EventSender {
    private val waiting = ArrayDeque<ServiceEvent>()
    private var target: IRuntimeEventCallback? = null
    private var underWay = 0
    private var credit: IEventCredit = newCredit()

    /** A new binding starts with an empty window. Its subscriptions start over as well. */
    fun connect(callback: IRuntimeEventCallback?) = synchronized(this) {
        target = callback
        waiting.clear()
        underWay = 0
        credit = newCredit()
    }

    fun send(event: ServiceEvent) = synchronized(this) {
        // An end marker is always kept, so the subscriber learns about it after the backlog.
        if (waiting.size >= MAX_WAITING && event.endReason == null) return
        waiting.addLast(event)
        pump()
    }

    private fun pump() {
        val callback = target ?: return
        while (underWay < WINDOW) {
            val event = waiting.removeFirstOrNull() ?: return
            event.credit = credit
            try {
                callback.onEvent(event)
                underWay++
            } catch (e: RemoteException) {
                // The Runtime is gone. It starts over with a new binding.
                target = null
                waiting.clear()
                return
            }
        }
    }

    private fun newCredit(): IEventCredit = object : IEventCredit.Stub() {
        override fun onEventsHandled(count: Int) = synchronized(this@EventSender) {
            if (credit === this) {
                underWay = (underWay - count).coerceAtLeast(0)
                pump()
            }
        }
    }

    private companion object {
        const val WINDOW = 32
        const val MAX_WAITING = 256
    }
}
