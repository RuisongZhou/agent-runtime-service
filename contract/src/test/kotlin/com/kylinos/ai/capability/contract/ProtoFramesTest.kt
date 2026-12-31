package com.kylinos.ai.capability.contract

import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The guest client reads the same files. The bytes in them were made by the official compiler. */
class ProtoFramesTest {
    private val fixtures = BoundedJson.parseObject(File("wire/fixtures/frames.json").readBytes())

    private fun fixtures(kind: String): List<JsonObject> = (fixtures.getValue(kind) as JsonArray).map { it.jsonObject }
    private fun JsonObject.bytes() = string("protobuf")!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun JsonObject.body() = getValue("body").jsonObject

    /** Content is kept as text and has to be read before it can be compared. */
    private fun Frame.parsed() = Frame(type, BoundedJson.parseObject(body.toUtf8(), maxDepth = ContractLimits.MAX_ENVELOPE_DEPTH))

    @Test
    fun framesAreReadAndWrittenLikeTheOfficialCompilerDoes() {
        for (fixture in fixtures("frames")) {
            val name = fixture.string("name")
            val type = fixture.string("type")!!
            assertEquals(name, fixture.string("protobuf"), ProtoFrames.encode(type, fixture.body())!!.joinToString("") { "%02x".format(it) })
            assertEquals(name, Frame(type, fixture.body()), ProtoFrames.decode(fixture.bytes()).parsed())
        }
        for (fixture in fixtures("readable")) {
            assertEquals(fixture.string("name"), Frame(fixture.string("type")!!, fixture.body()), ProtoFrames.decode(fixture.bytes()).parsed())
        }
    }

    @Test
    fun whatHasNoCompactFormIsSentAsJson() {
        for (fixture in fixtures("jsonOnly")) {
            val type = fixture.string("type")!!
            assertNull(fixture.string("name"), ProtoFrames.encode(type, fixture.body()))
            val stream = ByteArrayInputStream(Frames.encode(type, fixture.body(), compact = true))
            assertEquals(Frame(type, fixture.body()), FrameReader(stream).next())
        }
    }

    @Test
    fun aMalformedFrameDoesNotEndTheStream() {
        for (fixture in fixtures("malformed")) {
            val content = fixture.bytes()
            assertThrows(fixture.string("name"), MalformedJsonException::class.java) { ProtoFrames.decode(content) }
            val next = Frames.encode(Frames.PING, JsonObject(emptyMap()))
            val reader = FrameReader(ByteArrayInputStream(byteArrayOf(0, 0, 0, content.size.toByte()) + content + next))
            assertEquals(Frames.MALFORMED, reader.next()!!.type)
            assertEquals(Frames.PING, reader.next()!!.type)
        }
    }

    @Test
    fun theFieldsAreThoseOfTheProtoFile() {
        val expected = sortedMapOf<String, MutableSet<String>>()
        var current = ""
        for (line in File("wire/frames.proto").readLines()) {
            val words = line.trim().removeSuffix(";").split(" ")
            if (words[0] == "message") expected[words[1].also { current = it }] = sortedSetOf()
            val equals = words.indexOf("=")
            if (equals >= 2 && current.isNotEmpty()) expected.getValue(current) += words.subList(equals - 2, equals + 2).joinToString(" ")
        }
        val actual = sortedMapOf<String, MutableSet<String>>()
        fun collect(message: ProtoFrames.Message) {
            if (message.name in actual) return
            actual[message.name] = message.fields.mapTo(sortedSetOf()) { field ->
                val name = field.key.replace(Regex("[A-Z]")) { "_" + it.value.lowercase() }
                val type = when (field.kind) {
                    ProtoFrames.Kind.TEXT -> "string"
                    ProtoFrames.Kind.NUMBER -> "int64"
                    ProtoFrames.Kind.FLAG -> "bool"
                    ProtoFrames.Kind.JSON -> "bytes"
                    ProtoFrames.Kind.MESSAGE -> field.message!!.name
                }
                "$type ${if (name == "result" && type == "bytes") "result_json" else name} = ${field.number}"
            }
            message.fields.forEach { field -> field.message?.let(::collect) }
        }
        collect(ProtoFrames.FRAME)
        assertEquals(expected, actual)
    }

    /** The first byte decides how a frame is read. */
    @Test
    fun noCompactFrameLooksLikeJson() {
        for (field in ProtoFrames.FRAME.fields) assertTrue(field.key, ProtoFrames.isProto(byteArrayOf((field.number shl 3 or 2).toByte())))
        for (text in listOf("{}", " {}", "\n{}", "\r\n{}", "\t{}")) assertTrue(text, !ProtoFrames.isProto(text.toByteArray()))
    }
}
