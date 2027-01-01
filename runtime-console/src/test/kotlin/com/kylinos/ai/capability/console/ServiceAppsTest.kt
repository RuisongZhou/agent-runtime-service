package com.kylinos.ai.capability.console

import com.kylinos.ai.capability.api.IAgentAccess
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceAppsTest {
    private val snapshot = """{
        "schemaVersion":3,"serviceRevision":"first","serviceError":null,"enabled":true,"supportsTrust":true,
        "services":[{"id":"notes","name":"笔记","packageName":"example.notes","certificate":"bb"}],
        "serviceApps":[{"packageName":"example.scan","uid":10001,"certificate":"aabb","name":"扫描助手",
            "state":"pending","automatic":false,"services":[
                {"id":"example.ocr","name":"文字识别","description":"提取文字","capabilities":["识别","翻译"],"occupied":false},
                {"id":"notes","name":"导出","capabilities":["导出笔记"],"occupied":true}
            ]}],
        "requests":[{"id":"agent:r","code":"123456","uid":10002}],
        "agents":[{"id":"agent:a","uid":10003,"streams":1,"services":["notes","offline"]}],
        "revoked":[{"id":"agent:b","uid":10004,"services":["notes"]}],
        "names":{"agent:a":"助手","agent:b":"已撤销"}
    }"""
    private val state = parseAccess(snapshot)!!
    private val provider = state.serviceApps.single()
    private val allow = Decision(Decision.Kind.SERVICE_ALLOW, provider.app.packageName, app = provider.app, revision = state.serviceRevision)
    private val change = Decision(Decision.Kind.CHANGE, "agent:a", selected = setOf("notes"), revision = state.serviceRevision)
    private val pair = Decision(Decision.Kind.ALLOW, "agent:r", "123456", setOf("notes"), revision = state.serviceRevision)
    private val trust = Decision(Decision.Kind.TRUST, "example.chat", selected = setOf("notes"),
        app = AppChoice("example.chat", 10005, "cc", "Chat"), revision = state.serviceRevision)

    private fun OpenDecision.refresh(next: AgentAccess) = follow(next, next.offered(decision))

    @Test
    fun theDialogExplainsTheWholePackageAndOnlyRoutesEnabledServicesToAgents() {
        assertNull(state.serviceError)
        assertTrue(provider.row().title.contains("待允许"))
        val message = allow.serviceExplanation(provider)
        for (word in listOf("扫描助手", "example.scan", "AABB", "文字识别", "提取文字", "翻译", "导出笔记", "标识已被占用", "开发者", "所有服务", "发给它的内容", "新增的能力")) {
            assertTrue(word, word in message)
        }
        assertEquals(listOf("notes"), state.offered(pair).map { it.id })
        assertTrue(state.offered(pair).single().detail.contains("example.notes"))
        assertTrue(state.offered(pair).single().detail.contains("BB"))
        assertFalse(pair.copy(selected = setOf("example.ocr")).isReady(state))
        assertEquals(listOf("notes", "offline"), state.offered(change).map { it.id })
        assertTrue(change.toggle("offline", true).isReady(state))
        assertTrue("暂不可用" in state.serviceName("offline"))
    }

    @Test
    fun serviceApprovalDoesNotRequireAGatewayOrAnyAgent() {
        val release = parseAccess(snapshot.replace("\"enabled\":true", "\"enabled\":false").replace("\"supportsTrust\":true", "\"supportsTrust\":false"))!!
        assertFalse(release.enabled)
        assertTrue(allow.isReady(release))
        assertFalse(change.isReady(release))
        assertTrue(release.offered(allow).isEmpty())
        assertFalse(allow.toggle("agent:a", true).isReady(release))
        assertTrue(allow.selected.isEmpty())
        assertEquals(listOf("agent:a"), state.offered(allow).map { it.id })
        val open = OpenDecision(allow)
        open.select("agent:a", true)
        assertTrue(open.canConfirm(state))
        open.refresh(state.copy(agents = emptyList()))
        assertTrue(open.decision.selected.isEmpty())
        assertTrue(open.canConfirm(state))
    }

    @Test
    fun aBlockedProviderCannotOfferAgentsAndItsNameCannotRewriteTheDialog() {
        val blocked = parseAccess(snapshot.replace("\"occupied\":false", "\"occupied\":true")
            .replace("扫描助手", "扫描\\n助手\\u202e").replace("文字识别", "   "))!!
        assertEquals("扫描助手", blocked.serviceApps.single().app.label)
        assertTrue(blocked.offered(allow).isEmpty())
        assertFalse(allow.toggle("agent:a", true).isReady(blocked))
        assertTrue("标识已被占用" in blocked.serviceApps.single().row().detail)
        val issue = parseSnapshot("""{"schemaVersion":1,"instanceId":"demo","issues":[
            {"packageName":"example.scan","code":"DUPLICATE_SERVICE_ID","reason":"the Service ID is occupied"}
        ]}""")!!
        assertEquals("标识已被占用", catalogRows(issue).single().detail)
    }

    @Test
    fun onlyTheCurrentNumericSchemaCanSupplyAccessEvenWithAllTheFields() {
        val open = OpenDecision(pair)
        assertTrue(open.canConfirm(state) && open.canDeny(state))
        val versions = listOf("1", "2", "4", "4294967299", "\"3\"", "3.5", "null", "true", "[]", "{}")
        val missing = snapshot.replace("\"schemaVersion\":3,", "")
        for (text in versions.map { snapshot.replace("\"schemaVersion\":3", "\"schemaVersion\":$it") } + missing) {
            val invalid = parseAccess(text)
            assertNull(text, invalid)
            assertFalse(allow.isReady(invalid) || change.isReady(invalid))
            assertFalse(open.canConfirm(invalid) || open.canDeny(invalid))
        }
    }

    @Test
    fun malformedSnapshotsCannotSupplyAnEditableRevision() {
        assertFalse(change.copy(revision = null).isReady(state))
        for (bad in listOf(
            snapshot.replace("\"first\"", "null"), snapshot.replace("\"bb\"", "null"),
            snapshot.replace("first", " "), snapshot.replace("serviceApps", "unknown"), snapshot.replace("pending", "unknown"),
            snapshot.replace("aabb", ""), snapshot.replace("example.notes", ""), snapshot.replace("10001", "-1"),
        )) assertNull(parseAccess(bad))
    }

    @Test
    fun aNewRevisionNeverInheritsSelectionsEvenAfterRotationOrAnotherRefresh() {
        for (decision in listOf(allow.toggle("agent:a", true), pair, change, trust)) {
            val original = OpenDecision(decision)
            original.refresh(state)
            assertTrue(original.canConfirm(state))
            val rotated = OpenDecision.decode(original.encode())!!
            assertEquals(decision, rotated.decision)
            assertFalse(rotated.canConfirm(null))
            val updated = state.copy(serviceRevision = "next")
            assertFalse(rotated.canConfirm(updated))
            rotated.refresh(updated)
            assertEquals("first", rotated.decision.revision)
            assertTrue(rotated.problem!!.contains("变化"))
            rotated.refresh(state)
            assertFalse(rotated.canConfirm(state) || rotated.canDeny(state))
            assertFalse(OpenDecision.decode(rotated.encode())!!.canConfirm(state))
        }
    }

    @Test
    fun aDifferentUidCertificatePackageOrStateInvalidatesConfirmationEvenWithoutARevisionChange() {
        for (replacement in listOf(
            provider.copy(app = provider.app.copy(uid = 10009)), provider.copy(app = provider.app.copy(certificate = "cc")),
            provider.copy(app = provider.app.copy(packageName = "other.app")), provider.copy(state = ServiceApp.State.ENABLED),
        )) {
            val open = OpenDecision(allow)
            open.refresh(state.copy(serviceApps = listOf(replacement)))
            assertFalse(open.canConfirm(state))
            assertTrue(open.problem!!.contains("身份"))
        }
        assertFalse(allow.isReady(state.copy(serviceApps = emptyList())))
    }

    @Test
    fun theActionsMatchTheRecordAndDifferentActionsDoNotReuseButtons() {
        val active = provider.copy(state = ServiceApp.State.ENABLED, automatic = true)
        val disabled = active.copy(state = ServiceApp.State.DISABLED)
        val absent = parseAccess(snapshot.replace("pending", "missing").replace("10001", "-1"))!!.serviceApps.single()
        assertEquals(listOf("allow"), provider.actions.map { it.serviceAction })
        assertEquals(listOf("disable", "remove"), active.actions.map { it.serviceAction })
        assertEquals(listOf("enable", "remove"), disabled.actions.map { it.serviceAction })
        assertEquals(listOf("remove"), absent.actions.map { it.serviceAction })
        assertTrue("自动启用" in active.row().title)
        assertNotEquals(active.row().key, disabled.row().key)
        assertTrue("AABB" in absent.row().detail)
        assertTrue("已经发出" in allow.copy(kind = Decision.Kind.SERVICE_DISABLE).serviceExplanation(active))
        assertTrue("重新勾选" in allow.copy(kind = Decision.Kind.SERVICE_REMOVE).serviceExplanation(absent))
    }

    @Test
    fun aPartialResultIsVisibleAfterRefreshAndCannotBeSubmittedAgain() {
        for ((result, message) in listOf("partial" to "应用已允许", "occupied" to "标识已被占用", "failed" to "保存失败", "full" to "已达上限")) {
            val open = OpenDecision(allow.toggle("agent:a", true))
            open.send()
            open.answer(result)
            open.refresh(state.copy(serviceRevision = "next", serviceApps = emptyList()))
            val restored = OpenDecision.decode(open.encode())!!
            assertTrue(message in restored.problem!!)
            assertFalse(restored.canConfirm(state))
        }
        for ((error, message) in listOf("full" to "上限", "failed" to "保存失败", "corrupt" to "重新允许")) {
            val access = parseAccess(snapshot.replace("null", "\"$error\""))!!
            assertTrue(message in serviceWarning(access.serviceError)!!)
        }
    }

    @Test
    fun aRestartCannotMakeAFailedRevocationLookSaved() {
        val open = OpenDecision(Decision(Decision.Kind.REVOKE, "agent:a", revision = state.serviceRevision))
        open.refresh(state)
        open.send()
        open.answer("failed")
        open.refresh(state.copy(serviceRevision = "restarted", unsaved = false))
        assertTrue("没有保留" in open.problem!!)
        assertFalse(open.canConfirm(state.copy(serviceRevision = "restarted")))
    }

    @Test
    fun onlyRevisionAwareCallsCanGrantAccessAndTheyCarryTheOriginalIdentity() {
        val calls = mutableListOf<List<Any?>>()
        val target = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IAgentAccess::class.java)) { _, method, args ->
            calls.add(listOf(method.name) + args.map { if (it is Array<*>) it.toList() else it })
            "done"
        } as IAgentAccess
        assertEquals("gone", change.copy(revision = null).submit(target))
        assertTrue(calls.isEmpty())
        fun check(decision: Decision, vararg expected: Any) {
            assertEquals("done", decodeDecision(decision.encode())!!.submit(target))
            assertEquals(expected.toList(), calls.removeAt(0))
        }
        check(allow.toggle("agent:a", true), "decideService", "first", "allow", "example.scan", 10001, "aabb", listOf("agent:a"))
        check(allow.copy(kind = Decision.Kind.SERVICE_DISABLE), "decideService", "first", "disable", "example.scan", 10001, "aabb", emptyList<String>())
        check(allow.copy(kind = Decision.Kind.SERVICE_ENABLE), "decideService", "first", "enable", "example.scan", 10001, "aabb", emptyList<String>())
        check(allow.copy(kind = Decision.Kind.SERVICE_REMOVE, app = provider.app.copy(uid = -1)),
            "decideService", "first", "remove", "example.scan", -1, "aabb", emptyList<String>())
        check(pair, "editAgent", "first", "allow", "agent:r", "123456", -1, "", listOf("notes"))
        check(change, "editAgent", "first", "change", "agent:a", "", -1, "", listOf("notes"))
        check(trust, "editAgent", "first", "trust", "example.chat", "", 10005, "cc", listOf("notes"))
    }
}
