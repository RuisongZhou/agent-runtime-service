package com.example.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoteStoreTest {
    private val store = NoteStore(RuntimeEnvironment.getApplication(), name = null)

    @Test fun retryWithTheSameKeyDoesNotAddTwice() {
        val first = store.add("agent", "k1", "买牛奶")
        assertEquals(first, store.add("agent", "k1", "买牛奶"))
        assertNull(store.add("agent", "k1", "买面包"))
        assertEquals(1, store.search(null, 20).size)
    }

    @Test fun callersShareNotesButNotKeys() {
        store.add("app", "k1", "买牛奶")
        store.add("agent", "k1", "交 100% 的房租")
        assertEquals(listOf("交 100% 的房租", "买牛奶"), store.search(null, 20).map { it.text })
        assertEquals(listOf("交 100% 的房租"), store.search("%", 20).map { it.text })
        assertEquals(1, store.search(null, 1).size)
    }
}
