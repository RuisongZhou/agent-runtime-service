package com.kylinos.ai.capability.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenDecisionTest {
    private val memory = ServiceChoice("memory", "记忆", null, "example.memory", "aa")
    private val screen = ServiceChoice("screen", "屏幕", null, "example.screen", "bb")
    private val nobody = AgentAccess(true, listOf(memory), emptyList(), emptyList(), false, emptyMap(), serviceRevision = "r")
    private val waiting = nobody.copy(services = listOf(screen, memory), requests = listOf(AgentRequest("agent:a", 1, "012345")))
    private val allowed = nobody.copy(agents = listOf(AllowedAgent("agent:a", 1, 1, listOf("memory", "gone"))))

    private fun OpenDecision.follow(access: AgentAccess?) = follow(access, (access ?: waiting).offered(decision))
    private fun allow() = OpenDecision(Decision(Decision.Kind.ALLOW, "agent:a", "012345", revision = waiting.serviceRevision)).apply { select("memory", true) }
    private fun revoke() = OpenDecision(Decision(Decision.Kind.REVOKE, "agent:a", revision = allowed.serviceRevision))

    @Test
    fun nothingCanBeChangedWhileTheAnswerIsUnderWay() {
        val open = allow()
        assertTrue(open.canConfirm(waiting) && open.canDeny(waiting))
        open.send()
        open.select("screen", true)
        open.select("memory", false)
        assertEquals(setOf("memory"), open.decision.selected)
        assertFalse(open.canConfirm(waiting) || open.canDeny(waiting))
        // The request is gone because it was allowed, which is not a problem.
        open.follow(nobody)
        assertNull(open.problem)
        open.answer("done")
        assertTrue(open.done)
        assertNull(open.problem)
    }

    @Test
    fun aFailureCanBeTriedAgainAndIsShownUntilThen() {
        val open = allow()
        open.send()
        open.answer("failed")
        assertTrue(open.problem!!.contains("没有保存成功"))
        open.follow(waiting)
        assertTrue(open.problem!!.contains("没有保存成功"))
        assertTrue(open.canConfirm(waiting))
        open.send()
        open.answer("done")
        assertTrue(open.done)
    }

    @Test
    fun whatIsGoneCannotBeDecidedWithAnOlderState() {
        val change = OpenDecision(Decision(Decision.Kind.CHANGE, "agent:a", selected = setOf("memory"), revision = allowed.serviceRevision))
        for ((open, before) in listOf(allow() to waiting, change to allowed, revoke() to allowed)) {
            open.follow(before)
            assertTrue(open.canConfirm(before))
            open.send()
            open.answer("gone")
            assertFalse("${open.decision.kind}", open.canConfirm(before) || open.canDeny(before))
            open.follow(before)
            assertFalse("${open.decision.kind}", open.canConfirm(before) || open.canDeny(before))
            assertTrue(open.problem!!.contains("已经失效"))
        }
    }

    @Test
    fun aRevocationThatIsNotStoredYetIsFinalAndStaysOnTheScreen() {
        val open = revoke()
        open.send()
        open.answer("failed")
        open.follow(nobody.copy(unsaved = true))
        assertTrue(open.settled && !open.done)
        assertTrue(open.problem!!.contains("还没有写入存储"))
        assertFalse(open.canConfirm(nobody))
    }

    @Test
    fun whatBecameOfAnUnsavedRevocationIsTold() {
        fun failed() = revoke().apply { send(); answer("failed") }
        val stored = failed()
        stored.follow(nobody.copy(unsaved = true))
        assertTrue(stored.problem!!.contains("还没有写入存储"))
        stored.follow(nobody.copy(unsaved = null))
        assertTrue("missing status cannot confirm storage", stored.problem!!.contains("还没有写入存储"))
        stored.follow(nobody)
        assertTrue(stored.settled && stored.problem!!.contains("已经保存"))

        // The page is drawn again with what it knew before the answer.
        val undone = revoke().apply { follow(allowed); send(); follow(allowed); answer("failed"); follow(allowed) }
        assertTrue(undone.settled && undone.problem!!.contains("还没有写入存储"))
        undone.follow(nobody.copy(unsaved = true))
        val restarted = allowed.copy()
        undone.follow(restarted)
        assertFalse(undone.settled)
        assertTrue(undone.problem!!.contains("没有保留"))
        assertTrue("the user can revoke again", undone.canConfirm(restarted))
        undone.send()
        undone.answer("failed")
        assertTrue(undone.settled && undone.problem!!.contains("还没有写入存储"))
    }

    @Test
    fun anAnswerReachesTheWindowThatIsThereByThen() {
        val open = revoke()
        var first = 0
        var second = 0
        open.changed = { first++ }
        open.send()
        open.changed = {}
        open.changed = { second++ }
        open.answer("failed")
        assertEquals(0 to 1, first to second)
    }

    @Test
    fun theOutcomeSurvivesTheEndOfTheProcess() {
        fun OpenDecision.restored() = OpenDecision.decode(encode())!!
        val untouched = allow().restored()
        assertEquals(allow().decision, untouched.decision)
        assertNull(untouched.problem)
        val sent = allow().apply { send() }.restored()
        assertFalse(sent.sending)
        assertTrue("nobody heard the answer", sent.problem!!.contains("核对当前状态"))
        val failed = revoke().apply { send(); answer("failed") }.restored()
        assertTrue(failed.settled && failed.problem!!.contains("还没有写入存储"))
        for (text in listOf("", "{}", """{"decision":"{}"}""")) assertNull(OpenDecision.decode(text))
    }

    @Test
    fun theSelectionFollowsWhatIsOffered() {
        val open = allow().apply { select("screen", true) }
        assertEquals(listOf("memory", "screen"), waiting.offered(open.decision).map { it.id })
        open.follow(null)
        assertEquals(setOf("memory", "screen"), open.decision.selected)
        open.follow(waiting.copy(services = listOf(memory)))
        assertEquals("not selected without being seen", setOf("memory"), open.decision.selected)
        open.follow(waiting)
        assertEquals("nor by coming back", setOf("memory"), open.decision.selected)
        open.follow(nobody)
        assertTrue(open.problem!!.contains("已经失效"))

        val change = OpenDecision(Decision(Decision.Kind.CHANGE, "agent:a", selected = setOf("memory", "gone"), revision = allowed.serviceRevision))
        change.follow(allowed)
        assertEquals("what the agent has stays while it is not installed", setOf("memory", "gone"), change.decision.selected)
        assertEquals(listOf("gone" to "gone（暂不可用）", "memory" to "记忆"), allowed.offered(change.decision).map { it.id to it.name })
    }
}
