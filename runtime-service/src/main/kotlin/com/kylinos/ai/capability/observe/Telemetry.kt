package com.kylinos.ai.capability.observe

import com.kylinos.ai.capability.contract.ErrorCodes
import java.time.Instant
import java.util.TreeMap
import java.util.concurrent.TimeUnit

/** Receives one line per runtime event, for example to forward it to logcat. */
fun interface EventSink {
    fun write(line: String, error: Throwable?)
}

/**
 * Runtime events and metrics for diagnosis. Never used for recovery, and never given business
 * payloads, idempotency keys or paths.
 */
class Telemetry(private val sink: EventSink) {
    private class Timing {
        var count = 0L
        var totalNanos = 0L
        var maxNanos = 0L
    }

    private val recent = ArrayDeque<String>()
    private val recentDiagnostics = ArrayDeque<DiagnosticEvent>()

    /** Everything worth showing in order. Problems are also in [recentDiagnostics], where many calls cannot displace them. */
    private val log = ArrayDeque<LogEntry>()
    private var logged = 0L
    private val counters = TreeMap<String, Long>()
    private val timings = TreeMap<String, Timing>()

    /** [fields] are identifiers and codes only. */
    fun event(kind: String, vararg fields: Pair<String, Any?>, error: Throwable? = null) {
        val line = fields.filter { it.second != null }.joinToString(" ", "$kind ") { "${it.first}=${it.second}" }.trim()
        synchronized(this) {
            val time = Instant.now()
            if (recent.size == MAX_RECENT) recent.removeFirst()
            recent.addLast("$time $line")
            if (kind !in STEPS) {
                val details = fields.mapNotNull { (key, value) ->
                    if (value == null || key !in DIAGNOSTIC_FIELDS) null
                    else if (key == "reason" && value.toString().startsWith("protocol error:")) key to "protocol error"
                    else key to value.toString().take(200)
                }.toMap()
                val event = DiagnosticEvent(time, kind, details)
                if (log.size == MAX_LOG) log.removeFirst()
                log.addLast(LogEntry(++logged, event))
                if (kind in DIAGNOSTIC_KINDS || kind == "call_settled" && "code" in details) {
                    if (recentDiagnostics.size == MAX_DIAGNOSTIC_EVENTS) recentDiagnostics.removeFirst()
                    recentDiagnostics.addLast(event)
                }
            }
            increment(kind)
        }
        sink.write(line, error)
    }

    fun count(name: String) {
        synchronized(this) { increment(name) }
    }

    /** Error codes come from Services, so the number of names has to be limited. */
    private fun increment(name: String) {
        counters.merge(if (name in counters || counters.size < MAX_COUNTERS) name else "other", 1, Long::plus)
    }

    fun time(name: String, nanos: Long) {
        synchronized(this) {
            val timing = timings.getOrPut(name, ::Timing)
            timing.count++
            timing.totalNanos += nanos
            timing.maxNanos = maxOf(timing.maxNanos, nanos)
        }
    }

    fun failure(where: String, error: Throwable) = event("internal_error", "where" to where, "code" to ErrorCodes.INTERNAL, error = error)

    fun counter(name: String): Long = synchronized(this) { counters[name] ?: 0 }

    data class DiagnosticEvent(val time: Instant, val kind: String, val fields: Map<String, String>)

    /** [sequence] grows by one with every entry, so a reader notices what it has missed. */
    class LogEntry(val sequence: Long, val event: DiagnosticEvent)

    fun diagnostics(): List<DiagnosticEvent> = synchronized(this) { recentDiagnostics.reversed() }

    /** What was logged after the entry with this sequence, the oldest first. */
    fun log(after: Long): List<LogEntry> = synchronized(this) { log.filter { it.sequence > after } }

    fun dump(): String = synchronized(this) {
        buildString {
            appendLine("counters:")
            counters.forEach { (name, value) -> appendLine("  $name=$value") }
            appendLine("timings (count, mean us, max us):")
            timings.forEach { (name, t) ->
                val mean = TimeUnit.NANOSECONDS.toMicros(t.totalNanos / t.count)
                appendLine("  $name=${t.count}, $mean, ${TimeUnit.NANOSECONDS.toMicros(t.maxNanos)}")
            }
            appendLine("recent events:")
            recent.forEach { appendLine("  $it") }
        }
    }

    private companion object {
        const val MAX_RECENT = 256
        const val MAX_DIAGNOSTIC_EVENTS = 64
        const val MAX_LOG = 1_000
        const val MAX_COUNTERS = 2_000
        val DIAGNOSTIC_FIELDS = setOf("where", "code", "service", "capability", "reason", "caller", "status", "execution", "suspended", "cause",
            "package", "elapsed", "services", "issues", "added", "changed", "removed")

        /** Steps on the way to something that gets an entry of its own. */
        val STEPS = setOf("call_dispatched", "binding_started", "hold_check_started", "cancel_answered")
        val DIAGNOSTIC_KINDS = setOf(
            "agent_requested", "agent_allowed", "agent_denied", "agent_changed", "agent_revoked", "agent_restored",
            "internal_error", "disconnected", "guest_stream_failed", "guest_refused", "binding_lost", "contract_conflict",
            "call_refused", "cancel_not_delivered", "hold_state_missing", "hold_acquired", "hold_released", "hold_check_finished",
        )
    }
}
