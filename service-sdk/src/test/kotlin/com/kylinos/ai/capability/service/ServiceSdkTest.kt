package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.HoldState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceSdkTest {
    private val notified = mutableListOf<String>()
    private val table = HoldTable { notified += it }
    private fun lease(id: String = "h1") = table.open(id, "system.ui", "caller", "session")

    @Test
    fun releaseBeforeTheAnswerIsReportedWithItAndAfterwardsByNotification() {
        val early = lease("h1")
        early.release()
        assertEquals(HoldState.RELEASED, early.settle(HoldState.RESERVED))
        assertTrue(notified.isEmpty())

        val later = lease("h2")
        assertEquals("active", table.snapshot().single().holdState)
        assertEquals(HoldState.RESERVED, later.settle(HoldState.RESERVED))
        assertEquals("reserved", table.snapshot().single().holdState)
        later.release()
        later.release()
        assertEquals(listOf("h2"), notified)
        assertEquals(0, table.snapshot().size)
    }

    @Test
    fun releaseWaitsForTheStepUnderWayAndFencesTheOldJobAfterwards() {
        val lease = lease()
        lease.settle(HoldState.ACTIVE)
        val inside = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val job = thread { lease.use { inside.countDown(); finish.await() } }
        inside.await()
        val released = CountDownLatch(1)
        thread { lease.release(); released.countDown() }
        assertFalse("a running step is not cut off silently", released.await(50, TimeUnit.MILLISECONDS))
        finish.countDown()
        assertTrue(released.await(2, TimeUnit.SECONDS))
        job.join()
        assertThrows(HoldReleasedException::class.java) { lease.use { } }
    }

    @Test
    fun aRestoredHoldIsReportedAndAnnounced() {
        val lease = table.restore("h9", "system.ui", "caller", "session")
        assertEquals("active", table.snapshot().single().holdState)
        assertThrows("the Runtime may have given it to someone else", HoldReleasedException::class.java) { lease.use { } }
        lease.release()
        assertEquals(listOf("h9"), notified)
    }

    private fun problem(schema: String, value: String) = JsonSchema(Json.parseToJsonElement(schema).jsonObject).firstProblem(Json.parseToJsonElement(value))

    @Test
    fun schemaProblemsNameTheFieldButNotItsValue() {
        val schema = """{"type":"object","required":["name"],"additionalProperties":false,"properties":{
            "name":{"type":"string","minLength":2,"maxLength":4},"count":{"type":"integer","minimum":1,"maximum":5},
            "kind":{"enum":["a","b"]},"list":{"type":"array","maxItems":2,"items":{"${'$'}ref":"#/${'$'}defs/flag"}},
            "either":{"oneOf":[{"type":"string"},{"type":"null"}]}},"${'$'}defs":{"flag":{"type":"boolean"}}}"""
        listOf("""{"name":"ab"}""", """{"name":"ab","count":5.0,"kind":"a","list":[true],"either":null}""").forEach { assertNull(it, problem(schema, it)) }
        for (value in listOf(
            "[]", "{}", """{"name":"a"}""", """{"name":"abcde"}""", """{"name":1}""", """{"name":"ab","count":0}""", """{"name":"ab","count":1.5}""",
            """{"name":"ab","count":"1"}""", """{"name":"ab","kind":"c"}""", """{"name":"ab","list":[true,1]}""", """{"name":"ab","list":[true,true,true]}""",
            """{"name":"ab","either":1}""", """{"name":"ab","more":1}""",
        )) assertNotNull(value, problem(schema, value))
        assertFalse(problem(schema, """{"name":"secret"}""")!!.contains("secret"))
    }
}
