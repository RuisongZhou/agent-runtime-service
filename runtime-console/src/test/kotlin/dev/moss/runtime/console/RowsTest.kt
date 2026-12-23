package dev.moss.runtime.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RowsTest {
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
