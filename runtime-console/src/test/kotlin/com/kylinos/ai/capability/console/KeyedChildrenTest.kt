package com.kylinos.ai.capability.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class KeyedChildrenTest {
    private class View(var text: String)

    private val shown = mutableListOf<View>()
    private val log = mutableListOf<String>()
    private val children = KeyedChildren<Pair<String, String>, View>(
        key = { it.first },
        create = { View("").also { log += "create" } },
        update = { view, entry -> view.text = entry.second },
        insert = { view, index -> shown.add(index, view); log += "insert $index" },
        remove = { view -> shown.remove(view); log += "remove ${view.text}" },
    )

    private fun show(vararg entries: Pair<String, String>): List<String> {
        log.clear()
        children.show(entries.asList())
        assertEquals(entries.map { it.second }, shown.map { it.text })
        return log.toList()
    }

    @Test
    fun whatStaysIsNotTouchedWhateverHappensAroundIt() {
        show("b" to "B", "d" to "D")
        val (b, d) = shown.toList()
        assertEquals("only the text", emptyList<String>(), show("b" to "B2", "d" to "D"))
        assertEquals("before, between and after", listOf("create", "insert 0", "create", "insert 2", "create", "insert 4"),
            show("a" to "A", "b" to "B2", "c" to "C", "d" to "D", "e" to "E"))
        assertEquals(listOf("remove A", "remove C", "remove E"), show("b" to "B", "d" to "D2"))
        assertSame(b, shown[0])
        assertSame(d, shown[1])
    }

    @Test
    fun entriesThatSwapTheirPlacesKeepTheirViews() {
        show("a" to "A", "b" to "B", "c" to "C")
        val (a, b, c) = shown.toList()
        show("c" to "C", "a" to "A", "b" to "B")
        assertEquals(listOf(c, a, b), shown)
        assertEquals(listOf("remove A", "remove B", "remove C"), show().sorted())
    }

    @Test
    fun entriesWithTheSameKeyAreAllShown() {
        show("a" to "1", "a" to "2", "b" to "3", "a" to "4")
        val before = shown.toList()
        assertEquals(listOf("remove 4"), show("a" to "1", "a" to "2", "b" to "3"))
        assertEquals(before.take(3), shown)
    }
}
