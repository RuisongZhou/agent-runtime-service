package com.kylinos.ai.capability.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RowsTest {
    @Test
    fun reservedNamesExplainHowToFixTheDeclaration() {
        val status = parseSnapshot("""{"schemaVersion":1,"instanceId":"i","issues":[
            {"packageName":"example.app","serviceId":"books","code":"RESERVED_SERVICE_ID","reason":"Short serviceId"}
        ]}""")!!
        val row = catalogRows(status).single()
        assertTrue(row.warning && "books" in row.title && "example.app" in row.detail)
        assertTrue("可信签名" in row.detail && "域名倒写" in row.detail && "Short serviceId" !in row.detail)
    }

    @Test
    fun acceptsAdditionsAndRejectsUnsupportedResponses() {
        val status = parseSnapshot("""{"schemaVersion":1,"instanceId":"new","extra":42,"catalogReady":true}""")!!
        assertEquals("目录中暂无 Service", catalogRows(status).single().title)
        assertNull(parseSnapshot("""{"schemaVersion":2,"instanceId":"other"}"""))
        assertNull(parseSnapshot("broken"))
        assertNull(parseSnapshot(null))
        assertNull(parseSnapshot("{}"))
    }

    @Test
    fun aRowKeepsItsKeyWhileItsTextChanges() {
        fun rows(binding: String, phase: String, elapsed: Int, time: String) = parseSnapshot("""{
            "schemaVersion":1,"instanceId":"i",
            "services":[{"serviceId":"a","binding":"$binding"},{"serviceId":"b","binding":"bound"}],
            "issues":[{"packageName":"p","code":"UNTRUSTED"},{"packageName":"q","code":"UNTRUSTED"}],
            "calls":[{"invocationId":"inv-1","serviceId":"a","capabilityId":"x","callerId":"agent:1","phase":"$phase","elapsedMillis":$elapsed},
                {"invocationId":"inv-2","serviceId":"a","capabilityId":"x","callerId":"agent:1","phase":"$phase","elapsedMillis":$elapsed}],
            "systemUi":{"recovering":${elapsed == 0}},
            "guests":[{"id":"vm","streams":$elapsed}],
            "events":[{"time":"$time","kind":"disconnected","fields":{"caller":"agent:1"}},{"time":"2026-01-01T00:00:01Z","kind":"disconnected","fields":{"caller":"agent:1"}}]
        }""")!!.let { listOf(catalogRows(it), activityRows(it), eventRows(it)) }
        val before = rows("unbound", "pending", 0, "2026-01-01T00:00:02Z")
        val after = rows("bound", "dispatched", 5000, "2026-01-01T00:00:03Z")
        for (list in 0..1) {
            assertNotEquals(before[list], after[list])
            assertEquals(before[list].map { it.key }, after[list].map { it.key })
        }
        assertEquals("events are not updated, there are new ones", before[2][1].key, after[2][1].key)
        assertNotEquals(before[2][0].key, after[2][0].key)
        for (list in before + after) assertEquals(list.size, list.map { it.key }.toSet().size)
    }

    @Test
    fun neverDescribesUnconfirmedHoldsAsIdle() {
        val status = parseSnapshot("""{
            "schemaVersion":1,"instanceId":"example",
            "systemUi":{"holds":[{"confirmed":false,"serviceId":"app"}]},
            "events":[{"kind":"call_settled","fields":{"code":"DEADLINE_EXCEEDED"}}],
            "servicesOmitted":2
        }""")!!
        assertTrue(activityRows(status).any { it.title.contains("待核对") && it.detail == "app" })
        assertTrue(eventRows(status).single().title.contains("超时"))
        assertTrue(catalogRows(status).single().warning)
        assertEquals("25 小时 1 分 1 秒", duration(90_061_000))
    }
}
