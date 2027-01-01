package com.kylinos.ai.capability.service

import android.os.Environment
import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.contract.ContractLimits
import com.kylinos.ai.capability.contract.DescriptorInputStream
import com.kylinos.ai.capability.contract.FileRules
import com.kylinos.ai.capability.spi.AttachedFile
import java.io.File
import java.io.InputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A file the caller handed over. It is closed with the answer, so a long job has to store the content before that. */
class ReceivedFile internal constructor(private val file: AttachedFile) {
    /** Chosen by the caller. A valid file name, but otherwise not trustworthy. */
    val name: String get() = file.name

    /** What the caller says. Check the content instead of relying on it. */
    val mimeType: String? get() = file.mimeType
    val size: Long get() = file.content.statSize

    /** Every stream starts at the beginning. */
    fun inputStream(): InputStream = DescriptorInputStream(file.content, closesDescriptor = false)
}

/** Files of one invocation: the ones that came with it, and the ones that go back with the answer. */
internal class CallFiles(received: Array<out AttachedFile>?, inputSchema: JsonObject, payload: JsonElement) {
    private val received = received.orEmpty().associateBy { it.name }
    private val names = names(inputSchema, payload)
    private val attached = LinkedHashMap<String, AttachedFile>()
    private var finished = false

    fun received(parameter: String): List<ReceivedFile> = names[parameter].orEmpty().map { ReceivedFile(received.getValue(it)) }

    /** [open] runs only when the file can be added. */
    fun attach(name: String, mimeType: String?, writable: Boolean, publicPath: String?, open: () -> ParcelFileDescriptor) = synchronized(this) {
        check(!finished) { "the call is already answered" }
        check(attached.size < ContractLimits.MAX_FILES) { "at most ${ContractLimits.MAX_FILES} files can be attached" }
        require(FileRules.isName(name)) { "the file name is invalid" }
        require(name !in attached) { "a file with this name is already attached" }
        require(mimeType == null || FileRules.isMimeType(mimeType)) { "the mimeType is invalid" }
        attached[name] = AttachedFile().also {
            it.name = name
            it.mimeType = mimeType
            it.publicPath = publicPath
            it.writable = writable
            it.content = open()
        }
    }

    /** Nothing can be attached any more. The files stay open until [close]. */
    fun finish(): Array<AttachedFile>? = synchronized(this) {
        finished = true
        attached.values.toTypedArray().takeIf { it.isNotEmpty() }
    }

    fun close() {
        finish()
        received.values.close()
        attached.values.close()
    }

    companion object {
        fun Collection<AttachedFile>.close() = forEach { it.content.close() }

        /** The files that each marked parameter refers to. The payload fits the schema already. */
        private fun names(inputSchema: JsonObject, payload: JsonElement): Map<String, List<String>> =
            FileRules.parameters(inputSchema).associateWith { parameter ->
                when (val value = (payload as? JsonObject)?.get(parameter)) {
                    is JsonArray -> value.mapNotNull(::text)
                    else -> listOfNotNull(value?.let(::text))
                }
            }

        private fun text(value: JsonElement) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

        /** Every marked parameter needs its file, and every file a parameter. Otherwise one of the two was forgotten. */
        fun problem(inputSchema: JsonObject, payload: JsonElement, received: Set<String>): String? {
            val names = names(inputSchema, payload)
            names.entries.firstOrNull { (_, files) -> !received.containsAll(files) }?.let { return "$.${it.key} names a file that was not sent" }
            return if (names.values.flatten().toSet() == received) null else "a file was sent that no parameter names"
        }

        /** Null unless the file is in shared storage, outside of the directories that belong to apps. */
        fun publicPath(file: File): String? = publicPath(file.canonicalPath, Environment.getExternalStorageDirectory().canonicalPath)

        fun publicPath(path: String, root: String): String? =
            path.takeIf { it.startsWith("$root/") }?.removePrefix("$root/")
                ?.takeIf { FileRules.isPublicPath(it) && !it.startsWith("Android/", ignoreCase = true) }
    }
}
