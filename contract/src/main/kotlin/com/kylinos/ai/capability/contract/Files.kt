package com.kylinos.ai.capability.contract

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** A file that came with a response. Open it with the client that received the response. */
data class RuntimeFile(
    val fileId: String,
    /** The result refers to the file by this name. The Service chose it, so it is not trustworthy. */
    val name: String,
    val size: Long,
    /** Whether the file itself can be changed through its descriptor. */
    val writable: Boolean,
    val mimeType: String? = null,
    /** Where the file is in shared storage, for example "Download/report.pdf". Null for a file that is elsewhere. */
    val publicPath: String? = null,
)

/** A file that was uploaded over the same connection before the call that uses it. */
@InternalCapabilityApi
data class UploadedFile(val fileId: String, val name: String, val size: Long, val mimeType: String?)

/** What the Runtime accepts as description of a file, whoever sends it. */
@InternalCapabilityApi
object FileRules {
    private val MIME_TYPE = Regex("[A-Za-z0-9!#$&^_.+-]{1,63}/[A-Za-z0-9!#$&^_.+-]{1,63}")

    /** One component of a path. Receivers may store the file under this name. */
    fun isName(name: String): Boolean = name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it.isISOControl() } && name.toByteArray().size <= ContractLimits.MAX_FILE_NAME_BYTES

    fun isMimeType(text: String): Boolean = MIME_TYPE.matches(text)

    fun isPublicPath(path: String): Boolean = path.toByteArray().size <= ContractLimits.MAX_FILE_PATH_BYTES &&
        path.split('/').let { parts -> parts.size > 1 && parts.all(::isName) }

    /** Why these files cannot travel together, or null. */
    fun problem(names: List<String>, mimeTypes: List<String?>): String? = when {
        names.size > ContractLimits.MAX_FILES -> "more than ${ContractLimits.MAX_FILES} files"
        !names.all(::isName) -> "the name of a file is invalid"
        names.toSet().size != names.size -> "two files have the same name"
        mimeTypes.any { it != null && !isMimeType(it) } -> "the mimeType of a file is invalid"
        else -> null
    }

    /** Names of the parameters that are files. */
    fun parameters(inputSchema: JsonObject): Set<String> =
        (inputSchema["properties"] as? JsonObject).orEmpty().filterValues { marked(it) != null }.keys

    /** The marked schema of a parameter: its own, or the one of the items when it takes several files. */
    internal fun marked(parameter: JsonElement): JsonObject? {
        val schema = parameter as? JsonObject ?: return null
        val single = if (schema.string("type") == "array") schema["items"] as? JsonObject else schema
        return single?.takeIf { it.string("type") == "string" && ContractNames.SCHEMA_FILE in it }
    }
}
