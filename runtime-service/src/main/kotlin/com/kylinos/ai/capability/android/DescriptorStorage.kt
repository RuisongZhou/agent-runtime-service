package com.kylinos.ai.capability.android

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.kylinos.ai.capability.contract.FramePart
import com.kylinos.ai.capability.contract.Frames
import com.kylinos.ai.capability.file.FileContent
import com.kylinos.ai.capability.file.FileStorage
import java.io.File
import java.io.IOException

/** Keeps uploads in [directory], without a name, so that nothing is left behind even when the process is killed. */
class DescriptorStorage(private val directory: File) : FileStorage {
    override fun wrap(descriptor: ParcelFileDescriptor): FileContent = Content(descriptor, null)

    override fun create(): FileContent {
        val file = File.createTempFile("upload", null, directory)
        try {
            val output = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY)
            return Content(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), output)
        } finally {
            file.delete()
        }
    }

    private class Content(override val descriptor: ParcelFileDescriptor, private val output: ParcelFileDescriptor?) : FileContent {
        override fun inspect(writable: Boolean): Long = system {
            val mode = Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
            val status = Os.fstat(descriptor.fileDescriptor)
            if (!OsConstants.S_ISREG(status.st_mode)) throw IOException("a file is not a regular file")
            if (mode != if (writable) OsConstants.O_RDWR else OsConstants.O_RDONLY) throw IOException("a file is not opened the way it is declared")
            status.st_size
        }

        override fun read(offset: Long, length: Int): FramePart = system {
            val buffer = Frames.partBuffer()
            var count = 0
            while (count < length) {
                val more = Os.pread(descriptor.fileDescriptor, buffer, count, length - count, offset + count)
                if (more <= 0) break
                count += more
            }
            FramePart(buffer, 0, count)
        }

        override fun write(offset: Long, part: FramePart) = system {
            var count = 0
            while (count < part.size) {
                count += Os.pwrite(output!!.fileDescriptor, part.buffer, part.offset + count, part.size - count, offset + count)
            }
        }

        override fun duplicate(): ParcelFileDescriptor = descriptor.dup()

        override fun close() {
            descriptor.close()
            output?.close()
        }

        private inline fun <T> system(call: () -> T): T = try {
            call()
        } catch (e: ErrnoException) {
            throw IOException(e.message, e)
        }
    }
}
