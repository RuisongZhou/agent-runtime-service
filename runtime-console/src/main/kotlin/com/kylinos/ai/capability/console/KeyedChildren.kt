package com.kylinos.ai.capability.console

/**
 * One view per entry of a list that changes while the user looks at it. An entry that stays keeps its
 * view, which is neither taken out nor made again, because either would cost it the focus.
 */
internal class KeyedChildren<T, V>(
    private val key: (T) -> String,
    private val create: (T) -> V,
    private val update: (V, T) -> Unit,
    private val insert: (V, index: Int) -> Unit,
    private val remove: (V) -> Unit,
) {
    private class Child<V>(val key: String, val view: V)

    private val children = mutableListOf<Child<V>>()

    fun show(entries: List<T>) {
        val wanted = LinkedHashMap<String, T>()
        for (entry in entries) {
            val key = key(entry)
            // Entries that cannot be told apart are kept in their order.
            wanted[generateSequence(1) { it + 1 }.map { if (it == 1) key else "$key#$it" }.first { it !in wanted }] = entry
        }
        children.filter { it.key !in wanted }.forEach {
            children.remove(it)
            remove(it.view)
        }
        wanted.entries.forEachIndexed { index, (key, entry) ->
            if (children.getOrNull(index)?.key != key) {
                val moved = children.find { it.key == key }?.also {
                    children.remove(it)
                    remove(it.view)
                }
                val child = moved ?: Child(key, create(entry))
                children.add(index, child)
                insert(child.view, index)
            }
            update(children[index].view, entry)
        }
    }
}
