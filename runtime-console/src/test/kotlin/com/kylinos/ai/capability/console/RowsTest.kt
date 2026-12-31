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
        fun rows(binding: String, elapsed: Int) = parseSnapshot("""{
            "schemaVersion":1,"instanceId":"i",
            "services":[{"serviceId":"a","binding":"$binding"},{"serviceId":"b","binding":"bound"}],
            "issues":[{"packageName":"p","code":"UNTRUSTED"},{"packageName":"q","code":"UNTRUSTED"}],
            "systemUi":{"recovering":${elapsed == 0}},
            "guests":[{"id":"vm","streams":$elapsed}]
        }""")!!.let { listOf(catalogRows(it), overviewRows(it, null, emptyList())) }
        val before = rows("unbound", 0)
        val after = rows("bound", 5000)
        for (list in 0..1) {
            assertNotEquals(before[list], after[list])
            assertEquals(before[list].map { it.key }, after[list].map { it.key })
        }
        for (list in before + after) assertEquals(list.size, list.map { it.key }.toSet().size)
    }

    private val watched = """
        "services":[
            {"serviceId":"brief","packageName":"example.brief","binding":"bound","lastUsedAt":"2026-01-01T00:00:00Z","process":"running",
             "activeWork":2,"activeWorkCheckedAt":"2026-01-01T00:05:00Z","activeWorkMillis":WORK},
            {"serviceId":"notes","packageName":"example.notes","binding":"unbound","lastUsedAt":"2026-01-01T00:00:00Z","process":"ended","processEnds":ENDS},
            {"serviceId":"new","packageName":"example.new","binding":"unbound"}
        ]"""

    private fun watched(work: Long, ends: Int) =
        parseSnapshot("""{"schemaVersion":1,"instanceId":"i",${watched.replace("WORK", "$work").replace("ENDS", "$ends")}}""")!!

    @Test
    fun aServiceShowsItsWorkAndItsProcess() {
        val (brief, notes, new) = catalogRows(watched(work = 600_000, ends = 1))
        assertTrue(brief.detail, "2 项，至少持续了 10 分 0 秒（" in brief.detail && "漏报" !in brief.detail && !brief.warning)
        assertTrue("connected, so this goes without saying", "进程" !in brief.detail)
        val first = catalogRows(watched(work = 0, ends = 1)).first()
        assertTrue(first.detail, "未做完的工作  2 项（" in first.detail)
        assertTrue(notes.detail, "已断开，按需连接" in notes.detail && "进程已退出" in notes.detail && "退出 1 次" in notes.detail && !notes.warning)
        assertTrue(new.detail, "已发现，按需连接" in new.detail && "最近使用" !in new.detail && "进程" !in new.detail)
    }

    @Test
    fun longWorkAndRepeatedCrashesStandOut() {
        val (brief, notes, new) = catalogRows(watched(work = 30 * 60_000, ends = 3))
        assertTrue(brief.detail, "漏报" in brief.detail && brief.warning)
        assertTrue(notes.detail, "反复崩溃" in notes.detail && notes.warning)
        assertTrue(!new.warning)
    }

    @Test
    fun theOverviewLeadsToThePagesWithTheDetails() {
        val status = parseSnapshot("""{"schemaVersion":1,"instanceId":"i",${watched.replace("WORK", "0").replace("ENDS", "0")},
            "issues":[{"packageName":"p","code":"UNTRUSTED"}],"systemUi":{},
            "calls":[{"invocationId":"inv-1"}],"callsOmitted":2,"connections":[{"callerId":"a"},{"callerId":"a"},{"callerId":"b"}]}""")!!
        fun rows(vararg log: StreamItem) = overviewRows(status, null, log.asList()).associateBy { it.key }
        val item = StreamItem("log:1", "12:00", "信息", "正常")
        val calm = rows(item)
        assertEquals("3 个可用 · 1 个已连接 · 1 个未接入", calm.getValue(Page.SERVICES.name).detail)
        assertEquals("3 项进行中 · 2 个调用方已连接", calm.getValue(Page.CONNECTIONS.name).detail)
        assertTrue(Page.LOG.name !in calm)
        val problem = rows(item, item.copy(body = "先", level = Level.WARN), item.copy(body = "后", level = Level.ERROR), item).getValue(Page.LOG.name)
        assertTrue(problem.warning && "2 条" in problem.title && "后" in problem.detail)
    }

    @Test
    fun neverDescribesUnconfirmedHoldsAsIdle() {
        val status = parseSnapshot("""{
            "schemaVersion":1,"instanceId":"example",
            "systemUi":{"holds":[{"confirmed":false,"serviceId":"app"}]},
            "servicesOmitted":2
        }""")!!
        val rows = overviewRows(status, null, emptyList())
        assertTrue(rows.any { it.title.contains("待核对") && it.detail == "app" } && rows.none { "空闲" in it.title })
        assertTrue(catalogRows(status).single().warning)
        assertEquals("25 小时 1 分 1 秒", duration(90_061_000))
    }
}
