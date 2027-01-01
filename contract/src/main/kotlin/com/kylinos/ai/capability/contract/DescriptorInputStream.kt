package com.kylinos.ai.capability.contract

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import java.io.IOException
import java.io.InputStream

/** Reads a file at a position of its own, because copies of a descriptor share theirs. */
@InternalCapabilityApi
class DescriptorInputStream(private val descriptor: ParcelFileDescriptor, private val closesDescriptor: Boolean) : InputStream() {
    private var position = 0L

    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val count = try {
            Os.pread(descriptor.fileDescriptor, bytes, offset, length, position)
        } catch (e: ErrnoException) {
            throw IOException(e.message, e)
        } catch (e: IllegalStateException) {
            throw IOException("the file is closed", e)
        }
        if (count <= 0) return -1
        position += count
        return count
    }

    override fun close() {
        if (closesDescriptor) descriptor.close()
    }
}
