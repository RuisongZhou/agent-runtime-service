package com.kylinos.ai.capability.contract

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContractTest {
    private val schema = """{"type":"object"}"""

    private fun descriptor(capabilities: String, extra: String = "") =
        """{"serviceId":"sample","serviceVersion":"1.0.0","name":"Sample","capabilities":[$capabilities]$extra}"""

    private fun capability(id: String = "a.read", version: String = "1.0", extra: String = "") =
        """{"id":"$id","version":"$version","name":"A","encoding":"application/json","inputSchema":"schemas/in.json","mode":"unary"$extra}"""

    private fun parse(descriptor: String, vararg files: Pair<String, String>, strict: Boolean = false): ServiceDeclaration {
        val content = mapOf("capability/service.json" to descriptor, "capability/schemas/in.json" to schema) + files
        val packaged = PackageFiles { path, max -> content[path]?.toByteArray()?.also { if (it.size > max) throw DescriptorException("too large") } }
        return DescriptorParser(strict, packaged).parse("capability/service.json")
    }

    private fun rejected(descriptor: String, vararg files: Pair<String, String>): String =
        assertThrows(DescriptorException::class.java) { parse(descriptor, *files) }.message!!

    @Test
    fun versionsServeOlderMinorsOfTheSameMajorOnly() {
        val offered = ContractVersion.parse("1.2")!!
        assertTrue(offered.serves(ContractVersion(1, 0)))
        assertFalse(offered.serves(ContractVersion(1, 3)))
        assertFalse(offered.serves(ContractVersion(2, 0)))
        listOf("", "1.", "01.0", "1.0.0", "-1", "1.x").forEach { assertNull(it, ContractVersion.parse(it)) }
    }

    @Test
    fun bothSidesUseTheHighestInterfaceVersionTheyShare() {
        val cases = listOf(
            Triple(VersionRange(1, 3), VersionRange(1, 1), 1),
            Triple(VersionRange(1, 3), VersionRange(1, 3), 3),
            Triple(VersionRange(2, 4), VersionRange(1, 3), 3),
            Triple(VersionRange(3, 4), VersionRange(1, 2), null),
        )
        for ((sdk, runtime, expected) in cases) {
            assertEquals("$sdk with $runtime", expected, sdk.highestCommon(runtime))
            assertEquals("$runtime with $sdk", expected, runtime.highestCommon(sdk))
        }
        assertThrows(IllegalArgumentException::class.java) { VersionRange(0, 1) }
        assertThrows(IllegalArgumentException::class.java) { VersionRange(2, 1) }
        assertEquals("the first released version is supported for good", listOf(1, 1), listOf(InterfaceVersions.SERVICE.min, InterfaceVersions.CLIENT.min))
    }

    /** The API snapshot has the names of constants, not their values. Other versions depend on the values. */
    @Test
    fun namesOnTheWireMatchTheSnapshot() {
        val constants = listOf(ContractNames::class.java, ErrorCodes::class.java, ContractLimits::class.java).flatMap { owner ->
            owner.fields.filter { it.name != "INSTANCE" }.map { "${owner.simpleName}.${it.name} = ${it.get(null)}" }
        }
        val values = listOf(
            CallStatus.entries, Execution.entries, RetryPolicy.entries, InteractionMode.entries, SessionRequirement.entries,
            UserInteraction.entries, HoldState.entries, HealthStatus.entries, Operation.entries,
        ).flatten().map { "${it.javaClass.simpleName}.${it.name} = ${(it as WireEnum).wire}" }
        val current = (constants + values).sorted()
        val snapshot = File("api/names.txt")
        if (System.getenv("UPDATE_NAMES") != null) snapshot.writeText(current.joinToString("\n", postfix = "\n"))
        assertEquals("run with UPDATE_NAMES=1 after an intended change", snapshot.readLines().joinToString("\n"), current.joinToString("\n"))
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
    fun anUnknownValueIsolatesOnlyThatCapability() {
        val fields = listOf("exclusiveResource", "session", "retryPolicy", "interaction")
        val newer = fields.associateWith { capability(id = "b.act", extra = ""","$it":"later"""") } + mapOf(
            "mode" to capability(id = "b.act").replace("\"unary\"", "\"later\""),
            "encoding" to capability(id = "b.act").replace("application/json", "later"),
            "combines" to capability(id = "b.act", extra = ""","combines":["job","later"]"""),
        )
        for ((field, capability) in newer) {
            val declaration = parse(descriptor(capability() + "," + capability))
            assertEquals(field, listOf("a.read"), declaration.capabilities.map { it.id })
            assertEquals(IsolatedCapability("b.act", "1.0", "$field has the unknown value later"), declaration.isolated.single())
            assertTrue(assertThrows(DescriptorException::class.java) { parse(descriptor(capability), strict = true) }.message!!.contains(field))
        }
    }

    @Test
    fun unknownFieldsAreIgnoredOnTheDeviceAndRefusedAtBuildTime() {
        val typo = descriptor(capability(extra = ""","cancelable":true"""))
        assertFalse(parse(typo).capabilities.single().cancellable)
        assertTrue(assertThrows(DescriptorException::class.java) { parse(typo, strict = true) }.message!!.contains("cancelable"))
        val later = descriptor(capability(), extra = ""","later":{"a":1}""")
        assertEquals(1, parse(later).capabilities.size)
        assertTrue(assertThrows(DescriptorException::class.java) { parse(later, strict = true) }.message!!.contains("later"))
        parse(descriptor(capability(), extra = ""","descriptorVersion":"1.0""""), strict = true)
    }

    /** The Service computes the digest with its own SDK, the Runtime with another version of the same code. */
    @Test
    fun theContractDigestNeverChanges() {
        val capability = parse(descriptor(capability(extra = ""","details":{"b":1,"a":[1.0,"\u00e9"]},"later":true"""))).capabilities.single()
        assertEquals("8798ea0ebc21cf0df4abfa011cf249e43bee941e1ebce4a1bc74d39a61309085", capability.contractDigest)
    }

    @Test
    fun invalidDescriptorsAreRejectedWithTheReason() {
        assertTrue(rejected("{").contains("JSON"))
        assertTrue(rejected(descriptor(capability() + "," + capability(version = "1.4"))).contains("twice"))
        assertTrue(rejected(descriptor(capability(extra = ""","retryPolicy":1"""))).contains("retryPolicy"))
        assertTrue(rejected(descriptor(capability(extra = ""","cancellable":"yes""""))).contains("cancellable"))
        assertTrue(rejected(descriptor("")).contains("empty"))
        assertTrue(rejected(descriptor(capability(), extra = ""","descriptorVersion":"2.0"""")).contains("descriptorVersion"))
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
    fun fileParametersAreMarkedWhereEveryoneLooksForThem() {
        fun input(properties: String, more: String = "") = "capability/schemas/in.json" to """{"type":"object","properties":{$properties}$more}"""
        val file = """{"type":"string","x-file":{"accept":[".docx","image/*"],"maxSize":100}}"""
        val good = input(""""doc":$file,"all":{"type":"array","items":{"type":"string","x-file":{}}},"text":{"type":"string"},"x-file":{"type":"string"}""")
        val schema = parse(descriptor(capability()), good, strict = true).capabilities.single().inputSchema
        assertEquals(setOf("doc", "all"), FileRules.parameters(schema))
        // A value that happens to look like the marker is none.
        parse(descriptor(capability()), input(""""a":{"const":{"x-file":{}}}"""))

        val wrongPlace = listOf(
            input(""""a":{"type":"object","properties":{"b":$file}}"""), input(""""a":{"type":"object","x-file":{}}"""),
            input(""""a":{"x-file":{}}"""), input(""""a":{"anyOf":[$file]}"""), input(""""a":{"type":"array","x-file":{},"items":{"type":"string"}}"""),
            input(""""a":{"type":"string"}""", ""","x-file":{}"""), input(""""a":{"${'$'}ref":"#/${'$'}defs/f"}""", ""","${'$'}defs":{"f":$file}"""),
        )
        for (schema in wrongPlace) assertTrue(schema.second, rejected(descriptor(capability()), schema).contains("only allowed"))
        val output = descriptor(capability(extra = ""","outputSchema":"schemas/in.json"""")).replace(""""inputSchema":"schemas/in.json"""", """"inputSchema":"schemas/none.json"""")
        assertTrue(rejected(output, input(""""doc":$file"""), "capability/schemas/none.json" to this.schema).contains("only allowed"))
        for (marker in listOf("true", """{"accept":[]}""", """{"accept":"docx"}""", """{"accept":["docx"]}""", """{"maxSize":0}""", """{"maxSize":"1"}""")) {
            rejected(descriptor(capability()), input(""""a":{"type":"string","x-file":$marker}"""))
        }
    }

    @Test
    fun namesAndPathsOfFilesStaySingleComponents() {
        for (name in listOf("a", "报告.docx", "a b", "..a", "x".repeat(255))) assertTrue(name, FileRules.isName(name))
        for (name in listOf("", " ", ".", "..", "a/b", "a\u0000", "a\n", "报".repeat(86))) assertFalse(name, FileRules.isName(name))
        assertTrue(FileRules.isPublicPath("Download/2026/a.pdf"))
        for (path in listOf("a.pdf", "/Download/a.pdf", "Download/../a", "Download//a", "Download/")) assertFalse(path, FileRules.isPublicPath(path))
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
    fun aUsedBufferShowsNothingOfTheFrameBefore() {
        val body = BoundedJson.parseObject("""{"requestId":"r","offset":0}""".toByteArray())
        val type = Operation.WRITE_FILE.wire
        val sizes = listOf(ContractLimits.MAX_FILE_CHUNK_BYTES, ContractLimits.MAX_FILE_CHUNK_BYTES / 2, 3, ContractLimits.MAX_FILE_CHUNK_BYTES - 1)
        val parts = sizes.mapIndexed { index, size -> ByteArray(size) { (it + index).toByte() } }
        val text = BoundedJson.parseObject("{\"a\":\"${"x".repeat(200_000)}\"}".toByteArray())
        val stream = ByteArrayInputStream(
            parts.map { Frames.encode(type, body, compact = true, it) }.reduce(ByteArray::plus) + Frames.encode("event", text),
        )
        val reader = FrameReader(stream)
        val kept = reader.next()!!.part!!
        for (part in parts.drop(1)) reader.next()!!.part!!.let {
            assertArrayEquals(part, it.toByteArray())
            it.release()
        }
        assertEquals(Frame("event", text), reader.next())
        assertArrayEquals("a buffer in use is not given to anybody else", parts[0], kept.toByteArray())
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

    /** The quick check of content that is only passed on. It may leave more to the parser, but never accept more. */
    @Test
    fun contentIsPassedOnUnchangedWhenTheParserAcceptsIt() {
        val nested = { levels: Int -> "[".repeat(levels) + "]".repeat(levels) }
        val valid = listOf(
            "{}", "[]", "null", "-0", "0.10", "2.5e+3", "1E-7", "\"示例😀\"", " { \"a\" : [1, true ,false,null] , \"b\":{} } ",
            "\"\\\" \\\\ \\/ \\b\\f\\n\\r\\t \\u4E2d \\ud83d\\ude00\"", nested(32),
        )
        for (text in valid) {
            assertTrue(text, JsonText(text.toByteArray(), 32).isValid())
            assertEquals(BoundedJson.parse(text.toByteArray()), BoundedJson.parse(BoundedJson.raw(text.toByteArray()).toUtf8()))
            assertEquals(text, BoundedJson.raw(text.toByteArray()).toString())
        }
        val invalid = listOf(
            "", " ", "NaN", "tru", "nulls", "-", "01", "1.", ".5", "+1", "1e", "1e+", "[1,]", "[,1]", "[1 2]", "{\"a\"}", "{\"a\":}", "{\"a\":1,}",
            "{a:1}", "{1:1}", "'a'", "\"a", "\"\\", "\"a\nb\"", "\"\u0000\"", "\"\\x\"", "\"\\u12g4\"", "{} {}", "[}", "[", "{", nested(33),
        ).map(String::toByteArray) + listOf(
            intArrayOf(0xC0, 0x80), intArrayOf(0xE0, 0x80, 0x80), intArrayOf(0xED, 0xA0, 0x80), intArrayOf(0xF4, 0x90, 0x80, 0x80),
            intArrayOf(0xF0, 0x80, 0x80, 0x80), intArrayOf(0xE4, 0xB8), intArrayOf(0x80), intArrayOf(0xF5, 0x80, 0x80, 0x80),
        ).map { character -> "\"".toByteArray() + ByteArray(character.size) { character[it].toByte() } + "\"".toByteArray() }
        for (bytes in invalid) {
            val text = bytes.toString(Charsets.ISO_8859_1)
            assertFalse(text, JsonText(bytes, 32).isValid())
            assertThrows(text, MalformedJsonException::class.java) { BoundedJson.raw(bytes) }
        }
        // Many parsers refuse half of a surrogate pair, so it is replaced as before.
        for (half in listOf("\\ud83d", "\\ude00", "\\ud83dx", "\\ud83d\\n", "\\ud83d\\ud83d")) {
            val text = "\"$half\"".toByteArray()
            assertFalse(half, JsonText(text, 32).isValid())
            assertEquals(BoundedJson.parse(text), BoundedJson.raw(text))
        }
    }
}
