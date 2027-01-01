package com.kylinos.ai.capability.client

import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.spi.AttachedFile
import java.io.File

/**
 * A file for a parameter that is marked with "x-file" in the schema of the capability. The value of the parameter is
 * the [name], which has to be unique within the call.
 *
 * [content] must be opened read-only, for example with ContentResolver.openFileDescriptor(uri, "r"). The client
 * closes it once the call was sent or has failed, so create a new one to repeat a call.
 */
class CallFile(val name: String, internal val content: ParcelFileDescriptor, val mimeType: String? = null) {
    constructor(file: File, mimeType: String? = null) :
        this(file.name, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), mimeType)

    internal fun toSpi() = AttachedFile().also {
        it.name = name
        it.mimeType = mimeType
        it.content = content
    }
}
