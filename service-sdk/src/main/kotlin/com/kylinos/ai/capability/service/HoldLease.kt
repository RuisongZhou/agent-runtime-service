package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.spi.ResourceHold
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** The lease was released or belongs to an earlier process, so the old operation must stop. */
class HoldReleasedException(holdId: String) : IllegalStateException("$holdId can no longer be used")

/**
 * One exclusive hold granted by the Runtime. Every access to the resource has to go through [use].
 * Once [release] returns no such access is running and none can start again, even when the old job
 * wakes up later. That is what allows the Runtime to give the resource to someone else.
 */
class HoldLease internal constructor(
    val holdId: String,
    val resourceId: String,
    val callerId: String,
    val sessionId: String,
    private val table: HoldTable,
    /** Hold state the Runtime was told, or null before the terminal callback. */
    private var reported: HoldState?,
    /** The Runtime may have given up a hold of an earlier process, so it can only be reported. */
    private val reportOnly: Boolean = false,
) {
    private val gate = ReentrantReadWriteLock()
    private var released = false

    val isReleased: Boolean get() = gate.read { released }

    /** Runs one step on the resource. Keep steps short: [release] waits for them. */
    fun <T> use(step: () -> T): T = gate.read {
        if (released || reportOnly) throw HoldReleasedException(holdId)
        step()
    }

    /** Ends the hold for good. Notifies the Runtime when the owning call has already been answered. */
    fun release() {
        val notify = gate.write {
            if (released) return
            released = true
            reported != null
        }
        table.onReleased(this, notify)
    }

    /**
     * Settles the hold for the terminal callback and returns the state to report. From here on a
     * release is announced through the control callback.
     */
    internal fun settle(requested: HoldState): HoldState {
        if (requested == HoldState.RELEASED) release()
        return gate.write {
            if (released) HoldState.RELEASED else requested.also { reported = it }
        }
    }

    /** The answer that said "released" was lost, so the Runtime has to be told separately. */
    internal fun announceIfReleased() {
        if (isReleased) table.announce(holdId)
    }

    internal fun snapshot(): ResourceHold? = gate.read {
        if (released) return null
        ResourceHold().also {
            it.resourceId = resourceId
            it.holdId = holdId
            it.callerId = callerId
            it.sessionId = sessionId
            it.holdState = (reported ?: HoldState.ACTIVE).wire
        }
    }
}

/** Holds of one Service in memory. Survives a rebind of the component within the same process. */
class HoldTable internal constructor(private val notifyReleased: (holdId: String) -> Unit) {
    private val leases = LinkedHashMap<String, HoldLease>()

    internal fun open(holdId: String, resourceId: String, callerId: String, sessionId: String): HoldLease =
        add(HoldLease(holdId, resourceId, callerId, sessionId, this, reported = null))

    /**
     * Reports a hold of an earlier process until it is released, because the screen it belongs to is
     * still open. Do this before holds are reported as recovered. The lease does not allow any further
     * operation: [HoldLease.use] fails. A job that wants to go on has to release it first and needs a
     * new call, because the Runtime refuses other operations while the hold is reported as active.
     */
    fun restore(holdId: String, resourceId: String, callerId: String, sessionId: String): HoldLease =
        add(HoldLease(holdId, resourceId, callerId, sessionId, this, reported = HoldState.ACTIVE, reportOnly = true))

    private fun add(lease: HoldLease): HoldLease {
        synchronized(leases) { leases[lease.holdId] = lease }
        return lease
    }

    fun find(holdId: String): HoldLease? = synchronized(leases) { leases[holdId] }

    fun all(): List<HoldLease> = synchronized(leases) { leases.values.toList() }

    internal fun onReleased(lease: HoldLease, notify: Boolean) {
        // Removed first: a snapshot taken from now on no longer contains the hold.
        synchronized(leases) { leases.remove(lease.holdId) }
        if (notify) notifyReleased(lease.holdId)
    }

    internal fun announce(holdId: String) = notifyReleased(holdId)

    internal fun snapshot(): Array<ResourceHold> = all().mapNotNull { it.snapshot() }.toTypedArray()
}
