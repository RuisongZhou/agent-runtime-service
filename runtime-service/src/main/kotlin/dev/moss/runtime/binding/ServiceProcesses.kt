package dev.moss.runtime.binding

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
class ServiceProcesses {
    enum class State {
        /** The process is alive, whether or not it answers. */
        RUNNING,
        ENDED,

        /** This Runtime was never connected to the Service. */
        UNKNOWN,
    }

    private val lock = Any()
    private val known = HashMap<String, ServiceProcess>()

    /**
     * A component runs in one process at a time, so the latest connection is enough: an earlier one
     * led to the same process or to one that has ended.
     */
    fun onConnected(serviceId: String, process: ServiceProcess) {
        synchronized(lock) { known.put(serviceId, process) }?.forget()
    }

    fun stateOf(serviceId: String): State {
        val process = synchronized(lock) { known[serviceId] } ?: return State.UNKNOWN
        return if (process.alive) State.RUNNING else State.ENDED
    }
}
