package com.kylinos.ai.capability.contract

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The guest client reads the same files, which keeps both implementations of the envelope aligned. */
class EnvelopeFixturesTest {
    private fun fixtures(name: String): List<JsonObject> =
        (Json.parseToJsonElement(File("wire/fixtures/$name").readText()) as JsonArray).map { it.jsonObject }

    @Test
    fun requestsAreReadAndWrittenUnchangedOrRefusedWithAStableCode() {
        for (fixture in fixtures("requests.json")) {
            val name = fixture.string("name")
            val operation = wireValueOrNull<Operation>(fixture.string("operation"))!!
            val message = fixture.getValue("message").jsonObject
            val error = fixture.string("error")
            val content = ByteArray(0).takeIf { operation == Operation.WRITE_FILE }
            fun decode() = EnvelopeCodec.decodeRequest(operation, BoundedJson.parseObject(message.toUtf8()), content)
            if (error == null) {
                assertEquals(name, message, EnvelopeCodec.encodeRequest(decode()))
            } else {
                val failure = assertThrows(name, InvalidEnvelopeException::class.java) { decode() }
                assertEquals(name, error, failure.code)
            }
        }
    }

    @Test
    fun framesAreReadAndWrittenUnchangedOrRefused() {
        fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        for (fixture in fixtures("frames.json")) {
            val name = fixture.string("name")
            fun read(bytes: ByteArray) = FrameReader(ByteArrayInputStream(bytes)).next()!!
            val bytes = bytes(fixture.string("frame")!!)
            if ("invalid" in fixture) {
                assertThrows(name, IOException::class.java) { read(bytes) }
                continue
            }
            val body = fixture.getValue("body").jsonObject
            val content = fixture.string("content")?.let(::bytes)
            // Written first, because writers may order the keys in their own way.
            for (frame in listOf(read(bytes), read(Frames.encode(fixture.string("type")!!, body, content)))) {
                assertEquals(name, fixture.string("type"), frame.type)
                assertEquals(name, body, frame.body)
                assertArrayEquals(name, content, frame.content)
            }
        }
    }

    @Test
    fun responsesAreReadAndWrittenUnchangedOrRefused() {
        for (fixture in fixtures("responses.json")) {
            val name = fixture.string("name")
            val message = fixture.getValue("message").jsonObject
            if ("invalid" in fixture) {
                assertThrows(name, MalformedJsonException::class.java) { EnvelopeCodec.decodeResponse(message.toUtf8()) }
            } else {
                assertEquals(name, message, EnvelopeCodec.encodeResponse(EnvelopeCodec.decodeResponse(message.toUtf8())))
            }
        }
    }
}
