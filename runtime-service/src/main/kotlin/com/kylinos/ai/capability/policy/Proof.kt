package com.kylinos.ai.capability.policy

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How two sides show each other that they know a secret without sending it. The key is the SHA-256 digest of the
 * secret, which is what [Pairings] keeps. Every text is different, so one side cannot return what the other sent.
 * See contract/wire/README.md.
 */
internal object Proof {
    private const val NONCE_BYTES = 32
    private val NONCE = Regex("[0-9a-f]{64}")
    private val random = SecureRandom()

    fun newNonce(): String = HexFormat.of().formatHex(ByteArray(NONCE_BYTES).also(random::nextBytes))

    fun isNonce(text: String) = NONCE.matches(text)

    /** Names the key. It is the same every time, but does not help to find the key. */
    fun keyId(digest: String): String = mac(digest, "id")

    fun ofRuntime(digest: String, clientNonce: String, runtimeNonce: String): String = mac(digest, "runtime:$clientNonce:$runtimeNonce")

    fun ofClient(digest: String, clientNonce: String, runtimeNonce: String): String = mac(digest, "client:$clientNonce:$runtimeNonce")

    /** Takes the same time wherever the first difference is. */
    fun matches(actual: String, expected: String) = MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())

    private fun mac(digest: String, text: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(HexFormat.of().parseHex(digest), "HmacSHA256"))
        return HexFormat.of().formatHex(mac.doFinal(text.toByteArray()))
    }
}
