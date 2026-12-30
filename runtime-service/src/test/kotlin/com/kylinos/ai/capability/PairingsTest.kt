package com.kylinos.ai.capability

import com.kylinos.ai.capability.contract.BoundedJson
import com.kylinos.ai.capability.contract.sha256
import com.kylinos.ai.capability.contract.string
import com.kylinos.ai.capability.observe.Telemetry
import com.kylinos.ai.capability.policy.AppIdentity
import com.kylinos.ai.capability.policy.Pairings
import com.kylinos.ai.capability.policy.Pairings.Outcome
import com.kylinos.ai.capability.policy.Pairings.Status
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val APP = 10_127
private const val OTHER_APP = 10_128
private const val MINUTE = 60_000L

internal fun secret(n: Int) = n.toString(16).padStart(64, '0')

/** The entries the user would see. */
internal fun Pairings.requests() = snapshot().getValue("requests").jsonArray.map { it.jsonObject }
internal fun Pairings.agents() = snapshot().getValue("agents").jsonArray.map { it.jsonObject }
internal fun JsonObject.id() = string("id")!!

class PairingsTest {
    @get:Rule val folder = TemporaryFolder()

    private val lines = CopyOnWriteArrayList<String>()
    private val telemetry = Telemetry { line, _ -> lines += line }
    private val installed = setOf("memory", "screen")
    private var time = 0L

    private val file: File get() = File(folder.root, "agents.json")
    private fun open(target: File = file) = Pairings(target, telemetry, { time }, saveRetryMillis = 50)

    private class Stream : Closeable {
        override fun close() = Unit
    }

    private fun Pairings.ask(n: Int, uid: Int = APP, name: String = "agent", renew: Boolean = false, stream: Closeable = Stream()) =
        present(uid, secret(n), name, renew, stream = stream)

    private fun Pairings.allowOnly(vararg services: String): String {
        val request = requests().single()
        assertEquals(Outcome.DONE, allow(request.id(), request.string("code")!!, services.toSet(), installed))
        return request.id()
    }

    private val signed = AppIdentity("example.agent", secret(100))
    private val packages = mutableMapOf(APP to signed)
    private fun runtime() = Pairings(file, telemetry, resolve = packages::get)
    private fun Pairings.trust() = trust(signed, APP, setOf("screen"), installed)

    @Test
    fun trustedLabelIsReadOncePerConnectionAndRefreshedAfterRestore() {
        var label: String? = "Notes"
        var lookups = 0
        val policy = Pairings(file, telemetry, resolve = packages::get, label = { name, uid ->
            assertEquals(signed.packageName, name)
            assertEquals(APP, uid)
            lookups++
            label
        })
        assertEquals(Outcome.DONE, policy.trust())
        val first = policy.ask(1, name = "Fake").caller!!
        assertEquals("Notes", first.name)
        assertFalse(first.nameSelfReported)
        assertEquals(signed.packageName, first.packageName)
        assertEquals(Outcome.DONE, policy.revoke(first.callerId))
        assertEquals(Status.REVOKED, policy.ask(1).status)
        assertEquals(Outcome.DONE, policy.restore(first.callerId))
        label = "New Notes"
        val second = policy.ask(2).caller!!
        assertNotEquals(first.callerId, second.callerId)
        assertEquals("Notes", first.name)
        assertEquals(label, second.name)
        label = null
        val missing = policy.ask(3).caller!!
        assertNull(missing.name)
        assertEquals(signed.packageName, missing.packageName)
        assertEquals(3, lookups)
    }

    @Test
    fun pairedNameAndVerifiedPackageAreIndependent() {
        val policy = runtime()
        policy.ask(1, name = "  My <Agent> ")
        val id = policy.allowOnly("memory")
        val caller = runtime().ask(1, name = "Fake").caller!!
        assertEquals(id, caller.callerId)
        assertEquals("My Agent", caller.name)
        assertTrue(caller.nameSelfReported)
        assertEquals(signed.packageName, caller.packageName)
        policy.ask(2, OTHER_APP, name = "<>")
        policy.allowOnly("memory")
        val missing = policy.ask(2, OTHER_APP).caller!!
        assertNull(missing.packageName)
        assertNull(missing.name)
        assertFalse(missing.nameSelfReported)
    }

    @Test
    fun ordinaryPairingPinsAnIdentityFirstVerifiedAtApproval() {
        val policy = runtime()
        packages.clear()
        policy.ask(1)
        packages[APP] = signed
        val id = policy.allowOnly("memory")
        assertEquals(signed.certificate, runtime().agents().single().string("certificate"))
        assertEquals("false", runtime().agents().single()["trusted"].toString())
        assertFalse("packageName" in runtime().agents().single())
        assertEquals(signed.packageName, runtime().agents().single().string("pairedPackageName"))
        packages[APP] = signed.copy(certificate = secret(9))
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        packages[APP] = signed
        assertEquals(id, runtime().ask(1).caller!!.callerId)
    }

    @Test
    fun aNewSignersDenialAndApprovalBothPreserveTheOriginalRevocation() {
        val policy = runtime()
        policy.ask(1)
        val id = policy.allowOnly("memory")
        policy.revoke(id)
        packages[APP] = signed.copy(certificate = secret(9))
        val code = policy.ask(1, renew = true).code!!
        assertEquals(Outcome.DONE, policy.deny(policy.requests().single().id(), code))
        assertEquals(Status.DENIED, runtime().ask(1).status)
        packages[APP] = signed
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        packages[APP] = signed.copy(certificate = secret(9))
        policy.ask(1, renew = true)
        val other = policy.allowOnly("screen")
        assertEquals(other, runtime().ask(1).caller!!.callerId)
        assertEquals(id, runtime().snapshot().getValue("revoked").jsonArray.single().jsonObject.id())
        packages[APP] = signed
        assertEquals(Outcome.DONE, runtime().trust())
        assertEquals(Status.REVOKED, runtime().ask(3).status)
        assertEquals(other, runtime().agents().single().id())
    }

    @Test
    fun unresolvedApprovalCannotReplaceAKnownDecision() {
        val policy = runtime()
        policy.ask(1)
        val id = policy.allowOnly("memory")
        assertEquals(Outcome.DONE, policy.revoke(id))
        packages.clear()
        val code = policy.ask(1, renew = true).code!!
        assertEquals(Outcome.GONE, policy.allow(policy.requests().single().id(), code, installed, installed))
        assertTrue(policy.agents().isEmpty())
        packages[APP] = signed
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        assertEquals(Outcome.DONE, runtime().restore(id))
        assertEquals(Status.ALLOWED, runtime().ask(1).status)
    }

    @Test
    fun decisionsForDifferentSignersSurviveRenewalAndRestoration() {
        val other = signed.copy(certificate = secret(90))
        val first = runtime()
        first.ask(1)
        val original = first.allowOnly("memory")
        first.revoke(original)
        packages[APP] = other
        val code = first.ask(1, renew = true).code!!
        first.deny(first.requests().single().id(), code)
        packages[APP] = signed
        first.ask(1, renew = true)
        val renewed = first.allowOnly("memory")
        packages[APP] = other
        assertEquals(Status.DENIED, runtime().ask(1).status)
        first.revoke(renewed)
        first.ask(1, renew = true)
        val second = first.allowOnly("screen")
        first.revoke(second)
        assertEquals(2, runtime().snapshot().getValue("revoked").jsonArray.size)
        assertEquals(Outcome.GONE, runtime().restore(renewed))
        assertEquals(Outcome.DONE, runtime().restore(second))
        assertEquals(Status.ALLOWED, runtime().ask(1).status)
        packages[APP] = signed
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        assertEquals(Outcome.DONE, runtime().restore(renewed))
        assertEquals(Status.ALLOWED, runtime().ask(1).status)
        assertTrue(runtime().snapshot().getValue("revoked").jsonArray.isEmpty())
    }

    @Test
    fun anOlderSignerCannotProvideAnAlternatePathAfterRevocation() {
        val policy = runtime()
        packages[APP] = signed.copy(certificate = secret(90))
        policy.ask(1)
        val previous = policy.allowOnly("memory")
        packages[APP] = signed
        policy.trust()
        val trusted = policy.ask(2).caller!!.callerId
        policy.revoke(trusted)
        packages.clear()
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        packages[APP] = signed
        policy.removeTrust(trusted)
        assertEquals(Status.REVOKED, policy.ask(1).status)
        assertEquals(Status.PENDING, policy.ask(1, renew = true).status)
        val current = policy.allowOnly("screen")
        assertNotEquals(previous, current)
        assertEquals(current, runtime().agents().single().id())
    }

    @Test
    fun anUnknownOwnerCannotReuseAnOlderGrantWhileWaitingOrAfterDenial() {
        val policy = runtime()
        val old = signed.copy(certificate = secret(90))
        packages[APP] = old
        policy.ask(1)
        val id = policy.allowOnly("memory")
        packages[APP] = signed
        policy.trust()
        val trusted = policy.ask(2).caller!!.callerId
        policy.revoke(trusted)
        policy.removeTrust(trusted)
        val code = policy.ask(1, renew = true).code!!
        packages.clear()
        assertEquals(Status.PENDING, policy.ask(1).status)
        assertEquals(Outcome.DONE, policy.deny(policy.requests().single().id(), code))
        assertEquals(Status.DENIED, runtime().ask(1).status)
        packages[APP] = old
        assertEquals(id, runtime().ask(1).caller!!.callerId)
    }

    @Test
    fun aMovedAppDoesNotReserveItsOldUidForPairing() {
        val policy = Pairings(file, telemetry, resolve = packages::get, installedUid = { OTHER_APP })
        policy.trust()
        packages.clear()
        policy.ask(5)
        val ordinary = policy.allowOnly("screen")
        assertEquals(ordinary, policy.ask(5).caller!!.callerId)
        policy.revoke(ordinary)
        assertEquals(Outcome.DONE, policy.restore(ordinary))
    }

    @Test
    fun aDamagedOrMissingPermitCannotGrantAccess() {
        val policy = runtime()
        policy.trust()
        val id = policy.agents().single().id()
        val permit = File(file.path + ".permit-" + sha256(id))
        permit.writeText(id.dropLast(1) + if (id.last() == 'a') "b" else "a")
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        assertEquals(Outcome.DONE, runtime().restore(id))
        assertEquals(Status.ALLOWED, runtime().ask(1).status)
    }

    @Test
    fun anUnresolvedRequestCannotOpenASecondPathAroundTrust() {
        val policy = runtime()
        assertEquals(Outcome.DONE, policy.trust())
        val trusted = policy.agents().single().id()
        packages.clear()
        val code = policy.ask(9).code!!
        val pending = policy.requests().single().id()
        assertEquals(Outcome.GONE, policy.allow(pending, code, installed, installed))
        packages[APP] = signed
        policy.revoke(trusted)
        assertTrue(policy.requests().isEmpty())
        assertEquals(Status.REVOKED, policy.ask(9).status)
        packages.clear()
        assertEquals(Status.PENDING, policy.ask(9).status)
        assertTrue(policy.agents().isEmpty())
    }

    @Test
    fun recycledUidDoesNotMergeASeparateAppsRevocation() {
        val policy = runtime()
        packages[APP] = AppIdentity("example.old", secret(9))
        policy.ask(1)
        val old = policy.allowOnly("screen")
        policy.revoke(old)
        packages[APP] = signed
        assertEquals(Outcome.DONE, policy.trust())
        val trusted = policy.ask(1).caller!!.callerId
        assertEquals(Outcome.DONE, policy.removeTrust(trusted))
        packages[APP] = AppIdentity("example.old", secret(9))
        assertEquals(Outcome.DONE, runtime().restore(old))
    }

    @Test
    fun trustedWithdrawalSurvivesRestartWhilePrimaryWriteIsBlocked() {
        val policy = runtime()
        assertEquals(Outcome.DONE, policy.trust())
        val id = policy.agents().single().id()
        val blocker = File(file.path + ".tmp").apply { mkdir() }
        assertEquals(Outcome.FAILED, policy.revoke(id))
        assertEquals(Status.REVOKED, runtime().ask(2, renew = true).status)
        blocker.delete()
        assertEquals(Outcome.DONE, policy.restore(id))
        assertEquals(Status.ALLOWED, runtime().ask(2).status)
    }

    @Test
    fun trustedAppsMustMatchAtConfirmationAndOnEveryConnection() {
        val policy = runtime()
        packages.clear()
        assertEquals(Outcome.GONE, policy.trust())
        packages[APP] = signed.copy(certificate = secret(101))
        assertEquals(Outcome.GONE, policy.trust())
        packages[APP] = signed
        assertEquals(Outcome.INVALID, policy.trust(signed, APP, emptySet(), installed))
        assertEquals(Outcome.DONE, policy.trust())
        val caller = policy.ask(1).caller!!
        assertFalse(caller.diagnostics)
        assertTrue(policy.requests().isEmpty())
        packages[APP] = signed.copy(packageName = "example.other")
        assertEquals(Status.PENDING, policy.ask(2, name = signed.packageName).status)
        packages[APP] = signed.copy(certificate = secret(101))
        assertEquals(Status.PENDING, policy.ask(1).status)
        packages.clear()
        assertEquals(Status.REVOKED, policy.present(APP, secret(3), "", false, true) {}.status)
        packages[OTHER_APP] = signed
        assertEquals(caller, runtime().ask(4, uid = OTHER_APP).caller)
    }

    @Test
    fun trustRetiresEveryMatchingGrantAndRequestAndNeverResurrectsThem() {
        val policy = runtime()
        val old = (1..2).map { policy.ask(it); policy.allowOnly("memory") }
        val withdrawn = mutableListOf<String>()
        policy.onChange = { id, _ -> withdrawn += id }
        val code = policy.ask(3).code!!
        val pending = policy.requests().single().id()
        assertEquals(Outcome.DONE, policy.trust())
        assertEquals(old, withdrawn)
        assertTrue(policy.requests().isEmpty())
        assertEquals(Outcome.GONE, policy.allow(pending, code, installed, installed))
        val app = policy.agents().single()
        assertEquals(listOf(JsonPrimitive("screen")), app.getValue("services").jsonArray.toList())
        for (number in 1..4) assertEquals(app.id(), policy.ask(number).caller!!.callerId)
        assertEquals(Status.BUSY, policy.ask(5).status)
        assertEquals(Outcome.DONE, policy.removeTrust(app.id()))
        assertEquals(Status.PENDING, runtime().ask(1).status)
    }

    @Test
    fun versionTwoRevocationsSurviveMigrationAndBlockTrustUntilExplicitRestore() {
        val previous = open()
        previous.ask(1)
        val old = previous.allowOnly("memory")
        previous.revoke(old)
        previous.ask(2, OTHER_APP)
        val other = previous.allowOnly("memory")
        val record = BoundedJson.parseObject(file.readBytes()).getValue("record").jsonObject
        val v2 = JsonObject(record + ("version" to JsonPrimitive(2)))
        file.writeText(JsonObject(mapOf("sha256" to JsonPrimitive(sha256(BoundedJson.canonical(v2))), "record" to v2)).toString())
        assertEquals(Status.REVOKED, runtime().ask(1).status)
        assertEquals(Outcome.DONE, runtime().trust())
        val policy = runtime()
        assertEquals(other, policy.ask(2, OTHER_APP).caller!!.callerId)
        assertEquals(Outcome.GONE, policy.restore(old))
        assertEquals(Status.REVOKED, policy.ask(3, renew = true).status)
        val blocked = policy.snapshot().getValue("revoked").jsonArray.single().jsonObject.id()
        assertEquals(Outcome.DONE, policy.restore(blocked))
        val current = policy.ask(4).caller!!
        assertNotEquals(blocked, current.callerId)
        assertEquals(Outcome.DONE, policy.revoke(current.callerId))
        assertEquals(Outcome.GONE, policy.trust())
        packages[OTHER_APP] = signed
        assertEquals(Status.REVOKED, runtime().ask(5, OTHER_APP, renew = true).status)
        assertEquals(Outcome.DONE, runtime().removeTrust(current.callerId))
        assertEquals(Status.PENDING, runtime().ask(6).status)
    }

    @Test
    fun pairedHistoryCannotEvictATrustedRevocation() {
        val policy = runtime()
        assertEquals(Outcome.DONE, policy.trust())
        val id = policy.agents().single().id()
        policy.revoke(id)
        repeat(65) { index ->
            policy.ask(index, 12_000 + index)
            policy.revoke(policy.allowOnly("memory"))
        }
        repeat(32) { index ->
            val app = signed.copy(packageName = "example.app" + index)
            val uid = 14_000 + index
            packages[uid] = app
            assertEquals(if (index == 31) Outcome.FULL else Outcome.DONE, policy.trust(app, uid, installed, installed))
        }
        assertEquals(Status.REVOKED, runtime().ask(101).status)
        assertEquals(Outcome.DONE, runtime().restore(id))
    }

    @Test
    fun anUnknownSecretOnlyLeadsToARequestThatKeepsItsCode() {
        val pairings = open()
        val first = pairings.ask(1)
        assertEquals(Status.PENDING, first.status)
        assertTrue(first.code!!.matches(Regex("[0-9]{6}")))
        assertEquals(null, first.caller)
        assertEquals("asking again neither adds a request nor changes the code", first.code, pairings.ask(1, name = "renamed").code)
        val request = pairings.requests().single()
        assertEquals(first.code, request.string("code"))
        assertEquals("agent", request.string("name"))
        assertTrue(pairings.agents().isEmpty())
        assertFalse("nothing is stored before a decision", file.exists())
    }

    @Test
    fun onlyTheSecretCountsAndNotTheName() {
        val pairings = open()
        pairings.ask(1, name = "DSH GO")
        val id = pairings.allowOnly("memory")
        assertEquals(id, pairings.ask(1, name = "something else").caller!!.callerId)
        val forged = pairings.ask(2, uid = OTHER_APP, name = "DSH GO")
        assertEquals(Status.PENDING, forged.status)
        assertNotEquals(id, pairings.requests().single().id())
    }

    @Test
    fun aSecretIsUselessInAnotherApp() {
        val pairings = open()
        pairings.ask(1)
        assertEquals("not even the code is told", null, pairings.ask(1, uid = OTHER_APP).code)
        pairings.allowOnly("memory")
        val copied = pairings.ask(1, uid = OTHER_APP, renew = true)
        assertEquals(Status.INVALID, copied.status)
        assertEquals(null, copied.caller)
        assertEquals(Status.ALLOWED, pairings.ask(1).status)
    }

    @Test
    fun malformedSecretsAreRefusedWithoutARequest() {
        val pairings = open()
        for (secret in listOf("", "short", "g".repeat(64), "A".repeat(64), "0".repeat(65))) {
            assertEquals(Status.INVALID, pairings.present(APP, secret, "agent", true) {}.status)
        }
        assertTrue(pairings.requests().isEmpty())
    }

    @Test
    fun theNameCannotCarryMarkupOrFillTheScreen() {
        val pairings = open()
        pairings.ask(1, name = "  <b>记忆</b>\n\u202E" + "x".repeat(500))
        val name = pairings.requests().single().string("name")!!
        assertTrue(name, name.startsWith("b记忆b"))
        assertEquals(48, name.length)
    }

    @Test
    fun invisibleDifferencesDoNotReachTheUser() {
        val pairings = open()
        val names = listOf("DSH GO", "\u3164DSH  GO\uFFA0", "D\u200BSH\u00A0\u115FGO", "\uFF24\uFF33\uFF28 GO")
        names.forEachIndexed { n, name -> pairings.ask(n + 1, uid = 20_000 + n, name = name) }
        assertEquals(List(4) { "DSH GO" }, pairings.requests().map { it.string("name") })
    }

    @Test
    fun aDecisionNeedsTheComparedCodeAndInstalledServices() {
        val pairings = open()
        val code = pairings.ask(1).code!!
        val id = pairings.requests().single().id()
        val wrong = if (code == "000000") "000001" else "000000"
        assertEquals(Outcome.GONE, pairings.allow(id, wrong, setOf("memory"), installed))
        assertEquals(Outcome.GONE, pairings.deny(id, wrong))
        assertEquals(Outcome.GONE, pairings.allow("agent:unknown", code, setOf("memory"), installed))
        assertEquals(Outcome.INVALID, pairings.allow(id, code, emptySet(), installed))
        assertEquals(Outcome.INVALID, pairings.allow(id, code, setOf("memory", "unknown"), installed))
        assertEquals(Status.PENDING, pairings.ask(1).status)
        assertEquals(Outcome.DONE, pairings.allow(id, code, setOf("memory"), installed))
        assertEquals("a request is decided once", Outcome.GONE, pairings.deny(id, code))
        assertEquals(Status.ALLOWED, pairings.ask(1).status)
    }

    @Test
    fun anExpiredRequestCannotBeAllowedAndANewOneHasAnotherIdentity() {
        val pairings = open()
        val code = pairings.ask(1).code!!
        val old = pairings.requests().single().id()
        time += 5 * MINUTE
        assertTrue(pairings.requests().isEmpty())
        assertEquals(Outcome.GONE, pairings.allow(old, code, setOf("memory"), installed))
        assertEquals(Status.EXPIRED, pairings.ask(1).status)
        assertEquals(Status.PENDING, pairings.ask(1, renew = true).status)
        assertNotEquals(old, pairings.requests().single().id())
        assertEquals("the old decision does not reach the new request", Outcome.GONE, pairings.allow(old, code, setOf("memory"), installed))
    }

    @Test
    fun deniedAndRevokedAgentsLearnItAndAskAgainOnlyOnPurpose() {
        val pairings = open()
        val request = pairings.ask(1).code!!
        assertEquals(Outcome.DONE, pairings.deny(pairings.requests().single().id(), request))
        assertEquals(Status.DENIED, pairings.ask(1).status)
        assertEquals("also after a restart", Status.DENIED, open().ask(1).status)
        assertTrue(pairings.requests().isEmpty())

        pairings.ask(1, renew = true)
        val first = pairings.allowOnly("memory")
        assertEquals(Outcome.DONE, pairings.revoke(first))
        assertEquals(Outcome.GONE, pairings.revoke(first))
        assertEquals(Outcome.GONE, pairings.change(first, setOf("memory"), installed))
        assertEquals(Status.REVOKED, pairings.ask(1).status)
        assertEquals("also after a restart", Status.REVOKED, open().ask(1).status)

        pairings.ask(1, renew = true)
        val second = pairings.allowOnly("screen")
        assertNotEquals(first, second)
        assertEquals(listOf(second), open().agents().map { it.id() })
    }

    @Test
    fun restorationUsesOnlyTheLastGrantAndRetiresTheOldIdentity() {
        val id = open().run {
            ask(1, name = "verified")
            val first = allowOnly("screen")
            assertEquals(Outcome.DONE, change(first, setOf("memory"), installed))
            assertEquals(Outcome.DONE, revoke(first))
            first
        }
        val pairings = open()
        val state = pairings.snapshot()
        assertFalse(state.toString().contains(sha256(secret(1))))
        assertEquals("verified", state.getValue("names").jsonObject.string(id))
        assertEquals(id, state.getValue("revoked").jsonArray.single().jsonObject.id())
        assertEquals(Status.INVALID, pairings.ask(1, uid = OTHER_APP, renew = true).status)
        val code = pairings.ask(1, name = "changed", renew = true).code!!
        val pending = pairings.requests().single().id()
        assertEquals(Outcome.DONE, pairings.restore(id))
        assertEquals(Outcome.GONE, pairings.allow(pending, code, installed, installed))
        assertEquals(Outcome.GONE, pairings.restore(id))
        assertEquals(Status.INVALID, pairings.ask(1, uid = OTHER_APP).status)
        val restored = open()
        val next = restored.ask(1).caller!!.callerId
        assertNotEquals(id, next)
        val active = restored.agents().single()
        assertEquals("verified", active.string("name"))
        assertEquals("[\"memory\"]", active.getValue("services").toString())
        assertEquals(Outcome.DONE, restored.change(next, installed, installed))
        assertEquals(Outcome.DONE, restored.revoke(next))
        assertEquals(Outcome.GONE, restored.restore(id))
        assertEquals(Outcome.DONE, restored.restore(next))
    }

    @Test
    fun aCheckCannotApplyEvenAfterEvictionAndDenialDoesNotCreateAGrant() {
        val pairings = open()
        val code = pairings.ask(1).code!!
        val id = pairings.requests().single().id()
        pairings.deny(id, code)
        assertEquals(Outcome.GONE, pairings.restore(id))
        val ids = (2..66).map { n ->
            pairings.ask(n, uid = APP + n)
            pairings.allowOnly("memory").also { pairings.revoke(it) }
        }
        val again = open()
        assertEquals(ids.drop(1), again.snapshot().getValue("revoked").jsonArray.map { it.jsonObject.id() })
        assertEquals(Outcome.GONE, again.restore(ids.first()))
        assertEquals(Status.REVOKED, again.ask(2, uid = APP + 2).status)
        assertEquals(Status.REVOKED, again.present(APP, secret(80), "", true, checkOnly = true) {}.status)
        assertTrue(again.requests().isEmpty())
    }

    @Test
    fun identityMetadataAndTrustedAppsLeaveTheOriginalPairingBudgetAvailable() {
        val policy = runtime()
        val services = (1..15).map { it.toString().padStart(128, 'a') }.toSet()
        repeat(60) { index ->
            val uid = 12_000 + index
            packages[uid] = signed.copy(packageName = "example.package" + index)
            val code = policy.ask(index, uid).code!!
            assertEquals(Outcome.DONE, policy.allow(policy.requests().single().id(), code, services, services))
        }
        assertEquals(Outcome.DONE, policy.trust(signed, APP, services, services))
        assertEquals(61, runtime().agents().size)
    }

    @Test
    fun aFullRecordCanAlwaysStoreARevocationEvenAfterMoreDenials() {
        val pairings = open()
        val services = (1..15).map { it.toString().padStart(128, 'a') }.toSet()
        val ids = mutableListOf<String>()
        for (number in 1..64) {
            val code = pairings.ask(number, uid = APP + number).code!!
            val id = pairings.requests().single().id()
            if (pairings.allow(id, code, services, services) == Outcome.FAILED) {
                pairings.deny(id, code)
                break
            }
            ids.add(id)
        }
        assertTrue(ids.size in 55..63)
        for (number in 100..230) {
            val code = pairings.ask(number, uid = APP + number).code!!
            pairings.deny(pairings.requests().single().id(), code)
        }
        assertEquals(Outcome.DONE, pairings.revoke(ids.first()))
        assertFalse(pairings.unsaved())
        val again = open()
        assertEquals(ids.drop(1), again.agents().map { it.id() })
        assertEquals(Outcome.DONE, again.restore(ids.first()))
    }

    @Test
    fun aFullGrantListDoesNotConsumeTheRevokedRecord() {
        val pairings = open()
        pairings.ask(1)
        val old = pairings.allowOnly("memory")
        pairings.revoke(old)
        val ids = (2..65).map {
            pairings.ask(it, uid = APP + it)
            pairings.allowOnly("memory")
        }
        assertEquals(Outcome.FULL, pairings.restore(old))
        pairings.revoke(ids.first())
        assertEquals(Outcome.DONE, pairings.restore(old))
    }

    @Test
    fun aFailedRestoreLeavesTheRevocationForTheWriterAndSuccessSupersedesIt() {
        val pairings = open()
        pairings.ask(1)
        val id = pairings.allowOnly("memory")
        val blocker = File(file.path + ".tmp").apply { mkdir() }
        assertEquals(Outcome.FAILED, pairings.revoke(id))
        assertEquals(Outcome.FAILED, pairings.restore(id))
        assertTrue(pairings.unsaved())
        assertEquals(Status.REVOKED, pairings.ask(1).status)
        blocker.delete()
        assertEquals(Outcome.DONE, pairings.restore(id))
        assertFalse(pairings.unsaved())
        val next = pairings.ask(1).caller!!.callerId
        Thread.sleep(150)
        assertEquals(next, open().ask(1).caller!!.callerId)
    }

    @Test
    fun expiredRequestsDoNotDisplaceADecision() {
        val pairings = open()
        pairings.ask(1)
        pairings.revoke(pairings.allowOnly("memory"))
        for (n in 1..200) {
            assertEquals(Status.PENDING, pairings.ask(1_000 + n, uid = 20_000 + n).status)
            time += 5 * MINUTE
        }
        assertEquals(Status.EXPIRED, pairings.ask(1_200, uid = 20_200).status)
        assertEquals(Status.REVOKED, pairings.ask(1).status)
    }

    @Test
    fun oneAppCanNeitherFillTheListNorKeepAsking() {
        val pairings = open()
        assertEquals(listOf(Status.PENDING, Status.PENDING, Status.BUSY), (1..3).map { pairings.ask(it).status })
        assertEquals("other apps still can", Status.PENDING, pairings.ask(4, uid = OTHER_APP).status)

        var made = 2
        for (n in 100..200) {
            time += MINUTE / 60
            pairings.requests().filter { it.getValue("uid").toString() == "$APP" }.forEach { pairings.deny(it.id(), it.string("code")!!) }
            if (pairings.ask(n).status == Status.PENDING) made++
        }
        assertEquals("denying does not make room for more", 6, made)
        time += 10 * MINUTE
        assertEquals(Status.PENDING, pairings.ask(300).status)

        val shared = open(File(folder.root, "other.json"))
        val answers = (1..40).map { shared.ask(it, uid = 20_000 + it).status }
        assertEquals("all apps together", 16, answers.count { it == Status.PENDING })
    }

    @Test
    fun anAgentHasFewStreams() {
        val pairings = open()
        pairings.ask(1)
        pairings.allowOnly("memory")
        val streams = List(4) { Stream() }
        val caller = streams.map { pairings.ask(1, stream = it) }.onEach { assertEquals(Status.ALLOWED, it.status) }.first().caller!!
        assertEquals(Status.BUSY, pairings.ask(1).status)
        assertEquals("4", pairings.agents().single().getValue("streams").toString())
        pairings.release(caller, streams.first())
        assertEquals(Status.ALLOWED, pairings.ask(1).status)
    }

    @Test
    fun grantsSurviveARestartAndOnlyTheDigestIsStored() {
        val pairings = open()
        pairings.ask(1)
        val id = pairings.allowOnly("memory")
        assertEquals(Outcome.DONE, pairings.change(id, setOf("memory", "screen"), installed))
        val again = open()
        assertEquals(pairings.agents(), again.agents())
        assertEquals(id, again.ask(1).caller!!.callerId)
        assertFalse(file.readText().contains(secret(1)))
        assertFalse("requests end with the process", open().also { it.ask(2) }.let { open() }.requests().isNotEmpty())
    }

    @Test
    fun aDamagedRecordAllowsNobody() {
        open().run { ask(1); allowOnly("memory") }
        val good = file.readText()
        val damaged = listOf(
            "", "{}", "[]", good.dropLast(10), good.replace("\"memory\"", "\"screen\""), good.replace("$APP", "$OTHER_APP"), "x".repeat(200_000),
        )
        for (content in damaged) {
            assertNotEquals(good, content)
            file.writeText(content)
            val pairings = open()
            assertTrue(pairings.agents().isEmpty())
            assertEquals(Status.PENDING, pairings.ask(1).status)
        }
        file.writeText(good)
        assertEquals(1, open().agents().size)
    }

    @Test
    fun aGrantThatCannotBeStoredIsNotGivenButARevocationHolds() {
        val pairings = open()
        val code = pairings.ask(1).code!!
        val id = pairings.requests().single().id()
        val blocker = File(file.path + ".tmp").apply { mkdir() }
        assertEquals(Outcome.FAILED, pairings.allow(id, code, setOf("memory"), installed))
        assertEquals(Status.PENDING, pairings.ask(1).status)
        blocker.delete()
        assertEquals(Outcome.DONE, pairings.allow(id, code, setOf("memory"), installed))
        blocker.mkdir()
        assertEquals(Outcome.FAILED, pairings.change(id, setOf("screen"), installed))
        assertEquals(Outcome.FAILED, pairings.revoke(id))
        assertEquals(Status.REVOKED, pairings.ask(1).status)
        assertEquals("the record still allows it", 1, open().agents().size)
        assertTrue(pairings.unsaved())
        Thread.sleep(200)
        assertTrue("the user is told until it is stored", pairings.unsaved())
        blocker.delete()
        eventually("the revocation is stored without another decision") { !pairings.unsaved() }
        assertTrue(open().agents().isEmpty())
        assertEquals(Status.REVOKED, open().ask(1).status)
    }

    private fun Pairings.unsaved() = snapshot().getValue("unsaved").toString().toBooleanStrict()

    @Test
    fun aRevocationIsStoredWithTheNextDecisionAndTheNextFailureIsTriedAgainToo() {
        val pairings = open()
        val blocker = File(file.path + ".tmp")
        val ids = (1..3).map {
            pairings.ask(it, uid = 20_000 + it)
            pairings.allowOnly("memory", "screen")
        }
        assertFalse(pairings.unsaved())
        blocker.mkdir()
        assertEquals(Outcome.FAILED, pairings.revoke(ids[0]))
        assertEquals(Outcome.FAILED, pairings.change(ids[1], setOf("memory"), installed))
        assertTrue(pairings.unsaved())
        blocker.delete()
        assertEquals(Outcome.DONE, pairings.change(ids[1], setOf("memory"), installed))
        assertFalse(pairings.unsaved())
        assertEquals(ids.drop(1), open().agents().map { it.id() })
        blocker.mkdir()
        assertEquals(Outcome.FAILED, pairings.revoke(ids[2]))
        blocker.delete()
        eventually("stored without another decision") { open().agents().map { it.id() } == listOf(ids[1]) }
    }

    @Test
    fun changesNameTheServicesThatWereWithdrawn() {
        val pairings = open()
        val changes = mutableListOf<Pair<String, Set<String>>>()
        pairings.onChange = { id, withdrawn -> changes += id to withdrawn }
        pairings.ask(1)
        val id = pairings.allowOnly("memory")
        pairings.change(id, installed, installed)
        pairings.change(id, setOf("screen"), installed)
        pairings.change(id, installed, installed)
        pairings.revoke(id)
        pairings.revoke(id)
        assertEquals(listOf(emptySet(), emptySet(), setOf("memory"), emptySet(), installed).map { id to it }, changes)
    }

    @Test
    fun theNextDecisionWaitsUntilConnectionsFollowedButNobodyElseDoes() {
        val pairings = open()
        pairings.ask(1)
        val id = pairings.allowOnly("memory", "screen")
        val following = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        pairings.onChange = { _, withdrawn ->
            if (withdrawn.isNotEmpty()) {
                following.countDown()
                resume.await()
            }
            order += withdrawn.toString()
        }
        val removal = thread { pairings.change(id, setOf("screen"), installed) }
        following.await()
        val restoration = thread { pairings.change(id, installed, installed) }
        restoration.join(200)
        assertTrue(restoration.isAlive)
        val stream = Stream()
        val caller = pairings.ask(1, stream = stream).caller!!
        assertEquals("[\"screen\"]", pairings.agents().single().getValue("services").toString())
        pairings.release(caller, stream)
        resume.countDown()
        listOf(removal, restoration).forEach { it.join(3_000) }
        assertEquals(listOf("[memory]", "[]"), order)
    }

    @Test
    fun recordsFromBeforeTheVersionWasNamedStayValidAndLaterVersionsDoNot() {
        val id = open().run { ask(1); allowOnly("memory") }
        fun rewrite(change: (JsonObject) -> Map<String, JsonElement>) {
            val record = JsonObject(change(BoundedJson.parseObject(file.readBytes()).getValue("record").jsonObject))
            file.writeText(JsonObject(mapOf("sha256" to JsonPrimitive(sha256(BoundedJson.canonical(record))), "record" to record)).toString())
        }
        rewrite { it - "version" - "revoked" }
        assertEquals(id, open().ask(1).caller?.callerId)
        rewrite { it + ("version" to JsonPrimitive(1)) + ("closed" to JsonObject(mapOf(sha256(secret(2)) to JsonPrimitive("REVOKED")))) }
        val old = open()
        assertEquals(Status.REVOKED, old.ask(2).status)
        assertTrue(old.snapshot().getValue("revoked").jsonArray.isEmpty())
        assertEquals(Status.PENDING, old.ask(2, renew = true).status)
        old.allowOnly("screen")
        assertEquals(id, open().ask(1).caller?.callerId)
        for (later in listOf(JsonPrimitive(4), JsonPrimitive("1"), JsonNull)) {
            rewrite { it + ("version" to later) }
            assertTrue(open().agents().isEmpty())
        }
    }

    @Test
    fun aServiceThatIsGoneMayStaySelectedButNotBeAdded() {
        val pairings = open()
        pairings.ask(1)
        val id = pairings.allowOnly("memory")
        assertEquals(Outcome.DONE, pairings.change(id, setOf("memory", "screen"), setOf("screen")))
        assertEquals(Outcome.DONE, pairings.change(id, setOf("screen"), setOf("screen")))
        assertEquals(Outcome.INVALID, pairings.change(id, setOf("memory", "screen"), setOf("screen")))
        assertEquals(Outcome.INVALID, pairings.change(id, emptySet(), installed))
    }

    @Test
    fun eventsNameTheAgentButNeverTheSecretItsDigestOrTheCode() {
        val pairings = open()
        val codes = mutableListOf(pairings.ask(1).code!!)
        val id = pairings.allowOnly("memory")
        pairings.change(id, setOf("screen"), installed)
        pairings.revoke(id)
        codes += pairings.ask(2).code!!
        pairings.deny(pairings.requests().single().id(), codes.last())
        file.writeText("{\"sha256\":\"${secret(1)}\"}")
        open()
        val kinds = telemetry.diagnostics().map { it.kind }.reversed()
        assertEquals(
            listOf("agent_requested", "agent_allowed", "agent_changed", "agent_revoked", "agent_requested", "agent_denied", "internal_error"), kinds,
        )
        val written = lines.joinToString("\n") + telemetry.dump() + telemetry.diagnostics()
        assertTrue(written.contains(id))
        val digests = listOf(1, 2).map { sha256(secret(it)) }
        for (text in digests + secret(1) + secret(2)) assertFalse(written.contains(text))
        for (code in codes) assertFalse(Regex("(?<![0-9a-f-])$code(?![0-9a-f-])").containsMatchIn(written))
        assertEquals("agent", pairings.snapshot().getValue("names").jsonObject.string(id))
    }

    @Test
    fun manyAgentsAtOnceGetOneRequestEachAndDecisionsHappenOnce() {
        val pairings = open()
        val start = CountDownLatch(1)
        val replies = ConcurrentLinkedQueue<Pairings.Reply>()
        (0 until 32).map { n -> thread { start.await(); replies += pairings.ask(n % 8, uid = 20_000 + n % 8) } }.also { start.countDown() }.forEach { it.join() }
        assertTrue(replies.all { it.status == Status.PENDING })
        assertEquals(8, replies.map { it.code }.toSet().size)

        val request = pairings.requests().first()
        val outcomes = ConcurrentLinkedQueue<Outcome>()
        List(8) { n ->
            thread {
                val code = request.string("code")!!
                outcomes += if (n % 2 == 0) pairings.allow(request.id(), code, setOf("memory"), installed) else pairings.deny(request.id(), code)
            }
        }.forEach { it.join() }
        assertEquals(1, outcomes.count { it == Outcome.DONE })
        assertEquals(7, outcomes.count { it == Outcome.GONE })
    }
}
