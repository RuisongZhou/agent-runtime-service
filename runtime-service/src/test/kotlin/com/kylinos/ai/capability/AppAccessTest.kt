package com.kylinos.ai.capability

import android.os.Binder
import com.kylinos.ai.capability.android.AppRuntimeBinder
import com.kylinos.ai.capability.api.ConnectResult
import com.kylinos.ai.capability.api.IRuntimeClientCallback
import com.kylinos.ai.capability.api.IRuntimeEventReceiver
import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.EnvelopeCodec
import com.kylinos.ai.capability.contract.ErrorCodes
import com.kylinos.ai.capability.contract.Hello
import com.kylinos.ai.capability.contract.InterfaceVersions
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.contract.toUtf8
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.policy.Pairings.Outcome
import java.io.File
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Apps with another signature, which connect over Binder and need the consent of the user. */
class AppAccessTest {
    @get:Rule val folder = TemporaryFolder()

    private val memory = FakeService("memory", capability("read"))
    private val screen = FakeService("screen", capability("tap"))
    private val installed = setOf("memory", "screen")

    /** What Binder reports outside a transaction in these tests. */
    private val uid = Binder.getCallingUid()
    private val notes = AppIdentity("example.notes", secret(100))
    private var current: AppIdentity? = notes
    private var time = 0L
    private lateinit var pairings: Pairings
    private lateinit var harness: Harness
    private lateinit var entrance: AppRuntimeBinder

    private fun openPairings() = Pairings(
        File(folder.root, "agents.json"), Telemetry { _, _ -> }, { time }, resolve = { current }, label = { _, _ -> "Notes" },
        serviceFile = File(folder.root, "services.json"),
    )

    @Before
    fun start() {
        pairings = openPairings()
        harness = Harness(memory, screen, policy = pairings)
        pairings.onChange = harness.core::policyChanged
        entrance = AppRuntimeBinder(harness.core, pairings)
        eventually("the catalog is ready") { harness.core.catalog.snapshot.entries.size == 2 }
    }

    @After
    fun stop() = harness.close()

    private inner class App(renew: Boolean = false, versions: List<String> = InterfaceVersions.CLIENT.names()) {
        val responses = LinkedBlockingQueue<JsonObject>()
        val ended = LinkedBlockingQueue<String>()
        private val alive = object : Binder() {
            override fun isBinderAlive() = true
        }
        private val callback = object : IRuntimeClientCallback.Default() {
            override fun asBinder() = alive
            override fun onResponse(response: ByteArray) { responses += BoundedJson.parseObject(response) }
            override fun onDisconnected(reason: String) { ended += reason }
        }
        val result: ConnectResult = entrance.connect(
            Hello(versions, "test", renew).toJson().toUtf8(), callback, IRuntimeEventReceiver.Default(),
        )
        val refusal: String? get() = if (result.connection == null) EnvelopeCodec.decodeResponse(result.message).error!!.code else null

        fun request(fields: String, send: (ByteArray) -> Unit): JsonObject {
            send("""{"requestId":"r","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}",$fields}""".toByteArray())
            return assertPresent(responses.poll(5, TimeUnit.SECONDS), "a response")
        }

        fun services() = request(""""detail":"summary"""", result.connection::discover)
            .getValue("result").jsonObject.getValue("services").jsonArray.map { it.jsonObject.string("serviceId") }
    }

    private fun waiting() = pairings.snapshot().getValue("appRequests").jsonArray.map { it.jsonObject }
    private fun allow(vararg services: String) = pairings.trust(notes, uid, services.toSet(), installed)

    @Test
    fun anAppThatNeedsANewerRuntimeIsToldSoWithoutAskingTheUser() {
        assertEquals(ErrorCodes.RUNTIME_OUTDATED, App(versions = listOf("2", "3")).refusal)
        assertEquals(ErrorCodes.UNSUPPORTED_PROTOCOL, App(versions = listOf("0", "x")).refusal)
        assertEquals(ErrorCodes.UNSUPPORTED_PROTOCOL, App(versions = emptyList()).refusal)
        assertTrue(waiting().isEmpty())
        assertEquals("a newer SDK that still knows version 1", ErrorCodes.ACCESS_PENDING, App(versions = listOf("1", "2")).refusal)
    }

    @Test
    fun anAppUsesWhatTheUserSelectedAndLearnsThatTheAccessEnded() {
        assertEquals(ErrorCodes.ACCESS_PENDING, App().refusal)
        assertEquals("asking again changes nothing", ErrorCodes.ACCESS_PENDING, App().refusal)
        val request = waiting().single()
        assertEquals("Notes", request.string("name"))
        assertEquals(notes.packageName, request.string("packageName"))
        assertEquals(notes.certificate, request.string("certificate"))
        assertTrue("it has no code, so it is not listed as an agent", pairings.requests().isEmpty())

        assertEquals(Outcome.DONE, allow("memory"))
        assertTrue(waiting().isEmpty())
        val app = App()
        assertNull(app.refusal)
        assertEquals(listOf("memory"), app.services())
        val withheld = app.request(
            """"serviceId":"screen","capabilityId":"tap","capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}""",
            app.result.connection::call,
        )
        assertEquals(ErrorCodes.CAPABILITY_UNAVAILABLE, withheld.getValue("error").jsonObject.string("code"))

        val id = pairings.agents().single().id()
        assertEquals(Outcome.DONE, pairings.revoke(id))
        assertNotNull(app.ended.poll(5, TimeUnit.SECONDS))
        assertEquals("only the user can bring it back", ErrorCodes.PERMISSION_DENIED, App(renew = true).refusal)
        assertTrue(waiting().isEmpty())
        assertEquals(Outcome.DONE, pairings.restore(id))
        assertNull(App().refusal)
        assertNotEquals(id, pairings.agents().single().id())
    }

    @Test
    fun aRefusedAppOnlyAsksAgainWhenTheUserWantsThat() {
        App()
        val id = waiting().single().id()
        assertEquals("it is granted by identity only", Outcome.GONE, pairings.allow(id, "", setOf("memory"), installed))
        assertEquals(Outcome.DONE, pairings.deny(id, ""))
        assertEquals(ErrorCodes.PERMISSION_DENIED, App().refusal)
        assertTrue(waiting().isEmpty())
        pairings = openPairings()
        entrance = AppRuntimeBinder(harness.core, pairings)
        assertEquals("also after a restart", ErrorCodes.PERMISSION_DENIED, App().refusal)
        assertEquals(ErrorCodes.ACCESS_PENDING, App(renew = true).refusal)
        time += 6 * 60_000
        assertEquals("it expired", ErrorCodes.PERMISSION_DENIED, App().refusal)
        assertEquals(ErrorCodes.ACCESS_PENDING, App(renew = true).refusal)
    }

    @Test
    fun anAppTakenOffTheListDoesNotAskByItself() {
        App()
        allow("memory")
        val app = App()
        assertEquals(Outcome.DONE, pairings.removeTrust(pairings.agents().single().id()))
        assertNotNull(app.ended.poll(5, TimeUnit.SECONDS))
        assertEquals(ErrorCodes.PERMISSION_DENIED, App().refusal)
        assertTrue(waiting().isEmpty())
        assertEquals(ErrorCodes.ACCESS_PENDING, App(renew = true).refusal)
    }

    @Test
    fun theGrantBelongsToThePackageAndItsCertificate() {
        App()
        allow("memory")
        current = notes.copy(certificate = secret(9))
        assertEquals(ErrorCodes.ACCESS_PENDING, App().refusal)
        assertEquals("the user saw another certificate", Outcome.GONE, allow("memory"))
        current = null
        assertEquals("shared UIDs and other users have no identity", ErrorCodes.PERMISSION_DENIED, App().refusal)
        current = notes
        pairings = openPairings()
        entrance = AppRuntimeBinder(harness.core, pairings)
        assertNull("it survives a restart", App().refusal)
    }

    @Test
    fun closedConnectionsMakeRoomForOthers() {
        App()
        allow("memory")
        val apps = List(4) { App() }
        assertTrue(apps.all { it.refusal == null })
        assertEquals(ErrorCodes.RESOURCE_EXHAUSTED, App().refusal)
        apps.first().result.connection.close()
        assertNull(App().refusal)
        assertFalse(pairings.agents().single().getValue("streams").toString() == "0")
    }

    @Test
    fun anAppDoesNotNeedAnAgentSessionForTheScreen() {
        val tap = FakeService("ui", capability("tap", exclusive = true))
        Harness(tap, policy = pairings).use { other ->
            eventually("the catalog is ready") { other.core.catalog.snapshot.entries.size == 1 }
            App()
            pairings.trust(notes, uid, setOf("ui"), setOf("ui"))
            entrance = AppRuntimeBinder(other.core, pairings)
            val app = App()
            app.result.connection.call(
                ("""{"requestId":"r","protocolVersion":"1","deadline":"${Instant.now().plusSeconds(5)}","serviceId":"ui","capabilityId":"tap",""" +
                    """"capabilityVersion":"1.0","payload":{"encoding":"application/json","data":{}}}""").toByteArray(),
            )
            eventually("the call arrives") { tap.received.isNotEmpty() }
            assertNotNull(tap.received.first().request.holdId)
        }
    }
}
