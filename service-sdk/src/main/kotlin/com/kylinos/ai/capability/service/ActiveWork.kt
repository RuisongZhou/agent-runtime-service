package com.kylinos.ai.capability.service

import java.time.Duration
import java.time.Instant

/**
 * Jobs and sessions that still need the process. The Runtime asks for their number before it disconnects
 * from an idle Service. Every entry ends by itself at its limit, so one that is never finished only delays that.
 */
internal class ActiveWork(private val nanos: () -> Long = System::nanoTime) {
    private val jobs = HashMap<String, Long>()
    private val sessions = HashMap<String, Long>()

    /**
     * A quick job can finish before its receipt is sent, and a repeated request gets the receipt of a job that
     * finished earlier. Neither may count again.
     */
    private val finishedJobs = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > MAX_FINISHED
    }

    @Synchronized
    fun jobAccepted(id: String, maxRunTime: Duration) {
        if (id !in finishedJobs) jobs.putIfAbsent(id, nanos() + maxRunTime.toNanos())
    }

    @Synchronized
    fun jobResumed(id: String, maxRunTime: Duration) {
        finishedJobs.remove(id)
        jobs[id] = nanos() + maxRunTime.toNanos()
    }

    @Synchronized
    fun jobFinished(id: String) {
        jobs.remove(id)
        finishedJobs[id] = Unit
    }

    /** Every answer that carries the session tells its current expiry. 0 means that it is not known. */
    @Synchronized
    fun sessionReturned(id: String, expiresAtEpochMillis: Long) {
        val left = if (expiresAtEpochMillis > 0) Duration.between(Instant.now(), Instant.ofEpochMilli(expiresAtEpochMillis)) else LIMIT
        sessions[id] = nanos() + minOf(left, LIMIT).toNanos()
    }

    @Synchronized
    fun sessionFinished(id: String) {
        sessions.remove(id)
    }

    @Synchronized
    fun count(): Int {
        val now = nanos()
        jobs.values.removeAll { it - now <= 0 }
        sessions.values.removeAll { it - now <= 0 }
        return jobs.size + sessions.size
    }

    companion object {
        /** For a session, and for a job that names no limit. Also how long a call counts after its deadline. */
        val LIMIT: Duration = Duration.ofHours(1)
        private const val MAX_FINISHED = 256
    }
}
