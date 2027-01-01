package com.kylinos.ai.capability.console

import com.kylinos.ai.capability.api.IAgentAccess
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccessSnapshotTest {
    private val block = "文".repeat(65_536)
    private val header = """{"snapshotToken":"one","length":65537}"""

    private fun reader(first: String?, part: (String, Int) -> String?): IAgentAccess =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IAgentAccess::class.java)) { _, method, args ->
            when (method.name) {
                "getSnapshot" -> first
                "snapshotPart" -> part(args[0] as String, args[1] as Int)
                else -> throw AssertionError(method.name)
            }
        } as IAgentAccess

    @Test
    fun ordinarySnapshotsNeedNoOtherCallEvenWhenNamesContainTheHeaderKey() {
        val inline = """{"schemaVersion":3,"serviceRevision":"r1","serviceApps":[],"services":[],"agents":[],"requests":[],"names":{"agent:a":"snapshotToken"}}"""
        assertEquals(inline, reader(inline) { _, _ -> throw AssertionError() }.readSnapshot())
        assertEquals(block, reader(block) { _, _ -> throw AssertionError() }.readSnapshot())
    }

    @Test
    fun offsetsCountUtf16UnitsAndOnlyTheCompletedSnapshotCanBeUsed() {
        val prefix = """{"schemaVersion":3,"serviceRevision":"r1","serviceApps":[],"services":[],"agents":[],"requests":[],"names":{},"extra":""""
        val snapshot = prefix.padEnd(65_535, '文') + "😀" + block + "\"}"
        val offsets = mutableListOf<Int>()
        val remote = reader(header.replace("65537", snapshot.length.toString())) { token, offset ->
            assertEquals("one", token)
            offsets.add(offset)
            snapshot.substring(offset, minOf(offset + block.length, snapshot.length))
        }
        val result = remote.readSnapshot()
        assertEquals(snapshot, result)
        assertEquals("r1", parseAccess(result)?.serviceRevision)
        assertEquals(listOf(0, 65_536, 131_072), offsets)
    }

    @Test
    fun invalidHeadersAreRejectedBeforeAllocatingOrFetchingParts() {
        val invalid = listOf(null, "", "{\"snapshotToken\":", header.replace("one", " "), header.replace("\"one\"", "null"),
            header.replace("one", "x".repeat(129)), header.replace("{", "{\"schemaVersion\":3,")) +
            listOf("0", "-1", "65536", "8388609", "4295032833", "1.2", "null", "\"65537\"").map { header.replace("65537", it) }
        for (first in invalid) assertNull(reader(first) { _, _ -> throw AssertionError() }.readSnapshot())
    }

    @Test
    fun anExpiredTokenOrBadSegmentDiscardsAllPreviouslyReadData() {
        for (last in listOf(null, "", "xy")) {
            assertNull(reader(header) { _, offset -> if (offset == 0) block else last }.readSnapshot())
        }
        assertNull(reader(header) { _, _ -> block.dropLast(1) }.readSnapshot())
        assertNull(reader(header) { _, _ -> block + "x" }.readSnapshot())
        assertNull(reader(header) { _, offset -> if (offset == 0) block else throw SecurityException() }.readSnapshot())
        assertEquals(block + "y", reader(header.replace("one", "two")) { token, offset ->
            assertEquals("two", token)
            if (offset == 0) block else "y"
        }.readSnapshot())
    }
}
