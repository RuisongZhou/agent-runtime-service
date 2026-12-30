package com.kylinos.ai.capability.android

import com.kylinos.ai.capability.observe.Telemetry

class SignerTrust(
    managedDigests: Collection<String>,
    private val readDynamic: (() -> String?)?,
    private val telemetry: Telemetry,
) {
    private val managed = parse(managedDigests, "static")

    @Volatile
    private var certificates = managed

    fun contains(digest: String) = digest in certificates

    fun matches(hasCertificate: (ByteArray) -> Boolean) = certificates.values.any(hasCertificate)

    fun reload(): Boolean {
        if (readDynamic == null) return false
        val raw = try {
            readDynamic.invoke()
        } catch (error: RuntimeException) {
            telemetry.failure("signer_setting_read", error)
            null
        }
        val next = managed + parse(raw?.split(',').orEmpty(), "dynamic")
        if (next.keys == certificates.keys) return false
        certificates = next
        return true
    }

    private fun parse(values: Collection<String>, source: String): Map<String, ByteArray> {
        var invalid = 0
        val result = mutableMapOf<String, ByteArray>()
        for (value in values) {
            val digest = value.trim()
            if (!SHA256.matches(digest)) {
                invalid++
                continue
            }
            val hex = digest.replace(":", "").lowercase()
            result[hex] = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        if (invalid > 0) telemetry.event("invalid_service_signers", "source" to source, "count" to invalid)
        return result
    }

    private companion object {
        val SHA256 = Regex("[0-9A-Fa-f]{64}|[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){31}")
    }
}
