package com.kylinos.ai.capability.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAccessTest {
    private fun access(requests: String = "", agents: String = "", names: String = "") = parseAccess("""{
        "schemaVersion":3,"serviceRevision":"r","serviceApps":[],"enabled":true,"extra":7,
        "services":[{"id":"memory","name":"记忆","description":"保存和查找","packageName":"example.memory","certificate":"aa"},
            {"id":"screen","name":"屏幕","packageName":"example.screen","certificate":"bb"}],
        "requests":[$requests],"agents":[$agents],"names":{$names}
    }""")!!

    private val request = """{"id":"agent:aa-1111","name":"DSH GO","uid":10127,"code":"012345"}"""
    private val agent = """{"id":"agent:bb-2222","name":"DSH GO","uid":10127,"streams":1,"services":["memory","gone"]}"""

    @Test
    fun trustNeedsSupportAndAnExplicitSelectionAndKeepsTheCertificate() {
        val app = AppChoice("example.agent", 10123, "ab".repeat(32), "Example")
        val decision = Decision(Decision.Kind.TRUST, app.packageName, app = app, revision = "r")
        assertFalse(access().accepts(decision))
        val current = access().copy(supportsTrust = true)
        assertFalse(decision.isReady(current))
        val selected = decision.toggle("memory", true)
        assertTrue(selected.isReady(current))
        assertEquals(selected, OpenDecision.decode(OpenDecision(selected).encode())!!.decision)
        val listed = current.copy(trusted = mapOf("agent:1" to app))
        assertFalse(selected.isReady(listed))
        assertTrue(Decision(Decision.Kind.REMOVE, "agent:1", revision = listed.serviceRevision).isReady(listed))
    }

    @Test
    fun revokedAppsCanOnlyBeRestoredWithTheirRecord() {
        val state = parseAccess("""{
            "schemaVersion":3,"serviceRevision":"r","serviceApps":[],"supportsTrust":true,"enabled":true,"services":[],"requests":[],"names":{},
            "agents":[{"id":"agent:pair","uid":10124,"streams":0,"trusted":false,"name":"other","pairedPackageName":"example.pair","certificate":"ff","services":["memory"]}],
            "revoked":[{"id":"agent:test","uid":10123,"name":"example.app","packageName":"example.app","certificate":"aabb","services":["memory"]}]
        }""")!!
        assertEquals("example.pair", state.paired.getValue("agent:pair").packageName)
        assertFalse("agent:pair" in state.trusted)
        val app = state.trusted.getValue("agent:test")
        assertEquals("AABB", app.fingerprint)
        val restore = Decision(Decision.Kind.RESTORE, "agent:test", app = app, revision = state.serviceRevision)
        assertTrue(restore.isReady(state))
        assertFalse(restore.isReady(state.copy(revoked = emptyList())))
        assertFalse(restore.isReady(access()))
    }

    @Test
    fun anAppThatAsksIsDecidedByItsIdentity() {
        fun state(extra: String = "", trusted: String = "") = parseAccess("""{
            "schemaVersion":3,"serviceRevision":"r","serviceError":null,"enabled":true,"supportsTrust":true,$extra
            "serviceApps":[],"requests":[],"revoked":[],"names":{},"agents":[$trusted],
            "services":[{"id":"memory","name":"记忆","packageName":"example.memory","certificate":"aa"}],
            "appRequests":[{"id":"agent:1","name":"Notes","uid":10123,"trusted":true,"packageName":"example.notes","certificate":"bb"}]
        }""")!!
        val request = state().appRequests.single()
        assertEquals(AppChoice("example.notes", 10123, "bb", "Notes"), request.app)
        val decision = Decision(Decision.Kind.TRUST, request.app.packageName, app = request.app, revision = "r")
        assertEquals("agent:1", state().appRequest(decision)!!.id)
        assertFalse("nothing is selected at first", decision.isReady(state()))
        assertTrue(decision.toggle("memory", true).isReady(state()))
        assertNull(state().appRequest(decision.copy(app = request.app.copy(certificate = "cc"))))
        assertTrue(state().supportsPicker)
        assertFalse(state(""""supportsPicker":false,""").supportsPicker)

        val listed = state(trusted = """{"id":"agent:2","name":"example.notes","uid":10123,"streams":0,"trusted":true,"packageName":"example.notes","certificate":"cc","services":["memory"]}""")
        assertTrue(listed.isReplacement(request))
        assertFalse(state().isReplacement(request))
        assertFalse(decision.toggle("memory", true).isReady(listed))
        assertTrue(access().appRequests.isEmpty())
    }

    @Test
    fun readsRequestsAndAgentsAndRejectsWhatItDoesNotUnderstand() {
        val state = access(request, agent, """"agent:aa-1111":"DSH GO"""")
        assertEquals(AgentRequest("agent:aa-1111", 10127, "012345"), state.requests.single())
        assertEquals(listOf("记忆", "gone（暂不可用）"), state.agents.single().services.map(state::serviceName))
        assertEquals("012 345", readableCode(state.requests.single().code))
        for (text in listOf(null, "", "{}", """{"schemaVersion":3}""", """{"schemaVersion":3,"services":[]}""")) assertNull(parseAccess(text))
    }

    @Test
    fun agentsWithTheSameNameStayDistinguishable() {
        val names = access(names = """"agent:aa-1111":"DSH GO","agent:bb-2222":"DSH GO","agent:cc-3333":"Other","agent:dd-4444":"","agent:ee-5555":" """")
        assertEquals("DSH GO（1111）", names.label("agent:aa-1111"))
        assertEquals("DSH GO（2222）", names.label("agent:bb-2222"))
        assertEquals("Other", names.label("agent:cc-3333"))
        assertEquals("未命名智能体（4444）", names.label("agent:dd-4444"))
        assertNotEquals(names.label("agent:dd-4444"), names.label("agent:ee-5555"))
        assertEquals("未命名智能体（9999）", names.label("agent:zz-9999"))
    }

    @Test
    fun theSuffixGrowsUntilItTellsAgentsWithTheSameNameApart() {
        val names = access(names = """"agent:1-aaaa1111":"X","agent:2-bbbb1111":"X","agent:3-cccc2222":"X","agent:4-bbbb1111":"X","agent:1111":"X"""")
        assertEquals("X（aaaa1111）", names.label("agent:1-aaaa1111"))
        assertEquals("X（2-bbbb1111）", names.label("agent:2-bbbb1111"))
        assertEquals("X（4-bbbb1111）", names.label("agent:4-bbbb1111"))
        assertEquals("X（2222）", names.label("agent:3-cccc2222"))
        assertEquals("the whole ID", "X（1111）", names.label("agent:1111"))
        val ids = listOf("agent:1-aaaa1111", "agent:2-bbbb1111", "agent:3-cccc2222", "agent:4-bbbb1111", "agent:1111")
        assertEquals(5, ids.map(names::label).toSet().size)
    }

    @Test
    fun revokedAgentsKeepTheirNamesAndServicesButCannotBeEdited() {
        assertTrue(access().revoked.isEmpty())
        val state = parseAccess("""{
            "schemaVersion":3,"serviceRevision":"r","serviceApps":[],"enabled":true,"services":[],"requests":[],"agents":[],"names":{"agent:abc":"Test"},
            "revoked":[{"id":"agent:abc","uid":42,"services":["memory","gone"]}]
        }""")!!
        assertEquals(RevokedAgent("agent:abc", 42, listOf("memory", "gone")), state.revoked.single())
        assertEquals("Test", state.label("agent:abc"))
        assertFalse(state.accepts(Decision(Decision.Kind.CHANGE, "agent:abc", revision = state.serviceRevision)))
    }

    @Test
    fun aMissingStorageStatusDoesNotMeanTheRevocationWasSaved() {
        assertNull(access().unsaved)
        fun reported(value: Boolean) = parseAccess("""{
            "schemaVersion":3,"serviceRevision":"r","serviceApps":[],"enabled":true,"unsaved":$value,"services":[],"requests":[],"agents":[],"names":{}
        }""")!!.unsaved
        assertEquals(true, reported(true))
        assertEquals(false, reported(false))
    }

    @Test
    fun agentsAreShownByNameAndNeverAsVirtualMachines() {
        val state = access(names = """"agent:aa-1111":"DSH GO"""")
        val snapshot = parseSnapshot("""{"schemaVersion":1,"instanceId":"i",
            "calls":[{"serviceId":"memory","capabilityId":"add","callerId":"agent:aa-1111","phase":"dispatched"},
                {"serviceId":"memory","capabilityId":"add","callerId":"guest:vm-1","phase":"dispatched"}]
        }""")!!
        val calls = connectionItems(snapshot, state)
        assertTrue(calls[0].body.startsWith("DSH GO"))
        assertTrue(calls[1].body.startsWith("guest:vm-1"))
        val log = LogBuffer().apply {
            add(listOf(parseLog("""{"instanceId":"i","more":false,"entries":[
                {"sequence":1,"kind":"agent_requested","fields":{"caller":"agent:aa-1111"}},{"sequence":2,"kind":"agent_revoked","fields":{"caller":"agent:aa-1111"}},
                {"sequence":3,"kind":"guest_refused","fields":{"reason":"too many sessions"}}]}""")!!))
        }
        val events = LogLines().of(log.entries, Naming(snapshot, state)).map { it.body }
        assertEquals(listOf("智能体申请接入 · DSH GO", "已撤销智能体接入 · DSH GO", "虚拟机连接被拒绝 · too many sessions"), events)
        assertEquals("智能体（1111）", callerLabel("agent:aa-1111", null))
    }

    @Test
    fun nothingIsSelectedAtFirstAndAtLeastOneServiceIsNeeded() {
        val state = access(request, agent)
        var decision = Decision(Decision.Kind.ALLOW, "agent:aa-1111", "012345", revision = state.serviceRevision)
        assertFalse(decision.isReady(state))
        decision = decision.toggle("memory", true)
        assertTrue(decision.isReady(state))
        assertFalse("not while the Runtime is away", decision.isReady(null))
        assertFalse(decision.toggle("memory", false).isReady(state))
        assertTrue(Decision(Decision.Kind.REVOKE, "agent:bb-2222", revision = state.serviceRevision).isReady(state))
        assertFalse(Decision(Decision.Kind.CHANGE, "agent:bb-2222", revision = state.serviceRevision).isReady(state))
    }

    @Test
    fun anOpenDialogDoesNotMoveOnToAnotherRequest() {
        val open = Decision(Decision.Kind.ALLOW, "agent:aa-1111", "012345", setOf("memory"), revision = "r")
        assertTrue(open.isReady(access(request)))
        assertFalse("expired", open.isReady(access()))
        assertFalse("another code", open.isReady(access(request.replace("012345", "999999"))))
        assertFalse("another request", open.isReady(access(request.replace("1111", "7777"))))
        assertFalse("already allowed", open.isReady(access(agents = agent.replace("bb-2222", "aa-1111"))))
        assertEquals(open, decodeDecision(open.encode()))
        assertNull(decodeDecision("{}"))
    }

    @Test
    fun theCopiedDiagnosticsKnowNothingAboutPairing() {
        val snapshot = parseSnapshot("""{"schemaVersion":1,"instanceId":"i","events":[{"kind":"agent_requested","fields":{"caller":"agent:aa-1111"}}]}""")
        val text = diagnosticText(ConsoleState(Availability.RUNNING, "0.3.0 (6)", snapshot), "0.2.0 (4)")
        assertTrue(text.startsWith("Runtime 管理 0.2.0 (4)"))
        assertTrue(text.contains("agent:aa-1111"))
        assertFalse(text.contains("012345") || text.contains("DSH GO"))
    }
}
