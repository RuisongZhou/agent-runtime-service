package com.kylinos.ai.capability.file

import android.os.ParcelFileDescriptor
import com.kylinos.ai.capability.contract.FramePart
import java.io.Closeable
import java.io.IOException

/** An open file. Positions are always given, because copies of a descriptor share theirs. */
interface FileContent : Closeable {
    val descriptor: ParcelFileDescriptor

    /** Returns the size. Can block. Throws [IOException] unless it is a regular file and [writable] tells how it was opened. */
    fun inspect(writable: Boolean): Long

    /** Can block. Returns fewer bytes only at the end of the file. */
    fun read(offset: Long, length: Int): FramePart
    fun write(offset: Long, part: FramePart)

    /** For somebody who closes it independently. */
    fun duplicate(): ParcelFileDescriptor
}

/** Access to files, which only the platform can provide. */
interface FileStorage {
    /** Takes over a descriptor that came from another process. */
    fun wrap(descriptor: ParcelFileDescriptor): FileContent

    /** Creates a file that disappears with its last descriptor. Others only get to read it. */
    fun create(): FileContent
}

/**
 * A file that several threads use. It is closed after the last of them, because the number of a closed
 * descriptor may already stand for another file, whose content would then reach the wrong caller.
 */
class SharedFile(private val content: FileContent?, val writable: Boolean, private val onClosed: () -> Unit = {}) : Closeable {
    private var users = 0
    private var closed = false

    /** As [inspect] found it. Callers rely on the size they were told, even if the file changes. */
    @Volatile
    var size = 0L
        private set

    fun inspect() {
        size = access { it.inspect(writable) } ?: throw IOException("a file has no content")
    }

    /** Returns null when the file is closed or never had any content. */
    fun <T : Any> access(action: (FileContent) -> T): T? {
        val open = synchronized(this) { content?.takeUnless { closed }?.also { users++ } } ?: return null
        try {
            return action(open)
        } finally {
            if (synchronized(this) { --users == 0 && closed }) release()
        }
    }

    override fun close() {
        val last = synchronized(this) {
            if (closed) return
            closed = true
            users == 0
        }
        if (last) release()
    }

    private fun release() {
        content?.close()
        onClosed()
    }
}

/** A file on its way with a call or a result. */
class NamedFile(val name: String, val mimeType: String?, val publicPath: String?, val file: SharedFile) : Closeable by file

fun List<NamedFile>.closeAll() = forEach(NamedFile::close)
