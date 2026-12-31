package com.kylinos.ai.capability

import com.kylinos.ai.capability.catalog.Approval
import com.kylinos.ai.capability.catalog.ServiceRecords
import com.kylinos.ai.capability.contract.HoldState
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.resource.FileHoldStore
import java.io.Closeable
import java.io.File
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * An update of the Runtime must not cost the user a decision. src/test/resources/stored has one directory per release
 * that changed a record, written in the format of that release. Add directories, never edit a released one.
 */
class StoredRecordsTest {
    @get:Rule val folder = TemporaryFolder()
    private val telemetry = Telemetry { _, _ -> }

    private fun forEachRelease(check: (File) -> Unit) {
        val releases = File("src/test/resources/stored").listFiles()!!.sorted()
        assertEquals("1.0", releases.first().name)
        for (release in releases) check(folder.newFolder(release.name).also { release.copyRecursively(it, overwrite = true) })
    }

    private fun app(name: String) = AppIdentity("pkg.$name", sha256("certificate:$name"))

    @Test
    fun agentsKeepWhatTheUserDecided() = forEachRelease { stored ->
        val apps = mapOf(10_002 to app("agent"), 10_003 to app("app"))
        fun open() = Pairings(File(stored, "agents.json"), telemetry, resolve = apps::get, serviceFile = File(stored, "services.json"))
        fun Pairings.check() {
            fun ask(uid: Int, secret: Int) = present(uid, secret(secret), "x", renew = false, stream = Closeable {}).status
            assertEquals(Pairings.Status.ALLOWED, ask(10_001, 1))
            assertEquals(Pairings.Status.ALLOWED, ask(10_002, 2))
            assertEquals(Pairings.Status.ALLOWED, presentApp(10_003, renew = false, stream = Closeable {}).status)
            assertEquals(Pairings.Status.REVOKED, ask(10_004, 4))
            assertEquals(Pairings.Status.DENIED, ask(10_005, 5))
            val services = agents().associate { agent ->
                agent.id().last() to agent.getValue("services").jsonArray.map { it.jsonPrimitive.content }.toSet()
            }
            assertEquals(mapOf('1' to setOf("memory", "phone"), '2' to setOf("memory"), '3' to setOf("phone")), services)
        }
        open().apply {
            check()
            // Written again in the current format.
            assertEquals(Pairings.Outcome.DONE, forgetRevoked("agent:00000000-0000-4000-8000-000000000004"))
        }
        assertEquals(3, open().agents().size)
    }

    @Test
    fun servicesKeepWhatTheUserDecided() = forEachRelease { stored ->
        val records = ServiceRecords(File(stored, "services.json"), previouslySaved = true, telemetry)
        assertFalse(records.damaged)
        assertEquals(
            mapOf(
                app("memory") to (Approval.AUTO to "memory"), app("notes") to (Approval.ALLOWED to "com.example.notes"),
                app("radio") to (Approval.DISABLED to "com.example.radio"), app("clock") to (Approval.REPLACED to "com.example.clock"),
            ),
            records.records.values.associate { it.owner to (it.approval to it.ids.single()) },
        )
    }

    @Test
    fun aHeldResourceStaysHeld() = forEachRelease { stored ->
        val initial = FileHoldStore(File(stored, "holds.json"), "boot-1").initial
        assertFalse(initial.lost)
        val hold = initial.holds.single()
        assertEquals(listOf("hold-1", "phone", HoldState.ACTIVE), listOf(hold.holdId, hold.serviceId, hold.state))
        assertEquals("session-1", hold.holder.sessionId)
    }
}
