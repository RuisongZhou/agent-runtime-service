package com.kylinos.ai.capability

import com.kylinos.ai.capability.android.SignerTrust
import com.kylinos.ai.capability.observe.Telemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignerTrustTest {
    private val managed = "ab".repeat(32)
    private val extra = "c0".repeat(32)
    private val events = mutableListOf<String>()
    private val telemetry = Telemetry { line, _ -> events += line }

    @Test
    fun onlyEffectiveChangesInvalidateCachedDecisions() {
        var setting: String? = null
        val trust = SignerTrust(listOf(managed), { setting }, telemetry)
        assertFalse(trust.reload())
        assertFalse(trust.matches { it.contentEquals(ByteArray(32) { 0xc0.toByte() }) })
        setting = " $managed, $extra "
        assertTrue(trust.reload())
        assertTrue(trust.matches { it.contentEquals(ByteArray(32) { 0xc0.toByte() }) })
        setting = extra.uppercase().chunked(2).joinToString(":") + "," + extra
        assertFalse(trust.reload())
        setting = null
        assertTrue(trust.reload())
        assertFalse(trust.matches { it.contentEquals(ByteArray(32) { 0xc0.toByte() }) })
        assertTrue(trust.matches { it.contentEquals(ByteArray(32) { 0xab.toByte() }) })
    }

    @Test
    fun invalidItemsAreCountedWithoutLoggingValuesOrDroppingValidOnes() {
        val trust = SignerTrust(listOf("invalid", managed), { "zz,$extra,,${extra.drop(1)}" }, telemetry)
        assertTrue(trust.reload())
        val bytes = mutableListOf<Byte>()
        trust.matches { bytes += it.first(); false }
        assertEquals(listOf(0xab.toByte(), 0xc0.toByte()), bytes)
        assertEquals(listOf("invalid_service_signers source=static count=1", "invalid_service_signers source=dynamic count=3"), events)
    }

    @Test
    fun losingReadAccessRevokesDynamicTrustOnly() {
        var readable = true
        val trust = SignerTrust(listOf(managed), { if (readable) extra else throw SecurityException() }, telemetry)
        assertTrue(trust.reload())
        readable = false
        assertTrue(trust.reload())
        assertTrue(trust.matches { it.contentEquals(ByteArray(32) { 0xab.toByte() }) })
        assertFalse(trust.matches { it.contentEquals(ByteArray(32) { 0xc0.toByte() }) })
    }

    @Test
    fun disabledDynamicListLeavesOnlyManagedCertificates() {
        val trust = SignerTrust(listOf(managed), null, telemetry)
        assertFalse(trust.reload())
        assertTrue(trust.matches { it.contentEquals(ByteArray(32) { 0xab.toByte() }) })
        assertFalse(trust.matches { it.contentEquals(ByteArray(32) { 0xc0.toByte() }) })
    }
}
