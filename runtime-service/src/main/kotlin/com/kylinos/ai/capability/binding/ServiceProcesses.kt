package com.kylinos.ai.capability.binding

import com.kylinos.ai.capability.catalog.CatalogEntry
import com.kylinos.ai.capability.resource.HoldOwner

/** The process a connection to a Service led to. */
interface ServiceProcess {
    /** Stays accurate after the binding was closed. */
    val alive: Boolean

    /** Stops watching. */
    fun forget()
}

/**
 * Remembers the process behind every connected Service. A binding that ended says little about the
 * process: the Runtime also closes bindings itself, and a blocked process may continue to work.
 */
class ServiceProcesses : AutoCloseable {
    enum class State {
        /** The process is alive, whether or not it answers. */
        RUNNING,
        ENDED,

        /** This Runtime was never connected to the Service. */
        UNKNOWN,
    }

    private val lock = Any()
    private val known = HashMap<HoldOwner, ServiceProcess>()
    private var closed = false

    /**
     * A component runs in one process at a time, so the latest connection is enough: an earlier one
     * led to the same process or to one that has ended.
     */
    fun onConnected(entry: CatalogEntry, process: ServiceProcess) {
        val previous = synchronized(lock) {
            if (closed) process else known.put(HoldOwner(entry), process)?.takeUnless { it === process }
        }
        previous?.forget()
    }

    fun stateOf(owner: HoldOwner): State = synchronized(lock) {
        val process = known[owner] ?: return State.UNKNOWN
        if (process.alive) State.RUNNING else State.ENDED
    }

    /** A watch outlives its binding only while the former owner may still hold a resource. */
    fun forgetUnused(serviceId: String, needed: (HoldOwner) -> Boolean) {
        val candidates = synchronized(lock) { known.filterKeys { it.serviceId == serviceId } }
        for ((owner, process) in candidates) {
            if (!needed(owner) && synchronized(lock) { known.remove(owner, process) }) process.forget()
        }
    }

    override fun close() {
        val watches = synchronized(lock) {
            closed = true
            known.values.toList().also { known.clear() }
        }
        watches.forEach(ServiceProcess::forget)
    }
}
