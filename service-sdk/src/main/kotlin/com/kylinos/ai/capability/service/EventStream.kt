package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.Delivery
import com.kylinos.ai.capability.contract.sendOneway
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.spi.IEventCredit
import com.kylinos.ai.capability.spi.IRuntimeEventCallback
import com.kylinos.ai.capability.spi.ServiceEvent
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

    /** Sizes of the events under way, oldest first. */
    private val underWay = ArrayDeque<Int>()
    private var retrying = false
    private var credit: IEventCredit = newCredit()

    /** A new binding starts with an empty window. Its subscriptions start over as well. */
    fun connect(callback: IRuntimeEventCallback?) = synchronized(this) {
        target = callback
        waiting.clear()
        underWay.clear()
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
        while (underWay.size < WINDOW && underWay.sum() < WINDOW_BYTES) {
            val event = waiting.firstOrNull() ?: return
            event.credit = credit
            when (sendOneway(callback) { callback.onEvent(event) }) {
                Delivery.SENT -> {
                    waiting.removeFirst()
                    underWay.addLast(event.data.size)
                }
                // Other transactions fill the buffer. A credit continues, or the timer when none is due.
                Delivery.BUSY -> return retryLater()
                Delivery.GONE -> {
                    // The Runtime starts over with a new binding.
                    target = null
                    waiting.clear()
                    return
                }
            }
        }
    }

    private fun retryLater() {
        if (retrying) return
        retrying = true
        Retry.later(Retry.DELAY_MILLIS) {
            synchronized(this) {
                retrying = false
                pump()
            }
        }
    }

    private fun newCredit(): IEventCredit = object : IEventCredit.Stub() {
        override fun onEventsHandled(count: Int) = synchronized(this@EventSender) {
            if (credit === this) {
                repeat(count.coerceIn(0, underWay.size)) { underWay.removeFirst() }
                pump()
            }
        }
    }

    private companion object {
        const val WINDOW = 32

        /** The asynchronous half of the Runtime's Binder buffer is about 500 KB and shared by everyone. */
        const val WINDOW_BYTES = 128 * 1024
        const val MAX_WAITING = 256
    }
}
