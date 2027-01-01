package com.kylinos.ai.capability.connection

internal class UidLimit(private val perUid: Int, private val total: Int) {
    private val counts = HashMap<Int, Int>()

    @Synchronized
    fun enter(uid: Int): Boolean {
        val own = counts[uid] ?: 0
        if (own >= perUid || counts.values.sum() >= total) return false
        counts[uid] = own + 1
        return true
    }

    @Synchronized
    fun leave(uid: Int) {
        counts.merge(uid, -1) { count, delta -> (count + delta).takeIf { it > 0 } }
    }
}
