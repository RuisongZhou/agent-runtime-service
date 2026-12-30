package com.kylinos.ai.capability.resource

import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.catalog.ServiceTrust
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.wireValueOrNull
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.spi.ResourceSnapshot
import java.io.IOException
import java.util.UUID

/** Who holds a resource. [sessionId] is the Agent session or an internal ID of a local connection. */
data class Holder(val callerId: String, val sessionId: String)

/** Only records written before signer tracking can have an unknown signer. */
data class HoldOwner(val serviceId: String, val packageName: String, val signerDigest: String?) {
    constructor(entry: CatalogEntry) : this(entry.serviceId, entry.identity.packageName, entry.identity.signerDigest)
}

data class Hold(
    val holdId: String,
    val resourceId: String,
    val holder: Holder,
    val serviceId: String,
    val packageName: String,
    val state: HoldState,
    val signerDigest: String? = null,
) {
    val owner = HoldOwner(serviceId, packageName, signerDigest)
}

sealed interface AcquireResult {
    data class Granted(val holdId: String) : AcquireResult
    data class Refused(val unconfirmed: Boolean) : AcquireResult
}

/**
 * Coordinates exclusive resources. At any time a resource is used by one Service for one holder, with
 * at most one active operation. Everybody else is refused at once. Every change is written to [store]
 * inside the same critical section.
 */
class HoldRegistry(private val store: HoldStore, private val telemetry: Telemetry) {
    private data class Record(
        val hold: Hold,
        /** Binding that owns the hold. Null for holds loaded from disk until the Service confirms them. */
        val generation: Long?,
        val confirmed: Boolean,
        /** False between the grant and the moment the request was handed to the Service. */
        val dispatched: Boolean,
        val updatedNanos: Long,
        /** Registry change that last touched the record. */
        val change: Long,
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, Record>()

    /** Released hold IDs, so late callbacks and older snapshots cannot bring them back. */
    private val released = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > MAX_RELEASED
    }

    /** Services that must report before anything is granted, because the local record was lost. */
    private val unreported = store.initial.awaiting.toMutableSet()
    private var changes = 0L

    /** True when the stored record was missing or damaged and every declaring Service must be asked. */
    val recordLost: Boolean = store.initial.lost

    /** Saved with the holds, so that another restart does not take a partial record for the truth. */
    private var complete = !recordLost

    init {
        synchronized(lock) {
            for (hold in store.initial.holds) {
                records[hold.holdId] = Record(hold, null, confirmed = false, dispatched = true, System.nanoTime(), 0)
            }
            save()
        }
    }

    /**
     * Atomically checks the resource and registers a new active hold. Throws [IOException] without
     * granting anything when the hold cannot be recorded.
     */
    fun acquire(resourceId: String, holder: Holder, serviceId: String, packageName: String, signerDigest: String, generation: Long): AcquireResult =
        synchronized(lock) {
            refusal(resourceId, holder, serviceId, HoldOwner(serviceId, packageName, signerDigest))?.let { return it }
            val hold = Hold("hold-${UUID.randomUUID()}", resourceId, holder, serviceId, packageName, HoldState.ACTIVE, signerDigest)
            put(hold, generation, confirmed = true, dispatched = false)
            try {
                write()
            } catch (e: IOException) {
                records.remove(hold.holdId)
                throw e
            }
            telemetry.event("hold_acquired", "hold" to hold.holdId, "resource" to resourceId, "service" to serviceId)
            AcquireResult.Granted(hold.holdId)
        }

    /** Whether a request would be refused right now. Avoids binding a Service only to refuse the call. */
    fun wouldRefuse(resourceId: String, holder: Holder, serviceId: String): AcquireResult.Refused? =
        synchronized(lock) { refusal(resourceId, holder, serviceId) }

    private fun refusal(resourceId: String, holder: Holder, serviceId: String, owner: HoldOwner? = null): AcquireResult.Refused? {
        if (!complete) return AcquireResult.Refused(unconfirmed = true)
        val current = records.values.filter { it.hold.resourceId == resourceId }
        if (current.any { !it.confirmed || (owner != null && it.hold.serviceId == serviceId && it.hold.owner != owner) }) {
            return AcquireResult.Refused(unconfirmed = true)
        }
        val conflict = current.any { it.hold.serviceId != serviceId || it.hold.holder != holder || it.hold.state == HoldState.ACTIVE }
        return if (conflict) AcquireResult.Refused(unconfirmed = false) else null
    }

    /** The request was handed to the Service, behind everything sent to it before. */
    fun onDispatched(holdId: String) = synchronized(lock) {
        val record = records[holdId] ?: return
        put(record.hold, record.generation, record.confirmed)
    }

    /** The call was never dispatched. */
    fun withdraw(holdId: String) = synchronized(lock) { remove(holdId, "withdrawn") }

    /**
     * Applies the hold state of a terminal callback. Returns false when the state was missing, in
     * which case the hold stays active and has to be checked with the Service.
     */
    fun onTerminal(holdId: String, generation: Long, state: HoldState?): Boolean = synchronized(lock) {
        val record = records[holdId]?.takeIf { it.generation == generation } ?: return true
        when (state) {
            HoldState.RELEASED -> remove(holdId, "terminal")
            HoldState.RESERVED -> {
                put(record.hold.copy(state = HoldState.RESERVED), generation, record.confirmed)
                save()
            }
            HoldState.ACTIVE, null -> put(record.hold, generation, record.confirmed)
        }
        return state != null
    }

    /**
     * A release reported after the terminal callback. The caller has checked that it came through the
     * Service's current binding. Only the owner of a hold can release it.
     */
    fun onReleased(holdId: String, entry: CatalogEntry): Boolean = synchronized(lock) {
        if (records[holdId]?.hold?.owner != HoldOwner(entry)) {
            telemetry.event("hold_release_ignored", "hold" to holdId, "service" to entry.serviceId)
            return false
        }
        remove(holdId, "notified")
        true
    }

    /** Invalidate older snapshots and return the last change covered by this check. */
    fun markUnconfirmed(owner: HoldOwner) = synchronized(lock) {
        val affected = records.values.filter { it.hold.owner == owner && it.confirmed }
        for (record in affected) {
            records[record.hold.holdId] = record.copy(confirmed = false, change = ++changes)
        }
        changes
    }

    /** Only a Runtime-signed entry of the original package can confirm a pre-approval record. */
    fun pinLegacy(owner: HoldOwner, entry: CatalogEntry): HoldOwner = synchronized(lock) {
        if (owner.signerDigest != null || owner.serviceId != entry.serviceId || owner.packageName != entry.identity.packageName ||
            entry.trust != ServiceTrust.SAME_SIGNER || entry.identity.signerDigest.isBlank()) return owner
        val previous = records.filterValues { it.hold.owner == owner }
        if (previous.isEmpty() && owner !in unreported) return owner
        val pinned = HoldOwner(entry)
        for ((id, record) in previous) {
            records[id] = record.copy(hold = record.hold.copy(signerDigest = pinned.signerDigest))
        }
        val waiting = unreported.remove(owner)
        if (waiting) unreported += pinned
        try {
            write()
        } catch (error: IOException) {
            records.putAll(previous)
            if (waiting) {
                unreported.remove(pinned)
                unreported += owner
            }
            telemetry.failure("hold_record", error)
            return owner
        }
        pinned
    }

    /** Marks the start of a check. Changes made after it win over the snapshot. */
    fun beginCheck(): Long = synchronized(lock) { changes }

    /**
     * Replaces the holds of a Service with its ready snapshot. Holds changed after [since] keep their
     * newer state, and released holds are not restored. Holds are recorded before they are used, so an
     * unknown one is only believed while the record is incomplete. The caller has made sure that the Service had
     * received every request dispatched before [since] when it took the snapshot.
     */
    fun applySnapshot(entry: CatalogEntry, generation: Long, snapshot: ResourceSnapshot, since: Long) {
        require(snapshot.ready) { "only a ready snapshot can be applied" }
        val owner = HoldOwner(entry)
        synchronized(lock) {
            val reported = snapshot.holds.orEmpty().filter { it.holdId != null }.associateBy { it.holdId }
            for (record in records.values.filter { it.hold.owner == owner }) {
                val settled = record.dispatched && record.change <= since
                if (settled && record.hold.holdId !in reported) remove(record.hold.holdId, "checked", persist = false)
            }
            for ((holdId, item) in reported) {
                val known = records[holdId]
                if (holdId in released || (known != null && known.change > since)) continue
                val credible = if (known != null) known.hold.owner == owner else owner in unreported
                if (!credible) continue
                val state = wireValueOrNull<HoldState>(item.holdState)?.takeIf { it != HoldState.RELEASED } ?: HoldState.ACTIVE
                val hold = known?.hold?.copy(state = state) ?: Hold(
                    holdId, item.resourceId ?: continue, Holder(item.callerId ?: continue, item.sessionId ?: continue),
                    owner.serviceId, owner.packageName, state, owner.signerDigest,
                )
                put(hold, generation, confirmed = true)
            }
            reported(owner)
        }
    }

    /** The process of the Service is gone for good. Its unconfirmed holds end, and it cannot bring them back. */
    fun releaseLost(owner: HoldOwner, since: Long) = synchronized(lock) {
        records.values.filter { it.hold.owner == owner && !it.confirmed && it.change <= since }
            .forEach { remove(it.hold.holdId, "service_lost", persist = false) }
        reported(owner)
    }

    /** Pin the reporters before the first check. An interrupted recovery retains those identities. */
    fun requireReports(entries: Collection<CatalogEntry>): Set<String> = synchronized(lock) {
        if (store.initial.awaiting.isEmpty()) {
            val known = records.values.mapTo(mutableSetOf()) { it.hold.owner }
            unreported += known
            val pinned = known.mapTo(mutableSetOf()) { it.serviceId }
            entries.filter { it.serviceId !in pinned }.mapTo(unreported, ::HoldOwner)
        }
        complete = unreported.isEmpty()
        save()
        servicesToCheck()
    }

    private fun reported(owner: HoldOwner) {
        if (unreported.remove(owner) && unreported.isEmpty()) complete = true
        save()
    }

    fun holds(): List<Hold> = synchronized(lock) { records.values.map { it.hold } }

    fun ownersOf(serviceId: String, uncertainOnly: Boolean = false): Set<HoldOwner> = synchronized(lock) {
        val owners = unreported.filterTo(mutableSetOf()) { it.serviceId == serviceId }
        records.values.filter { it.hold.serviceId == serviceId && (!uncertainOnly || !it.confirmed) }.mapTo(owners) { it.hold.owner }
    }

    /** Services whose answer is needed before the resource can be granted again. */
    fun servicesToCheck(): Set<String> = synchronized(lock) {
        records.values.filter { !it.confirmed }.mapTo(unreported.mapTo(mutableSetOf()) { it.serviceId }) { it.hold.serviceId }
    }

    /** Services with holds that have not changed for [millis]. */
    fun staleServices(millis: Long): Set<String> = synchronized(lock) {
        val limit = System.nanoTime() - millis * 1_000_000
        records.values.filter { it.updatedNanos < limit }.mapTo(mutableSetOf()) { it.hold.serviceId }
    }

    fun describe(): List<String> = synchronized(lock) {
        records.values.map { "${it.hold.resourceId} ${it.hold.holdId} ${it.hold.serviceId} ${it.hold.state.wire} confirmed=${it.confirmed}" } +
            unreported.map { "waiting for a report from ${it.serviceId}" }
    }

    data class Status(val holds: List<Pair<Hold, Boolean>>, val awaitingReports: Set<String>)

    fun status(): Status = synchronized(lock) {
        Status(records.values.map { it.hold to it.confirmed }, unreported.mapTo(mutableSetOf()) { it.serviceId })
    }

    private fun put(hold: Hold, generation: Long?, confirmed: Boolean, dispatched: Boolean = true) {
        records[hold.holdId] = Record(hold, generation, confirmed, dispatched, System.nanoTime(), ++changes)
    }

    private fun remove(holdId: String, cause: String, persist: Boolean = true) {
        val record = records.remove(holdId) ?: return
        changes++
        released[holdId] = Unit
        if (persist) save()
        telemetry.event("hold_released", "hold" to holdId, "service" to record.hold.serviceId, "cause" to cause)
    }

    /** A stale file is safe: after a restart its holds are checked with their Services. */
    private fun save() {
        try {
            write()
        } catch (e: IOException) {
            telemetry.failure("hold_record", e)
        }
    }

    private fun write() {
        val start = System.nanoTime()
        store.save(records.values.map { it.hold }, complete, unreported.toSet())
        telemetry.time("hold_record_write", System.nanoTime() - start)
    }

    private companion object {
        const val MAX_RELEASED = 1024
    }
}
