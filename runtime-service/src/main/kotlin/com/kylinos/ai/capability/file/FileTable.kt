package com.kylinos.ai.capability.file

import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.RuntimeConfig
import com.kylinos.ai.capability.RuntimeThreads
import com.kylinos.ai.capability.binding.SyncLane
import com.kylinos.ai.capability.connection.ClientConnection
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.FileRules
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.RequestBody
import com.kylinos.ai.capability.contract.RuntimeFile
import com.kylinos.ai.capability.contract.RuntimeResponse
import com.kylinos.ai.capability.contract.UploadedFile
import com.kylinos.ai.capability.spi.AttachedFile
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Files that Services returned and that callers uploaded, by connection. The Runtime keeps descriptors, and content
 * only of uploads.
 *
 * A file can live on a file system of its owner that never answers. So everything that looks at one runs on a lane:
 * one for each Service and one for each connection, which occupy a single thread at most.
 */
class FileTable(private val config: RuntimeConfig, private val threads: RuntimeThreads, private val storage: FileStorage) {
    /** [serviceId] is null for an upload. */
    private class Entry(val connection: ClientConnection, val serviceId: String?, val file: SharedFile, val upload: Upload? = null) {
        var usedNanos = System.nanoTime()
    }

    /** What has arrived. The parts of a file can come in any order. */
    private class Upload {
        var end = 0L
        var received = 0L
    }

    /** By file ID, beginning with the one that was not used for the longest time. Its monitor also guards what uploads occupy. */
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private val uploadedBytes = HashMap<ClientConnection, Long>()

    private val serviceLanes = ConcurrentHashMap<String, SyncLane>()
    private val callerLanes = ConcurrentHashMap<ClientConnection, SyncLane>()

    fun laneOf(serviceId: String): SyncLane = serviceLanes.computeIfAbsent(serviceId) { newLane() }

    fun laneOf(connection: ClientConnection): SyncLane {
        val lane = callerLanes.computeIfAbsent(connection) { newLane() }
        // In this order: either this sees that the connection has ended, or closeConnection sees the lane.
        if (!connection.open) callerLanes.remove(connection)
        return lane
    }

    private fun newLane() = SyncLane(threads, config.fileTimeoutMillis, MAX_WAITING)

    // Files that travel with calls and results

    /** Takes over the descriptors. Nothing is known about them before [inspect]. */
    fun receive(files: Array<out AttachedFile?>?): List<NamedFile> = files.orEmpty().map { file ->
        // The interface requires a name and a descriptor, but the sender may not use the generated code.
        val content = (file?.content as ParcelFileDescriptor?)?.let(storage::wrap)
        NamedFile((file?.name as String?).orEmpty(), file?.mimeType, file?.publicPath, SharedFile(content, file?.writable == true))
    }

    /** [done] gets what is wrong with the files, or null. It runs on a control thread. */
    fun inspect(lane: SyncLane, files: List<NamedFile>, done: (String?) -> Unit) {
        val problem = FileRules.problem(files.map { it.name }, files.map { it.mimeType })
            ?: "the publicPath of a file is invalid".takeIf { files.any { it.publicPath != null && !FileRules.isPublicPath(it.publicPath) } }
        if (problem != null) return threads.control.execute { done(problem) }
        lane.submit({
            try {
                files.forEach { it.file.inspect() }
                null
            } catch (e: IOException) {
                e.message ?: "a file cannot be read"
            }
        }) { outcome ->
            done(when (outcome) {
                is SyncLane.Outcome.Done -> outcome.value
                is SyncLane.Outcome.Failed -> outcome.reason
            })
        }
    }

    /** Makes files of a Service available to the connection that called it. */
    fun register(connection: ClientConnection, serviceId: String, files: List<NamedFile>): List<RuntimeFile> {
        if (files.isEmpty()) return emptyList()
        val known = files.map { RuntimeFile(newId(), it.name, it.file.size, it.file.writable, it.mimeType, it.publicPath) }
        add(connection, known.zip(files) { info, named -> info.fileId to Entry(connection, serviceId, named.file) })
        return known
    }

    /** Hands uploads over to a call. Each of them serves only one, whatever becomes of it. Throws [FileException]. */
    fun take(connection: ClientConnection, uploads: List<UploadedFile>): List<NamedFile> {
        val found = synchronized(entries) {
            uploads.map { upload ->
                if (entries[upload.fileId]?.let { it.connection === connection && it.upload != null } == true) entries.remove(upload.fileId) else null
            }
        }
        val complete = uploads.zip(found).all { (upload, entry) ->
            entry == null || synchronized(entries) { entry.upload!!.end == upload.size && entry.upload.received == upload.size }
        }
        if (null in found || !complete) {
            found.forEach { it?.file?.close() }
            throw if (complete) FileException(ErrorCodes.FILE_UNAVAILABLE, "a file is not available")
            else FileException(ErrorCodes.INVALID_REQUEST, "a file was not uploaded completely")
        }
        return uploads.zip(found) { upload, entry -> NamedFile(upload.name, upload.mimeType, null, entry!!.file) }
    }

    class FileException(val code: String, message: String) : Exception(message)

    // Requests

    /** A descriptor of its own for an app on this device. Never waits for a file system. */
    fun open(connection: ClientConnection, fileId: String): ParcelFileDescriptor? = try {
        find(connection, fileId, upload = false)?.file?.access(FileContent::duplicate)
    } catch (e: IOException) {
        null
    }

    fun read(connection: ClientConnection, requestId: String, body: RequestBody.ReadFile, reply: (RuntimeResponse, FramePart?) -> Unit) {
        fun unavailable() = reply(RuntimeResponse.notStarted(requestId, ErrorCodes.FILE_UNAVAILABLE, "the file is not available"), null)
        val entry = find(connection, body.fileId, upload = false) ?: return unavailable()
        val left = entry.file.size - body.offset
        if (left < 0) return reply(RuntimeResponse.notStarted(requestId, ErrorCodes.INVALID_REQUEST, "the offset is behind the end of the file"), null)
        val length = left.coerceAtMost(ContractLimits.MAX_FILE_CHUNK_BYTES.toLong()).toInt()
        laneOf(entry.serviceId!!).submit({ entry.file.access { it.read(body.offset, length) } }) { outcome ->
            val part = (outcome as? SyncLane.Outcome.Done)?.value
            // The file may have become shorter, and the access may have ended in the meantime.
            if (part == null || part.size < length || find(connection, body.fileId, upload = false) == null) unavailable()
            else reply(RuntimeResponse.ok(requestId, buildJsonObject { put("eof", left == length.toLong()) }), part)
        }
    }

    fun write(connection: ClientConnection, requestId: String, body: RequestBody.WriteFile, reply: (RuntimeResponse, FramePart?) -> Unit) {
        fun refuse(code: String, message: String) = reply(RuntimeResponse.notStarted(requestId, code, message), null)
        // Before anything is added up, so that no sum can overflow.
        if (body.offset > config.maxUploadBytes) return refuse(ErrorCodes.RESOURCE_EXHAUSTED, TOO_MUCH)
        laneOf(connection).submit({
            try {
                store(connection, body)
            } catch (e: IOException) {
                throw FileException(ErrorCodes.RESOURCE_EXHAUSTED, "the file cannot be stored")
            } finally {
                body.content.release()
            }
        }) { outcome ->
            when (outcome) {
                is SyncLane.Outcome.Done -> reply(RuntimeResponse.ok(requestId, buildJsonObject { put("fileId", outcome.value) }), null)
                is SyncLane.Outcome.Failed -> (outcome.cause as? FileException).let {
                    refuse(it?.code ?: ErrorCodes.RESOURCE_EXHAUSTED, it?.message ?: outcome.reason)
                }
            }
        }
    }

    private fun store(connection: ClientConnection, body: RequestBody.WriteFile): String {
        val id = body.fileId ?: newId()
        val entry = if (body.fileId == null) newUpload(connection) else
            find(connection, id, upload = true) ?: throw FileException(ErrorCodes.FILE_UNAVAILABLE, "the file is not available")
        // While it is in use, so that what was reserved is also given back.
        val stored = try {
            entry.file.access { content ->
                reserve(entry, body.offset + body.content.size).also { if (it) content.write(body.offset, body.content) }
            }
        } catch (e: IOException) {
            close(listOf(id))
            entry.file.close()
            throw e
        }
        if (stored != true) {
            close(listOf(id))
            entry.file.close()
            throw if (stored == null) FileException(ErrorCodes.FILE_UNAVAILABLE, "the file is not available")
            else FileException(ErrorCodes.RESOURCE_EXHAUSTED, TOO_MUCH)
        }
        synchronized(entries) { entry.upload!!.received += body.content.size }
        if (body.fileId == null) add(connection, listOf(id to entry))
        return id
    }

    private fun newUpload(connection: ClientConnection): Entry {
        val upload = Upload()
        val file = SharedFile(storage.create(), writable = false) {
            synchronized(entries) {
                val left = (uploadedBytes[connection] ?: 0) - upload.end
                if (left > 0) uploadedBytes[connection] = left else uploadedBytes.remove(connection)
            }
        }
        return Entry(connection, null, file, upload)
    }

    /** Counts up to the end of the file, whether or not everything before has arrived. */
    private fun reserve(entry: Entry, end: Long): Boolean = synchronized(entries) {
        val upload = entry.upload!!
        val growth = end - upload.end
        if (growth <= 0) return true
        val own = uploadedBytes[entry.connection] ?: 0
        if (end > config.maxUploadBytes || own + growth > config.maxUploadBytesPerConnection ||
            uploadedBytes.values.sum() + growth > config.maxUploadBytesTotal
        ) return false
        upload.end = end
        uploadedBytes[entry.connection] = own + growth
        true
    }

    // Lifetime

    private fun find(connection: ClientConnection, fileId: String, upload: Boolean): Entry? = synchronized(entries) {
        entries[fileId]?.takeIf { it.connection === connection && (it.upload != null) == upload }?.also { it.usedNanos = System.nanoTime() }
    }

    private fun add(connection: ClientConnection, files: List<Pair<String, Entry>>) {
        val surplus = synchronized(entries) {
            entries += files
            val own = entries.filterValues { it.connection === connection }.keys
            val oldest = own.take((own.size - config.maxFilesPerConnection).coerceAtLeast(0)).mapNotNull(entries::remove)
            oldest + entries.keys.take((entries.size - config.maxFiles).coerceAtLeast(0)).mapNotNull(entries::remove)
        }
        surplus.forEach { it.file.close() }
        // Checked once they are listed: a connection that ends right now is noticed here or by closeConnection.
        if (!connection.open) closeConnection(connection)
    }

    fun close(fileIds: List<String>) = synchronized(entries) { fileIds.mapNotNull(entries::remove) }.forEach { it.file.close() }

    fun closeConnection(connection: ClientConnection) {
        closeWhere { it.connection === connection }
        callerLanes.remove(connection)
    }

    /** Files of Services that the caller may not use any more. */
    fun closeServices(connection: ClientConnection, services: Set<String>) = closeWhere { it.connection === connection && it.serviceId in services }

    fun closeIdle() {
        val now = System.nanoTime()
        closeWhere { now - it.usedNanos > config.fileIdleMillis * 1_000_000 }
    }

    private fun closeWhere(condition: (Entry) -> Boolean) = close(synchronized(entries) { entries.filterValues(condition).keys.toList() })

    fun size(): Int = synchronized(entries) { entries.size }

    private fun newId() = "file-${UUID.randomUUID()}"

    private companion object {
        /** Only a limit for senders with short deadlines. All others are bound by their operations under way. */
        const val MAX_WAITING = 512
        const val TOO_MUCH = "too much content is uploaded"
    }
}
