package com.kylinos.ai.capability.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The log and the connections, without their window. */
class StreamTest {
    private val names = AgentAccess(true, emptyList(), emptyList(), emptyList(), false, mapOf("agent:1" to "写作助手"), serviceRevision = "r")
    private val services = mapOf("example.brief" to listOf("brief"))

    /** A Runtime that keeps the latest [kept] entries and answers with two at a time. */
    private class Runtime(val id: String, val kept: Int = 100) {
        val entries = mutableListOf<String>()
        var reads = 0

        fun log(kind: String, fields: String = "") {
            entries += """{"sequence":${entries.size + 1},"time":"2026-01-01T00:00:01Z","kind":"$kind","fields":{$fields}}"""
        }

        fun read(after: Long): String {
            reads++
            val new = entries.withIndex().toList().takeLast(kept).filter { it.index + 1 > after }.map { it.value }
            return """{"instanceId":"$id","more":${new.size > 2},"entries":[${new.take(2).joinToString()}]}"""
        }
    }

    private fun LogBuffer.follow(runtime: Runtime) = add(readLog(position, runtime::read))
    private fun LogBuffer.kinds() = entries.map { it.kind }

    @Test
    fun everyEntryIsReadOnce() {
        val runtime = Runtime("a")
        val buffer = LogBuffer()
        for (kind in listOf("1", "2", "3", "4", "5")) runtime.log(kind)
        buffer.follow(runtime)
        assertEquals("in pieces", 3, runtime.reads)
        assertEquals(listOf("1", "2", "3", "4", "5"), buffer.kinds())
        runtime.log("6")
        buffer.follow(runtime)
        buffer.follow(runtime)
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), buffer.kinds())

        buffer.clear()
        runtime.log("7")
        buffer.follow(runtime)
        assertEquals("what was cleared does not come back", listOf("7"), buffer.kinds())
    }

    @Test
    fun aRuntimeThatStartsAgainIsReadFromItsBeginning() {
        val buffer = LogBuffer()
        buffer.follow(Runtime("a").apply { log("1"); log("2") })
        // As many entries as before, so that the sequence alone would not tell.
        buffer.follow(Runtime("b").apply { log("3"); log("4") })
        assertEquals("the end of the old one is kept", listOf("1", "2", "3", "4"), buffer.kinds())
        assertEquals(4, buffer.entries.map { it.id }.toSet().size)
    }

    @Test
    fun aGapIsMentioned() {
        val runtime = Runtime("a", kept = 2)
        val buffer = LogBuffer()
        repeat(4) { runtime.log("old") }
        buffer.follow(runtime)
        assertEquals("what was there before is no gap", listOf("old", "old"), buffer.kinds())
        repeat(5) { runtime.log("new") }
        buffer.follow(runtime)
        assertEquals(listOf("old", "old", LogBuffer.MISSED, "new", "new"), buffer.kinds())
        assertTrue("3 条" in logItem(buffer.entries[2], Naming()).body)
    }

    @Test
    fun anOldRuntimeHasNoLog() {
        val buffer = LogBuffer()
        assertNull(readLog(LogPosition()) { null })
        buffer.add(null)
        assertTrue(!buffer.supported)
        buffer.follow(Runtime("a"))
        assertTrue(buffer.supported && buffer.entries.isEmpty())
    }

    @Test
    fun malformedLogRepliesAreNotEmptyLogs() {
        for (text in listOf("broken", "[]", "{}", """{"instanceId":"a","entries":{}}""")) {
            assertNull(readLog(LogPosition()) { text })
        }
    }

    @Test
    fun callsSayWhoCalledWhatAndHowItWent() {
        val runtime = Runtime("a")
        val app = """"caller":"android:u0:example.brief","package":"example.brief","service":"notes","capability":"add""""
        runtime.log("call_settled", """$app,"status":"ok","elapsed":"12"""")
        runtime.log("call_settled", """$app,"status":"unknown","code":"DEADLINE_EXCEEDED","elapsed":"61000"""")
        runtime.log("call_settled", """"caller":"agent:1","package":"example.plain","service":"notes","capability":"add","status":"error","code":"CANCELLED"""")
        runtime.log("internal_error", """"where":"task","code":"INTERNAL"""")
        runtime.log("something_new", """"service":"notes"""")
        runtime.log("catalog_changed", """"services":"3","added":"1","removed":"0"""")
        val buffer = LogBuffer().apply { follow(runtime) }
        val lines = LogLines()
        val items = lines.of(buffer.entries, Naming(services, names))
        assertEquals("example.brief（提供 brief）  →  notes / add · 成功 · 耗时 12 毫秒", items[0].body)
        assertEquals("example.brief（提供 brief）  →  notes / add · 结果未知 · 耗时 1 分 1 秒 · DEADLINE_EXCEEDED（超时）", items[1].body)
        assertEquals("写作助手  →  notes / add · 失败 · CANCELLED", items[2].body)
        assertEquals(listOf(Level.INFO, Level.WARN, Level.INFO, Level.ERROR, Level.INFO, Level.INFO), items.map { it.level })
        assertEquals("something_new · notes", items[4].body)
        assertEquals("Service 目录已更新 · 共 3 个 · 新增 1", items[5].body)

        assertSame("made once", items[0], lines.of(buffer.entries, Naming(services, names))[0])
        assertEquals("until the names change", "example.brief  →  notes / add · 成功 · 耗时 12 毫秒", lines.of(buffer.entries, Naming())[0].body)
    }

    @Test
    fun theFilterNeedsAllWords() {
        val item = StreamItem("k", "01-01 12:00:00", "警告", "example.brief  →  notes / add · DEADLINE_EXCEEDED", Level.WARN)
        assertTrue(item.matches(wordsOf("")) && item.matches(wordsOf("  notes　deadline ")) && item.matches(wordsOf("12:00 警告")))
        assertTrue(!item.matches(wordsOf("notes export")))
    }

    @Test
    fun connectionsShowTheCallsFirst() {
        val app = """"callerId":"android:u0:example.brief","callerPackage":"example.brief""""
        fun items(elapsed: Int) = connectionItems(parseSnapshot("""{"schemaVersion":1,"instanceId":"i",
            "services":[{"serviceId":"brief","packageName":"example.brief"}],
            "connections":[{$app,"kind":"local","elapsedMillis":5000,"calls":1},{$app,"kind":"local","elapsedMillis":9000,"calls":0},
                {"callerId":"agent:1","callerPackage":"example.plain","kind":"app","elapsedMillis":1000,"calls":0},
                {"callerId":"guest:vm","kind":"guest","elapsedMillis":1000,"calls":0}],
            "calls":[{"invocationId":"inv-3","serviceId":"notes","capabilityId":"add",$app,"phase":"dispatched","elapsedMillis":$elapsed}],
            "callsOmitted":2,"guests":[{"id":"vm","streams":2}]
        }""")!!, names)
        val items = items(3000)
        assertEquals(listOf(
            "3 秒  执行中  example.brief（提供 brief）  →  notes / add",
            "  未列出  另有 2 项调用 超出快照容量",
            "9 秒 · 2 条连接 · 1 项调用进行中  已连接  example.brief（提供 brief）",
            "1 秒  已连接  写作助手",
            "2 路连接  虚拟机  vm",
        ), items.map { it.toString() })
        assertEquals("the same entries a moment later", items.map { it.key }, items(4000).map { it.key })
    }
}
