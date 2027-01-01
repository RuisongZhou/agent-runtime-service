package com.kylinos.ai.capability.service

import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.VersionRange
import java.io.File
import java.time.Duration
import java.time.Instant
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

    private var now = 0L
    private val work = ActiveWork { now }
    private fun pass(time: Duration) { now += time.toNanos() }

    @Test
    fun aJobCountsFromItsReceiptUntilItIsFinished() {
        work.jobAccepted("j1", Duration.ofHours(3))
        pass(Duration.ofHours(2))
        work.jobAccepted("j1", Duration.ofHours(3))
        assertEquals("a repeated request does not start another job", 1, work.count())
        work.jobFinished("j1")
        assertEquals(0, work.count())
        work.jobAccepted("j1", Duration.ofHours(3))
        assertEquals("the receipt of a finished job", 0, work.count())

        work.jobFinished("j2")
        work.jobAccepted("j2", Duration.ofHours(3))
        assertEquals("finished before its receipt was sent", 0, work.count())

        work.jobResumed("j1", Duration.ofHours(1))
        assertEquals("taken up again on purpose", 1, work.count())
    }

    @Test
    fun workThatIsNeverFinishedStopsCounting() {
        work.jobAccepted("j1", Duration.ofHours(1))
        work.jobAccepted("j2", Duration.ofHours(3))
        work.sessionReturned("s1", 0)
        work.sessionReturned("s2", Instant.now().plus(Duration.ofDays(7)).toEpochMilli())
        work.sessionReturned("s3", Instant.now().minusSeconds(1).toEpochMilli())
        assertEquals("s3 has expired", 4, work.count())
        pass(Duration.ofMinutes(30))
        work.sessionReturned("s1", 0)
        pass(Duration.ofMinutes(31))
        assertEquals("the long job and the session that was used again", 2, work.count())
        work.sessionFinished("s1")
        assertEquals(1, work.count())
        pass(Duration.ofHours(2))
        assertEquals(0, work.count())
    }

    @Test
    fun theManifestDeclaresTheInterfaceVersionsOfThisSdk() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        fun declared(name: String) =
            Regex("android:name=\"${Regex.escape(name)}\"\\s+android:value=\"(\\d+)\"").find(manifest)!!.groupValues[1].toInt()
        val declared = VersionRange(declared(ContractNames.META_INTERFACE_MIN), declared(ContractNames.META_INTERFACE_MAX))
        assertEquals("SDK 1.x works with every Runtime since 1.0", 1, declared.min)
        assertEquals(InterfaceVersions.SERVICE.max, declared.max)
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

    @Test
    fun everyFileParameterNeedsItsFileAndEveryFileAParameter() {
        fun json(text: String) = Json.parseToJsonElement(text).jsonObject
        val schema = json(
            """{"properties":{"doc":{"type":"string","x-file":{}},"all":{"type":"array","items":{"type":"string","x-file":{}}},"title":{"type":"string"}}}""",
        )
        fun problem(payload: String, vararg files: String) = CallFiles.problem(schema, json(payload), files.toSet())
        assertNull(problem("""{"title":"a"}"""))
        assertNull(problem("""{"doc":"a","title":"b"}""", "a"))
        assertNull(problem("""{"doc":"a","all":["b","c"]}""", "a", "b", "c"))
        assertEquals("$.doc names a file that was not sent", problem("""{"doc":"a"}"""))
        assertEquals("$.all names a file that was not sent", problem("""{"all":["a","b"]}""", "a"))
        assertEquals("a file was sent that no parameter names", problem("""{"title":"a"}""", "a"))
        assertEquals("a file was sent that no parameter names", CallFiles.problem(json("{}"), json("{}"), setOf("a")))
    }

    @Test
    fun onlyFilesInPublicDirectoriesHaveAPublicPath() {
        val root = "/storage/emulated/0"
        assertEquals("Download/a b/报告.pdf", CallFiles.publicPath("$root/Download/a b/报告.pdf", root))
        for (path in listOf("$root/a.pdf", "$root/Android/data/app/files/a.pdf", "/data/user/0/app/files/a.pdf", "/storage/emulated/01/Download/a.pdf")) {
            assertNull(path, CallFiles.publicPath(path, root))
        }
    }
}
