package com.kylinos.ai.capability.contract

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractTest {
    private val schema = """{"type":"object"}"""

    private fun descriptor(capabilities: String, spi: String = "2.0") =
        """{"descriptorVersion":"1.0","serviceId":"sample","serviceVersion":"1.0.0","spiVersion":"$spi","name":"Sample","capabilities":[$capabilities]}"""

    private fun capability(id: String = "a.read", version: String = "1.0", extra: String = "") =
        """{"id":"$id","version":"$version","name":"A","encoding":"application/json","inputSchema":"schemas/in.json","mode":"unary"$extra}"""

    private fun parse(descriptor: String, vararg files: Pair<String, String>): ServiceDeclaration {
        val content = mapOf("capability/service.json" to descriptor, "capability/schemas/in.json" to schema) + files
        return DescriptorParser { path, max -> content[path]?.toByteArray()?.also { if (it.size > max) throw DescriptorException("too large") } }
            .parse("capability/service.json")
    }

    private fun rejected(descriptor: String, vararg files: Pair<String, String>): String =
        assertThrows(DescriptorException::class.java) { parse(descriptor, *files) }.message!!

    @Test
    fun versionsServeOlderMinorsOfTheSameMajorOnly() {
        val offered = ContractVersion.parse("1.2")!!
        assertTrue(offered.serves(ContractVersion(1, 0)))
        assertFalse(offered.serves(ContractVersion(1, 3)))
        assertFalse(offered.serves(ContractVersion(2, 0)))
        assertEquals(ContractVersion(2, 0), ContractVersion.negotiateSpi(ContractVersion(2, 7)))
        assertNull(ContractVersion.negotiateSpi(ContractVersion(1, 0)))
        listOf("", "1.", "01.0", "1.0.0", "-1", "1.x").forEach { assertNull(it, ContractVersion.parse(it)) }
    }

    @Test
    fun undeclaredFieldsGetTheirCautiousDefaults() {
        val capability = parse(descriptor(capability())).capabilities.single()
        assertEquals(RetryPolicy.UNSAFE, capability.retryPolicy)
        assertEquals(UserInteraction.NONE, capability.interaction)
        assertEquals(SessionRequirement.NONE, capability.session)
        assertFalse(capability.cancellable)
        assertNull(capability.exclusiveResource)
    }

    @Test
    fun severalMajorVersionsCanExistSideBySide() {
        val declaration = parse(descriptor(capability(version = "1.1") + "," + capability(version = "2.0")))
        assertEquals("1.1", declaration.find("a.read", ContractVersion(1, 0))!!.version.toString())
        assertEquals("2.0", declaration.find("a.read", ContractVersion(2, 0))!!.version.toString())
        assertNull(declaration.find("a.read", ContractVersion(3, 0)))
    }

    @Test
    fun unknownResourceIsolatesOnlyThatCapability() {
        val declaration = parse(descriptor(capability() + "," + capability(id = "b.act", extra = ""","exclusiveResource":"system.audio"""")))
        assertEquals(listOf("a.read"), declaration.capabilities.map { it.id })
        assertEquals("b.act", declaration.isolated.single().id)
    }

    @Test
    fun invalidDescriptorsAreRejectedWithTheReason() {
        assertTrue(rejected("{").contains("JSON"))
        assertTrue(rejected(descriptor(capability() + "," + capability(version = "1.4"))).contains("twice"))
        assertTrue(rejected(descriptor(capability(extra = ""","retryPolicy":"maybe""""))).contains("retryPolicy"))
        assertTrue(rejected(descriptor(capability(extra = ""","cancellable":"yes""""))).contains("cancellable"))
        assertTrue(rejected(descriptor("")).contains("empty"))
        assertTrue(rejected(descriptor(capability()).replace("application/json", "text/plain")).contains("encoding"))
        assertTrue(rejected(descriptor(capability()).replace("\"descriptorVersion\":\"1.0\"", "\"descriptorVersion\":\"2.0\"")).contains("descriptorVersion"))
    }

    @Test
    fun schemaReferencesCannotLeaveThePackage() {
        for (path in listOf("../secret.json", "/etc/hosts", "https://example.com/x.json", "schemas//in.json", "missing.json")) {
            rejected(descriptor(capability()).replace("schemas/in.json", path))
        }
        rejected(descriptor(capability()), "capability/schemas/in.json" to """{"properties":{"a":{"${'$'}ref":"https://example.com/x"}}}""")
        parse(descriptor(capability()), "capability/schemas/in.json" to """{"properties":{"a":{"${'$'}ref":"#/${'$'}defs/x"}}}""")
    }

    @Test
    fun oversizedAndDeeplyNestedInputIsRefusedBeforeParsing() {
        rejected(descriptor(capability()), "capability/schemas/in.json" to "{\"a\":\"${"x".repeat(ContractLimits.MAX_SCHEMA_BYTES)}\"}")
        assertThrows(MalformedJsonException::class.java) { BoundedJson.parse(("[".repeat(100_000)).toByteArray()) }
        assertThrows(MalformedJsonException::class.java) { BoundedJson.parse(byteArrayOf(0x22, 0xC3.toByte(), 0x28, 0x22)) }
        BoundedJson.parse("\"[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[\\\"\"".toByteArray())
    }

    @Test
    fun liveDescriptorMustMatchTheStaticDeclaration() {
        val declaration = parse(descriptor(capability() + "," + capability(id = "b.read")))
        val live = declaration.toSpi()
        assertTrue((declaration.compareWith(live) as DescriptorCheck.Match).missing.isEmpty())

        val changed = declaration.toSpi().also { it.capabilities[0].contractDigest = "other" }
        assertEquals(setOf("a.read"), (declaration.compareWith(changed) as DescriptorCheck.Match).missing.keys.map { it.first }.toSet())
        val fewer = declaration.toSpi().also { it.capabilities = it.capabilities.copyOf(1).requireNoNulls() }
        assertEquals(1, (declaration.compareWith(fewer) as DescriptorCheck.Match).missing.size)
        assertTrue(declaration.compareWith(declaration.toSpi().also { it.serviceId = "other" }) is DescriptorCheck.Conflict)
        assertTrue(declaration.compareWith(declaration.toSpi().also { it.spiVersion = "2.1" }) is DescriptorCheck.Conflict)
    }

    @Test
    fun framesSurviveSplittingAndRejectBrokenLengths() {
        val body = BoundedJson.parseObject("""{"a":1}""".toByteArray())
        val bytes = Frames.encode("event", body) + Frames.encode("ping", body)
        val reader = FrameReader(object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, 1)
        })
        assertEquals(Frame("event", body), reader.next())
        assertEquals("ping", reader.next()!!.type)
        assertNull(reader.next())

        assertThrows(FrameException::class.java) { FrameReader(ByteArrayInputStream(byteArrayOf(0x7F, 0, 0, 0))).next() }
        assertThrows(FrameException::class.java) { FrameReader(ByteArrayInputStream(byteArrayOf(0, 0, 0, 0))).next() }
        assertThrows(FrameException::class.java) { FrameReader(ByteArrayInputStream(bytes.copyOf(8))).next() }
    }

    @Test
    fun onlyJsonThatEveryParserAcceptsIsAccepted() {
        for (text in listOf("NaN", "abc", "-", "01", "1.", ".5", "+1", "1e", "[tru]", "{\"a\":Infinity}", "\"\u0001\"")) {
            assertThrows(text, MalformedJsonException::class.java) { BoundedJson.parse(text.toByteArray()) }
        }
        for (text in listOf("null", "-0", "1e999", "0.10", "12345678901234567890123", "[true,false]", "\"NaN\"")) {
            assertEquals(text, BoundedJson.parse(text.toByteArray()).toString())
        }
    }
}
