package com.kylinos.ai.capability.policy

import com.kylinos.ai.capability.contract.sha256
import java.io.File
import java.io.IOException

internal class TrustPermits(store: File) {
    private val directory = store.absoluteFile.parentFile!!
    private val prefix = store.name + ".permit-"
    private fun marker(id: String) = File(directory, prefix + sha256(id))

    fun create(id: String) {
        marker(id).outputStream().use {
            it.write(id.toByteArray())
            it.fd.sync()
        }
    }

    fun valid(id: String): Boolean = try {
        val file = marker(id)
        file.length() == id.length.toLong() && file.readText() == id
    } catch (_: IOException) {
        false
    }

    fun withdraw(id: String) {
        val file = marker(id)
        if (file.delete() || !file.exists()) return
        try {
            file.outputStream().use { it.fd.sync() }
        } catch (_: IOException) {
            return
        }
    }

    fun discardUnused(active: List<String>) {
        val used = active.map { marker(it).name }.toSet()
        directory.listFiles()?.filter { it.name.startsWith(prefix) && it.name !in used }?.forEach { it.delete() }
    }
}
