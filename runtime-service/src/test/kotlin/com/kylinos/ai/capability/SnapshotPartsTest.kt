package com.kylinos.ai.capability

import com.kylinos.ai.capability.android.SnapshotParts
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotPartsTest {
    private val block = "a".repeat(65_536)
    private var time = 0L
    private val timers = mutableListOf<Pair<Long, Runnable>>()
    private val parts = SnapshotParts({ time }) { task, delay -> timers.add(time + delay to task) }

    private fun start(text: String): String {
        val header = Json.parseToJsonElement(parts.start(text)).jsonObject
        assertEquals(text.length, header.getValue("length").jsonPrimitive.int)
        return header.getValue("snapshotToken").jsonPrimitive.content.also { assertTrue(it.isNotBlank()) }
    }

    @Test
    fun simultaneousReadersKeepTheirOwnTextAcrossRefreshes() {
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CyclicBarrier(4)
        try {
            val reads = (1..4).map { index ->
                pool.submit<String> {
                    val token = start("$index$block$index")
                    barrier.await(5, TimeUnit.SECONDS)
                    val first = parts.read(token, 0)
                    assertEquals(block, parts.start(block))
                    barrier.await(5, TimeUnit.SECONDS)
                    first + parts.read(token, first.length)
                }
            }
            reads.forEachIndexed { index, read ->
                assertEquals("${index + 1}$block${index + 1}", read.get(10, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun finishingOneTokenOrReadingAnInvalidOffsetNeverConsumesAnother() {
        val first = start(block + "1")
        val second = start(block + "1")
        assertNotEquals(first, second)
        assertEquals("", parts.read(null, 0))
        assertEquals("", parts.read("unknown", 0))
        for (offset in listOf(-1, block.length + 1, Int.MAX_VALUE)) assertEquals("", parts.read(first, offset))
        assertEquals(block, parts.read(first, 0))
        assertEquals("1", parts.read(first, block.length))
        assertEquals("", parts.read(first, 0))
        assertEquals(block, parts.read(second, 0))
        assertEquals("1", parts.read(second, block.length))
    }

    @Test
    fun anAbandonedSnapshotExpiresWithoutExtendingItsLifetimeOnRead() {
        val first = start(block + "1")
        time = 5_000
        val second = start(block + "2")
        time = 14_999
        assertEquals(block, parts.read(first, 0))
        assertEquals(15_000L, timers.single().first)
        time++
        assertEquals("", parts.read(first, block.length))
        timers.removeAt(0).second.run()
        assertEquals(20_000L, timers.single().first)
        assertEquals(block, parts.read(second, 0))
        time = 20_000
        timers.removeAt(0).second.run()
        assertTrue(timers.isEmpty())
        assertEquals("", parts.read(second, block.length))
    }

    @Test
    fun capacityProtectsExistingReadersAndIsAvailableAgainOnCompletion() {
        val tokens = List(4) { start(block + it) }
        assertEquals("", parts.start(block + "overflow"))
        assertEquals("0", parts.read(tokens.first(), block.length))
        start(block + "new")
        assertEquals("3", parts.read(tokens.last(), block.length))
        time = 15_000
        repeat(4) { start(block + it) }
    }

    @Test
    fun bothTheIndividualAndCombinedSizeAreBounded() {
        val largest = block.repeat(128)
        assertEquals("", parts.start(largest + "x"))
        val token = start(largest)
        start(largest)
        assertEquals("", parts.start(block + "extra"))
        assertEquals(block, parts.read(token, largest.length - block.length))
        start(block + "extra")
    }

    @Test
    fun aFailedTimerCannotLeaveAnUnboundedSnapshot() {
        val unavailable = SnapshotParts({ time }) { _, _ -> error("timer stopped") }
        assertEquals("", unavailable.start(block + "1"))
        assertEquals(block, unavailable.start(block))
    }
}
