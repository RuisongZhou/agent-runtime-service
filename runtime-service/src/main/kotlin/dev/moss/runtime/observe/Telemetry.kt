package dev.moss.runtime.observe

import dev.moss.runtime.contract.ErrorCodes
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
    private val counters = TreeMap<String, Long>()
    private val timings = TreeMap<String, Timing>()

    /** [fields] are identifiers and codes only. */
    fun event(kind: String, vararg fields: Pair<String, Any?>, error: Throwable? = null) {
        val line = fields.filter { it.second != null }.joinToString(" ", "$kind ") { "${it.first}=${it.second}" }.trim()
        synchronized(this) {
            if (recent.size == MAX_RECENT) recent.removeFirst()
            recent.addLast("${Instant.now()} $line")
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
        const val MAX_COUNTERS = 2_000
    }
}
