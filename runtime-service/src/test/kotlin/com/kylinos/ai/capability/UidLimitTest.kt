package com.kylinos.ai.capability

import com.kylinos.ai.capability.connection.UidLimit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UidLimitTest {
    @Test
    fun aDepartureMakesRoomForTheSameUidOrAnotherWithoutAffectingOtherEntrances() {
        val limit = UidLimit(perUid = 2, total = 3)
        val other = UidLimit(perUid = 1, total = 1)
        repeat(2) {
            assertTrue(limit.enter(1))
            assertTrue(limit.enter(1))
            assertFalse(limit.enter(1))
            assertTrue(limit.enter(2))
            assertFalse(limit.enter(3))
            assertTrue(other.enter(1))
            limit.leave(1)
            assertFalse(other.enter(1))
            assertTrue(limit.enter(3))
            limit.leave(1)
            limit.leave(2)
            limit.leave(3)
            other.leave(1)
        }
    }
}
