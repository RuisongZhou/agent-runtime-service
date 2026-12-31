package com.kylinos.ai.capability.console

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Up to where the log of one Runtime instance was read. */
internal data class LogPosition(val instance: String? = null, val sequence: Long = 0)

internal class LogChunk(val instance: String, val more: Boolean, val entries: List<JsonObject>)

internal fun parseLog(text: String?): LogChunk? {
    if (text == null) return null
    val json = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
    val entries = (json["entries"] as? JsonArray)?.filterIsInstance<JsonObject>() ?: return null
    return LogChunk(json.value("instanceId") ?: return null, json.value("more") == "true", entries)
}

/** All that is new. An instance that started in the meantime is read from its beginning. Null when the Runtime has no log. */
internal fun readLog(from: LogPosition, read: (after: Long) -> String?): List<LogChunk>? {
    val chunks = mutableListOf<LogChunk>()
    var position = from
    repeat(MAX_CHUNKS) {
        val chunk = parseLog(read(position.sequence)) ?: return null
        if (chunk.instance != position.instance && position.sequence > 0) {
            position = LogPosition(chunk.instance)
            return@repeat
        }
        chunks += chunk
        if (!chunk.more) return chunks
        position = LogPosition(chunk.instance, chunk.entries.lastOrNull()?.number("sequence") ?: return chunks)
    }
    return chunks
}

/** [id] is unique in this window. The sequences of the Runtime start again when it restarts. */
internal class LogEntry(val id: Long, val time: String?, val kind: String?, val fields: JsonObject)

/**
 * What this window has read. It keeps the entries of a Runtime that has ended, because they tell what happened
 * before, and more entries than the Runtime itself.
 */
internal class LogBuffer {
    private val kept = ArrayDeque<LogEntry>()
    private var ids = 0L
    var position = LogPosition()
        private set

    /** False for a Runtime that is older than the log. */
    var supported = true
        private set

    val entries: List<LogEntry> get() = kept.toList()

    fun add(chunks: List<LogChunk>?) {
        supported = chunks != null
        for (chunk in chunks.orEmpty()) {
            var last = if (chunk.instance == position.instance) position.sequence else 0
            for (entry in chunk.entries) {
                val sequence = entry.number("sequence") ?: continue
                if (sequence <= last) continue
                if (last > 0 && sequence > last + 1) keep(null, MISSED, JsonObject(mapOf("count" to JsonPrimitive(sequence - last - 1))))
                keep(entry.value("time"), entry.value("kind"), entry["fields"] as? JsonObject ?: JsonObject(emptyMap()))
                last = sequence
            }
            position = LogPosition(chunk.instance, last)
        }
    }

    private fun keep(time: String?, kind: String?, fields: JsonObject) {
        if (kept.size == MAX_ENTRIES) kept.removeFirst()
        kept.addLast(LogEntry(ids++, time, kind, fields))
    }

    /** Only here. What was cleared does not come back, because reading goes on from [position]. */
    fun clear() = kept.clear()

    companion object {
        /** Not from the Runtime: there were more entries than it keeps. */
        const val MISSED = "missed"
        const val MAX_ENTRIES = 2_000
    }
}

private const val MAX_CHUNKS = 50
