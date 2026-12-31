package com.kylinos.ai.capability.client

import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeWithinTest {
    private fun millis(left: Long, wanted: Long? = null) = timeWithin(Duration.ofMillis(left), wanted?.let(Duration::ofMillis)).toMillis()

    @Test
    fun someTimeStaysForTheAnswerToTheParent() {
        assertEquals(6_500, millis(7_000))
        assertEquals(59_500, millis(60_000))
        assertEquals("short calls keep most of their time", 900, millis(1_000))
    }

    @Test
    fun aTimeoutOfItsOwnCanOnlyShortenIt() {
        assertEquals(2_000, millis(7_000, wanted = 2_000))
        assertEquals(6_500, millis(7_000, wanted = 10_000))
    }

    @Test
    fun nothingIsLeftOnceTheParentHasEnded() {
        for (left in listOf(0L, -5L, -60_000L)) assertTrue(millis(left, wanted = 1_000) <= 0)
    }
}
