package dev.moss.runtime.binding

/** One process that hosts a Service. Equal for every binding to the same process. */
interface ServiceProcess {
    /** Stays accurate after the binding was closed. */
    val alive: Boolean
}

/**
 * Remembers the processes behind connected Services. A binding that ended says little about the
 * process: the Runtime also closes bindings itself, and a blocked process may continue to work.
 */
class ServiceProcesses {
    enum class State {
        /** A process is alive, whether or not it answers. */
        RUNNING,

        /** Every process this Runtime was connected to has ended. */
        ENDED,

        /** This Runtime was never connected to the Service. */
        UNKNOWN,
    }

    private val lock = Any()
    private val known = HashMap<String, Set<ServiceProcess>>()

    fun onConnected(serviceId: String, process: ServiceProcess) = synchronized(lock) {
        known[serviceId] = known[serviceId].orEmpty().filterTo(mutableSetOf(process)) { it.alive }
    }

    fun stateOf(serviceId: String): State = synchronized(lock) {
        val processes = known[serviceId] ?: return State.UNKNOWN
        if (processes.any { it.alive }) State.RUNNING else State.ENDED
    }
}
